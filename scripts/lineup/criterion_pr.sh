#!/bin/bash
# Refreshes the Criterion set (lineup-criterion.yml, monthly). When it differs from develop's, pushes it to
# bot/criterion-set as one commit on develop and writes a compare link to the job summary: a person opens the PR.
# When it matches develop again, the branch is deleted, so it never keeps an older set.
#
# Run from a clean checkout of develop, with git credentials that may push the branch. This script calls no `gh`.
# The branch is rebuilt from develop on every change, so a commit added to it by hand is replaced by the next one.
# criterion.py refuses an empty, cut off or much smaller answer, and the job fails before anything is pushed.
#
# CRITERION overrides the generator command, for the tests.
set -euo pipefail

cd "$(git rev-parse --show-toplevel)"
set_file=website/public/lineup/sets/criterion.json
branch=bot/criterion-set
title="chore(lineup): refresh the Criterion set"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
summary="${GITHUB_STEP_SUMMARY:-/dev/null}"

# Unquoted on purpose: the override carries its arguments.
${CRITERION:-scripts/lineup/criterion.py} | tee "$work/log"
if git diff --quiet -- "$set_file"; then
  echo "The set has not changed."
  # A failed lookup stops the run here, before anything is deleted.
  remote_head="$(git ls-remote --heads origin "$branch")"
  if [ -n "$remote_head" ]; then
    git push -q origin --delete "$branch"
    echo "The set matches develop again: deleted $branch." | tee -a "$summary"
  fi
  exit 0
fi
scripts/lineup/validate.sh
cp "$set_file" "$work/set.json"
git checkout -q -- "$set_file"

git checkout -q -B "$branch"
cp "$work/set.json" "$set_file"
git -c user.name="github-actions[bot]" -c user.email="41898282+github-actions[bot]@users.noreply.github.com" \
  commit -q -m "$title" -- "$set_file"
git push -q --force origin "HEAD:refs/heads/$branch"

# The names come from Wikidata, so they stay in a code block: nothing in one is a mention or a closing keyword.
repo="${GITHUB_REPOSITORY:-OWNER/REPO}"
{
  echo "### The Criterion set changed"
  echo
  echo "\`$branch\` now holds the new set as one commit on develop, and \`scripts/lineup/validate.sh\` passed."
  echo "[Compare $branch with develop](https://github.com/$repo/compare/develop...$branch) and, if it is right, open a"
  echo "PR from it into develop. Run \`scripts/lineup/validate.sh --live\` before merging."
  echo
  echo "What the generator wrote and left out:"
  echo
  echo "~~~~"
  cat "$work/log"
  echo "~~~~"
} | tee -a "$summary"
