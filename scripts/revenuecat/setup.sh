#!/bin/bash
# Idempotent RevenueCat project setup for Muviss's sync subscription (ADR 0019), through the `rc` CLI.
#   scripts/revenuecat/setup.sh [--dry-run] [--project-id ID] [--app-id ID] [--webhook-url URL]
#
# Ensures, creating only what is missing:
#   - entitlement  `sync`
#   - products     muviss_sync_monthly (P1M) and muviss_sync_yearly (P1Y) on the Test Store app
#   - offering     `default`, packages $rc_monthly / $rc_annual, each holding its product
#   - both products attached to the entitlement; `default` made current
#   - with --webhook-url: a webhook to that URL (production + sandbox events)
# A second run changes nothing. Nothing here is a secret or an ID worth committing: the public SDK key is
# printed at the end for local.properties (REVENUECAT_ANDROID_KEY / REVENUECAT_IOS_KEY), never stored.
#
# What it cannot do, so it does not pretend to:
#   - The webhook's Authorization header: `rc webhooks create` has no flag for it, so with --webhook-url the script
#     goes through `rc api` when REVENUECAT_WEBHOOK_AUTHORIZATION is set (needs --project-id). Otherwise set it in
#     the dashboard (Project -> Integrations -> Webhooks) to exactly the value of the Supabase secret
#     REVENUECAT_WEBHOOK_SECRET; `authorized()` in supabase/functions/revenuecat-webhook compares the whole header.
#   - The yearly 7-day trial: an introductory offer lives in the store console, not in RevenueCat.
#   - Play / App Store apps: `rc setup google|apple` is interactive (2FA) and owner-only.
# Authentication: `rc auth login` once, or RC_API_KEY (an API v2 secret key) in CI. RC (default `rc`) overrides the binary.
set -euo pipefail

RC="${RC:-rc}"
ENTITLEMENT_KEY="sync"
OFFERING_KEY="default"
MONTHLY_STORE_ID="muviss_sync_monthly"
YEARLY_STORE_ID="muviss_sync_yearly"
dry_run=0 project_id="" app_id="" webhook_url=""

while [ $# -gt 0 ]; do
  case "$1" in
    --dry-run) dry_run=1 ;;
    --project-id) project_id="${2:?--project-id needs a value}"; shift ;;
    --app-id) app_id="${2:?--app-id needs a value}"; shift ;;
    --webhook-url) webhook_url="${2:?--webhook-url needs a value}"; shift ;;
    -h|--help) sed -n '2,23p' "$0"; exit 0 ;;
    *) echo "Unknown argument: $1" >&2; exit 2 ;;
  esac
  shift
done

command -v jq >/dev/null || { echo "jq is required." >&2; exit 2; }
command -v "$RC" >/dev/null || { echo "rc is not installed: brew install RevenueCat/tap/rc" >&2; exit 2; }

# Every call is non-interactive and machine-readable. The project goes in explicitly when given;
# otherwise rc falls back to RC_PROJECT_ID, .revenuecat.json or the project chosen with `rc projects use`.
# Named apart from the binary: a function called `rc` would be what `"$RC"` resolves to when RC is the default.
rcx() {
  local extra=()
  [ -n "$project_id" ] && extra+=(--project-id "$project_id")
  # `${extra[@]+...}`: an empty array is an unbound variable under `set -u` in the bash 3.2 macOS ships.
  "$RC" "$@" ${extra[@]+"${extra[@]}"} --json --no-input --yes
}

# Reads: always run, even in a dry run, because the plan depends on what already exists.
items() { rcx "$@" | jq -c '.data.items // .items // []'; }
find_one() { jq -r --arg v "$2" "map(select($1 == \$v)) | .[0].id // empty"; }

# Writes: a dry run prints the command instead. Creations print the new id so later steps can use it.
changes_file="$(mktemp)"
trap 'rm -f "$changes_file"' EXIT
bump() { echo x >> "$changes_file"; }
changes() { wc -l < "$changes_file" | tr -d ' '; }
write() { # description, then the rc command; prints the created id (or a placeholder in a dry run)
  local what="$1"; shift
  bump
  if [ "$dry_run" = 1 ]; then
    echo "would create: $what" >&2
    echo "<$what>"
  else
    echo "creating: $what" >&2
    rcx "$@" | jq -r '.data.id // .id // empty'
  fi
}
attach() { # description, then the rc command; no id wanted
  bump
  if [ "$dry_run" = 1 ]; then echo "would run: $1" >&2; else echo "running: $1" >&2; shift; rcx "$@" >/dev/null; fi
}

# --- the app the products live on: the project's Test Store app, unless --app-id names another -------------
apps="$(items apps list)"
if [ -z "$app_id" ]; then
  app_id="$(printf '%s' "$apps" | find_one .type test_store)"
  [ -n "$app_id" ] || {
    echo "No Test Store app in this project. Pass --app-id, or pick the project with --project-id." >&2
    exit 1
  }
fi

# --- entitlement ----------------------------------------------------------------------------------------
entitlement_id="$(items entitlements list | find_one .lookup_key "$ENTITLEMENT_KEY")"
[ -n "$entitlement_id" ] || entitlement_id="$(write "entitlement $ENTITLEMENT_KEY" \
  entitlements create --lookup-key "$ENTITLEMENT_KEY" --display-name "Sync")"

# --- products -------------------------------------------------------------------------------------------
products="$(items products list --app-id "$app_id")"
ensure_product() { # store id, duration, title
  local id
  id="$(printf '%s' "$products" | find_one .store_identifier "$1")"
  [ -n "$id" ] || id="$(write "product $1" \
    products create --store-id "$1" --type subscription --app-id "$app_id" --title "$3" --duration "$2")"
  echo "$id"
}
monthly_id="$(ensure_product "$MONTHLY_STORE_ID" P1M "Muviss Sync (monthly)")"
yearly_id="$(ensure_product "$YEARLY_STORE_ID" P1Y "Muviss Sync (yearly)")"

# --- attach both products to the entitlement ------------------------------------------------------------
# `entitlements show` lists what is attached; attaching twice is what must not happen.
attached="[]"
if [[ "$entitlement_id" != \<* ]]; then
  attached="$(rcx entitlements products "$entitlement_id" 2>/dev/null | jq -c '[.data.items[]?.id] // []' || echo '[]')"
fi
need_attach=()
for p in "$monthly_id" "$yearly_id"; do
  printf '%s' "$attached" | jq -e --arg p "$p" 'index($p) != null' >/dev/null || need_attach+=("$p")
done
[ ${#need_attach[@]} -eq 0 ] || attach "entitlement $ENTITLEMENT_KEY <- ${need_attach[*]}" \
  entitlements attach "$entitlement_id" "${need_attach[@]}"

# --- offering and packages ------------------------------------------------------------------------------
offerings="$(items offerings list)"
offering_id="$(printf '%s' "$offerings" | find_one .lookup_key "$OFFERING_KEY")"
[ -n "$offering_id" ] || offering_id="$(write "offering $OFFERING_KEY" \
  offerings create --lookup-key "$OFFERING_KEY" --display-name "Default")"

# `rc packages list` spans every offering; each row names its offering, so keep this one's.
packages="[]"
[[ "$offering_id" == \<* ]] || packages="$(items packages list | jq -c --arg o "$offering_id" 'map(select(.offering_id == $o))')"
ensure_package() { # lookup key, display name, product id
  local id held extra=()
  id="$(printf '%s' "$packages" | find_one .lookup_key "$1")"
  if [ -z "$id" ]; then
    id="$(write "package $1" packages create "$offering_id" --lookup-key "$1" --display-name "$2")"
    attach "package $1 <- product" packages attach "$id" "$3"
    return
  fi
  # A project starts with RevenueCat's template: `$rc_monthly` already holds a generic product. The package
  # must serve ours alone, so anything else on the same app is detached and ours attached if missing.
  held="$(rcx packages products "$id" | jq -c '[.data.items[]?.product.id]')"
  while IFS= read -r other; do
    [ -n "$other" ] && extra+=("$other")
  done < <(printf '%s' "$held" | jq -r --arg p "$3" '.[] | select(. != $p)')
  [ ${#extra[@]} -eq 0 ] || attach "package $1 drops ${extra[*]}" packages detach "$id" "${extra[@]}"
  printf '%s' "$held" | jq -e --arg p "$3" 'index($p) != null' >/dev/null || attach "package $1 <- product" packages attach "$id" "$3"
}
# shellcheck disable=SC2016 # `$rc_*` are RevenueCat's literal package lookup keys, not shell variables
ensure_package '$rc_monthly' "Monthly" "$monthly_id"
# shellcheck disable=SC2016
ensure_package '$rc_annual' "Annual" "$yearly_id"

is_current="$(printf '%s' "$offerings" | jq -r --arg k "$OFFERING_KEY" 'map(select(.lookup_key == $k and .is_current == true)) | length')"
[ "$is_current" = 1 ] || attach "offering $OFFERING_KEY becomes current" offerings set-current "$offering_id"

# --- webhook (optional) ---------------------------------------------------------------------------------
if [ -n "$webhook_url" ]; then
  existing="$(items webhooks list | jq -r --arg u "$webhook_url" 'map(select(.url == $u)) | length')"
  if [ "$existing" -gt 0 ]; then
    :
  elif [ -n "${REVENUECAT_WEBHOOK_AUTHORIZATION:-}" ]; then
    # `rc webhooks create` has no flag for the Authorization header, the API does. The value goes in on stdin, never argv,
    # so it cannot show up in a process listing.
    [ -n "$project_id" ] || { echo "--project-id is required with REVENUECAT_WEBHOOK_AUTHORIZATION." >&2; exit 2; }
    bump
    if [ "$dry_run" = 1 ]; then
      echo "would create: webhook $webhook_url (with an Authorization header)" >&2
    else
      echo "creating: webhook $webhook_url (with an Authorization header)" >&2
      jq -nc --arg u "$webhook_url" --arg a "$REVENUECAT_WEBHOOK_AUTHORIZATION" \
        '{name: "Muviss sync mirror", url: $u, authorization_header: $a}' \
        | "$RC" api POST "/projects/$project_id/integrations/webhooks" --body=@- --no-input >/dev/null
    fi
  else
    write "webhook $webhook_url" \
      webhooks create --name "Muviss sync mirror" --url "$webhook_url" --environment all --event-type recommended >/dev/null
  fi
fi

# --- result ---------------------------------------------------------------------------------------------
if [ "$dry_run" = 1 ]; then
  echo "Dry run: $(changes) change(s) would be made."
  exit 0
fi
echo "Done: $(changes) change(s) made."
echo "Public SDK keys for local.properties (they ship in the binary, so they are not secrets):"
rcx apps keys "$app_id" | jq -r '.data.items[]? | "  \(.type // "key"): \(.key // .id)"' || echo "  run: rc apps keys $app_id"
[ -z "$webhook_url" ] || [ -n "${REVENUECAT_WEBHOOK_AUTHORIZATION:-}" ] || echo "Remember: the webhook has no Authorization header. Re-run with REVENUECAT_WEBHOOK_AUTHORIZATION set to exactly REVENUECAT_WEBHOOK_SECRET, or set it in the dashboard."
