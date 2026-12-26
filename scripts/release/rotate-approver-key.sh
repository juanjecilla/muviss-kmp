#!/usr/bin/env bash
# Rotates the approver App's private key in every environment that uses it:
# back-merge (back-merge-auto.yml, forward-auto.yml, dependabot-approve.yml) and
# release-approval (release-pr-approve.yml). The App is the one owner-setup.sh
# creates; this only replaces its key, after the new one has been checked.
#
#   scripts/release/rotate-approver-key.sh --app-id N --pem /path/key.pem [--check-only]
#   scripts/release/rotate-approver-key.sh --pem /path/key.pem --unproven
#
# A key is written only when it is proven to authenticate as the App: --app-id N is required for a live write, and the
# stored App IDs are write-only, so this script cannot read them back to check a key against. Without --app-id the
# script refuses. --unproven writes the key anyway, after stating the risk and reading the words UNPROVEN typed on stdin.
#
# Before anything is written, the key must parse as an RSA private key, and each
# environment must allow exactly the develop branch and hold both secret names.
# The key and the App ID go to gh on stdin: never as an argument, never echoed.
# The new key is then checked by a short-lived JWT against GET /app (printing
# only the App's slug and id). The JWT is sent as a Bearer header through curl's
# config on stdin: gh would send it as a token, which GitHub refuses for an App
# JWT, and the JWT is never an argument. A rotation is only finished when the OLD
# key is revoked in the App's settings, which this script cannot do: it says so.
#
# A rotation is recorded in .git/owner-setup.done before its first write and cleared after both environments check
# out (#1650). While it is recorded, neither this script's --check-only nor owner-setup.sh reports the approver ready.
set -euo pipefail

APPROVER_ENVS=(back-merge release-approval)
APPROVER_BRANCH=develop

usage() {
  echo "usage: rotate-approver-key.sh --app-id N --pem /path/key.pem [--check-only] [--allow-different-app] | --pem /path/key.pem --unproven" >&2
  exit 2
}

app_id=""
pem=""
check_only=0
unproven=0
# Without this flag the stored APPROVER_APP_ID is never written: a key that proves as another App would otherwise
# replace the consumer identity with no handoff (#1604; the same guard owner-setup.sh applies). With it, the App changes.
allow_new_app=0
while [ $# -gt 0 ]; do
  case "$1" in
    --app-id) app_id="${2:-}"; shift 2 ;;
    --pem) pem="${2:-}"; shift 2 ;;
    --check-only) check_only=1; shift ;;
    --unproven) unproven=1; shift ;;
    --allow-different-app) allow_new_app=1; shift ;;
    -h | --help) usage ;;
    *) usage ;;
  esac
done
[ -n "$pem" ] || usage
# Absolute before the cd below, so a relative key path still names the file the caller meant.
case "$pem" in /*) ;; *) pem="$PWD/$pem" ;; esac
[ -f "$pem" ] && [ -r "$pem" ] || { echo "refused: the key file is not a readable file" >&2; exit 1; }
[ -z "$app_id" ] || [[ "$app_id" =~ ^[0-9]+$ ]] || { echo "refused: --app-id must be numeric" >&2; exit 1; }

# Parse before touching anything. -passin pass: makes an encrypted key fail here
# instead of prompting, and openssl's messages name the file, not its content.
openssl rsa -in "$pem" -passin pass: -noout >/dev/null 2>&1 \
  || { echo "refused: the key does not parse as an unencrypted RSA private key" >&2; exit 1; }

# GH_REPO makes gh name another repository; the App ID and key would then be written to it, and its environments read.
# Refused before any gh call. The key itself is never printed: the output names no path or key content (#1574 round 7).
[ -z "${GH_REPO:-}" ] || { echo "refused: GH_REPO is set in the environment; unset it, so the repository is this checkout's" >&2; exit 1; }
# The repository is this checkout's own, never the caller's working directory: the App ID and the key are sent to the
# repository gh resolves here, so a run from another clone must not reach that clone's repository.
cd "$(dirname "$0")/../.." || { echo "refused: cannot enter the script's checkout" >&2; exit 1; }
gh auth status >/dev/null 2>&1 || { echo "refused: gh is not authenticated" >&2; exit 1; }
REPO="$(gh repo view --json nameWithOwner --jq .nameWithOwner 2>/dev/null)" && [ -n "$REPO" ] \
  || { echo "refused: gh could not resolve the GitHub repository of this checkout (no GitHub remote, or no access to it)" >&2; exit 1; }

# The environment's deployment rules as "type:name" pairs, joined.
approver_policies() {
  # Every page, one rule per line, joined: a rule on page two must not be missed (set -o pipefail is on).
  gh api --paginate "repos/$REPO/environments/$1/deployment-branch-policies?per_page=100" \
    --jq '.branch_policies[] | "\(.type):\(.name)"' 2>/dev/null | paste -sd, -
}

# The environment's mode as "protected_branches custom_branch_policies". The rule list above is only enforced while
# custom mode is on: with it off, stored rules are not what decides who may deploy, so the list cannot be trusted.
approver_env_mode() {
  gh api "repos/$REPO/environments/$1" \
    --jq '"\(.deployment_branch_policy.protected_branches) \(.deployment_branch_policy.custom_branch_policies)"' 2>/dev/null
}

# Exactly one rule, the develop branch, and both secret names present. Names only:
# a secret's value cannot be read back, and none is printed here.
assert_env_ready() {
  local env="$1" policies names n mode
  mode="$(approver_env_mode "$env")" || mode=""
  if [ "$mode" != "false true" ]; then
    echo "refused: $env does not use custom deployment branch policies (found '${mode:-unknown}', need 'false true')" >&2
    return 1
  fi
  policies="$(approver_policies "$env")" || policies=""
  if [ "$policies" != "branch:$APPROVER_BRANCH" ]; then
    echo "refused: $env allows '${policies:-no rule}', not only branch:$APPROVER_BRANCH" >&2
    return 1
  fi
  names="$(gh secret list --repo "$REPO" --env "$env" --json name --jq '.[].name' 2>/dev/null)" \
    || { echo "refused: could not list the secret names of $env" >&2; return 1; }
  for n in APPROVER_APP_ID APPROVER_APP_PRIVATE_KEY; do
    # owner-setup.sh without a flag refuses a stored App ID, so the repair is the flagged run, not a plain one.
    grep -qx "$n" <<<"$names" || { echo "refused: $env has no $n; repair it with owner-setup.sh --allow-different-app (the same App's current key)" >&2; return 1; }
  done
}

for env in "${APPROVER_ENVS[@]}"; do
  assert_env_ready "$env" || exit 1
done
echo "before: ${APPROVER_ENVS[*]} each allow only $APPROVER_BRANCH and hold both secret names"

# The record of an unfinished rotation (#1650), kept in the file owner-setup.sh keeps its repair record in: written before
# the first write and cleared after the last environment is checked. A rotation that failed between the two environments
# is not ready, to this script or to the wizard (which refuses while the record is there), until a rerun finishes both.
DONE_FILE="$(git rev-parse --git-dir)/owner-setup.done"
APPROVER_REPAIR_MARK=approver-repair-pending
touch "$DONE_FILE" 2>/dev/null || { echo "refused: cannot write $DONE_FILE, so an unfinished rotation cannot be recorded; nothing was written" >&2; exit 1; }
# 0 recorded, 1 not recorded, 2 the record cannot be read. Only 1 counts as clear.
record_state() {
  local rc=0
  grep -qx "$APPROVER_REPAIR_MARK" "$DONE_FILE" || rc=$?
  case "$rc" in
    0 | 1) return "$rc" ;;
    *) return 2 ;;
  esac
}
record_clear() {
  local kept="$DONE_FILE.tmp" rc=0
  : >"$kept" || return 1
  grep -vx "$APPROVER_REPAIR_MARK" "$DONE_FILE" >>"$kept" || rc=$?
  [ "$rc" -le 1 ] || return 1
  mv "$kept" "$DONE_FILE"
}
rec=0
record_state || rec=$?
[ "$rec" -ne 2 ] || { echo "refused: cannot read $DONE_FILE, so an unfinished rotation cannot be ruled out; nothing was written. Fix that file, then run this again." >&2; exit 1; }
if [ "$rec" -eq 0 ] && [ "$check_only" -eq 1 ]; then
  echo "refused: an unfinished rotation is recorded in $DONE_FILE. Run this script again with the same key to finish it; the approver is not ready until then." >&2
  exit 1
fi

# Proof that the new key works: a JWT signed by it, used on GET /app. gh reads the
# token from GH_TOKEN, so it is in the environment, not in any argument list.
if [ -n "$app_id" ]; then
  b64url() { openssl base64 -A | tr '+/' '-_' | tr -d '='; }
  now="$(date +%s)"
  header="$(printf '%s' '{"alg":"RS256","typ":"JWT"}' | b64url)"
  payload="$(printf '{"iat":%d,"exp":%d,"iss":"%s"}' $((now - 60)) $((now + 540)) "$app_id" | b64url)"
  signature="$(printf '%s.%s' "$header" "$payload" | openssl dgst -sha256 -sign "$pem" | b64url)"
  jwt="$header.$payload.$signature"
  # Bearer, through curl's config on stdin: the JWT is never an argument, and gh would send it as "token", which
  # GitHub does not accept for an App JWT.
  app="$(
    {
      printf 'url = "https://api.github.com/app"\n'
      printf 'header = "Accept: application/vnd.github+json"\n'
      printf 'header = "Authorization: Bearer %s"\n' "$jwt"
    } | curl -fsS --config - | ruby -rjson -e 'a = JSON.parse(STDIN.read); puts "#{a.fetch("slug")} (app id #{a.fetch("id")})"'
  )" || { echo "refused: the new key did not authenticate as app $app_id" >&2; exit 1; }
  echo "proof: the new key authenticates as $app"
else
  # Not proven: a live write needs --unproven and the typed word. A check-only run writes nothing, so it needs neither.
  if [ "$check_only" -ne 1 ]; then
    if [ "$unproven" -ne 1 ]; then
      echo "refused: the key is not proven (no --app-id), so it is not written. Pass --app-id N to prove it against GitHub," >&2
      echo "or pass --unproven to write it anyway, which leaves a key GitHub may not accept in place of a working one." >&2
      exit 1
    fi
    echo "UNPROVEN: the new key is not checked against GitHub, and APPROVER_APP_ID is left as it is." >&2
    echo "If the key does not authenticate, the approval consumers stop until a working key is written." >&2
    printf 'Type UNPROVEN to write the key to both environments: ' >&2
    confirm=""
    IFS= read -r confirm || confirm=""
    [ "$confirm" = "UNPROVEN" ] || { echo "refused: not confirmed; nothing was written" >&2; exit 1; }
  fi
  echo "no --app-id: the key is not proven, and APPROVER_APP_ID is left as it is"
fi

if [ "$check_only" -eq 1 ]; then
  echo "check only: nothing was written"
  exit 0
fi

if [ -n "$app_id" ] && [ "$allow_new_app" -eq 0 ]; then
  echo "APPROVER_APP_ID is not changed: this run replaces the key only, and the proof shows the key is App $app_id." >&2
  echo "If the environments hold a different App, the approval consumers stop; that App's own handoff is the flagged run." >&2
fi
# Recorded before the first write (#1650); a rerun of a recorded rotation finds it already there.
if [ "$rec" -eq 1 ]; then
  echo "$APPROVER_REPAIR_MARK" >>"$DONE_FILE" || { echo "refused: cannot record the rotation in $DONE_FILE; nothing was written" >&2; exit 1; }
fi
# Both environments get the key. On a failure, the environments already written
# are named; a rerun writes the same values again.
for env in "${APPROVER_ENVS[@]}"; do
  if [ -n "$app_id" ] && [ "$allow_new_app" -eq 1 ]; then
    printf '%s' "$app_id" | gh secret set APPROVER_APP_ID --repo "$REPO" --env "$env" >/dev/null \
      || { echo "failed: could not set APPROVER_APP_ID in $env; nothing more was written. Rerun this script." >&2; exit 1; }
  fi
  gh secret set APPROVER_APP_PRIVATE_KEY --repo "$REPO" --env "$env" <"$pem" >/dev/null \
    || { echo "failed: could not set APPROVER_APP_PRIVATE_KEY in $env; $env was not updated. Rerun this script." >&2; exit 1; }
  echo "written: $env"
done

for env in "${APPROVER_ENVS[@]}"; do
  assert_env_ready "$env" || exit 1
done
record_clear || { echo "failed: both environments hold the new key, but the record in $DONE_FILE could not be cleared; the approver stays not ready until it is. Fix that file, then run this script again." >&2; exit 1; }
echo "after: both environments hold the new key and allow only $APPROVER_BRANCH"
echo
echo "Still to do, by hand, in this order:"
echo "  1. Let the approval jobs that started before this rotation finish, or cancel and rerun them now:"
echo "     a running job keeps the secrets it started with, and one about to mint a token fails once the old key is revoked."
echo "  2. Revoke the OLD key in the approver App's settings (https://github.com/settings/apps)."
echo "  3. Delete the .pem from wherever you kept it."
echo "The rotation is not finished until the old key is revoked."
if [ "$allow_new_app" -eq 1 ] && [ -n "$app_id" ]; then
  echo "A different App was handed off: dismiss the previous App's approvals on each open release and forward PR, by hand (docs/RELEASING.md, approver App)."
fi
