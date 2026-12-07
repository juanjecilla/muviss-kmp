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
#     merge (the cherry-pick), gives exactly the commit's tree. A conflict, a
#     person's edit, an extra commit, and release notes the script left out all
#     fail that: the PR is then new code and waits for a person.
#
# The required checks are read by the workflow, not here, as back-merge.sh does.
# Only the forward PR's own commit is trusted, and it is checked against git
# objects rather than against the PR's title, body or commit messages.
set -euo pipefail

hold() { echo "hold: $*"; exit 0; }

# A commit is present locally, or (FORWARD_FETCH=1) fetched by its SHA. A SHA
# that is not a 40-digit hex is refused before it reaches git.
need_commit() {
  [[ "$1" =~ ^[0-9a-f]{40}$ ]] || return 1
  git cat-file -e "$1^{commit}" 2>/dev/null && return 0
  [ "${FORWARD_FETCH:-}" = 1 ] || return 1
  git fetch -q --no-tags origin "$1" 2>/dev/null || return 1
  git cat-file -e "$1^{commit}" 2>/dev/null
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
  local pr_json merge_sha login base
  pr_json="$(gh api "repos/$GH_REPO/pulls/$orig")" || hold "could not read the original #$orig"
  [ -n "$(jq -r '.merged_at // ""' <<<"$pr_json")" ] || hold "the original #$orig is not merged"
  base="$(jq -r '.base.ref' <<<"$pr_json")"
  [[ "$base" =~ ^(release|hotfix)/ ]] || hold "the original #$orig did not merge into a release or hotfix branch"
  login="$(jq -r '.user.login' <<<"$pr_json")"
  [[ "$login" != *"[bot]" ]] || hold "the original #$orig was opened by a bot"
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
  # against its first parent, applied to the forward commit's parent. A
  # conflict, or a tree other than that one, is not the original's change.
  local orig_parents orig_base out expected
  read -r -a orig_parents <<<"$(git rev-list --parents -n 1 "$merge_sha")"
  [ "${#orig_parents[@]}" -ge 2 ] || hold "the original's merge commit has no parent"
  orig_base="${orig_parents[1]}"
  out="$(git merge-tree --write-tree --merge-base="$orig_base" "$parent" "$merge_sha")" \
    || hold "the original does not apply cleanly to $parent (a conflict)"
  expected="${out%%$'\n'*}"
  [ "$expected" = "$(git rev-parse "$commit^{tree}")" ] \
    || hold "the forward commit is not the original's change on $parent (edited, or release notes left out)"

  echo merge
}

case "${1:-}" in
  decide) decide ;;
  *) echo "usage: $0 decide" >&2; exit 2 ;;
esac
