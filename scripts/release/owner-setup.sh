#!/bin/bash
# The owner-only setup behind the release pipeline (ADR 0024, ADR 0025): the
# accounts, secrets, rules and Play Console steps no PR can perform.
#
# Each step checks whether it is already done and skips if so, so the wizard is
# safe to re-run and resumes where you stopped. What `gh` can do, it does for
# you after asking. What only a browser can do, it opens and waits for.
# Progress for steps it cannot verify is kept in .git/owner-setup.done.
#
# Usage:  scripts/release/owner-setup.sh          # walk every step
#         scripts/release/owner-setup.sh --list   # show status only
#         scripts/release/owner-setup.sh --allow-different-app   # a repair may store a different App (see do_approver)
set -uo pipefail
cd "$(dirname "$0")/../.." || exit 1

# GH_REPO makes gh name another repository, and every write below goes to the repository named here, so it is refused
# before any gh call (#1574 round 7). The repository is this checkout's own, resolved after the cd above.
[ -z "${GH_REPO:-}" ] || { echo "refused: GH_REPO is set in the environment; unset it, so the repository is this checkout's"; exit 1; }
gh auth status >/dev/null 2>&1 || { echo "gh is not authenticated"; exit 1; }
REPO="$(gh repo view --json nameWithOwner --jq .nameWithOwner 2>/dev/null)" && [ -n "$REPO" ] \
  || { echo "gh could not resolve the GitHub repository of this checkout (no GitHub remote, or no access to it)"; exit 1; }
DONE_FILE="$(git rev-parse --git-dir)/owner-setup.done"
touch "$DONE_FILE"
LIST_ONLY="${1:-}"
# A repair over a stored approver App ID is refused unless this flag is given (#1604): see do_approver.
ALLOW_DIFFERENT_APP=0
for arg in "$@"; do [ "$arg" = "--allow-different-app" ] && ALLOW_DIFFERENT_APP=1; done
# Set once this run has repaired the approver, so the flag does not keep the step open after its own repair.
APPROVER_REPAIR_RAN=0

bold() { printf '\n\033[1m%s\033[0m\n' "$*"; }
ok() { printf '  \033[32m✓\033[0m %s\n' "$*"; }
todo() { printf '  \033[33m•\033[0m %s\n' "$*"; }
say() { printf '    %s\n' "$*"; }
open_url() { say "→ $1"; command -v open >/dev/null && open "$1" 2>/dev/null; }
confirm() { read -r -p "    $1 [y/N] " a; [[ "$a" =~ ^[Yy] ]]; }
wait_enter() { read -r -p "    Press Enter when done (or type 'skip')... " a; [ "$a" != skip ]; }
# The record's status, grep's: 0 the mark is there, 1 it is not, 2 the record cannot be read. Only 1 may count as clear;
# an unreadable record can hide an unfinished repair, so it is never read as "absent" (#1574 round 8).
marked() { grep -qx "$1" "$DONE_FILE"; }
# Adds the mark unless it is there. An unreadable record fails here too, so nothing is written past it.
mark() {
  marked "$1"
  case $? in
    0) return 0 ;;
    1) echo "$1" >>"$DONE_FILE" ;;
    *) return 1 ;;
  esac
}
has_secret() { gh secret list --repo "$REPO" --json name --jq '.[].name' | grep -qx "$1"; }
has_var() { gh variable list --repo "$REPO" --json name --jq '.[].name' | grep -qx "$1"; }

# step <title> <check-fn> <do-fn>
step() {
  local title="$1" check="$2" action="$3"
  if "$check"; then ok "$title"; return; fi
  todo "$title"
  [ "$LIST_ONLY" = "--list" ] && return
  if "$action" && "$check"; then ok "$title — done"; else say "(not done; re-run the wizard to continue)"; fi
}

# --- 1. develop as the default branch -------------------------------------
check_develop() { [ "$(gh api "repos/$REPO" --jq .default_branch)" = develop ]; }
do_develop() {
  say "Git flow: day-to-day work lands on develop; main only takes release/hotfix merges."
  confirm "Create develop from main (if missing) and make it the default branch?" || return 1
  if ! gh api "repos/$REPO/branches/develop" >/dev/null 2>&1; then
    gh api -X POST "repos/$REPO/git/refs" -f ref=refs/heads/develop \
      -f sha="$(gh api "repos/$REPO/git/ref/heads/main" --jq .object.sha)" >/dev/null || return 1
  fi
  gh api -X PATCH "repos/$REPO" -f default_branch=develop \
    -F allow_squash_merge=true -F allow_merge_commit=true -F allow_rebase_merge=false \
    -F delete_branch_on_merge=true >/dev/null
}

# --- 2. labels the workflows use --------------------------------------------
check_labels() { gh label list --repo "$REPO" --limit 200 --json name --jq '.[].name' | grep -qx no-landing; }
do_labels() {
  gh label create no-landing --repo "$REPO" --color c5def5 \
    --description "feat PR with nothing for the landing (paid, invisible, not user-facing)" >/dev/null
}

# --- 3. CodeRabbit ------------------------------------------------------------
check_coderabbit() { marked coderabbit; }
do_coderabbit() {
  say "The rulesets need one approving review, from any reviewer. CodeRabbit reviews ordinary PRs (free for public repos)."
  say "Install it for this repository only; .coderabbit.yaml in the repo configures it."
  open_url "https://github.com/apps/coderabbitai/installations/new"
  wait_enter && mark coderabbit
}

# --- 4. the release GitHub App -------------------------------------------------
# The App's three writes (ID secret, key secret, ID variable) are one setup. A run that stops part-way leaves some of them
# set, so the setup is done only with all three present and no record of an unfinished run (#1574 round 7).
RELEASE_APP_REPAIR_MARK=release-app-repair-pending
# Clear only when the record is readable and has no mark (status 1).
release_app_repair_clear() { marked "$RELEASE_APP_REPAIR_MARK"; [ $? -eq 1 ]; }
check_app() { has_secret RELEASE_APP_ID && has_secret RELEASE_APP_PRIVATE_KEY && has_var RELEASE_APP_ID && release_app_repair_clear; }
do_app() {
  # An unreadable record cannot rule out an unfinished setup: refuse before any prompt (#1574 round 8).
  marked "$RELEASE_APP_REPAIR_MARK"; [ $? -eq 2 ] \
    && { say "cannot read $DONE_FILE, so an unfinished App setup cannot be ruled out. Fix that file, then run the wizard again."; return 1; }
  say "The train, RC tags and back-merge PRs need an identity whose pushes start"
  say "workflows (GITHUB_TOKEN's do not). Create a private GitHub App:"
  say "  name: muviss-release   homepage: https://github.com/$REPO   webhook: off"
  say "  repository permissions: Contents RW, Pull requests RW, Issues RW,"
  say "                          Workflows RW, Actions R, Checks R, Metadata R"
  say "  where can it be installed: only this account"
  say "Then: generate a private key (.pem), and install the App on $REPO only."
  open_url "https://github.com/settings/apps/new"
  wait_enter || return 1
  read -r -p "    App ID (numeric, on the App's page): " app_id
  read -r -p "    Path to the downloaded .pem: " pem
  [ -n "$app_id" ] && [ -f "$pem" ] || { say "need both"; return 1; }
  # Recorded before the first write and cleared after the last. A failed write leaves the record, so the rerun is not
  # treated as done; each write stops the run on failure.
  mark "$RELEASE_APP_REPAIR_MARK" || { say "cannot read or write $DONE_FILE, so the App setup cannot be recorded; nothing was stored. Fix that file, then run the wizard again."; return 1; }
  gh secret set RELEASE_APP_ID --repo "$REPO" --body "$app_id" || { say "could not set RELEASE_APP_ID; the App setup stays unfinished. Run the wizard again."; return 1; }
  gh secret set RELEASE_APP_PRIVATE_KEY --repo "$REPO" <"$pem" || { say "could not set RELEASE_APP_PRIVATE_KEY; the App setup stays unfinished. Run the wizard again."; return 1; }
  gh variable set RELEASE_APP_ID --repo "$REPO" --body "$app_id" || { say "could not set the RELEASE_APP_ID variable; the App setup stays unfinished. Run the wizard again."; return 1; }   # the rulesets need it unmasked
  record_clear "$RELEASE_APP_REPAIR_MARK" || { say "the App is set, but the record in $DONE_FILE could not be cleared; the step stays open. Run the wizard again."; return 1; }
  say "Delete the .pem from your downloads once it is in a password manager."
}

# An App created before Actions/Checks were on the list keeps its secrets, so
# check_app passes; the Sunday gate then holds with "could not be read". Ask
# once, and only the owner can see the App's permissions.
check_app_perms() { marked app-read-perms; }
do_app_perms() {
  say "The Sunday promotion reads the RC's workflow run and the branch head's check"
  say "runs with the App's token. On the App's page → Permissions & events, set:"
  say "  Actions: Read-only   Checks: Read-only"
  say "Save, then accept the new permissions on the installation (Settings →"
  say "Applications → muviss-release → Review request). Skip if both are set."
  open_url "https://github.com/settings/apps/muviss-release/permissions"
  wait_enter && mark app-read-perms
}

# --- the approver App, for the back-merge, forward and release PR approvals ------
# back-merge-auto.yml and forward-auto.yml approve the back-merge and forward PRs;
# release-pr-approve.yml approves a release PR when its commits are judged safe
# (#1532). Each needs the approver's key, and each keeps it in an environment that
# only develop may use: a workflow on a pushed branch cannot read it and approve its
# own PR. (Letting Actions approve pull requests would give every workflow on every
# branch that power; leave that setting off.) rotate-approver-key.sh replaces the
# key in both environments once the new one is checked.
APPROVER_ENVS=(back-merge release-approval)
# The deployment policies of an environment as "type:name" pairs, joined. Exactly
# "branch:develop" is the only state the workflows can run in: a tag rule named
# develop does not admit a branch run, and any other rule would let the approver's
# key be read from a branch the workflow never reviewed.
approver_policies() {
  # Every page, one rule per line, joined: a rule on page two must not be missed.
  gh api --paginate "repos/$REPO/environments/$1/deployment-branch-policies?per_page=100" \
    --jq '.branch_policies[] | "\(.type):\(.name)"' 2>/dev/null | paste -sd, -
}
# The environment's mode as "protected_branches custom_branch_policies". The rules above are enforced only while custom
# mode is on, so readiness needs "false true", the same rule rotate-approver-key.sh applies.
approver_env_mode() {
  gh api "repos/$REPO/environments/$1" \
    --jq '"\(.deployment_branch_policy.protected_branches) \(.deployment_branch_policy.custom_branch_policies)"' 2>/dev/null
}
# Whether an environment exists: 0 listed, 1 confirmed absent (first install, or a migration to a new environment), 2
# unreadable. Environment names are case-insensitive on GitHub, so the match is too. Every page is read.
approver_env_listed() {
  local envs
  envs="$(gh api --paginate "repos/$REPO/environments?per_page=100" --jq '.environments[].name' 2>/dev/null)" || return 2
  grep -qixF -- "$1" <<<"$envs" && return 0
  return 1
}
# The secret names of an environment, one per line. A confirmed-absent environment holds none. Any failed read exits
# non-zero: an unreadable environment is not an empty one.
approver_secret_names() {
  local rc names
  approver_env_listed "$1"; rc=$?
  [ "$rc" -eq 1 ] && return 0
  [ "$rc" -eq 0 ] || return 1
  names="$(gh secret list --repo "$REPO" --env "$1" --json name --jq '.[].name' 2>/dev/null)" || return 1
  printf '%s\n' "$names"
}
approver_env_ready() {
  local names
  [ "$(approver_env_mode "$1")" = "false true" ] || return 1
  [ "$(approver_policies "$1")" = "branch:develop" ] || return 1
  names="$(approver_secret_names "$1")" || return 1
  grep -qx APPROVER_APP_PRIVATE_KEY <<<"$names" && grep -qx APPROVER_APP_ID <<<"$names"
}
# What is wrong with one environment's approver setup, one line per problem: the same three checks approver_env_ready
# makes, so a clean environment prints nothing. Rotation needs all three too (assert_env_ready).
approver_env_diagnosis() {
  local env="$1" mode policies names n missing=""
  mode="$(approver_env_mode "$env")"
  [ "$mode" = "false true" ] \
    || say "$env: deployment policy mode is '${mode:-unreadable}', needs 'false true' (custom policies on, protected branches off). Set it in the environment's settings, then rerun."
  policies="$(approver_policies "$env")" || policies="unreadable"
  [ "$policies" = "branch:develop" ] \
    || say "$env: deployment rules are '${policies:-none}', need only branch:develop. Fix them in the environment's settings, then rerun."
  names="$(approver_secret_names "$env")" || names=""
  for n in APPROVER_APP_ID APPROVER_APP_PRIVATE_KEY; do
    grep -qx "$n" <<<"$names" || missing="$missing $n"
  done
  [ -z "$missing" ] \
    || say "$env: missing$missing. For the same App's current key, rerun with --allow-different-app, which stores both secrets in each environment."
}
# The wizard's record of a credential repair it could not finish, in this clone's $DONE_FILE. A failed write can leave
# both environments with both names and the rules in place, so readiness cannot see it: while the record is there the
# approver is not ready, and the rerun goes through do_approver with --allow-different-app.
APPROVER_REPAIR_MARK=approver-repair-pending
approver_repair_pending() { marked "$APPROVER_REPAIR_MARK"; }
# Clear only when the record is readable and has no mark (status 1); an unreadable record is not clear.
approver_repair_clear() { marked "$APPROVER_REPAIR_MARK"; [ $? -eq 1 ]; }
approver_repair_begin() { mark "$APPROVER_REPAIR_MARK"; }
# Removes one record line. Each step's status is checked: a record that cannot be cleared must not be reported as cleared
# (grep's 1 is "no line kept", which is fine).
record_clear() {
  local kept="$DONE_FILE.tmp" rc
  : >"$kept" || return 1
  grep -vx "$1" "$DONE_FILE" >>"$kept"
  rc=$?
  [ "$rc" -le 1 ] || return 1
  mv "$kept" "$DONE_FILE"
}
approver_repair_end() { record_clear "$APPROVER_REPAIR_MARK"; }
check_approver() {
  local env
  approver_repair_clear || return 1
  # The flag makes the step run the repair even when the environments look ready (another machine has no record).
  [ "$ALLOW_DIFFERENT_APP" -eq 1 ] && [ "$APPROVER_REPAIR_RAN" -eq 0 ] && return 1
  for env in "${APPROVER_ENVS[@]}"; do approver_env_ready "$env" || return 1; done
}
# Proves that the key authenticates as the App it is given with, before anything is stored (#1648), the same check
# rotate-approver-key.sh makes: a JWT signed by the key is sent to GET /app, and the App it names must be the given ID.
# The JWT goes to curl on stdin as a Bearer header, never in an argument. Prints the App's slug; nothing else is printed.
approver_key_proof() {
  local app_id="$1" pem="$2" now header payload signature jwt app
  b64url() { openssl base64 -A | tr '+/' '-_' | tr -d '='; }
  now="$(date +%s)"
  header="$(printf '%s' '{"alg":"RS256","typ":"JWT"}' | b64url)" || return 1
  payload="$(printf '{"iat":%d,"exp":%d,"iss":"%s"}' $((now - 60)) $((now + 540)) "$app_id" | b64url)" || return 1
  signature="$(printf '%s.%s' "$header" "$payload" | openssl dgst -sha256 -sign "$pem" | b64url)" || return 1
  jwt="$header.$payload.$signature"
  app="$(
    {
      printf 'url = "https://api.github.com/app"\n'
      printf 'header = "Accept: application/vnd.github+json"\n'
      printf 'header = "Authorization: Bearer %s"\n' "$jwt"
    } | curl -fsS --config - | ruby -rjson -e 'a = JSON.parse(STDIN.read); exit 1 unless a.fetch("id").to_s == ARGV[0]; puts a.fetch("slug")' "$app_id"
  )" || return 1
  [ -n "$app" ] || return 1
  printf '%s\n' "$app"
}
do_approver() {
  # An unreadable record cannot rule out an unfinished repair: refuse before any prompt (#1574 round 8).
  approver_repair_pending; [ $? -eq 2 ] \
    && { say "cannot read $DONE_FILE, so an unfinished repair cannot be ruled out. Fix that file, then run the wizard again."; return 1; }
  say "The back-merge PR (main into develop, after every release), the forward PRs (a fix"
  say "carried into develop or a newer release line) and the release PRs are approved by a"
  say "workflow, and only when they are untouched or provably the same change. Create a second"
  say "private GitHub App for that approval:"
  say "  name: muviss-approver   homepage: https://github.com/$REPO   webhook: off"
  say "  repository permissions: Pull requests RW, Metadata R. Nothing else."
  say "  where can it be installed: only this account"
  say "Then: generate a private key (.pem), and install the App on $REPO only."
  open_url "https://github.com/settings/apps/new"
  wait_enter || return 1
  local app_id pem env
  read -r -p "    App ID (numeric, on the App's page): " app_id
  read -r -p "    Path to the downloaded .pem: " pem
  [ -n "$app_id" ] && [ -f "$pem" ] || { say "need both"; return 1; }
  # A stored APPROVER_APP_ID cannot be read back, so this run cannot tell the same App from a different one. Storing a
  # different App leaves the previous App's approvals standing (#1604), so that is refused unless --allow-different-app
  # is given. The same App is rotated instead (rotate-approver-key.sh).
  local stored="" names env
  for env in "${APPROVER_ENVS[@]}"; do
    names="$(approver_secret_names "$env")" \
      || { say "could not read the secret names of $env, so it cannot be told whether APPROVER_APP_ID is stored there."; say "Nothing was stored."; return 1; }
    grep -qx APPROVER_APP_ID <<<"$names" && stored="$stored $env"
  done
  if [ -n "$stored" ] && [ "$ALLOW_DIFFERENT_APP" -ne 1 ]; then
    say "APPROVER_APP_ID is already stored in:$stored, and its value cannot be read back here."
    approver_repair_pending && say "An earlier repair did not finish (recorded in $DONE_FILE): run it again with --allow-different-app."
    # The rotation is not recommended here: it needs every environment ready (check_approver), which this path is not.
    for env in "${APPROVER_ENVS[@]}"; do approver_env_diagnosis "$env"; done
    say "A different App: run the wizard with --allow-different-app, then dismiss the previous App's approvals"
    say "on the open release and forward PRs by hand (docs/RELEASING.md, approver App)."
    say "Nothing was stored."
    return 1
  fi
  openssl rsa -in "$pem" -passin pass: -noout >/dev/null 2>&1 \
    || { say "the .pem does not parse as an unencrypted RSA private key; nothing was stored"; return 1; }
  # Proven before anything is written (#1648): a key that does not authenticate as this App is refused here, so a wrong,
  # revoked or foreign key is never stored as the approver's. The same proof rotate-approver-key.sh makes.
  local app
  app="$(approver_key_proof "$app_id" "$pem")" \
    || { say "the key could not be proven as app $app_id on GitHub (rejected, or no connection); nothing was stored. Check the App ID and the .pem, then run the wizard again."; return 1; }
  say "proof: the key authenticates as $app"
  # Refuse extra deployment rules before any environment is changed: the mode write below would otherwise
  # leave the environment in custom mode with the extra rule still present.
  local policies prior name rc
  for env in "${APPROVER_ENVS[@]}"; do
    approver_env_listed "$env"; rc=$?
    # A confirmed-absent environment has no rules yet: the PUT below creates it, and the checks after it still run.
    [ "$rc" -eq 1 ] && continue
    [ "$rc" -eq 0 ] || { say "could not list the environments; nothing was changed and the approver's key was not stored."; return 1; }
    policies="$(approver_policies "$env")" \
      || { say "could not read the deployment rules of $env; nothing was changed and the approver's key was not stored."; return 1; }
    if [ -n "$policies" ] && [ "$policies" != "branch:develop" ]; then
      say "The $env environment allows more than the develop branch: $policies"
      say "Remove the other deployment rules on the environment, then run the wizard again."
      say "Nothing was changed, and the approver's key was not stored."
      return 1
    fi
  done
  for env in "${APPROVER_ENVS[@]}"; do
    say "Its key goes into the '$env' environment, which only develop may use."
    printf '{"deployment_branch_policy":{"protected_branches":false,"custom_branch_policies":true}}' \
      | gh api -X PUT "repos/$REPO/environments/$env" --input - >/dev/null || return 1
    # Add the develop branch rule if it is missing, then verify the whole list
    # before either secret is written: a rule that is already there is not removed
    # by this script, so an extra one stops setup and is named for the owner.
    if [ "$(approver_policies "$env")" != "branch:develop" ]; then
      gh api -X POST "repos/$REPO/environments/$env/deployment-branch-policies" \
        -f name=develop -f type=branch >/dev/null || return 1
    fi
    if [ "$(approver_policies "$env")" != "branch:develop" ]; then
      say "The $env environment allows more than the develop branch: $(approver_policies "$env")"
      say "Remove the other deployment rules on the environment, then run the wizard again."
      say "The approver's key was not stored."
      return 1
    fi
  done
  # Both writes must succeed for an environment. On a failure, only the secrets this attempt created are removed, so the
  # next run finds the step not done. A secret that was already stored is never deleted: a write that succeeded may
  # have replaced it, and its previous value cannot be read back.
  for env in "${APPROVER_ENVS[@]}"; do
    prior="$(approver_secret_names "$env")" \
      || { say "could not read the secret names of $env; nothing more was stored. Run the wizard again."; return 1; }
    # Recorded before the first write and cleared only after both environments succeed (approver_repair_pending). If the
    # record cannot be written, no credential is written: a failed write later would otherwise leave no record.
    approver_repair_begin || { say "cannot read or write $DONE_FILE, so an unfinished repair cannot be ruled out; nothing was stored. Fix that file, then run the wizard again."; return 1; }
    # What this attempt reached: the ID is always attempted first; the key only after the ID write succeeded. Only those
    # are cleaned up, and only when they were absent before this attempt (round 9: a key that was never written is not
    # deleted, even if another run stored one after the snapshot).
    attempted_key=0
    if printf '%s' "$app_id" | gh secret set APPROVER_APP_ID --repo "$REPO" --env "$env" >/dev/null; then
      attempted_key=1
      gh secret set APPROVER_APP_PRIVATE_KEY --repo "$REPO" --env "$env" <"$pem" >/dev/null && continue
    fi
    say "Storing the approver's secrets in $env failed."
    if ! grep -qx APPROVER_APP_ID <<<"$prior"; then
      gh secret delete APPROVER_APP_ID --repo "$REPO" --env "$env" >/dev/null 2>&1 || true
    fi
    if [ "$attempted_key" -eq 1 ] && ! grep -qx APPROVER_APP_PRIVATE_KEY <<<"$prior"; then
      gh secret delete APPROVER_APP_PRIVATE_KEY --repo "$REPO" --env "$env" >/dev/null 2>&1 || true
    fi
    say "Secrets already stored in $env were left in place and may have been replaced. The unfinished repair is recorded"
    say "in $DONE_FILE, so the wizard will not report the approver ready until it completes. Run the wizard again with"
    say "--allow-different-app and the same App's current .pem. On another machine, which has no record, run that too."
    return 1
  done
  approver_repair_end || { say "both environments were written, but the repair record in $DONE_FILE could not be cleared; the approver stays not ready. Fix that file, then run the wizard again with --allow-different-app."; return 1; }
  APPROVER_REPAIR_RAN=1
  say "Delete the .pem from your downloads once it is in a password manager."
  say "To replace the key later: scripts/release/rotate-approver-key.sh --app-id $app_id --pem <new .pem>"
  return 0
}

# --- 5. rulesets ---------------------------------------------------------------
check_rulesets() {
  local names
  names="$(gh api "repos/$REPO/rulesets" --jq '.[].name' 2>/dev/null)"
  grep -qx main <<<"$names" && grep -qx develop <<<"$names" && grep -qx release-tags <<<"$names" \
    && grep -qx release-and-hotfix <<<"$names"
}
ruleset_branch() { # name ref merge_methods checks_json dismiss_stale last_push
  cat <<JSON
{
  "name": "$1", "target": "branch", "enforcement": "active",
  "conditions": { "ref_name": { "include": ["$2"], "exclude": [] } },
  "bypass_actors": [ { "actor_id": 5, "actor_type": "RepositoryRole", "bypass_mode": "always" } ],
  "rules": [
    { "type": "deletion" },
    { "type": "non_fast_forward" },
    { "type": "pull_request", "parameters": {
        "required_approving_review_count": 1,
        "dismiss_stale_reviews_on_push": $5,
        "require_code_owner_review": false,
        "require_last_push_approval": $6,
        "required_review_thread_resolution": false,
        "allowed_merge_methods": $3 } },
    { "type": "required_status_checks", "parameters": {
        "strict_required_status_checks_policy": false,
        "required_status_checks": $4 } }
  ]
}
JSON
}
# Status checks only: release/* and hotfix/* are pushed by the release App and by
# people, so no approval, deletion or non-fast-forward rule belongs here (#576, #985).
ruleset_checks_only() { # name refs_json checks_json
  cat <<JSON
{
  "name": "$1", "target": "branch", "enforcement": "active",
  "conditions": { "ref_name": { "include": $2, "exclude": [] } },
  "bypass_actors": [ { "actor_id": 5, "actor_type": "RepositoryRole", "bypass_mode": "always" } ],
  "rules": [
    { "type": "required_status_checks", "parameters": {
        "strict_required_status_checks_policy": false,
        "required_status_checks": $3 } }
  ]
}
JSON
}
do_rulesets() {
  local app_id
  app_id="$(gh variable get RELEASE_APP_ID --repo "$REPO" 2>/dev/null)"
  [ -n "$app_id" ] || { say "Do the release App step first (its ID goes on the tag ruleset)."; return 1; }
  say "main:    PR + 1 approval (CodeRabbit), merge commits only, CI + main guards"
  say "develop: PR + 1 approval, squash (features) or merge (back-merges), CI + landing guard"
  say "release/*, hotfix/*: CI checks only, no approval or deletion rule"
  say "v* tags: only admins and the release App may create, move or delete them"
  say "Admins (you) can bypass all four."
  # Each ruleset is created on its own, and only when its name is missing. A rerun
  # on a repo that already has some of them must add the rest: GitHub rejects a
  # second ruleset with the same name, so a single POST failure must not stop the
  # others. A failed read is an error, never an empty list.
  local existing missing="" name
  existing="$(gh api "repos/$REPO/rulesets" --jq '.[].name')" || { say "could not read the existing rulesets"; return 1; }
  for name in main develop release-and-hotfix release-tags; do
    grep -qx "$name" <<<"$existing" || missing="$missing $name"
  done
  [ -n "$missing" ] || { say "all four rulesets already exist"; return 0; }
  say "Missing:$missing (existing ones are left unchanged)"
  confirm "Create the missing rulesets?" || return 1
  # `ios` is left out on purpose while its UI smoke step is unreliable (#1567, #784);
  # it still runs on every PR. Put {"context":"ios"} back once it is green again.
  local c='{"context":"build"},{"context":"desktop"},{"context":"Release tooling tests"}'
  # Main dismisses a stale approval when its head moves (owner decision, 2026-12-15): the approver App re-approves each
  # safe head on the run for it (release-pr-approve.yml). Last-push approval stays off. Develop stays off (#986): turning
  # it on changes the review policy of every PR into develop.
  if ! grep -qx main <<<"$existing"; then
    ruleset_branch main refs/heads/main '["merge"]' \
      "[$c,{\"context\":\"PRs into main come from release/* or hotfix/*\"},{\"context\":\"Release notes are final\"}]" true false \
      | gh api -X POST "repos/$REPO/rulesets" --input - >/dev/null || return 1
  fi
  if ! grep -qx develop <<<"$existing"; then
    ruleset_branch develop refs/heads/develop '["squash","merge"]' \
      "[$c,{\"context\":\"Features reach the landing\"}]" false false \
      | gh api -X POST "repos/$REPO/rulesets" --input - >/dev/null || return 1
  fi
  if ! grep -qx release-and-hotfix <<<"$existing"; then
    ruleset_checks_only release-and-hotfix '["refs/heads/release/*","refs/heads/hotfix/*"]' "[$c]" \
      | gh api -X POST "repos/$REPO/rulesets" --input - >/dev/null || return 1
  fi
  if ! grep -qx release-tags <<<"$existing"; then
    cat <<JSON | gh api -X POST "repos/$REPO/rulesets" --input - >/dev/null || return 1
{
  "name": "release-tags", "target": "tag", "enforcement": "active",
  "conditions": { "ref_name": { "include": ["refs/tags/v*"], "exclude": [] } },
  "bypass_actors": [
    { "actor_id": 5, "actor_type": "RepositoryRole", "bypass_mode": "always" },
    { "actor_id": $app_id, "actor_type": "Integration", "bypass_mode": "always" }
  ],
  "rules": [ { "type": "creation" }, { "type": "update" }, { "type": "deletion" } ]
}
JSON
  fi
}

# --- 6. the production environment ----------------------------------------------
check_env() { [ "$(gh api "repos/$REPO/environments/production" --jq '[.protection_rules[]?|select(.type=="required_reviewers")]|length' 2>/dev/null)" = 1 ]; }
do_env() {
  say "release.yml's promote job waits in the 'production' environment for your approval."
  confirm "Create it with you as the required reviewer?" || return 1
  local me
  me="$(gh api user --jq .id)"
  printf '{"reviewers":[{"type":"User","id":%s}],"deployment_branch_policy":null}' "$me" \
    | gh api -X PUT "repos/$REPO/environments/production" --input - >/dev/null
}

# --- 7. release keystore -----------------------------------------------------------
# The four signing secrets are one set. A run that stops part-way leaves some of them, possibly with a stale key password, so
# the set is done only with all four present and no record of an unfinished run (#1574 round 10). An unreadable record is
# not clear, as for the App and approver records.
KEYSTORE_REPAIR_MARK=keystore-repair-pending
release_keystore_repair_clear() { marked "$KEYSTORE_REPAIR_MARK"; [ $? -eq 1 ]; }
check_keystore() { has_secret KEYSTORE_BASE64 && has_secret RELEASE_STORE_PASSWORD && has_secret RELEASE_KEY_ALIAS && has_secret RELEASE_KEY_PASSWORD && release_keystore_repair_clear; }
do_keystore() {
  # An unreadable record cannot rule out an unfinished set: refuse before any prompt.
  marked "$KEYSTORE_REPAIR_MARK"; [ $? -eq 2 ] \
    && { say "cannot read $DONE_FILE, so an unfinished signing set cannot be ruled out. Fix that file, then run the wizard again."; return 1; }
  say "The upload key Play App Signing will trust (docs/RELEASING.md §1). Keep the"
  say "file and passwords in a password manager — losing them means a key reset request."
  local ks
  read -r -p "    Path to an existing keystore (empty = generate ~/muviss-upload.jks): " ks
  if [ -z "$ks" ]; then
    ks="$HOME/muviss-upload.jks"
    keytool -genkeypair -v -keystore "$ks" -alias upload -keyalg RSA -keysize 4096 -validity 10000 || return 1
  fi
  [ -f "$ks" ] || { say "no such file: $ks"; return 1; }
  local alias sp kp
  read -r -s -p "    Keystore password: " sp; echo
  # Passwords go to keytool through the environment (`-storepass:env`), never
  # as arguments, which any process on the machine can read from `ps`.
  export MUVISS_KS_PASS="$sp"
  # Read the alias out of the file instead of asking: a typed alias that does
  # not match fails only at signReleaseBundle, minutes into a CI build.
  alias="$(keytool -list -keystore "$ks" -storepass:env MUVISS_KS_PASS 2>/dev/null | awk -F, '/PrivateKeyEntry/ {print $1; exit}')"
  [ -n "$alias" ] || { unset MUVISS_KS_PASS; say "could not open $ks with that password, or it holds no private key"; return 1; }
  say "key alias in $ks: $alias"
  # keytool writes PKCS12, where the key password is the store password; a
  # separate prompt only invites a mismatch ("Given final block not properly
  # padded" at signing). Ask only when the store password does not open the
  # key. `-certreq` is the check because it needs the private key itself.
  key_opens() {
    MUVISS_KEY_PASS="$1" keytool -certreq -keystore "$ks" -storepass:env MUVISS_KS_PASS \
      -alias "$alias" -keypass:env MUVISS_KEY_PASS >/dev/null 2>&1
  }
  kp="$sp"
  if ! key_opens "$kp"; then
    read -r -s -p "    Key password (differs from the store's): " kp; echo
    key_opens "$kp" || { unset MUVISS_KS_PASS; say "that key password does not open '$alias'"; return 1; }
  fi
  unset MUVISS_KS_PASS
  # The four writes are one set: recorded before the first, cleared after the last. A failed write leaves the record, so the
  # step stays open and a retry rewrites all four. Each later write stops the run on failure.
  mark "$KEYSTORE_REPAIR_MARK" || { say "cannot read or write $DONE_FILE, so the signing set cannot be recorded as unfinished; nothing was stored. Fix that file, then run the wizard again."; return 1; }
  base64 <"$ks" | tr -d '\n' | gh secret set KEYSTORE_BASE64 --repo "$REPO" || { say "could not set KEYSTORE_BASE64; the signing set stays unfinished. Run the wizard again."; return 1; }
  gh secret set RELEASE_STORE_PASSWORD --repo "$REPO" --body "$sp" || { say "could not set RELEASE_STORE_PASSWORD; the signing set stays unfinished. Run the wizard again."; return 1; }
  gh secret set RELEASE_KEY_ALIAS --repo "$REPO" --body "$alias" || { say "could not set RELEASE_KEY_ALIAS; the signing set stays unfinished. Run the wizard again."; return 1; }
  gh secret set RELEASE_KEY_PASSWORD --repo "$REPO" --body "$kp" || { say "could not set RELEASE_KEY_PASSWORD; the signing set stays unfinished. Run the wizard again."; return 1; }
  record_clear "$KEYSTORE_REPAIR_MARK" || { say "all four secrets are set, but the record in $DONE_FILE could not be cleared; the step stays open. Run the wizard again."; return 1; }
  say "For local release builds, put RELEASE_STORE_FILE=$ks and the three values in local.properties."
}

# --- 8. Play: the app, the first upload, Play App Signing ------------------------
check_play_app() { marked play-app; }
do_play_app() {
  say "The Play API cannot create an app or its first release, so this one is by hand:"
  say "  1. Create app 'Muviss' (default language en-US, App, Free)."
  say "  2. Build a signed AAB locally:  ./gradlew :app:androidApp:bundleRelease"
  say "     (needs the keystore values in local.properties; full git clone)"
  say "  3. Testing → Internal testing → Create release → upload the AAB."
  say "     Accept Play App Signing when offered (Google keeps the app key; yours is the upload key)."
  say "  4. Add yourself as an internal tester and install from the opt-in link."
  open_url "https://play.google.com/console/developers"
  wait_enter && mark play-app
}

# --- 9. Play service account ----------------------------------------------------------
check_play_sa() { has_secret PLAY_SERVICE_ACCOUNT_JSON; }
do_play_sa() {
  say "fastlane uploads and promotes with a service account (docs/RELEASING.md §5):"
  say "  1. Google Cloud: create a service account in a project of yours; create a JSON key."
  say "  2. Play Console → Users and permissions → Invite the service account's email,"
  say "     app: Muviss, permissions: Release to production, Release apps to testing tracks,"
  say "     Manage testing tracks, Edit store listing."
  say "     For the Play reviews -> GitHub issues connector (EPIC 48) also tick 'Reply to reviews':"
  say "     Play has no read-only reviews permission, so the account could reply; nothing here does."
  open_url "https://console.cloud.google.com/iam-admin/serviceaccounts"
  wait_enter || return 1
  local json
  read -r -p "    Path to the service account JSON key: " json
  [ -f "$json" ] || { say "no such file"; return 1; }
  gh secret set PLAY_SERVICE_ACCOUNT_JSON --repo "$REPO" <"$json"
  say "Delete the key file once it is stored safely."
}

# --- 10. Play Console forms -------------------------------------------------------------
check_play_forms() { marked play-forms; }
do_play_forms() {
  say "Policy → App content, each from the repo's own answers:"
  say "  Privacy policy:  https://muvissapp.com/privacy/"
  say "  Data safety:     docs/store/DATA_SAFETY.md"
  say "  Ads: no · Target audience: 13+ (no children) · Content rating questionnaire"
  say "  Category: Entertainment · contact email · no account (local-only v1, ADR 0024)"
  open_url "https://play.google.com/console/developers"
  wait_enter && mark play-forms
}

# --- 11. optional secrets ---------------------------------------------------------------
check_optional() { has_secret TMDB_API_KEY && has_secret SENTRY_DSN && has_secret CONFIGCAT_SDK_KEY; }
do_optional() {
  say "Release builds without TMDB_API_KEY cannot search; without SENTRY_DSN crash reporting no-ops."
  say "Sentry mapping upload also wants SENTRY_AUTH_TOKEN, SENTRY_ORG, SENTRY_PROJECT."
  say "CONFIGCAT_SDK_KEY (EPIC 45) switches remote config on; blank = defaults only. Use a READ-ONLY SDK key"
  say "from a ConfigCat product with EU data governance (docs/RELEASING.md, 'Remote config')."
  say "The Sentry token needs event:read for the Play ramp gate and, for the crash -> GitHub issue connector"
  say "(#300), event:write to resolve a crash when its issue is closed (docs/RELEASING.md, 'Sentry to GitHub')."
  say "TALLY_API_KEY + TALLY_FEATURE_REQUEST_FORM_ID (#448) and TALLY_BUG_REPORT_FORM_ID (#449) let the hourly"
  say "connector turn each form response into a GitHub issue (docs/RELEASING.md, 'Feature requests to issue')."
  local name val
  for name in TMDB_API_KEY TMDB_READ_TOKEN CONFIGCAT_SDK_KEY SENTRY_DSN SENTRY_AUTH_TOKEN SENTRY_ORG SENTRY_PROJECT TALLY_API_KEY TALLY_FEATURE_REQUEST_FORM_ID TALLY_BUG_REPORT_FORM_ID; do
    has_secret "$name" && continue
    read -r -s -p "    $name (empty = skip): " val; echo
    [ -z "$val" ] || gh secret set "$name" --repo "$REPO" --body "$val"
  done
}

bold "Muviss release setup — $REPO"
step "develop is the default branch"                       check_develop    do_develop
step "the no-landing label exists"                         check_labels     do_labels
step "CodeRabbit is installed"                             check_coderabbit do_coderabbit
step "the muviss-release GitHub App's secrets are set"      check_app        do_app
step "the release App can read Actions and Checks"         check_app_perms  do_app_perms
step "rulesets protect main, develop, release/hotfix branches and v* tags"          check_rulesets   do_rulesets
step "the approver App can approve the back-merge PR"      check_approver   do_approver
step "the production environment needs your approval"      check_env        do_env
step "the release keystore secrets are set"                check_keystore   do_keystore
step "TMDB and Sentry secrets are set"                     check_optional   do_optional
step "Play: app created, first AAB uploaded, App Signing"  check_play_app   do_play_app
step "Play: service account secret is set"                 check_play_sa    do_play_sa
step "Play: App content forms are complete"                check_play_forms do_play_forms

bold "Then"
say "Cut the first candidate:  scripts/release/start-release.sh 1.0.0"
say "After Play approves the first production release, set PLAY_RELEASE_STATUS:"
say "  gh variable set PLAY_RELEASE_STATUS --body completed"
