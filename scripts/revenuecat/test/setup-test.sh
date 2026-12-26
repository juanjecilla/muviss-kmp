#!/bin/bash
# Tests for scripts/revenuecat/setup.sh against fake-rc.sh, an in-memory RevenueCat project.
#   scripts/revenuecat/test/setup-test.sh
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
SETUP="$HERE/../setup.sh"
failures=0
pass() { printf '  \033[32mok\033[0m   %s\n' "$1"; }
fail() { printf '  \033[31mFAIL\033[0m %s\n' "$1"; failures=$((failures + 1)); }
expect_eq() { if [ "$2" = "$3" ]; then pass "$1"; else fail "$1: expected '$3', got '$2'"; fi; }

new_project() { # prints a state file path; $1 = JSON of the starting project
  local f; f="$(mktemp)"
  echo "$1" > "$f"
  echo "$f"
}
EMPTY='{"apps":[{"id":"app_test","type":"test_store"}],"entitlements":[],"products":[],"offerings":[],"packages":[],"webhooks":[]}'
run() { # state file, then setup.sh arguments; sets $out, $code and the call log
  export FAKE_RC_STATE="$1"; shift
  FAKE_RC_LOG="$(mktemp)"; export FAKE_RC_LOG
  out="$(RC="$HERE/fake-rc.sh" "$SETUP" "$@" 2>&1)"; code=$?
}
count() { jq -r "$2 | length" "$1"; }
writes() { grep -c -E ' (create|attach|detach|set-current)( |$)' "$FAKE_RC_LOG" || true; }

echo "first run on an empty project"
s="$(new_project "$EMPTY")"
run "$s"
expect_eq "exits 0" "$code" "0"
expect_eq "one entitlement" "$(count "$s" .entitlements)" "1"
expect_eq "entitlement key is sync" "$(jq -r '.entitlements[0].lookup_key' "$s")" "sync"
expect_eq "two products" "$(count "$s" .products)" "2"
expect_eq "monthly and yearly store ids" "$(jq -r '[.products[].store_identifier] | sort | join(",")' "$s")" "muviss_sync_monthly,muviss_sync_yearly"
expect_eq "both products attached to the entitlement" "$(jq -r '.entitlements[0].attached | length' "$s")" "2"
expect_eq "one offering, current" "$(jq -r '[.offerings[] | select(.lookup_key == "default" and .is_current)] | length' "$s")" "1"
# shellcheck disable=SC2016
expect_eq "two packages" "$(jq -r '[.packages[].lookup_key] | sort | join(",")' "$s")" '$rc_annual,$rc_monthly'
case "$out" in *test_PUBLICKEY*) pass "prints the public SDK key" ;; *) fail "prints the public SDK key: $out" ;; esac

echo "second run changes nothing"
before="$(cat "$s")"
run "$s"
expect_eq "exits 0" "$code" "0"
expect_eq "state is identical" "$(cat "$s")" "$before"
expect_eq "no write command was issued" "$(writes)" "0"

echo "a partly set up project is completed, not duplicated"
s="$(new_project '{"apps":[{"id":"app_test","type":"test_store"}],"entitlements":[{"id":"entitlements_1","lookup_key":"sync","attached":[]}],"products":[{"id":"products_1","store_identifier":"muviss_sync_monthly"}],"offerings":[],"packages":[],"webhooks":[]}')"
run "$s"
expect_eq "still one entitlement" "$(count "$s" .entitlements)" "1"
expect_eq "only the yearly product was created" "$(count "$s" .products)" "2"
expect_eq "both attached" "$(jq -r '.entitlements[0].attached | length' "$s")" "2"

echo "an entitlement that already holds one product gets only the other"
s="$(new_project '{"apps":[{"id":"app_test","type":"test_store"}],"entitlements":[{"id":"entitlements_1","lookup_key":"sync","attached":["products_1"]}],"products":[{"id":"products_1","store_identifier":"muviss_sync_monthly"}],"offerings":[],"packages":[],"webhooks":[]}')"
run "$s"
expect_eq "attached once each" "$(jq -r '.entitlements[0].attached | sort | join(",")' "$s")" "products_1,products_2"

echo "RevenueCat's template project: its packages end up holding our products only"
# shellcheck disable=SC2016 # `$rc_*` below are literal package lookup keys inside JSON
s="$(new_project '{"apps":[{"id":"app_test","type":"test_store"}],"entitlements":[{"id":"entl_pro","lookup_key":"pro","attached":[]}],"products":[{"id":"tpl_monthly","store_identifier":"monthly"},{"id":"tpl_yearly","store_identifier":"yearly"}],"offerings":[{"id":"ofr_1","lookup_key":"default","is_current":true}],"packages":[{"id":"pkg_m","lookup_key":"$rc_monthly","offering_id":"ofr_1","held":["tpl_monthly"]},{"id":"pkg_a","lookup_key":"$rc_annual","offering_id":"ofr_1","held":["tpl_yearly"]},{"id":"pkg_3","lookup_key":"$rc_three_month","offering_id":"ofr_1","held":["tpl_x"]}],"webhooks":[]}')"
run "$s"
expect_eq "exits 0" "$code" "0"
expect_eq "monthly package holds only our monthly product" "$(jq -r '[.products[] | select(.store_identifier == "muviss_sync_monthly") | .id] as $m | .packages[] | select(.lookup_key == "$rc_monthly") | (.held == $m)' "$s")" "true"
expect_eq "annual package holds only our yearly product" "$(jq -r '[.products[] | select(.store_identifier == "muviss_sync_yearly") | .id] as $m | .packages[] | select(.lookup_key == "$rc_annual") | (.held == $m)' "$s")" "true"
expect_eq "other packages are left alone" "$(jq -r '.packages[] | select(.lookup_key == "$rc_three_month") | .held[0]' "$s")" "tpl_x"
expect_eq "the template offering was not duplicated" "$(count "$s" .offerings)" "1"
before="$(cat "$s")"; run "$s"
expect_eq "second run is a no-op" "$(cat "$s")" "$before"
expect_eq "and issues no write" "$(writes)" "0"

echo "dry run"
s="$(new_project "$EMPTY")"
run "$s" --dry-run
expect_eq "exits 0" "$code" "0"
expect_eq "state untouched" "$(cat "$s")" "$EMPTY"
expect_eq "no write command was issued" "$(writes)" "0"
case "$out" in *"would create: entitlement sync"*) pass "says what it would create" ;; *) fail "says what it would create: $out" ;; esac

echo "webhook"
s2="$(new_project "$EMPTY")"
REVENUECAT_WEBHOOK_AUTHORIZATION="sekret-value" run "$s2" --project-id projX --webhook-url https://dev.example.test/hook
expect_eq "header webhook created" "$(count "$s2" .webhooks)" "1"
expect_eq "header was sent" "$(jq -r '.webhooks[0].has_auth' "$s2")" "true"
expect_eq "secret never in the call log" "$(grep -c sekret-value "$FAKE_RC_LOG" || true)" "0"
s="$(new_project "$EMPTY")"
run "$s" --webhook-url https://dev.example.test/functions/v1/revenuecat-webhook
expect_eq "created once" "$(count "$s" .webhooks)" "1"
run "$s" --webhook-url https://dev.example.test/functions/v1/revenuecat-webhook
expect_eq "not created twice" "$(count "$s" .webhooks)" "1"
case "$out" in *Authorization*) pass "reminds about the Authorization header" ;; *) fail "reminds about the Authorization header: $out" ;; esac

echo "the default binary name"
# RC unset means plain `rc` on PATH: a shell function of that name once recursed into itself forever.
bindir="$(mktemp -d)"; ln -s "$HERE/fake-rc.sh" "$bindir/rc"
s="$(new_project "$EMPTY")"; export FAKE_RC_STATE="$s"; FAKE_RC_LOG="$(mktemp)"; export FAKE_RC_LOG
out="$(env -u RC PATH="$bindir:$PATH" timeout 30 "$SETUP" 2>&1)"; code=$?
expect_eq "runs with RC unset (no recursion)" "$code" "0"
expect_eq "and sets the project up" "$(count "$s" .products)" "2"

echo "error paths"
s="$(new_project '{"apps":[],"entitlements":[],"products":[],"offerings":[],"packages":[],"webhooks":[]}')"
run "$s"
expect_eq "no Test Store app fails" "$code" "1"
case "$out" in *"--app-id"*) pass "tells the caller about --app-id" ;; *) fail "tells the caller about --app-id: $out" ;; esac
run "$s" --nonsense
expect_eq "unknown flag exits 2" "$code" "2"
out="$(RC=/nonexistent/rc "$SETUP" 2>&1)"; code=$?
expect_eq "missing rc exits 2" "$code" "2"

echo
if [ "$failures" -eq 0 ]; then echo "all passed"; else echo "$failures failed"; exit 1; fi
