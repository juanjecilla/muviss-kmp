#!/bin/bash
# Prints a build-log warning when a release build enables sync but leaves SUPABASE_URL or
# SUPABASE_ANON_KEY empty (#1397). Such a build is "unconfigured" (SyncAvailability), so it has no
# sync row and no co-watch entry whatever Remote Config says, and a train check should be able to
# read that from the log. Names the variables only; never prints a value.
#
# Reads SYNC_ENABLED, SUPABASE_URL and SUPABASE_ANON_KEY from the environment. Always exits 0: this
# is a notice, not a gate.
#   scripts/release/sync-config-notice.sh
set -uo pipefail

if [ "${SYNC_ENABLED:-}" != "true" ]; then
  exit 0
fi

missing=()
[ -z "${SUPABASE_URL:-}" ] && missing+=("SUPABASE_URL")
[ -z "${SUPABASE_ANON_KEY:-}" ] && missing+=("SUPABASE_ANON_KEY")

if [ "${#missing[@]}" -eq 0 ]; then
  exit 0
fi

names="$(IFS=', '; echo "${missing[*]}")"
echo "::warning::Sync is enabled for this release build, but ${names} is empty. The build is unconfigured: no sync row on Profile and no co-watch, whatever Remote Config says. Set the repository secret(s) to configure it. Values are not printed."
exit 0
