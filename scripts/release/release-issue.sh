#!/bin/bash
# The per-version milestone and "Release X.Y.Z" issue (ADR 0030), used by
# .github/workflows/release-train.yml and release-promote.yml. The issue's
# marker is the version's state; the schedule and the arithmetic live in
# fastlane/release_stages.rb. GitHub calls go through `gh`, which reads GH_REPO.
#
#   release-issue.sh labels              create the release and release-blocker labels
#   release-issue.sh plan                the train's stagger decision, as JSON
#   release-issue.sh cut-date X.Y.Z      the first commit date on release/X.Y.Z past develop
#   release-issue.sh cut-in-slot DATE    the version a slot already cut, or nothing (#1169, #1249, #1250)
#   release-issue.sh ensure X.Y.Z [CUT [SLOT]]  milestone + issue, once (CUT defaults to today, UTC; SLOT is the
#                                        train slot the version was cut for, #1249)
#   release-issue.sh adopt X.Y.Z         the issue for a release branch the train did not cut (#1178)
set -euo pipefail
cd "$(dirname "$0")/../.." || exit 1

STAGES=fastlane/release_stages.rb

labels() {
  gh label create release --color 0E8A16 --description "A staged release's tracking issue (ADR 0030)" --force >/dev/null
  gh label create release-blocker --color B60205 --description "Holds the next staged release step (ADR 0030)" --force >/dev/null
}

plan() {
  local open issues input
  open="$(git ls-remote --heads origin 'release/*' | sed -n 's#.*refs/heads/release/##p')"
  issues="$(gh issue list --label release --state all --limit 500 --json title,body)"
  input="$(mktemp)"
  # The issue list goes on stdin: one environment string is capped (128 KiB on Linux) and the list has every body.
  printf '%s' "$issues" | OPEN="$open" ruby -rjson -e '
    open = ENV["OPEN"].to_s.split("\n").reject(&:empty?)
    puts JSON.generate("open" => open, "issues" => JSON.parse(STDIN.read))
  ' >"$input"
  ruby "$STAGES" plan "$input"
  rm -f "$input"
}

# The slot each release branch records: its first commit's Muviss-Release-Slot trailer (#1250), as "X.Y.Z DATE"
# lines. A branch the train cut has it; a hand cut does not. Only branches with a slot print. A branch that cannot be
# read fails the lookup (exit 1): skipping it would let the train adopt a slot's own cut (#1336 review).
branch_slots() {
  local v log slot versions
  versions="$(git ls-remote --heads origin 'release/*' | sed -n 's#.*refs/heads/release/##p')" || { echo "cannot list the release branches" >&2; return 1; }
  while read -r v; do
    [ -n "$v" ] || continue
    git fetch --quiet origin "release/$v" 2>/dev/null || { echo "cannot read release/$v" >&2; return 1; }
    log="$(git log --format='%(trailers:key=Muviss-Release-Slot,valueonly)' "origin/develop..FETCH_HEAD" 2>/dev/null)" || { echo "cannot read the log of release/$v" >&2; return 1; }
    slot="$(printf '%s\n' "$log" | sed -n '/./{p;q;}')"
    [ -z "$slot" ] || echo "$v $slot"
  done <<<"$versions"
}

# The version whose release issue, or whose branch, was cut for the slot on DATE (YYYY-MM-DD), or nothing. A late
# scheduled run or a manual dispatch uses it to see that the slot was cut already (#1169). A branch that records the
# slot counts even with no issue: a retry after a failed issue creation (#1250).
cut_in_slot() {
  local issues branches input version
  issues="$(gh issue list --label release --state all --limit 500 --json title,body)"
  branches="$(branch_slots)" || return 1
  input="$(mktemp)"
  # The issue list goes on stdin, as in plan: an environment string is capped.
  printf '%s' "$issues" | BRANCHES="$branches" ruby -rjson -e '
    branches = {}
    ENV["BRANCHES"].to_s.each_line { |line| version, slot = line.split; branches[version] = slot if version && slot }
    puts JSON.generate("issues" => JSON.parse(STDIN.read), "branches" => branches)
  ' >"$input"
  version="$(ruby "$STAGES" cut-in-slot "$input" "$1")"
  rm -f "$input"
  [ -z "$version" ] || echo "$version"
}

cut_date() {
  local date
  date="$(git log --reverse --format=%cs "origin/develop..origin/release/$1" | sed -n 1p)"
  echo "${date:-$(date -u +%F)}"
}

ensure_milestone() {
  local version="$1" number
  number="$(gh api --paginate "repos/$GH_REPO/milestones?state=all&per_page=100" --jq ".[] | select(.title == \"$version\") | .number")"
  # One line at most: a milestone title is unique, and "$(...)" keeps the first line only.
  number="${number%%$'\n'*}"
  if [ -z "$number" ]; then
    gh api -X POST "repos/$GH_REPO/milestones" -f title="$version" >/dev/null
    echo "created milestone $version"
  fi
}

# Writes the issue once. SLOT is the train slot the version was cut for (#1249); ADOPTED is "adopted" for a branch
# the train did not cut (#1178), which records no slot.
ensure_issue() {
  local version="$1" cut="$2" slot="$3" adopted="$4" title body existing
  title="Release $version"
  existing="$(gh issue list --label release --state all --limit 500 --json title --jq '.[].title')"
  if printf '%s\n' "$existing" | grep -qxF "$title"; then
    echo "$title exists"
    return 0
  fi
  ensure_milestone "$version"
  body="$(mktemp)"
  ruby "$STAGES" render "$version" "$cut" "$slot" "$adopted" >"$body"
  gh issue create --title "$title" --label release --milestone "$version" --body-file "$body" >/dev/null
  rm -f "$body"
  echo "created $title (cut $cut)"
}

# A cut: CUT defaults to today (UTC). The train passes its slot, so the issue records the slot it is the cut of.
ensure() {
  local version="$1" cut="${2:-}" slot="${3:-}"
  [ -n "$cut" ] || cut="$(date -u +%F)"
  ensure_issue "$version" "$cut" "$slot" ""
}

# A release branch the train did not cut (a hand cut, or one whose issue never landed): dated from its first commit,
# and marked adopted so it is never read as a slot's cut (#1178).
adopt() {
  local version="$1" cut
  cut="$(cut_date "$version")"
  ensure_issue "$version" "$cut" "" adopted
}

case "${1:-}" in
  labels) labels ;;
  plan) plan ;;
  cut-date) cut_date "${2:?usage: $0 cut-date X.Y.Z}" ;;
  cut-in-slot) cut_in_slot "${2:?usage: $0 cut-in-slot DATE}" ;;
  ensure) ensure "${2:?usage: $0 ensure X.Y.Z [CUT [SLOT]]}" "${3:-}" "${4:-}" ;;
  adopt) adopt "${2:?usage: $0 adopt X.Y.Z}" ;;
  *) echo "usage: $0 labels | plan | cut-date X.Y.Z | cut-in-slot DATE | ensure X.Y.Z [CUT [SLOT]] | adopt X.Y.Z" >&2; exit 2 ;;
esac
