#!/usr/bin/env bash
# Posts the `needs-owner` notice on one issue or PR, at most once (#needs-owner label).
#   GH_TOKEN, REPO (owner/name), OWNER (the repository owner's login), NUMBER (issue or PR number)
#
# The comment is posted by github-actions[bot], so GitHub notifies the owner on the @-mention.
# The hidden marker makes a second run (a re-label, a retry) a no-op. Only fixed text and the
# owner's login are written: no issue or PR title, body or branch name ever reaches this script.
# Agents do not run this; the workflow `.github/workflows/needs-owner-notice.yml` does, and a
# workflow that adds the label itself must call it too (GITHUB_TOKEN events trigger nothing).
set -euo pipefail

MARKER='<!-- needs-owner-notice -->'
: "${GH_TOKEN:?GH_TOKEN is required}" "${REPO:?REPO is required}" "${OWNER:?OWNER is required}" "${NUMBER:?NUMBER is required}"
case "$NUMBER" in
  '' | *[!0-9]*)
    echo "::error::NUMBER must be a number, got '${NUMBER}'" >&2
    exit 1
    ;;
esac
case "$OWNER" in
  *[!A-Za-z0-9-]*)
    echo "::error::OWNER must be a GitHub login" >&2
    exit 1
    ;;
esac

# The label may have been removed after the labeled event that started this run: post only while
# the item still waits on the owner.
labels="$(gh api --paginate "repos/${REPO}/issues/${NUMBER}/labels" --jq '.[].name')"
if ! grep -qx 'needs-owner' <<<"$labels"; then
  echo "#${NUMBER} no longer has needs-owner; nothing to post"
  exit 0
fi

# Only the notice this script posts counts: GITHUB_TOKEN posts as github-actions[bot]. A human
# who quotes the marker must not suppress the owner's first notice.
comments="$(gh api --paginate "repos/${REPO}/issues/${NUMBER}/comments" \
  --jq '.[] | select(.user.login == "github-actions[bot]") | .body')"
case "$comments" in
  *"$MARKER"*)
    echo "needs-owner notice already posted on #${NUMBER}"
    exit 0
    ;;
esac

body="${MARKER}
@${OWNER} this item is waiting on you: a manual review, a manual run, or a device or account step.
Open items: https://github.com/${REPO}/issues?q=is%3Aopen+label%3Aneeds-owner"

gh api -X POST "repos/${REPO}/issues/${NUMBER}/comments" -f body="$body" >/dev/null
echo "posted needs-owner notice on #${NUMBER}"
