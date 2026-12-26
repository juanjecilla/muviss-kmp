#!/bin/bash
# A stand-in for the `rc` CLI: a tiny in-memory RevenueCat project kept as JSON in $FAKE_RC_STATE,
# answering the calls scripts/revenuecat/setup.sh makes. Every call is appended to $FAKE_RC_LOG.
set -euo pipefail
state="$FAKE_RC_STATE"
echo "$*" >> "$FAKE_RC_LOG"
args=("$@")
flag() { # --name -> its value
  local i
  for ((i = 0; i < ${#args[@]}; i++)); do [ "${args[i]}" = "$1" ] && { echo "${args[i + 1]}"; return; }; done
}
positional() { # n-th word after the two-word command, ignoring flags
  local out=() i=2
  while [ "$i" -lt "${#args[@]}" ]; do
    case "${args[i]}" in --*) i=$((i + 2)) ;; *) out+=("${args[i]}"); i=$((i + 1)) ;; esac
  done
  echo "${out[$1]:-}"
}
reply() { jq -c --argjson d "$1" -n '{data: $d}'; }
list() { reply "$(jq -c --arg k "$1" '{items: .[$k]}' "$state")"; }
add() { # key, object (without id); echoes the created object
  local id n obj
  n="$(jq -r --arg k "$1" '.[$k] | length + 1' "$state")"
  id="$1_$n"
  obj="$(jq -c --arg id "$id" '. + {id: $id}' <<<"$2")"
  jq --arg k "$1" --argjson o "$obj" '.[$k] += [$o]' "$state" > "$state.tmp" && mv "$state.tmp" "$state"
  reply "$obj"
}

case "${args[0]} ${args[1]:-}" in
  "apps list") list apps ;;
  "apps keys") reply '{"items":[{"type":"test_store","key":"test_PUBLICKEY"}]}' ;;
  "entitlements list") list entitlements ;;
  "entitlements create") add entitlements "$(jq -nc --arg l "$(flag --lookup-key)" '{lookup_key: $l, attached: []}')" ;;
  "entitlements products")
    reply "$(jq -c --arg id "${args[2]}" '{items: ((.entitlements[] | select(.id == $id) | .attached) | map({id: .}))}' "$state")" ;;
  "entitlements attach")
    for p in "${args[@]:3}"; do
      case "$p" in --*) break ;; esac
      jq --arg id "${args[2]}" --arg p "$p" '(.entitlements[] | select(.id == $id) | .attached) += [$p]' "$state" > "$state.tmp" && mv "$state.tmp" "$state"
    done
    reply '{}' ;;
  "products list") list products ;;
  "products create") add products "$(jq -nc --arg s "$(flag --store-id)" '{store_identifier: $s}')" ;;
  "offerings list") list offerings ;;
  "offerings create") add offerings "$(jq -nc --arg l "$(flag --lookup-key)" '{lookup_key: $l, is_current: false}')" ;;
  "offerings set-current")
    jq --arg id "${args[2]}" '.offerings |= map(.is_current = (.id == $id))' "$state" > "$state.tmp" && mv "$state.tmp" "$state"
    reply '{}' ;;
  "packages list") list packages ;;
  "packages create") add packages "$(jq -nc --arg l "$(flag --lookup-key)" --arg o "${args[2]}" '{lookup_key: $l, offering_id: $o, held: []}')" ;;
  "packages products")
    reply "$(jq -c --arg id "${args[2]}" '{items: ((.packages[] | select(.id == $id) | .held // []) | map({product: {id: .}}))}' "$state")" ;;
  "packages attach")
    jq --arg id "${args[2]}" --arg p "${args[3]}" '(.packages[] | select(.id == $id) | .held) += [$p]' "$state" > "$state.tmp" && mv "$state.tmp" "$state"
    reply '{}' ;;
  "packages detach")
    jq --arg id "${args[2]}" --arg p "${args[3]}" '(.packages[] | select(.id == $id) | .held) -= [$p]' "$state" > "$state.tmp" && mv "$state.tmp" "$state"
    reply '{}' ;;
  "webhooks list") list webhooks ;;
  "api POST")
    # The body arrives on stdin; the fake records that an Authorization header was sent, never its value.
    body="$(cat)"
    add webhooks "$(printf '%s' "$body" | jq -c '{url: .url, has_auth: ((.authorization_header // "") != "")}')" ;;
  "webhooks create") add webhooks "$(jq -nc --arg u "$(flag --url)" '{url: $u}')" ;;
  *) echo "fake rc: unhandled: $*" >&2; exit 64 ;;
esac
