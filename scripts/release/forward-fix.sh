#!/bin/bash
# Forward propagation of a fix (ADR 0030). A PR merged into release/X.Y.Z or
# hotfix/X.Y.Z is opened again, as a PR, into every newer open release/* branch
# and into develop, each linking the original, so a fix made on the oldest line
# is not lost from the next release. The PRs are opened by the release App
# (forward-fix.yml), so their checks run.
#
# A forward PR whose cherry-pick conflicts is still opened, carrying the pick with its
# conflict markers in place (never an empty commit), with the conflicting paths named in
# its body, and it stays open for a person. A docs/ADR conflict that both sides changed is
# resolved as a union (both sides' lines), and the forward PR is labelled needs-owner: a person
# judges the union before it merges. forward-approve.sh holds it from auto-merge; the App's approval
# workflow can still approve it (#1656). A
# forward PR into a release/* branch is a fix in flight, so it holds that
# version's promotion (release-promote.yml) until it merges.
#
# The release notes (fastlane/release-notes/) and the frozen changelog
# (docs/changelog/X.Y.Z.md, #711) exist only on the release branch, so a hand
# edit to them conflicts on develop as delete/modify. Those files are the fix,
# so they are taken as the release branch wrote them, and the PR is not empty
# (#529, #718).
#
# A fix made straight on main (a production fix, SOURCE_BRANCH main) forwards to
# every open release/* branch, then develop: production is older than all of them.
#
# "Already present" (ADR 0030, RELEASING.md "Forwarding a fix"): a target has the
# fix when every path the fix changes, outside the release-only notes and the
# changelog, holds the same blob on the target as in the fix commit (a path the
# fix deletes must be absent there too). Only the resulting state counts, so a
# fix that landed by another route (a squash, a copy) is present, and a target
# that differs on any one path is not. A present target gets no PR and no RC: an
# open forward PR for it is closed with a comment instead.
#
#   forward-fix.sh targets SOURCE_BRANCH                       newer open release/* branches, then develop
#   forward-fix.sh forward PR SOURCE_BRANCH MERGE_SHA TARGET   open the forward PR into TARGET
#   forward-fix.sh all PR SOURCE_BRANCH MERGE_SHA              every target, one PR each (targets listed again at the end, #1560)
#
# Needs GH_REPO and GH_TOKEN for gh. Git identity comes from the caller.
set -euo pipefail
cd "$(dirname "$0")/../.." || exit 1

# Run from a copy: forward() switches the worktree to each target branch, and
# bash reads a script as it goes, so the file on disk must not change under it
# (an older target has an older forward-fix.sh, or none).
if [ -z "${FORWARD_FIX_RUNNING_COPY:-}" ]; then
  copy="$(mktemp)"
  cp "$0" "$copy"
  FORWARD_FIX_RUNNING_COPY="$copy" FORWARD_FIX_REPO="$PWD" exec bash "$copy" "$@"
fi
cd "$FORWARD_FIX_REPO" || exit 1
trap 'rm -f "$FORWARD_FIX_RUNNING_COPY"' EXIT

# The newer open release/* branches for a source branch, then develop. "Newer"
# is by version (sort -V), so a hotfix/1.0.1 forwards to release/1.1.0 but not
# to release/1.0.0. A fix on main is newer than nothing: every open line gets it.
targets() {
  local source="$1" version open v
  version="${source#*/}"
  open="$(git ls-remote --heads origin 'release/*' | sed -n 's#.*refs/heads/release/##p')"
  if [ "$source" = main ]; then
    for v in $open; do echo "release/$v"; done | sort -V
    echo develop
    return 0
  fi
  for v in $open; do
    [ "$v" = "$version" ] && continue
    if [ "$(printf '%s\n%s\n' "$version" "$v" | sort -V | tail -1)" = "$v" ]; then
      echo "release/$v"
    fi
  done | sort -V
  echo develop
}

# The version a release-only file belongs to: fastlane/release-notes/vX.Y.Z/...
# and docs/changelog/X.Y.Z.md, set in NOTES_VERSION. Empty for any other path.
# A variable, not printed: a command substitution strips trailing newlines, so a
# stem of one LF would read as no version (review on #1558, round 20). Kept in
# step with forward-approve.sh's copy and release_approval.rb's NOTES_VERSION.
NOTES_VERSION=""
notes_version() {
  NOTES_VERSION=""
  case "$1" in
    fastlane/release-notes/v*/*) NOTES_VERSION="${1#fastlane/release-notes/v}"; NOTES_VERSION="${NOTES_VERSION%%/*}" ;;
    docs/changelog/*.md) NOTES_VERSION="${1#docs/changelog/}"; NOTES_VERSION="${NOTES_VERSION%.md}" ;;
  esac
}

# The release notes of one version belong to that version's release line. On a
# line of another version their directory is stray (a notes edit to v1.5.0 must
# not leave a v1.5.0/ directory on release/1.6.0), so a forward to such a line
# drops them. The changelog of a version is dropped the same way. develop takes
# every version. Each such path is put back to the target's state (removed when
# the target does not have it), whether the pick applied cleanly or conflicted
# on it. Logs to stderr, and records the skipped versions in SKIPPED_NOTES for
# the caller: an array, one version per element, so a name with a space or a
# newline in it stays one name (review on #1558, round 27).
SKIPPED_NOTES=()
NOTES_RE='^(fastlane/release-notes/v[^/]+/|docs/changelog/[^/]+\.md$)'

# Whether VERSION is already in SKIPPED_NOTES (an exact match, whatever its bytes).
skipped_already() { # VERSION
  local v
  for v in ${SKIPPED_NOTES[@]+"${SKIPPED_NOTES[@]}"}; do
    [ "$v" = "$1" ] && return 0
  done
  return 1
}

# One left-out version as the PR body shows it: an ordinary version as vX.Y.Z, as
# before; any other name in backticks, with a control character, a backslash or a
# backtick escaped, so a newline in a changelog stem stays visible and one name stays
# one name (review on #1558, round 27). The same output on bash 3.2 and 5.
note_name() { # VERSION
  local v="$1" out="" c i
  if [[ "$v" =~ ^[A-Za-z0-9._+-]+$ ]]; then
    printf 'v%s' "$v"
    return 0
  fi
  for ((i = 0; i < ${#v}; i++)); do
    c="${v:i:1}"
    case "$c" in
      $'\n') out+='\n' ;;
      $'\t') out+='\t' ;;
      $'\r') out+='\r' ;;
      \\) out+="\\\\" ;;
      \`) out+='\x60' ;;
      *)
        if [[ "$c" == [[:cntrl:]] ]]; then
          out+="$(printf '\\x%02X' "'$c")"
        else
          out+="$c"
        fi ;;
    esac
  done
  printf "\`v%s\`" "$out"
}

# True when PATH is a release note or changelog of another version than WANT.
is_other_version_note() { # PATH WANT
  [[ "$1" =~ $NOTES_RE ]] || return 1
  notes_version "$1"
  [ -n "$NOTES_VERSION" ] && [ "$NOTES_VERSION" != "$2" ]
}

# Writes git's NUL-separated output for ARGS into the file LIST, and fails when
# git does: a failed read must not look like an empty one (review on #1558,
# round 24). A command substitution would drop the NULs, so it goes to a file.
git_list() { # LIST ARGS...
  local list="$1"
  shift
  git "$@" >"$list"
}

# 0 when the index has an entry (at any stage) named exactly PATH, not only
# files under a directory PATH; 1 when it has none; 2 when it cannot be read.
index_has() { # PATH
  local rec list rc=1
  list="$(mktemp)" || return 2
  if ! git_list "$list" --literal-pathspecs ls-files -z -- "$1"; then rm -f "$list"; return 2; fi
  while IFS= read -r -d '' rec; do
    [ "$rec" = "$1" ] && { rc=0; break; }
  done <"$list"
  rm -f "$list"
  return "$rc"
}

# Prints the type of origin/TARGET's entry at PATH as its tree lists it (blob,
# tree, or commit for a gitlink), nothing when it has none, and fails when the
# tree cannot be read. Read from the tree, not from the object: a gitlink's commit
# is not in this repository, and `cat-file` read it as no entry, so the collision
# check was skipped and the gitlink dropped (review on #1558, round 25).
note_entry_type() { # TARGET PATH
  local entry kind
  entry="$(git ls-tree "origin/$1" -- "$2")" || return 1
  [ -n "$entry" ] || return 0
  read -r _ kind _ <<<"$entry"
  printf '%s\n' "$kind"
}

# Set by notes_collision: the index entry that putting a note back would drop.
NOTES_COLLISION=""
# True when putting PATH back to origin/TARGET's state would drop an index entry
# that is not itself another version's note: a file the target has at PATH
# replaces whatever the pick put under PATH/, and a file or directory the target
# has at PATH replaces a file the pick put at one of its parent directories.
# Such a forward needs a person (review on #1558, round 22). A path the target
# lacks is only removed itself. Returns 2 when the index cannot be read: that is
# a git error, not a collision, and no PR is opened for it (review on #1558,
# round 24).
notes_collision() { # TARGET PATH WANT
  local target="$1" path="$2" want="$3" kind rec dir="$2" list has
  NOTES_COLLISION=""
  # A gitlink at PATH replaces what the pick put under PATH/ as a file does
  # (note_entry_type, review on #1558, round 25).
  kind="$(note_entry_type "$target" "$path")" || return 2
  [ -n "$kind" ] || return 1
  if [ "$kind" != tree ]; then
    list="$(mktemp)" || return 2
    if ! git_list "$list" --literal-pathspecs ls-files -z -- "$path/"; then rm -f "$list"; return 2; fi
    while IFS= read -r -d '' rec; do
      is_other_version_note "$rec" "$want" && continue
      NOTES_COLLISION="$rec"; break
    done <"$list"
    rm -f "$list"
    [ -z "$NOTES_COLLISION" ] || return 0
  fi
  while [[ "$dir" == */* ]]; do
    dir="${dir%/*}"
    has=0
    index_has "$dir" || has=$?
    [ "$has" != 2 ] || return 2
    if [ "$has" = 0 ] && ! is_other_version_note "$dir" "$want"; then
      NOTES_COLLISION="$dir"; return 0
    fi
  done
  return 1
}

# Removes the entry at PATH (every stage) from the index and the work tree, as
# `git rm -f` does, but leaves .gitmodules alone: `git rm` of a gitlink also drops
# its .gitmodules section, which the fix may add and the forward keeps.
# forward-approve.sh's take_from removes with update-index too, so both build the
# same tree (review on #1558, round 26). Nothing is removed recursively: a gitlink
# leaves an empty directory, which goes if it is empty, and a file entry over a
# directory in the work tree fails, as `git rm` without -r does.
# What is removed from the work tree is decided by what is there, not by the first
# stage listed: a conflict can have a gitlink on one stage and a file on another
# (the fix made another version's gitlink a note the target deleted), and the file
# it left in the work tree stopped the next pick (review on #1558, round 29). Any
# stage that is a gitlink allows an empty directory to go.
drop_entry() { # PATH
  local list rec gitlink=""
  list="$(mktemp)" || return 1
  if ! git_list "$list" --literal-pathspecs ls-files -s -z -- "$1"; then rm -f "$list"; return 1; fi
  while IFS= read -r -d '' rec; do
    [ "${rec#*$'\t'}" = "$1" ] && [ "${rec%% *}" = 160000 ] && gitlink=yes
  done <"$list"
  rm -f "$list"
  if [ -z "$gitlink" ] && [ -d "$1" ] && [ ! -L "$1" ]; then return 1; fi
  git update-index --force-remove -- "$1" || return 1
  if [ -d "$1" ] && [ ! -L "$1" ]; then
    rmdir -- "$1" 2>/dev/null || true
  else
    rm -f -- "$1"
  fi
}

# Removes what the pick put under PATH/ from the index and the work tree, before a
# file or gitlink the target has at PATH is put back. A checkout of PATH drops those
# index entries but leaves their files on disk, untracked, and the next target's
# pick in the same work tree failed on them and read as "already there" (review on
# #1558, round 30). notes_collision has already confirmed that each of them is
# another version's note. Each entry goes through drop_entry (.gitmodules is left
# alone); a directory it empties goes with rmdir, never recursively.
drop_descendants() { # PATH
  local list rec dir rc=0
  list="$(mktemp)" || return 1
  if ! git_list "$list" --literal-pathspecs ls-files -z -- "$1/"; then rm -f "$list"; return 1; fi
  while IFS= read -r -d '' rec; do
    drop_entry "$rec" || { rc=1; break; }
    dir="${rec%/*}"
    while [ "$dir" != "$1" ] && [[ "$dir" == "$1"/* ]]; do
      rmdir -- "$dir" 2>/dev/null || break
      dir="${dir%/*}"
    done
  done <"$list"
  rm -f "$list"
  [ "$rc" = 0 ] || return 1
  if [ -d "$1" ] && [ ! -L "$1" ]; then rmdir -- "$1" 2>/dev/null || true; fi
}

# Puts back a note PATH where origin/TARGET has a directory: the file the pick put
# at PATH goes, and of the directory's files only other versions' notes come back,
# one at a time. A clean pick cannot keep a file under PATH/ beside a file at PATH,
# so every other file the target has there is one the fix deletes: a recursive
# checkout would undo that deletion (review on #1558, round 23). forward-approve.sh's
# take_from builds the same tree. The target's listing is read, and its status
# checked, before anything is removed: a listing that failed must not read as a
# directory with no notes (review on #1558, round 24).
restore_note_dir() { # TARGET PATH WANT
  local target="$1" path="$2" want="$3" rec list has=0 rc=0
  list="$(mktemp)" || return 1
  if ! git_list "$list" --literal-pathspecs ls-tree -r -z --name-only "origin/$target" -- "$path/"; then
    rm -f "$list"; return 1
  fi
  index_has "$path" || has=$?
  if [ "$has" = 2 ]; then rm -f "$list"; return 1; fi
  if [ "$has" = 0 ]; then
    drop_entry "$path" || { rm -f "$list"; return 1; }
  fi
  while IFS= read -r -d '' rec; do
    is_other_version_note "$rec" "$want" || continue
    git --literal-pathspecs checkout -q "origin/$target" -- "$rec" || { rc=1; break; }
    git --literal-pathspecs add -- "$rec" || { rc=1; break; }
  done <"$list"
  rm -f "$list"
  return "$rc"
}

# Leaves one other version's note out of the pick (skip_other_version_notes' loop body). PATH is a note of another
# version than WANT. Returns 2 with NOTES_COLLISION set when it cannot be put back without dropping a change of the fix,
# 1 when a git command fails, 0 when it is left out (or was already not there).
skip_one_note() { # TARGET PATH WANT
  local target="$1" path="$2" want="$3" version collided kind has
  version="$NOTES_VERSION"
  collided=0
  notes_collision "$target" "$path" "$want" || collided=$?
  case "$collided" in
    0)
      echo "could not leave out v$version notes for $target: $path would drop $NOTES_COLLISION" >&2
      return 2 ;;
    1) ;;
    *) return 1 ;;
  esac
  kind="$(note_entry_type "$target" "$path")" || return 1
  if [ "$kind" = tree ]; then
    restore_note_dir "$target" "$path" "$want" || return 1
  elif [ -n "$kind" ]; then
    drop_descendants "$path" || return 1
    git --literal-pathspecs checkout -q "origin/$target" -- "$path" || return 1
    git --literal-pathspecs add -- "$path" || return 1
  else
    # Only an entry at PATH itself: where the pick made PATH a directory, its
    # files are not notes (or are listed on their own) and stay.
    has=0
    index_has "$path" || has=$?
    [ "$has" != 2 ] || return 1
    if [ "$has" = 0 ]; then
      drop_entry "$path" || return 1
    fi
  fi
  if ! skipped_already "$version"; then
    echo "skipped v$version notes for $target" >&2
    SKIPPED_NOTES+=("$version")
  fi
  return 0
}

# Returns 2, with NOTES_COLLISION set, when a note cannot be put back without
# dropping a change of the fix (notes_collision); 1 when a git command fails.
skip_other_version_notes() {
  local target="$1" sha="$2" want a b list path rc=0
  want="${target#release/}"
  NOTES_COLLISION=""
  [ "$target" = develop ] && return 0
  # The source commit's paths, plus what the pick changed against the target: git can carry
  # an edit onto a file the target renamed, which the source commit never names. No rename
  # detection, so both sides of a rename are listed and put back. NUL-separated: a path with a
  # quote or a non-ASCII byte is C-quoted in a line list (review on #1558, round 17).
  # Each listing goes to a file and its status is checked before the loop (review on #1558, round 24; #1629): a failed
  # diff must not read as "no notes", which would publish the other version's notes.
  a="$(mktemp)" || return 1
  b="$(mktemp)" || { rm -f "$a"; return 1; }
  list="$(mktemp)" || { rm -f "$a" "$b"; return 1; }
  if ! git diff -z --no-renames --name-only "$sha^1" "$sha" >"$a" \
    || ! git diff -z --no-renames --name-only "origin/$target" >"$b" \
    || ! sort -zu -o "$list" "$a" "$b"; then
    rm -f "$a" "$b" "$list"
    return 1
  fi
  rm -f "$a" "$b"
  while IFS= read -r -d '' path; do
    [ -n "$path" ] || continue
    is_other_version_note "$path" "$want" || continue
    skip_one_note "$target" "$path" "$want" || { rc=$?; break; }
  done <"$list"
  rm -f "$list"
  return "$rc"
}

# The unmerged entries of the index, as NUL-separated `git status --porcelain -z`
# records in a temporary file (its name is printed). A name is read as the bytes it
# is: line output C-quotes a non-ASCII name, so `docs/adr/café.md` never matched
# (review on #1575). The file is read twice, so a resolution cannot change the list.
# A rename or copy entry is followed by its source path as a record of its own, with no status prefix, so that record is
# consumed here and never read as an entry (review on #1575). Only unmerged entries are written.
unmerged_records() {
  local f raw rec code
  f="$(mktemp)" || return 1
  raw="$(mktemp)" || { rm -f "$f"; return 1; }
  if ! git status --porcelain -z >"$raw"; then
    rm -f "$f" "$raw"
    return 1
  fi
  while IFS= read -r -d '' rec; do
    code="${rec:0:2}"
    case "$code" in
      R?|C?) IFS= read -r -d '' _ || break ;;
      UU|AA|DD|AU|UA|UD|DU) printf '%s\0' "$rec" >>"$f" ;;
    esac
  done <"$raw"
  rm -f "$raw"
  echo "$f"
}

# The attributes git merged the pick with: the target's tree (HEAD while the pick is applied), not the worktree, where
# the fix's own .gitattributes may already be (#1694). A fix that changes a path's merge attribute would otherwise be
# classified by the post-pick value, while git kept the target's bytes under the old one.
# 0 when git merges the content conflict at PATH as text: the file is not `-merge` (unset) or `merge=binary`, holds no
# NUL byte, and holds a conflict marker. A binary file can hold a line that looks like a marker, so the marker alone
# is not the test (review on #1575).
is_text_conflict() {
  local attr stage size marker
  [ -f "$1" ] && [ ! -L "$1" ] || return 1
  attr="$(git --attr-source=HEAD check-attr merge -- "$1")" || return 1
  attr="${attr##*: }"
  case "$attr" in unset|binary) return 1 ;; esac
  # Git calls a file binary when its first 8000 bytes (xdiff's FIRST_FEW_BYTES) hold a NUL, and it checks every stage
  # it merges, not the retained target alone (review on #1575). Only those bytes are read here, for the same reason.
  for stage in 1 2 3; do
    git --literal-pathspecs cat-file -e ":$stage:$1" 2>/dev/null || continue
    [ "$(git --literal-pathspecs show ":$stage:$1" | head -c 8000 | tr -dc '\000' | wc -c)" -eq 0 ] || return 1
  done
  [ "$(head -c 8000 <"$1" | tr -dc '\000' | wc -c)" -eq 0 ] || return 1
  # The marker is as long as the conflict-marker-size attribute says (7 by default), so `>>>` is read too.
  size="$(git --attr-source=HEAD check-attr conflict-marker-size -- "$1")" || size=""
  size="${size##*: }"
  # Only the attribute sets it: git 2.56 ignores conflict.marker-size for cherry-pick markers (review on #1575).
  [[ "$size" =~ ^[0-9]+$ ]] || size=7
  marker="$(printf '%*s' "$size" '' | tr ' ' '<')"
  grep -q "^$marker" -- "$1" 2>/dev/null
}

# 0 when the pick applied and left nothing to commit: git wrote CHERRY_PICK_HEAD for the empty result (a refused pick
# writes none), nothing is unmerged, and the tracked files match HEAD. An untracked file does not count, so an applied-
# empty pick is not mistaken for a refusal (#1696).
pick_applied_empty() {
  [ -f "$(git rev-parse --git-path CHERRY_PICK_HEAD)" ] && [ -z "$(git ls-files -u)" ] && git diff --cached --quiet \
    && git diff --quiet
}

# A path as the marker commit message names it: each byte outside [A-Za-z0-9._/-] is %XX, so no bracketed CI directive
# such as [skip ci] can appear in the message (AGENTS.md; #1697). Every path stays identifiable. The PR body keeps the
# literal paths.
encode_path() {
  local s="$1" out="" i c hex
  local LC_ALL=C
  for ((i = 0; i < ${#s}; i++)); do
    c="${s:i:1}"
    case "$c" in
      [A-Za-z0-9._/-]) out+="$c" ;;
      *) printf -v hex '%%%02X' "'$c"; out+="$hex" ;;
    esac
  done
  printf '%s' "$out"
}

# Ends a forward that cannot be committed for a person, with no PR and nothing pushed: the pick is aborted and a
# needs-owner issue asks for the decision. ARGS: PR TARGET SHA WHY MESSAGE (the line the run prints).
owner_issue_no_pr() {
  git cherry-pick --abort >/dev/null 2>&1 || true
  gh issue create --repo "$GH_REPO" --label needs-owner \
    --title "Forward #$1 to $2 needs a decision (no PR opened)" \
    --body "The fix from #$1 (\`$3\`) cannot be forwarded to \`$2\` by the bot. $4 Nothing was pushed and no PR was opened, and the line has no RC from this forward. Decide by hand: either the fix is applied to \`$2\` by a person, or the line keeps its current state." >/dev/null
  echo "forward #$1 to $2: $5; no PR, an issue asks the owner"
}

# 0 when every stage of PATH in the index is a regular file (100644 or 100755), and
# there is at least one. A symlink or gitlink stage is not a file to resolve: the
# union would write through the link (review on #1575).
regular_stages() {
  local rec mode n=0
  while IFS= read -r -d '' rec; do
    mode="${rec%% *}"
    case "$mode" in
      100644|100755) n=$((n + 1)) ;;
      *) return 1 ;;
    esac
  done < <(git --literal-pathspecs ls-files -s -z -- "$1")
  [ "$n" -gt 0 ]
}

# Resolves a cherry-pick whose only conflicts are release-only notes or changelog
# files that the target does not have (DU: deleted by us, modified by them),
# taking the picked side. Any other conflict, including a notes file both sides
# changed, returns non-zero and leaves the index for the caller to abort.
resolve_release_notes() {
  local list rec code path n=0
  list="$(unmerged_records)" || return 1
  while IFS= read -r -d '' rec; do
    code="${rec:0:2}"; path="${rec:3}"
    case "$code" in UU|AA|DD|AU|UA|UD|DU) ;; *) continue ;; esac
    n=$((n + 1))
    if [ "$code" != DU ] || { [[ "$path" != fastlane/release-notes/* ]] && [[ "$path" != docs/changelog/*.md ]]; }; then
      rm -f "$list"
      return 1
    fi
  done <"$list"
  if [ "$n" -eq 0 ]; then
    rm -f "$list"
    return 1
  fi
  while IFS= read -r -d '' rec; do
    code="${rec:0:2}"; path="${rec:3}"
    case "$code" in UU|AA|DD|AU|UA|UD|DU) ;; *) continue ;; esac
    if ! git --literal-pathspecs checkout --theirs -- "$path" || ! git --literal-pathspecs add -- "$path"; then
      rm -f "$list"
      return 1
    fi
  done <"$list"
  rm -f "$list"
}

# Resolves a cherry-pick whose only conflicts are docs/adr/*.md files that BOTH sides changed, typically two dated
# amendments appended at the end of an ADR (#1569). The union keeps both sides' lines. The approver holds it
# (forward-approve.sh), so a person judges it, and the PR carries needs-owner. Every unmerged entry
# must be such a regular ADR in UU or AA: a mix with another conflict (a release note the target deleted, say) is
# not settled here, and nor is a symlink, which the union would write through (review on #1575). Any other
# conflict returns non-zero and leaves the index for the caller.
docs_union_re='^docs/adr/[^/]+\.md$'
resolve_docs_union() {
  local list rec code path tmp n=0 i=0 rc=0
  list="$(unmerged_records)" || return 1
  tmp="$(mktemp -d)" || { rm -f "$list"; return 1; }
  # Phase 1: every entry is checked and every union computed into $tmp. The index is not touched here, so a refusal
  # on any path leaves no union staged beside the conflict (review on #1575). Stage 1 must exist: the union's base.
  while IFS= read -r -d '' rec; do
    code="${rec:0:2}"; path="${rec:3}"
    case "$code" in UU|AA|DD|AU|UA|UD|DU) ;; *) continue ;; esac
    n=$((n + 1))
    # A `-merge` or `merge=binary` ADR is binary to git: git keeps the target's bytes, and the union would merge them anyway
    # (is_text_conflict is the test, as for every conflict; review on #1575).
    if [ "$code" != UU ] && [ "$code" != AA ] || ! [[ "$path" =~ $docs_union_re ]] || [ -L "$path" ] \
      || ! is_text_conflict "$path" || ! regular_stages "$path" || ! git --literal-pathspecs cat-file -e ":1:$path" 2>/dev/null; then
      rc=1; break
    fi
    if ! { git --literal-pathspecs show ":2:$path" >"$tmp/ours" && git --literal-pathspecs show ":1:$path" >"$tmp/base" \
      && git --literal-pathspecs show ":3:$path" >"$tmp/theirs" && git merge-file -p --union "$tmp/ours" "$tmp/base" "$tmp/theirs" >"$tmp/$n" 2>/dev/null; }; then
      rc=1; break
    fi
  done <"$list"
  if [ "$rc" != 0 ] || [ "$n" -eq 0 ]; then
    rm -rf "$tmp"; rm -f "$list"
    return 1
  fi
  # Phase 2: the writes. Past the first write there is no way back to a conflict, so a failed write ends the run:
  # the pick is aborted and nothing is pushed, rather than a partial union going on as a commit.
  while IFS= read -r -d '' rec; do
    code="${rec:0:2}"; path="${rec:3}"
    case "$code" in UU|AA) ;; *) continue ;; esac
    i=$((i + 1))
    if ! cp "$tmp/$i" "$path" || ! git --literal-pathspecs add -- "$path"; then
      rm -rf "$tmp"; rm -f "$list"
      git cherry-pick --abort >/dev/null 2>&1 || true
      echo "forward: could not write the ADR union for $path; nothing was pushed" >&2
      exit 1
    fi
  done <"$list"
  rm -rf "$tmp"; rm -f "$list"
}

# The cherry-pick of a merge commit needs its first parent as the base.
pick_args() {
  local sha="$1" parents
  parents="$(git rev-list --parents -n 1 "$sha" | wc -w)"
  if [ "$parents" -gt 2 ]; then echo "-m 1"; fi
}

# The entry of PATH on origin/TARGET as "MODE BLOB", empty when the target lacks it. The
# pathspec of ls-tree matches patterns, so only the entry whose name is exactly PATH counts,
# and the records are read NUL-separated so a quoted or non-ASCII name is the name it is.
# A failed lookup fails the call.
target_entry() {
  local target="$1" want="$2" tmp rec meta name mode blob found=""
  tmp="$(mktemp)" || return 1
  if ! git --literal-pathspecs ls-tree -z "origin/$target" -- "$want" >"$tmp" 2>/dev/null; then
    rm -f "$tmp"
    return 1
  fi
  while IFS= read -r -d '' rec; do
    meta="${rec%%$'\t'*}"
    name="${rec#*$'\t'}"
    if [ "$name" = "$want" ]; then
      read -r mode _ blob <<<"$meta"
      found="$mode $blob"
    fi
  done <"$tmp"
  rm -f "$tmp"
  printf '%s' "$found"
}

# True when the fix is already on origin/$target. Every path the fix changes that the
# target takes must have the same file mode and blob there (or be absent, for a
# deletion). The release notes and changelog of another version than the target's
# line are not the target's to take: they are dropped on that line (skip_other_version_notes),
# so they do not count. A target line compares the notes of its own version; develop takes
# every version's notes, so it compares them all. The records are read NUL-separated from
# `git diff --raw -z`, so a non-ASCII or quoted path is compared as the bytes it is. The
# check fails closed: a lookup that fails, or a path the fix adds or changes that the
# target lacks, is not present. A fix whose only changes are other versions' notes has
# nothing to compare, so it is never present.
# The changed lines of A..B on the given paths, one signature (#1491): file names and +/- lines, no hunk positions and no
# context, so the same change at another place or beside other lines gives the same value. Empty when nothing is
# comparable (a binary change shows no lines), and an empty signature never matches.
change_signature() { # A B PATH...
  local a="$1" b="$2"
  shift 2
  git diff -U0 --no-color --no-renames "$a" "$b" -- "$@" | grep -E '^(\+\+\+ |--- |[-+])' | LC_ALL=C sort | git hash-object --stdin
}

# Prints the number of an open PR into $target (not a forward) whose change to the paths of the fix is the same change
# as the fix's own, if there is one. A hotfix whose fix a release branch already has in an open PR would otherwise forward
# into that branch as a conflict and hold its promotion (#1491). Nothing is printed when no PR matches or a read fails:
# the forward goes on as before.
sibling_pr_with_fix() { # TARGET SHA [OWN_NUMBER]
  local target="$1" sha="$2" own="${3:-}" paths=() path fix_sig="" n="" ref="" base="" sig="" numbers="" filter=""
  while IFS= read -r -d '' path; do paths+=("$path"); done < <(git diff --name-only -z --no-renames "$sha^1" "$sha")
  [ "${#paths[@]}" -gt 0 ] || return 0
  fix_sig="$(change_signature "$sha^1" "$sha" "${paths[@]}")" || return 0
  [ "$fix_sig" != "$(printf '' | git hash-object --stdin)" ] || return 0
  # With OWN_NUMBER (#1561) the candidates are the other forwards instead of the ordinary PRs, and only the older ones: of two
  # forwards of one fix, the lower number is kept, so two jobs that each see the other close exactly one.
  filter='.[] | select(.headRefName | startswith("forward/") | not) | .number'
  [ -z "$own" ] || filter='.[] | select(.headRefName | startswith("forward/")) | .number'
  numbers="$(gh pr list --repo "$GH_REPO" --base "$target" --state open --limit 100 --json number,headRefName \
    --jq "$filter")" || return 0
  for n in $numbers; do
    if [ -n "$own" ]; then [ "$n" -lt "$own" ] 2>/dev/null || continue; fi
    ref="refs/remotes/sibling/pr-$n"
    git fetch --quiet --no-tags origin "+refs/pull/$n/head:$ref" 2>/dev/null || continue
    base="$(git merge-base "origin/$target" "$ref" 2>/dev/null)" || continue
    sig="$(change_signature "$base" "$ref" "${paths[@]}")" || continue
    if [ "$sig" = "$fix_sig" ]; then
      printf '%s' "$n"
      return 0
    fi
  done
}

fix_present() {
  local target="$1" sha="$2" records meta path m_new b_new have
  local counted=0 present=1
  records="$(mktemp)" || return 1
  if ! git diff --raw -z --no-renames --no-abbrev "$sha^1" "$sha" >"$records"; then
    rm -f "$records"
    return 1
  fi
  while IFS= read -r -d '' meta && IFS= read -r -d '' path; do
    if [[ "$path" =~ ^(fastlane/release-notes/v[^/]+/|docs/changelog/[^/]+\.md$) ]]; then
      [ "$target" = develop ] || { notes_version "$path"; [ "$NOTES_VERSION" = "${target#release/}" ]; } || continue
    fi
    counted=$((counted + 1))
    # meta is ":<old mode> <new mode> <old blob> <new blob> <status>"
    read -r _ m_new _ b_new _ <<<"${meta#:}" || { present=0; break; }
    have="$(target_entry "$target" "$path")" || { present=0; break; }
    if [ "$m_new" = 000000 ]; then
      # A deletion is present when the target does not have the path.
      [ -z "$have" ] || { present=0; break; }
    else
      [ "$have" = "$m_new $b_new" ] || { present=0; break; }
    fi
  done <"$records"
  rm -f "$records"
  [ "$counted" -gt 0 ] && [ "$present" -eq 1 ]
}

# 0 when the index has an entry named exactly PATH. ls-files is read NUL-separated: its line form C-quotes a non-ASCII name,
# which never equals PATH (review on #1575).
index_has_exact() {
  local rec
  while IFS= read -r -d '' rec; do
    [ "$rec" = "$1" ] && return 0
  done < <(git --literal-pathspecs ls-files -z -- "$1")
  return 1
}

# Stages the paths the pick changed and the unmerged ones, and no other path of the checkout: `git add -A` would
# commit whatever else sat in the worktree, to a PR that a person reviews as the fix (review on #1575). NUL-separated,
# so a non-ASCII name is staged as the bytes it is.
stage_pick_paths() { # SHA
  local list rec rc=0
  list="$(mktemp)" || return 1
  if ! { git diff -z --no-renames --name-only "$1^1" "$1"; git diff -z --name-only --diff-filter=U; } >"$list"; then
    rm -f "$list"
    return 1
  fi
  while IFS= read -r -d '' rec; do
    # A path that is now a directory (the target put one where the fix changed a file) is not staged recursively: a
    # stray file under it would be committed. The picked file is relocated to its own unmerged path, which is listed.
    # The index entry must be named exactly PATH: a tracked file under it makes ls-files list that file too.
    # Only what the index names exactly is the pick's: an untracked file at a path the pick names (the source of a rename
    # the target made, say) is not staged, and a directory is not staged recursively (review on #1575).
    if ! index_has_exact "$rec" && { [ -e "$rec" ] || [ -L "$rec" ]; }; then continue; fi
    # A path the target does not have and the pick drops (a note settled above) is in neither the index nor the
    # worktree: staging it would fail, and staging its removal is a no-op.
    if ! git --literal-pathspecs add -A -- "$rec" 2>/dev/null; then
      # Dropped only when the path is in neither the index nor the worktree. A path still there that failed to stage
      # is a failed staging: removing it from the index would commit a deletion instead of the change (review on #1575).
      if [ -n "$(git --literal-pathspecs ls-files -- "$rec")" ] || [ -e "$rec" ] || [ -L "$rec" ]; then
        rc=1
      else
        git --literal-pathspecs rm -q --cached --ignore-unmatch -- "$rec" 2>/dev/null || rc=1
      fi
    fi
  done <"$list"
  rm -f "$list"
  return "$rc"
}

# A git command failed while the other versions' notes were left out (status 1 of
# skip_other_version_notes). That is no note collision: nothing is pushed and no PR
# is opened, and the run fails so the error is seen (review on #1558, round 23). Only
# status 2 opens the PR a person resolves.
# Commits a resolved pick. A commit that does not finish (a pre-commit hook refused it, say) is a failure, not a conflict:
# the pick is aborted and the run ends with nothing pushed, rather than a fallback committing what the index holds
# (review on #1575).
finish_pick() { # PR TARGET
  if GIT_EDITOR=true git cherry-pick --continue >/dev/null 2>&1; then return 0; fi
  git cherry-pick --abort >/dev/null 2>&1 || true
  echo "forward #$1 to $2: the resolved cherry-pick could not be committed (a commit hook refused it?); nothing was pushed" >&2
  exit 1
}

notes_failed() { # PR TARGET
  git cherry-pick --abort >/dev/null 2>&1 || true
  echo "forward #$1 to $2: a git command failed while leaving out other versions' notes; nothing was pushed" >&2
  exit 1
}

forward() {
  local pr="$1" source="$2" sha="$3" target="$4"
  local branch="forward/pr-$pr-to-${target//\//-}"
  local existing body title status="clean" flags notes="" skipped_line="" docs_union="" text_paths="" binary_paths="" one_side_paths="" rec="" code="" p=""
  local skip_rc=0 collision="" picked_clean="" labels sibling="" url="" mine="" older=""
  # Scoped to this target: `all` forwards to several, and develop skips nothing.
  SKIPPED_NOTES=()

  existing="$(gh pr list --repo "$GH_REPO" --head "$branch" --state open --json number --jq '.[0].number // ""')"

  git fetch --quiet --no-tags origin "+refs/heads/$target:refs/remotes/origin/$target"
  if fix_present "$target" "$sha"; then
    # Present: no PR, no branch, no RC. An open forward for it is now empty, so it
    # is closed with the reason rather than left holding the promotion.
    if [ -n "$existing" ]; then
      # Its head branch goes too, but only when it is this repository's own branch: a
      # PR from a fork that happens to carry the same branch name keeps its branch.
      # A plain flag, not an array: bash 3.2 (macOS) reads an empty array under set -u as unbound.
      local delete_flag=""
      if [ "$(gh pr view --repo "$GH_REPO" "$existing" --json isCrossRepository --jq .isCrossRepository 2>/dev/null)" = false ]; then
        delete_flag=yes
      fi
      gh pr close --repo "$GH_REPO" "$existing" ${delete_flag:+--delete-branch} --comment \
        "Closed by the forward bot: the fix from #$pr is already on \`$target\` (every path it changes matches), so this forward is empty and no RC is needed on that line." >/dev/null
      echo "forward #$pr to $target: already on $target, closed #$existing (no RC)"
    else
      echo "forward #$pr to $target: already on $target, no PR and no RC"
    fi
    return 0
  fi
  if [ -n "$existing" ]; then
    echo "forward #$pr to $target: already open as #$existing"
    return 0
  fi

  git switch -q -C "$branch" "origin/$target"
  # shellcheck disable=SC2046
  flags="$(pick_args "$sha")"
  # shellcheck disable=SC2086
  if git cherry-pick $flags "$sha" >/dev/null 2>&1; then
    # A notes file added by a clean pick (a new locale, say) must not reach a
    # line of another version either: amend it away. A note that cannot be put
    # back without dropping a change of the fix leaves the forward to a person.
    skip_other_version_notes "$target" "$sha" || skip_rc=$?
    [ "$skip_rc" != 1 ] || notes_failed "$pr" "$target"
    if [ "$skip_rc" = 0 ]; then
      if [ "${#SKIPPED_NOTES[@]}" -gt 0 ] && { ! git diff --cached --quiet || ! git diff --quiet; }; then
        git commit -q --amend --no-edit --allow-empty
      fi
    else
      # The pick stays as it applied, that note not put back, so no file of the fix is dropped. Never an empty
      # commit (see the conflict branch below): the PR carries the fix, and a person settles the notes in the way.
      collision="$NOTES_COLLISION" picked_clean=yes
      # The reset puts the notes back on the branch: they are not left out there. The body says so (below), rather than
      # claiming they are left out (review on #1575).
      git reset -q --hard HEAD
      git commit -q --amend --no-verify -m "chore(release): forward #$pr to $target needs a person" \
        -m "The release notes of another version cannot be left out of $target without dropping a change of $sha. The pick is committed as it applied, with those notes not put back. Resolve it on this branch."
      status="conflict"
    fi
  elif { skip_other_version_notes "$target" "$sha" || skip_rc=$?; [ "$skip_rc" != 1 ] || notes_failed "$pr" "$target"
         [ "$skip_rc" = 0 ]; } && [ -z "$(git ls-files -u)" ] && ! git diff --cached --quiet; then
    # The only conflicts were release notes, now settled above: the pick goes on.
    finish_pick "$pr" "$target"
  elif [ "$skip_rc" != 2 ] && resolve_release_notes; then
    finish_pick "$pr" "$target"
    notes="yes"
  elif [ "$skip_rc" != 2 ] && resolve_docs_union; then
    # The union can equal the target's ADR (the fix deleted a line the target replaced): nothing is staged, no commit is
    # possible, and an empty PR is never pushed. The owner is asked, not left with a run that stopped silently (#1695).
    if git diff --cached --quiet; then
      owner_issue_no_pr "$pr" "$target" "$sha" "The union of both sides' ADR lines equals the version on \`$target\`, so the pick leaves no change to commit." \
        "the ADR union leaves nothing to commit"
      return 0
    fi
    finish_pick "$pr" "$target"
    docs_union="yes"
  elif [ "$skip_rc" != 2 ] && [ -z "$(git ls-files -u)" ] && git diff --cached --quiet && ! pick_applied_empty \
    && [ -n "$(git status --porcelain)" ]; then
    # Nothing conflicts and nothing is staged, yet the checkout is not clean: git refused the pick (an untracked file it
    # would overwrite, say). That is not "already there": the fix was not applied, so the run fails and pushes nothing
    # (review on #1575).
    git cherry-pick --abort >/dev/null 2>&1 || git cherry-pick --skip >/dev/null 2>&1 || true
    echo "forward #$pr to $target: the cherry-pick was refused (the checkout has files git would overwrite?); nothing was pushed" >&2
    exit 1
  elif [ "$skip_rc" != 2 ] && [ -z "$(git ls-files -u)" ] && git diff --cached --quiet && git diff --quiet; then
    # Nothing conflicts and nothing changed: the target already has the fix
    # (it also landed there some other way), or the only change was another
    # version's release notes. A PR would be empty, and on a release branch it
    # would hold the promotion for nothing.
    git cherry-pick --abort >/dev/null 2>&1 || git cherry-pick --skip >/dev/null 2>&1 || true
    if [ "${#SKIPPED_NOTES[@]}" -gt 0 ]; then
      echo "forward #$pr to $target: nothing left once the other version's release notes are skipped"
    else
      echo "forward #$pr to $target: already there, skipped"
    fi
    return 0
  else
    # A sibling PR into the target that carries the same change makes this forward a duplicate that conflicts with it and
    # holds the promotion for nothing (#1491). It is skipped, and the sibling is named so the change is not lost if that PR
    # is closed unmerged: a later merge into the hotfix line forwards again.
    sibling="$(sibling_pr_with_fix "$target" "$sha")"
    if [ -n "$sibling" ]; then
      git cherry-pick --abort >/dev/null 2>&1 || true
      echo "forward #$pr to $target: open PR #$sibling already carries the same change, skipped (no forward PR, no hold); if #$sibling is closed unmerged, forward #$pr again"
      return 0
    fi
    # A code conflict, or a file the target lacks: the branch carries the pick with its conflict markers in place, so
    # the PR shows the change and a person resolves it there. Never an empty commit: a forward with nothing in it is
    # the placeholder that was closed as nothing to do (2026-12-13), which left the line without the fix.
    [ "$skip_rc" != 2 ] || collision="$NOTES_COLLISION"
    # A binary conflict has no markers: git leaves the target's bytes in the file. The PR must not say it carries markers
    # for those paths (review on #1575). Read before staging, while the worktree still holds what git wrote.
    # Classified by the conflict's kind, not by what the file looks like: UU/AA is a content conflict, text with
    # markers or binary without (`grep -I` reads a binary file as no match, so marker-like bytes do not make it text).
    # Any other unmerged kind is a modify/delete: git keeps the side that still has the file, with no markers.
    # The *_msg lists are the same paths encoded for the commit message (encode_path); the *_paths lists are the literal
    # ones the PR body names.
    text_paths="" binary_paths="" one_side_paths="" text_msg="" binary_msg="" one_side_msg=""
    classes="$(unmerged_records)" || { git cherry-pick --abort >/dev/null 2>&1 || true; exit 1; }
    while IFS= read -r -d '' rec; do
      code="${rec:0:2}"; p="${rec:3}"
      case "$code" in
        UU|AA)
          if is_text_conflict "$p"; then
            text_paths="$text_paths $p"; text_msg="$text_msg $(encode_path "$p")"
          else
            binary_paths="$binary_paths $p"; binary_msg="$binary_msg $(encode_path "$p")"
          fi ;;
        *) one_side_paths="$one_side_paths $p"; one_side_msg="$one_side_msg $(encode_path "$p")" ;;
      esac
    done <"$classes"
    rm -f "$classes"
    # A conflicting submodule pointer (mode 160000 on a stage) is neither a file nor a directory the bot can judge: it
    # stays unmerged after staging. Refused before anything is staged (review on #1575).
    stages="$(git ls-files -u)" || { git cherry-pick --abort >/dev/null 2>&1 || true; echo "forward #$pr to $target: could not list the unmerged entries; nothing was pushed" >&2; exit 1; }
    if [[ $'\n'"$stages" == *$'\n160000 '* ]]; then
      owner_issue_no_pr "$pr" "$target" "$sha" "The cherry-pick conflicts on a submodule pointer, which the bot does not resolve." \
        "the cherry-pick conflicts on a submodule pointer"
      return 0
    fi
    if ! stage_pick_paths "$sha"; then
      git cherry-pick --abort >/dev/null 2>&1 || true
      echo "forward #$pr to $target: could not stage the fix's paths; nothing was pushed" >&2
      exit 1
    fi
    # A conflict that leaves nothing to commit (a deletion of a file the target modified: the target's content is
    # what the index holds, so there is no staged difference). An empty commit is never pushed (decision of 2026-12-15),
    # and no marker can be written for it, so the forward opens no PR: the owner is asked for the decision instead.
    if git diff --cached --quiet; then
      owner_issue_no_pr "$pr" "$target" "$sha" "The cherry-pick conflicts in a way that leaves no change to commit (for example, the fix deletes a file that \`$target\` has modified)." \
        "the conflict leaves nothing to commit"
      return 0
    fi
    git commit -q --no-verify -m "chore(release): forward #$pr to $target needs a person" \
      -m "The cherry-pick of $sha does not apply cleanly to $target. Each conflict is committed as it is: markers in${text_msg:- (none)}; binary, with the target's bytes and no markers${binary_msg:- (none)}; changed on one side only, with the side that has the file${one_side_msg:- (none)}. Paths are percent-encoded here (the PR body lists them as they are). Resolve them on this branch."
    status="conflict"
  fi
  if [ "$status" = clean ] && git diff --quiet "origin/$target" HEAD; then
    if [ "${#SKIPPED_NOTES[@]}" -gt 0 ]; then
      echo "forward #$pr to $target: nothing left once the other version's release notes are skipped"
    else
      echo "forward #$pr to $target: already there, skipped"
    fi
    return 0
  fi
  # Recheck just before publishing: the fix may have reached the target since the fetch above
  # (another forward, or a merge). A PR now would be empty, so none is pushed. This narrows the
  # window, it does not close it: see the issue on serializing forwards per target.
  git fetch --quiet --no-tags origin "+refs/heads/$target:refs/remotes/origin/$target"
  if fix_present "$target" "$sha"; then
    echo "forward #$pr to $target: already on $target (it landed while forwarding), no PR and no RC"
    return 0
  fi
  git push -q --force origin "HEAD:refs/heads/$branch"

  title="chore(release): forward #$pr to $target"
  body="Forwards #$pr, merged into \`$source\`, so \`$target\` gets the same fix (ADR 0030). The original is #$pr."
  if [ -n "$notes" ]; then
    body="$body

**Release notes.** \`$source\` changed its release notes, which exist only on the release branch. They came with the fix as written there (#529)."
  fi
  if [ -n "$docs_union" ]; then
    body="$body

**Docs.** Both sides changed an ADR in this fix's range, and the lines of both are kept (a union), in the order git's merge puts them. A person must judge the union before it merges, and it carries the needs-owner label. The bot's auto-merge (forward-auto.yml, forward-approve.sh) does not merge it; the App's approval workflow (release-pr-approve.yml) can still approve it, because its judge does not refuse unions yet (#1656)."
  fi
  if [ "${#SKIPPED_NOTES[@]}" -gt 0 ]; then
    skipped_line="$(for v in "${SKIPPED_NOTES[@]}"; do note_name "$v"; printf ', '; done)"
    # After the reset (picked_clean) the notes are on the branch again: the body must not say they are left out.
    left_out_text="the notes of ${skipped_line%, }, which belong to their own release line, not to \`$target\`."
    if [ "$picked_clean" = yes ]; then
      left_out_text="Still on \`$branch\`: $left_out_text A note of another version in the way could not be left out (below), so the reset put these back. Put each back to \`$target\`'s state, or remove it where \`$target\` has none."
    else
      left_out_text="Left out: $left_out_text"
    fi
    body="$body

**Release notes.** ${left_out_text}"
    if [ "$status" = "conflict" ] && [ -z "$collision" ] && [ -z "$picked_clean" ]; then
      body="$body When you resolve the conflict below, leave them out too: after the cherry-pick, restore those notes to \`$target\`'s state (or remove them where \`$target\` has none) before pushing."
    fi
  fi
  # A note in the way stops the leaving out: the notes after it in path order were never checked, and a clean pick keeps
  # none of what was left out before it (a conflicted pick commits those restores), so the person leaves every other
  # version's notes out by hand (review on #1558, round 27).
  if [ -n "$collision" ]; then
    body="$body

**Other versions' notes.** Leaving them out stopped at the note in the way below, so this branch may still carry notes of other versions (the ones named above, if any, were found before it; later ones were never checked). When you settle it, put every release note and changelog of a version other than \`${target#release/}\` back to \`$target\`'s state (or remove it where \`$target\` has none), except the one in the way, which you decide by hand."
  fi
  if [ -n "$collision" ]; then
    body="$body

**Release notes in the way.** Putting another version's notes back to \`$target\`'s state would drop \`$collision\`, which the fix changes, so they were not put back and this forward waits for a person. Decide by hand which of the two \`$target\` keeps."
  fi
  if [ "$status" = "conflict" ] && [ "$picked_clean" = yes ]; then
    body="$body

**Needs a person.** The cherry-pick of \`$sha\` applies to \`$target\`, but the notes above are in the way. This PR carries the pick as it applied, with those notes not put back. A person settles them on \`$branch\` and merges it. Until it merges, a forward PR into a release branch holds that version's promotion."
  elif [ "$status" = "conflict" ]; then
    body="$body

**Conflicts.** The cherry-pick of \`$sha\` does not apply cleanly to \`$target\`. ${text_paths:+This PR carries the pick with its conflict markers in:${text_paths}. }A person resolves them on \`$branch\` and merges it. Until it merges, a forward PR into a release branch holds that version's promotion."
    if [ -n "$binary_paths" ]; then
      body="$body

**Binary conflicts.** ${binary_paths# } have no markers: git keeps the target's bytes there, so they show no change in this PR. Before merging, compare each of those paths with the original fix and apply its change by hand on \`$branch\`."
    fi
    if [ -n "$one_side_paths" ]; then
      body="$body

**Changed on one side only.** ${one_side_paths# } conflict as a modify/delete (or add/delete): git keeps the side that still has the file, with no markers. Before merging, compare each with the original fix and decide whether the file belongs on \`$target\`; apply that decision by hand on \`$branch\`."
    fi
  fi
  # A conflict forward waits for a person, so it takes needs-owner (AGENTS.md). The
  # release App's token adds it, and a label from an App token raises `labeled`, so
  # needs-owner-notice.yml posts the notice: no call from here (review on #1558, round 26).
  labels=(--label no-landing)
  # A held ADR union waits for a person as a conflict does, so it takes the label too.
  if [ "$status" = conflict ] || [ -n "$docs_union" ]; then labels+=(--label needs-owner); fi
  url="$(gh pr create --repo "$GH_REPO" --base "$target" --head "$branch" --title "$title" "${labels[@]}" --body "$body")"
  echo "forward #$pr to $target: opened ($status)"
  # Two jobs that checked at the same moment can each open a forward of one fix to this line (#1561). Now that this one exists,
  # an older open forward into the line that makes the same change wins, and this newer PR is closed so it does not hold the
  # line's promotion after the other merges. A failed read leaves the PR open, as before.
  mine="${url##*/}"
  if [[ "$mine" =~ ^[0-9]+$ ]]; then
    older="$(sibling_pr_with_fix "$target" "$sha" "$mine")"
    if [ -n "$older" ]; then
      gh pr close --repo "$GH_REPO" "$mine" --delete-branch --comment "Closed: #$older already forwards the same change to \`$target\` (two forwards of one fix, #1561). It carries the fix; if it is closed unmerged, forward #$pr again." >/dev/null || true
      echo "forward #$pr to $target: #$older already forwards the same change; closed #$mine"
    fi
  fi
}

case "${1:-}" in
  targets)
    targets "${2:?usage: $0 targets SOURCE_BRANCH}"
    ;;
  forward)
    forward "${2:?}" "${3:?}" "${4:?}" "${5:?}"
    ;;
  all)
    pr="${2:?usage: $0 all PR SOURCE_BRANCH MERGE_SHA}"
    source="${3:?}"
    sha="${4:?}"
    # The lines are listed again after the forwards (#1560): a release line cut from develop while they ran is not in the first
    # list, and would start without the fix. A line already forwarded to is not forwarded again; one that has the fix (cut after
    # a forward merged) is skipped by the presence check. A line cut after this second listing still needs its fix by hand.
    # The listing is read into a variable first: the status of a process substitution is lost, so a listing that failed would
    # read as no targets and the run would pass having forwarded nothing.
    done_targets=" "
    for _ in 1 2; do
      listing="$(targets "$source")" || { echo "forward #$pr: the target lines could not be listed" >&2; exit 1; }
      while read -r target; do
        [ -n "$target" ] || continue
        case "$done_targets" in *" $target "*) continue ;; esac
        done_targets="$done_targets$target "
        forward "$pr" "$source" "$sha" "$target"
      done <<<"$listing"
    done
    ;;
  *)
    echo "usage: $0 targets SOURCE | forward PR SOURCE SHA TARGET | all PR SOURCE SHA" >&2
    exit 2
    ;;
esac
