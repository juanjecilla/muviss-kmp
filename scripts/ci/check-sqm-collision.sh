#!/bin/bash
# CI check (#1186): a core/database migration number this change adds must not be claimed by another
# open PR. Reuses the shape of check-migration-order.sh (#727), which orders supabase/migrations
# timestamps and does not read the .sqm chain.
#
# verifyMigrations cannot see two open PRs that both add N.sqm: each branch is green on its own, and
# the clash shows only when the second one merges. This is the PR-time half of that check.
#
# A claim is a file an open PR (any base, drafts included) adds or renames to under DIR whose basename
# is exactly N.sqm. Matching is by the whole basename, so 3.sqm, 30.sqm and 300.sqm never alias.
#   - Same path and same blob: the same migration carried by a stacked branch. Not a collision.
#   - Anything else: a collision. The PR with the higher number fails and names the other. The lower
#     number, which opened first (CLAUDE.md, "claim the number when the branch opens"), gets a warning
#     instead, so when both are pushed to only the later one goes red.
#
# A change that adds no numbered migration makes no API call. When it does, a failed API call is
# retried, then fails the check: a partial listing could hide a claim, so it is never read as clear.
#
# Usage: scripts/ci/check-sqm-collision.sh --repo OWNER/NAME --pr NUMBER --base-sha SHA --head-sha SHA
# Env:   GH             the gh binary (default: gh; GH_TOKEN must allow reading pull requests)
#        GH_RETRY_DELAY seconds between attempts (default: 3)
set -euo pipefail

DIR="core/database/src/commonMain/sqldelight/com/codingpit/muviss/core/database"
GH="${GH:-gh}"
DELAY="${GH_RETRY_DELAY:-3}"
REPO=""; PR=""; BASE_SHA=""; HEAD_SHA=""

while [ $# -gt 0 ]; do
  case "$1" in
    --repo) REPO="${2:-}"; shift 2 ;;
    --pr) PR="${2:-}"; shift 2 ;;
    --base-sha) BASE_SHA="${2:-}"; shift 2 ;;
    --head-sha) HEAD_SHA="${2:-}"; shift 2 ;;
    *) echo "::error::unknown argument: $1" >&2; exit 2 ;;
  esac
done
if ! [[ "$REPO" =~ ^[^/]+/[^/]+$ && "$PR" =~ ^[0-9]+$ && -n "$BASE_SHA" && -n "$HEAD_SHA" ]]; then
  echo "usage: $0 --repo OWNER/NAME --pr NUMBER --base-sha SHA --head-sha SHA" >&2
  exit 2
fi
for sha in "$BASE_SHA" "$HEAD_SHA"; do
  git rev-parse --verify -q "$sha^{commit}" >/dev/null \
    || { echo "::error::$sha is not a commit in this checkout; fetch with fetch-depth: 0"; exit 1; }
done

# Migrations this change adds: added since the merge base, not already on the base (#727).
base_files="$(git ls-tree --name-only "$BASE_SHA" -- "$DIR/")"
# --no-renames reports a move as a delete plus an add, so its destination (a new number) is an added path.
added="$(git diff --no-renames --name-only --diff-filter=A "$BASE_SHA...$HEAD_SHA" -- "$DIR/")"
mine_paths=(); mine_names=(); mine_blobs=(); taken_on_base=0
while IFS= read -r path; do
  [ -n "$path" ] || continue
  name="${path##*/}"
  [[ "$name" =~ ^[0-9]+\.sqm$ ]] || continue
  blob="$(git rev-parse --verify -q "$HEAD_SHA:$path")" \
    || { echo "::error::cannot read $path at $HEAD_SHA"; exit 1; }
  # The base already has this path (#1280). The same blob is a stacked branch's copy of a migration
  # already merged, which is fine. A different blob means the base took the number with another
  # migration, so this change forks it: a collision the open-PR listing below cannot see.
  if grep -qxF -- "$path" <<<"$base_files"; then
    base_blob="$(git rev-parse --verify -q "$BASE_SHA:$path")" \
      || { echo "::error::cannot read $path at $BASE_SHA"; exit 1; }
    if [ "$base_blob" != "$blob" ]; then
      echo "::error::$path is already on the base with different content: the base took ${name%.sqm}.sqm with another migration. Renumber this migration to one the base does not have (CLAUDE.md, Migrations)."
      taken_on_base=1
    fi
    continue
  fi
  mine_paths+=("$path"); mine_names+=("$name"); mine_blobs+=("$blob")
done <<<"$added"

# A number the base took with other content fails here, before any API call: no open PR can make it right.
if [ "$taken_on_base" -eq 1 ]; then exit 1; fi

if [ "${#mine_paths[@]}" -eq 0 ]; then
  echo "ok: this change adds no numbered migration"
  exit 0
fi

# gh api with retries. Output is the raw paginated JSON; a failure after the last attempt returns 1.
gh_json() {
  local attempt out
  for attempt in 1 2 3; do
    if out="$("$GH" api --paginate "$1")"; then
      printf '%s\n' "$out"
      return 0
    fi
    [ "$attempt" -lt 3 ] && sleep "$DELAY"
  done
  return 1
}

if ! pulls="$(gh_json "repos/$REPO/pulls?state=open&per_page=100")"; then
  echo "::error::could not list open pull requests from GitHub after 3 attempts, so a migration number cannot be checked. Re-run this job."
  exit 1
fi
numbers="$(jq -r '.[].number' <<<"$pulls")" \
  || { echo "::error::the open pull request listing did not parse. Re-run this job."; exit 1; }

failed=0
for other in $numbers; do
  [ "$other" = "$PR" ] && continue
  if ! files="$(gh_json "repos/$REPO/pulls/$other/files?per_page=100")"; then
    echo "::error::could not list the files of open pull request #$other from GitHub after 3 attempts, so $DIR's migration numbers cannot be checked against it. Re-run this job."
    exit 1
  fi
  # GitHub stops listing a PR's files at 3000. A listing that reaches it may omit a claim: fail closed.
  listed="$(jq -s 'add | length' <<<"$files")" \
    || { echo "::error::the files of open pull request #$other did not parse. Re-run this job."; exit 1; }
  if [ "$listed" -ge 3000 ]; then
    echo "::error::open pull request #$other lists 3000 or more files, the most GitHub returns, so $DIR's migration numbers cannot be checked against it. Split that pull request or check its migrations by hand."
    exit 1
  fi
  # Added or renamed only: a removed file claims nothing. Paths are compared whole.
  claims="$(jq -r --arg dir "$DIR/" '.[]
      | select(.status == "added" or .status == "renamed")
      | select(.filename | startswith($dir))
      | [.filename, .sha] | @tsv' <<<"$files")" \
    || { echo "::error::the files of open pull request #$other did not parse. Re-run this job."; exit 1; }

  while IFS=$'\t' read -r fname fblob; do
    [ -n "$fname" ] || continue
    fname_base="${fname##*/}"
    for i in "${!mine_paths[@]}"; do
      [ "$fname_base" = "${mine_names[$i]}" ] || continue
      if [ "$fname" = "${mine_paths[$i]}" ] && [ "$fblob" = "${mine_blobs[$i]}" ]; then
        echo "ok: ${mine_names[$i]} is also on open pull request #$other unchanged (a stacked branch carries it)"
        continue
      fi
      if [ "$other" -lt "$PR" ]; then
        echo "::error::$DIR/${mine_names[$i]} is claimed by open pull request #$other ($fname), which opened first. Renumber this migration to one no open pull request claims (CLAUDE.md, Migrations)."
        failed=1
      else
        echo "::warning::$DIR/${mine_names[$i]} is also claimed by open pull request #$other ($fname), which opened later. This pull request claimed the number first, so pull request #$other is the one to renumber if the two collide."
      fi
    done
  done <<<"$claims"
done

if [ "$failed" -eq 0 ]; then
  echo "ok: no migration number this change adds is claimed by another open pull request"
fi
exit "$failed"
