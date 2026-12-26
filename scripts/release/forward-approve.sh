#!/bin/bash
# The automatic approval of a forward PR (ADR 0030; #573). release-forward.yml
# opens `forward/pr-N-to-TARGET` as the release App, a cherry-pick of the merged
# fix #N into TARGET (develop, or a newer release/X.Y.Z). CodeRabbit skips
# App-authored PRs, so nothing approved it. .github/workflows/forward-auto.yml
# approves it as the approver App and merges it with a merge commit, and only
# when this script says `merge`. GitHub calls go through `gh`, which reads GH_REPO.
#
#   forward-approve.sh decide     one line: `merge`, `hold: <why>` or `ignore: <why>`
#                                 env: HEAD_REF BASE_REF AUTHOR SAME_REPO HEAD_SHA
#                                      TESTED_SHA APP_LOGIN APP_EMAIL GH_REPO REPO_OWNER
#                                      FORWARD_FETCH (1: fetch a missing commit by SHA)
#
#   forward-approve.sh verify     one line: `same` or `differs: <why>`; exit 2 when a
#                                 commit cannot be read. The tree rule alone, for a forward
#                                 already merged (release_approval.rb, #1608)
#                                 env: HEAD_SHA MERGE_SHA TARGET FORWARD_FETCH
#
# `decide` says `merge` only when the forward PR is the change of its original,
# and nothing else. Every check is one of these; each failure is a `hold`:
#
#   - the branch is forward/pr-N-to-TARGET, into exactly the base TARGET names,
#     from this repository, opened by the release App;
#   - the head is still the commit CI ran on (TESTED_SHA);
#   - the original #N is merged into a release or hotfix branch, was not opened
#     by a bot, and has a standing approval from the repository owner or CodeRabbit
#     (exact login and bot type; a later changes-request or dismissal voids it),
#     and no standing approval from anyone else (the release branches' ruleset asks
#     for no approval);
#   - the head is exactly one commit on top of the base, whose parent is an
#     ancestor of the base (so the PR's diff is that commit's diff), committed by
#     the release App (its author is the original's, as cherry-pick keeps it);
#   - recomputing the original's change on that parent, with git's three-way
#     merge (the cherry-pick) and forward-fix.sh's release-notes rules, gives
#     exactly the commit's tree. Those rules (#1209): a release note of another
#     version than the target line's is the parent's, and so is a conflict on it;
#     a note the target deleted takes the picked side. A note that cannot be put
#     back without dropping a path the original changes (a file at a path the
#     original made a directory, or the reverse) waits. Anything else that
#     conflicts, a person's edit, an extra commit, and a note kept or dropped
#     against those rules all fail that: the PR is then new code and waits for a
#     person.
#
# The required checks are read by the workflow, not here, as back-merge.sh does.
# Only the forward PR's own commit is trusted, and it is checked against git
# objects rather than against the PR's title, body or commit messages.
set -euo pipefail

hold() { echo "hold: $*"; exit 0; }

# Set by expected_tree: the tree forward-fix.sh would commit, or why it has none.
EXPECTED_TREE="" WHY=""

# A commit is present locally, or (FORWARD_FETCH=1) fetched by its SHA. A SHA
# that is not a 40-digit hex is refused before it reaches git.
need_commit() {
  [[ "$1" =~ ^[0-9a-f]{40}$ ]] || return 1
  git cat-file -e "$1^{commit}" 2>/dev/null && return 0
  [ "${FORWARD_FETCH:-}" = 1 ] || return 1
  git fetch -q --no-tags origin "$1" 2>/dev/null || return 1
  git cat-file -e "$1^{commit}" 2>/dev/null
}

# The release-notes rules of forward-fix.sh (#1209), mirrored so the expected tree
# is the one forward-fix.sh would commit. The paths are the same as its skip
# (grep) and its conflict resolution (the case globs in resolve_release_notes).
notes_re='^(fastlane/release-notes/v[^/]+/|docs/changelog/[^/]+\.md$)'

# forward-fix.sh's notes_version: sets NOTES_VERSION without a command
# substitution, which would strip a trailing LF from the stem (review on #1558, round 20).
NOTES_VERSION=""
notes_version() {
  NOTES_VERSION=""
  case "$1" in
    fastlane/release-notes/v*/*) NOTES_VERSION="${1#fastlane/release-notes/v}"; NOTES_VERSION="${NOTES_VERSION%%/*}" ;;
    docs/changelog/*.md) NOTES_VERSION="${1#docs/changelog/}"; NOTES_VERSION="${NOTES_VERSION%.md}" ;;
  esac
}

# A note of another version than WANT's line, which forward-fix.sh drops on that
# line. develop (WANT empty) takes every version, so nothing is dropped there.
is_other_version_note() { # PATH WANT
  [ -n "$2" ] || return 1
  [[ "$1" =~ $notes_re ]] || return 1
  notes_version "$1"
  [ "$NOTES_VERSION" != "$2" ]
}

is_release_notes_glob() {
  case "$1" in fastlane/release-notes/*|docs/changelog/*.md) return 0 ;; *) return 1 ;; esac
}

# The index forward-fix.sh's merge is written into, when a path is not the tree's.
index_git() { GIT_INDEX_FILE="$FA_INDEX" git "$@"; }

# Puts PATH in the index as REV has it, or removes it where REV does not. Only a
# file is put back: where REV has a directory at PATH (a pick that replaced a
# notes directory with a file), the file is removed and the directory's files
# come back on their own, as each is listed too. A tree entry in the index is
# not a directory (review on #1558, round 19). --replace lets a file take the
# place of a directory the pick added, and the reverse.
take_from() { # REV PATH
  local mode type blob entry
  entry="$(git ls-tree "$1" -- "$2")" || return 1
  read -r mode type blob _ <<<"$entry"
  if [ -z "$entry" ] || [ "$type" = tree ]; then
    index_git update-index --force-remove -- "$2"
  else
    index_git update-index --add --replace --cacheinfo "$mode" "$blob" "$2"
  fi
}

# Lists the temporary index's entries under PATHSPEC, NUL-separated, into the
# file LIST. Fails when the index cannot be read: a failed read must not look
# like no entry (review on #1558, round 24). A command substitution would drop
# the NULs, so the list goes to a file.
index_list() { # LIST PATHSPEC
  index_git --literal-pathspecs ls-files -z -- "$2" >"$1"
}

# 0 when the temporary index has an entry named exactly PATH, not only files
# under a directory PATH; 1 when it has none; 2 when the index cannot be read.
index_has() { # PATH
  local rec list rc=1
  list="$(mktemp)" || return 2
  if ! index_list "$list" "$1"; then rm -f "$list"; return 2; fi
  while IFS= read -r -d '' rec; do
    [ "$rec" = "$1" ] && { rc=0; break; }
  done <"$list"
  rm -f "$list"
  return "$rc"
}

# forward-fix.sh's notes_collision, on the temporary index: true (WHY set) when
# putting PATH back as REV has it would drop an entry that is not another
# version's note. A file (or gitlink) REV has at PATH replaces what the merge put under PATH/,
# and a file or directory there replaces a file the merge put at a parent
# directory. forward-fix.sh leaves such a forward to a person, so it is held
# (review on #1558, round 22). An index that cannot be read holds the forward
# too (WHY says so): nothing is known about what putting PATH back would drop
# (review on #1558, round 24).
notes_collision() { # REV PATH WANT
  local entry kind rec dir="$2" list has dropped=""
  # The entry's type is read from the tree, not from the object it names: a
  # gitlink (mode 160000) names a commit this repository does not have, so
  # `cat-file -t` fails on it and the check used to be skipped. Every entry that
  # is not a directory replaces what the merge put under PATH/, a gitlink as a
  # file does (review on #1558, round 25). A failed read holds the forward.
  entry="$(git ls-tree "$1" -- "$2")" || { WHY="could not read $2 in $1"; return 0; }
  [ -n "$entry" ] || return 1
  read -r _ kind _ <<<"$entry"
  if [ "$kind" != tree ]; then
    list="$(mktemp)" || { WHY="could not read the index under $2"; return 0; }
    if ! index_list "$list" "$2/"; then
      rm -f "$list"
      WHY="could not read the index under $2"
      return 0
    fi
    while IFS= read -r -d '' rec; do
      is_other_version_note "$rec" "$3" && continue
      dropped="$rec"; break
    done <"$list"
    rm -f "$list"
    if [ -n "$dropped" ]; then
      WHY="putting back another version's note $2 would drop $dropped, which the original changes"
      return 0
    fi
  fi
  while [[ "$dir" == */* ]]; do
    dir="${dir%/*}"
    has=0
    index_has "$dir" || has=$?
    if [ "$has" = 2 ]; then
      WHY="could not read the index at $dir"
      return 0
    fi
    if [ "$has" = 0 ] && ! is_other_version_note "$dir" "$3"; then
      WHY="putting back another version's note $2 would drop $dir, which the original changes"
      return 0
    fi
  done
  return 1
}

# Builds, in a temporary index, the tree forward-fix.sh commits for PICK onto
# PARENT (the forward commit's parent, the target as it was when forwarded).
build_expected() { # PARENT BASE PICK WANT
  local parent="$1" base="$2" pick="$3" want="$4" out rc=0 tree="" path p notes restored=yes
  # NUL-separated, as the producer reads paths: a line list C-quotes a name with a
  # quote or a non-ASCII byte, which no note rule below would recognise (review on
  # #1558, round 29; #1628). With -z the tree comes first, then each conflicted
  # path, each ending in NUL. A file, since a command substitution drops NULs.
  local conflicted=() rec first=yes
  out="$(mktemp)" || { WHY="could not list the merge of the original"; return 1; }
  git merge-tree -z --write-tree --name-only --no-messages --merge-base="$base" "$parent" "$pick" >"$out" || rc=$?
  if [ "$rc" -le 1 ]; then
    while IFS= read -r -d '' rec; do
      if [ "$first" = yes ]; then tree="$rec"; first=""; else conflicted+=("$rec"); fi
    done <"$out"
  fi
  rm -f "$out"
  [ "$rc" -le 1 ] || { WHY="the original does not merge onto $parent"; return 1; }
  [[ "$tree" =~ ^[0-9a-f]{40}$ ]] || { WHY="the merge of the original gave no tree"; return 1; }
  # A clean merge lists no paths after the tree.
  [ "$rc" = 1 ] || conflicted=()

  index_git read-tree "$tree" || { WHY="could not read the merged tree"; return 1; }
  # An ADR that both sides changed is a union in forward-fix.sh, which this check does not take: the approval
  # would then be a judgement the release check (release_approval.rb) does not make the same way, so it is held
  # for a person (decision 2026-12-21; the follow-up issue covers approving unions later). Only the note rules
  # above and below settle a conflict here.
  for path in ${conflicted[@]+"${conflicted[@]}"}; do
    [ -n "$path" ] || continue
    if [[ "$path" =~ ^docs/adr/[^/]+\.md$ ]] && ! is_other_version_note "$path" "$want"; then
      WHY="the original changes $path, which both sides amended as a union: a person judges it"
      return 1
    fi
  done
  # A conflict is settled as forward-fix.sh settles it: another version's note
  # is the parent's (skip_other_version_notes), a note the target deleted and the
  # pick changed takes the picked side (resolve_release_notes, a DU conflict).
  for path in ${conflicted[@]+"${conflicted[@]}"}; do
    [ -n "$path" ] || continue
    if is_other_version_note "$path" "$want"; then
      ! notes_collision "$parent" "$path" "$want" || return 1
      take_from "$parent" "$path" || { WHY="could not restore $path"; return 1; }
    elif is_release_notes_glob "$path" && ! git cat-file -e "$parent:$path" 2>/dev/null \
      && git cat-file -e "$base:$path" 2>/dev/null && git cat-file -e "$pick:$path" 2>/dev/null; then
      take_from "$pick" "$path" || { WHY="could not take $path from the original"; return 1; }
    else
      WHY="the original conflicts on $path, which forward-fix.sh does not resolve (a person resolves it)"
      return 1
    fi
  done

  # Every other version's note is the parent's, whether the pick changed it, added
  # it, or removed it: skip_other_version_notes restores it wherever it differs. NUL-separated,
  # as forward-fix.sh reads them: a quoted name is C-quoted in a line list (review on #1558, round 17). A file, so that a
  # listing that fails holds the forward: read as "no notes", it would leave the merge's own in the expected tree (#1590).
  notes="$(mktemp)" || { WHY="could not list the files of the merge and its target"; return 1; }
  # pipefail (set above) carries a failure of either listing past the sort.
  if ! { git ls-tree -r -z --name-only "$tree" && git ls-tree -r -z --name-only "$parent"; } | sort -zu >"$notes"; then
    rm -f "$notes"
    WHY="could not list the files of the merge and its target"
    return 1
  fi
  while IFS= read -r -d '' p; do
    is_other_version_note "$p" "$want" || continue
    ! notes_collision "$parent" "$p" "$want" || { restored=no; break; }
    take_from "$parent" "$p" || { WHY="could not restore $p"; restored=no; break; }
  done <"$notes"
  rm -f "$notes"
  [ "$restored" = yes ] || return 1

  EXPECTED_TREE="$(index_git write-tree)" || { WHY="could not write the expected tree"; return 1; }
}

# Sets EXPECTED_TREE, or WHY and a non-zero status.
expected_tree() { # PARENT BASE PICK WANT
  local rc=0
  FA_INDEX="$(git rev-parse --git-dir)/forward-approve.$$.index"
  build_expected "$@" || rc=$?
  rm -f "$FA_INDEX"
  return "$rc"
}

decide() {
  if ! [[ "${HEAD_REF:-}" =~ ^forward/pr-([0-9]+)-to-(develop|release-[0-9]+\.[0-9]+\.[0-9]+)$ ]]; then
    echo "ignore: not a forward branch"; return
  fi
  local orig="${BASH_REMATCH[1]}" target="${BASH_REMATCH[2]}" expect
  if [ "$target" = develop ]; then expect=develop; else expect="release/${target#release-}"; fi

  [ "${SAME_REPO:-}" = true ] || hold "the branch is in a fork"
  [ -n "${APP_LOGIN:-}" ] && [ "${AUTHOR:-}" = "$APP_LOGIN" ] \
    || hold "not opened by the release App"
  [ "${BASE_REF:-}" = "$expect" ] || hold "the branch forwards to $expect, but the PR is into ${BASE_REF:-nothing}"
  [ -n "${TESTED_SHA:-}" ] && [ "${HEAD_SHA:-}" = "$TESTED_SHA" ] \
    || hold "the head moved after CI ran on it"

  # The original, from GitHub's API: a merged fix, into a release or hotfix
  # branch, that a person (not a bot) opened and that was approved.
  local pr_json merge_sha login type base
  pr_json="$(gh api "repos/$GH_REPO/pulls/$orig")" || hold "could not read the original #$orig"
  [ -n "$(jq -r '.merged_at // ""' <<<"$pr_json")" ] || hold "the original #$orig is not merged"
  base="$(jq -r '.base.ref' <<<"$pr_json")"
  [[ "$base" =~ ^(release|hotfix)/ ]] || hold "the original #$orig did not merge into a release or hotfix branch"
  login="$(jq -r '.user.login // ""' <<<"$pr_json")"
  type="$(jq -r '.user.type // ""' <<<"$pr_json")"
  # GitHub gives a null user for a deleted account. Unknown, it could be a bot, or the approver of its own fix (#1590).
  [ -n "$login" ] || hold "the author of the original #$orig is not known"
  [[ "$login" != *"[bot]" && "$type" != Bot ]] || hold "the original #$orig was opened by a bot"
  merge_sha="$(jq -r '.merge_commit_sha // ""' <<<"$pr_json")"
  # An approval by the original's own author is not a review of it.
  # Only the repository owner (a User) or CodeRabbit (its exact bot login, a Bot)
  # approves a fix on the owner's behalf. A reviewer's standing state is its last
  # decisive review: a later CHANGES_REQUESTED or a dismissal voids it. Any other
  # reviewer whose standing state is an approval holds the PR for a person.
  local reviews counts trusted other
  reviews="$(gh api --paginate "repos/$GH_REPO/pulls/$orig/reviews" \
    --jq '.[] | {state, login: .user.login, type: .user.type}')" \
    || hold "could not read the reviews of #$orig"
  counts="$(printf '%s\n' "$reviews" | jq -rs --arg owner "${REPO_OWNER:-}" --arg author "$login" '
    def trusted: (.login == $owner and .type == "User") or (.login == "coderabbitai[bot]" and .type == "Bot");
    [ .[] | select(.state == "APPROVED" or .state == "CHANGES_REQUESTED" or .state == "DISMISSED")
          | select(.login != $author) ]
    | group_by([.login, .type]) | map(last)
    | "\([.[] | select(trusted and .state == "APPROVED")] | length) \([.[] | select((trusted | not) and .state == "APPROVED")] | length)"')" \
    || hold "could not read the reviews of #$orig"
  read -r trusted other <<<"$counts"
  [ "$other" = 0 ] || hold "the original #$orig has a standing approval from someone other than the owner or CodeRabbit"
  [ "$trusted" -gt 0 ] || hold "the original #$orig has no standing approval from the owner or CodeRabbit"

  # The change itself, from git objects.
  need_commit "$merge_sha" || hold "could not read the original's merge commit $merge_sha"
  git cat-file -e "origin/$expect^{commit}" 2>/dev/null || hold "could not read origin/$expect"
  need_commit "${HEAD_SHA:-}" || hold "could not read the forward branch's commit"

  local commits count commit parents parent
  commits="$(git rev-list "origin/$expect..$HEAD_SHA")" || hold "could not list the commits of the forward branch"
  count="$(grep -c . <<<"$commits" || true)"
  [ "$count" = 1 ] || hold "the branch has $count commits beyond $expect, not one; a person pushed to it"
  commit="$commits"
  read -r -a parents <<<"$(git rev-list --parents -n 1 "$commit")"
  [ "${#parents[@]}" = 2 ] || hold "the forward commit is a merge or a root commit"
  parent="${parents[1]}"
  git merge-base --is-ancestor "$parent" "origin/$expect" \
    || hold "the forward commit does not sit on the current $expect"

  # The author stays the original's (cherry-pick keeps it); the committer is the App.
  [ -n "${APP_EMAIL:-}" ] && [ "$(git log -1 --format='%ce' "$commit")" = "$APP_EMAIL" ] \
    || hold "the forward commit was not committed by the release App"

  # Git's cherry-pick, as forward-fix.sh runs it: the original's change, taken
  # against its first parent, applied to the forward commit's parent, then the
  # release-notes rules. A conflict forward-fix.sh cannot settle, or a tree other
  # than that one, is not the original's change.
  local want=""
  [ "$target" = develop ] || want="${target#release-}"
  is_original_change "$commit" "$parent" "$merge_sha" "$want" || hold "$WHY"

  echo merge
}

# True when COMMIT's tree is the original's change (MERGE against its first parent)
# applied to PARENT. Otherwise WHY says what differs.
is_original_change() { # COMMIT PARENT MERGE WANT
  local orig_parents
  read -r -a orig_parents <<<"$(git rev-list --parents -n 1 "$3")"
  [ "${#orig_parents[@]}" -ge 2 ] || { WHY="the original's merge commit has no parent"; return 1; }
  expected_tree "$2" "${orig_parents[1]}" "$3" "$4" || return 1
  [ "$EXPECTED_TREE" = "$(git rev-parse "$1^{tree}")" ] && return 0
  WHY="the forward commit is not the original's change on $2, with the release notes as forward-fix.sh leaves them (edited, or a note kept or dropped otherwise)"
  return 1
}

# The tree rule alone, on pinned commits (#1608). Everything else decide checks is
# the caller's (release_approval.rb). A commit that cannot be read is an error, not
# a verdict.
verify() {
  local want="" parents
  case "${TARGET:-}" in
    develop) ;;
    release/*) want="${TARGET#release/}" ;;
    *) echo "verify: TARGET is neither develop nor a release branch" >&2; exit 2 ;;
  esac
  if ! need_commit "${MERGE_SHA:-}" || ! need_commit "${HEAD_SHA:-}"; then
    echo "verify: a commit could not be read" >&2
    exit 2
  fi
  read -r -a parents <<<"$(git rev-list --parents -n 1 "$HEAD_SHA")"
  [ "${#parents[@]}" = 2 ] || { echo "differs: the forward commit is a merge or a root commit"; return; }
  if is_original_change "$HEAD_SHA" "${parents[1]}" "$MERGE_SHA" "$want"; then echo same; else echo "differs: $WHY"; fi
}

case "${1:-}" in
  decide) decide ;;
  verify) verify ;;
  *) echo "usage: $0 decide|verify" >&2; exit 2 ;;
esac
