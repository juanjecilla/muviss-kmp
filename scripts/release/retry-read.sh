#!/bin/bash
# Runs a READ command again when GitHub answers it with a secondary rate limit or a
# 5xx, and prints its output once it succeeds (#1584). The approval workflow's own
# `gh api` reads go through it, as fastlane/release_approval.rb's do in Cli#read; the
# two follow the same rule. Never put a write behind it: a repeated write can act twice.
#
#   retry-read.sh gh api repos/OWNER/REPO/pulls/1
#
# Any other failure is not retried. When the retries, or APPROVAL_RETRY_DEADLINE
# (epoch seconds, one deadline for the whole step), run out, it says so in the job
# summary and exits with the command's own status, so the caller fails closed.
set -euo pipefail

[ "$#" -gt 0 ] || { echo "usage: $0 COMMAND [ARG...]" >&2; exit 2; }

now="$(date +%s)"
deadline="${APPROVAL_RETRY_DEADLINE:-$((now + 120))}"
[[ "$deadline" =~ ^[0-9]+$ ]] || deadline="$((now + 120))"
err="$(mktemp)"
trap 'rm -f "$err"' EXIT

for delay in 5 20 60 end; do
  status=0
  out="$("$@" 2>"$err")" || status=$?
  if [ "$status" = 0 ]; then
    printf '%s\n' "$out"
    exit 0
  fi
  if ! grep -qiE 'secondary rate limit|\(HTTP (429|5[0-9][0-9])\)' "$err"; then
    cat "$err" >&2
    exit "$status"
  fi
  [ "$delay" != end ] && [ "$(($(date +%s) + delay))" -le "$deadline" ] || break
  sleep "$delay"
done

why="GitHub kept answering a read with a rate limit or a server error and the retries ran out; nothing was approved on it. Rerun this job later"
echo "::error::$why" >&2
[ -z "${GITHUB_STEP_SUMMARY:-}" ] || echo "- $why" >> "$GITHUB_STEP_SUMMARY"
exit "$status"
