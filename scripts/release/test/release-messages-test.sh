#!/bin/bash
# What the release scripts say: the store notes' text, the next step after a cut, and what a failed key write leaves
# behind (#1580, #1494, #1651). Throwaway repositories and stubs only.
#   scripts/release/test/release-messages-test.sh
set -uo pipefail
SCRIPTS="$(cd "$(dirname "$0")/.." && pwd)"
REPO_ROOT="$(cd "$SCRIPTS/../.." && pwd)"
failures=0
pass() { printf '  \033[32mok\033[0m   %s\n' "$1"; }
fail() { printf '  \033[31mFAIL\033[0m %s\n' "$1"; failures=$((failures + 1)); }
must() { "$@" || { printf '  \033[31mSETUP FAILED\033[0m %s\n' "$*" >&2; exit 1; }; }
expect_eq() { if [ "$2" = "$3" ]; then pass "$1"; else fail "$1: expected '$3', got '$2'"; fi; }
expect_has() { if grep -qF -- "$3" <<<"$2"; then pass "$1"; else fail "$1: no '$3' in: $2"; fi; }
expect_no() { if grep -qF -- "$3" <<<"$2"; then fail "$1: '$3' is in: $2"; else pass "$1"; fi; }
commit() { must git -C "$1" commit -q --allow-empty -m "$2"; }

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

# A repository with a bare origin, a v1.0.0 on develop and main, and the scripts a cut runs.
new_release_repo() { # <name>
  local dir="$work/$1" l
  must git init -q --bare -b develop "$dir.git"
  must git init -q -b develop "$dir"
  git -C "$dir" config user.email t@example.com
  git -C "$dir" config user.name test
  git -C "$dir" config commit.gpgsign false
  git -C "$dir" config tag.gpgsign false
  mkdir -p "$dir/scripts/release" "$dir/scripts/store"
  must cp "$SCRIPTS/start-release.sh" "$SCRIPTS/release-notes.sh" "$SCRIPTS/previous-release.sh" "$dir/scripts/release/"
  must cp "$REPO_ROOT/scripts/store/check-listing.sh" "$dir/scripts/store/"
  for l in en-US es-ES; do
    mkdir -p "$dir/fastlane/metadata/android/$l"
    for f in title short_description full_description; do echo T >"$dir/fastlane/metadata/android/$l/$f.txt"; done
  done
  must git -C "$dir" add -A
  commit "$dir" "chore: init"
  must git -C "$dir" tag -a v1.0.0 -m t
  must git -C "$dir" branch main
  must git -C "$dir" remote add origin "$dir.git"
  must git -C "$dir" push -q origin develop main --tags
}

echo "release-notes.sh strips a list of references (#1580)"
new_release_repo notes; n="$work/notes"
# The subject 1.7.1 shipped as "(#1095,)": the squash number went first, then the last reference of the list.
commit "$n" "fix(nextpick): late events on a finished session no longer crash Pick Session (#1095, #1164) (#1485)"
commit "$n" "fix(search): a stray comma (#1095,)"
commit "$n" "fix(lists): a semicolon list (#11; #12)"
commit "$n" "fix(lists): references then an epic (#13, #14) (EPIC 9) (#15)"
commit "$n" "fix(lists): a crash (#17, #18) on start (#19)"
commit "$n" "fix(lists): keeps its own words (beta, really) (#16)"
notes="$(cd "$n" && env -u GH_TOKEN scripts/release/release-notes.sh 1.0.1 2>/dev/null)"
line() { grep -F -- "- $1" <<<"$notes"; }
expect_eq "a list of references leaves nothing behind" "$(line 'Late events')" "- Late events on a finished session no longer crash Pick Session"
expect_eq "a reference with a trailing comma is removed" "$(line 'A stray comma')" "- A stray comma"
expect_eq "a semicolon list is removed" "$(line 'A semicolon list')" "- A semicolon list"
expect_eq "a list before an epic is removed" "$(line 'References then')" "- References then an epic"
expect_eq "a list in the middle of the line is removed" "$(line 'A crash')" "- A crash on start"
expect_eq "other text in parentheses stays" "$(line 'Keeps its own')" "- Keeps its own words (beta, really)"

echo "start-release.sh says what happens next (#1494)"
new_release_repo hotfix; h="$work/hotfix"
out="$(cd "$h" && env -u GH_TOKEN scripts/release/start-release.sh 1.0.1 --hotfix 2>&1)"; rc=$?
expect_eq "the hotfix is cut" "$rc" "0"
expect_no "a hotfix is not promised the Sunday step" "$out" "the Sunday step promotes"
expect_has "it says the candidate is not uploaded to Play" "$out" "not uploaded to Play"
expect_has "it says production is a manual merge" "$out" "open a PR from hotfix/1.0.1 into main, merge it by hand"
expect_has "and that the production environment is approved" "$out" "approve the production environment"
new_release_repo release; r="$work/release"
commit "$r" "feat(lists): x"; must git -C "$r" push -q origin develop
out="$(cd "$r" && env -u GH_TOKEN scripts/release/start-release.sh 1.1.0 2>&1)"; rc=$?
expect_eq "the release is cut" "$rc" "0"
expect_has "a release still names the Sunday step" "$out" "the Sunday step promotes release/1.1.0"

echo "rotate-approver-key.sh names the App ID write a failed key write leaves (#1651)"
k="$work/rotate"; mkdir -p "$k/checkout/scripts/release" "$k/bin" "$k/state"
# A copy in a throwaway checkout, so the real one's git directory is never used.
must git init -q "$k/checkout"
must cp "$SCRIPTS/rotate-approver-key.sh" "$k/checkout/scripts/release/"
must openssl genrsa -out "$k/key.pem" 2048 2>/dev/null
cat >"$k/bin/gh" <<'STUB'
#!/bin/bash
# fail.ENV.NAME makes that write fail; a stored secret is recorded as set.ENV.NAME.
S="$ROT_STATE"; env="$(sed -n 's/.*--env \([^ ]*\).*/\1/p' <<<"$*")"
case "$*" in
  "auth status"*) ;;
  "repo view"*) echo owner/repo ;;
  *"deployment-branch-policies"*) echo branch:develop ;;
  "secret list"*) printf 'APPROVER_APP_ID\nAPPROVER_APP_PRIVATE_KEY\n' ;;
  "secret set"*) [ -e "$S/fail.$env.$3" ] && { cat >/dev/null; exit 1; }; cat >"$S/set.$env.$3" ;;
  *"/environments/"*) echo "false true" ;;
  *) exit 1 ;;
esac
STUB
printf '#!/bin/bash\ncat >/dev/null\necho '\''{"slug":"approver","id":42}'\''\n' >"$k/bin/curl"
must chmod +x "$k/bin/gh" "$k/bin/curl"
rotate() { # <state of the failing write> <args...>
  local failing="$1"; shift
  rm -f "$k/state"/*; : >"$k/state/fail.$failing"
  (unset GH_REPO; PATH="$k/bin:$PATH" ROT_STATE="$k/state" "$k/checkout/scripts/release/rotate-approver-key.sh" --app-id 42 --pem "$k/key.pem" "$@" 2>&1)
}
out="$(rotate back-merge.APPROVER_APP_PRIVATE_KEY --allow-different-app)"; rc=$?
expect_eq "a failed key write after the ID write fails the run" "$rc" "1"
expect_eq "the ID write had completed" "$(cat "$k/state/set.back-merge.APPROVER_APP_ID" 2>/dev/null)" "42"
expect_has "the message names the completed ID write and its new value" "$out" "APPROVER_APP_ID in back-merge was already replaced and is now 42"
expect_has "and keeps the rerun instruction" "$out" "Rerun this script"
expect_no "and does not say the environment is untouched" "$out" "back-merge was not updated"
out="$(rotate release-approval.APPROVER_APP_PRIVATE_KEY --allow-different-app)"
expect_has "a failure in the second environment names that one" "$out" "APPROVER_APP_ID in release-approval was already replaced and is now 42"
out="$(rotate back-merge.APPROVER_APP_PRIVATE_KEY)"; rc=$?
expect_eq "a key-only run fails too" "$rc" "1"
expect_no "and claims no ID write" "$out" "was already replaced"
expect_has "and says the environment was not updated" "$out" "back-merge was not updated"
out="$(rotate back-merge.APPROVER_APP_ID --allow-different-app)"
expect_has "a failed ID write is named as before" "$out" "could not set APPROVER_APP_ID in back-merge"
expect_no "and claims no completed ID write" "$out" "was already replaced"

echo "rotate-approver-key.sh does not claim both environments hold the same key (#1605)"
out="$(rotate none --allow-different-app)"; rc=$?
expect_eq "a rotation that writes both environments completes" "$rc" "0"
expect_has "its completion says the values cannot be read back" "$out" "The values cannot be read back"
expect_has "and that this does not show both environments hold the same key" "$out" "this does not show that both environments hold the same key"
expect_no "and no longer states that both hold the new key" "$out" "both environments hold the new key"

echo
if [ "$failures" -eq 0 ]; then echo "all passed"; else echo "$failures failed"; exit 1; fi
