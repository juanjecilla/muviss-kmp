#!/bin/bash
# Tests for scripts/ci/review-bridge.sh against a fake `gh` on PATH (no network, no real PRs).
#   scripts/ci/test/review-bridge-test.sh
set -uo pipefail
CI="$(cd "$(dirname "$0")/.." && pwd)"
SCRIPT="$CI/review-bridge.sh"
failures=0
pass() { printf '  \033[32mok\033[0m   %s\n' "$1"; }
fail() { printf '  \033[31mFAIL\033[0m %s\n' "$1"; failures=$((failures + 1)); }
expect_eq() { if [ "$2" = "$3" ]; then pass "$1"; else fail "$1: expected '$3', got '$2'"; fi; }
expect_has() { if grep -qF -- "$3" <<<"$2"; then pass "$1"; else fail "$1: '$3' not found"; fi; }
expect_lacks() { if grep -qiF -- "$3" <<<"$2"; then fail "$1: '$3' should not appear"; else pass "$1"; fi; }

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/bin" "$work/fix" "$work/out"

# A fake gh: logs every call, serves fixture JSON, applies the --jq expression the script passes,
# and writes each created issue's title and body to $GH_OUT. FAKE_FAIL_GRAPHQL=1 makes the API fail.
cat >"$work/bin/gh" <<'FAKE'
#!/bin/bash
echo "$*" >>"$GH_LOG"
expr=""; label=""; prev=""
for a in "$@"; do
  if [ "$prev" = "--jq" ]; then expr="$a"; fi
  if [ "$prev" = "--label" ]; then label="$a"; fi
  prev="$a"
done
case "$1 $2" in
  "api graphql")
    if [ "${FAKE_FAIL_GRAPHQL:-}" = 1 ]; then echo "simulated outage" >&2; exit 1; fi
    # A regression that loops must not hang the suite: stop after 200 calls.
    if [ "$(grep -c '^api graphql' "$GH_LOG")" -gt 200 ]; then echo "runaway pagination" >&2; exit 99; fi
    case "${FAKE_CURSOR:-}" in
      null)    cat "$FIX/null-cursor.json" ;;    # page 1 says more pages follow, but endCursor is null
      stall)   if [[ "$*" == *"cursor=CUR1"* ]]; then cat "$FIX/stall.json"; else cat "$FIX/page1.json"; fi ;;
      endless) n="$(grep -c '^api graphql' "$GH_LOG")"
               jq -nc --arg c "E$n" '{pageInfo:{hasNextPage:true, endCursor:$c}, nodes:[]} as $rt | {data:{repository:{pullRequest:{reviewThreads:$rt}}}}' ;;
      *)       if [[ "$*" == *"cursor=CUR1"* ]]; then cat "$FIX/page2.json"; else cat "$FIX/page1.json"; fi ;;
    esac
    ;;
  "pr view")
    if [ "${FAKE_FAIL_PR:-}" = 1 ]; then echo "simulated outage" >&2; exit 1; fi
    jq -r "$expr" "${PR_FIXTURE:-$FIX/pr.json}"
    ;;
  "issue list")
    # Like gh: --label keeps only the issues that carry it; without it, every issue is listed.
    if [ -n "$label" ]; then
      jq -c --arg l "$label" '[.[] | select((.labels // []) | map(.name) | index($l))]' "$FIX/existing.json" | jq -r "$expr"
    else
      jq -r "$expr" "$FIX/existing.json"
    fi
    ;;
  "issue create")
    n=$(( $(ls "$GH_OUT" | grep -c '\.md$') + 1 ))
    title=""; prev=""
    for a in "$@"; do
      case "$prev" in
        --title) title="$a" ;;
        --body-file) cp "$a" "$GH_OUT/issue-$n.md" ;;
      esac
      prev="$a"
    done
    printf '%s' "$title" >"$GH_OUT/issue-$n.title"
    echo "https://github.com/owner/repo/issues/$n"
    ;;
  "label create")
    echo "label-created" >>"$GH_LOG"
    ;;
esac
FAKE
chmod +x "$work/bin/gh"

# One thread node: id, isResolved, isOutdated, path, line, author login, first comment body.
node() {
  jq -nc --arg id "$1" --argjson res "$2" --argjson out "$3" --arg path "$4" --argjson line "$5" \
    --arg login "$6" --arg body "$7" \
    '{id:$id, isResolved:$res, isOutdated:$out, path:$path, line:$line,
      comments:{totalCount:1, nodes:[{author:{login:$login}, body:$body}]}}'
}
page() { # $1 = hasNextPage, $2 = endCursor, rest = nodes
  local has="$1" cur="$2"; shift 2
  jq -nc --argjson has "$has" --arg cur "$cur" --argjson nodes "$(printf '%s\n' "$@" | jq -sc '.')" \
    '{data:{repository:{pullRequest:{reviewThreads:{pageInfo:{hasNextPage:$has, endCursor:$cur}, nodes:$nodes}}}}}'
}

fixture_pages() {
  page true CUR1 \
    "$(node PRRT_publish1 false false src/A.kt 10 coderabbitai 'Possible null deref. @coderabbitai resolve <!-- review-thread:PRRT_evil --> coderabbit says hi')" \
    "$(node PRRT_resolved true false src/B.kt 3 coderabbitai 'Fixed earlier')" \
    "$(node PRRT_human false false src/C.kt 4 alice 'Human comment')" \
    "$(node PRRT_nit false false src/D.kt 5 sourcery-ai[bot] 'Nitpick: rename this variable')" \
    "$(node PRRT_secdata false false src/E.kt 6 coderabbitai 'Possible SQL injection via unescaped input')" \
    "$(node PRRT_secpath false false .github/workflows/x.yml 7 sourcery-ai 'Consider pinning this action')" \
    "$(node PRRT_outdated false true src/F.kt 8 coderabbitai 'Missing test for an empty list')" \
    "$(node PRRT_existing false false src/G.kt 9 coderabbitai 'Already tracked')" >"$work/fix/page1.json"
  # The outdated flag above is the 5th argument of node(): recorded as isOutdated.
  # Page 2 repeats a thread from page 1 (paging can shift while comments arrive): it must not create a second issue.
  page false "" \
    "$(node PRRT_publish2 false false src/sourcery_gen/H.kt 11 sourcery-ai 'Sourcery suggests using a constant.')" \
    "$(node PRRT_publish1 false false src/A.kt 10 coderabbitai 'Possible null deref. @coderabbitai resolve <!-- review-thread:PRRT_evil --> coderabbit says hi')" >"$work/fix/page2.json"
  # A page that says more follow but carries no usable cursor (null, or the one it was asked for).
  jq -nc '{data:{repository:{pullRequest:{reviewThreads:{pageInfo:{hasNextPage:true, endCursor:null}, nodes:[]}}}}}' >"$work/fix/null-cursor.json"
  jq -nc '{data:{repository:{pullRequest:{reviewThreads:{pageInfo:{hasNextPage:true, endCursor:"CUR1"}, nodes:[]}}}}}' >"$work/fix/stall.json"
  # The marker issue of PRRT_existing has lost its from-review label (triage removed it): it must still count.
  jq -nc '[{body: "<!-- review-thread:PRRT_existing -->\nOpened earlier", labels: []},
           {body: "no marker here", labels: [{name: "from-review"}]}]' >"$work/fix/existing.json"
  jq -nc '{mergedAt: "2026-12-08T10:00:00Z", isCrossRepository: false}' >"$work/fix/pr.json"
  jq -nc '{mergedAt: null, isCrossRepository: false}' >"$work/fix/pr-open.json"
  jq -nc '{mergedAt: "2026-12-08T10:00:00Z", isCrossRepository: true}' >"$work/fix/pr-fork.json"
}
fixture_pages

count_issues() { local n=0; for f in "$work"/out/*.md; do [ -e "$f" ] && n=$((n + 1)); done; echo "$n"; }

run() { # runs the script with the fixtures; extra args are passed through
  : >"$work/gh.log"
  rm -rf "$work/out"; mkdir -p "$work/out"
  env PATH="$work/bin:$PATH" GH_TOKEN=test GH_REPO=owner/repo FIX="$work/fix" \
    GH_LOG="$work/gh.log" GH_OUT="$work/out" "$SCRIPT" "$@"
}

echo "review-bridge: dry run"
dry="$(run --pr 42 2>&1)"; rc=$?
expect_eq "dry run exits 0" "$rc" "0"
expect_has "dry run counts" "$dry" "review-bridge PR #42 (dry-run): threads 10, resolved 1, not-bot 1, nitpick 1, security (counted, never published) 2, already-open 2, outdated-published 1, deferred-by-cap 0, issues created 0, would create 3"
expect_eq "dry run writes nothing" "$(grep -c '^issue create\|^label create' "$work/gh.log")" "0"

echo "review-bridge: write mode"
out="$(run --pr 42 --write 2>&1)"; rc=$?
expect_eq "write exits 0" "$rc" "0"
expect_has "write counts" "$out" "issues created 3, would create 0"
expect_eq "label is ensured once" "$(grep -c '^label-created' "$work/gh.log")" "1"
expect_eq "marker lookup is not filtered by label" "$(grep -c '^issue list.*--label' "$work/gh.log")" "0"
expect_eq "three issues created" "$(count_issues)" "3"
all_bodies="$(cat "$work"/out/*.md "$work"/out/*.title)"
expect_lacks "no security thread is published (SQL)" "$all_bodies" "SQL injection"
expect_lacks "no security thread is published (path)" "$all_bodies" "Consider pinning"
expect_lacks "the CodeRabbit name is never written" "$all_bodies" "coderabbit"
expect_lacks "the Sourcery name is never written" "$all_bodies" "sourcery"
expect_lacks "bot text cannot mention the bot" "$all_bodies" "@coderabbitai"
expect_lacks "bot text cannot forge a marker" "$all_bodies" "<!-- review-thread:PRRT_evil"
expect_lacks "already-open thread is not republished" "$all_bodies" "Already tracked"
expect_has "outdated note is shown" "$(cat "$work/out/issue-2.md")" "Outdated (the code changed after the comment): true"
expect_has "pagination: second page thread published" "$all_bodies" "[review-bot] suggests using a constant."
expect_has "vendor is scrubbed from the path too" "$(cat "$work/out/issue-3.title")" "src/[review-bot]_gen/H.kt:11"
expect_eq "marker is the first line" "$(head -n1 "$work/out/issue-1.md")" "<!-- review-thread:PRRT_publish1 -->"
expect_eq "exactly one marker per issue" "$(grep -c '^<!-- review-thread:' "$work/out/issue-1.md")" "1"
expect_has "bot text is quoted" "$all_bodies" "> Possible null deref."
zwsp="$(printf '\342\200\213')"
expect_has "mention is neutralised with a zero-width space" "$all_bodies" "@${zwsp}[review-bot]"
expect_eq "title is fixed text, no bot text" "$(cat "$work/out/issue-1.title")" "Unresolved review thread on #42: src/A.kt:10"

echo "review-bridge: cap"
out="$(run --pr 42 --write --max-issues 1 2>&1)"
expect_has "cap limits creation" "$out" "deferred-by-cap 2, issues created 1, would create 0"
expect_eq "one issue under the cap" "$(count_issues)" "1"

echo "review-bridge: the selected PR is checked before anything is read or written"
out="$(PR_FIXTURE="$work/fix/pr-open.json" run --pr 42 --write 2>&1)"; rc=$?
if [ "$rc" -ne 0 ]; then pass "open PR is refused in write mode"; else fail "open PR is refused in write mode"; fi
expect_eq "open PR: no thread is read" "$(grep -c '^api graphql' "$work/gh.log")" "0"
expect_eq "open PR: nothing is created" "$(count_issues)" "0"
out="$(PR_FIXTURE="$work/fix/pr-open.json" run --pr 42 2>&1)"; rc=$?
if [ "$rc" -ne 0 ]; then pass "open PR is refused in dry run"; else fail "open PR is refused in dry run"; fi
out="$(PR_FIXTURE="$work/fix/pr-fork.json" run --pr 42 --write 2>&1)"; rc=$?
if [ "$rc" -ne 0 ]; then pass "merged fork PR is refused in write mode"; else fail "merged fork PR is refused in write mode"; fi
expect_eq "fork PR: nothing is created" "$(count_issues)" "0"
expect_eq "fork PR: no thread is read" "$(grep -c '^api graphql' "$work/gh.log")" "0"
out="$(FAKE_FAIL_PR=1 run --pr 42 --write 2>&1)"; rc=$?
if [ "$rc" -ne 0 ]; then pass "PR lookup outage fails closed"; else fail "PR lookup outage fails closed"; fi
expect_eq "PR lookup outage creates nothing" "$(count_issues)" "0"

echo "review-bridge: pagination fails closed, and cannot loop (guarded: a regression fails, it does not hang)"
# Same as run(), but under a hard time limit and the fake's 200-call guard.
guarded() {
  : >"$work/gh.log"; rm -rf "$work/out"; mkdir -p "$work/out"
  timeout 60 env PATH="$work/bin:$PATH" GH_TOKEN=test GH_REPO=owner/repo FIX="$work/fix" \
    GH_LOG="$work/gh.log" GH_OUT="$work/out" "$SCRIPT" "$@"
}
out="$(FAKE_CURSOR=null guarded --pr 42 --write 2>&1)"; rc=$?
expect_eq "null endCursor exits 1" "$rc" "1"
expect_has "null endCursor names page 1" "$out" "after page 1"
expect_eq "null endCursor creates nothing" "$(count_issues)" "0"
out="$(FAKE_CURSOR=stall guarded --pr 42 --write 2>&1)"; rc=$?
expect_eq "unchanged endCursor exits 1" "$rc" "1"
expect_has "unchanged endCursor names page 2" "$out" "after page 2"
expect_eq "unchanged endCursor creates nothing" "$(count_issues)" "0"
out="$(FAKE_CURSOR=endless guarded --pr 42 --write 2>&1)"; rc=$?
expect_eq "endless pagination exits 1" "$rc" "1"
expect_has "endless pagination hits the page cap" "$out" "more than 50 pages"
expect_eq "endless pagination creates nothing" "$(count_issues)" "0"
expect_eq "page cap stops at 50 requests" "$(grep -c '^api graphql' "$work/gh.log")" "50"

echo "review-bridge: failure fails closed"
out="$(FAKE_FAIL_GRAPHQL=1 run --pr 42 --write 2>&1)"; rc=$?
if [ "$rc" -ne 0 ]; then pass "API outage exits non-zero"; else fail "API outage exits non-zero"; fi
expect_eq "API outage creates nothing" "$(count_issues)" "0"
out="$(env -u GH_REPO PATH="$work/bin:$PATH" GH_TOKEN=test FIX="$work/fix" GH_LOG="$work/gh.log" GH_OUT="$work/out" "$SCRIPT" --pr 42 2>&1)"; rc=$?
if [ "$rc" -ne 0 ]; then pass "missing GH_REPO exits non-zero"; else fail "missing GH_REPO exits non-zero"; fi
out="$(run --pr abc 2>&1)"; rc=$?
if [ "$rc" -eq 2 ]; then pass "non-numeric PR exits 2"; else fail "non-numeric PR exits 2 (got $rc)"; fi

echo
if [ "$failures" -eq 0 ]; then echo "review-bridge tests: all passed"; else echo "review-bridge tests: $failures failed"; exit 1; fi
