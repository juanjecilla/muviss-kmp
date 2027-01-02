#!/bin/bash
# Tests for scripts/release/sync-config-notice.sh (#1397): a release build that enables sync without
# SUPABASE_URL / SUPABASE_ANON_KEY must say so in the log, and must never print the values.
#   scripts/release/test/sync-config-notice-test.sh
set -uo pipefail
SCRIPTS="$(cd "$(dirname "$0")/.." && pwd)"
REPO_ROOT="$(cd "$SCRIPTS/../.." && pwd)"
NOTICE="$SCRIPTS/sync-config-notice.sh"
failures=0
pass() { printf '  \033[32mok\033[0m   %s\n' "$1"; }
fail() { printf '  \033[31mFAIL\033[0m %s\n' "$1"; failures=$((failures + 1)); }

# Fake values that must never appear in the output.
URL_VALUE="https://secret-project-ref.example.invalid"
KEY_VALUE="anon-SECRETKEY-0123456789"

# run_notice VAR=VALUE... : runs the script with a clean environment and captures stdout+stderr.
run_notice() {
  OUT="$(env -i PATH="$PATH" "$@" bash "$NOTICE" 2>&1)"
  STATUS=$?
}

# 1. Sync enabled and both values set: no warning, and the values stay out of the log.
run_notice SYNC_ENABLED=true SUPABASE_URL="$URL_VALUE" SUPABASE_ANON_KEY="$KEY_VALUE"
if [ "$STATUS" -eq 0 ] && ! grep -q '::warning::' <<<"$OUT"; then pass "configured build prints no warning"; else fail "configured build: status $STATUS, output: $OUT"; fi
if ! grep -qF -e "$URL_VALUE" -e "$KEY_VALUE" <<<"$OUT"; then pass "configured build never prints the values"; else fail "configured build printed a value"; fi

# 2. Sync enabled, URL empty, key set: a warning that names SUPABASE_URL only.
run_notice SYNC_ENABLED=true SUPABASE_URL= SUPABASE_ANON_KEY="$KEY_VALUE"
if [ "$STATUS" -eq 0 ] && grep -q '::warning::' <<<"$OUT" && grep -q 'SUPABASE_URL' <<<"$OUT" && ! grep -q 'SUPABASE_ANON_KEY' <<<"$OUT"; then
  pass "empty URL warns and names only SUPABASE_URL"
else
  fail "empty URL: status $STATUS, output: $OUT"
fi
if ! grep -qF "$KEY_VALUE" <<<"$OUT"; then pass "empty URL case never prints the key"; else fail "empty URL case printed the key"; fi

# 3. Sync enabled, key empty, URL set: a warning that names SUPABASE_ANON_KEY only.
run_notice SYNC_ENABLED=true SUPABASE_URL="$URL_VALUE" SUPABASE_ANON_KEY=
if [ "$STATUS" -eq 0 ] && grep -q '::warning::' <<<"$OUT" && grep -q 'SUPABASE_ANON_KEY' <<<"$OUT" && ! grep -q 'SUPABASE_URL' <<<"$OUT"; then
  pass "empty key warns and names only SUPABASE_ANON_KEY"
else
  fail "empty key: status $STATUS, output: $OUT"
fi
if ! grep -qF "$URL_VALUE" <<<"$OUT"; then pass "empty key case never prints the URL"; else fail "empty key case printed the URL"; fi

# 4. Sync enabled, both empty: one warning naming both.
run_notice SYNC_ENABLED=true SUPABASE_URL= SUPABASE_ANON_KEY=
if [ "$STATUS" -eq 0 ] && grep -q '::warning::' <<<"$OUT" && grep -q 'SUPABASE_URL' <<<"$OUT" && grep -q 'SUPABASE_ANON_KEY' <<<"$OUT"; then
  pass "both empty warns and names both"
else
  fail "both empty: status $STATUS, output: $OUT"
fi

# 5. Sync not enabled: nothing to say, whatever the values are.
run_notice SUPABASE_URL= SUPABASE_ANON_KEY=
if [ "$STATUS" -eq 0 ] && [ -z "$OUT" ]; then pass "sync off prints nothing (unset flag)"; else fail "sync off (unset): status $STATUS, output: $OUT"; fi
run_notice SYNC_ENABLED=false SUPABASE_URL= SUPABASE_ANON_KEY=
if [ "$STATUS" -eq 0 ] && [ -z "$OUT" ]; then pass "sync off prints nothing (false)"; else fail "sync off (false): status $STATUS, output: $OUT"; fi

# 6. The script is a notice, not a gate: it never fails the build.
run_notice SYNC_ENABLED=true
if [ "$STATUS" -eq 0 ]; then pass "missing values never fail the step"; else fail "missing values failed the step with $STATUS"; fi

# 7. Each release build job runs the notice before it builds.
for wf in android-release-build.yml release.yml release-rc.yml; do
  if grep -q 'scripts/release/sync-config-notice.sh' "$REPO_ROOT/.github/workflows/$wf"; then
    pass "$wf runs the sync configuration notice"
  else
    fail "$wf does not run scripts/release/sync-config-notice.sh"
  fi
done

if [ "$failures" -eq 0 ]; then echo "all sync-config-notice tests passed"; else echo "$failures failure(s)"; exit 1; fi
