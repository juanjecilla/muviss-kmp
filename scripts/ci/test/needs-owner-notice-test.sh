#!/bin/bash
# Tests for scripts/ci/needs-owner-notice.sh and its workflow, against a fake `gh` on PATH.
#   scripts/ci/test/needs-owner-notice-test.sh
set -uo pipefail
CI="$(cd "$(dirname "$0")/.." && pwd)"
ROOT="$(cd "$CI/../.." && pwd)"
SCRIPT="$CI/needs-owner-notice.sh"
WORKFLOW="$ROOT/.github/workflows/needs-owner-notice.yml"
failures=0
pass() { printf '  \033[32mok\033[0m   %s\n' "$1"; }
fail() { printf '  \033[31mFAIL\033[0m %s\n' "$1"; failures=$((failures + 1)); }
expect_eq() { if [ "$2" = "$3" ]; then pass "$1"; else fail "$1: expected '$3', got '$2'"; fi; }

# A fake gh: records every call; answers the comment listing with $FAKE_COMMENTS (a JSON array of
# {user:{login},body}, run through the --jq expression the script passes, as gh does); writes the POST body.
work="$(mktemp -d)"
mkdir -p "$work/bin"
cat >"$work/bin/gh" <<'FAKE'
#!/bin/bash
echo "$*" >>"$GH_LOG"
case "$*" in
  *"-X POST"*)
    for a in "$@"; do case "$a" in body=*) printf '%s' "${a#body=}" >"$GH_BODY" ;; esac; done
    ;;
  *"/labels"*)
    printf '%s\n' "${FAKE_LABELS:-needs-owner}"
    ;;
  *)
    jqexpr=""
    prev=""
    for a in "$@"; do
      if [ "$prev" = "--jq" ]; then jqexpr="$a"; fi
      prev="$a"
    done
    printf '%s' "${FAKE_COMMENTS:-[]}" | jq -r "$jqexpr"
    ;;
esac
FAKE
chmod +x "$work/bin/gh"

# One listed comment as the API returns it: <login> <body> -> a JSON array.
comment_by() { jq -cn --arg l "$1" --arg b "$2" '[{user: {login: $l}, body: $b}]'; }

run() { # <number> <owner> <existing comments as JSON> [labels, one per line] -> sets rc, posted, body
  : >"$work/gh.log"
  rm -f "$work/body.txt"
  PATH="$work/bin:$PATH" GH_LOG="$work/gh.log" GH_BODY="$work/body.txt" FAKE_COMMENTS="$3" \
    FAKE_LABELS="${4-needs-owner}" \
    GH_TOKEN=x REPO=acme/app OWNER="$2" NUMBER="$1" bash "$SCRIPT" >/dev/null 2>&1
  rc=$?
  posted="$(grep -c -- '-X POST' "$work/gh.log" || true)"
  body="$(cat "$work/body.txt" 2>/dev/null || true)"
}

NOTICE='<!-- needs-owner-notice -->
@alice ...'

echo "needs-owner-notice.sh"
run 42 alice "[]"
expect_eq "first notice exits 0" "$rc" "0"
expect_eq "first notice posts exactly once" "$posted" "1"
case "$body" in *"@alice this item is waiting on you"*) pass "body mentions the owner" ;; *) fail "body mentions the owner: $body" ;; esac
case "$body" in *"<!-- needs-owner-notice -->"*) pass "body carries the marker" ;; *) fail "body carries the marker" ;; esac
case "$body" in *"label%3Aneeds-owner"*) pass "body links the saved filter" ;; *) fail "body links the saved filter" ;; esac

run 42 alice "$(comment_by github-actions[bot] "$NOTICE")"
expect_eq "a second run is a no-op when the bot's notice exists" "$posted" "0"
expect_eq "a second run exits 0" "$rc" "0"

run 42 alice "$(comment_by alice "$NOTICE")"
expect_eq "a human quoting the marker does not suppress the first notice" "$posted" "1"

run 42 alice "$(comment_by some-other-bot[bot] "$NOTICE")"
expect_eq "another bot quoting the marker does not suppress the notice" "$posted" "1"

run 42 alice "$(comment_by alice "a comment without the marker")"
expect_eq "a comment without the marker does not suppress the notice" "$posted" "1"

run 42 alice "[]" "bug"
expect_eq "a removed needs-owner label posts nothing" "$posted" "0"
expect_eq "a removed needs-owner label exits 0" "$rc" "0"

run 42 alice "[]" "needs-owner-later"
expect_eq "a similarly named label does not count as needs-owner" "$posted" "0"

run "42; rm -rf /" alice "[]"
expect_eq "a non-numeric number is refused" "$rc" "1"
expect_eq "a non-numeric number posts nothing" "$posted" "0"

run 42 "alice/../x" "[]"
expect_eq "an owner that is not a login is refused" "$rc" "1"

run 42 "" "[]"
expect_eq "a missing owner is refused" "$rc" "1"

echo "needs-owner-notice.yml"
if grep -Eq 'toJSON\(github\.event|github\.event\.(issue|pull_request)\.(title|body|head\.ref)|head_ref|head\.sha' "$WORKFLOW"; then
  fail "workflow reads PR-controlled text or the head"
else
  pass "workflow reads no PR-controlled text or head ref"
fi
if grep -Eq 'github\.event\.(issue|pull_request)\.(title|body|head\.ref)' "$ROOT/scripts/ci/needs-owner-notice.sh"; then
  fail "script reads PR-controlled text"
else
  pass "script reads no PR-controlled text"
fi
if grep -Eq '^permissions: \{\}' "$WORKFLOW" && grep -Eq '^    if: github\.event\.label\.name == .needs-owner.' "$WORKFLOW"; then
  pass "top-level permissions are empty and the job is gated on the label"
else
  fail "top-level permissions empty and job gated on the label"
fi
if grep -Eq 'ref: \$\{\{ github\.event\.repository\.default_branch \}\}' "$WORKFLOW"; then
  pass "checkout pins the default branch, not the PR head"
else
  fail "checkout pins the default branch"
fi
if grep -Eq '^      - uses: actions/checkout' "$WORKFLOW" && grep -Eq '^          sparse-checkout: scripts/ci$' "$WORKFLOW"; then
  pass "checkout sparse-checks out the scripts/ci directory"
else
  fail "checkout sparse-checks out the scripts/ci directory"
fi
job_perms="$(awk '/^    permissions:/{f=1;next} f&&/^    [a-z]/{f=0} f' "$WORKFLOW")"
if printf '%s\n' "$job_perms" | grep -Eq '^      contents: read$' \
  && printf '%s\n' "$job_perms" | grep -Eq '^      issues: write$' \
  && printf '%s\n' "$job_perms" | grep -Eq '^      pull-requests: write$' \
  && [ "$(printf '%s\n' "$job_perms" | grep -cE '^      [a-z-]+: ')" -eq 3 ]; then
  pass "job permissions are contents: read, issues: write and pull-requests: write only"
else
  fail "job permissions are contents, issues and pull-requests write only: $job_perms"
fi
if grep -Eq 'group: needs-owner-notice-\$\{\{ github\.event\.issue\.number \|\| github\.event\.pull_request\.number \}\}' "$WORKFLOW" \
  && grep -Eq 'cancel-in-progress: false' "$WORKFLOW"; then
  pass "concurrency is per item and does not cancel a running notice"
else
  fail "concurrency is per item and does not cancel a running notice"
fi

rm -rf "$work"
if [ "$failures" -eq 0 ]; then
  echo "all passed"
else
  echo "$failures failure(s)"
  exit 1
fi
