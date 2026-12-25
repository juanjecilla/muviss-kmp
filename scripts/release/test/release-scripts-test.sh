#!/bin/bash
# Tests for the release scripts (ADR 0025), against throwaway git repos.
#   scripts/release/test/release-scripts-test.sh
set -uo pipefail
SCRIPTS="$(cd "$(dirname "$0")/.." && pwd)"
REPO_ROOT="$(cd "$SCRIPTS/../.." && pwd)"
failures=0
pass() { printf '  \033[32mok\033[0m   %s\n' "$1"; }
fail() { printf '  \033[31mFAIL\033[0m %s\n' "$1"; failures=$((failures + 1)); }
# A setup command that fails must stop the run: a fixture built on the wrong state passes its assertions
# without testing anything (CodeRabbit round 2 on #1548).
must() { "$@" || { printf '  \033[31mSETUP FAILED\033[0m %s\n' "$*" >&2; exit 1; }; }
expect_eq() { if [ "$2" = "$3" ]; then pass "$1"; else fail "$1: expected '$3', got '$2'"; fi; }

new_repo() {
  local dir
  dir="$(mktemp -d)"
  git -C "$dir" init -q -b develop
  git -C "$dir" config user.email t@example.com
  git -C "$dir" config user.name test
  git -C "$dir" config commit.gpgsign false
  git -C "$dir" config tag.gpgsign false
  echo "$dir"
}
commit() { git -C "$1" commit -q --allow-empty -m "$2"; }

echo "next-version.sh"
r="$(new_repo)"; commit "$r" "chore: init"
expect_eq "first release is 1.0.0" "$(cd "$r" && "$SCRIPTS/next-version.sh" develop)" "1.0.0"
git -C "$r" tag -a v1.0.0 -m v1.0.0
(cd "$r" && "$SCRIPTS/next-version.sh" develop >/dev/null 2>&1); expect_eq "nothing new exits 3" "$?" "3"
commit "$r" "fix(search): x"
expect_eq "fix bumps patch" "$(cd "$r" && "$SCRIPTS/next-version.sh" develop)" "1.0.1"
commit "$r" "feat(triage): y"
expect_eq "feat bumps minor" "$(cd "$r" && "$SCRIPTS/next-version.sh" develop)" "1.1.0"
git -C "$r" tag -a v1.0.1-rc1 -m rc; commit "$r" "fix(search): after the rc"
expect_eq "a version in flight (its rc tag) bases the next one" "$(cd "$r" && "$SCRIPTS/next-version.sh" develop)" "1.0.2"
commit "$r" "refactor(db)!: z"
expect_eq "bang bumps major" "$(cd "$r" && "$SCRIPTS/next-version.sh" develop)" "2.0.0"
r2="$(new_repo)"; commit "$r2" "chore: init"; git -C "$r2" tag -a v1.2.3 -m t
git -C "$r2" commit -q --allow-empty -m "fix: a" -m "BREAKING CHANGE: b"
expect_eq "BREAKING CHANGE footer bumps major" "$(cd "$r2" && "$SCRIPTS/next-version.sh" develop)" "2.0.0"
# A merge commit alone (the back-merge) is not a change.
r3="$(new_repo)"; commit "$r3" "chore: init"; git -C "$r3" tag -a v1.0.0 -m t
git -C "$r3" switch -q -c side; commit "$r3" "fix: on side"; git -C "$r3" tag -a v1.0.1 -m t
git -C "$r3" switch -q develop; git -C "$r3" merge -q --no-ff side -m "Merge back-merge/v1.0.1"
(cd "$r3" && "$SCRIPTS/next-version.sh" develop >/dev/null 2>&1); expect_eq "back-merge alone exits 3" "$?" "3"
# The newest tag counts even when develop cannot reach it yet.
r4="$(new_repo)"; commit "$r4" "chore: init"; git -C "$r4" tag -a v1.0.0 -m t
git -C "$r4" switch -q -c main; commit "$r4" "fix: release fix"; git -C "$r4" tag -a v1.1.0 -m t
git -C "$r4" switch -q develop; commit "$r4" "fix: after"
expect_eq "unreachable newest tag still bases the bump" "$(cd "$r4" && "$SCRIPTS/next-version.sh" develop)" "1.1.1"
# Staged releases (ADR 0030): 1.2.0 is in beta with no final tag when the train
# runs again. The next version follows it, from where its branch left develop.
r8="$(new_repo)"; commit "$r8" "chore: init"; git -C "$r8" tag -a v1.1.0 -m t
commit "$r8" "feat(lists): shipped in 1.2.0"; git -C "$r8" branch release/1.2.0
git -C "$r8" switch -q release/1.2.0; commit "$r8" "fix(lists): a release fix"; git -C "$r8" tag -a v1.2.0-rc2 -m rc
git -C "$r8" switch -q develop; commit "$r8" "fix(search): after the cut"
expect_eq "a version in beta bases the next cut" "$(cd "$r8" && "$SCRIPTS/next-version.sh" develop)" "1.2.1"
commit "$r8" "feat(triage): after the cut"
expect_eq "a feature after the cut bumps past it" "$(cd "$r8" && "$SCRIPTS/next-version.sh" develop)" "1.3.0"
git -C "$r8" tag -d v1.2.0-rc2 >/dev/null
expect_eq "a release branch with no rc yet counts" "$(cd "$r8" && "$SCRIPTS/next-version.sh" develop)" "1.3.0"
expect_eq "previous-release before a version skips newer ones" \
  "$(cd "$r8" && "$SCRIPTS/previous-release.sh" develop 1.2.0 | cut -d' ' -f1)" "1.1.0"
r9="$(new_repo)"; commit "$r9" "chore: init"; git -C "$r9" tag -a v1.1.0 -m t; git -C "$r9" branch release/1.2.0
(cd "$r9" && "$SCRIPTS/next-version.sh" develop >/dev/null 2>&1); expect_eq "nothing since the cut exits 3" "$?" "3"
# A release line with no common ancestor (a shallow clone) is an error, not "no release".
git -C "$r9" switch -q --orphan release/1.3.0; commit "$r9" "chore: unrelated"; git -C "$r9" switch -q develop
(cd "$r9" && "$SCRIPTS/next-version.sh" develop >/dev/null 2>&1); expect_eq "a failed lookup fails the version" "$?" "1"

echo "slot-ref.sh (#1050)"
dated() { GIT_AUTHOR_DATE="$2" GIT_COMMITTER_DATE="$2" git -C "$1" commit -q --allow-empty -m "$3"; }
r="$(new_repo)"; dated "$r" 2026-11-20T10:00:00Z "chore: init"
expect_eq "a linear develop gives its head at the slot" "$(cd "$r" && git rev-parse HEAD)" \
  "$(cd "$r" && "$SCRIPTS/slot-ref.sh" 2026-11-23 develop)"
dated "$r" 2026-11-23T20:00:00Z "feat: before the slot"; slot_head="$(git -C "$r" rev-parse HEAD)"
dated "$r" 2026-11-24T09:00:00Z "fix: after the slot"
expect_eq "commits after the slot are not the slot head" "$(cd "$r" && "$SCRIPTS/slot-ref.sh" 2026-11-23 develop)" "$slot_head"
expect_eq "a slot with no commit before it fails" "$(cd "$r" && "$SCRIPTS/slot-ref.sh" 2026-11-01 develop >/dev/null 2>&1; echo $?)" "1"
# #1050: a back-merge made after the slot brings in a release commit dated before
# it and newer than develop's own head. rev-list --before alone returns that
# release commit, previous-release.sh then sees the tag and the range is empty.
r="$(new_repo)"; dated "$r" 2026-11-20T10:00:00Z "chore: init"
git -C "$r" switch -q -c main; dated "$r" 2026-11-23T08:00:00Z "fix(search): released"
git -C "$r" switch -q develop; dated "$r" 2026-11-23T07:00:00Z "feat: develop before the slot"; dev_head="$(git -C "$r" rev-parse HEAD)"
GIT_AUTHOR_DATE=2026-11-24T08:00:00Z GIT_COMMITTER_DATE=2026-11-24T08:00:00Z git -C "$r" merge -q --no-ff main -m "Merge main into develop"
dated "$r" 2026-11-24T09:00:00Z "fix(search): after the slot"
expect_eq "a post-slot back-merge does not move the slot head" "$(cd "$r" && "$SCRIPTS/slot-ref.sh" 2026-11-23 develop)" "$dev_head"

echo "landing-guard.sh"
r="$(new_repo)"; commit "$r" "chore: init"; base="$(git -C "$r" rev-parse HEAD)"
mkdir -p "$r/feature/x"; echo a >"$r/feature/x/A.kt"; git -C "$r" add -A; commit "$r" "feat: a"
guard() { (cd "$r" && TITLE="$1" LABELS="$2" BASE_SHA="$base" HEAD_SHA=HEAD "$SCRIPTS/landing-guard.sh" >/dev/null 2>&1); echo $?; }
expect_eq "feat touching feature/ only fails" "$(guard 'feat(x): new' '')" "1"
expect_eq "fix PR passes" "$(guard 'fix(x): new' '')" "0"
mkdir -p "$r/website/src"; echo b >"$r/website/src/b.ts"; git -C "$r" add -A; commit "$r" "feat: site"
expect_eq "feat touching website/ too passes" "$(guard 'feat(x): new' '')" "0"
# #572: a no-landing feat is invisible, so it must not reach the notes either.
expect_eq "no-landing without no-notes fails for a feature change" "$(guard 'feat(x): new' 'bug,no-landing')" "1"
expect_eq "no-landing and no-notes pass" "$(guard 'feat(x): new' 'bug,no-landing,no-notes')" "0"

echo "check-release-notes.sh"
tmp="$(mktemp -d)"; mkdir -p "$tmp/scripts/release" "$tmp/fastlane/metadata/android/en-US" "$tmp/fastlane/metadata/android/es-ES" "$tmp/fastlane/release-notes/v1.0.0"
cp "$SCRIPTS/check-release-notes.sh" "$tmp/scripts/release/"
notes() { ("$tmp/scripts/release/check-release-notes.sh" 1.0.0 "${1:-}" >/dev/null 2>&1); echo $?; }
expect_eq "missing locale fails" "$(notes)" "1"
printf 'DRAFT: x\n- a\n' >"$tmp/fastlane/release-notes/v1.0.0/en-US.txt"; printf -- '- b\n' >"$tmp/fastlane/release-notes/v1.0.0/es-ES.txt"
expect_eq "draft passes for an RC" "$(notes)" "0"
expect_eq "draft fails --final" "$(notes --final)" "1"
printf -- '- a\n' >"$tmp/fastlane/release-notes/v1.0.0/en-US.txt"
expect_eq "final notes pass --final" "$(notes --final)" "0"
head -c 501 /dev/zero | tr '\0' 'x' >"$tmp/fastlane/release-notes/v1.0.0/es-ES.txt"
expect_eq "over 500 chars fails" "$(notes)" "1"

echo "start-release.sh"
origin="$(mktemp -d)"; git -C "$origin" init -q --bare -b develop
r="$(new_repo)"
mkdir -p "$r/scripts/release" "$r/scripts/store" "$r/fastlane/metadata/android/en-US" "$r/fastlane/metadata/android/es-ES"
cp "$SCRIPTS/start-release.sh" "$SCRIPTS/release-notes.sh" "$SCRIPTS/previous-release.sh" "$r/scripts/release/"; cp "$REPO_ROOT/scripts/store/check-listing.sh" "$r/scripts/store/"
for l in en-US es-ES; do echo T >"$r/fastlane/metadata/android/$l/title.txt"; echo S >"$r/fastlane/metadata/android/$l/short_description.txt"; echo F >"$r/fastlane/metadata/android/$l/full_description.txt"; done
git -C "$r" add -A; commit "$r" "chore: init"
git -C "$r" tag -a v1.0.0 -m t
commit "$r" "feat(triage): snooze a card"; commit "$r" "docs: noise"; commit "$r" "fix(search): offline copy"
git -C "$r" remote add origin "$origin"; git -C "$r" push -q origin develop --tags
(cd "$r" && scripts/release/start-release.sh 1.0.0 >/dev/null 2>&1); expect_eq "refuses a version not newer than the last" "$?" "1"
(cd "$r" && scripts/release/start-release.sh 1.1.0 >/dev/null 2>&1); expect_eq "cuts release/1.1.0" "$?" "0"
if git -C "$origin" rev-parse -q --verify refs/heads/release/1.1.0 >/dev/null; then pass "branch pushed"; else fail "branch pushed"; fi
seeded="$(git -C "$r" show release/1.1.0:fastlane/release-notes/v1.1.0/en-US.txt)"
if ! grep -q '^DRAFT:' <<<"$seeded"; then pass "notes are final, not drafts"; else fail "notes are final, not drafts: $seeded"; fi
if grep -q -- '- Snooze a card' <<<"$seeded" && grep -q -- '- Offline copy' <<<"$seeded" && ! grep -q noise <<<"$seeded"; then
  pass "notes list feat/fix only"; else fail "notes list feat/fix only: $seeded"; fi
log="$(git -C "$r" show release/1.1.0:docs/changelog/1.1.0.md)"
if grep -q '^## 1.1.0 — ' <<<"$log"; then pass "changelog gets a section for the version"; else fail "changelog section: $log"; fi
if git -C "$r" diff --quiet develop release/1.1.0 -- CHANGELOG.md; then
  pass "a cut leaves CHANGELOG.md alone (#711)"; else fail "a cut changed CHANGELOG.md"; fi
if grep -q -- '^- \*\*triage\*\*: snooze a card$' <<<"$log" && grep -q -- '^- \*\*search\*\*: offline copy$' <<<"$log" \
  && ! grep -q noise <<<"$log"; then pass "changelog lists feat/fix with their scope"; else fail "changelog items: $log"; fi
if [ "$(grep -n '### Features' <<<"$log" | cut -d: -f1)" -lt "$(grep -n '### Fixes' <<<"$log" | cut -d: -f1)" ]; then
  pass "features come before fixes"; else fail "features come before fixes"; fi
git -C "$r" switch -q develop
(cd "$r" && scripts/release/start-release.sh 1.2.0 >/dev/null 2>&1); expect_eq "refuses a second release while one is open" "$?" "1"
(cd "$r" && scripts/release/start-release.sh 1.2.0 --stagger-checked >/dev/null 2>&1); expect_eq "--stagger-checked lets the train's cut through" "$?" "0"
git -C "$r" switch -q develop
git -C "$r" push -q origin 'v1.0.0^{commit}:refs/heads/main'
(cd "$r" && scripts/release/start-release.sh 1.0.1 --hotfix >/dev/null 2>&1); expect_eq "a hotfix jumps the queue" "$?" "0"
if [ "$(git -C "$origin" rev-parse 'hotfix/1.0.1^')" = "$(git -C "$origin" rev-parse 'v1.0.0^{commit}')" ]; then
  pass "hotfix is cut from main"; else fail "hotfix is cut from main"; fi

# A newer section goes above the older ones, and a breaking change says so.
r5="$(new_repo)"
mkdir -p "$r5/scripts/release"; cp "$SCRIPTS/start-release.sh" "$SCRIPTS/previous-release.sh" "$r5/scripts/release/"
printf '# Changelog\n\nheader\n\n## 1.0.0 — 2026-10-07\n\nFirst release.\n' >"$r5/CHANGELOG.md"
git -C "$r5" add -A; commit "$r5" "chore: init"; git -C "$r5" tag -a v1.0.0 -m t
commit "$r5" "feat(sync)!: accounts"; commit "$r5" "feat: great news!"; commit "$r5" "chore: noise"
o5="$(mktemp -d)"; git -C "$o5" init -q --bare -b develop
git -C "$r5" remote add origin "$o5"; git -C "$r5" push -q origin develop --tags
(cd "$r5" && scripts/release/start-release.sh 2.0.0 >/dev/null 2>&1); expect_eq "cuts release/2.0.0" "$?" "0"
log5="$(git -C "$r5" show release/2.0.0:docs/changelog/2.0.0.md)"
if head -1 <<<"$log5" | grep -q '^## 2.0.0 — '; then pass "the version's file starts with its section"; else fail "section file: $log5"; fi
if git -C "$r5" diff --quiet develop release/2.0.0 -- CHANGELOG.md; then pass "CHANGELOG.md is left as it was (#711)"; else fail "CHANGELOG.md changed"; fi
if grep -q -- '^- \*\*sync\*\*: accounts (breaking)$' <<<"$log5"; then pass "breaking change is marked"; else fail "breaking: $log5"; fi
if grep -q -- '^- great news!$' <<<"$log5"; then pass "a ! in the subject is not breaking"; else fail "subject bang: $log5"; fi
r6="$(new_repo)"; mkdir -p "$r6/scripts/release"; cp "$SCRIPTS/start-release.sh" "$SCRIPTS/previous-release.sh" "$r6/scripts/release/"
git -C "$r6" add -A; commit "$r6" "chore: init"; git -C "$r6" tag -a v1.0.0 -m t; commit "$r6" "ci: only"
o6="$(mktemp -d)"; git -C "$o6" init -q --bare -b develop
git -C "$r6" remote add origin "$o6"; git -C "$r6" push -q origin develop --tags
(cd "$r6" && scripts/release/start-release.sh 1.0.1 >/dev/null 2>&1)
if grep -q 'Maintenance only' <<<"$(git -C "$r6" show release/1.0.1:docs/changelog/1.0.1.md)"; then
  pass "a release with no feat/fix says so"; else fail "maintenance-only section"; fi

# #711: two releases cut from develop with no back-merge between them, both
# merged into main in order. Each used to insert its section at the top of
# CHANGELOG.md, so the second merge conflicted on that one file.
echo "overlapping releases (#711)"
ov_origin="$(mktemp -d)"; git -C "$ov_origin" init -q --bare -b develop
ov="$(new_repo)"; mkdir -p "$ov/scripts/release" "$ov/scripts/store" "$ov/fastlane/metadata/android/en-US" "$ov/fastlane/metadata/android/es-ES"
cp "$SCRIPTS/start-release.sh" "$SCRIPTS/release-notes.sh" "$SCRIPTS/previous-release.sh" "$ov/scripts/release/"; cp "$REPO_ROOT/scripts/store/check-listing.sh" "$ov/scripts/store/"
for l in en-US es-ES; do echo T >"$ov/fastlane/metadata/android/$l/title.txt"; echo S >"$ov/fastlane/metadata/android/$l/short_description.txt"; echo F >"$ov/fastlane/metadata/android/$l/full_description.txt"; done
printf '# Changelog\n\nheader\n\n## 0.9.0 — 2026-10-01\n\nFirst.\n' >"$ov/CHANGELOG.md"
git -C "$ov" add -A; commit "$ov" "chore: init"; ov_init="$(git -C "$ov" rev-parse HEAD)"
git -C "$ov" remote add origin "$ov_origin"; git -C "$ov" push -q origin develop
commit "$ov" "feat(triage): snooze a card"; git -C "$ov" push -q origin develop
(cd "$ov" && scripts/release/start-release.sh 1.0.0 >/dev/null 2>&1); expect_eq "cuts release/1.0.0" "$?" "0"
git -C "$ov" switch -q develop
commit "$ov" "fix(search): offline copy"; git -C "$ov" push -q origin develop
(cd "$ov" && scripts/release/start-release.sh 1.1.0 --stagger-checked >/dev/null 2>&1); expect_eq "cuts release/1.1.0 with no back-merge in between" "$?" "0"
git -C "$ov" switch -q -c main "$ov_init"
git -C "$ov" merge -q --no-ff --no-edit release/1.0.0 >/dev/null 2>&1; expect_eq "merges release/1.0.0 into main" "$?" "0"
git -C "$ov" merge -q --no-ff --no-edit release/1.1.0 >/dev/null 2>&1; expect_eq "then release/1.1.0 merges into main with no conflict" "$?" "0"

echo "start-release.sh --slot (#1250)"
sl_origin="$(mktemp -d)"; git -C "$sl_origin" init -q --bare -b develop
sl="$(new_repo)"; mkdir -p "$sl/scripts/release" "$sl/scripts/store" "$sl/fastlane/metadata/android/en-US" "$sl/fastlane/metadata/android/es-ES"
cp "$SCRIPTS/start-release.sh" "$SCRIPTS/release-notes.sh" "$SCRIPTS/previous-release.sh" "$sl/scripts/release/"; cp "$REPO_ROOT/scripts/store/check-listing.sh" "$sl/scripts/store/"
for l in en-US es-ES; do echo T >"$sl/fastlane/metadata/android/$l/title.txt"; echo S >"$sl/fastlane/metadata/android/$l/short_description.txt"; echo F >"$sl/fastlane/metadata/android/$l/full_description.txt"; done
git -C "$sl" add -A; commit "$sl" "chore: init"; git -C "$sl" remote add origin "$sl_origin"; git -C "$sl" push -q origin develop
commit "$sl" "feat(triage): snooze a card"; git -C "$sl" push -q origin develop
(cd "$sl" && scripts/release/start-release.sh 1.2.0 --stagger-checked --slot 2026-12-07 >/dev/null 2>&1); expect_eq "--slot cuts the release" "$?" "0"
expect_eq "the branch's first commit records its slot as a trailer" "$(git -C "$sl" log -1 --format='%(trailers:key=Muviss-Release-Slot,valueonly)' release/1.2.0)" "2026-12-07"
git -C "$sl" switch -q develop; commit "$sl" "fix(search): after"; git -C "$sl" push -q origin develop
(cd "$sl" && scripts/release/start-release.sh 1.3.0 --stagger-checked --slot 2026-13-01 >/dev/null 2>&1); expect_eq "an impossible --slot date is refused" "$?" "1"
(cd "$sl" && scripts/release/start-release.sh 1.3.0 --stagger-checked --slot >/dev/null 2>&1); expect_eq "--slot without a date is refused" "$?" "1"
(cd "$sl" && scripts/release/start-release.sh 1.3.0 --stagger-checked >/dev/null 2>&1); expect_eq "a cut without --slot still cuts (a hand cut)" "$?" "0"
expect_eq "and records no slot trailer" "$(git -C "$sl" log -1 --format='%(trailers:key=Muviss-Release-Slot,valueonly)' release/1.3.0)" ""

echo "release-issue.sh (ADR 0030)"
# A fake gh: records every call, answers the reads the script makes.
fakebin="$(mktemp -d)"
cat >"$fakebin/gh" <<'FAKEGH'
#!/bin/bash
echo "gh $*" >>"$FAKE_GH_LOG"
# A created issue's body is copied out before the script deletes it, when a test asks for it (FAKE_BODY_OUT).
if [ "$1 $2" = "issue create" ] && [ -n "${FAKE_BODY_OUT:-}" ]; then
  while [ $# -gt 0 ]; do [ "$1" = "--body-file" ] && cp "$2" "$FAKE_BODY_OUT"; shift; done
fi
case "$*" in
  "issue list"*"title,body"*) if [ -n "${FAKE_ISSUES_FILE:-}" ]; then cat "$FAKE_ISSUES_FILE"; else printf '%s' "${FAKE_ISSUES_JSON:-[]}"; fi ;;
  "issue list"*) printf '%s' "${FAKE_TITLES:-}" ;;
  "api --paginate"*) printf '%s' "${FAKE_MILESTONE:-}" ;;
esac
exit 0
FAKEGH
chmod +x "$fakebin/gh"
FAKE_GH_LOG="$(mktemp)"
export GH_REPO=muviss/test FAKE_GH_LOG
r7="$(new_repo)"; mkdir -p "$r7/scripts/release" "$r7/fastlane"
cp "$SCRIPTS/release-issue.sh" "$r7/scripts/release/"; cp "$REPO_ROOT/fastlane/release_stages.rb" "$r7/fastlane/"
# The script finds its repo root from its own path, so every call runs the copy
# inside the throwaway repo; the worktree's copy would query the real origin.
RI="$r7/scripts/release/release-issue.sh"
issue() { PATH="$fakebin:$PATH" "$RI" "$@"; }
commit "$r7" "chore: init"
o7="$(mktemp -d)"; git -C "$o7" init -q --bare -b develop; git -C "$r7" remote add origin "$o7"
git -C "$r7" push -q origin develop
git -C "$r7" switch -q -c release/1.1.0; GIT_COMMITTER_DATE="2026-10-05T12:00:00Z" git -C "$r7" commit -q --allow-empty -m "chore(release): notes"
git -C "$r7" push -q origin release/1.1.0; git -C "$r7" switch -q develop
(cd "$r7" && issue ensure 1.1.0 2026-10-12 >/dev/null); expect_eq "a new version gets a milestone" "$(grep -c 'api -X POST repos/muviss/test/milestones' "$FAKE_GH_LOG")" "1"
expect_eq "and an issue titled Release X.Y.Z" "$(grep -c -- '--title Release 1.1.0 --label release --milestone 1.1.0' "$FAKE_GH_LOG")" "1"
: >"$FAKE_GH_LOG"; FAKE_TITLES="Release 1.1.0" FAKE_MILESTONE="7" issue ensure 1.1.0 2026-10-12 >/dev/null
expect_eq "an existing issue is left alone" "$(grep -c 'issue create' "$FAKE_GH_LOG")" "0"
: >"$FAKE_GH_LOG"; FAKE_TITLES="Release 1.1.01" issue ensure 1.1.0 2026-10-12 >/dev/null
expect_eq "a near title does not count" "$(grep -c 'issue create' "$FAKE_GH_LOG")" "1"
expect_eq "cut-date is the first commit past develop" "$(cd "$r7" && PATH="$fakebin:$PATH" "$RI" cut-date 1.1.0)" "2026-10-05"
: >"$FAKE_GH_LOG"; plan_out="$(cd "$r7" && FAKE_ISSUES_JSON='[]' PATH="$fakebin:$PATH" "$RI" plan)"
expect_eq "a branch with no issue is adopted" "$(ruby -rjson -e 'print JSON.parse(ARGV[0])["adopt"].join(",")' "$plan_out")" "1.1.0"
expect_eq "and it holds the train, being internal" "$(ruby -rjson -e 'print JSON.parse(ARGV[0])["hold"].nil? ? "none" : "held"' "$plan_out")" "held"
beta_json='[{"title":"Release 1.1.0","body":"<!-- muviss-release: {\"version\":\"1.1.0\",\"stage\":\"beta\"} -->"}]'
plan_out="$(cd "$r7" && FAKE_ISSUES_JSON="$beta_json" PATH="$fakebin:$PATH" "$RI" plan)"
expect_eq "a version in beta does not hold the train" "$(ruby -rjson -e 'print JSON.parse(ARGV[0])["hold"].nil? ? "none" : "held"' "$plan_out")" "none"
: >"$FAKE_GH_LOG"; (cd "$r7" && PATH="$fakebin:$PATH" "$RI" labels)
expect_eq "labels are created idempotently (release, release-blocker)" "$(grep -c 'label create' "$FAKE_GH_LOG")" "2"
# #1169: a late scheduled run (or a manual dispatch) after this slot was cut must find that cut, not report a hold.
cut_json='[{"title":"Release 1.8.0","body":"<!-- muviss-release: {\"version\":\"1.8.0\",\"stage\":\"internal\",\"cut_on\":\"2026-12-01\"} -->"}]'
# The version cut-in-slot prints; a run that exits nonzero reports its status and output instead, so it cannot pass as
# an empty answer (#1231).
slot_cut() {
  local out rc
  out="$(cd "$r7" && FAKE_ISSUES_JSON="$1" PATH="$fakebin:$PATH" "$RI" cut-in-slot "$2" 2>&1)"; rc=$?
  if [ "$rc" -eq 0 ]; then printf '%s' "$out"; else printf 'exit %s: %s' "$rc" "$out"; fi
}
expect_eq "a late run finds the manual cut of its slot" "$(slot_cut "$cut_json" 2026-11-30)" "1.8.0"
expect_eq "a cut before the slot is not this slot's cut" "$(slot_cut "$cut_json" 2026-12-02)" ""
held_json='[{"title":"Release 1.7.0","body":"<!-- muviss-release: {\"version\":\"1.7.0\",\"stage\":\"internal\",\"cut_on\":\"2026-11-23\"} -->"}]'
expect_eq "last week's version still in internal is a genuine hold, not this slot's cut" "$(slot_cut "$held_json" 2026-11-30)" ""
# #1231: an impossible cut_on in a hand-edited marker is valid JSON. It skips that one issue; the valid cut beside it still counts.
bad_cut_json='[{"title":"Release 1.7.0","body":"<!-- muviss-release: {\"version\":\"1.7.0\",\"stage\":\"internal\",\"cut_on\":\"2026-13-01\"} -->"},{"title":"Release 1.8.0","body":"<!-- muviss-release: {\"version\":\"1.8.0\",\"stage\":\"internal\",\"cut_on\":\"2026-12-01\"} -->"}]'
expect_eq "an impossible cut_on beside a valid cut does not fail the lookup" "$(slot_cut "$bad_cut_json" 2026-11-30)" "1.8.0"
alone_json='[{"title":"Release 1.7.0","body":"<!-- muviss-release: {\"version\":\"1.7.0\",\"stage\":\"internal\",\"cut_on\":\"2026-13-01\"} -->"}]'
expect_eq "an impossible cut_on alone is not a cut and does not fail the lookup" "$(slot_cut "$alone_json" 2026-11-30)" ""
: >"$FAKE_GH_LOG"; (cd "$r7" && FAKE_ISSUES_JSON="$cut_json" PATH="$fakebin:$PATH" "$RI" cut-in-slot 2026-11-30 >/dev/null)
expect_eq "cut-in-slot reads the release issues with their bodies" "$(grep -c -- 'issue list --label release --state all' "$FAKE_GH_LOG")" "1"
PATH="$fakebin:$PATH" "$SCRIPTS/release-issue.sh" bogus >/dev/null 2>&1; expect_eq "an unknown command is refused" "$?" "2"
# #1249 and #1178: an issue that records another slot, or was adopted, is not this slot's cut. One that records this
# slot is, whatever its cut_on says.
new_slot_json='[{"title":"Release 1.7.0","body":"<!-- muviss-release: {\"version\":\"1.7.0\",\"stage\":\"internal\",\"cut_on\":\"2026-12-01\",\"slot\":\"2026-11-23\"} -->"}]'
expect_eq "#1249 a later-cut issue that records an earlier slot is not this slot's cut" "$(slot_cut "$new_slot_json" 2026-11-30)" ""
adopted_json='[{"title":"Release 1.8.0","body":"<!-- muviss-release: {\"version\":\"1.8.0\",\"stage\":\"internal\",\"cut_on\":\"2026-11-30\",\"adopted\":true} -->"}]'
expect_eq "#1178 an adopted issue dated on the slot's day is not the slot's cut" "$(slot_cut "$adopted_json" 2026-11-30)" ""
own_json='[{"title":"Release 1.8.0","body":"<!-- muviss-release: {\"version\":\"1.8.0\",\"stage\":\"internal\",\"cut_on\":\"2026-12-01\",\"slot\":\"2026-11-30\"} -->"}]'
expect_eq "#1249 an issue that records this slot is its cut, whatever its cut_on" "$(slot_cut "$own_json" 2026-11-30)" "1.8.0"
# ensure records the slot it was cut for; adopt records the adoption (no slot: it was not cut for one).
body_out="$(mktemp)"
: >"$FAKE_GH_LOG"; (cd "$r7" && FAKE_TITLES="" FAKE_BODY_OUT="$body_out" PATH="$fakebin:$PATH" "$RI" ensure 1.9.0 2026-12-07 2026-12-07 >/dev/null)
expect_eq "#1249 a new issue records the slot it was cut for" "$(grep -c -- '"slot":"2026-12-07"' "$body_out")" "1"
expect_eq "and is not marked adopted" "$(grep -c -- '"adopted"' "$body_out")" "0"
: >"$FAKE_GH_LOG"; (cd "$r7" && FAKE_TITLES="" FAKE_BODY_OUT="$body_out" PATH="$fakebin:$PATH" "$RI" adopt 1.1.0 >/dev/null)
expect_eq "#1178 an adopted issue is marked adopted" "$(grep -c -- '"adopted":true' "$body_out")" "1"
expect_eq "and records no slot" "$(grep -c -- '"slot"' "$body_out")" "0"
expect_eq "and is dated from its branch's first commit" "$(grep -c -- '"cut_on":"2026-10-05"' "$body_out")" "1"
# #1250: a release branch that records its slot is that slot's cut when its issue never landed (the create failed
# after the push). A retry must find it, not adopt it and report a hold for the slot's own cut.
r9="$(new_repo)"; mkdir -p "$r9/scripts/release" "$r9/fastlane"
cp "$SCRIPTS/release-issue.sh" "$r9/scripts/release/"; cp "$REPO_ROOT/fastlane/release_stages.rb" "$r9/fastlane/"
commit "$r9" "chore: init"; o9="$(mktemp -d)"; git -C "$o9" init -q --bare -b develop
git -C "$r9" remote add origin "$o9"; git -C "$r9" push -q origin develop
git -C "$r9" switch -q -c release/1.9.0; git -C "$r9" commit -q --allow-empty -m "chore(release): start 1.9.0" -m "Muviss-Release-Slot: 2026-12-07"
git -C "$r9" push -q origin release/1.9.0; git -C "$r9" switch -q develop
R9="$r9/scripts/release/release-issue.sh"
slot_cut9() { (cd "$r9" && FAKE_ISSUES_JSON='[]' PATH="$fakebin:$PATH" "$R9" cut-in-slot "$1" 2>&1); }
expect_eq "#1250 a branch that records this slot is its cut when no issue exists" "$(slot_cut9 2026-12-07)" "1.9.0"
expect_eq "#1250 a branch that records another slot is not this slot's cut" "$(slot_cut9 2026-12-14)" ""
body9="$(mktemp)"; cut9="$(cd "$r9" && PATH="$fakebin:$PATH" "$R9" cut-date 1.9.0)"
(cd "$r9" && FAKE_TITLES="" FAKE_BODY_OUT="$body9" PATH="$fakebin:$PATH" "$R9" ensure 1.9.0 "$cut9" 2026-12-07 >/dev/null)
expect_eq "#1250 the retry creates the missing issue with its slot" "$(grep -c -- '"slot":"2026-12-07"' "$body9")" "1"
# #1336 review: a release branch that cannot be read fails the lookup. Skipping it would let the workflow adopt the
# slot's own branch (an adopted issue with no slot, which ensure never corrects).
gitshim="$(mktemp -d)"; real_git="$(command -v git)"
cat >"$gitshim/git" <<SHIM
#!/bin/bash
[ "\$1" = fetch ] && [[ "\$*" == *release/* ]] && exit 128
exec "$real_git" "\$@"
SHIM
chmod +x "$gitshim/git"
unreadable_out="$(cd "$r9" && FAKE_ISSUES_JSON='[]' PATH="$gitshim:$fakebin:$PATH" "$R9" cut-in-slot 2026-12-07 2>&1)"; unreadable_rc=$?
expect_eq "#1336 an unreadable release branch fails cut-in-slot" "$([ "$unreadable_rc" -ne 0 ] && echo failed || echo "exit 0: $unreadable_out")" "failed"
expect_eq "#1336 and names the branch" "$(grep -c 'cannot read release/1.9.0' <<<"$unreadable_out")" "1"
rm -rf "$gitshim"
# #1336 review: the issue list reaches Ruby on stdin, not in an environment variable (Linux caps one at 128 KiB, and
# macOS caps argv + env at 1 MiB). A list past both still answers.
big_issues="$(mktemp)"
ruby -rjson -e '
  filler = "x" * 2000
  list = (1..600).map { |i| { "title" => "Release 0.#{i}.0", "body" => "<!-- muviss-release: {\"version\":\"0.#{i}.0\",\"stage\":\"done\",\"cut_on\":\"2020-01-01\"} -->\n#{filler}" } }
  list << { "title" => "Release 1.8.0", "body" => "<!-- muviss-release: {\"version\":\"1.8.0\",\"stage\":\"internal\",\"cut_on\":\"2026-12-01\",\"slot\":\"2026-11-30\"} -->" }
  print JSON.generate(list)' >"$big_issues"
expect_eq "#1336 a release issue list over 1 MiB still answers cut-in-slot" "$(cd "$r7" && FAKE_ISSUES_FILE="$big_issues" PATH="$fakebin:$PATH" "$RI" cut-in-slot 2026-11-30 2>&1 || echo failed)" "1.8.0"
expect_eq "#1336 and plan" "$(cd "$r7" && FAKE_ISSUES_FILE="$big_issues" PATH="$fakebin:$PATH" "$RI" plan 2>/dev/null | ruby -rjson -e 'print JSON.parse(STDIN.read).key?("adopt") ? "json" : "no"' 2>/dev/null || echo failed)" "json"
rm -f "$big_issues"


echo "version-code.sh (ADR 0030)"
expect_eq "1.1.0-rc4 is 1010004" "$("$SCRIPTS/version-code.sh" v1.1.0-rc4)" "1010004"
expect_eq "a final tag is rc 0" "$("$SCRIPTS/version-code.sh" v1.0.0)" "1000000"
expect_eq "1.0.1-rc12 is 1000112" "$("$SCRIPTS/version-code.sh" v1.0.1-rc12)" "1000112"
expect_eq "9.99.99-rc99 is 9999999" "$("$SCRIPTS/version-code.sh" v9.99.99-rc99)" "9999999"
expect_eq "leading zeros are decimal" "$("$SCRIPTS/version-code.sh" v1.08.09-rc08)" "1080908"
expect_eq "next RC outranks the count-based rc3 (~176)" "$(( $("$SCRIPTS/version-code.sh" v1.1.0-rc4) > 176 ))" "1"
expect_eq "rc3 of 1.1.0 is below rc4" "$(( $("$SCRIPTS/version-code.sh" v1.1.0-rc3) < $("$SCRIPTS/version-code.sh" v1.1.0-rc4) ))" "1"
"$SCRIPTS/version-code.sh" 1.1.0 >/dev/null 2>&1; expect_eq "a bare version without v is refused" "$?" "2"
"$SCRIPTS/version-code.sh" v1.1.0-4 >/dev/null 2>&1; expect_eq "a dash without rc is refused" "$?" "2"
"$SCRIPTS/version-code.sh" v1.18446744073709551616.0 >/dev/null 2>&1; expect_eq "a minor that would wrap to 0 is refused" "$?" "2"
"$SCRIPTS/version-code.sh" v18446744073709551617.0.0 >/dev/null 2>&1; expect_eq "a major that would wrap is refused" "$?" "2"
"$SCRIPTS/version-code.sh" v2148.0.0 >/dev/null 2>&1; expect_eq "a major past Int is refused" "$?" "2"
"$SCRIPTS/version-code.sh" v1.100.0 >/dev/null 2>&1; expect_eq "minor above 99 is refused" "$?" "2"
"$SCRIPTS/version-code.sh" v1.0.0-rc100 >/dev/null 2>&1; expect_eq "rc above 99 is refused" "$?" "2"
"$SCRIPTS/version-code.sh" >/dev/null 2>&1; expect_eq "no argument is refused" "$?" "2"


echo "forward-fix.sh (ADR 0030)"
ffbin="$(mktemp -d)"
cat >"$ffbin/gh" <<'FAKEGH'
#!/bin/bash
echo "gh $*" >>"$FAKE_GH_LOG"
case "$*" in
  "pr list"*--base*) printf '%s' "${FAKE_SIBLING_PRS:-}" ;;
  "pr list"*) printf '%s' "${FAKE_OPEN_PR:-}" ;;
  "pr view"*) printf '%s' "${FAKE_CROSS:-false}" ;;
  "pr create"*) [ -z "${FAKE_CREATE_URL:-}" ] || printf '%s\n' "$FAKE_CREATE_URL"; [ -z "${FAKE_CUT_ON_CREATE:-}" ] || { eval "$FAKE_CUT_ON_CREATE" >/dev/null 2>&1; FAKE_CUT_ON_CREATE=; } ;;
esac
exit 0
FAKEGH
chmod +x "$ffbin/gh"
FAKE_GH_LOG="$(mktemp)"
export FAKE_GH_LOG GH_REPO=muviss/test
f="$(new_repo)"; mkdir -p "$f/scripts/release"; cp "$SCRIPTS/forward-fix.sh" "$f/scripts/release/"
echo base >"$f/a.txt"; git -C "$f" add -A; commit "$f" "chore: init"
fo="$(mktemp -d)"; git -C "$fo" init -q --bare -b develop; git -C "$f" remote add origin "$fo"
git -C "$f" push -q origin develop
git -C "$f" switch -q -c release/1.2.0; git -C "$f" push -q origin release/1.2.0; git -C "$f" switch -q develop
git -C "$f" switch -q -c hotfix/1.0.1; git -C "$f" push -q origin hotfix/1.0.1; git -C "$f" switch -q develop
git -C "$f" switch -q -c release/1.1.0; echo fix >"$f/fix.txt"; git -C "$f" add -A; commit "$f" "fix: the old line"
FIXSHA="$(git -C "$f" rev-parse HEAD)"; git -C "$f" push -q origin release/1.1.0
git -C "$f" switch -q -c side release/1.1.0; echo side >"$f/side.txt"; git -C "$f" add -A; commit "$f" "fix: side"
git -C "$f" switch -q release/1.1.0; git -C "$f" merge -q --no-ff side -m "Merge side" ; MERGESHA="$(git -C "$f" rev-parse HEAD)"
git -C "$f" switch -q develop
git -C "$f" switch -q -c release/1.3.0 develop; echo other >"$f/fix.txt"; git -C "$f" add -A; commit "$f" "chore: a conflicting line"
git -C "$f" push -q origin release/1.3.0; git -C "$f" switch -q develop
git -C "$f" switch -q -c release/1.4.0 develop; echo fix >"$f/fix.txt"; git -C "$f" add -A; commit "$f" "fix: the old line, landed here too"
git -C "$f" push -q origin release/1.4.0; git -C "$f" switch -q develop
ff() { (cd "$f" && PATH="$ffbin:$PATH" "$f/scripts/release/forward-fix.sh" "$@"); }
expect_eq "a hotfix forwards to every newer release line, then develop" "$(ff targets hotfix/1.0.1 | tr '\n' ' ')" "release/1.1.0 release/1.2.0 release/1.3.0 release/1.4.0 develop "
expect_eq "a release forwards only to newer ones and develop" "$(ff targets release/1.2.0 | tr '\n' ' ')" "release/1.3.0 release/1.4.0 develop "
expect_eq "a fix made on main forwards to every open line, then develop" "$(ff targets main | tr '\n' ' ')" "release/1.1.0 release/1.2.0 release/1.3.0 release/1.4.0 develop "
# The propagation matrix by stage (ADR 0030, 2026-12-12): a fix made on a stage reaches
# the newer stages and develop, and never an older one. Stage order is version order,
# because one version is in each stage at a time (hotfix/1.7.1 is in production).
m="$(new_repo)"; mkdir -p "$m/scripts/release"; cp "$SCRIPTS/forward-fix.sh" "$m/scripts/release/"
echo base >"$m/a.txt"; git -C "$m" add -A; commit "$m" "chore: init"
mo="$(mktemp -d)"; git -C "$mo" init -q --bare -b develop; git -C "$m" remote add origin "$mo"
git -C "$m" push -q origin develop
for b in hotfix/1.7.1 release/1.8.0 release/1.9.0; do
  git -C "$m" switch -q -c "$b" develop; git -C "$m" push -q origin "$b"; git -C "$m" switch -q develop
done
mt() { (cd "$m" && PATH="$ffbin:$PATH" "$m/scripts/release/forward-fix.sh" targets "$1" | tr '\n' ' '); }
expect_eq "a production fix (hotfix) reaches beta, internal and develop" "$(mt hotfix/1.7.1)" "release/1.8.0 release/1.9.0 develop "
expect_eq "a beta fix reaches internal and develop, not production" "$(mt release/1.8.0)" "release/1.9.0 develop "
expect_eq "an internal fix reaches develop only, never an older stage" "$(mt release/1.9.0)" "develop "
# Forward conflicts (owner decision 2026-12-15): a code conflict is never an empty PR, a docs/ADR conflict that both
# sides changed is resolved by keeping both sides' lines, and a fix the target lacks the file for is a person's.
ad="$(new_repo)"; mkdir -p "$ad/scripts/release" "$ad/docs/adr"; cp "$SCRIPTS/forward-fix.sh" "$ad/scripts/release/"
printf 'Title\n\nbody\n' >"$ad/docs/adr/0030.md"; printf 'x\n' >"$ad/code.txt"; git -C "$ad" add -A; commit "$ad" "chore: init"
ado="$(mktemp -d)"; git -C "$ado" init -q --bare -b develop; git -C "$ad" remote add origin "$ado"
git -C "$ad" push -q origin develop
git -C "$ad" switch -q -c hotfix/1.0.1 develop; printf '\n## Amendment A\n\nfrom the fix\n' >>"$ad/docs/adr/0030.md"
git -C "$ad" commit -q -am "fix: amendment A"; ADR_FIX="$(git -C "$ad" rev-parse HEAD)"; git -C "$ad" push -q origin hotfix/1.0.1
git -C "$ad" switch -q develop; git -C "$ad" switch -q -c release/1.1.0 develop
printf '\n## Amendment B\n\nfrom the release\n' >>"$ad/docs/adr/0030.md"; git -C "$ad" commit -q -am "docs: amendment B"; git -C "$ad" push -q origin release/1.1.0
git -C "$ad" switch -q develop
af() { (cd "$ad" && PATH="$ffbin:$PATH" "$ad/scripts/release/forward-fix.sh" "$@"); }
: >"$FAKE_GH_LOG"; expect_eq "both sides amended the same ADR: the forward opens resolved" "$(af forward 11 hotfix/1.0.1 "$ADR_FIX" release/1.1.0)" "forward #11 to release/1.1.0: opened (clean)"
expect_eq "its ADR keeps both amendments and has no conflict markers" "$(git -C "$ado" show forward/pr-11-to-release-1.1.0:docs/adr/0030.md | grep -c -e 'Amendment A' -e 'Amendment B' | tr -d ' ')" "2"
expect_eq "and no marker is committed" "$(git -C "$ado" show forward/pr-11-to-release-1.1.0:docs/adr/0030.md | grep -c '^<<<<<<<')" "0"
# The approver recomputes the same union from the three blobs: its check and the bot's commit must agree.
ub="$(mktemp -d)"; git -C "$ad" show "$(git -C "$ad" merge-base release/1.1.0 hotfix/1.0.1):docs/adr/0030.md" >"$ub/base"
git -C "$ad" show "release/1.1.0:docs/adr/0030.md" >"$ub/ours"; git -C "$ad" show "$ADR_FIX:docs/adr/0030.md" >"$ub/theirs"
git merge-file -p --union "$ub/ours" "$ub/base" "$ub/theirs" >"$ub/union"
expect_eq "the committed ADR is the union of the three versions (what the approver recomputes)" \
  "$(git -C "$ado" show forward/pr-11-to-release-1.1.0:docs/adr/0030.md | cmp -s - "$ub/union" && echo same)" "same"
expect_eq "the body says the union was taken" "$(grep -c 'a union' "$FAKE_GH_LOG")" "1"

# Review on #1575: a non-ASCII ADR name is read literally (line output C-quotes it), a symlink or a mix with a note is
# never resolved as a union, and the conflict commit stages the fix's paths and nothing else in the checkout.
# The targets are release lines, so a note of their own version is kept, not left out.
ac="$(new_repo)"; mkdir -p "$ac/scripts/release" "$ac/docs/adr" "$ac/fastlane/release-notes/v1.6.0"; cp "$SCRIPTS/forward-fix.sh" "$ac/scripts/release/"
printf 'Title\n\nbody\n' >"$ac/docs/adr/café.md"; printf 'the note\n' >"$ac/fastlane/release-notes/v1.6.0/notes.txt"
printf 'victim\n' >"$ac/victim.txt"; printf 'x\n' >"$ac/code.txt"; git -C "$ac" add -A; commit "$ac" "chore: init"
aco="$(mktemp -d)"; git -C "$aco" init -q --bare -b develop; git -C "$ac" remote add origin "$aco"; git -C "$ac" push -q origin develop
git -C "$ac" switch -q -c hotfix/1.0.1 develop; printf '\n## Amendment A\n\nfrom the fix\n' >>"$ac/docs/adr/café.md"
git -C "$ac" commit -q -am "fix: amendment A (accented name)"; ACC_FIX="$(git -C "$ac" rev-parse HEAD)"; git -C "$ac" push -q origin hotfix/1.0.1
git -C "$ac" switch -q develop; git -C "$ac" switch -q -c release/1.1.0 develop
printf '\n## Amendment B\n\nfrom the release\n' >>"$ac/docs/adr/café.md"; git -C "$ac" commit -q -am "docs: amendment B (accented name)"; git -C "$ac" push -q origin release/1.1.0
git -C "$ac" switch -q develop
acf() { (cd "$ac" && PATH="$ffbin:$PATH" "$ac/scripts/release/forward-fix.sh" "$@"); }
: >"$FAKE_GH_LOG"; expect_eq "a non-ASCII ADR changed on both sides is resolved as a union" "$(acf forward 21 hotfix/1.0.1 "$ACC_FIX" release/1.1.0)" "forward #21 to release/1.1.0: opened (clean)"
expect_eq "and carries no marker" "$(git -C "$aco" show 'forward/pr-21-to-release-1.1.0:docs/adr/café.md' | grep -c '^<<<<<<<')" "0"
expect_eq "a union the approver holds takes needs-owner, as a conflict does" "$(grep -c -- '--label no-landing --label needs-owner' "$FAKE_GH_LOG")" "1"
expect_eq "and its body says a person judges the union" "$(grep -c 'A person must judge the union' "$FAKE_GH_LOG")" "1"

# A symlink on the target's side of an ADR conflict: never written through, the forward waits for a person.
git -C "$ac" switch -q -c release/1.5.0 develop; git -C "$ac" rm -q docs/adr/café.md; mkdir -p "$ac/docs/adr"; ln -s ../../victim.txt "$ac/docs/adr/café.md"
git -C "$ac" add -A; git -C "$ac" commit -q -m "chore: the line has a symlink where the ADR is"; git -C "$ac" push -q origin release/1.5.0; git -C "$ac" switch -q develop
git -C "$ac" switch -q -c link-fix hotfix/1.0.1; printf '\n## Amendment C\n\nthe fix\n' >>"$ac/docs/adr/café.md"; git -C "$ac" commit -q -am "fix: amendment C"; LINK_FIX="$(git -C "$ac" rev-parse HEAD)"
git -C "$ac" push -q origin link-fix; git -C "$ac" switch -q develop
: >"$FAKE_GH_LOG"; expect_eq "a symlink ADR is not unioned: the forward opens for a person" "$(acf forward 22 link-fix "$LINK_FIX" release/1.5.0)" "forward #22 to release/1.5.0: opened (conflict)"
expect_eq "and victim.txt is untouched on its branch" "$(git -C "$aco" show forward/pr-22-to-release-1.5.0:victim.txt)" "victim"

# A mix: the ADR changed on both sides, and the target deleted a note of its own version that the fix changed. Neither
# resolver settles the set alone, so the forward carries the markers for a person.
git -C "$ac" switch -q -c release/1.6.0 develop; git -C "$ac" rm -q fastlane/release-notes/v1.6.0/notes.txt
printf '\n## Amendment B2\n\nfrom the line\n' >>"$ac/docs/adr/café.md"; git -C "$ac" commit -q -am "chore: the line deleted the note and amended the ADR"
git -C "$ac" push -q origin release/1.6.0; git -C "$ac" switch -q develop
git -C "$ac" switch -q -c mixed-fix hotfix/1.0.1; printf 'fixed note\n' >"$ac/fastlane/release-notes/v1.6.0/notes.txt" 2>/dev/null || { mkdir -p "$ac/fastlane/release-notes/v1.6.0"; printf 'fixed note\n' >"$ac/fastlane/release-notes/v1.6.0/notes.txt"; }
printf '\n## Amendment D\n\nthe fix too\n' >>"$ac/docs/adr/café.md"; git -C "$ac" add -A; git -C "$ac" commit -q -m "fix: note and amendment"
MIX_FIX="$(git -C "$ac" rev-parse HEAD)"; git -C "$ac" push -q origin mixed-fix; git -C "$ac" switch -q develop
: >"$FAKE_GH_LOG"; expect_eq "an ADR union mixed with a note the target deleted is not settled: the forward opens for a person" "$(acf forward 23 mixed-fix "$MIX_FIX" release/1.6.0)" "forward #23 to release/1.6.0: opened (conflict)"
expect_eq "and its body names both conflicting paths" "$(grep -c -e 'café.md' "$FAKE_GH_LOG")" "1"
expect_eq "and names the note the target deleted under changed on one side" "$(grep -c 'Changed on one side only.*fastlane/release-notes/v1.6.0/notes.txt' "$FAKE_GH_LOG")" "1"

# A stray file in the checkout is not published with the conflict: only the fix's paths and the unmerged ones are.
git -C "$ac" switch -q -c release/1.7.0 develop; printf 'mine\n' >"$ac/code.txt"; git -C "$ac" commit -q -am "feat: a line of its own"; git -C "$ac" push -q origin release/1.7.0; git -C "$ac" switch -q develop
git -C "$ac" switch -q -c stray-fix hotfix/1.0.1; printf 'fixed\n' >"$ac/code.txt"; git -C "$ac" add code.txt; git -C "$ac" commit -q -m "fix: code"; STRAY_FIX="$(git -C "$ac" rev-parse HEAD)"
git -C "$ac" push -q origin stray-fix; git -C "$ac" switch -q develop
: >"$FAKE_GH_LOG"; expect_eq "a code conflict opens for a person with a stray file in the checkout" "$(printf 'stray\n' >"$ac/stray.txt"; acf forward 24 stray-fix "$STRAY_FIX" release/1.7.0)" "forward #24 to release/1.7.0: opened (conflict)"
expect_eq "and the stray file is not on its branch" "$(git -C "$aco" ls-tree --name-only forward/pr-24-to-release-1.7.0 | grep -c '^stray.txt$')" "0"
expect_eq "while the fix's own file is" "$(git -C "$aco" show forward/pr-24-to-release-1.7.0:code.txt | grep -c '^<<<<<<<')" "1"

# A fix that deletes a file the line modified: the cherry-pick leaves nothing to commit, so no PR and no push; an issue asks the owner.
git -C "$ac" switch -q -c release/1.8.0 develop; printf 'line edit\n' >"$ac/code.txt"; git -C "$ac" commit -q -am "feat: the line edits code.txt"; git -C "$ac" push -q origin release/1.8.0; git -C "$ac" switch -q develop
git -C "$ac" switch -q -c del-fix hotfix/1.0.1; git -C "$ac" rm -q code.txt; git -C "$ac" commit -q -m "fix: remove code.txt"; DEL_FIX="$(git -C "$ac" rev-parse HEAD)"
git -C "$ac" push -q origin del-fix; git -C "$ac" switch -q develop
: >"$FAKE_GH_LOG"; expect_eq "a conflict that leaves nothing to commit opens no PR" "$(acf forward 25 del-fix "$DEL_FIX" release/1.8.0)" "forward #25 to release/1.8.0: the conflict leaves nothing to commit; no PR, an issue asks the owner"
expect_eq "and no pr create runs" "$(grep -c 'pr create' "$FAKE_GH_LOG")" "0"
expect_eq "but an owner issue with needs-owner does" "$(grep -c 'issue create.*--label needs-owner' "$FAKE_GH_LOG")" "1"
expect_eq "and nothing is pushed for it" "$(git -C "$aco" rev-parse --verify -q forward/pr-25-to-release-1.8.0 >/dev/null && echo pushed || echo none)" "none"

# A changed file that fails to stage is a failed staging, never dropped from the index: the forward stops, pushes nothing,
# and does not commit the deletion of code.txt (review on #1575).
stg="$(mktemp -d)"; printf '#!/bin/bash\ncase "$*" in *"add -A -- code.txt"*) echo "fake add failure" >&2; exit 1 ;; esac\nexec "%s" "$@"\n' "$(command -v git)" >"$stg/git"; chmod +x "$stg/git"
: >"$FAKE_GH_LOG"; stg_out="$(cd "$ac" && PATH="$stg:$ffbin:$PATH" "$ac/scripts/release/forward-fix.sh" forward 26 stray-fix "$STRAY_FIX" release/1.7.0 2>&1)"; stg_rc=$?
expect_eq "a changed file that fails to stage stops the forward" "$(echo "$stg_out" | grep -c 'could not stage')" "1"
expect_eq "and the forward exits non-zero" "$([ "$stg_rc" -ne 0 ] && echo yes)" "yes"
expect_eq "and nothing is pushed or opened" "$(grep -c 'pr create' "$FAKE_GH_LOG")$(git -C "$aco" rev-parse --verify -q forward/pr-26-to-release-1.7.0 >/dev/null && echo pushed)" "0"
git -C "$ac" cherry-pick --abort >/dev/null 2>&1 || true; git -C "$ac" reset -q --hard; git -C "$ac" switch -q develop; rm -rf "$stg"

# A binary conflict has no markers: its body says so, and does not claim them (review on #1575).
git -C "$ac" switch -q -c release/1.9.0 develop; printf 'target bytes\0\n' >"$ac/img.bin"; git -C "$ac" add img.bin; git -C "$ac" commit -q -m "feat: the line's image"; git -C "$ac" push -q origin release/1.9.0; git -C "$ac" switch -q develop
git -C "$ac" switch -q -c bin-fix develop; printf 'fix bytes\0\n' >"$ac/img.bin"; printf 'text\n' >"$ac/text.txt"; git -C "$ac" add -A; git -C "$ac" commit -q -m "fix: image and text"; BIN_FIX="$(git -C "$ac" rev-parse HEAD)"
git -C "$ac" push -q origin bin-fix; git -C "$ac" switch -q develop
: >"$FAKE_GH_LOG"; expect_eq "a binary conflict with a text change opens for a person" "$(acf forward 27 bin-fix "$BIN_FIX" release/1.9.0)" "forward #27 to release/1.9.0: opened (conflict)"
expect_eq "its body names the binary path and says it has no markers" "$(grep -c 'img.bin.* have no markers' "$FAKE_GH_LOG")" "1"
expect_eq "and the body does not claim markers for it" "$(grep -c 'conflict markers in: img.bin' "$FAKE_GH_LOG")" "0"
expect_eq "the branch holds the target's bytes for the binary, not markers" "$(git -C "$aco" show forward/pr-27-to-release-1.9.0:img.bin | head -c 12 | tr -d '\0')" "target bytes"

# Round 5 of #1575: a conflict is classified by its kind, a partial ADR union is never committed, and a directory the
# target put where the fix changed a file is not staged recursively.
# (a) The target deleted a text file the fix modified: a modify/delete with no markers is not called a binary conflict.
must git -C "$ac" switch -q -c dm-fix develop; must eval 'printf "fixed\n" >"$ac/code.txt"'; must git -C "$ac" commit -q -am "fix: code, which the line deletes"; DM_FIX="$(git -C "$ac" rev-parse HEAD)"
must git -C "$ac" push -q origin dm-fix; must git -C "$ac" switch -q develop
git -C "$ac" switch -q -c release/2.0.0 develop; git -C "$ac" rm -q code.txt; git -C "$ac" commit -q -m "chore: the line deletes code.txt"; git -C "$ac" push -q origin release/2.0.0; git -C "$ac" switch -q develop
: >"$FAKE_GH_LOG"; expect_eq "a modify/delete on a text file opens for a person" "$(acf forward 28 dm-fix "$DM_FIX" release/2.0.0)" "forward #28 to release/2.0.0: opened (conflict)"
expect_eq "its body says it is changed on one side only" "$(grep -c 'Changed on one side only' "$FAKE_GH_LOG")" "1"
expect_eq "and does not call it binary" "$(grep -c 'Binary conflicts' "$FAKE_GH_LOG")" "0"

# (b) Two ADRs: a.md-style union first in path order is staged, then a second ADR with no base stage refuses. The partial union must not
# be committed: the first ADR keeps its markers, and the body names it.
git -C "$ac" switch -q -c pu-fix develop; printf '\n## Amendment E\n\nthe fix\n' >>"$ac/docs/adr/café.md"; printf 'new one\n' >"$ac/docs/adr/zz.md"
git -C "$ac" add -A; git -C "$ac" commit -q -m "fix: amendment E and a new ADR"; PU_FIX="$(git -C "$ac" rev-parse HEAD)"; git -C "$ac" push -q origin pu-fix; git -C "$ac" switch -q develop
git -C "$ac" switch -q -c release/2.1.0 develop; printf '\n## Amendment F\n\nthe line\n' >>"$ac/docs/adr/café.md"; printf 'other one\n' >"$ac/docs/adr/zz.md"
git -C "$ac" add -A; git -C "$ac" commit -q -m "chore: the line amends the ADR and adds its own zz"; git -C "$ac" push -q origin release/2.1.0; git -C "$ac" switch -q develop
: >"$FAKE_GH_LOG"; expect_eq "an ADR union that cannot finish opens for a person" "$(acf forward 29 pu-fix "$PU_FIX" release/2.1.0)" "forward #29 to release/2.1.0: opened (conflict)"
expect_eq "the first ADR is not committed as a union: it keeps its markers" "$(git -C "$aco" show 'forward/pr-29-to-release-2.1.0:docs/adr/café.md' | grep -c '^<<<<<<<')" "1"
expect_eq "and its body names it" "$(grep -c 'docs/adr/café.md' "$FAKE_GH_LOG")" "1"

# (c) The target replaced the fixed file with a directory, and the checkout has a stray file in it: the stray is not published.
git -C "$ac" switch -q -c dir-base develop; printf 'base\n' >"$ac/dirfile.txt"; git -C "$ac" add -A; git -C "$ac" commit -q -m "chore: a file the lines share"
git -C "$ac" push -q origin dir-base
git -C "$ac" switch -q -c dir-fix dir-base; printf 'fixed\n' >"$ac/dirfile.txt"; git -C "$ac" commit -q -am "fix: the file"; DIR_FIX="$(git -C "$ac" rev-parse HEAD)"; git -C "$ac" push -q origin dir-fix
git -C "$ac" switch -q -c release/2.2.0 dir-base; git -C "$ac" rm -q dirfile.txt; mkdir -p "$ac/dirfile.txt"; printf 'tracked\n' >"$ac/dirfile.txt/tracked"
git -C "$ac" add -A; git -C "$ac" commit -q -m "chore: the line made it a directory"; git -C "$ac" push -q origin release/2.2.0; git -C "$ac" switch -q develop
git -C "$ac" switch -q -c dir-tmp develop; git -C "$ac" branch -q -D dir-tmp; git -C "$ac" switch -q develop
mkdir -p "$ac/dirfile.txt"; printf 'stray\n' >"$ac/dirfile.txt/stray"
: >"$FAKE_GH_LOG"; expect_eq "a fix onto a line that made the file a directory opens for a person" "$(acf forward 30 dir-fix "$DIR_FIX" release/2.2.0)" "forward #30 to release/2.2.0: opened (conflict)"
expect_eq "and the stray file under the directory is not published" "$(git -C "$aco" ls-tree -r --name-only forward/pr-30-to-release-2.2.0 | grep -c '^dirfile.txt/stray$')" "0"
rm -rf "$ac/dirfile.txt"

# Round 7 of #1575: a rename's source record is not read as an entry, a conflicting submodule pointer opens no PR, and a
# text conflict is told from a binary one by the merge attribute and NUL bytes, not by a marker-like line alone.
# (a) A pure rename in the fix beside an ADR both sides amended: the rename's source name starts with "UU", and the union still forms.
rn="$(new_repo)"; mkdir -p "$rn/scripts/release" "$rn/docs/adr"; cp "$SCRIPTS/forward-fix.sh" "$rn/scripts/release/"
printf 'Title\n\nbody\n' >"$rn/docs/adr/0030.md"; printf 'moved content, long enough to be a clean rename 1\n2\n3\n4\n' >"$rn/UU-old.txt"
git -C "$rn" add -A; commit "$rn" "chore: init"; rno="$(mktemp -d)"; git -C "$rno" init -q --bare -b develop; git -C "$rn" remote add origin "$rno"; git -C "$rn" push -q origin develop
must git -C "$rn" switch -q -c release/3.0.0 develop; printf '\n## Amendment B\n\nthe line\n' >>"$rn/docs/adr/0030.md"; must git -C "$rn" commit -q -am "docs: amendment B"; must git -C "$rn" push -q origin release/3.0.0
must git -C "$rn" switch -q develop; must git -C "$rn" switch -q -c hotfix/3.0.1 develop; printf '\n## Amendment A\n\nthe fix\n' >>"$rn/docs/adr/0030.md"
must git -C "$rn" mv UU-old.txt moved.txt; must git -C "$rn" commit -q -am "fix: amendment A and a rename"; RN_FIX="$(git -C "$rn" rev-parse HEAD)"; must git -C "$rn" push -q origin hotfix/3.0.1; must git -C "$rn" switch -q develop
rnf() { (cd "$rn" && PATH="$ffbin:$PATH" "$rn/scripts/release/forward-fix.sh" "$@"); }
: >"$FAKE_GH_LOG"; expect_eq "a rename beside an ADR union does not read the rename's source as a conflict" "$(rnf forward 32 hotfix/3.0.1 "$RN_FIX" release/3.0.0)" "forward #32 to release/3.0.0: opened (clean)"
expect_eq "and the ADR keeps both amendments with no marker" "$(git -C "$rno" show forward/pr-32-to-release-3.0.0:docs/adr/0030.md | grep -c -e 'Amendment A' -e 'Amendment B' -e '^<<<<<<<' | tr -d ' ')" "2"

# (b) A conflicting submodule pointer: no PR, no push, and an owner issue.
gl="$(new_repo)"; mkdir -p "$gl/scripts/release"; cp "$SCRIPTS/forward-fix.sh" "$gl/scripts/release/"; commit "$gl" "chore: init"
glo="$(mktemp -d)"; git -C "$glo" init -q --bare -b develop; git -C "$gl" remote add origin "$glo"; git -C "$gl" push -q origin develop
must git -C "$gl" switch -q -c release/3.1.0 develop; must git -C "$gl" update-index --add --cacheinfo 160000,1111111111111111111111111111111111111111,sub
must git -C "$gl" commit -q -m "chore: the line pins sub"; must git -C "$gl" push -q origin release/3.1.0; must git -C "$gl" switch -q develop
must git -C "$gl" switch -q -c gl-fix develop; must git -C "$gl" update-index --add --cacheinfo 160000,2222222222222222222222222222222222222222,sub
must git -C "$gl" commit -q -m "fix: move sub"; GL_FIX="$(git -C "$gl" rev-parse HEAD)"; must git -C "$gl" push -q origin gl-fix; must git -C "$gl" switch -q develop
: >"$FAKE_GH_LOG"; gl_out="$(cd "$gl" && PATH="$ffbin:$PATH" "$gl/scripts/release/forward-fix.sh" forward 33 gl-fix "$GL_FIX" release/3.1.0 2>&1)"
expect_eq "a conflicting submodule pointer opens no PR, and says why" "$gl_out" "forward #33 to release/3.1.0: the cherry-pick conflicts on a submodule pointer; no PR, an issue asks the owner"
expect_eq "and an owner issue is filed" "$(grep -c 'issue create.*--label needs-owner' "$FAKE_GH_LOG")" "1"
expect_eq "and no PR is created or pushed" "$(grep -c 'pr create' "$FAKE_GH_LOG")$(git -C "$glo" rev-parse --verify -q forward/pr-33-to-release-3.1.0 >/dev/null && echo pushed)" "0"

# (c) A `-merge` file that holds a marker-like line is binary to git: it is named as binary, not as a text conflict.
mk="$(new_repo)"; mkdir -p "$mk/scripts/release"; cp "$SCRIPTS/forward-fix.sh" "$mk/scripts/release/"
printf 'marker.dat -merge\n' >"$mk/.gitattributes"; git -C "$mk" add -A; commit "$mk" "chore: init"; mko="$(mktemp -d)"; git -C "$mko" init -q --bare -b develop; git -C "$mk" remote add origin "$mko"; git -C "$mk" push -q origin develop
must git -C "$mk" switch -q -c release/3.2.0 develop; must eval 'printf "target\n<<<<<<< fake\nline\n" >"$mk/marker.dat"'; must git -C "$mk" add -A; must git -C "$mk" commit -q -m "chore: the line's file"; must git -C "$mk" push -q origin release/3.2.0; must git -C "$mk" switch -q develop
must git -C "$mk" switch -q -c mk-fix develop; must eval 'printf "fix\n<<<<<<< fake\nline2\n" >"$mk/marker.dat"'; must eval 'printf "x\n" >"$mk/text.txt"'; must git -C "$mk" add -A; must git -C "$mk" commit -q -m "fix: the file and a text"; MK_FIX="$(git -C "$mk" rev-parse HEAD)"; must git -C "$mk" push -q origin mk-fix; must git -C "$mk" switch -q develop
: >"$FAKE_GH_LOG"; mk_out="$(cd "$mk" && PATH="$ffbin:$PATH" "$mk/scripts/release/forward-fix.sh" forward 34 mk-fix "$MK_FIX" release/3.2.0 2>&1)"
expect_eq "a -merge file with a marker-like line opens for a person" "$(tail -n 1 <<<"$mk_out")" "forward #34 to release/3.2.0: opened (conflict)"
expect_eq "its body names it as binary" "$(grep -c 'Binary conflicts.* marker.dat have no markers' "$FAKE_GH_LOG")" "1"
expect_eq "and does not list it among the text conflicts" "$(grep -c 'markers in:.*marker.dat' "$FAKE_GH_LOG")" "0"

# Round 8 of #1575: a pick that cannot be committed ends the run (no fallback commit), a gitlink is found in a long
# listing without SIGPIPE, and a binary stage on the incoming side is binary even when the target has no NUL byte.
# (a) A commit hook refuses the resolved ADR union: the run ends, pushes nothing, and opens no PR.
hk="$(new_repo)"; mkdir -p "$hk/scripts/release" "$hk/docs/adr"; cp "$SCRIPTS/forward-fix.sh" "$hk/scripts/release/"
printf 'Title\n\nbody\n' >"$hk/docs/adr/0030.md"; git -C "$hk" add -A; commit "$hk" "chore: init"; hko="$(mktemp -d)"; git -C "$hk" init -q --bare -b develop "$hko" 2>/dev/null; git -C "$hk" remote add origin "$hko"; git -C "$hk" push -q origin develop
must git -C "$hk" switch -q -c release/3.4.0 develop; printf '\n## Amendment B\n\nthe line\n' >>"$hk/docs/adr/0030.md"; must git -C "$hk" commit -q -am "docs: amendment B"; must git -C "$hk" push -q origin release/3.4.0
must git -C "$hk" switch -q develop; must git -C "$hk" switch -q -c hk-fix develop; printf '\n## Amendment A\n\nthe fix\n' >>"$hk/docs/adr/0030.md"; must git -C "$hk" commit -q -am "fix: amendment A"
HK_FIX="$(git -C "$hk" rev-parse HEAD)"; must git -C "$hk" push -q origin hk-fix; must git -C "$hk" switch -q develop
printf '#!/bin/sh\n[ -e "$(git rev-parse --show-toplevel)/.refuse-commit" ] && exit 1\nexit 0\n' >"$hk/.git/hooks/pre-commit"; chmod +x "$hk/.git/hooks/pre-commit"; printf 'x\n' >"$hk/.refuse-commit"
: >"$FAKE_GH_LOG"; hk_out="$(cd "$hk" && PATH="$ffbin:$PATH" "$hk/scripts/release/forward-fix.sh" forward 35 hk-fix "$HK_FIX" release/3.4.0 2>&1)"; hk_rc=$?
expect_eq "a refused commit of a resolved union ends the run, and says so" "$(grep -c 'could not be committed' <<<"$hk_out")" "1"
expect_eq "and the run exits non-zero" "$([ "$hk_rc" -ne 0 ] && echo yes)" "yes"
expect_eq "no PR is opened and nothing is pushed for it" "$(grep -c 'pr create' "$FAKE_GH_LOG")$(git -C "$hko" rev-parse --verify -q forward/pr-35-to-release-3.4.0 >/dev/null && echo pushed)" "0"
rm -f "$hk/.refuse-commit"; git -C "$hk" cherry-pick --abort >/dev/null 2>&1 || true; git -C "$hk" reset -q --hard; git -C "$hk" switch -q develop; rm -f "$hk/.git/hooks/pre-commit"

# (b) A conflicting submodule pointer beside a long conflict listing: the owner issue is still filed (no SIGPIPE).
lg="$(new_repo)"; mkdir -p "$lg/scripts/release"; cp "$SCRIPTS/forward-fix.sh" "$lg/scripts/release/"; git -C "$lg" add -A; commit "$lg" "chore: init"
lgo="$(mktemp -d)"; git -C "$lgo" init -q --bare -b develop; git -C "$lg" remote add origin "$lgo"; git -C "$lg" push -q origin develop
must git -C "$lg" switch -q -c release/3.5.0 develop
for i in $(seq 1 300); do printf 'target %s\n' "$i" >"$lg/a-long-file-name-for-the-listing-$(printf '%03d' "$i")-with-padding-to-fill-a-pipe-buffer.txt"; done
must git -C "$lg" add -A; must git -C "$lg" update-index --add --cacheinfo 160000,3333333333333333333333333333333333333333,sub
must git -C "$lg" commit -q -m "chore: the line's files and pointer"; must git -C "$lg" push -q origin release/3.5.0; must git -C "$lg" switch -q develop
must git -C "$lg" switch -q -c lg-fix develop
for i in $(seq 1 300); do printf 'fix %s\n' "$i" >"$lg/a-long-file-name-for-the-listing-$(printf '%03d' "$i")-with-padding-to-fill-a-pipe-buffer.txt"; done
must git -C "$lg" add -A; must git -C "$lg" update-index --add --cacheinfo 160000,4444444444444444444444444444444444444444,sub
must git -C "$lg" commit -q -m "fix: the files and pointer"; LG_FIX="$(git -C "$lg" rev-parse HEAD)"; must git -C "$lg" push -q origin lg-fix; must git -C "$lg" switch -q develop
: >"$FAKE_GH_LOG"; lg_out="$(cd "$lg" && PATH="$ffbin:$PATH" "$lg/scripts/release/forward-fix.sh" forward 36 lg-fix "$LG_FIX" release/3.5.0 2>&1)"
expect_eq "a long listing with a submodule pointer still refers it to the owner" "$(tail -n 1 <<<"$lg_out")" "forward #36 to release/3.5.0: the cherry-pick conflicts on a submodule pointer; no PR, an issue asks the owner"
expect_eq "and files its owner issue" "$(grep -c 'issue create.*--label needs-owner' "$FAKE_GH_LOG")" "1"

# (c) The target has no NUL byte, but the incoming side is binary: git keeps the target's bytes, so no markers, and
# the PR names it as binary (review on #1575).
bn="$(new_repo)"; mkdir -p "$bn/scripts/release"; cp "$SCRIPTS/forward-fix.sh" "$bn/scripts/release/"; git -C "$bn" add -A; commit "$bn" "chore: init"
bno="$(mktemp -d)"; git -C "$bno" init -q --bare -b develop; git -C "$bn" remote add origin "$bno"; git -C "$bn" push -q origin develop
must git -C "$bn" switch -q -c release/3.6.0 develop; must eval 'printf "target <<<<<<< marker\n" >"$bn/mixed.dat"'; must git -C "$bn" add -A; must git -C "$bn" commit -q -m "chore: the line's file"; must git -C "$bn" push -q origin release/3.6.0; must git -C "$bn" switch -q develop
must git -C "$bn" switch -q -c bn-fix develop; must eval 'printf "picked\0\n" >"$bn/mixed.dat"'; must eval 'printf "x\n" >"$bn/text.txt"'; must git -C "$bn" add -A; must git -C "$bn" commit -q -m "fix: a binary file and a text"; BN_FIX="$(git -C "$bn" rev-parse HEAD)"; must git -C "$bn" push -q origin bn-fix; must git -C "$bn" switch -q develop
: >"$FAKE_GH_LOG"; bn_out="$(cd "$bn" && PATH="$ffbin:$PATH" "$bn/scripts/release/forward-fix.sh" forward 37 bn-fix "$BN_FIX" release/3.6.0 2>&1)"
expect_eq "a binary incoming side is named as binary" "$(grep -c 'Binary conflicts.* mixed.dat have no markers' "$FAKE_GH_LOG")" "1"
expect_eq "and is not listed among the text conflicts" "$(grep -c 'markers in:.*mixed.dat' "$FAKE_GH_LOG")" "0"

# (d) #1491: a hotfix whose fix a release branch already has in an open PR. The pick conflicts (the line before it differs on
# the target), but the sibling PR into that branch makes the same change, so no forward is opened. A sibling that does
# something else, and no sibling at all, still get the conflicting forward.
sb="$(new_repo)"; mkdir -p "$sb/scripts/release"; cp "$SCRIPTS/forward-fix.sh" "$sb/scripts/release/"
must eval 'printf "a\nb\nc\nd\ne\n" >"$sb/f.txt"'; must git -C "$sb" add -A; commit "$sb" "chore: init"
sbo="$(mktemp -d)"; git -C "$sbo" init -q --bare -b develop; git -C "$sb" remote add origin "$sbo"; git -C "$sb" push -q origin develop
must git -C "$sb" switch -q -c release/5.0.0 develop; must eval 'printf "a\nB-target\nc\nd\ne\n" >"$sb/f.txt"'; must git -C "$sb" add -A; must git -C "$sb" commit -q -m "chore: a line next to the fix"; must git -C "$sb" push -q origin release/5.0.0
must git -C "$sb" switch -q -c sib-same; must eval 'printf "a\nB-target\nC-fix\nd\ne\n" >"$sb/f.txt"'; must git -C "$sb" add -A; must git -C "$sb" commit -q -m "fix: C"; must git -C "$sb" push -q origin sib-same:refs/pull/9/head
must git -C "$sb" switch -q release/5.0.0; must git -C "$sb" switch -q -c sib-other; must eval 'printf "a\nB-target\nC-different\nd\ne\n" >"$sb/f.txt"'; must git -C "$sb" add -A; must git -C "$sb" commit -q -m "fix: other"; must git -C "$sb" push -q origin sib-other:refs/pull/10/head
must git -C "$sb" switch -q -c sb-fix develop; must eval 'printf "a\nb\nC-fix\nd\ne\n" >"$sb/f.txt"'; must git -C "$sb" add -A; must git -C "$sb" commit -q -m "fix: C"; SB_FIX="$(git -C "$sb" rev-parse HEAD)"; must git -C "$sb" push -q origin sb-fix; must git -C "$sb" switch -q develop
sbf() { : >"$FAKE_GH_LOG"; (cd "$sb" && FAKE_SIBLING_PRS="$1" PATH="$ffbin:$PATH" "$sb/scripts/release/forward-fix.sh" forward 51 sb-fix "$SB_FIX" release/5.0.0 2>&1); }
sb_out="$(sbf 9)"
expect_eq "an open sibling PR with the same change skips the forward" "$(grep -c 'open PR #9 already carries the same change' <<<"$sb_out")" "1"
expect_eq "and opens no PR" "$(grep -c 'pr create' "$FAKE_GH_LOG")" "0"
sbf 10 >/dev/null
expect_eq "a sibling PR making another change does not stop the forward" "$(grep -c 'pr create' "$FAKE_GH_LOG")" "1"
sbf "" >/dev/null
expect_eq "with no sibling PR the conflicting forward is opened as before" "$(grep -c 'pr create' "$FAKE_GH_LOG")" "1"

# (e) #1560: a release line cut while the forwards run is not in the list `all` started with. The fake gh cuts release/5.2.0
# from develop (without the fix) when the first PR is created; the second pass lists the targets again and forwards to it.
nl="$(new_repo)"; mkdir -p "$nl/scripts/release"; cp "$SCRIPTS/forward-fix.sh" "$nl/scripts/release/"
must eval 'echo base >"$nl/a.txt"'; must git -C "$nl" add -A; commit "$nl" "chore: init"
nlo="$(mktemp -d)"; git -C "$nlo" init -q --bare -b develop; git -C "$nl" remote add origin "$nlo"; git -C "$nl" push -q origin develop
must git -C "$nl" switch -q -c release/5.1.0 develop; must git -C "$nl" push -q origin release/5.1.0
must git -C "$nl" switch -q -c hotfix/5.0.1 develop; must eval 'echo fix >"$nl/fix.txt"'; must git -C "$nl" add -A; commit "$nl" "fix: late"
NL_FIX="$(git -C "$nl" rev-parse HEAD)"; must git -C "$nl" push -q origin hotfix/5.0.1; must git -C "$nl" switch -q develop
nlf() { : >"$FAKE_GH_LOG"; (cd "$nl" && FAKE_CUT_ON_CREATE="$1" PATH="$ffbin:$PATH" "$nl/scripts/release/forward-fix.sh" all 61 hotfix/5.0.1 "$NL_FIX" 2>&1); }
nl_out="$(nlf "git -C $nl push -q origin develop:refs/heads/release/5.2.0")"
expect_eq "a line cut during the forwards gets the fix too" "$(grep -c 'forward #61 to release/5.2.0: opened' <<<"$nl_out")" "1"
expect_eq "and the lines it already forwarded to are not forwarded again" "$(grep -c 'forward #61 to release/5.1.0' <<<"$nl_out")" "1"
expect_eq "three PRs in all: the old line, develop, the new line" "$(grep -c 'pr create' "$FAKE_GH_LOG")" "3"

# (f) #1561: two jobs that checked at the same moment each open a forward of one fix to a line. After a job opens its PR it
# looks for an older open forward into the line that makes the same change, and closes its own (newer) PR in favour of it. The
# fake lists PR 9 as the other forward; its head is the same change, another change, or absent.
dq="$(new_repo)"; mkdir -p "$dq/scripts/release"; cp "$SCRIPTS/forward-fix.sh" "$dq/scripts/release/"
must eval 'printf "a\nb\nc\n" >"$dq/f.txt"'; must git -C "$dq" add -A; commit "$dq" "chore: init"
dqo="$(mktemp -d)"; git -C "$dqo" init -q --bare -b develop; git -C "$dq" remote add origin "$dqo"; git -C "$dq" push -q origin develop
must git -C "$dq" switch -q -c release/6.0.0 develop; must git -C "$dq" push -q origin release/6.0.0
must git -C "$dq" switch -q -c dq-same release/6.0.0; must eval 'printf "a\nb\nC-fix\n" >"$dq/f.txt"'; must git -C "$dq" add -A; must git -C "$dq" commit -q -m "fix: C"; must git -C "$dq" push -q origin dq-same:refs/pull/9/head
must git -C "$dq" switch -q -c dq-other release/6.0.0; must eval 'printf "a\nb\nC-different\n" >"$dq/f.txt"'; must git -C "$dq" add -A; must git -C "$dq" commit -q -m "fix: other"; must git -C "$dq" push -q origin dq-other:refs/pull/9/head -f
must git -C "$dq" switch -q -c dq-fix develop; must eval 'printf "a\nb\nC-fix\n" >"$dq/f.txt"'; must git -C "$dq" add -A; must git -C "$dq" commit -q -m "fix: C"; DQ_FIX="$(git -C "$dq" rev-parse HEAD)"; must git -C "$dq" push -q origin dq-fix; must git -C "$dq" switch -q develop
dqf() { : >"$FAKE_GH_LOG"; (cd "$dq" && FAKE_CREATE_URL="https://github.com/muviss/test/pull/$2" FAKE_SIBLING_PRS="$1" PATH="$ffbin:$PATH" "$dq/scripts/release/forward-fix.sh" forward 71 dq-fix "$DQ_FIX" release/6.0.0 2>&1); }
must git -C "$dq" push -q origin dq-other:refs/pull/9/head -f
dqf 9 12 >/dev/null
expect_eq "an older forward with another change leaves this one open" "$(grep -c 'pr close' "$FAKE_GH_LOG")" "0"
must git -C "$dq" push -q origin dq-same:refs/pull/9/head -f
dq_out="$(dqf 9 12)"
expect_eq "an older open forward with the same change closes this newer one" "$(grep -c 'pr close --repo [^ ]* 12 --delete-branch' "$FAKE_GH_LOG")" "1"
expect_eq "and says which PR carries the fix" "$(grep -c 'forward #71 to release/6.0.0: #9 already forwards the same change; closed #12' <<<"$dq_out")" "1"
dqf 20 12 >/dev/null
expect_eq "a forward opened after this one is left to close itself" "$(grep -c 'pr close' "$FAKE_GH_LOG")" "0"
dqf "" 12 >/dev/null
expect_eq "no other forward leaves this one open" "$(grep -c 'pr close' "$FAKE_GH_LOG")" "0"

# A listing that fails (the remote cannot be read) fails the run: no targets must not read as nothing to forward.
nlb="$(mktemp -d)"; git clone -q "$nl" "$nlb/c" 2>/dev/null; mkdir -p "$nlb/c/scripts/release"; cp "$SCRIPTS/forward-fix.sh" "$nlb/c/scripts/release/"
must git -C "$nlb/c" remote set-url origin "$nlb/does-not-exist"
(cd "$nlb/c" && PATH="$ffbin:$PATH" "$nlb/c/scripts/release/forward-fix.sh" all 62 hotfix/5.0.1 "$NL_FIX" >/dev/null 2>&1); nl_rc=$?
expect_eq "a target listing that fails fails the run" "$([ "$nl_rc" -ne 0 ] && echo failed || echo passed)" "failed"

# Round 9 of #1575: git's binary boundary is the first 8000 bytes, the configured marker size is read, and an untracked file
# at a path the pick names (the source of a rename the target made) is not staged.
# (a) A NUL after the first 8000 bytes does not make a text conflict binary: git merges it as text, and it has markers.
bd="$(new_repo)"; mkdir -p "$bd/scripts/release"; cp "$SCRIPTS/forward-fix.sh" "$bd/scripts/release/"; git -C "$bd" add -A; commit "$bd" "chore: init"
bdo="$(mktemp -d)"; git -C "$bdo" init -q --bare -b develop; git -C "$bd" remote add origin "$bdo"; git -C "$bd" push -q origin develop
must git -C "$bd" switch -q -c release/4.0.0 develop; must eval 'printf "target\n" >"$bd/boundary.dat"'; must git -C "$bd" add -A; must git -C "$bd" commit -q -m "chore: the line's file"; must git -C "$bd" push -q origin release/4.0.0; must git -C "$bd" switch -q develop
must git -C "$bd" switch -q -c bd-fix develop; must eval 'printf "fix line\n" >"$bd/boundary.dat"; head -c 9000 /dev/zero | tr "\0" x >>"$bd/boundary.dat"; printf "\0\n" >>"$bd/boundary.dat"'
must git -C "$bd" add -A; must git -C "$bd" commit -q -m "fix: a file with a NUL beyond 8000 bytes"; BD_FIX="$(git -C "$bd" rev-parse HEAD)"; must git -C "$bd" push -q origin bd-fix; must git -C "$bd" switch -q develop
: >"$FAKE_GH_LOG"; bd_out="$(cd "$bd" && PATH="$ffbin:$PATH" "$bd/scripts/release/forward-fix.sh" forward 39 bd-fix "$BD_FIX" release/4.0.0 2>&1)"
expect_eq "a NUL after 8000 bytes leaves a text conflict, named with its markers" "$(grep -c 'markers in:.*boundary.dat' "$FAKE_GH_LOG")" "1"
expect_eq "and it is not called binary" "$(grep -c 'Binary conflicts.*boundary.dat' "$FAKE_GH_LOG")" "0"

# (b) conflict-marker-size=3 (an attribute) makes the markers `<<<`: they are still text markers.
sz="$(new_repo)"; mkdir -p "$sz/scripts/release"; cp "$SCRIPTS/forward-fix.sh" "$sz/scripts/release/"; printf 'size3.txt conflict-marker-size=3\n' >"$sz/.gitattributes"; git -C "$sz" add -A; commit "$sz" "chore: init"
szo="$(mktemp -d)"; git -C "$sz" init -q --bare -b develop "$szo"; git -C "$sz" remote add origin "$szo"; git -C "$sz" push -q origin develop
must git -C "$sz" switch -q -c release/4.1.0 develop; must eval 'printf "target\n" >"$sz/size3.txt"'; must git -C "$sz" add -A; must git -C "$sz" commit -q -m "chore: the line's file"; must git -C "$sz" push -q origin release/4.1.0; must git -C "$sz" switch -q develop
must git -C "$sz" switch -q -c sz-fix develop; must eval 'printf "fix\n" >"$sz/size3.txt"'; must git -C "$sz" add -A; must git -C "$sz" commit -q -m "fix: the file"; SZ_FIX="$(git -C "$sz" rev-parse HEAD)"; must git -C "$sz" push -q origin sz-fix; must git -C "$sz" switch -q develop
: >"$FAKE_GH_LOG"; sz_out="$(cd "$sz" && PATH="$ffbin:$PATH" "$sz/scripts/release/forward-fix.sh" forward 40 sz-fix "$SZ_FIX" release/4.1.0 2>&1)"
expect_eq "a three-character marker is read, so the file is a text conflict" "$(grep -c 'markers in:.*size3.txt' "$FAKE_GH_LOG")" "1"
expect_eq "and the file is not called binary" "$(grep -c 'Binary conflicts.*size3.txt' "$FAKE_GH_LOG")" "0"

# (c) The target renamed old.txt to new.txt, and the checkout has an untracked old.txt that the pick would write: git refuses the
# pick (no conflict, nothing staged). That is not "already there": nothing is pushed and the run fails (review on #1575).
rp="$(new_repo)"; mkdir -p "$rp/scripts/release"; cp "$SCRIPTS/forward-fix.sh" "$rp/scripts/release/"; printf 'a\nb\nc\n' >"$rp/old.txt"; git -C "$rp" add -A; commit "$rp" "chore: init"
rpo="$(mktemp -d)"; git -C "$rpo" init -q --bare -b develop; git -C "$rp" remote add origin "$rpo"; git -C "$rp" push -q origin develop
must git -C "$rp" switch -q -c release/4.2.0 develop; must git -C "$rp" mv old.txt new.txt; must eval 'printf "a\nb\ntarget\n" >"$rp/new.txt"'
must git -C "$rp" add -A; must git -C "$rp" commit -q -m "chore: the line renamed the file"; must git -C "$rp" push -q origin release/4.2.0
must git -C "$rp" switch -q develop; must git -C "$rp" switch -q -c rp-fix develop; must eval 'printf "fixed\nb\nc\n" >"$rp/old.txt"'
must git -C "$rp" commit -q -am "fix: old.txt"; RP_FIX="$(git -C "$rp" rev-parse HEAD)"; must git -C "$rp" push -q origin rp-fix
must git -C "$rp" switch -q develop; must git -C "$rp" switch -q -c rp-idle develop; must git -C "$rp" rm -q old.txt; must git -C "$rp" commit -q -m "chore: no old.txt here"
must eval 'printf "stray\n" >"$rp/old.txt"'
: >"$FAKE_GH_LOG"; rp_out="$(cd "$rp" && PATH="$ffbin:$PATH" "$rp/scripts/release/forward-fix.sh" forward 41 rp-fix "$RP_FIX" release/4.2.0 2>&1)"; rp_rc=$?
expect_eq "a refused pick says so, and the run fails" "$(grep -c 'the cherry-pick was refused' <<<"$rp_out")$([ "$rp_rc" -ne 0 ] && echo +fail)" "1+fail"
expect_eq "no PR is opened and nothing is pushed for it" "$(grep -c 'pr create' "$FAKE_GH_LOG")$(git -C "$rpo" rev-parse --verify -q forward/pr-41-to-release-4.2.0 >/dev/null && echo pushed)" "0"

# Round 10 of #1575: an ADR marked -merge is binary to git, so it is never resolved as a union; and the marker commit names
# each kind of conflict.
ng="$(new_repo)"; mkdir -p "$ng/scripts/release" "$ng/docs/adr"; cp "$SCRIPTS/forward-fix.sh" "$ng/scripts/release/"
printf 'docs/adr/0030.md -merge\n' >"$ng/.gitattributes"; printf 'Title\n\nbody\n' >"$ng/docs/adr/0030.md"; git -C "$ng" add -A; commit "$ng" "chore: init"
ngo="$(mktemp -d)"; git -C "$ngo" init -q --bare -b develop; git -C "$ng" remote add origin "$ngo"; git -C "$ng" push -q origin develop
must git -C "$ng" switch -q -c release/4.4.0 develop; printf '\n## Amendment B\n\nthe line\n' >>"$ng/docs/adr/0030.md"; must git -C "$ng" commit -q -am "docs: amendment B"; must git -C "$ng" push -q origin release/4.4.0
must git -C "$ng" switch -q develop; must git -C "$ng" switch -q -c ng-fix develop; printf '\n## Amendment A\n\nthe fix\n' >>"$ng/docs/adr/0030.md"; must eval 'printf "x\n" >"$ng/text.txt"'; must git -C "$ng" add -A; must git -C "$ng" commit -q -m "fix: amendment A and a text file"
NG_FIX="$(git -C "$ng" rev-parse HEAD)"; must git -C "$ng" push -q origin ng-fix; must git -C "$ng" switch -q develop
: >"$FAKE_GH_LOG"; ng_out="$(cd "$ng" && PATH="$ffbin:$PATH" "$ng/scripts/release/forward-fix.sh" forward 43 ng-fix "$NG_FIX" release/4.4.0 2>&1)"
expect_eq "an ADR marked -merge is not unioned: the forward opens for a person" "$(tail -n 1 <<<"$ng_out")" "forward #43 to release/4.4.0: opened (conflict)"
expect_eq "and the ADR is named as binary, with no union notice" "$(grep -c 'Binary conflicts.*0030.md' "$FAKE_GH_LOG")$(grep -c 'Docs.\*\*' "$FAKE_GH_LOG")" "10"
expect_eq "the commit describes each kind of conflict" "$(git -C "$ngo" log -1 --format=%B forward/pr-43-to-release-4.4.0 | grep -c 'binary, with the target')" "1"
expect_eq "and the file that is binary is named there" "$(git -C "$ngo" log -1 --format=%B forward/pr-43-to-release-4.4.0 | grep -c 'binary, with the target.*0030.md')" "1"

# A code conflict: the branch carries the pick with its markers, never an empty commit, and an open forward is not closed.
git -C "$ad" switch -q -c release/1.2.0 develop; printf 'mine\n' >"$ad/code.txt"; git -C "$ad" commit -q -am "feat: a line of its own"; git -C "$ad" push -q origin release/1.2.0; git -C "$ad" switch -q develop
git -C "$ad" switch -q -c fixcode hotfix/1.0.1; printf 'fixed\n' >"$ad/code.txt"; git -C "$ad" commit -q -am "fix: code"; CODE_FIX="$(git -C "$ad" rev-parse HEAD)"; git -C "$ad" switch -q develop
: >"$FAKE_GH_LOG"; expect_eq "a code conflict opens for a person" "$(af forward 12 fixcode "$CODE_FIX" release/1.2.0)" "forward #12 to release/1.2.0: opened (conflict)"
expect_eq "its branch carries the markers, not an empty commit" "$(git -C "$ado" show forward/pr-12-to-release-1.2.0:code.txt | grep -c '^<<<<<<<')" "1"
expect_eq "the marker commit changes files" "$(git -C "$ado" diff --quiet forward/pr-12-to-release-1.2.0~1 forward/pr-12-to-release-1.2.0 && echo empty || echo changes)" "changes"
expect_eq "its body names the conflicting path" "$(grep -c 'in: code.txt' "$FAKE_GH_LOG")" "1"
: >"$FAKE_GH_LOG"; expect_eq "a conflicting forward that is already open is not closed as empty" "$(FAKE_OPEN_PR=12 af forward 12 fixcode "$CODE_FIX" release/1.2.0)" "forward #12 to release/1.2.0: already open as #12"
expect_eq "and nothing closes it" "$(grep -c 'pr close' "$FAKE_GH_LOG")" "0"

# A line that lacks the file the fix changes (its tooling came later): a person decides, the PR carries the conflict.
git -C "$ad" switch -q -c release/1.3.0 develop; git -C "$ad" rm -q code.txt; git -C "$ad" commit -q -m "chore: a line cut before the file"; git -C "$ad" push -q origin release/1.3.0; git -C "$ad" switch -q develop
: >"$FAKE_GH_LOG"; expect_eq "a fix to a file the line lacks opens for a person, not closed" "$(af forward 13 fixcode "$CODE_FIX" release/1.3.0)" "forward #13 to release/1.3.0: opened (conflict)"
expect_eq "and the file is not silently dropped: its branch has the change" "$(git -C "$ado" show forward/pr-13-to-release-1.3.0:code.txt 2>/dev/null | grep -c -e '^<<<<<<<' -e fixed | tr -d ' ')" "1"
: >"$FAKE_GH_LOG"; expect_eq "a clean cherry-pick opens its PR" "$(ff forward 7 release/1.1.0 "$FIXSHA" release/1.2.0)" "forward #7 to release/1.2.0: opened (clean)"
expect_eq "the forward branch is on origin" "$(git -C "$fo" rev-parse --verify -q forward/pr-7-to-release-1.2.0 >/dev/null && echo yes)" "yes"
expect_eq "the PR goes to the target, labelled no-landing" "$(grep -c -- '--base release/1.2.0 --head forward/pr-7-to-release-1.2.0' "$FAKE_GH_LOG")" "1"
expect_eq "and carries no-landing" "$(grep -c -- '--label no-landing' "$FAKE_GH_LOG")" "1"
expect_eq "a clean forward does not wait on the owner" "$(grep -c -- '--label needs-owner' "$FAKE_GH_LOG")" "0"
: >"$FAKE_GH_LOG"; expect_eq "a conflict still opens the PR, empty, for a person" "$(ff forward 7 release/1.1.0 "$FIXSHA" release/1.3.0)" "forward #7 to release/1.3.0: opened (conflict)"
expect_eq "its body names the conflict" "$(grep -c 'Conflicts' "$FAKE_GH_LOG")" "1"
# Review on #1558, round 26: a forward that waits for a person carries needs-owner beside no-landing.
expect_eq "a conflict forward takes needs-owner" "$(grep -c -- '--label no-landing --label needs-owner' "$FAKE_GH_LOG")" "1"
expect_eq "the conflicting branch carries only the marker commit" "$(git -C "$fo" log --format=%s -n 1 forward/pr-7-to-release-1.3.0)" "chore(release): forward #7 to release/1.3.0 needs a person"
expect_eq "a merge commit is forwarded as its branch's change (-m 1)" "$(ff forward 8 release/1.1.0 "$MERGESHA" release/1.2.0 >/dev/null && git -C "$fo" show forward/pr-8-to-release-1.2.0:side.txt)" "side"
: >"$FAKE_GH_LOG"; expect_eq "an open forward PR is not opened twice" "$(FAKE_OPEN_PR=9 ff forward 7 release/1.1.0 "$FIXSHA" release/1.2.0)" "forward #7 to release/1.2.0: already open as #9"
expect_eq "and no PR is created for it" "$(grep -c 'pr create' "$FAKE_GH_LOG")" "0"
: >"$FAKE_GH_LOG"; expect_eq "a target that already has the fix is skipped" "$(ff forward 7 release/1.1.0 "$FIXSHA" release/1.4.0)" "forward #7 to release/1.4.0: already on release/1.4.0, no PR and no RC"
expect_eq "and gets no PR or branch" "$(grep -c 'pr create' "$FAKE_GH_LOG")$(git -C "$fo" rev-parse --verify -q forward/pr-7-to-release-1.4.0 >/dev/null && echo pushed)" "0"
: >"$FAKE_GH_LOG"; expect_eq "a present fix closes the open forward for that line" "$(FAKE_OPEN_PR=9 ff forward 7 release/1.1.0 "$FIXSHA" release/1.4.0)" "forward #7 to release/1.4.0: already on release/1.4.0, closed #9 (no RC)"
expect_eq "closed with a pr close, and no PR is opened" "$(grep -c 'pr close --repo muviss/test 9' "$FAKE_GH_LOG")$(grep -c 'pr create' "$FAKE_GH_LOG")" "10"
# Partly present: release/1.31.0 has two.txt as the fix does, but not three.txt. Every
# path must match, so the line still gets the forward (and its RC) rather than a skip.
must git -C "$f" switch -q -c release/1.31.0 develop; echo two >"$f/two.txt"; must git -C "$f" add -A; commit "$f" "chore: the 1.31.0 line has the first file"
must git -C "$f" push -q origin release/1.31.0; must git -C "$f" switch -q develop
git -C "$f" switch -q -c split release/1.1.0; echo two >"$f/two.txt"; echo three >"$f/three.txt"; git -C "$f" add -A
commit "$f" "fix: touches two files"; SPLITSHA="$(git -C "$f" rev-parse HEAD)"; git -C "$f" switch -q develop
: >"$FAKE_GH_LOG"; expect_eq "a line that differs on one path is not present: forwarded" "$(ff forward 30 release/1.1.0 "$SPLITSHA" release/1.31.0)" "forward #30 to release/1.31.0: opened (clean)"
expect_eq "and it gets its PR" "$(grep -c -- '--base release/1.31.0 --head forward/pr-30-to-release-1.31.0' "$FAKE_GH_LOG")" "1"
# CodeRabbit round 1 (#1548): presence reads the paths NUL-separated and compares the mode as well as the blob.
# forward() leaves the repo on its forward branch, so each block starts from develop.
git -C "$f" switch -q develop
git -C "$f" switch -q -c accent release/1.1.0; printf 'caf\n' >"$f/caf\303\251.txt"; git -C "$f" add -A
commit "$f" "fix: a non-ASCII path"; ACCENTSHA="$(git -C "$f" rev-parse HEAD)"; git -C "$f" switch -q develop
git -C "$f" switch -q -c release/1.23.0 develop; printf 'caf\n' >"$f/caf\303\251.txt"; git -C "$f" add -A
commit "$f" "chore: the 1.23.0 line has the accented file"; git -C "$f" push -q origin release/1.23.0; git -C "$f" switch -q develop
git -C "$f" switch -q -c release/1.24.0 develop; git -C "$f" push -q origin release/1.24.0; git -C "$f" switch -q develop
: >"$FAKE_GH_LOG"; expect_eq "a non-ASCII path already on the line is present: no PR" "$(ff forward 40 release/1.1.0 "$ACCENTSHA" release/1.23.0)" "forward #40 to release/1.23.0: already on release/1.23.0, no PR and no RC"
expect_eq "and no PR is created for it" "$(grep -c 'pr create' "$FAKE_GH_LOG")" "0"
git -C "$f" switch -q develop
: >"$FAKE_GH_LOG"; expect_eq "a non-ASCII path missing from the line is not present: forwarded" "$(ff forward 40 release/1.1.0 "$ACCENTSHA" release/1.24.0)" "forward #40 to release/1.24.0: opened (clean)"
# A fix that only changes a file's executable bit: the blob is the same on both lines, only the mode differs.
git -C "$f" switch -q develop
echo "run" >"$f/run.sh"; git -C "$f" add -A; commit "$f" "chore: a script with no executable bit"; git -C "$f" push -q origin develop
git -C "$f" switch -q -c modefix develop; chmod +x "$f/run.sh"; git -C "$f" add -A; commit "$f" "fix: make the script executable"
MODESHA="$(git -C "$f" rev-parse HEAD)"; git -C "$f" switch -q develop
git -C "$f" switch -q -c release/1.21.0 modefix; git -C "$f" push -q origin release/1.21.0; git -C "$f" switch -q develop
git -C "$f" switch -q -c release/1.25.0 develop; git -C "$f" push -q origin release/1.25.0; git -C "$f" switch -q develop
: >"$FAKE_GH_LOG"; expect_eq "a mode-only fix already on the line (same blob, same mode) is present" "$(ff forward 41 release/1.1.0 "$MODESHA" release/1.21.0)" "forward #41 to release/1.21.0: already on release/1.21.0, no PR and no RC"
git -C "$f" switch -q develop
: >"$FAKE_GH_LOG"; expect_eq "a mode-only fix the line lacks (same blob, other mode) is not present: forwarded" "$(ff forward 41 release/1.1.0 "$MODESHA" release/1.25.0)" "forward #41 to release/1.25.0: opened (clean)"
git -C "$f" switch -q develop
# CodeRabbit (#1548): the presence lookup takes the entry named exactly as the fix names it (ls-tree
# matches patterns), and the release notes count only where they are forwarded.
git -C "$f" switch -q develop
echo x >"$f/a*b.txt"; git -C "$f" add -A; commit "$f" "fix: a path with a glob character"; GLOBSHA="$(git -C "$f" rev-parse HEAD)"
git -C "$f" reset -q --hard HEAD~1; git -C "$f" switch -q -c release/1.26.0 develop; echo x >"$f/axb.txt"; git -C "$f" add -A
commit "$f" "chore: the 1.26.0 line has a similar file"; git -C "$f" push -q origin release/1.26.0; git -C "$f" switch -q develop
: >"$FAKE_GH_LOG"; expect_eq "a similar name with the same blob is not the fix's path: forwarded" "$(ff forward 42 release/1.1.0 "$GLOBSHA" release/1.26.0)" "forward #42 to release/1.26.0: opened (clean)"
git -C "$f" switch -q develop
# A path that ls-tree would read as pathspec magic (":/x.txt" is the top-level x.txt) is not the target's entry of that name.
git -C "$f" switch -q develop; mkdir -p "$f/:"; echo x >"$f/:/x.txt"; git -C "$f" add -A; commit "$f" "fix: a file under a directory named colon"
COLONSHA="$(git -C "$f" rev-parse HEAD)"; git -C "$f" reset -q --hard HEAD~1
git -C "$f" switch -q -c release/1.30.0 develop; echo x >"$f/x.txt"; git -C "$f" add -A
commit "$f" "chore: the 1.30.0 line has x.txt at the top"; git -C "$f" push -q origin release/1.30.0; git -C "$f" switch -q develop
: >"$FAKE_GH_LOG"; expect_eq "a magic-looking name resolves to another entry: not present, forwarded" "$(ff forward 44 release/1.1.0 "$COLONSHA" release/1.30.0)" "forward #44 to release/1.30.0: opened (clean)"
git -C "$f" switch -q develop
# CodeRabbit round 2 (#1548): a fix that DELETES a literal ":/x.txt". The target that still has the file gets the
# deletion (the file is not a deletion already made); a target that lacks it already has the deletion.
must git -C "$f" switch -q -c colon develop; mkdir -p "$f/:"; echo x >"$f/:/x.txt"; must git -C "$f" add -A
commit "$f" "chore: a literal colon-named file"
must git -C "$f" switch -q -c colondel; rm -f "$f/:/x.txt"; must git -C "$f" add -A; commit "$f" "fix: delete the literal colon-named file"
DELSHA="$(git -C "$f" rev-parse HEAD)"
must git -C "$f" switch -q -c release/1.32.0 colon; must git -C "$f" push -q origin release/1.32.0
must git -C "$f" switch -q -c release/1.33.0 colondel; must git -C "$f" push -q origin release/1.33.0; must git -C "$f" switch -q develop
: >"$FAKE_GH_LOG"; expect_eq "a deletion of a literal path the target still has is forwarded" "$(ff forward 46 release/1.1.0 "$DELSHA" release/1.32.0)" "forward #46 to release/1.32.0: opened (clean)"
: >"$FAKE_GH_LOG"; expect_eq "a deletion the target already made is present" "$(ff forward 46 release/1.1.0 "$DELSHA" release/1.33.0)" "forward #46 to release/1.33.0: already on release/1.33.0, no PR and no RC"
git -C "$f" switch -q develop
# The fix changes code and the 1.27.0 notes. Its own line lacks the notes: not present. Another line that
# has the code and no 1.27.0 notes: present, since those notes are never forwarded there.
git -C "$f" switch -q -c notesfix release/1.1.0; mkdir -p "$f/fastlane/release-notes/v1.27.0"; echo code27 >"$f/code27.txt"
echo "Notes 1.27.0." >"$f/fastlane/release-notes/v1.27.0/en-US.txt"; git -C "$f" add -A; commit "$f" "fix: code and the 1.27.0 notes"
NOTESSHA="$(git -C "$f" rev-parse HEAD)"; git -C "$f" switch -q develop
git -C "$f" switch -q -c release/1.27.0 develop; echo code27 >"$f/code27.txt"; git -C "$f" add -A; commit "$f" "chore: the 1.27.0 line has the code, not the notes"
git -C "$f" push -q origin release/1.27.0; git -C "$f" switch -q develop
git -C "$f" switch -q -c release/1.29.0 develop; echo code27 >"$f/code27.txt"; git -C "$f" add -A; commit "$f" "chore: the 1.29.0 line has the code and no notes"
git -C "$f" push -q origin release/1.29.0; git -C "$f" switch -q develop
: >"$FAKE_GH_LOG"; expect_eq "the line's own version's notes are missing: forwarded, notes and all" "$(ff forward 43 release/1.1.0 "$NOTESSHA" release/1.27.0)" "forward #43 to release/1.27.0: opened (clean)"
git -C "$f" switch -q develop
: >"$FAKE_GH_LOG"; expect_eq "another version's notes are never forwarded: the code is there, so present" "$(ff forward 43 release/1.1.0 "$NOTESSHA" release/1.29.0)" "forward #43 to release/1.29.0: already on release/1.29.0, no PR and no RC"
git -C "$f" switch -q develop
# A forward closed as present: its head branch goes too, but only when the PR is this repository's own.
: >"$FAKE_GH_LOG"; FAKE_OPEN_PR=9 ff forward 7 release/1.1.0 "$FIXSHA" release/1.4.0 >/dev/null
expect_eq "a same-repository forward is closed with its branch deleted" "$(grep -c -- 'pr close --repo muviss/test 9 --delete-branch' "$FAKE_GH_LOG")" "1"
git -C "$f" switch -q develop
: >"$FAKE_GH_LOG"; FAKE_OPEN_PR=9 FAKE_CROSS=true ff forward 7 release/1.1.0 "$FIXSHA" release/1.4.0 >/dev/null
expect_eq "a fork's PR is closed but its branch is left alone" "$(grep -c -- 'pr close --repo muviss/test 9' "$FAKE_GH_LOG")$(grep -c -- '--delete-branch' "$FAKE_GH_LOG")" "10"
git -C "$f" switch -q develop
ff bogus >/dev/null 2>&1; expect_eq "an unknown command is refused" "$?" "2"

# #526/#527 (#529): a hand edit to the release notes exists only on the release
# branch, so its cherry-pick onto develop is an add/delete conflict. The notes are
# the fix, so the forward PR must carry them, not open empty.
: >"$FAKE_GH_LOG"
git -C "$f" switch -q -c release/1.5.0 develop; mkdir -p "$f/fastlane/release-notes/v1.5.0"
echo "Generated notes." >"$f/fastlane/release-notes/v1.5.0/en-US.txt"
git -C "$f" add -A; commit "$f" "chore(release): cut the 1.5.0 notes"
echo "Hand-written notes for 1.5.0." >"$f/fastlane/release-notes/v1.5.0/en-US.txt"
git -C "$f" add -A; commit "$f" "chore(release): hand-edit the 1.5.0 notes"
NOTESSHA="$(git -C "$f" rev-parse HEAD)"; git -C "$f" push -q origin release/1.5.0; git -C "$f" switch -q develop
expect_eq "a notes-only edit forwards to develop with its content" "$(ff forward 9 release/1.5.0 "$NOTESSHA" develop)" "forward #9 to develop: opened (clean)"
expect_eq "the notes file is on the forward branch" "$(git -C "$fo" show forward/pr-9-to-develop:fastlane/release-notes/v1.5.0/en-US.txt)" "Hand-written notes for 1.5.0."
expect_eq "its PR says the notes came with the fix" "$(grep -c 'release notes' "$FAKE_GH_LOG")" "1"
expect_eq "and no conflict is recorded" "$(git -C "$fo" log --format=%s -n 1 forward/pr-9-to-develop)" "chore(release): hand-edit the 1.5.0 notes"

# A notes edit that comes with a code conflict is still a person's job.
git -C "$f" switch -q -c release/1.6.0 develop
mkdir -p "$f/fastlane/release-notes/v1.6.0"; echo "Generated." >"$f/fastlane/release-notes/v1.6.0/en-US.txt"
git -C "$f" add -A; commit "$f" "chore(release): cut the 1.6.0 notes"
echo fix2 >"$f/fix.txt"; echo "Notes." >"$f/fastlane/release-notes/v1.6.0/en-US.txt"
git -C "$f" add -A; commit "$f" "fix: a code fix and its notes"
MIXSHA="$(git -C "$f" rev-parse HEAD)"; git -C "$f" push -q origin release/1.6.0; git -C "$f" switch -q develop
: >"$FAKE_GH_LOG"; expect_eq "a notes edit beside a code conflict still opens for a person" "$(ff forward 10 release/1.6.0 "$MIXSHA" release/1.3.0)" "forward #10 to release/1.3.0: opened (conflict)"
expect_eq "its PR says to keep the other version's notes out of the resolution" "$(grep -c 'leave them out too' "$FAKE_GH_LOG")" "1"
expect_eq "the conflicting branch carries only the marker commit" "$(git -C "$fo" log --format=%s -n 1 forward/pr-10-to-release-1.3.0)" "chore(release): forward #10 to release/1.3.0 needs a person"

# A notes file that both branches changed must not be overwritten by the release
# side. Since #575 another version's notes never reach a line, so the target keeps
# its own edit and nothing is left to forward.
git -C "$f" switch -q -c release/1.7.0 develop; mkdir -p "$f/fastlane/release-notes/v1.7.0"
echo "Generated." >"$f/fastlane/release-notes/v1.7.0/en-US.txt"; git -C "$f" add -A; commit "$f" "chore(release): cut the 1.7.0 notes"
echo "Hand edit." >"$f/fastlane/release-notes/v1.7.0/en-US.txt"; git -C "$f" add -A; commit "$f" "chore(release): hand-edit the 1.7.0 notes"
BOTHSHA="$(git -C "$f" rev-parse HEAD)"; git -C "$f" push -q origin release/1.7.0; git -C "$f" switch -q develop
git -C "$f" switch -q -c release/1.8.0 develop; mkdir -p "$f/fastlane/release-notes/v1.7.0"
echo "Their edit." >"$f/fastlane/release-notes/v1.7.0/en-US.txt"; git -C "$f" add -A; commit "$f" "chore(release): the 1.8.0 branch edits the same notes"
git -C "$f" push -q origin release/1.8.0; git -C "$f" switch -q develop
: >"$FAKE_GH_LOG"; expect_eq "notes both sides changed keep the target's edit" "$(ff forward 11 release/1.7.0 "$BOTHSHA" release/1.8.0 2>/dev/null)" "forward #11 to release/1.8.0: nothing left once the other version's release notes are skipped"
expect_eq "and the target's notes are untouched" "$(git -C "$fo" show release/1.8.0:fastlane/release-notes/v1.7.0/en-US.txt)" "Their edit."

# #575: release notes belong to their own version's line. A notes edit to
# vX.Y.Z forwards to develop and to release/X.Y.Z, and is left out of any other
# release line, so no stray vX.Y.Z/ directory lands there.
: >"$FAKE_GH_LOG"
git -C "$f" switch -q -c release/2.5.0 develop; mkdir -p "$f/fastlane/release-notes/v2.5.0"
echo "Generated." >"$f/fastlane/release-notes/v2.5.0/en-US.txt"; git -C "$f" add -A; commit "$f" "chore(release): cut the 2.5.0 notes"
echo "Hand-written." >"$f/fastlane/release-notes/v2.5.0/en-US.txt"; git -C "$f" add -A; commit "$f" "chore(release): hand-edit the 2.5.0 notes"
NOTES25="$(git -C "$f" rev-parse HEAD)"; git -C "$f" push -q origin release/2.5.0
git -C "$f" switch -q -c side25 develop; mkdir -p "$f/fastlane/release-notes/v2.5.0"
echo "Added locale." >"$f/fastlane/release-notes/v2.5.0/es-ES.txt"; git -C "$f" add -A; commit "$f" "chore(release): add a 2.5.0 locale"
ADDSHA="$(git -C "$f" rev-parse HEAD)"
git -C "$f" switch -q develop; git -C "$f" switch -q -c release/2.6.0 develop; git -C "$f" push -q origin release/2.6.0; git -C "$f" switch -q develop
out="$(ff forward 19 release/2.5.0 "$NOTES25" release/2.6.0 2>&1)"
expect_eq "an older version's notes skip a newer line" "$(grep -c 'skipped v2.5.0 notes for release/2.6.0' <<<"$out")" "1"
expect_eq "and the forward is not opened for them" "$(tail -n 1 <<<"$out")" "forward #19 to release/2.6.0: nothing left once the other version's release notes are skipped"
expect_eq "with no PR and no branch" "$(grep -c 'pr create' "$FAKE_GH_LOG")$(git -C "$fo" rev-parse --verify -q forward/pr-19-to-release-2.6.0 >/dev/null && echo pushed)" "0"
: >"$FAKE_GH_LOG"; out="$(ff forward 20 release/2.5.0 "$ADDSHA" release/2.6.0 2>&1)"
expect_eq "a notes file added cleanly is skipped too" "$(tail -n 1 <<<"$out")" "forward #20 to release/2.6.0: nothing left once the other version's release notes are skipped"
expect_eq "and still no PR" "$(grep -c 'pr create' "$FAKE_GH_LOG")" "0"

git -C "$f" switch -q -c side26 develop; mkdir -p "$f/fastlane/release-notes/v2.6.0"
echo "Own notes." >"$f/fastlane/release-notes/v2.6.0/en-US.txt"; git -C "$f" add -A; commit "$f" "chore(release): add the 2.6.0 notes"
OWNSHA="$(git -C "$f" rev-parse HEAD)"; git -C "$f" switch -q develop
: >"$FAKE_GH_LOG"; expect_eq "a version's own notes forward to its line" "$(ff forward 21 release/2.5.0 "$OWNSHA" release/2.6.0)" "forward #21 to release/2.6.0: opened (clean)"
expect_eq "the own notes file is on the forward branch" "$(git -C "$fo" show forward/pr-21-to-release-2.6.0:fastlane/release-notes/v2.6.0/en-US.txt)" "Own notes."
expect_eq "its PR says what was left out: nothing" "$(grep -c 'Left out' "$FAKE_GH_LOG")" "0"

git -C "$f" switch -q -c side25dev develop; mkdir -p "$f/fastlane/release-notes/v2.5.0"
echo "Dev locale." >"$f/fastlane/release-notes/v2.5.0/de-DE.txt"; git -C "$f" add -A; commit "$f" "chore(release): add a 2.5.0 locale on develop"
DEVSHA="$(git -C "$f" rev-parse HEAD)"; git -C "$f" switch -q develop
: >"$FAKE_GH_LOG"; expect_eq "a notes file forwards to develop, any version" "$(ff forward 22 release/2.5.0 "$DEVSHA" develop)" "forward #22 to develop: opened (clean)"
expect_eq "with its content" "$(git -C "$fo" show forward/pr-22-to-develop:fastlane/release-notes/v2.5.0/de-DE.txt)" "Dev locale."

# A rename of another version's notes lists both paths, so the target's copy of the
# old one is put back rather than deleted.
git -C "$f" switch -q release/2.6.0; mkdir -p "$f/fastlane/release-notes/v2.5.0"
echo "Target copy." >"$f/fastlane/release-notes/v2.5.0/fr-FR.txt"; git -C "$f" add -A; commit "$f" "chore(release): a 2.5.0 locale on the 2.6.0 line"
git -C "$f" push -q origin release/2.6.0
git -C "$f" switch -q -c side25mv release/2.6.0; git -C "$f" mv fastlane/release-notes/v2.5.0/fr-FR.txt fastlane/release-notes/v2.5.0/fr-CA.txt
commit "$f" "chore(release): rename a 2.5.0 locale"; MVSHA="$(git -C "$f" rev-parse HEAD)"; git -C "$f" switch -q develop
: >"$FAKE_GH_LOG"; out="$(ff forward 23 release/2.5.0 "$MVSHA" release/2.6.0 2>/dev/null)"
expect_eq "a renamed other-version note forwards nothing" "$out" "forward #23 to release/2.6.0: nothing left once the other version's release notes are skipped"
expect_eq "and the target keeps the old path" "$(git -C "$fo" show release/2.6.0:fastlane/release-notes/v2.5.0/fr-FR.txt)" "Target copy."

# The other way round: the target renamed the note and the source edits the old path.
# git carries the edit onto the renamed file, which the source commit never names.
BEFOREMV="$(git -C "$f" rev-parse release/2.6.0)"
git -C "$f" switch -q release/2.6.0; git -C "$f" mv fastlane/release-notes/v2.5.0/fr-FR.txt fastlane/release-notes/v2.5.0/fr-CA.txt
commit "$f" "chore(release): the 2.6.0 line renames a 2.5.0 locale"; git -C "$f" push -q origin release/2.6.0
git -C "$f" switch -q -c side25ed "$BEFOREMV"; echo "Source edit." >"$f/fastlane/release-notes/v2.5.0/fr-FR.txt"
git -C "$f" add -A; commit "$f" "chore(release): edit a 2.5.0 locale"; EDSHA="$(git -C "$f" rev-parse HEAD)"; git -C "$f" switch -q develop
: >"$FAKE_GH_LOG"; out="$(ff forward 24 release/2.5.0 "$EDSHA" release/2.6.0 2>/dev/null)"
expect_eq "an edit carried onto a note the target renamed forwards nothing" "$out" "forward #24 to release/2.6.0: nothing left once the other version's release notes are skipped"

# #718: the frozen changelog (docs/changelog/X.Y.Z.md, #711) is release-only like
# the notes, so a hand edit to it forwards to develop with its content, and another
# version's changelog is left out of a release line, as its notes are.
: >"$FAKE_GH_LOG"
git -C "$f" switch -q -c release/3.1.0 develop; mkdir -p "$f/docs/changelog"
echo "Generated changelog." >"$f/docs/changelog/3.1.0.md"; git -C "$f" add -A; commit "$f" "chore(release): cut the 3.1.0 changelog"
echo "Hand-written changelog for 3.1.0." >"$f/docs/changelog/3.1.0.md"; git -C "$f" add -A; commit "$f" "chore(release): hand-edit the 3.1.0 changelog"
CHLSHA="$(git -C "$f" rev-parse HEAD)"; git -C "$f" push -q origin release/3.1.0; git -C "$f" switch -q develop
expect_eq "a changelog-only hand edit forwards to develop" "$(ff forward 25 release/3.1.0 "$CHLSHA" develop)" "forward #25 to develop: opened (clean)"
expect_eq "the changelog is on the forward branch with its content" "$(git -C "$fo" show forward/pr-25-to-develop:docs/changelog/3.1.0.md)" "Hand-written changelog for 3.1.0."
expect_eq "its PR says the notes came with the fix" "$(grep -c 'release notes' "$FAKE_GH_LOG")" "1"

git -C "$f" switch -q -c release/3.2.0 develop; git -C "$f" push -q origin release/3.2.0; git -C "$f" switch -q develop
: >"$FAKE_GH_LOG"; out="$(ff forward 26 release/3.1.0 "$CHLSHA" release/3.2.0 2>/dev/null)"
expect_eq "another version's changelog forwards nothing to a newer line" "$out" "forward #26 to release/3.2.0: nothing left once the other version's release notes are skipped"
expect_eq "and no branch is pushed for it" "$(git -C "$fo" rev-parse --verify -q forward/pr-26-to-release-3.2.0 >/dev/null && echo pushed)" ""

# Review on #1558, round 17: a notes path git C-quotes in a line list (a double quote in the name) is still another
# version's note. The fix changes code too, so the forward opens, without that note.
git -C "$f" switch -q -c quoted25 develop; mkdir -p "$f/fastlane/release-notes/v2.5.0"
echo "Quoted locale." >"$f/fastlane/release-notes/v2.5.0/a\"b.txt"; echo quoted >"$f/quoted.txt"
git -C "$f" add -A; commit "$f" "fix: code and a 2.5.0 note with a quote in its name"; QSHA="$(git -C "$f" rev-parse HEAD)"
git -C "$f" switch -q develop
: >"$FAKE_GH_LOG"; out="$(ff forward 27 release/2.5.0 "$QSHA" release/2.6.0 2>&1)"
expect_eq "a quoted other-version note does not stop the code forward" "$(tail -n 1 <<<"$out")" "forward #27 to release/2.6.0: opened (clean)"
expect_eq "the quoted note is reported as skipped" "$(grep -c 'skipped v2.5.0 notes for release/2.6.0' <<<"$out")" "1"
expect_eq "the quoted note is not on the forward branch" "$(git -C "$fo" cat-file -e 'forward/pr-27-to-release-2.6.0:fastlane/release-notes/v2.5.0/a"b.txt' 2>/dev/null && echo kept)" ""
expect_eq "and the code is" "$(git -C "$fo" show forward/pr-27-to-release-2.6.0:quoted.txt)" "quoted"
git -C "$f" switch -q develop

# Review on #1558, round 20: a changelog stem that ends in a newline is read whole (a command substitution used to
# strip it). A stem of one LF is another version's changelog, and so is `2.6.0<LF>` on release/2.6.0 (its name is not
# 2.6.0.md): both are dropped, as forward-approve.sh and release_approval.rb expect.
LFN="docs/changelog/"$'\n'".md"; LFV="docs/changelog/2.6.0"$'\n'".md"
git -C "$f" switch -q -c lfstem develop; mkdir -p "$f/docs/changelog"
echo "Stem LF." >"$f/$LFN"; echo "Stem 2.6.0 LF." >"$f/$LFV"; echo lf >"$f/lfstem.txt"
git -C "$f" add -A; commit "$f" "fix: code and two changelogs whose stems end in a newline"; LSHA="$(git -C "$f" rev-parse HEAD)"
git -C "$f" switch -q develop
: >"$FAKE_GH_LOG"; out="$(ff forward 28 release/2.5.0 "$LSHA" release/2.6.0 2>&1)"
expect_eq "a code fix with newline-stem changelogs forwards" "$(tail -n 1 <<<"$out")" "forward #28 to release/2.6.0: opened (clean)"
expect_eq "the changelog whose stem is one LF is not on the forward branch" "$(git -C "$fo" cat-file -e "forward/pr-28-to-release-2.6.0:$LFN" 2>/dev/null && echo kept)" ""
expect_eq "nor the one whose stem is the line's version and an LF" "$(git -C "$fo" cat-file -e "forward/pr-28-to-release-2.6.0:$LFV" 2>/dev/null && echo kept)" ""
expect_eq "and the code is" "$(git -C "$fo" show forward/pr-28-to-release-2.6.0:lfstem.txt)" "lf"
# Review on #1558, round 27: the PR names each left-out stem exactly, its newline shown, never word-split into `v2.6.0`
# (the target's own version, which is kept) or dropped.
expect_eq "its PR names both newline stems, escaped" "$(grep -cF 'Left out: the notes of `v\n`, `v2.6.0\n`, which' "$FAKE_GH_LOG")" "1"
expect_eq "and never calls one of them v2.6.0" "$(grep -cF 'notes of v2.6.0' "$FAKE_GH_LOG")" "0"

# Review on #1558, round 22: putting another version's changelog back must not drop a file the fix keeps. The target has
# docs/changelog/2.4.0.md as a file; the fix makes that path a directory whose nested.md is not a note, and changes code.
# Restoring the target's file would remove nested.md, so the forward goes to a person instead of opening clean.
git -C "$f" switch -q release/2.6.0; mkdir -p "$f/docs/changelog" "$f/fastlane/release-notes/v2.4.0"
echo "Old changelog." >"$f/docs/changelog/2.4.0.md"; echo "Old note." >"$f/fastlane/release-notes/v2.4.0/x"
git -C "$f" add -A; commit "$f" "chore(release): a 2.4.0 changelog and note on the 2.6.0 line"; git -C "$f" push -q origin release/2.6.0
git -C "$f" switch -q -c nestfix release/2.6.0; git -C "$f" rm -q docs/changelog/2.4.0.md; mkdir -p "$f/docs/changelog/2.4.0.md"
echo nested >"$f/docs/changelog/2.4.0.md/nested.md"; echo nest >"$f/nest.txt"
git -C "$f" add -A; commit "$f" "fix: code, and a changelog path made a directory"; NSHA="$(git -C "$f" rev-parse HEAD)"
git -C "$f" switch -q develop
: >"$FAKE_GH_LOG"; out="$(ff forward 29 release/2.5.0 "$NSHA" release/2.6.0 2>&1)"
expect_eq "a note that would drop a kept file sends the forward to a person" "$(tail -n 1 <<<"$out")" "forward #29 to release/2.6.0: opened (conflict)"
expect_eq "it says which file the note would drop" "$(grep -c 'would drop docs/changelog/2.4.0.md/nested.md' <<<"$out")" "1"
expect_eq "the forward commit is the one a person resolves" "$(git -C "$fo" log -1 --format=%s forward/pr-29-to-release-2.6.0)" "chore(release): forward #29 to release/2.6.0 needs a person"
# Never an empty commit (#1575): the pick stays as it applied, the changelog not put back, so nested.md is kept.
expect_eq "and carries the pick as it applied, nested file kept" "$(git -C "$fo" diff --name-only release/2.6.0 forward/pr-29-to-release-2.6.0 | tr "\n" " ")" "docs/changelog/2.4.0.md docs/changelog/2.4.0.md/nested.md nest.txt "
expect_eq "the nested file has its content" "$(git -C "$fo" show forward/pr-29-to-release-2.6.0:docs/changelog/2.4.0.md/nested.md)" "nested"
expect_eq "and the forward is the pick on the target, one commit" "$(git -C "$fo" rev-list --count release/2.6.0..forward/pr-29-to-release-2.6.0)" "1"
expect_eq "its PR names the file in the way" "$(grep -c 'Release notes in the way' "$FAKE_GH_LOG")" "1"
expect_eq "and does not call the clean pick a conflict" "$(grep -c 'does not apply cleanly' "$FAKE_GH_LOG")" "0"
# Review on #1558, round 27: a note left out before the one in the way (2.3.5.md sorts before 2.4.0.md) does not stay
# left out on the branch a person resolves, so the PR names it and says to leave every other version's notes out again.
git -C "$f" switch -q -c nestfix2 release/2.6.0; git -C "$f" rm -q docs/changelog/2.4.0.md; mkdir -p "$f/docs/changelog/2.4.0.md"
echo nested >"$f/docs/changelog/2.4.0.md/nested.md"; echo "A 2.3.5 changelog." >"$f/docs/changelog/2.3.5.md"; echo nest2 >"$f/nest2.txt"
git -C "$f" add -A; commit "$f" "fix: code, a 2.3.5 changelog, and a changelog path made a directory"; N2SHA="$(git -C "$f" rev-parse HEAD)"
git -C "$f" switch -q develop
: >"$FAKE_GH_LOG"; out="$(ff forward 51 release/2.5.0 "$N2SHA" release/2.6.0 2>&1)"
expect_eq "a note left out before the one in the way still sends the forward to a person" "$(tail -n 1 <<<"$out")" "forward #51 to release/2.6.0: opened (conflict)"
expect_eq "its PR names the note left out before it, which the branch still carries" "$(grep -cF 'Still on `forward/pr-51-to-release-2.6.0`: the notes of v2.3.5, which' "$FAKE_GH_LOG")" "1"
expect_eq "and says to put it back to the target's state, not to remove it" "$(grep -c 'Put each back to' "$FAKE_GH_LOG")" "1"
expect_eq "and says to leave every other version's notes out by hand" "$(grep -cF "put every release note and changelog of a version other than \`2.6.0\` back to \`release/2.6.0\`'s state" "$FAKE_GH_LOG")" "1"
expect_eq "except the one in the way" "$(grep -cF 'except the one in the way, which you decide by hand' "$FAKE_GH_LOG")" "1"
# The reverse: the target has the note fastlane/release-notes/v2.3.0/en-US.txt and the fix puts a plain file at its
# directory, which is not a note. Putting the note back would drop that file, so this one goes to a person too.
git -C "$f" switch -q release/2.6.0; mkdir -p "$f/fastlane/release-notes/v2.3.0"; echo "Old 2.3.0." >"$f/fastlane/release-notes/v2.3.0/en-US.txt"
git -C "$f" add -A; commit "$f" "chore(release): a 2.3.0 note on the 2.6.0 line"; git -C "$f" push -q origin release/2.6.0
git -C "$f" switch -q -c dirfix release/2.6.0; git -C "$f" rm -q -r fastlane/release-notes/v2.3.0
echo "Now a file." >"$f/fastlane/release-notes/v2.3.0"; echo dirfix >"$f/dirfix.txt"
git -C "$f" add -A; commit "$f" "fix: code, and a notes directory made a file"; ASHA="$(git -C "$f" rev-parse HEAD)"
git -C "$f" switch -q develop
: >"$FAKE_GH_LOG"; out="$(ff forward 31 release/2.5.0 "$ASHA" release/2.6.0 2>&1)"
expect_eq "a note that would drop a file at its directory sends the forward to a person" "$(tail -n 1 <<<"$out")" "forward #31 to release/2.6.0: opened (conflict)"
expect_eq "it names that file" "$(grep -c 'would drop fastlane/release-notes/v2.3.0$' <<<"$out")" "1"
# When every path the restoration touches is another version's note, it stays automatic: the fix made the note x a
# directory of notes, and the forward keeps the target's file and drops the directory.
git -C "$f" switch -q -c notesdir release/2.6.0; git -C "$f" rm -q fastlane/release-notes/v2.4.0/x
mkdir -p "$f/fastlane/release-notes/v2.4.0/x"; echo "New note." >"$f/fastlane/release-notes/v2.4.0/x/en-US.txt"; echo nd >"$f/notesdir.txt"
git -C "$f" add -A; commit "$f" "fix: code, and a note made a directory of notes"; DSHA="$(git -C "$f" rev-parse HEAD)"
git -C "$f" switch -q develop
: >"$FAKE_GH_LOG"; out="$(ff forward 30 release/2.5.0 "$DSHA" release/2.6.0 2>/dev/null)"
expect_eq "a note made a directory of notes still forwards clean" "$out" "forward #30 to release/2.6.0: opened (clean)"
expect_eq "with the target's note file" "$(git -C "$fo" show forward/pr-30-to-release-2.6.0:fastlane/release-notes/v2.4.0/x)" "Old note."
expect_eq "and the code" "$(git -C "$fo" show forward/pr-30-to-release-2.6.0:notesdir.txt)" "nd"
# Review on #1558, round 23: the target has a DIRECTORY at another version's changelog path, and the fix deletes the
# file in it (not a note) and puts a changelog file there. The note file goes and the deletion stays: a recursive
# checkout of the target's directory used to bring nested.md back.
CD='docs/changelog/2.4.1.md'
git -C "$f" switch -q release/2.6.0; mkdir -p "$f/$CD"; echo "Kept?" >"$f/$CD/nested.md"
git -C "$f" add -A; commit "$f" "chore: a directory at a changelog path on the 2.6.0 line"; git -C "$f" push -q origin release/2.6.0
git -C "$f" switch -q -c cdfix release/2.6.0; git -C "$f" rm -q -r "$CD"; echo "A 2.4.1 changelog." >"$f/$CD"; echo cd >"$f/cdfix.txt"
git -C "$f" add -A; commit "$f" "fix: code, delete a file, and a changelog where its directory was"; CDSHA="$(git -C "$f" rev-parse HEAD)"
git -C "$f" switch -q develop
: >"$FAKE_GH_LOG"; out="$(ff forward 32 release/2.5.0 "$CDSHA" release/2.6.0 2>/dev/null)"
expect_eq "a changelog over a target directory forwards clean" "$out" "forward #32 to release/2.6.0: opened (clean)"
expect_eq "the fix's deletion is kept" "$(git -C "$fo" cat-file -e "forward/pr-32-to-release-2.6.0:$CD/nested.md" 2>/dev/null && echo restored)" ""
expect_eq "the other version's changelog is left out" "$(git -C "$fo" cat-file -t "forward/pr-32-to-release-2.6.0:$CD" 2>/dev/null)" ""
expect_eq "and the code is there" "$(git -C "$fo" show forward/pr-32-to-release-2.6.0:cdfix.txt)" "cd"
# The same over a notes directory: its files are all other versions' notes, so each comes back, as before.
ND='fastlane/release-notes/v2.2.0/d'
PRE_ND="$(git -C "$f" rev-parse release/2.6.0)"
git -C "$f" switch -q release/2.6.0; mkdir -p "$f/$ND"; echo "Target 2.2.0." >"$f/$ND/en-US.txt"
git -C "$f" add -A; commit "$f" "chore: a 2.2.0 notes directory on the 2.6.0 line"; git -C "$f" push -q origin release/2.6.0
# `git rm -r` removes the emptied v2.2.0/ too, so it is made again before the file goes in (without it the fix only
# deleted the directory, and the restore over a file was never exercised; found in round 24).
git -C "$f" switch -q -c ndfix release/2.6.0; git -C "$f" rm -q -r "$ND"; mkdir -p "$f/${ND%/*}"; echo "Now a file." >"$f/$ND"; echo ndf >"$f/ndfix.txt"
git -C "$f" add -A; commit "$f" "fix: code, and a notes directory made a note file"; NDSHA="$(git -C "$f" rev-parse HEAD)"
git -C "$f" switch -q develop
: >"$FAKE_GH_LOG"; out="$(ff forward 33 release/2.5.0 "$NDSHA" release/2.6.0 2>/dev/null)"
expect_eq "a note file over a notes directory forwards clean" "$out" "forward #33 to release/2.6.0: opened (clean)"
expect_eq "with the target's notes put back" "$(git -C "$fo" show "forward/pr-33-to-release-2.6.0:$ND/en-US.txt")" "Target 2.2.0."
expect_eq "and the code" "$(git -C "$fo" show forward/pr-33-to-release-2.6.0:ndfix.txt)" "ndf"
# Review on #1558, round 25: a gitlink (mode 160000) at another version's changelog path is an entry like a file. Its
# commit is not in the repository, so `cat-file` read it as no entry: the collision check was skipped, and a gitlink the
# fix changed was dropped where forward-approve.sh's take_from puts it back. First, the fix makes the gitlink a
# directory whose nested.md is not a note: the forward goes to a person, as for a file.
GLA='docs/changelog/2.4.2.md'; GLB='docs/changelog/2.4.3.md'; GLSHA="$(printf '%040d' 1)"; GLSHA2="$(printf '%040d' 2)"
git -C "$f" switch -q release/2.6.0
git -C "$f" update-index --add --cacheinfo "160000,$GLSHA,$GLA"; git -C "$f" update-index --add --cacheinfo "160000,$GLSHA,$GLB"
commit "$f" "chore: gitlinks at two changelog paths on the 2.6.0 line"; git -C "$f" push -q origin release/2.6.0
git -C "$f" switch -q -c glfix release/2.6.0; git -C "$f" rm -q --cached "$GLA"; rm -rf "${f:?}/$GLA"; mkdir -p "$f/$GLA"
echo nested >"$f/$GLA/nested.md"; echo gl >"$f/glfix.txt"
git -C "$f" add -- "$GLA/nested.md" glfix.txt; commit "$f" "fix: code, and a gitlink changelog path made a directory"; GLFSHA="$(git -C "$f" rev-parse HEAD)"
git -C "$f" switch -q -f develop
: >"$FAKE_GH_LOG"; out="$(ff forward 47 release/2.5.0 "$GLFSHA" release/2.6.0 2>&1)"
expect_eq "a gitlink note that would drop a kept file sends the forward to a person" "$(tail -n 1 <<<"$out")" "forward #47 to release/2.6.0: opened (conflict)"
expect_eq "it names the file the gitlink would drop" "$(grep -c "would drop $GLA/nested.md" <<<"$out")" "1"
expect_eq "and the held forward takes needs-owner too" "$(grep -c -- '--label needs-owner' "$FAKE_GH_LOG")" "1"
# Second, the fix points the other gitlink at another commit and changes code: the gitlink is put back as the target
# has it, and the forward opens clean.
git -C "$f" switch -q -c glmove release/2.6.0; git -C "$f" update-index --cacheinfo "160000,$GLSHA2,$GLB"; echo glm >"$f/glmove.txt"
git -C "$f" add -- glmove.txt; commit "$f" "fix: code, and a gitlink changelog moved"; GLMSHA="$(git -C "$f" rev-parse HEAD)"
git -C "$f" switch -q -f develop
: >"$FAKE_GH_LOG"; out="$(ff forward 48 release/2.5.0 "$GLMSHA" release/2.6.0 2>/dev/null)"
expect_eq "a code fix that moved another version's gitlink forwards clean" "$out" "forward #48 to release/2.6.0: opened (clean)"
expect_eq "with the target's gitlink kept" "$(git -C "$fo" ls-tree forward/pr-48-to-release-2.6.0 -- "$GLB")" "160000 commit $GLSHA	$GLB"
expect_eq "and the code" "$(git -C "$fo" show forward/pr-48-to-release-2.6.0:glmove.txt)" "glm"
# Review on #1558, round 26: leaving out a gitlink the fix adds at another version's note path must not touch
# .gitmodules. `git rm` of a gitlink also drops its .gitmodules section, so the forward lost the section the fix added,
# where forward-approve.sh's take_from keeps it, and the verifier held the forward. First where the target has nothing
# at the path, then where it has a notes directory there.
GMA='docs/changelog/2.4.5.md'; GMB='fastlane/release-notes/v2.2.1/g'
git -C "$f" switch -q -f release/2.6.0; mkdir -p "$f/$GMB"; echo "Target 2.2.1." >"$f/$GMB/en-US.txt"
git -C "$f" add -- "$GMB/en-US.txt"; commit "$f" "chore: a 2.2.1 notes directory on the 2.6.0 line"; git -C "$f" push -q origin release/2.6.0
gm_fix() { # BRANCH PATH FILE MESSAGE
  git -C "$f" switch -q -f -c "$1" release/2.6.0
  if git -C "$f" cat-file -e "release/2.6.0:$2" 2>/dev/null; then git -C "$f" rm -q -r -- "$2"; fi
  git -C "$f" update-index --add --cacheinfo "160000,$GLSHA,$2"
  printf '[submodule "keep"]\n\tpath = %s\n\turl = https://example.invalid/keep\n' "$2" >"$f/.gitmodules"
  echo "$1" >"$f/$3"; git -C "$f" add -- .gitmodules "$3"; commit "$f" "$4"; git -C "$f" rev-parse HEAD
}
GMASHA="$(gm_fix gmadd "$GMA" gmadd.txt "fix: code, a submodule, and a gitlink at a changelog path")"
GMBSHA="$(gm_fix gmdir "$GMB" gmdir.txt "fix: code, a submodule, and a gitlink over a notes directory")"
git -C "$f" switch -q -f develop
: >"$FAKE_GH_LOG"; out="$(ff forward 49 release/2.5.0 "$GMASHA" release/2.6.0 2>/dev/null)"
expect_eq "a gitlink left out where the target has none forwards clean" "$out" "forward #49 to release/2.6.0: opened (clean)"
expect_eq "without the gitlink" "$(git -C "$fo" ls-tree forward/pr-49-to-release-2.6.0 -- "$GMA")" ""
expect_eq "with the fix's .gitmodules as it wrote it" "$(git -C "$fo" rev-parse forward/pr-49-to-release-2.6.0:.gitmodules)" "$(git -C "$f" rev-parse "$GMASHA:.gitmodules")"
expect_eq "and the code" "$(git -C "$fo" show forward/pr-49-to-release-2.6.0:gmadd.txt)" "gmadd"
: >"$FAKE_GH_LOG"; out="$(ff forward 50 release/2.5.0 "$GMBSHA" release/2.6.0 2>/dev/null)"
expect_eq "a gitlink over a notes directory forwards clean" "$out" "forward #50 to release/2.6.0: opened (clean)"
expect_eq "with the target's notes put back" "$(git -C "$fo" show "forward/pr-50-to-release-2.6.0:$GMB/en-US.txt")" "Target 2.2.1."
expect_eq "and the fix's .gitmodules kept" "$(git -C "$fo" rev-parse forward/pr-50-to-release-2.6.0:.gitmodules)" "$(git -C "$f" rev-parse "$GMBSHA:.gitmodules")"
expect_eq "and the code" "$(git -C "$fo" show forward/pr-50-to-release-2.6.0:gmdir.txt)" "gmdir"
# Review on #1558, round 29: the fix makes another version's gitlink a regular note, and the target deleted that path.
# The conflict's stage 1 is the gitlink and stage 3 the file; leaving the note out removed the index entries but left
# the file in the work tree, untracked, so the next pick in the same work tree failed on it and read as "already there".
GLC='docs/changelog/2.4.7.md'
git -C "$f" switch -q -f release/2.6.0; git -C "$f" update-index --add --cacheinfo "160000,$GLSHA,$GLC"
commit "$f" "chore: a gitlink at a changelog path on the 2.6.0 line"; GLCBASE="$(git -C "$f" rev-parse HEAD)"
git -C "$f" switch -q -c glreg "$GLCBASE"; git -C "$f" rm -q --cached "$GLC"; rm -rf "${f:?}/$GLC"
echo "Now a note." >"$f/$GLC"; echo glr >"$f/glreg.txt"
git -C "$f" add -- "$GLC" glreg.txt; commit "$f" "fix: code, and a gitlink changelog made a note"; GLRSHA="$(git -C "$f" rev-parse HEAD)"
git -C "$f" switch -q -f release/2.6.0; git -C "$f" rm -q --cached "$GLC"; rm -rf "${f:?}/$GLC"
commit "$f" "chore: the 2.6.0 line drops that gitlink"; git -C "$f" push -q origin release/2.6.0
git -C "$f" switch -q -f develop
: >"$FAKE_GH_LOG"; out="$(ff forward 81 release/2.5.0 "$GLRSHA" release/2.6.0 2>/dev/null)"
expect_eq "a gitlink made a note where the target has none forwards clean" "$out" "forward #81 to release/2.6.0: opened (clean)"
expect_eq "without the note" "$(git -C "$fo" ls-tree forward/pr-81-to-release-2.6.0 -- "$GLC")" ""
expect_eq "and the code" "$(git -C "$fo" show forward/pr-81-to-release-2.6.0:glreg.txt)" "glr"
expect_eq "the note is not left behind in the work tree" "$( [ -e "$f/$GLC" ] && echo left)" ""
: >"$FAKE_GH_LOG"; out="$(ff forward 82 release/2.5.0 "$GLRSHA" release/2.6.0 2>/dev/null)"
expect_eq "so the next pick in the same work tree forwards it too" "$out" "forward #82 to release/2.6.0: opened (clean)"
# Review on #1558, round 30: the fix replaces another version's gitlink with a directory of that version's notes, and the
# target keeps the gitlink. Restoring the gitlink with `git checkout` dropped the index entries under it but left the picked
# note/child.md on disk, untracked, so the next target that keeps the gitlink failed its pick on it and the run reported
# the fix as already there. Both forwards run in the same work tree.
GLD='fastlane/release-notes/v2.2.3/note'
git -C "$f" switch -q -f release/2.6.0; git -C "$f" update-index --add --cacheinfo "160000,$GLSHA,$GLD"
commit "$f" "chore: a gitlink at a notes path on the 2.6.0 line"; git -C "$f" push -q origin release/2.6.0
git -C "$f" switch -q -c release/2.7.0 release/2.6.0; git -C "$f" push -q origin release/2.7.0
git -C "$f" switch -q -c gldir release/2.6.0; git -C "$f" rm -q --cached "$GLD"; rm -rf "${f:?}/$GLD"; mkdir -p "$f/$GLD"
echo "A 2.2.3 note." >"$f/$GLD/child.md"; echo gld >"$f/gldir.txt"
git -C "$f" add -- "$GLD/child.md" gldir.txt; commit "$f" "fix: code, and a 2.2.3 gitlink made a notes directory"; GLDSHA="$(git -C "$f" rev-parse HEAD)"
git -C "$f" switch -q -f develop
: >"$FAKE_GH_LOG"; out="$(ff forward 83 release/2.5.0 "$GLDSHA" release/2.6.0 2>/dev/null)"
expect_eq "a gitlink made a notes directory forwards clean where the target keeps the gitlink" "$out" "forward #83 to release/2.6.0: opened (clean)"
expect_eq "with the target's gitlink put back" "$(git -C "$fo" ls-tree forward/pr-83-to-release-2.6.0 -- "$GLD")" "160000 commit $GLSHA	$GLD"
expect_eq "the picked note is not left behind in the work tree" "$( [ -e "$f/$GLD/child.md" ] && echo left)" ""
: >"$FAKE_GH_LOG"; out="$(ff forward 83 release/2.5.0 "$GLDSHA" release/2.7.0 2>/dev/null)"
expect_eq "so the next target that keeps the gitlink gets the fix too" "$out" "forward #83 to release/2.7.0: opened (clean)"
expect_eq "with its code" "$(git -C "$fo" show forward/pr-83-to-release-2.7.0:gldir.txt 2>/dev/null)" "gld"
# Review on #1558, round 23: a git command that fails while the notes are left out is no collision. The forward stops
# before any push, and opens no PR that says the notes are in the way.
git -C "$f" switch -q -c gitfail release/2.6.0; echo "Changed 2.2.0." >"$f/$ND/en-US.txt"; echo gf >"$f/gitfail.txt"
git -C "$f" add -A; commit "$f" "fix: code and a 2.2.0 note"; GFSHA="$(git -C "$f" rev-parse HEAD)"; git -C "$f" switch -q develop
gfshim="$(mktemp -d)"
cat >"$gfshim/git" <<SHIM
#!/bin/bash
[[ " \$* " == *" checkout -q origin/"* ]] && exit 1
exec "$(command -v git)" "\$@"
SHIM
chmod +x "$gfshim/git"
: >"$FAKE_GH_LOG"; out="$(cd "$f" && PATH="$gfshim:$ffbin:$PATH" "$f/scripts/release/forward-fix.sh" forward 34 release/2.5.0 "$GFSHA" release/2.6.0 2>&1)"; rc=$?
expect_eq "a git error while leaving out notes fails the forward" "$rc" "1"
expect_eq "and says so" "$(grep -c 'a git command failed while leaving out' <<<"$out")" "1"
expect_eq "nothing is pushed for it" "$(git -C "$fo" rev-parse --verify -q forward/pr-34-to-release-2.6.0 >/dev/null && echo pushed)" ""
expect_eq "and no PR is opened" "$(grep -c 'pr create' "$FAKE_GH_LOG")" "0"
git -C "$f" cherry-pick --abort >/dev/null 2>&1 || true; git -C "$f" reset -q --hard; git -C "$f" switch -q develop
# The same on a pick that conflicts on that note (both sides add it): the error stops the forward there too, before the
# conflict PR is opened.
git -C "$f" switch -q -c gitfail2 "$PRE_ND"; mkdir -p "$f/$ND"; echo "Fix 2.2.0." >"$f/$ND/en-US.txt"; echo gf2 >"$f/gitfail2.txt"
git -C "$f" add -A; commit "$f" "fix: code and a new 2.2.0 note"; GF2SHA="$(git -C "$f" rev-parse HEAD)"; git -C "$f" switch -q develop
: >"$FAKE_GH_LOG"; out="$(cd "$f" && PATH="$gfshim:$ffbin:$PATH" "$f/scripts/release/forward-fix.sh" forward 35 release/2.5.0 "$GF2SHA" release/2.6.0 2>&1)"; rc=$?
expect_eq "a git error on a conflicted pick fails the forward" "$rc" "1"
expect_eq "and says so" "$(grep -c 'a git command failed while leaving out' <<<"$out")" "1"
expect_eq "nothing is pushed for the conflicted pick" "$(git -C "$fo" rev-parse --verify -q forward/pr-35-to-release-2.6.0 >/dev/null && echo pushed)" ""
expect_eq "and no conflict PR is opened" "$(grep -c 'pr create' "$FAKE_GH_LOG")" "0"
rm -rf "$gfshim"; git -C "$f" cherry-pick --abort >/dev/null 2>&1 || true; git -C "$f" reset -q --hard; git -C "$f" switch -q develop
# Review on #1558, round 24: a lookup that fails with no records is a git error, never "nothing there". Each shim fails
# one NUL-separated read and prints nothing; before the fix each of these forwards opened clean with a change missing.
# ff_failing SHIM_BODY PR SHA: forward-fix.sh with a git that runs SHIM_BODY first. Sets out and rc.
ff_failing() {
  local shim
  shim="$(mktemp -d)"
  printf '#!/bin/bash\n%s\nexec "%s" "$@"\n' "$1" "$(command -v git)" >"$shim/git"; chmod +x "$shim/git"
  : >"$FAKE_GH_LOG"; out="$(cd "$f" && PATH="$shim:$ffbin:$PATH" "$f/scripts/release/forward-fix.sh" forward "$2" release/2.5.0 "$3" release/2.6.0 2>&1)"; rc=$?
  rm -rf "$shim"; git -C "$f" cherry-pick --abort >/dev/null 2>&1 || true; git -C "$f" reset -q --hard; git -C "$f" switch -q develop
}
FAIL_LS_FILES='[[ " $* " == *" ls-files -z "* ]] && exit 1'
FAIL_EXACT_LS_FILES='[[ " $* " == *" ls-files -z "* && "${*: -1}" != */ ]] && exit 1'
FAIL_NOTES_LS_TREE='[[ " $* " == *" ls-tree -r -z --name-only origin/"* ]] && exit 1'
ff_failing "$FAIL_LS_FILES" 36 "$NSHA"
expect_eq "a failed read of what lies under a note fails the forward" "$rc" "1"
expect_eq "and says a git command failed" "$(grep -c 'a git command failed while leaving out' <<<"$out")" "1"
expect_eq "nothing is pushed for it" "$(git -C "$fo" rev-parse --verify -q forward/pr-36-to-release-2.6.0 >/dev/null && echo pushed)" ""
expect_eq "and no collision PR is opened" "$(grep -c 'pr create' "$FAKE_GH_LOG")" "0"
ff_failing "$FAIL_EXACT_LS_FILES" 37 "$ASHA"
expect_eq "a failed read of a note's parent directory fails the forward" "$rc" "1"
expect_eq "nothing is pushed for that one" "$(git -C "$fo" rev-parse --verify -q forward/pr-37-to-release-2.6.0 >/dev/null && echo pushed)" ""
expect_eq "and no PR is opened for it" "$(grep -c 'pr create' "$FAKE_GH_LOG")" "0"
ff_failing "$FAIL_NOTES_LS_TREE" 38 "$NDSHA"
expect_eq "a failed listing of the target's notes directory fails the forward" "$rc" "1"
expect_eq "and says a git command failed" "$(grep -c 'a git command failed while leaving out' <<<"$out")" "1"
expect_eq "nothing is pushed without the target's notes" "$(git -C "$fo" rev-parse --verify -q forward/pr-38-to-release-2.6.0 >/dev/null && echo pushed)" ""
expect_eq "and no PR is opened without them" "$(grep -c 'pr create' "$FAKE_GH_LOG")" "0"
# Wave B of the forward tooling (#1694, #1695, #1696, #1697, #1628, #1629). Each case has its own repository.
# #1694: the merge attribute is the target's (git merged with it), not the fix's post-pick one. The target's ADR is
# merge=binary, so git keeps its bytes; the fix removes the attribute and edits the ADR. The forward must keep the
# target's bytes, not a union of both (a union would also carry the fix's line).
bt="$(new_repo)"; mkdir -p "$bt/scripts/release" "$bt/docs/adr"; cp "$SCRIPTS/forward-fix.sh" "$bt/scripts/release/"
printf 'docs/adr/0040.md merge=binary\n' >"$bt/.gitattributes"; printf '<<<<<<< head\nbase\n' >"$bt/docs/adr/0040.md"
git -C "$bt" add -A; commit "$bt" "chore: init"
bto="$(mktemp -d)"; git -C "$bto" init -q --bare -b develop; git -C "$bt" remote add origin "$bto"; git -C "$bt" push -q origin develop
git -C "$bt" switch -q -c hotfix/1.0.2 develop; git -C "$bt" rm -q .gitattributes; printf '<<<<<<< head\nfix\n' >"$bt/docs/adr/0040.md"
git -C "$bt" add -A; commit "$bt" "fix: the ADR and its merge attribute"; BT_FIX="$(git -C "$bt" rev-parse HEAD)"
git -C "$bt" switch -q develop; printf '<<<<<<< head\ntarget\n' >"$bt/docs/adr/0040.md"
git -C "$bt" add -A; commit "$bt" "docs: the target's amendment"; git -C "$bt" push -q origin develop
btf() { (cd "$bt" && PATH="$ffbin:$PATH" "$bt/scripts/release/forward-fix.sh" "$@"); }
: >"$FAKE_GH_LOG"; btf forward 40 hotfix/1.0.2 "$BT_FIX" develop >/dev/null 2>&1
expect_eq "a path git merged as binary (the target's attribute) keeps the target's bytes, not a union" \
  "$(git -C "$bto" show forward/pr-40-to-develop:docs/adr/0040.md 2>/dev/null)" "$(printf '<<<<<<< head\ntarget')"
expect_eq "and the fix's line is not in it" "$(git -C "$bto" show forward/pr-40-to-develop:docs/adr/0040.md 2>/dev/null | grep -c '^fix$')" "0"
# #1695: the ADR union equals the target's version, so the pick has nothing to commit: no PR, and the owner is asked.
eu="$(new_repo)"; mkdir -p "$eu/scripts/release" "$eu/docs/adr"; cp "$SCRIPTS/forward-fix.sh" "$eu/scripts/release/"
printf 'A\nB\nC\n' >"$eu/docs/adr/0041.md"; git -C "$eu" add -A; commit "$eu" "chore: init"
euo="$(mktemp -d)"; git -C "$euo" init -q --bare -b develop; git -C "$eu" remote add origin "$euo"; git -C "$eu" push -q origin develop
git -C "$eu" switch -q -c hotfix/1.0.3 develop; printf 'A\nC\n' >"$eu/docs/adr/0041.md"; git -C "$eu" add -A; commit "$eu" "fix: drop line B"
EU_FIX="$(git -C "$eu" rev-parse HEAD)"
git -C "$eu" switch -q develop; printf 'A\nX\nC\n' >"$eu/docs/adr/0041.md"; git -C "$eu" add -A; commit "$eu" "docs: replace B with X"; git -C "$eu" push -q origin develop
: >"$FAKE_GH_LOG"; eu_out="$(cd "$eu" && PATH="$ffbin:$PATH" "$eu/scripts/release/forward-fix.sh" forward 41 hotfix/1.0.3 "$EU_FIX" develop 2>&1)"; eu_rc=$?
expect_eq "an ADR union equal to the target ends with an owner issue, not a silent failure" "$eu_rc" "0"
expect_eq "and the run says no PR was opened and an issue asks the owner" "$(grep -c 'no PR, an issue asks the owner' <<<"$eu_out")" "1"
expect_eq "no PR is opened for it" "$(grep -c 'pr create' "$FAKE_GH_LOG")" "0"
expect_eq "an owner issue is filed for it" "$(grep -c 'issue create' "$FAKE_GH_LOG")" "1"
expect_eq "nothing is pushed for it" "$(git -C "$euo" rev-parse --verify -q forward/pr-41-to-develop >/dev/null && echo pushed)" ""
# #1696: an applied-empty pick (the target has the change and a later edit) is skipped even with an untracked file.
ae="$(new_repo)"; mkdir -p "$ae/scripts/release"; cp "$SCRIPTS/forward-fix.sh" "$ae/scripts/release/"
printf 'a\nx\n' >"$ae/a.txt"; git -C "$ae" add -A; commit "$ae" "chore: init"
aeo="$(mktemp -d)"; git -C "$aeo" init -q --bare -b develop; git -C "$ae" remote add origin "$aeo"; git -C "$ae" push -q origin develop
git -C "$ae" switch -q -c hotfix/1.0.4 develop; printf 'fixed\nx\n' >"$ae/a.txt"; git -C "$ae" add -A; commit "$ae" "fix: a"; AE_FIX="$(git -C "$ae" rev-parse HEAD)"
git -C "$ae" switch -q develop; printf 'fixed\nx\nlater\n' >"$ae/a.txt"; git -C "$ae" add -A; commit "$ae" "feat: later"; git -C "$ae" push -q origin develop
printf 'unrelated\n' >"$ae/untracked.txt"
: >"$FAKE_GH_LOG"; ae_out="$(cd "$ae" && PATH="$ffbin:$PATH" "$ae/scripts/release/forward-fix.sh" forward 42 hotfix/1.0.4 "$AE_FIX" develop 2>&1)"; ae_rc=$?
expect_eq "an applied-empty pick with an untracked file is skipped, not refused" "$(tail -n 1 <<<"$ae_out")" "forward #42 to develop: already there, skipped"
expect_eq "and it exits 0" "$ae_rc" "0"
# #1697: the marker commit message percent-encodes a path, so no bracketed CI directive is in it. The PR body keeps it.
cm="$(new_repo)"; mkdir -p "$cm/scripts/release"; cp "$SCRIPTS/forward-fix.sh" "$cm/scripts/release/"
printf 'one\n' >"$cm/[skip ci].md"; git -C "$cm" add -A; commit "$cm" "chore: init"
cmo="$(mktemp -d)"; git -C "$cmo" init -q --bare -b develop; git -C "$cm" remote add origin "$cmo"; git -C "$cm" push -q origin develop
git -C "$cm" switch -q -c hotfix/1.0.5 develop; printf 'fix\n' >"$cm/[skip ci].md"; git -C "$cm" add -A; commit "$cm" "fix: a"; CM_FIX="$(git -C "$cm" rev-parse HEAD)"
git -C "$cm" switch -q develop; printf 'target\n' >"$cm/[skip ci].md"; git -C "$cm" add -A; commit "$cm" "feat: target"; git -C "$cm" push -q origin develop
: >"$FAKE_GH_LOG"; (cd "$cm" && PATH="$ffbin:$PATH" "$cm/scripts/release/forward-fix.sh" forward 43 hotfix/1.0.5 "$CM_FIX" develop >/dev/null 2>&1)
expect_eq "the marker commit message has no bracketed CI directive" "$(git -C "$cmo" log -1 --format=%B forward/pr-43-to-develop | grep -c '\[skip ci\]')" "0"
expect_eq "and names the path percent-encoded" "$(git -C "$cmo" log -1 --format=%B forward/pr-43-to-develop | grep -c '%5Bskip%20ci%5D.md')" "1"
expect_eq "the PR body keeps the literal path" "$(grep -q -F '[skip ci].md' "$FAKE_GH_LOG" && echo yes)" "yes"
# #1629: a failed diff of the fix's paths is a git error (status 1), not "no notes": nothing is pushed.
FAIL_DIFF_NOTES='[[ " $* " == *" diff -z --no-renames --name-only "* ]] && exit 1'
ff_failing "$FAIL_DIFF_NOTES" 44 "$NSHA"
expect_eq "a failed diff while leaving out notes fails the forward" "$rc" "1"
expect_eq "and says a git command failed" "$(grep -c 'a git command failed while leaving out' <<<"$out")" "1"
expect_eq "nothing is pushed for it" "$(git -C "$fo" rev-parse --verify -q forward/pr-44-to-release-2.6.0 >/dev/null && echo pushed)" ""
expect_eq "and no PR is opened" "$(grep -c 'pr create' "$FAKE_GH_LOG")" "0"
# #1628: a DU conflict on a quoted (double quote in the name) notes path is read NUL-separated, so it is settled.
qd="$(new_repo)"; mkdir -p "$qd/scripts/release" "$qd/fastlane/release-notes/v1.0.0"; cp "$SCRIPTS/forward-fix.sh" "$qd/scripts/release/"
printf 'x\n' >"$qd/code.txt"; printf 'old\n' >"$qd/fastlane/release-notes/v1.0.0/a\"b.txt"; git -C "$qd" add -A; commit "$qd" "chore: init"
qdo="$(mktemp -d)"; git -C "$qdo" init -q --bare -b develop; git -C "$qd" remote add origin "$qdo"; git -C "$qd" push -q origin develop
git -C "$qd" switch -q -c hotfix/1.0.6 develop; printf 'new\n' >"$qd/fastlane/release-notes/v1.0.0/a\"b.txt"; printf 'code\n' >"$qd/code.txt"
git -C "$qd" add -A; commit "$qd" "fix: code and a quoted note"; QD_FIX="$(git -C "$qd" rev-parse HEAD)"
git -C "$qd" switch -q develop; git -C "$qd" rm -q "fastlane/release-notes/v1.0.0/a\"b.txt"; commit "$qd" "chore: develop drops the note"; git -C "$qd" push -q origin develop
: >"$FAKE_GH_LOG"; qd_out="$(cd "$qd" && PATH="$ffbin:$PATH" "$qd/scripts/release/forward-fix.sh" forward 45 hotfix/1.0.6 "$QD_FIX" develop 2>&1)"
expect_eq "a quoted notes path in a DU conflict is settled and the forward opens clean" "$(tail -n 1 <<<"$qd_out")" "forward #45 to develop: opened (clean)"
expect_eq "the quoted note takes the picked side" "$(git -C "$qdo" show 'forward/pr-45-to-develop:fastlane/release-notes/v1.0.0/a"b.txt' 2>/dev/null)" "new"
# Review on #1558, round 28 (#1558 aborts this pick and requires the abort to succeed; here the conflict forward keeps
# the pick instead, so there is no abort): a pick that conflicts only on another version's changelog (both sides add
# 2.3.9.md) is settled by leaving that note out, and the next note (2.4.0.md, made a directory holding nested.md) is in
# the way. The forward carries the pick, the kept file included, for a person.
git -C "$f" switch -q -f -c abortfix release/2.6.0; git -C "$f" rm -q docs/changelog/2.4.0.md; mkdir -p "$f/docs/changelog/2.4.0.md"
echo nested >"$f/docs/changelog/2.4.0.md/nested.md"; echo "Fix 2.3.9." >"$f/docs/changelog/2.3.9.md"; echo abort >"$f/abortfix.txt"
git -C "$f" add -A; commit "$f" "fix: code, a 2.3.9 changelog, and a changelog path made a directory"; ABSHA="$(git -C "$f" rev-parse HEAD)"
git -C "$f" switch -q release/2.6.0; echo "Target 2.3.9." >"$f/docs/changelog/2.3.9.md"; git -C "$f" add -A
commit "$f" "chore: a 2.3.9 changelog on the 2.6.0 line"; git -C "$f" push -q origin release/2.6.0; git -C "$f" switch -q develop
: >"$FAKE_GH_LOG"; out="$(ff forward 53 release/2.5.0 "$ABSHA" release/2.6.0 2>&1)"
expect_eq "a conflicted pick with a note in the way opens for a person" "$(tail -n 1 <<<"$out")" "forward #53 to release/2.6.0: opened (conflict)"
expect_eq "it names the note in the way" "$(grep -c 'would drop docs/changelog/2.4.0.md/nested.md' <<<"$out")" "1"
expect_eq "and its forward carries the pick's code" "$(git -C "$fo" show forward/pr-53-to-release-2.6.0:abortfix.txt)" "abort"
git -C "$f" switch -q -f develop
# Review on #1558, round 28: a merge-commit original needs its mainline (the bare cherry-pick of a two-parent commit
# fails). A conflict forward of one still opens for a person, carrying the pick as one single-parent commit.
git -C "$f" switch -q -c mconf release/1.1.0; echo mfix >"$f/fix.txt"; git -C "$f" add -A; commit "$f" "fix: the line again"
git -C "$f" switch -q -c mconfmerge release/1.1.0; git -C "$f" merge -q --no-ff mconf -m "Merge mconf"; MCSHA="$(git -C "$f" rev-parse HEAD)"
git -C "$f" switch -q --detach release/1.3.0; git -C "$f" cherry-pick "$MCSHA" >/dev/null 2>&1; bare_rc=$?
git -C "$f" cherry-pick --abort >/dev/null 2>&1 || true; git -C "$f" switch -q -f develop
expect_eq "the bare cherry-pick of a merge original fails" "$bare_rc" "128"
: >"$FAKE_GH_LOG"; expect_eq "a merge original that conflicts opens for a person" "$(ff forward 54 release/1.1.0 "$MCSHA" release/1.3.0)" "forward #54 to release/1.3.0: opened (conflict)"
expect_eq "as one single-parent commit" "$(git -C "$fo" rev-list --parents -n 1 forward/pr-54-to-release-1.3.0 | wc -w | tr -d ' ')" "2"
git -C "$f" switch -q -f develop

echo "milestone.sh (ADR 0030)"
mbin="$(mktemp -d)"
cat >"$mbin/gh" <<'FAKEGH'
#!/bin/bash
echo "gh $*" >>"$FAKE_GH_LOG"
case "$*" in
  "api --paginate"*)
    # A lost race: the milestone exists once the other run's POST landed.
    if [ -n "${FAKE_RACE:-}" ] && [ -e "$FAKE_RACE" ]; then printf '3'; else printf '%s' "${FAKE_MILESTONE:-}"; fi ;;
  "api -X POST"*)
    if [ -n "${FAKE_RACE:-}" ]; then touch "$FAKE_RACE"; echo '{"message":"Validation Failed","code":"already_exists"}' >&2; exit 1; fi ;;
esac
exit 0
FAKEGH
chmod +x "$mbin/gh"
FAKE_GH_LOG="$(mktemp)"
export FAKE_GH_LOG GH_REPO=muviss/test
ms() { PATH="$mbin:$PATH" "$SCRIPTS/milestone.sh" "$@"; }
: >"$FAKE_GH_LOG"; ms 12 release/1.1.0 >/dev/null
expect_eq "a new milestone is created" "$(grep -c 'api -X POST repos/muviss/test/milestones' "$FAKE_GH_LOG")" "1"
expect_eq "the PR is put under it" "$(grep -c -- 'pr edit 12 --repo muviss/test --milestone 1.1.0' "$FAKE_GH_LOG")" "1"
: >"$FAKE_GH_LOG"; FAKE_MILESTONE="3" ms 12 hotfix/1.0.1 >/dev/null
expect_eq "an existing milestone is reused" "$(grep -c 'api -X POST' "$FAKE_GH_LOG")" "0"
expect_eq "a hotfix gets its own milestone" "$(grep -c -- '--milestone 1.0.1' "$FAKE_GH_LOG")" "1"
: >"$FAKE_GH_LOG"; ms 12 develop >/dev/null
expect_eq "a non-release base is left alone" "$(wc -l <"$FAKE_GH_LOG" | tr -d ' ')" "0"
race="$(mktemp -u)"; : >"$FAKE_GH_LOG"
out="$(FAKE_RACE="$race" ms 13 release/1.4.0 2>&1)"; expect_eq "a lost creation race still succeeds" "$?" "0"
expect_eq "and the PR still gets the milestone" "$(grep -c -- 'pr edit 13 --repo muviss/test --milestone 1.4.0' "$FAKE_GH_LOG")" "1"


echo "apple-setup.sh --verify (docs/RELEASING.md section 9)"
abin="$(mktemp -d)"
trap 'rm -rf -- "$abin" "${av:-}" "${FAKE_GH_LOG:-}"' EXIT
cat >"$abin/gh" <<'FAKEGH'
#!/bin/bash
echo "gh $*" >>"$FAKE_GH_LOG"
case "$*" in
  "auth status"*) exit "${FAKE_AUTH:-0}" ;;
  "secret list"*) printf '%b' "${FAKE_SECRETS:-}" | awk 'NF{print $1"\tupdated"}' ;;
  "variable list"*) printf '%b' "${FAKE_VARS:-}" | awk 'NF{print $1"\tupdated"}' ;;
esac
exit 0
FAKEGH
chmod +x "$abin/gh"
FAKE_GH_LOG="$(mktemp)"
export FAKE_GH_LOG
av="$(mktemp -d)"; mkdir -p "$av/scripts/release"; cp "$SCRIPTS/apple-setup.sh" "$av/scripts/release/"
ALL_SECRETS='APP_STORE_CONNECT_KEY_ID\nAPP_STORE_CONNECT_ISSUER_ID\nAPP_STORE_CONNECT_KEY_P8\nSENTRY_AUTH_TOKEN\nSENTRY_ORG\nSENTRY_PROJECT\n'
ALL_VARS='APPLE_TEAM_ID\nTESTFLIGHT_EXTERNAL_GROUPS\n'
verify() { (cd "$av" && PATH="$abin:$PATH" env -u APPLE_ASC_P8_PATH FAKE_SECRETS="$1" FAKE_VARS="$2" "$av/scripts/release/apple-setup.sh" --verify </dev/null >/dev/null 2>&1); echo $?; }
expect_eq "verify passes when every name CI reads is set" "$(verify "$ALL_SECRETS" "$ALL_VARS")" "0"
expect_eq "verify fails when the Sentry org is missing" "$(verify "$(printf '%b' "$ALL_SECRETS" | grep -v SENTRY_ORG)" "$ALL_VARS")" "1"
expect_eq "verify fails when the external groups variable is missing" "$(verify "$ALL_SECRETS" 'APPLE_TEAM_ID\n')" "1"
expect_eq "the optional internal groups variable may be unset" "$(verify "$ALL_SECRETS" "$ALL_VARS")" "0"
expect_eq "verify refuses when gh is not signed in" "$(FAKE_AUTH=1 verify "$ALL_SECRETS" "$ALL_VARS")" "1"
: >"$FAKE_GH_LOG"; verify "" "" >/dev/null
expect_eq "verify reads names only: no set, no value" "$(grep -c -E 'secret set|variable set' "$FAKE_GH_LOG")" "0"
expect_eq "the wizard asks for the Admin role and keeps Sign in with Apple out" "$(grep -c 'Access: Admin' "$SCRIPTS/apple-setup.sh")$(grep -c 'Do NOT tick Sign in with Apple' "$SCRIPTS/apple-setup.sh")" "11"
if command -v shellcheck >/dev/null 2>&1; then
  if shellcheck "$SCRIPTS/apple-setup.sh" >/dev/null 2>&1; then pass "apple-setup.sh passes shellcheck"; else fail "apple-setup.sh passes shellcheck"; fi
fi

echo "release-notes.sh"
r="$(new_repo)"
mkdir -p "$r/scripts/release" "$r/fastlane/metadata/android/en-US" "$r/fastlane/metadata/android/es-ES"
cp "$SCRIPTS/release-notes.sh" "$SCRIPTS/previous-release.sh" "$r/scripts/release/"
git -C "$r" add -A; commit "$r" "chore: init"; git -C "$r" tag -a v1.0.0 -m t
commit "$r" "feat(settings): mute genres (#389)"
commit "$r" "feat(onboarding): first-run introduction (EPIC 47) (#323)"
commit "$r" "fix(search): offline copy #412"
commit "$r" "feat(lists): #413 reorder a list"
commit "$r" "fix(profile): a signed-out user is offered sign-in, not a paywall"
commit "$r" "feat(cowatch): share the invite"
commit "$r" "fix(release): the train skips a holiday"
commit "$r" "fix(ios): widget undo"
commit "$r" "feat(settings): bring your own TMDB key"
git -C "$r" tag -a v1.1.0-rc1 -m rc
rn() { (cd "$r" && scripts/release/release-notes.sh 1.1.0 "$@" 2>/dev/null); }
out="$(rn)"
if grep -q -- '- Mute genres$' <<<"$out" && grep -q -- '- First-run introduction$' <<<"$out" && grep -q -- '- Reorder a list$' <<<"$out" && grep -q -- "- Offline copy$" <<<"$out"; then
  pass "lists user-facing feat/fix, capitalised, without issue refs"; else fail "user-facing items: $out"; fi
if grep -qiE 'paywall|invite|holiday|widget|tmdb' <<<"$out"; then fail "hides paid, dark, infra and other-platform work: $out"; else pass "hides paid, dark, infra and other-platform work"; fi
if [ "$(grep -n 'Mute genres' <<<"$out" | cut -d: -f1)" -lt "$(grep -n 'Offline copy' <<<"$out" | cut -d: -f1)" ]; then
  pass "features come before fixes"; else fail "features before fixes: $out"; fi
if grep -q '^Muviss 1.1.0 trae 3 novedades y 1 corrección de errores.$' <<<"$out"; then
  pass "Spanish counts what changed"; else fail "Spanish line: $out"; fi
notes_dir="$r/fastlane/release-notes/v1.1.0"
rn --write >/dev/null
if ! grep -q DRAFT "$notes_dir/en-US.txt" && [ -f "$notes_dir/.generated" ]; then pass "--write writes every locale and its ledger"; else fail "--write"; fi
commit "$r" "fix(lists): keep the sort order"
rn --write >/dev/null
if grep -q -- '- Keep the sort order' "$notes_dir/en-US.txt" && grep -q '2 correcciones' "$notes_dir/es-ES.txt"; then
  pass "a later fix is picked up by the next run"; else fail "regenerates: $(cat "$notes_dir"/*.txt)"; fi
echo "Hand-written notes." >"$notes_dir/en-US.txt"
commit "$r" "fix(lists): another one"
rn --write >/dev/null
if [ "$(cat "$notes_dir/en-US.txt")" = "Hand-written notes." ]; then pass "notes a person edited are kept"; else fail "kept: $(cat "$notes_dir/en-US.txt")"; fi
if grep -q '3 correcciones' "$notes_dir/es-ES.txt"; then pass "the untouched locale still follows the branch"; else fail "es: $(cat "$notes_dir/es-ES.txt")"; fi
printf 'DRAFT: rewrite me\n- x\n' >"$notes_dir/en-US.txt"
rn --write >/dev/null
if grep -q "^What's new in Muviss 1.1.0:" "$notes_dir/en-US.txt"; then pass "an old DRAFT file is replaced"; else fail "draft replaced"; fi
for i in $(seq 1 40); do commit "$r" "feat(lists): a fairly long feature description number $i that fills the notes"; done
rn --write >/dev/null
if [ "$(wc -m <"$notes_dir/en-US.txt" | tr -d ' ')" -le 500 ] && tail -1 "$notes_dir/en-US.txt" | grep -q '^- Bug fixes and improvements.$'; then
  pass "stays within Play's 500 characters"; else fail "500 cap: $(wc -m <"$notes_dir/en-US.txt")"; fi
(cd "$r" && "$REPO_ROOT/scripts/release/check-release-notes.sh" 1.1.0 --final >/dev/null 2>&1 || true)
cp "$SCRIPTS/check-release-notes.sh" "$r/scripts/release/"
(cd "$r" && scripts/release/check-release-notes.sh 1.1.0 --final >/dev/null 2>&1); expect_eq "generated notes pass the main guard" "$?" "0"

# A `Notes: none` trailer keeps a commit out of the notes and the Spanish count.
# The trailer is read only from a body's last paragraph, in any case.
t="$(new_repo)"
mkdir -p "$t/scripts/release" "$t/fastlane/metadata/android/en-US" "$t/fastlane/metadata/android/es-ES"
cp "$SCRIPTS/release-notes.sh" "$SCRIPTS/previous-release.sh" "$t/scripts/release/"
git -C "$t" add -A; commit "$t" "chore: init"; git -C "$t" tag -a v1.0.0 -m t
commit "$t" "feat(lists): a visible feature"
git -C "$t" commit -q --allow-empty -F - <<'MSG'
feat(settings): a store-invisible feature

Notes: none
MSG
git -C "$t" commit -q --allow-empty -F - <<'MSG'
feat(lists): a mid-body line is prose

Notes: none

This paragraph follows the line above, so the line is not a trailer.
MSG
git -C "$t" commit -q --allow-empty -F - <<'MSG'
feat(triage): trailer above another trailer, any case

Reviewed-by: someone
notes: NONE
Co-Authored-By: Someone <someone@example.com>
MSG
git -C "$t" commit -q --allow-empty -F - <<'MSG'
fix(search): an invisible fix is opted out too

Notes: none
MSG
git -C "$t" commit -q --allow-empty -F - <<'MSG'
feat(search): a trailer that is not one: Notes: none, really

Notes: nothing
MSG
tn() { (cd "$t" && scripts/release/release-notes.sh 1.1.0 2>/dev/null); }
out="$(tn)"
# Listed: the plain feat, the prose mid-body feat, and the feat whose body has
# only a non-"none" Notes line. Opted out: the Notes: none feat, the feat with
# Notes: none among other trailers, and the fix.
if grep -q -- '^- A visible feature$' <<<"$out" && grep -q -- '^- A mid-body line is prose$' <<<"$out" \
  && grep -q -- '^- A trailer that is not one: Notes: none, really$' <<<"$out"; then
  pass "features without an opt-out trailer are listed"; else fail "listed features: $out"; fi
if grep -q -- 'store-invisible' <<<"$out"; then fail "a Notes: none feat is listed: $out"; else pass "a Notes: none feat is absent"; fi
if grep -q -- 'another trailer' <<<"$out"; then fail "Notes: none among other trailers is listed: $out"; else pass "Notes: none among other trailers, in any case, is absent"; fi
if grep -q -- 'invisible fix' <<<"$out"; then fail "a Notes: none fix is listed: $out"; else pass "a Notes: none fix is absent"; fi
if grep -q '^Muviss 1.1.0 trae 3 novedades y mejoras.$' <<<"$out"; then
  pass "Spanish count matches the English list (opted-out commits not counted)"; else fail "Spanish count: $out"; fi

# #572: the no-notes label is read by PR number, from the squash subject. The fake gh
# answers `pr list --label no-notes` with FAKE_NO_NOTES, and fails when FAKE_GH_FAIL is set.
nbin="$(mktemp -d)"
cat >"$nbin/gh" <<'FAKEGH'
#!/bin/bash
echo "gh $*" >>"$FAKE_GH_LOG"
if [ -n "${FAKE_GH_FAIL:-}" ]; then exit 1; fi
case "$*" in
  "pr list"*no-notes*) printf '%s\n' ${FAKE_NO_NOTES:-} ;;
esac
exit 0
FAKEGH
chmod +x "$nbin/gh"
FAKE_GH_LOG="$(mktemp)"; export FAKE_GH_LOG
n="$(new_repo)"
mkdir -p "$n/scripts/release" "$n/fastlane/metadata/android/en-US" "$n/fastlane/metadata/android/es-ES"
cp "$SCRIPTS/release-notes.sh" "$SCRIPTS/previous-release.sh" "$n/scripts/release/"
git -C "$n" add -A; commit "$n" "chore: init"; git -C "$n" tag -a v1.0.0 -m t
commit "$n" "feat(lists): a visible feature (#902)"
commit "$n" "feat(triage): a domain layer with no screen yet (#901)"
commit "$n" "fix(search): a visible fix (#903)"
nrn() { (cd "$n" && PATH="$nbin:$PATH" GH_TOKEN=t GH_REPO=muviss/test FAKE_NO_NOTES="${1:-}" scripts/release/release-notes.sh 1.1.0 2>/dev/null); }
out="$(nrn 901)"
if grep -q -- 'domain layer' <<<"$out"; then fail "a no-notes PR is listed: $out"; else pass "a PR labelled no-notes is absent, read by its squash number"; fi
if grep -q -- 'A visible feature' <<<"$out" && grep -q -- 'A visible fix' <<<"$out"; then pass "the other PRs are listed"; else fail "other PRs: $out"; fi
expect_eq "the label is read once, with the repo named" "$(grep -c 'pr list --repo muviss/test --label no-notes' "$FAKE_GH_LOG")" "1"
: >"$FAKE_GH_LOG"; out="$(nrn "")"
if grep -q -- 'domain layer' <<<"$out"; then pass "without the label the PR is listed (trailer only)"; else fail "listed without label: $out"; fi
out="$(cd "$n" && PATH="$nbin:$PATH" FAKE_GH_FAIL=1 GH_TOKEN=t GH_REPO=muviss/test scripts/release/release-notes.sh 1.1.0 2>/dev/null)"
expect_eq "a failed label read still writes the notes (a warning, not an error)" "$(grep -c 'visible feature' <<<"$out")" "1"
out="$(cd "$n" && PATH="$nbin:$PATH" env -u GH_TOKEN -u GH_REPO scripts/release/release-notes.sh 1.1.0 2>"$n/err.txt")"
if grep -q 'no-notes label is not read' "$n/err.txt"; then pass "no token says so on stderr"; else fail "no token notice: $(cat "$n/err.txt")"; fi

echo "back-merge.sh"
# The automatic back-merge (#890): only release.yml's own PR, untouched.
bm="$(new_repo)"; commit "$bm" "chore: init"; commit "$bm" "Merge release/1.4.0"
git -C "$bm" tag -a v1.4.0 -m v1.4.0; bm_tag="$(git -C "$bm" rev-parse HEAD)"
commit "$bm" "fix: a hand resolution"; bm_moved="$(git -C "$bm" rev-parse HEAD)"
decide() { # head-ref base author same-repo head-sha tested-sha
  (cd "$bm" && HEAD_REF="$1" BASE_REF="$2" AUTHOR="$3" SAME_REPO="$4" HEAD_SHA="$5" TESTED_SHA="$6" \
    APP_LOGIN=app/release-app "$SCRIPTS/back-merge.sh" decide 2>/dev/null)
}
expect_eq "an untouched back-merge merges" \
  "$(decide back-merge/v1.4.0 develop app/release-app true "$bm_tag" "$bm_tag")" "merge"
expect_eq "a branch a person pushed to waits for them" \
  "$(decide back-merge/v1.4.0 develop app/release-app true "$bm_moved" "$bm_moved" | cut -d: -f1)" "hold"
expect_eq "a green run on an older commit does not count" \
  "$(decide back-merge/v1.4.0 develop app/release-app true "$bm_tag" "$bm_moved" | cut -d: -f1)" "hold"
expect_eq "a back-merge with no tag behind it waits" \
  "$(decide back-merge/v9.9.9 develop app/release-app true "$bm_tag" "$bm_tag" | cut -d: -f1)" "hold"
expect_eq "a PR someone else opened is not ours" \
  "$(decide back-merge/v1.4.0 develop someone true "$bm_tag" "$bm_tag" | cut -d: -f1)" "ignore"
expect_eq "a fork's branch is not ours" \
  "$(decide back-merge/v1.4.0 develop app/release-app false "$bm_tag" "$bm_tag" | cut -d: -f1)" "ignore"
expect_eq "a PR into main is not a back-merge" \
  "$(decide back-merge/v1.4.0 main app/release-app true "$bm_tag" "$bm_tag" | cut -d: -f1)" "ignore"
expect_eq "another branch is not a back-merge" \
  "$(decide feat/back-merge/v1.4.0 develop app/release-app true "$bm_tag" "$bm_tag" | cut -d: -f1)" "ignore"
expect_eq "an unset App login approves nothing" \
  "$(cd "$bm" && HEAD_REF=back-merge/v1.4.0 BASE_REF=develop AUTHOR= SAME_REPO=true HEAD_SHA="$bm_tag" TESTED_SHA="$bm_tag" APP_LOGIN= "$SCRIPTS/back-merge.sh" decide | cut -d: -f1)" "ignore"
# notify and stale, against a fake gh.
bmbin="$(mktemp -d)"
# The fake gh logs every call. BM_FAIL=<text> makes any call whose arguments
# contain that text exit 1 (a failed read or write), so each path is reachable.
cat >"$bmbin/gh" <<'FAKEGH'
#!/bin/bash
echo "gh $*" >>"$BM_GH_LOG"
if [ -n "${BM_FAIL:-}" ] && [[ "$*" == *"$BM_FAIL"* ]]; then exit 1; fi
case "$*" in
  "issue list"*) printf '%s' "${BM_ISSUE:-}" ;;
  "issue view"*) printf '%s' "${BM_COMMENTS:-}" ;;
  "api "*) printf '%s' "${BM_PRS:-}" ;;
  "pr list"*) printf '%s' "${BM_OPEN:-}" ;;
esac
exit 0
FAKEGH
chmod +x "$bmbin/gh"; BM_GH_LOG="$(mktemp)"; export BM_GH_LOG
bmrun() { PATH="$bmbin:$PATH" "$SCRIPTS/back-merge.sh" "$@"; }
commented() { grep -c '^gh issue comment' "$BM_GH_LOG"; }
: >"$BM_GH_LOG"; BM_ISSUE=698 bmrun notify 1.4.0 held-887 "needs a person"; st=$?
expect_eq "a hold is commented on the release issue" "$(grep -c '^gh issue comment 698 ' "$BM_GH_LOG")" "1"
expect_eq "and that notify exits 0" "$st" "0"
: >"$BM_GH_LOG"; BM_ISSUE=698 BM_COMMENTS='<!-- back-merge:held-887 -->' bmrun notify 1.4.0 held-887 "needs a person"; st=$?
expect_eq "the same hold is not commented twice" "$(commented)" "0"
expect_eq "a notice already posted exits 0" "$st" "0"
: >"$BM_GH_LOG"; BM_ISSUE= bmrun notify 1.4.0 held-887 "needs a person" 2>/dev/null; st=$?
expect_eq "no release issue, no comment" "$(commented)" "0"
expect_eq "no release issue exits 0" "$st" "0"
: >"$BM_GH_LOG"; BM_ISSUE=698 BM_FAIL="issue view" bmrun notify 1.4.0 held-887 "needs a person" 2>/dev/null; st=$?
expect_eq "a comment that cannot be read posts nothing" "$(commented)" "0"
expect_eq "and exits nonzero" "$([ "$st" -ne 0 ] && echo nonzero || echo zero)" "nonzero"
: >"$BM_GH_LOG"; BM_FAIL="issue list" bmrun notify 1.4.0 held-887 "needs a person" 2>/dev/null; st=$?
expect_eq "a release issue that cannot be looked up posts nothing" "$(commented)" "0"
expect_eq "and exits nonzero" "$([ "$st" -ne 0 ] && echo nonzero || echo zero)" "nonzero"
# stale: one object per line, as the gh api --jq in stale() prints them.
bm_prs='{"number":887,"headRefName":"back-merge/v1.4.0","createdAt":"2026-11-15T16:51:00Z","isCrossRepository":false}
{"number":900,"headRefName":"back-merge/v1.5.0","createdAt":"2026-11-16T20:00:00Z","isCrossRepository":false}
{"number":901,"headRefName":"back-merge/v1.3.0","createdAt":"2026-11-01T00:00:00Z","isCrossRepository":true}
{"number":902,"headRefName":"feat/x","createdAt":"2026-11-01T00:00:00Z","isCrossRepository":false}'
: >"$BM_GH_LOG"; BM_ISSUE=698 BM_PRS="$bm_prs" NOW=2026-11-16T23:00:00Z bmrun stale; st=$?
expect_eq "only a back-merge open for over a day is flagged" "$(commented)" "1"
expect_eq "and it is the old one" "$(grep -c 'Back-merge #887' "$BM_GH_LOG")" "1"
expect_eq "and a clean stale run exits 0" "$st" "0"
expect_eq "stale lists PRs through gh api, paginated" "$(grep -c '^gh api --paginate repos/{owner}/{repo}/pulls' "$BM_GH_LOG")" "1"
# A notice that fails must not stop the next stale PR, and the run fails.
bm_two='{"number":887,"headRefName":"back-merge/v1.4.0","createdAt":"2026-11-15T16:51:00Z","isCrossRepository":false}
{"number":888,"headRefName":"back-merge/v1.4.1","createdAt":"2026-11-15T17:00:00Z","isCrossRepository":false}'
: >"$BM_GH_LOG"; BM_ISSUE=698 BM_PRS="$bm_two" BM_FAIL="Back-merge #887" NOW=2026-11-16T23:00:00Z bmrun stale 2>/dev/null; st=$?
expect_eq "a failed notice does not stop the next stale PR" "$(grep -c 'Back-merge #888' "$BM_GH_LOG")" "1"
expect_eq "and the stale run exits nonzero" "$([ "$st" -ne 0 ] && echo nonzero || echo zero)" "nonzero"

# pr-at SHA: the open back-merge PR whose head is SHA (#1030). A push to main
# completes CI on the release merge commit, and that run names only the commit.
# One object per line, as the gh api --jq in pr_at() prints them.
pr_open='{"number":887,"headRefName":"back-merge/v1.4.0","headRefOid":"aaa111","isCrossRepository":false}
{"number":900,"headRefName":"feat/x","headRefOid":"bbb222","isCrossRepository":false}'
: >"$BM_GH_LOG"; out="$(BM_PRS="$pr_open" bmrun pr-at aaa111)"; st=$?
expect_eq "pr-at names the back-merge PR at that head" "$out" "887 back-merge/v1.4.0"
expect_eq "and exits 0" "$st" "0"
expect_eq "and lists open PRs into develop through gh api, paginated" "$(grep -c -- '^gh api --paginate repos/{owner}/{repo}/pulls?base=develop' "$BM_GH_LOG")" "1"
out="$(BM_PRS="$pr_open" bmrun pr-at ccc333)"; st=$?
expect_eq "no open back-merge at that head prints nothing" "$out" ""
expect_eq "and exits 0" "$st" "0"
out="$(BM_PRS="$pr_open" bmrun pr-at bbb222)"
expect_eq "a feature branch at the same head is not a back-merge" "$out" ""
out="$(BM_PRS="" bmrun pr-at aaa111)"; st=$?
expect_eq "no PRs into develop at all prints nothing and exits 0" "$out$st" "0"
out="$(BM_FAIL="pulls" bmrun pr-at aaa111 2>/dev/null)"; st=$?
expect_eq "a PR list that cannot be read exits nonzero" "$([ "$st" -ne 0 ] && echo nonzero || echo zero)" "nonzero"
expect_eq "and prints nothing for it" "$out" ""
# A fork branch at the same head comes first in the listing: the release's own
# back-merge must still be named, not hidden behind the fork.
pr_fork_first='{"number":950,"headRefName":"back-merge/v9.9.9","headRefOid":"aaa111","isCrossRepository":true}
{"number":887,"headRefName":"back-merge/v1.4.0","headRefOid":"aaa111","isCrossRepository":false}'
out="$(BM_PRS="$pr_fork_first" bmrun pr-at aaa111)"
expect_eq "a fork PR at the same head does not hide the back-merge" "$out" "887 back-merge/v1.4.0"
pr_fork_only='{"number":950,"headRefName":"back-merge/v9.9.9","headRefOid":"aaa111","isCrossRepository":true}'
out="$(BM_PRS="$pr_fork_only" bmrun pr-at aaa111)"
expect_eq "a fork back-merge alone is not named" "$out" ""

echo "rc-is-branch-head.sh"
# release.yml's tag job: did the release branch move after its last RC? (#891)
# An origin with main and release/1.4.0, the RC on the branch head, and a clone
# that merged the branch into main, as the checkout in the tag job is.
# Every setup step runs under set -e in a subshell: a failure prints nothing, so
# the caller sees an empty path and records a setup failure instead of testing
# a half-built repo. The guard matters: `git -C ""` runs in the current directory.
rc_repo() { # prints the clone's path (empty on setup failure); $1 = commits on the branch after the RC, before the merge; $2 = 1: the branch gets a commit after the merge
  (
    set -e
    o="$(new_repo)"; [ -n "$o" ]
    commit "$o" "chore: init"; git -C "$o" branch main
    git -C "$o" switch -q -c release/1.4.0; commit "$o" "chore(release): start 1.4.0"
    git -C "$o" tag -a v1.4.0-rc1 -m rc
    if [ "${1:-0}" -ne 0 ]; then commit "$o" "fix: after the rc"; fi
    git -C "$o" switch -q main; git -C "$o" merge -q --no-ff release/1.4.0 -m "Merge release/1.4.0"
    # The branch moves on after the merge, so the merge's second parent stays the RC while the ref does not.
    if [ "${2:-0}" -ne 0 ]; then git -C "$o" switch -q release/1.4.0; commit "$o" "fix: after the merge"; git -C "$o" switch -q main; fi
    c="$(mktemp -d)"; [ -n "$c" ]
    git clone -q --origin origin "$o" "$c"
    echo "$c"
  )
}
# expect_rc <label> <clone> <expected>: the setup is checked first (the clone must
# exist and have origin/main); only then is the helper's exit status compared.
expect_rc() {
  local label="$1" clone="$2" want="$3" status
  if [ -z "$clone" ] || ! (cd "$clone" && git rev-parse --verify -q origin/main >/dev/null); then
    fail "$label: RC fixture setup failed (no usable clone)"; return
  fi
  (cd "$clone" && "$SCRIPTS/rc-is-branch-head.sh" v1.4.0-rc1 release/1.4.0 "$(git rev-parse origin/main)" >/dev/null 2>&1); status=$?
  expect_eq "$label" "$status" "$want"
}
# The deleted-branch cases only test the fallback if the ref is really gone:
# a failed update-ref would leave the helper reading the same commit either way.
c="$(rc_repo 0)"
if [ -z "$c" ]; then fail "a deleted branch whose RC is the merge's second parent: RC fixture setup failed"
elif git -C "$c" update-ref -d refs/remotes/origin/release/1.4.0; then
  expect_rc "a deleted branch whose RC is the merge's second parent did not move" "$c" 0
else fail "a deleted branch whose RC is the merge's second parent: could not delete the ref, fallback not tested"; fi
expect_rc "a branch still on its RC did not move" "$(rc_repo 0)" 0
expect_rc "a branch with a commit after its RC moved" "$(rc_repo 1)" 1
c="$(rc_repo 1)"
if [ -z "$c" ]; then fail "a deleted branch whose merge carries a commit after the RC moved: RC fixture setup failed"
elif git -C "$c" update-ref -d refs/remotes/origin/release/1.4.0; then
  expect_rc "a deleted branch whose merge carries a commit after the RC moved" "$c" 1
else fail "a deleted branch whose merge carries a commit after the RC moved: could not delete the ref, fallback not tested"; fi
# The merge's second parent is the RC, but the branch ref advanced after the merge: the helper must read the ref
# while it exists (moved), and fall back to the second parent once the ref is deleted (did not move). A helper
# that always used the second parent would answer 0 in the first case.
c="$(rc_repo 0 1)"
if [ -z "$c" ]; then fail "a branch that advanced after the merge: RC fixture setup failed"
elif [ "$(git -C "$c" rev-parse origin/release/1.4.0)" = "$(git -C "$c" rev-parse 'v1.4.0-rc1^{commit}')" ]; then fail "a branch that advanced after the merge: the fixture ref did not advance"
else
  expect_rc "a branch that advanced after the merge, ref present, moved" "$c" 1
  if git -C "$c" update-ref -d refs/remotes/origin/release/1.4.0; then
    expect_rc "the same branch once its ref is deleted falls back to the second parent, did not move" "$c" 0
  else fail "a branch that advanced after the merge: could not delete the ref, fallback not tested"; fi
fi

# owner-setup.sh do_approver (#1604): a repair over a stored APPROVER_APP_ID is refused unless --allow-different-app is
# given, and nothing is written. The function is lifted out and run under a gh stub, with its prompts answered on stdin.
if command -v openssl >/dev/null; then
  ap="$(mktemp -d)"
  mkdir -p "$ap/bin" "$ap/state"
  openssl genrsa -out "$ap/key.pem" 2048 2>/dev/null
  cat >"$ap/bin/gh" <<'STUB'
#!/bin/bash
# Stub gh for do_approver: names come from state/names.ENV, secret writes are recorded as state/set.ENV.NAME.
# state/envs lists the environments that exist, state/mode is the environment's mode (default "false true"),
# state/fail.ENV makes that environment's secret listing fail, state/fail.list makes the environments listing fail.
# state/failset.ENV.NAME makes that secret write fail; state/policies holds the rules (default branch:develop).
# Deletes are recorded in state/deleted, mode writes in state/put.log, the environments listing's arguments in state/listargs.
S="$AP_STATE"; env=""; prev=""
for a in "$@"; do case "$prev" in --env) env="$a" ;; esac; prev="$a"; done
# The environment named in a REST path (environments/NAME/...), if any.
path_env=""
all="$*"  # joined first: ${*##...} would apply the pattern to each argument, not to the string
case "$all" in *"environments/"*) path_env="${all##*environments/}"; path_env="${path_env%% *}"; path_env="${path_env%%/*}"; path_env="${path_env%%\?*}" ;; esac
# Like GitHub: environment names are case-insensitive, and an environment not in state/envs does not exist (404).
listed() { [ -n "$1" ] && grep -qixF -- "$1" "$S/envs" 2>/dev/null; }
case "$*" in
  *"secret list"*) listed "$env" || exit 1; [ -e "$S/fail.$env" ] && exit 1; cat "$S/names.$env" 2>/dev/null; exit 0 ;;
  *"secret set"*) listed "$env" || exit 1; if [ -e "$S/failset.$env.$3" ]; then cat >/dev/null; exit 1; fi; cat >"$S/set.$env.$3"; exit 0 ;;
  *"secret delete"*) echo "$env $3" >>"$S/deleted"; exit 0 ;;
  *"-X PUT"*) echo put >>"$S/put.log"; cat >/dev/null; echo "$path_env" >>"$S/envs"; exit 0 ;;
  *"-X POST"*) echo "branch:develop" >"$S/policies"; exit 0 ;;
  *"deployment-branch-policies"*) listed "$path_env" || exit 1; cat "$S/policies" 2>/dev/null || echo "branch:develop"; exit 0 ;;
  *"/environments?"*) echo "$*" >>"$S/listargs"; [ -e "$S/fail.list" ] && exit 1; cat "$S/envs" 2>/dev/null; exit 0 ;;
  *"environments/"*) listed "$path_env" || exit 1; cat "$S/mode" 2>/dev/null || echo "false true"; exit 0 ;;
esac
exit 0
STUB
  must chmod +x "$ap/bin/gh"
  {
    echo 'REPO=muviss/app'
    echo 'APPROVER_ENVS=(back-merge release-approval)'; echo 'set -o pipefail'
    sed -n '/^approver_env_listed()/,/^}/p' "$SCRIPTS/owner-setup.sh"
    sed -n '/^approver_policies()/,/^}/p' "$SCRIPTS/owner-setup.sh"
    sed -n '/^approver_env_mode()/,/^}/p' "$SCRIPTS/owner-setup.sh"
    sed -n '/^approver_secret_names()/,/^}/p' "$SCRIPTS/owner-setup.sh"
    sed -n '/^approver_env_ready()/,/^}/p' "$SCRIPTS/owner-setup.sh"
    sed -n '/^approver_env_diagnosis()/,/^}/p' "$SCRIPTS/owner-setup.sh"
    sed -n '/^marked()/p;/^mark()/,/^}/p' "$SCRIPTS/owner-setup.sh"
    sed -n '/^approver_repair_pending()/p;/^approver_repair_clear()/p;/^approver_repair_begin()/p' "$SCRIPTS/owner-setup.sh"
    sed -n '/^record_clear()/,/^}/p;/^approver_repair_end()/p' "$SCRIPTS/owner-setup.sh"
    sed -n '/^check_approver()/,/^}/p' "$SCRIPTS/owner-setup.sh"
    sed -n '/^do_approver()/,/^}/p' "$SCRIPTS/owner-setup.sh"
    echo 'say() { printf "    %s\n" "$*"; }'
    echo 'wait_enter() { read -r a || true; return 0; }'
    echo 'open_url() { :; }'
    echo 'ALLOW_DIFFERENT_APP="$1"'
    echo 'DONE_FILE="$AP_STATE/done"; touch "$DONE_FILE"; APPROVER_REPAIR_RAN=0; APPROVER_REPAIR_MARK=approver-repair-pending'
    echo 'check_approver; echo "pre=$?"'
    echo 'do_approver; echo "exit=$?"'
    echo 'check_approver; echo "post=$?"'
  } >"$ap/harness.sh"
  {
    echo 'REPO=muviss/app'
    echo 'APPROVER_ENVS=(back-merge release-approval)'; echo 'set -o pipefail'
    sed -n '/^approver_env_listed()/,/^}/p' "$SCRIPTS/owner-setup.sh"
    sed -n '/^approver_policies()/,/^}/p' "$SCRIPTS/owner-setup.sh"
    sed -n '/^approver_env_mode()/,/^}/p' "$SCRIPTS/owner-setup.sh"
    sed -n '/^approver_secret_names()/,/^}/p' "$SCRIPTS/owner-setup.sh"
    sed -n '/^approver_env_ready()/,/^}/p' "$SCRIPTS/owner-setup.sh"
    echo 'approver_env_ready "$1"; echo "ready=$?"'
  } >"$ap/ready.sh"
  run_approver() { # $1 = allow flag (0 or 1)
    rm -f "$ap/state"/set.* ; (PATH="$ap/bin:$PATH" AP_STATE="$ap/state" bash "$ap/harness.sh" "$1" 2>&1 <<INPUT

42
$ap/key.pem
INPUT
)
  }
  run_ready() { # $1 = environment
    (PATH="$ap/bin:$PATH" AP_STATE="$ap/state" bash "$ap/ready.sh" "$1" 2>&1)
  }
  printf 'APPROVER_APP_ID\nAPPROVER_APP_PRIVATE_KEY\n' >"$ap/state/names.back-merge"
  printf 'APPROVER_APP_ID\nAPPROVER_APP_PRIVATE_KEY\n' >"$ap/state/names.release-approval"
  printf 'back-merge\nrelease-approval\n' >"$ap/state/envs"
  # readiness: the mode is part of it, as in rotate-approver-key.sh
  expect_eq "an environment in custom-policy mode with both names is ready" "$(run_ready release-approval | grep -c 'ready=0')" "1"
  echo "true false" >"$ap/state/mode"
  expect_eq "an environment whose policy mode is not custom-only is not ready" "$(run_ready release-approval | grep -c 'ready=1')" "1"
  echo "false false" >"$ap/state/mode"
  expect_eq "an environment with custom policies off is not ready even with protected branches off" "$(run_ready release-approval | grep -c 'ready=1')" "1"
  rm -f "$ap/state/mode"
  out="$(run_approver 0)"
  expect_eq "a repair over a stored App ID is refused without the flag" "$(grep -c 'exit=1' <<<"$out")" "1"
  expect_eq "and it names the environments that hold it" "$(grep -c 'already stored in: back-merge release-approval' <<<"$out")" "1"
  expect_eq "a ready environment is not sent to the rotation from the refusal (check_approver passes, step skips)" "$(grep -c 'rotate its key with' <<<"$out")" "0"
  expect_eq "and nothing is written when refused" "$(ls "$ap/state" | grep -c '^set\.')" "0"
  # the repair record and the flag (#1574 round 4): a recorded unfinished repair keeps the approver not ready, and the
  # flag makes the step run the repair even when the environments look ready
  rm -f "$ap/state/done"
  out="$(run_approver 0)"
  expect_eq "a ready approver with no record and no flag is ready before the wizard runs" "$(grep -c 'pre=0' <<<"$out")" "1"
  out="$(run_approver 1)"
  expect_eq "the flag makes the step run the repair even when the environments look ready" "$(grep -c 'pre=1' <<<"$out")" "1"
  expect_eq "and the flagged repair completes, so the approver is then ready" "$(grep -c 'post=0' <<<"$out")" "1"
  expect_eq "and no record is left behind" "$(cat "$ap/state/done" 2>/dev/null | grep -c approver-repair-pending)" "0"
  printf 'approver-repair-pending\n' >"$ap/state/done"
  out="$(run_approver 0)"
  expect_eq "a recorded unfinished repair makes the approver not ready" "$(grep -c 'pre=1' <<<"$out")" "1"
  expect_eq "and a rerun without the flag is refused, pointing at the flag" "$(grep -c 'run it again with --allow-different-app' <<<"$out")" "1"
  expect_eq "and that refusal writes nothing" "$(find "$ap/state" -maxdepth 1 -name 'set.*' | wc -l | tr -d ' ')" "0"
  out="$(run_approver 1)"
  expect_eq "the flagged rerun completes the recorded repair" "$(grep -c 'exit=0' <<<"$out")" "1"
  expect_eq "and clears the record" "$(cat "$ap/state/done" 2>/dev/null | grep -c approver-repair-pending)" "0"
  expect_eq "and the approver is ready afterwards" "$(grep -c 'post=0' <<<"$out")" "1"
  touch "$ap/state/failset.back-merge.APPROVER_APP_ID"
  out="$(run_approver 1)"
  expect_eq "a repair that fails part-way refuses" "$(grep -c 'exit=1' <<<"$out")" "1"
  expect_eq "and keeps the record, so the wizard is not ready" "$(cat "$ap/state/done" | grep -c approver-repair-pending)" "1"
  expect_eq "and the message names the record and the flag" "$(grep -c 'The unfinished repair is recorded' <<<"$out")" "1"
  expect_eq "and the approver is not ready afterwards" "$(grep -c 'post=1' <<<"$out")" "1"
  rm -f "$ap/state/failset.back-merge.APPROVER_APP_ID" "$ap/state/done"
  # the record cannot be written (#1574 round 6): nothing is stored, so no credential is left without a record
  mkdir "$ap/state/done"
  out="$(run_approver 1)"
  expect_eq "an unreadable repair record stops the repair before any write" "$(grep -c 'exit=1' <<<"$out")" "1"
  expect_eq "and says the record cannot be read or written" "$(grep -c 'cannot read' <<<"$out")" "1"
  expect_eq "and nothing is written to either environment" "$(find "$ap/state" -maxdepth 1 -name 'set.*' | wc -l | tr -d ' ')" "0"
  out="$(run_approver 0)"
  expect_eq "an unreadable record is not ready, even when both environments look ready (not read as absent)" "$(grep -c 'pre=1' <<<"$out")" "1"
  rm -rf "$ap/state/done"
  # the record cannot be cleared after both writes succeed: the approver is reported not ready, not repaired
  mkdir "$ap/state/done.tmp"
  out="$(run_approver 1)"
  expect_eq "a record that cannot be cleared refuses the repair after both writes" "$(grep -c 'exit=1' <<<"$out")" "1"
  expect_eq "and says the record could not be cleared" "$(grep -c 'could not be cleared' <<<"$out")" "1"
  expect_eq "and the record stays, so the approver is not ready" "$(grep -c approver-repair-pending "$ap/state/done" 2>/dev/null)" "1"
  expect_eq "and the approver is not ready afterwards" "$(grep -c 'post=1' <<<"$out")" "1"
  rm -rf "$ap/state/done.tmp" "$ap/state/done"

  # diagnosis: a stored repair names what is wrong in each environment, and sends nothing to the rotation
  echo "true false" >"$ap/state/mode"
  out="$(run_approver 0)"
  expect_eq "a wrong policy mode is named for each environment" "$(grep -c "deployment policy mode is 'true false'" <<<"$out")" "2"
  expect_eq "and the refusal still writes nothing" "$(find "$ap/state" -maxdepth 1 -name 'set.*' | wc -l | tr -d ' ')" "0"
  rm -f "$ap/state/mode"
  echo "branch:develop,tag:v*" >"$ap/state/policies"
  out="$(run_approver 0)"
  expect_eq "extra deployment rules are named for each environment" "$(grep -c "deployment rules are 'branch:develop,tag:v\*'" <<<"$out")" "2"
  rm -f "$ap/state/policies"
  # GitHub environment names are case-insensitive: Back-Merge is the same environment as back-merge (#1574 round 3)
  printf 'Back-Merge\nRelease-Approval\n' >"$ap/state/envs"
  out="$(run_approver 0)"
  expect_eq "a stored ID under a differently cased environment name is refused without the flag" "$(grep -c 'exit=1' <<<"$out")" "1"
  expect_eq "and both environments are found stored" "$(grep -c 'already stored in: back-merge release-approval' <<<"$out")" "1"
  printf 'back-merge\nrelease-approval\n' >"$ap/state/envs"
  out="$(run_approver 1)"
  expect_eq "with --allow-different-app the repair is stored" "$(grep -c 'exit=0' <<<"$out")" "1"
  expect_eq "and both environments receive the App ID" "$(ls "$ap/state" | grep -c 'set\..*APPROVER_APP_ID')" "2"
  # a partial store: only back-merge holds the ID, so the rotation refuses and the recovery names the same-App path
  rm -f "$ap/state/names.release-approval"
  out="$(run_approver 0)"
  expect_eq "a partial store is refused without the flag" "$(grep -c 'exit=1' <<<"$out")" "1"
  expect_eq "and the recovery names the same-App path for the other environment" "$(grep -c 'stores both secrets in each environment' <<<"$out")" "1"
  expect_eq "and it does not send a one-environment store to the rotation" "$(grep -c 'rotate its key with' <<<"$out")" "0"
  expect_eq "and nothing is written in the partial case either" "$(ls "$ap/state" | grep -c '^set\.')" "0"
  # both environments hold the ID but release-approval lacks the key: the rotation would refuse, so it is not recommended
  printf 'APPROVER_APP_ID\n' >"$ap/state/names.release-approval"
  out="$(run_approver 0)"
  expect_eq "an ID without its key in one environment is refused without the flag" "$(grep -c 'exit=1' <<<"$out")" "1"
  expect_eq "and the rotation is not recommended for it" "$(grep -c 'rotate its key with' <<<"$out")" "0"
  expect_eq "and the same-App repair is named" "$(grep -c 'stores both secrets in each environment' <<<"$out")" "1"
  printf 'APPROVER_APP_ID\nAPPROVER_APP_PRIVATE_KEY\n' >"$ap/state/names.release-approval"
  # a failed listing is never read as an absent ID (#1604 review)
  touch "$ap/state/fail.release-approval"
  out="$(run_approver 1)"
  expect_eq "an unreadable environment refuses the repair even with the flag" "$(grep -c 'exit=1' <<<"$out")" "1"
  expect_eq "and it says the secret names could not be read" "$(grep -c 'could not read the secret names of release-approval' <<<"$out")" "1"
  expect_eq "and nothing is written when a listing failed" "$(ls "$ap/state" | grep -c '^set\.')" "0"
  rm -f "$ap/state/fail.release-approval"
  touch "$ap/state/fail.list"
  out="$(run_approver 0)"
  expect_eq "a failed environments listing refuses the repair" "$(grep -c 'exit=1' <<<"$out")" "1"
  expect_eq "and nothing is written when the environments listing failed" "$(ls "$ap/state" | grep -c '^set\.')" "0"
  rm -f "$ap/state/fail.list"
  # the environments listing pages through every environment (#1574 round 2)
  rm -f "$ap/state/listargs"
  run_approver 0 >/dev/null
  expect_eq "the environments listing pages through every environment" "$(grep -q -- --paginate "$ap/state/listargs" && echo yes)" "yes"
  # a repair whose write fails must not delete a secret that was already stored (#1574 round 2)
  rm -f "$ap/state/deleted" "$ap/state"/set.*
  touch "$ap/state/failset.back-merge.APPROVER_APP_ID"
  out="$(run_approver 1)"
  expect_eq "a failed write over stored secrets refuses" "$(grep -c 'exit=1' <<<"$out")" "1"
  expect_eq "and the stored back-merge secrets are not deleted" "$(cat "$ap/state/deleted" 2>/dev/null | grep -c '^back-merge ')" "0"
  expect_eq "and the rerun advice names the same-App repair" "$(grep -c "allow-different-app and the same App's current" <<<"$out")" "1"
  rm -f "$ap/state/failset.back-merge.APPROVER_APP_ID"
  # extra deployment rules are refused before the environment's mode is changed (#1574 round 2): the environments exist
  rm -f "$ap/state"/names.* "$ap/state/put.log" "$ap/state/deleted"
  echo "branch:develop,tag:v*" >"$ap/state/policies"
  out="$(run_approver 0)"
  expect_eq "extra deployment rules refuse the repair" "$(grep -c 'exit=1' <<<"$out")" "1"
  expect_eq "and no environment mode is changed" "$(cat "$ap/state/put.log" 2>/dev/null | grep -c put)" "0"
  expect_eq "and nothing is written" "$(find "$ap/state" -maxdepth 1 -name 'set.*' | wc -l | tr -d ' ')" "0"
  rm -f "$ap/state/policies"
  # a first install: the environments do not exist yet (404 on their rules), so the preflight skips them, the PUT creates
  # them, and their rules are then added and checked (#1574 round 3)
  rm -f "$ap/state/envs" "$ap/state/put.log"
  : >"$ap/state/policies"
  out="$(run_approver 0)"
  expect_eq "a first install with no environments is not refused" "$(grep -c 'exit=0' <<<"$out")" "1"
  expect_eq "and both environments are created" "$(grep -c put "$ap/state/put.log" 2>/dev/null)" "2"
  expect_eq "and both environments receive the App ID" "$(ls "$ap/state" | grep -c 'set\..*APPROVER_APP_ID')" "2"
  rm -f "$ap/state/policies"
  # a first install whose write fails removes only what this attempt created
  rm -f "$ap/state"/names.* "$ap/state/envs" "$ap/state/deleted"
  touch "$ap/state/failset.back-merge.APPROVER_APP_PRIVATE_KEY"
  out="$(run_approver 0)"
  expect_eq "a failed first write refuses" "$(grep -c 'exit=1' <<<"$out")" "1"
  expect_eq "and the secrets it created are removed" "$(cat "$ap/state/deleted" 2>/dev/null | grep -c '^back-merge APPROVER_APP')" "2"
  rm -f "$ap/state/failset.back-merge.APPROVER_APP_PRIVATE_KEY"
  # the ID write itself fails: the key write is never reached, so the key is not cleaned up (#1574 round 9)
  rm -f "$ap/state/deleted" "$ap/state"/names.*
  touch "$ap/state/failset.back-merge.APPROVER_APP_ID"
  out="$(run_approver 0)"
  expect_eq "a failed ID write refuses" "$(grep -c 'exit=1' <<<"$out")" "1"
  expect_eq "and the ID, which was attempted, is cleaned up" "$(cat "$ap/state/deleted" 2>/dev/null | grep -c '^back-merge APPROVER_APP_ID$')" "1"
  expect_eq "and the key, which was never attempted, is not deleted" "$(cat "$ap/state/deleted" 2>/dev/null | grep -c '^back-merge APPROVER_APP_PRIVATE_KEY$')" "0"
  rm -f "$ap/state/failset.back-merge.APPROVER_APP_ID"
  # a fresh install after that: the environments exist only once the PUT creates them
  rm -f "$ap/state/envs"
  out="$(run_approver 0)"
  expect_eq "a rerun after a failed first install proceeds" "$(grep -c 'exit=0' <<<"$out")" "1"
  rm -rf "$ap"
fi


# owner-setup.sh do_app (#1574 rounds 6-7): the App's ID secret, key secret and ID variable are one setup. A failed write leaves
# the record, the App is not reported done while any of them is missing or a record is left, and a retry completes it.
# The stub keeps the secrets and variables in state files; fail.NAME makes that write fail.
if command -v openssl >/dev/null; then
  da="$(mktemp -d)"; mkdir -p "$da/bin" "$da/state"
  printf 'not a real key\n' >"$da/key.pem"
  cat >"$da/bin/gh" <<'STUB'
#!/bin/bash
S="$DA_STATE"
echo "$*" >>"$S/argv.log"
name="$(awk '{print $3}' <<<"$*")"
case "$*" in
  "secret list"*) cat "$S/secrets" 2>/dev/null; exit 0 ;;
  "variable list"*) cat "$S/vars" 2>/dev/null; exit 0 ;;
  "secret set"*) cat >/dev/null; [ -e "$S/fail.$name" ] && exit 1; grep -qx "$name" "$S/secrets" 2>/dev/null || echo "$name" >>"$S/secrets"; exit 0 ;;
  "variable set"*) [ -e "$S/fail.$name" ] && exit 1; grep -qx "$name" "$S/vars" 2>/dev/null || echo "$name" >>"$S/vars"; exit 0 ;;
esac
exit 0
STUB
  must chmod +x "$da/bin/gh"
  {
    echo 'REPO=muviss/app'
    echo 'DONE_FILE="$AP_STATE/done"; touch "$DONE_FILE"; RELEASE_APP_REPAIR_MARK=release-app-repair-pending'
    sed -n '/^marked()/p;/^mark()/,/^}/p;/^has_secret()/p;/^has_var()/p;/^release_app_repair_clear()/p;/^check_app()/p' "$SCRIPTS/owner-setup.sh"
    sed -n '/^record_clear()/,/^}/p' "$SCRIPTS/owner-setup.sh"
    sed -n '/^do_app()/,/^}/p' "$SCRIPTS/owner-setup.sh"
    echo 'say() { printf "    %s\n" "$*"; }'
    echo 'open_url() { :; }'
    echo 'wait_enter() { read -r a || true; return 0; }'
    echo 'if [ "${1:-}" != check ]; then do_app; echo "exit=$?"; fi'
    echo 'check_app; echo "ready=$?"'
  } >"$da/harness.sh"
  run_app() { # $1 = "check" to only ask whether the setup is done
    (PATH="$da/bin:$PATH" DA_STATE="$da/state" AP_STATE="$da/state" bash "$da/harness.sh" "$@" 2>&1 <<INPUT

42
$da/key.pem
INPUT
)
  }
  reset_app() { rm -rf "$da/state"; mkdir -p "$da/state"; }
  reset_app
  out="$(run_app)"
  expect_eq "a clean App setup completes and is then done" "$(grep -c 'ready=0' <<<"$out")" "1"
  expect_eq "and the variable is set with the ID" "$(grep -c '^RELEASE_APP_ID$' "$da/state/vars")" "1"
  expect_eq "and no record is left behind" "$(cat "$da/state/done" 2>/dev/null | grep -c release-app-repair-pending)" "0"

  reset_app
  echo RELEASE_APP_PRIVATE_KEY >"$da/state/secrets"
  out="$(run_app check)"
  expect_eq "the key secret alone, with no ID or variable, is not done" "$(grep -c 'ready=1' <<<"$out")" "1"
  reset_app
  printf 'RELEASE_APP_ID\nRELEASE_APP_PRIVATE_KEY\n' >"$da/state/secrets"
  out="$(run_app check)"
  expect_eq "both secrets without the ID variable are not done (the rulesets need it)" "$(grep -c 'ready=1' <<<"$out")" "1"
  printf 'release-app-repair-pending\n' >"$da/state/done"
  printf 'RELEASE_APP_ID\n' >"$da/state/vars"
  out="$(run_app check)"
  expect_eq "a left record keeps the App not done even when all three are present" "$(grep -c 'ready=1' <<<"$out")" "1"
  reset_app

  # the partial write (#1574 round 7): the ID and key secrets exist from an earlier run, the key write now fails
  echo RELEASE_APP_PRIVATE_KEY >"$da/state/secrets"
  touch "$da/state/fail.RELEASE_APP_PRIVATE_KEY"
  out="$(run_app)"
  expect_eq "a failed key write refuses the setup" "$(grep -c 'exit=1' <<<"$out")" "1"
  expect_eq "and the App is not reported done after the partial write" "$(grep -c 'ready=1' <<<"$out")" "1"
  expect_eq "and the variable is not set after it" "$(cat "$da/state/vars" 2>/dev/null | grep -c '^RELEASE_APP_ID$')" "0"
  expect_eq "and the record is kept for the rerun" "$(cat "$da/state/done" | grep -c release-app-repair-pending)" "1"
  rm -f "$da/state/fail.RELEASE_APP_PRIVATE_KEY"
  out="$(run_app)"
  expect_eq "a retry after the partial write completes the setup" "$(grep -c 'exit=0' <<<"$out")" "1"
  expect_eq "and the retry leaves the App done" "$(grep -c 'ready=0' <<<"$out")" "1"
  expect_eq "and the record is cleared" "$(cat "$da/state/done" 2>/dev/null | grep -c release-app-repair-pending)" "0"
  reset_app

  touch "$da/state/fail.RELEASE_APP_ID"
  out="$(run_app)"
  expect_eq "a failed ID write refuses" "$(grep -c 'exit=1' <<<"$out")" "1"
  expect_eq "and the key is not written after it" "$(grep -c 'secret set RELEASE_APP_PRIVATE_KEY' "$da/state/argv.log")" "0"
  expect_eq "and the variable is not set" "$(grep -c 'variable set' "$da/state/argv.log")" "0"
  reset_app

  mkdir "$da/state/done"
  out="$(run_app)"
  expect_eq "an unreadable record stops the App setup before any write" "$(grep -c 'exit=1' <<<"$out")" "1"
  expect_eq "and says the record cannot be read" "$(grep -c 'cannot read' <<<"$out")" "1"
  expect_eq "and nothing is written" "$(grep -c 'secret set\|variable set' "$da/state/argv.log")" "0"
  printf 'RELEASE_APP_ID\nRELEASE_APP_PRIVATE_KEY\n' >"$da/state/secrets"
  echo RELEASE_APP_ID >"$da/state/vars"
  out="$(run_app check)"
  expect_eq "an unreadable record is not done, even with all three present (not read as absent)" "$(grep -c 'ready=1' <<<"$out")" "1"
  rm -rf "$da/state/done"
  reset_app

  mkdir "$da/state/done.tmp"
  out="$(run_app)"
  expect_eq "a record that cannot be cleared after the writes stops the step open" "$(grep -c 'could not be cleared' <<<"$out")" "1"
  expect_eq "and the App is not done while the record stays" "$(grep -c 'ready=1' <<<"$out")" "1"
  rm -rf "$da"
fi

# owner-setup.sh do_keystore (#1574 round 10): the four signing secrets are one set. A failed write leaves the record, so the set
# is not done while a secret is missing, a key password is stale, or a record is left; a retry rewrites all four. The function
# is lifted and run under gh and keytool stubs; keytool answers the two calls the wizard makes from state/storepass and keypass.
if command -v base64 >/dev/null; then
  dk="$(mktemp -d)"; mkdir -p "$dk/bin"
  : >"$dk/upload.jks"
  cat >"$dk/bin/gh" <<'STUB'
#!/bin/bash
S="$DK_STATE"
echo "$*" >>"$S/argv.log"
name="$(awk '{print $3}' <<<"$*")"
case "$*" in
  "secret list"*) cat "$S/secrets" 2>/dev/null; exit 0 ;;
  "secret set"*) cat >/dev/null; [ -e "$S/fail.$name" ] && exit 1; grep -qx "$name" "$S/secrets" 2>/dev/null || echo "$name" >>"$S/secrets"; exit 0 ;;
esac
exit 0
STUB
  cat >"$dk/bin/keytool" <<'STUB'
#!/bin/bash
S="$DK_STATE"
case " $* " in
  *" -list "*) [ "$(cat "$S/storepass")" = "${MUVISS_KS_PASS:-}" ] || exit 1; echo "upload, Jan 1, 2026, PrivateKeyEntry,"; exit 0 ;;
  *" -certreq "*) [ "$(cat "$S/keypass")" = "${MUVISS_KEY_PASS:-}" ] && exit 0; exit 1 ;;
esac
exit 1
STUB
  must chmod +x "$dk/bin/gh" "$dk/bin/keytool"
  {
    echo 'REPO=muviss/app'
    echo 'DONE_FILE="$DK_STATE/done"; touch "$DONE_FILE"; KEYSTORE_REPAIR_MARK=keystore-repair-pending'
    sed -n '/^marked()/p;/^mark()/,/^}/p;/^has_secret()/p' "$SCRIPTS/owner-setup.sh"
    sed -n '/^record_clear()/,/^}/p;/^release_keystore_repair_clear()/p;/^check_keystore()/p;/^do_keystore()/,/^}/p' "$SCRIPTS/owner-setup.sh"
    echo 'say() { printf "    %s\n" "$*"; }'
    echo 'if [ "${1:-}" != check ]; then do_keystore; echo "exit=$?"; fi'
    echo 'check_keystore; echo "ready=$?"'
  } >"$dk/harness.sh"
  run_ks() { # $1 = "check" to only ask whether the set is done
    (PATH="$dk/bin:$PATH" DK_STATE="$dk/state" bash "$dk/harness.sh" "$@" 2>&1 <<INPUT
$dk/upload.jks
good
good
INPUT
)
  }
  reset_ks() {
    rm -rf "$dk/state"; mkdir -p "$dk/state"
    printf 'good' >"$dk/state/storepass"; printf 'good' >"$dk/state/keypass"
  }
  all_four() { printf 'KEYSTORE_BASE64\nRELEASE_STORE_PASSWORD\nRELEASE_KEY_ALIAS\nRELEASE_KEY_PASSWORD\n' >"$dk/state/secrets"; }

  reset_ks
  out="$(run_ks)"
  expect_eq "a clean signing set is written and then done" "$(grep -c 'exit=0' <<<"$out")" "1"
  expect_eq "and the set is done afterwards" "$(grep -c 'ready=0' <<<"$out")" "1"
  expect_eq "and all four secrets are stored" "$(wc -l <"$dk/state/secrets" | tr -d ' ')" "4"
  expect_eq "and no record is left behind" "$(cat "$dk/state/done" | grep -c keystore-repair-pending)" "0"

  # the Major: the alias write fails after the store password, with all four names already present (a stale key password)
  reset_ks; all_four
  out="$(run_ks check)"
  expect_eq "all four names with no record are done (the baseline the stale-record case must differ from)" "$(grep -c 'ready=0' <<<"$out")" "1"
  printf 'keystore-repair-pending\n' >"$dk/state/done"
  out="$(run_ks check)"
  expect_eq "a stale record keeps the set not done even with all four names present" "$(grep -c 'ready=1' <<<"$out")" "1"
  reset_ks; all_four
  touch "$dk/state/fail.RELEASE_KEY_ALIAS"
  out="$(run_ks)"
  expect_eq "a failed alias write refuses the set" "$(grep -c 'exit=1' <<<"$out")" "1"
  expect_eq "and the set is not done after the partial write, though all four names are present" "$(grep -c 'ready=1' <<<"$out")" "1"
  expect_eq "and the record is kept for the rerun" "$(cat "$dk/state/done" | grep -c keystore-repair-pending)" "1"
  expect_eq "and the key password is not rewritten by the failed run" "$(grep -c 'secret set RELEASE_KEY_PASSWORD' "$dk/state/argv.log")" "0"
  rm -f "$dk/state/fail.RELEASE_KEY_ALIAS"
  out="$(run_ks)"
  expect_eq "a retry after the partial write rewrites the set" "$(grep -c 'exit=0' <<<"$out")" "1"
  expect_eq "and the retry leaves it done, with the record cleared" "$(grep -c 'ready=0' <<<"$out")" "1"
  expect_eq "and the retry rewrites the key password" "$(grep -c 'secret set RELEASE_KEY_PASSWORD' "$dk/state/argv.log")" "1"

  reset_ks
  mkdir "$dk/state/done"
  all_four
  out="$(run_ks check)"
  expect_eq "an unreadable record is not done, even with all four present (not read as absent)" "$(grep -c 'ready=1' <<<"$out")" "1"
  out="$(run_ks)"
  expect_eq "an unreadable record stops the set before any write" "$(grep -c 'exit=1' <<<"$out")" "1"
  expect_eq "and says the record cannot be read" "$(grep -c 'cannot read' <<<"$out")" "1"
  expect_eq "and nothing is written" "$(grep -c 'secret set' "$dk/state/argv.log")" "0"

  reset_ks
  touch "$dk/state/fail.KEYSTORE_BASE64"
  out="$(run_ks)"
  expect_eq "a failed first write refuses" "$(grep -c 'exit=1' <<<"$out")" "1"
  expect_eq "and the record is kept" "$(cat "$dk/state/done" | grep -c keystore-repair-pending)" "1"
  expect_eq "and no later secret is written" "$(grep -c 'secret set RELEASE_STORE_PASSWORD' "$dk/state/argv.log")" "0"

  reset_ks
  mkdir "$dk/state/done.tmp"
  out="$(run_ks)"
  expect_eq "a record that cannot be cleared after the writes stays open" "$(grep -c 'could not be cleared' <<<"$out")" "1"
  expect_eq "and the set is not done while the record stays" "$(grep -c 'ready=1' <<<"$out")" "1"
  rm -rf "$dk"
fi

# rotate-approver-key.sh reads every page of the rules too, as owner-setup.sh does (#1574 round 3). Lifting the function
# shows the call, not a stub's answer: a one-page read would let a develop rule on page one hide an extra rule on page two.
expect_eq "rotate-approver-key.sh reads every page of the deployment rules" \
  "$(sed -n '/^approver_policies()/,/^}/p' "$SCRIPTS/rotate-approver-key.sh" | grep -c -- '--paginate')" "1"
expect_eq "owner-setup.sh reads every page of the deployment rules" \
  "$(sed -n '/^approver_policies()/,/^}/p' "$SCRIPTS/owner-setup.sh" | grep -c -- '--paginate')" "1"

# owner-setup.sh: the release-and-hotfix ruleset body (#985). The script talks to gh
# on load, so only the JSON producer is lifted out and run.
if command -v jq >/dev/null; then
  eval "$(sed -n '/^ruleset_checks_only()/,/^JSON$/p' "$SCRIPTS/owner-setup.sh")
}"
  body="$(ruleset_checks_only release-and-hotfix '["refs/heads/release/*","refs/heads/hotfix/*"]' '[{"context":"build"}]')"
  expect_eq "release-and-hotfix ruleset targets release/* and hotfix/*" \
    "$(jq -r '.conditions.ref_name.include | join(",")' <<<"$body")" "refs/heads/release/*,refs/heads/hotfix/*"
  expect_eq "release-and-hotfix ruleset has status checks only" \
    "$(jq -r '[.rules[].type] | join(",")' <<<"$body")" "required_status_checks"
  expect_eq "release-and-hotfix ruleset lets admins bypass" \
    "$(jq -r '.bypass_actors[0].actor_type' <<<"$body")" "RepositoryRole"
  expect_eq "owner-setup creates the release-and-hotfix ruleset" \
    "$(grep -c 'ruleset_checks_only release-and-hotfix' "$SCRIPTS/owner-setup.sh")" "1"

  # do_rulesets on a rerun: only the rulesets whose names are missing are POSTed (#985).
  # gh is stubbed: GET prints the existing names, POST records "name:bypass types".
  # SC2034/SC2329: the gh/say/confirm stubs and REPO are read by the eval'd do_rulesets.
  # shellcheck disable=SC2034,SC2329
  rulesets_posted() { # existing-names app-id (empty = unset) -> POSTs, comma-joined
    (
      REPO=owner/repo
      EXISTING="$1"
      APP_ID="$2"
      POSTED="$(mktemp)"
      gh() {
        if [ "$1 $2" = "variable get" ]; then [ -n "$APP_ID" ] && echo "$APP_ID"; return 0; fi
        if [[ " $* " == *" -X POST "* ]]; then
          jq -r '.name + ":" + ([.bypass_actors[].actor_type] | join("+"))' >>"$POSTED"
          return 0
        fi
        printf '%s\n' "$EXISTING"
      }
      say() { :; }
      confirm() { return 0; }
      eval "$(sed -n '/^ruleset_branch()/,/^# --- 6\./p' "$SCRIPTS/owner-setup.sh")"
      do_rulesets >/dev/null 2>&1
      paste -sd, "$POSTED"
      rm -f "$POSTED"
    )
  }
  posted_names() { local item; for item in ${1//,/ }; do echo "${item%%:*}"; done | paste -sd, -; }
  out="$(rulesets_posted "$(printf 'main\ndevelop\nrelease-tags')" 4242)"
  expect_eq "rerun with main, develop and release-tags present posts only release-and-hotfix" \
    "$(posted_names "$out")" "release-and-hotfix"
  expect_eq "rerun posts release-and-hotfix with the admin role as its only bypass actor" \
    "$out" "release-and-hotfix:RepositoryRole"
  expect_eq "rerun with only main present posts the other three" \
    "$(posted_names "$(rulesets_posted "main" 4242)")" "develop,release-and-hotfix,release-tags"
  expect_eq "first run with no rulesets posts all four" \
    "$(posted_names "$(rulesets_posted "" 4242)")" "main,develop,release-and-hotfix,release-tags"
  expect_eq "rerun with all four present posts nothing" \
    "$(rulesets_posted "$(printf 'main\ndevelop\nrelease-and-hotfix\nrelease-tags')" 4242)" ""
fi


# update-verification.sh names failed tasks: a test task only warns, anything else fails the leg (#880).
log="$(mktemp)"
printf '> Task :core:foo:jvmTest FAILED\n' >"$log"
out="$(UPDATE_VERIFICATION_CLASSIFY_ONLY="$log" "$SCRIPTS/../gradle/update-verification.sh" 2>&1)"; status=$?
expect_eq "a failed test task only warns" "$status" "0"
expect_eq "the warning names the test task" "$(grep -c '::warning::.*:core:foo:jvmTest' <<<"$out")" "1"
printf '> Task :core:foo:jvmTest FAILED\n> Task :app:webApp:wasmJsProductionSync FAILED\n' >"$log"
out="$(UPDATE_VERIFICATION_CLASSIFY_ONLY="$log" "$SCRIPTS/../gradle/update-verification.sh" 2>&1)"; status=$?
expect_eq "a failed non-test task fails the leg" "$status" "1"
expect_eq "the error names the build task" "$(grep -c '::error::.*wasmJsProductionSync' <<<"$out")" "1"
# A nonzero exit must be explained by a named failure (#880 review). The exit status comes from UPDATE_VERIFICATION_CLASSIFY_STATUS.
cat >"$log" <<'LOG'
> Task :core:foo:jvmTest FAILED

FAILURE: Build failed with an exception.

* What went wrong:
Execution failed for task ':core:foo:jvmTest'.
> There were failing tests.
LOG
out="$(UPDATE_VERIFICATION_CLASSIFY_ONLY="$log" UPDATE_VERIFICATION_CLASSIFY_STATUS=1 "$SCRIPTS/../gradle/update-verification.sh" 2>&1)"; status=$?
expect_eq "a test-failure-only nonzero exit still only warns" "$status" "0"
expect_eq "and names the test task in the warning" "$(grep -c '::warning::.*:core:foo:jvmTest' <<<"$out")" "1"
cat >"$log" <<'LOG'
> Task :core:foo:jvmTest FAILED

FAILURE: Build failed with an exception.

* What went wrong:
Gradle build daemon disappeared unexpectedly (this is usually caused by exceeding available memory).
LOG
out="$(UPDATE_VERIFICATION_CLASSIFY_ONLY="$log" UPDATE_VERIFICATION_CLASSIFY_STATUS=1 "$SCRIPTS/../gradle/update-verification.sh" 2>&1)"; status=$?
expect_eq "a test failure plus an unexplained nonzero exit fails the leg" "$status" "1"
expect_eq "and says no failed task explains it" "$(grep -c '::error::gradle exited 1 and no failed task explains it' <<<"$out")" "1"
cat >"$log" <<'LOG'
> Task :app:webApp:wasmJsProductionSync FAILED
> Task :core:foo:jvmTest FAILED

FAILURE: Build failed with an exception.

* What went wrong:
Execution failed for task ':app:webApp:wasmJsProductionSync'.
> Process 'command node' finished with non-zero exit value 1
LOG
out="$(UPDATE_VERIFICATION_CLASSIFY_ONLY="$log" UPDATE_VERIFICATION_CLASSIFY_STATUS=1 "$SCRIPTS/../gradle/update-verification.sh" 2>&1)"; status=$?
expect_eq "a non-test failure with a test failure fails the leg" "$status" "1"
expect_eq "the build task is the one named as an error" "$(grep -c '::error::build tasks failed.*wasmJsProductionSync' <<<"$out")" "1"
printf '> Task :core:foo:jvmTest FAILED\n' >"$log"
out="$(UPDATE_VERIFICATION_CLASSIFY_ONLY="$log" UPDATE_VERIFICATION_CLASSIFY_STATUS=1 "$SCRIPTS/../gradle/update-verification.sh" 2>&1)"; status=$?
expect_eq "a test FAILED line with no explaining cause fails the leg" "$status" "1"
# Both calls above are classify-only: they read a log and never write gradle/verification-metadata.xml,
# so nothing needs restoring. A checkout of that path would discard a developer's unstaged edits.

# A Maven repository answering 429 disables itself for the rest of the build (#1211): one more run, no more.
fake="$(mktemp)"; calls="$(mktemp)"
cat >"$fake" <<'FAKE'
#!/usr/bin/env bash
echo run >>"$FAKE_CALLS"
[ "$(wc -l <"$FAKE_CALLS")" -gt "$FAKE_FAILURES" ] && exit 0
printf '> Task :app:desktopApp:checkRuntime FAILED\n> %s\n' "$FAKE_ERROR"
exit 1
FAKE
chmod +x "$fake"
retry_run() { # <failing runs> <error line>
  : >"$calls"
  out="$(UPDATE_VERIFICATION_GRADLEW="$fake" UPDATE_VERIFICATION_RETRY_DELAY=0 FAKE_CALLS="$calls" FAKE_FAILURES="$1" FAKE_ERROR="$2" "$SCRIPTS/../gradle/update-verification.sh" 2>&1)"; status=$?
}
retry_run 1 "Received status code 429 from server: Too Many Requests"
expect_eq "a 429 is retried and the second run decides" "$status" "0"
expect_eq "after one 429 gradle ran twice" "$(grep -c run "$calls")" "2"
retry_run 9 "Received status code 429 from server: Too Many Requests"
expect_eq "a 429 that stays fails the leg" "$status" "1"
expect_eq "a 429 that stays is retried only once" "$(grep -c run "$calls")" "2"
retry_run 9 "Compilation error. See log for more details"
expect_eq "any other failure is not retried" "$(grep -c run "$calls")" "1"
rm -f "$fake" "$calls"
echo "forward-approve.sh (#573)"
# The automatic approval of a forward PR: it is approved and merged only when
# it is provably the fix already merged. Real git objects; the GitHub reads go
# to a fake gh that prints FA_ORIG (the original PR) and FA_REVIEWS.
APP_EMAIL="1+release-app[bot]@users.noreply.github.com"
fw="$(new_repo)"
rev() { git -C "$fw" rev-parse "$1"; }
put() { printf "$2" >"$fw/$1"; git -C "$fw" add -- "$1"; }
ctl() { GIT_AUTHOR_EMAIL="$APP_EMAIL" GIT_COMMITTER_EMAIL="$APP_EMAIL" git -C "$fw" "$@"; }
put f.txt 'a\nb\nc\nd\ne\n'; git -C "$fw" commit -q -m "chore: init"; D0="$(rev HEAD)"
git -C "$fw" switch -q -c release/1.0.0
put f.txt 'a\nb fixed\nc\nd\ne\n'; git -C "$fw" commit -q -m "fix: b"; O="$(rev HEAD)"
git -C "$fw" switch -q -c side2 "$D0"
put f.txt 'a\nb\nc\nd\ne fixed\n'; git -C "$fw" commit -q -m "fix: e"
git -C "$fw" switch -q release/1.0.0; git -C "$fw" merge -q --no-ff side2 -m "Merge side2"; M="$(rev HEAD)"
git -C "$fw" switch -q -c develop "$D0" 2>/dev/null || git -C "$fw" switch -q develop
put f.txt 'x\na\nb\nc\nd\ne\n'; git -C "$fw" commit -q -m "feat: x"; D1="$(rev HEAD)"
git -C "$fw" switch -q --detach "$D1"
ctl cherry-pick "$O" >/dev/null 2>&1; C1="$(rev HEAD)"
git -C "$fw" switch -q --detach "$D1"; ctl cherry-pick -m 1 "$M" >/dev/null 2>&1; CM="$(rev HEAD)"
# A forward commit made by a person (default identity), same change.
git -C "$fw" switch -q --detach "$D1"; git -C "$fw" cherry-pick "$O" >/dev/null 2>&1; C_id="$(rev HEAD)"
# A person's extra commit on top of the forward commit.
git -C "$fw" switch -q --detach "$C1"; put g.txt 'hand\n'; git -C "$fw" commit -q -m "fix: hand edit"; C_extra="$(rev HEAD)"
# One commit as the App, but a different tree from the original's change.
git -C "$fw" switch -q --detach "$D1"; put f.txt 'x\na\nb fixed\nc\nd\ne fixed\nz\n'; ctl commit -q -am "forward"; C_tree="$(rev HEAD)"
# An empty forward commit as the App.
git -C "$fw" switch -q --detach "$D1"; ctl commit -q --allow-empty -m "forward"; C_empty="$(rev HEAD)"
# A develop that changed the same line: the original conflicts there.
git -C "$fw" switch -q --detach "$D1"; put f.txt 'x\na\nb other\nc\nd\ne\n'; git -C "$fw" commit -q -m "feat: other"; D2="$(rev HEAD)"
put f.txt 'x\na\nb other\nc\nd\ne fixed\n'; ctl commit -q -am "forward"; C_conflict="$(rev HEAD)"
git -C "$fw" switch -q --detach "$D1"

orig_json() { # merge sha, base ref, merged?, login
  printf '{"merged_at":%s,"base":{"ref":"%s"},"user":{"login":"%s"},"merge_commit_sha":"%s"}' \
    "$([ "${3:-yes}" = yes ] && echo '"2026-11-01T00:00:00Z"' || echo null)" "${2:-release/1.0.0}" "${4:-alice}" "$1"
}
OK_ORIG="$(orig_json "$O")"
OK_MERGE="$(orig_json "$M")"
fdbin="$(mktemp -d)"
cat >"$fdbin/gh" <<'FAKEGH'
#!/bin/bash
case "$*" in
  *"/reviews"*)
    # The real --jq filter runs on the fake reviews, so the author rule is exercised.
    expr=""; prev=""
    for a in "$@"; do [ "$prev" = --jq ] && expr="$a"; prev="$a"; done
    printf '%s' "${FA_REVIEWS:-[]}" | jq -r "$expr" ;;
  "api "*) printf '%s' "${FA_ORIG:-}" ;;
esac
exit 0
FAKEGH
chmod +x "$fdbin/gh"
# fdecide HEAD_REF BASE_REF AUTHOR SAME_REPO HEAD_SHA TESTED_SHA ORIG_JSON REVIEWS_JSON
rv() { printf '[{"id":%s,"state":"%s","user":{"login":"%s","type":"%s"}}]' "$1" "$2" "$3" "$4"; }
R_OK="$(rv 1 APPROVED juanjecilla User)"
R_CR="$(rv 1 APPROVED 'coderabbitai[bot]' Bot)"
R_BOB="$(rv 1 APPROVED bob User)"
R_SELF="$(rv 1 APPROVED alice User)"
R_NONE='[]'
R_CHANGED='[{"id":1,"state":"APPROVED","user":{"login":"juanjecilla","type":"User"}},{"id":2,"state":"CHANGES_REQUESTED","user":{"login":"juanjecilla","type":"User"}}]'
R_DISMISSED='[{"id":1,"state":"DISMISSED","user":{"login":"juanjecilla","type":"User"}}]'
R_CR_COMMENTED='[{"id":1,"state":"APPROVED","user":{"login":"coderabbitai[bot]","type":"Bot"}},{"id":2,"state":"COMMENTED","user":{"login":"coderabbitai[bot]","type":"Bot"}}]'
R_BOTH='[{"id":1,"state":"APPROVED","user":{"login":"juanjecilla","type":"User"}},{"id":2,"state":"APPROVED","user":{"login":"bob","type":"User"}}]'
R_LOOKALIKE_LOGIN="$(rv 1 APPROVED juanjecilla2 User)"
R_LOOKALIKE_BOT="$(rv 1 APPROVED 'juanjecilla[bot]' Bot)"
R_CR_AS_USER="$(rv 1 APPROVED 'coderabbitai[bot]' User)"
R_CR_NO_SUFFIX="$(rv 1 APPROVED coderabbitai Bot)"
R_PREFIX_BOT="$(rv 1 APPROVED 'xcoderabbitai[bot]' Bot)"
fdecide() {
  (cd "$fw" && HEAD_REF="$1" BASE_REF="$2" AUTHOR="$3" SAME_REPO="$4" HEAD_SHA="$5" TESTED_SHA="$6" \
    APP_LOGIN=app/release-app APP_EMAIL="$APP_EMAIL" GH_REPO=muviss/test REPO_OWNER=juanjecilla FA_ORIG="$7" FA_REVIEWS="$8" \
    PATH="$fdbin:$PATH" "$SCRIPTS/forward-approve.sh" decide 2>/dev/null)
}
FB=forward/pr-7-to-develop
base_at() { git -C "$fw" update-ref refs/remotes/origin/develop "$1"; git -C "$fw" update-ref refs/remotes/origin/release/1.0.0 "$O"; }
base_at "$D1"
expect_eq "an untouched forward commit merges" "$(fdecide $FB develop app/release-app true "$C1" "$C1" "$OK_ORIG" "$R_OK")" "merge"
expect_eq "a forward of a merge commit merges (first parent)" \
  "$(fdecide $FB develop app/release-app true "$CM" "$CM" "$OK_MERGE" "$R_OK")" "merge"
expect_eq "a PR a person opened is not forwarded by this" \
  "$(fdecide $FB develop alice true "$C1" "$C1" "$OK_ORIG" "$R_OK" | cut -d: -f1)" "hold"
expect_eq "a fork's forward branch is not approved" \
  "$(fdecide $FB develop app/release-app false "$C1" "$C1" "$OK_ORIG" "$R_OK" | cut -d: -f1)" "hold"
expect_eq "a head moved since CI ran on it waits" \
  "$(fdecide $FB develop app/release-app true "$C_extra" "$C1" "$OK_ORIG" "$R_OK" | cut -d: -f1)" "hold"
expect_eq "a forward into a branch other than its target waits" \
  "$(fdecide $FB release/1.0.0 app/release-app true "$C1" "$C1" "$OK_ORIG" "$R_OK" | cut -d: -f1)" "hold"
expect_eq "a branch that is not a forward branch is ignored" \
  "$(fdecide feat/x develop app/release-app true "$C1" "$C1" "$OK_ORIG" "$R_OK" | cut -d: -f1)" "ignore"
expect_eq "a forward to a release line that is not the base is held" \
  "$(fdecide forward/pr-7-to-release-1.1.0 develop app/release-app true "$C1" "$C1" "$OK_ORIG" "$R_OK" | cut -d: -f1)" "hold"
expect_eq "an original that is not merged waits" \
  "$(fdecide $FB develop app/release-app true "$C1" "$C1" "$(orig_json "$O" release/1.0.0 no)" "$R_OK" | cut -d: -f1)" "hold"
expect_eq "an original into develop is not a release fix" \
  "$(fdecide $FB develop app/release-app true "$C1" "$C1" "$(orig_json "$O" develop)" "$R_OK" | cut -d: -f1)" "hold"
expect_eq "an original a bot opened waits" \
  "$(fdecide $FB develop app/release-app true "$C1" "$C1" "$(orig_json "$O" release/1.0.0 yes release-app[bot])" "$R_OK" | cut -d: -f1)" "hold"
expect_eq "an original whose only approval is its author's waits" \
  "$(fdecide $FB develop app/release-app true "$C1" "$C1" "$OK_ORIG" "$R_SELF" | cut -d: -f1)" "hold"
expect_eq "an approval by another human alone waits" \
  "$(fdecide $FB develop app/release-app true "$C1" "$C1" "$OK_ORIG" "$R_BOB" | cut -d: -f1)" "hold"
expect_eq "the owner and another human both approving waits" \
  "$(fdecide $FB develop app/release-app true "$C1" "$C1" "$OK_ORIG" "$R_BOTH" | cut -d: -f1)" "hold"
expect_eq "a look-alike login (owner prefix) does not count" \
  "$(fdecide $FB develop app/release-app true "$C1" "$C1" "$OK_ORIG" "$R_LOOKALIKE_LOGIN" | cut -d: -f1)" "hold"
expect_eq "a look-alike bot named after the owner does not count" \
  "$(fdecide $FB develop app/release-app true "$C1" "$C1" "$OK_ORIG" "$R_LOOKALIKE_BOT" | cut -d: -f1)" "hold"
expect_eq "CodeRabbit's login as a User does not count" \
  "$(fdecide $FB develop app/release-app true "$C1" "$C1" "$OK_ORIG" "$R_CR_AS_USER" | cut -d: -f1)" "hold"
expect_eq "a CodeRabbit login without the bot suffix does not count" \
  "$(fdecide $FB develop app/release-app true "$C1" "$C1" "$OK_ORIG" "$R_CR_NO_SUFFIX" | cut -d: -f1)" "hold"
expect_eq "a bot whose login only ends in CodeRabbit's does not count" \
  "$(fdecide $FB develop app/release-app true "$C1" "$C1" "$OK_ORIG" "$R_PREFIX_BOT" | cut -d: -f1)" "hold"
expect_eq "an owner approval changed later by request is void" \
  "$(fdecide $FB develop app/release-app true "$C1" "$C1" "$OK_ORIG" "$R_CHANGED" | cut -d: -f1)" "hold"
expect_eq "an owner approval that was dismissed is void" \
  "$(fdecide $FB develop app/release-app true "$C1" "$C1" "$OK_ORIG" "$R_DISMISSED" | cut -d: -f1)" "hold"
expect_eq "an owner approval merges" "$(fdecide $FB develop app/release-app true "$C1" "$C1" "$OK_ORIG" "$R_OK")" "merge"
expect_eq "a CodeRabbit approval merges" "$(fdecide $FB develop app/release-app true "$C1" "$C1" "$OK_ORIG" "$R_CR")" "merge"
expect_eq "a later comment does not void a CodeRabbit approval" \
  "$(fdecide $FB develop app/release-app true "$C1" "$C1" "$OK_ORIG" "$R_CR_COMMENTED")" "merge"
expect_eq "an original with no standing approval waits" \
  "$(fdecide $FB develop app/release-app true "$C1" "$C1" "$OK_ORIG" "$R_NONE" | cut -d: -f1)" "hold"
expect_eq "a forward branch with a person's commit on top waits" \
  "$(fdecide $FB develop app/release-app true "$C_extra" "$C_extra" "$OK_ORIG" "$R_OK" | cut -d: -f1)" "hold"
expect_eq "a forward commit that is not the original's change waits" \
  "$(fdecide $FB develop app/release-app true "$C_tree" "$C_tree" "$OK_ORIG" "$R_OK" | cut -d: -f1)" "hold"
expect_eq "an empty forward commit waits" \
  "$(fdecide $FB develop app/release-app true "$C_empty" "$C_empty" "$OK_ORIG" "$R_OK" | cut -d: -f1)" "hold"
expect_eq "a forward commit a person made waits" \
  "$(fdecide $FB develop app/release-app true "$C_id" "$C_id" "$OK_ORIG" "$R_OK" | cut -d: -f1)" "hold"
base_at "$D2"
expect_eq "a forward that would need conflict resolution waits" \
  "$(fdecide $FB develop app/release-app true "$C_conflict" "$C_conflict" "$OK_ORIG" "$R_OK" | cut -d: -f1)" "hold"
base_at "$D1"
# A forward commit whose parent is not on the base: the branch carries two commits beyond it.
git -C "$fw" switch -q --detach "$D0"; git -C "$fw" switch -q -c side3; put h.txt 'side\n'; git -C "$fw" commit -q -m "side"; S3="$(rev HEAD)"
ctl cherry-pick -n "$O" >/dev/null 2>&1; ctl commit -q -m "forward off side" >/dev/null 2>&1; C_side="$(rev HEAD)"
git -C "$fw" switch -q --detach "$D1"
expect_eq "a forward whose parent is not on the base waits" \
  "$(fdecide $FB develop app/release-app true "$C_side" "$C_side" "$OK_ORIG" "$R_OK" | cut -d: -f1)" "hold"
expect_eq "an original that cannot be read waits" "$(fdecide $FB develop app/release-app true "$C1" "$C1" "" "$R_OK" | cut -d: -f1)" "hold"

echo "forward-approve.sh release notes (#1209)"
# forward-fix.sh drops another version's release notes on a newer line, and takes
# the picked side of a delete/modify conflict on a note. The verifier must agree
# with it, and hold every other difference. Real git objects, as above.
nw="$(new_repo)"
git -C "$nw" config rerere.enabled false
nrev() { git -C "$nw" rev-parse "$1"; }
nput() { mkdir -p "$nw/$(dirname "$1")"; printf '%b' "$2" >"$nw/$1"; git -C "$nw" add -- "$1"; }
nctl() { GIT_AUTHOR_EMAIL="$APP_EMAIL" GIT_COMMITTER_EMAIL="$APP_EMAIL" git -C "$nw" "$@"; }
nsw() { git -C "$nw" switch -q --detach "$1"; }
nref() { git -C "$nw" update-ref "refs/remotes/origin/$1" "$2"; }
# Stage PICK on TARGET (conflicts included) and seal it as the App, keeping PICK's author.
nstage() { nsw "$1"; nctl cherry-pick -n "$2" >/dev/null 2>&1 || true; }
nseal() { nctl commit -q --allow-empty -C "$1"; }
# ndecide HEAD_REF BASE_REF HEAD_SHA ORIGINAL_SHA, against the refs set by nref.
ndecide() {
  (cd "$nw" && HEAD_REF="$1" BASE_REF="$2" AUTHOR=app/release-app SAME_REPO=true HEAD_SHA="$3" TESTED_SHA="$3" \
    APP_LOGIN=app/release-app APP_EMAIL="$APP_EMAIL" GH_REPO=muviss/test REPO_OWNER=juanjecilla \
    FA_ORIG="$(orig_json "$4")" FA_REVIEWS="$R_OK" PATH="$fdbin:$PATH" "$SCRIPTS/forward-approve.sh" decide 2>/dev/null)
}
N1=fastlane/release-notes/v1.0.0/en-US.txt
N2=fastlane/release-notes/v1.1.0/en-US.txt
L=docs/changelog/1.0.0.txt
X='x\na\nb\nc\nd\ne\n'
nput f.txt 'a\nb\nc\nd\ne\n'; nput "$N1" 'Notes one.\n'; nput "$N2" 'Notes two.\n'; nput "$L" 'Plain one.\n'
git -C "$nw" commit -q -m "chore: init"; B0="$(nrev HEAD)"
# The originals, merged into a release branch: O1 changes code and the 1.0.0 note,
# O2 code and the 1.1.0 note, O4 a plain file that looks like a changelog.
nsw "$B0"; nput f.txt 'a\nb fixed\nc\nd\ne\n'; nput "$N1" 'Notes one fixed.\n'; git -C "$nw" commit -q -m "fix: b"; O1="$(nrev HEAD)"
nsw "$B0"; nput f.txt 'a\nb\nc\nd\ne fixed\n'; nput "$N2" 'Notes two fixed.\n'; git -C "$nw" commit -q -m "fix: e"; O2="$(nrev HEAD)"
nsw "$B0"; nput "$L" 'Plain one fixed.\n'; git -C "$nw" commit -q -m "fix: plain"; O4="$(nrev HEAD)"
# The targets the forwards go to.
nsw "$B0"; nput f.txt "$X"; git -C "$nw" commit -q -m "feat: x"; R1="$(nrev HEAD)"
nsw "$B0"; nput f.txt "$X"; nput "$N1" 'Notes one target.\n'; git -C "$nw" commit -q -m "feat: r1 note"; R1B="$(nrev HEAD)"
nsw "$B0"; nput f.txt "$X"; git -C "$nw" rm -q -- "$N1"; git -C "$nw" commit -q -m "feat: r1 no 1.0.0 note"; R1C="$(nrev HEAD)"
nsw "$B0"; nput f.txt "$X"; git -C "$nw" rm -q -- "$N2"; git -C "$nw" commit -q -m "feat: r1 no 1.1.0 note"; R1D="$(nrev HEAD)"
nsw "$B0"; nput f.txt "$X"; nput "$N2" 'Notes two target.\n'; git -C "$nw" commit -q -m "feat: r1 own note"; R1F="$(nrev HEAD)"
nsw "$B0"; nput f.txt 'a\nb other\nc\nd\ne\n'; nput "$N1" 'Notes one target.\n'; git -C "$nw" commit -q -m "feat: other b"; R1G="$(nrev HEAD)"
nsw "$B0"; git -C "$nw" rm -q -- f.txt; git -C "$nw" commit -q -m "feat: no f"; R1E="$(nrev HEAD)"
nsw "$B0"; git -C "$nw" rm -q -- "$N1"; git -C "$nw" commit -q -m "feat: develop has no 1.0.0 note"; D1="$(nrev HEAD)"
# release/1.1.0 is R1. The forwards below are what forward-fix.sh commits, then variants of them.
nref release/1.1.0 "$R1"
nstage "$R1" "$O1"; nctl checkout -q "$R1" -- "$N1"; nseal "$O1"; F1="$(nrev HEAD)"
nstage "$R1" "$O1"; nseal "$O1"; FKEEP="$(nrev HEAD)"
nsw "$FKEEP"; nctl checkout -q "$R1" -- f.txt; nctl commit -q --amend --no-edit; FNOCODE="$(nrev HEAD)"
nsw "$F1"; nput "$N1" 'Hand edit.\n'; nctl commit -q --amend --no-edit; FWRONG="$(nrev HEAD)"
nsw "$F1"; nput extra.txt 'extra\n'; nctl commit -q --amend --no-edit; FEXTRA="$(nrev HEAD)"
nstage "$R1" "$O2"; nseal "$O2"; F6="$(nrev HEAD)"
nstage "$R1" "$O2"; nctl checkout -q "$R1" -- "$N2"; nseal "$O2"; FN5="$(nrev HEAD)"
nstage "$R1" "$O4"; nctl checkout -q "$R1" -- "$L"; nseal "$O4"; FLIKE="$(nrev HEAD)"
nstage "$R1B" "$O1"; nctl checkout -q --ours -- "$N1"; nctl add -- "$N1"; nseal "$O1"; F2="$(nrev HEAD)"
nstage "$R1C" "$O1"; nctl rm -q -- "$N1"; nseal "$O1"; F3="$(nrev HEAD)"
nstage "$R1D" "$O2"; nctl checkout -q --theirs -- "$N2"; nctl add -- "$N2"; nseal "$O2"; F5="$(nrev HEAD)"
nstage "$R1F" "$O2"; nctl checkout -q --ours -- "$N2"; nctl add -- "$N2"; nseal "$O2"; FUU_SAME="$(nrev HEAD)"
nstage "$R1G" "$O1"; nctl checkout -q --ours -- f.txt "$N1"; nctl add -- f.txt "$N1"; nseal "$O1"; FUU_CODE="$(nrev HEAD)"
nstage "$R1E" "$O1"; nctl rm -q -- f.txt; nctl checkout -q "$R1E" -- "$N1"; nseal "$O1"; FDU_CODE="$(nrev HEAD)"
nstage "$D1" "$O1"; nctl checkout -q --theirs -- "$N1"; nctl add -- "$N1"; nseal "$O1"; FDU_DEV="$(nrev HEAD)"
nstage "$D1" "$O1"; nctl rm -q -- "$N1"; nseal "$O1"; FDU_DEV_DROP="$(nrev HEAD)"

# Positives: the forward is the original's change, with the notes as forward-fix.sh leaves them.
expect_eq "a notes-carrying forward into a newer release line merges without the other version's note" \
  "$(ndecide forward/pr-1-to-release-1.1.0 release/1.1.0 "$F1" "$O1")" "merge"
expect_eq "another version's note edited on the target is kept as the target has it (a conflict)" \
  "$(nref release/1.1.0 "$R1B"; ndecide forward/pr-1-to-release-1.1.0 release/1.1.0 "$F2" "$O1")" "merge"
expect_eq "another version's note the target deleted stays deleted" \
  "$(nref release/1.1.0 "$R1C"; ndecide forward/pr-1-to-release-1.1.0 release/1.1.0 "$F3" "$O1")" "merge"
expect_eq "a note the target deleted (develop never had it) takes the picked side" \
  "$(nref develop "$D1"; ndecide forward/pr-1-to-develop develop "$FDU_DEV" "$O1")" "merge"
expect_eq "the same-version note the target deleted takes the picked side" \
  "$(nref release/1.1.0 "$R1D"; ndecide forward/pr-2-to-release-1.1.0 release/1.1.0 "$F5" "$O2")" "merge"
expect_eq "the same-version note is kept on its own line" \
  "$(nref release/1.1.0 "$R1"; ndecide forward/pr-2-to-release-1.1.0 release/1.1.0 "$F6" "$O2")" "merge"
expect_eq "develop takes every version's note, so the plain forward merges" \
  "$(nref develop "$R1"; ndecide forward/pr-1-to-develop develop "$FKEEP" "$O1")" "merge"

# Holds: a forward that differs from the rules, in any other way, still waits.
nref release/1.1.0 "$R1"
expect_eq "a forward that keeps another version's note on a newer line waits" \
  "$(ndecide forward/pr-1-to-release-1.1.0 release/1.1.0 "$FKEEP" "$O1" | cut -d: -f1)" "hold"
expect_eq "a forward that drops the code change and keeps the note waits" \
  "$(ndecide forward/pr-1-to-release-1.1.0 release/1.1.0 "$FNOCODE" "$O1" | cut -d: -f1)" "hold"
expect_eq "a forward whose note a person edited waits" \
  "$(ndecide forward/pr-1-to-release-1.1.0 release/1.1.0 "$FWRONG" "$O1" | cut -d: -f1)" "hold"
expect_eq "a forward with an extra file beside the notes waits" \
  "$(ndecide forward/pr-1-to-release-1.1.0 release/1.1.0 "$FEXTRA" "$O1" | cut -d: -f1)" "hold"
expect_eq "the same-version note dropped from a forward waits" \
  "$(ndecide forward/pr-2-to-release-1.1.0 release/1.1.0 "$FN5" "$O2" | cut -d: -f1)" "hold"
expect_eq "a changelog-like file that is not a release note is not dropped" \
  "$(ndecide forward/pr-4-to-release-1.1.0 release/1.1.0 "$FLIKE" "$O4" | cut -d: -f1)" "hold"
expect_eq "a same-version note both sides changed still waits" \
  "$(nref release/1.1.0 "$R1F"; ndecide forward/pr-2-to-release-1.1.0 release/1.1.0 "$FUU_SAME" "$O2" | cut -d: -f1)" "hold"
expect_eq "another version's note conflicting beside a code conflict waits" \
  "$(nref release/1.1.0 "$R1G"; ndecide forward/pr-1-to-release-1.1.0 release/1.1.0 "$FUU_CODE" "$O1" | cut -d: -f1)" "hold"
expect_eq "a code file the target deleted (delete/modify) waits" \
  "$(nref release/1.1.0 "$R1E"; ndecide forward/pr-1-to-release-1.1.0 release/1.1.0 "$FDU_CODE" "$O1" | cut -d: -f1)" "hold"
expect_eq "a develop note the forward dropped instead of taking the picked side waits" \
  "$(nref develop "$D1"; ndecide forward/pr-1-to-develop develop "$FDU_DEV_DROP" "$O1" | cut -d: -f1)" "hold"

# Review on #1558, round 17: another version's note whose name git C-quotes (a double quote) is dropped from the
# expected tree too, as forward-fix.sh now drops it. A forward that keeps it still waits.
QN='fastlane/release-notes/v1.0.0/a"b.txt'
nsw "$B0"; nput f.txt 'a\nb\nc fixed\nd\ne\n'; nput "$QN" 'Quoted one.\n'; git -C "$nw" commit -q -m "fix: c"; OQ="$(nrev HEAD)"
nstage "$R1" "$OQ"; nctl rm -q -f -- "$QN"; nseal "$OQ"; FQ="$(nrev HEAD)"
nstage "$R1" "$OQ"; nseal "$OQ"; FQKEEP="$(nrev HEAD)"
nref release/1.1.0 "$R1"
expect_eq "a forward that drops a quoted other-version note merges" \
  "$(ndecide forward/pr-5-to-release-1.1.0 release/1.1.0 "$FQ" "$OQ")" "merge"
expect_eq "a forward that keeps a quoted other-version note waits" \
  "$(ndecide forward/pr-5-to-release-1.1.0 release/1.1.0 "$FQKEEP" "$OQ" | cut -d: -f1)" "hold"

# Review on #1558, round 29 (#1628): the same quoted note in a CONFLICT (both sides changed it) is settled to the
# target's side, as forward-fix.sh settles it. The conflicted paths are read NUL-separated: a line list C-quotes
# the name, which no note rule recognised, so the clean code forward forward-fix.sh opened was held.
nsw "$B0"; nput "$QN" 'Quoted.\n'; git -C "$nw" commit -q -m "chore: a quoted note"; BQ="$(nrev HEAD)"
nput f.txt "$X"; nput "$QN" 'Quoted target.\n'; git -C "$nw" commit -q -m "feat: x, quoted note edited"; RQ="$(nrev HEAD)"
nsw "$BQ"; nput f.txt 'a\nb\nc fixed\nd\ne\n'; nput "$QN" 'Quoted fixed.\n'; git -C "$nw" commit -q -m "fix: c and the quoted note"; OQC="$(nrev HEAD)"
nstage "$RQ" "$OQC"; nctl checkout -q --ours -- "$QN"; nctl add -- "$QN"; nseal "$OQC"; FQC="$(nrev HEAD)"
nstage "$RQ" "$OQC"; nctl checkout -q --theirs -- "$QN"; nctl add -- "$QN"; nseal "$OQC"; FQCKEEP="$(nrev HEAD)"
nref release/1.1.0 "$RQ"
expect_eq "a forward that settles a conflicted quoted other-version note to the target's side merges" \
  "$(ndecide forward/pr-6-to-release-1.1.0 release/1.1.0 "$FQC" "$OQC")" "merge"
expect_eq "a forward that takes the original's side of a conflicted quoted other-version note waits" \
  "$(ndecide forward/pr-6-to-release-1.1.0 release/1.1.0 "$FQCKEEP" "$OQC" | cut -d: -f1)" "hold"
nref release/1.1.0 "$R1"

# Review on #1558, round 19: an other-version notes directory the original replaced with a file is the target's
# directory again, as forward-fix.sh's checkout leaves it. The expected tree used to get the directory's tree
# entry in its index, which wrote a stray `one"diren-US.txt`, so the forward forward-fix.sh made was held.
# The reverse (a note file the original replaced with a directory) used to stop the verifier outright.
QD='fastlane/release-notes/v1.0.0/one"dir'
nsw "$B0"; nput "$QD/en-US.txt" 'Dir note.\n'; git -C "$nw" commit -q -m "chore: a notes directory"; BD="$(nrev HEAD)"
nput f.txt "$X"; git -C "$nw" commit -q -m "feat: x"; RD="$(nrev HEAD)"
nsw "$BD"; git -C "$nw" rm -q -r -- "$QD"; nput "$QD" 'Now a file.\n'; nput f.txt 'a\nb\nc\nd fixed\ne\n'
git -C "$nw" commit -q -m "fix: d"; OD="$(nrev HEAD)"
nstage "$RD" "$OD"; nctl checkout -q "$RD" -- "$QD"; nctl add -- "$QD"; nseal "$OD"; FD="$(nrev HEAD)"
nstage "$RD" "$OD"; nseal "$OD"; FDKEEP="$(nrev HEAD)"
nref release/1.1.0 "$RD"
expect_eq "a forward that keeps the target's notes directory the original made a file merges" \
  "$(ndecide forward/pr-6-to-release-1.1.0 release/1.1.0 "$FD" "$OD")" "merge"
expect_eq "a forward that takes the original's file over that directory waits" \
  "$(ndecide forward/pr-6-to-release-1.1.0 release/1.1.0 "$FDKEEP" "$OD" | cut -d: -f1)" "hold"
QF='fastlane/release-notes/v1.0.0/two"f'
nsw "$B0"; nput "$QF" 'File note.\n'; git -C "$nw" commit -q -m "chore: a notes file"; BF="$(nrev HEAD)"
nput f.txt "$X"; git -C "$nw" commit -q -m "feat: x"; RF="$(nrev HEAD)"
nsw "$BF"; git -C "$nw" rm -q -- "$QF"; nput "$QF/en-US.txt" 'Now a directory.\n'; nput f.txt 'a\nb\nc\nd fixed\ne\n'
git -C "$nw" commit -q -m "fix: d"; OF="$(nrev HEAD)"
nstage "$RF" "$OF"; nctl checkout -q "$RF" -- "$QF"; nctl add -- "$QF"; nseal "$OF"; FF="$(nrev HEAD)"
nstage "$RF" "$OF"; nseal "$OF"; FFKEEP="$(nrev HEAD)"
nref release/1.1.0 "$RF"
expect_eq "a forward that keeps the target's note file the original made a directory merges" \
  "$(ndecide forward/pr-7-to-release-1.1.0 release/1.1.0 "$FF" "$OF")" "merge"
expect_eq "a forward that takes the original's directory over that file waits" \
  "$(ndecide forward/pr-7-to-release-1.1.0 release/1.1.0 "$FFKEEP" "$OF" | cut -d: -f1)" "hold"
nref release/1.1.0 "$R1"
# Review on #1558, round 20: a changelog stem that ends in a newline is read whole, as forward-fix.sh now reads it. One
# LF, and `1.1.0<LF>` on release/1.1.0, are both another version's changelog, so a forward drops both.
LN="docs/changelog/"$'\n'".md"; LV="docs/changelog/1.1.0"$'\n'".md"
nsw "$B0"; nput f.txt 'a\nb\nc fixed\nd\ne\n'; nput "$LN" 'Stem LF.\n'; nput "$LV" 'Stem 1.1.0 LF.\n'
git -C "$nw" commit -q -m "fix: c"; OL="$(nrev HEAD)"
nstage "$R1" "$OL"; nctl rm -q -f -- "$LN" "$LV"; nseal "$OL"; FL="$(nrev HEAD)"
nstage "$R1" "$OL"; nctl rm -q -f -- "$LN"; nseal "$OL"; FLKEEPV="$(nrev HEAD)"
nstage "$R1" "$OL"; nctl rm -q -f -- "$LV"; nseal "$OL"; FLKEEPN="$(nrev HEAD)"
expect_eq "a forward that drops both newline-stem changelogs merges" \
  "$(ndecide forward/pr-8-to-release-1.1.0 release/1.1.0 "$FL" "$OL")" "merge"
expect_eq "a forward that keeps the line's version-and-LF changelog waits" \
  "$(ndecide forward/pr-8-to-release-1.1.0 release/1.1.0 "$FLKEEPV" "$OL" | cut -d: -f1)" "hold"
expect_eq "a forward that keeps the one-LF changelog waits" \
  "$(ndecide forward/pr-8-to-release-1.1.0 release/1.1.0 "$FLKEEPN" "$OL" | cut -d: -f1)" "hold"
# Review on #1558, round 22: a note put back must not drop a file the original changes. In the first case the target
# has docs/changelog/1.0.0.md as a file and the original made it a directory with nested.md, which is not a note; in
# the second the original made the notes directory v1.0.0 a plain file, which is not a note either. A forward that
# puts the note back (and so drops that file) is what forward-fix.sh used to open clean: it now waits.
CN=docs/changelog/1.0.0.md
nsw "$B0"; nput "$CN" 'Old changelog.\n'; git -C "$nw" commit -q -m "chore: a changelog"; BC="$(nrev HEAD)"
nput f.txt "$X"; git -C "$nw" commit -q -m "feat: x"; RC="$(nrev HEAD)"
nsw "$BC"; git -C "$nw" rm -q -- "$CN"; nput "$CN/nested.md" 'Nested.\n'; nput f.txt 'a\nb\nc\nd fixed\ne\n'
git -C "$nw" commit -q -m "fix: d"; OC="$(nrev HEAD)"
nstage "$RC" "$OC"; nctl checkout -q "$RC" -- "$CN"; nctl add -- "$CN"; nseal "$OC"; FCDROP="$(nrev HEAD)"
nref release/1.1.0 "$RC"
expect_eq "a forward whose restored changelog dropped a nested file waits" \
  "$(ndecide forward/pr-9-to-release-1.1.0 release/1.1.0 "$FCDROP" "$OC")" \
  "hold: putting back another version's note $CN would drop $CN/nested.md, which the original changes"
# Review on #1558, round 25: the same over a gitlink at the changelog path. `cat-file` could not read the gitlink's
# commit, so the check was skipped and take_from put the gitlink back over nested.md: the forward matched and merged.
GN=docs/changelog/1.0.2.md
nsw "$B0"; git -C "$nw" update-index --add --cacheinfo "160000,$(printf '%040d' 3),$GN"; git -C "$nw" commit -q -m "chore: a gitlink changelog"; BG="$(nrev HEAD)"
nput f.txt "$X"; git -C "$nw" commit -q -m "feat: x"; RG="$(nrev HEAD)"
nsw "$BG"; git -C "$nw" rm -q --cached -- "$GN"; rm -rf "${nw:?}/$GN"; nput "$GN/nested.md" 'Nested.\n'; nput f.txt 'a\nb\nc\nd fixed\ne\n'
git -C "$nw" commit -q -m "fix: d"; OG="$(nrev HEAD)"
nstage "$RG" "$OG"; nctl rm -q -r --cached -- "$GN"; nctl update-index --add --cacheinfo "160000,$(printf '%040d' 3),$GN"; nseal "$OG"; FGDROP="$(nrev HEAD)"
nref release/1.1.0 "$RG"
expect_eq "the dropping forward carries the target's gitlink" "$(git -C "$nw" ls-tree "$FGDROP" -- "$GN" | cut -c1-6)" "160000"
expect_eq "a forward whose restored gitlink changelog dropped a nested file waits" \
  "$(ndecide forward/pr-12-to-release-1.1.0 release/1.1.0 "$FGDROP" "$OG")" \
  "hold: putting back another version's note $GN would drop $GN/nested.md, which the original changes"
nsw "$B0"; git -C "$nw" rm -q -- "$N1"; nput fastlane/release-notes/v1.0.0 'Now a file.\n'; nput f.txt 'a\nb\nc\nd fixed\ne\n'
git -C "$nw" commit -q -m "fix: d"; OA="$(nrev HEAD)"
nsw "$B0"; nput f.txt "$X"; git -C "$nw" commit -q -m "feat: x"; RA="$(nrev HEAD)"
nstage "$RA" "$OA"; nctl checkout -q "$RA" -- "$N1"; nctl add -- "$N1"; nseal "$OA"; FADROP="$(nrev HEAD)"
nref release/1.1.0 "$RA"
expect_eq "a forward whose restored note dropped a file at its parent directory waits" \
  "$(ndecide forward/pr-10-to-release-1.1.0 release/1.1.0 "$FADROP" "$OA")" \
  "hold: putting back another version's note $N1 would drop fastlane/release-notes/v1.0.0, which the original changes"
# Review on #1558, round 23: the target has a directory at another version's changelog path, and the original deletes
# its file (not a note) and puts a changelog there. forward-fix.sh now removes the changelog and keeps the deletion;
# the verifier expects exactly that, and holds a forward that brought the directory's file back.
CD2=docs/changelog/1.0.1.md
nsw "$B0"; nput "$CD2/nested.md" 'Nested.\n'; git -C "$nw" commit -q -m "chore: a directory at a changelog path"; BCD="$(nrev HEAD)"
nput f.txt "$X"; git -C "$nw" commit -q -m "feat: x"; RCD="$(nrev HEAD)"
nsw "$BCD"; git -C "$nw" rm -q -r -- "$CD2"; nput "$CD2" 'A changelog.\n'; nput f.txt 'a\nb\nc\nd fixed\ne\n'
git -C "$nw" commit -q -m "fix: d"; OCD="$(nrev HEAD)"
nstage "$RCD" "$OCD"; nctl rm -q -f -- "$CD2"; nseal "$OCD"; FCD="$(nrev HEAD)"
nstage "$RCD" "$OCD"; nctl rm -q -f -- "$CD2"; nctl checkout -q "$RCD" -- "$CD2/nested.md"; nctl add -- "$CD2/nested.md"; nseal "$OCD"; FCDBACK="$(nrev HEAD)"
nref release/1.1.0 "$RCD"
expect_eq "a forward that drops a changelog over a target directory and keeps the deletion merges" \
  "$(ndecide forward/pr-11-to-release-1.1.0 release/1.1.0 "$FCD" "$OCD")" "merge"
expect_eq "a forward that brought the directory's file back waits" \
  "$(ndecide forward/pr-11-to-release-1.1.0 release/1.1.0 "$FCDBACK" "$OCD" | cut -d: -f1)" "hold"
# Review on #1558, round 24: an index lookup that fails with no records holds the forward. Read as "no entry", it let
# the two forwards above that drop a file the original changes match the expected tree and merge.
# ndecide_failing SHIM_BODY ARGS...: ndecide with a git that runs SHIM_BODY first.
ndecide_failing() {
  local shim body="$1" res
  shift
  shim="$(mktemp -d)"
  printf '#!/bin/bash\n%s\nexec "%s" "$@"\n' "$body" "$(command -v git)" >"$shim/git"; chmod +x "$shim/git"
  res="$(fdbin="$shim:$fdbin" ndecide "$@")"
  rm -rf "$shim"
  printf '%s' "$res"
}
nref release/1.1.0 "$RC"
expect_eq "a failed read of what lies under a note holds the forward" \
  "$(ndecide_failing '[[ " $* " == *" ls-files -z "* ]] && exit 1' forward/pr-9-to-release-1.1.0 release/1.1.0 "$FCDROP" "$OC")" \
  "hold: could not read the index under $CN"
nref release/1.1.0 "$RA"
expect_eq "a failed read of a note's parent directory holds the forward" \
  "$(ndecide_failing '[[ " $* " == *" ls-files -z "* && "${*: -1}" != */ ]] && exit 1' forward/pr-10-to-release-1.1.0 release/1.1.0 "$FADROP" "$OA")" \
  "hold: could not read the index at fastlane/release-notes/v1.0.0"
nref release/1.1.0 "$RCD"
expect_eq "a successful read with no retained entry still restores and merges" \
  "$(ndecide_failing ':' forward/pr-11-to-release-1.1.0 release/1.1.0 "$FCD" "$OCD")" "merge"
# #1629: a failed ls-tree listing of the notes is a hold, never a verdict on the wrong tree.
expect_eq "a failed listing of the notes holds the forward (#1629)" \
  "$(ndecide_failing '[[ " $* " == *" ls-tree -r -z "* ]] && exit 1' forward/pr-11-to-release-1.1.0 release/1.1.0 "$FCD" "$OCD")" \
  "hold: could not list the notes of the merged tree or the parent"
nref release/1.1.0 "$R1"
rm -rf "$fdbin" "$nw"

# An ADR both sides amended is a union forward-fix.sh writes, and the approver does not approve it (decision 2026-12-21):
# the release check judges a union differently, so the forward waits for a person even when the union is exact.
au="$(new_repo)"
mkdir -p "$au/docs/adr"; printf 'Title\n\nbody\n' >"$au/docs/adr/0030.md"; git -C "$au" add -A; git -C "$au" commit -q -m "chore: init"; AD0="$(git -C "$au" rev-parse HEAD)"
git -C "$au" switch -q -c side "$AD0"; printf '\n## Amendment A\n\nthe fix\n' >>"$au/docs/adr/0030.md"; git -C "$au" commit -q -am "fix: amendment A"; AS="$(git -C "$au" rev-parse HEAD)"
git -C "$au" switch -q -c release/1.0.0 "$AD0"; git -C "$au" merge -q --no-ff side -m "Merge side"; AM="$(git -C "$au" rev-parse HEAD)"
git -C "$au" switch -q -c develop-tip "$AD0"; printf '\n## Amendment B\n\nthe target\n' >>"$au/docs/adr/0030.md"; git -C "$au" commit -q -am "docs: amendment B"; AD1="$(git -C "$au" rev-parse HEAD)"
git -C "$au" switch -q --detach "$AD1"; git -C "$au" cherry-pick -m 1 "$AM" >/dev/null 2>&1 || true
printf 'Title\n\nbody\n\n## Amendment B\n\nthe target\n\n## Amendment A\n\nthe fix\n' >"$au/docs/adr/0030.md"
git -C "$au" add -A; git -C "$au" -c user.email="$APP_EMAIL" -c user.name=app commit -q -m "forward: the union"; AU_FWD="$(git -C "$au" rev-parse HEAD)"
git -C "$au" update-ref refs/remotes/origin/develop "$AD1"
aubin="$(mktemp -d)"
cat >"$aubin/gh" <<'FAKEGH'
#!/bin/bash
case "$*" in
  *"/reviews"*)
    expr=""; prev=""
    for a in "$@"; do [ "$prev" = --jq ] && expr="$a"; prev="$a"; done
    printf '%s' "${FA_REVIEWS:-[]}" | jq -r "$expr" ;;
  "api "*) printf '%s' "${FA_ORIG:-}" ;;
esac
exit 0
FAKEGH
chmod +x "$aubin/gh"
au_decide() {
  (cd "$au" && HEAD_REF=forward/pr-7-to-develop BASE_REF=develop AUTHOR=app/release-app SAME_REPO=true HEAD_SHA="$AU_FWD" TESTED_SHA="$AU_FWD" \
    APP_LOGIN=app/release-app APP_EMAIL="$APP_EMAIL" GH_REPO=muviss/test REPO_OWNER=juanjecilla FA_ORIG="$(orig_json "$AM")" FA_REVIEWS="$R_OK" \
    PATH="$aubin:$PATH" "$SCRIPTS/forward-approve.sh" decide 2>/dev/null)
}
expect_eq "an exact ADR union of both amendments is held for a person, not merged" "$(au_decide | cut -d: -f1)" "hold"
expect_eq "and the hold names the ADR" "$(au_decide | grep -c 'docs/adr/0030.md')" "1"

echo "release-forward.yml runs the script from the base revision (ci hardening)"
fwd="$REPO_ROOT/.github/workflows/release-forward.yml"
expect_eq "the checkout is the base revision" "$(grep -c 'ref: ${{ github.event.pull_request.base.sha }}' "$fwd")" "1"
expect_eq "no checkout is the merged commit" "$(grep -c 'ref: .*merge_commit_sha' "$fwd")" "0"
expect_eq "the checkout persists no credential" "$(grep -c 'persist-credentials: false' "$fwd")" "1"
expect_eq "the checkout takes no token" "$(grep -c '^ *token: ' "$fwd")" "0"

# The Yarn locks are upgraded before their store checks (#1180). The Intel macOS leg runs only the Wasm
# lane (#1157), then verifies its downloads in a second run without the write flag, because write mode
# keeps a wrong existing checksum without failing.
argsfake="$(mktemp)"; args="$(mktemp)"
cat >"$argsfake" <<'FAKE'
#!/usr/bin/env bash
{ echo "--- call"; printf '%s\n' "$@"; } >>"$FAKE_ARGS"
case " $* " in *" --write-verification-metadata "*) exit 0 ;; esac
exit "${FAKE_VERIFY_STATUS:-0}"
FAKE
chmod +x "$argsfake"
run_lanes() { # <lanes> [verify status] -> the arguments of each gradle call, in "$args"
  : >"$args"
  out="$(UPDATE_VERIFICATION_GRADLEW="$argsfake" FAKE_ARGS="$args" FAKE_VERIFY_STATUS="${2:-0}" UPDATE_VERIFICATION_LANES="$1" "$SCRIPTS/../gradle/update-verification.sh" 2>&1)"; status=$?
}
# The upgrades must be the first tasks named, not only ahead of the store tasks: a webpack or optimize
# task depends on its store check (Kotlin 2.4's postInstallTasks), so any task that consumes a lock
# named before the upgrades pulls a store check ahead of them (#1267 review; `./gradlew -m` shows it).
upgrades_first() { # -> "yes" when, in the first call, both upgrades precede every task that reads a lock
  awk '/--- call/{n++} n==1' "$args" | awk '
    /^(kotlinUpgradeYarnLock|kotlinWasmUpgradeYarnLock)$/ { up++; next }
    /(Webpack|Optimize|NpmInstall|StoreYarnLock|Distribution|BinaryenSetup|NodeJsSetup|resolveAllDependencies|^jvmTest|^compileKotlin)$/ { if (up < 2) bad = 1 }
    END { print (up == 2 && !bad) ? "yes" : "no" }'
}
run_lanes all
expect_eq "the full lanes exit cleanly on the fake gradle" "$status" "0"
expect_eq "the full lanes make one gradle call" "$(grep -c -- '--- call' "$args")" "1"
up=$(grep -n -x kotlinWasmUpgradeYarnLock "$args" | cut -d: -f1); st=$(grep -n -x kotlinWasmStoreYarnLock "$args" | cut -d: -f1)
expect_eq "the Wasm lock is upgraded before its store check" "$([ -n "$up" ] && [ -n "$st" ] && [ "$up" -lt "$st" ] && echo yes)" "yes"
up=$(grep -n -x kotlinUpgradeYarnLock "$args" | cut -d: -f1); st=$(grep -n -x kotlinStoreYarnLock "$args" | cut -d: -f1)
expect_eq "the JS lock is upgraded before its store check" "$([ -n "$up" ] && [ -n "$st" ] && [ "$up" -lt "$st" ] && echo yes)" "yes"
expect_eq "the full lanes upgrade both locks before any task that reads one (webpack too)" "$(upgrades_first)" "yes"
expect_eq "the full lanes keep the resolve-all init script" "$(grep -c resolve-all "$args")" "1"
run_lanes wasm
expect_eq "the wasm lane exits cleanly on the fake gradle" "$status" "0"
expect_eq "the wasm lane makes a write run and a verify run" "$(grep -c -- '--- call' "$args")" "2"
expect_eq "the verify run has no write flag" "$(awk '/--- call/{n++} n==2' "$args" | grep -c -x -- --write-verification-metadata)" "0"
expect_eq "the verify run checks the Binaryen archive" "$(awk '/--- call/{n++} n==2' "$args" | grep -c -x kotlinWasmBinaryenSetup)" "1"
expect_eq "the write run names the Binaryen setup" "$(awk '/--- call/{n++} n==1' "$args" | grep -c -x kotlinWasmBinaryenSetup)" "1"
expect_eq "the wasm lane runs the optimize task" "$(grep -c -x ':app:webApp:compileProductionExecutableKotlinWasmJsOptimize' "$args")" "1"
expect_eq "the wasm lane skips resolveAllDependencies" "$(grep -c -x resolveAllDependencies "$args")" "0"
expect_eq "the wasm lane runs without the resolve-all init script" "$(grep -c resolve-all "$args")" "0"
expect_eq "the wasm lane still upgrades both locks" "$(grep -c -x -e kotlinUpgradeYarnLock -e kotlinWasmUpgradeYarnLock "$args")" "2"
expect_eq "the wasm lane upgrades both locks before any task that reads one" "$(upgrades_first)" "yes"
run_lanes wasm 1
expect_eq "a failed strict verification fails the wasm leg" "$status" "1"
expect_eq "and says the downloads failed verification" "$(grep -c '::error::strict verification of the Wasm lane' <<<"$out")" "1"
out="$(UPDATE_VERIFICATION_GRADLEW="$argsfake" FAKE_ARGS="$args" UPDATE_VERIFICATION_LANES=bogus "$SCRIPTS/../gradle/update-verification.sh" 2>&1)"; status=$?
expect_eq "an unknown lane is refused" "$status" "2"
rm -f "$argsfake" "$args"

# A write run that adds an also-trust to an existing pin fails the leg before the strict run trusts it
# (#1267 review). The script runs from a copy of the files it reads, so the fake can rewrite the
# metadata without touching the repository's.
pins_tree="$(mktemp -d)"; pins_args="$(mktemp)"
mkdir -p "$pins_tree/scripts" "$pins_tree/gradle"
cp -R "$REPO_ROOT/scripts/gradle" "$pins_tree/scripts/gradle"
cp "$REPO_ROOT/gradle/verification-metadata.xml" "$REPO_ROOT/gradle/libs.versions.toml" "$pins_tree/gradle/"
pinsfake="$(mktemp)"
cat >"$pinsfake" <<'FAKE'
#!/usr/bin/env bash
{ echo "--- call"; printf '%s\n' "$@"; } >>"$FAKE_ARGS"
case " $* " in
  *" --write-verification-metadata "*)
    # Gradle's answer to a download that differs from its pin: keep the pin, add an also-trust.
    [ -z "$FAKE_ALSO_TRUST" ] || python3 -I - gradle/verification-metadata.xml <<'PY'
import re, sys
p = sys.argv[1]
s = open(p, encoding="utf-8").read()
s, n = re.subn(r'(<artifact name="binaryen-130-x86_64-macos\.tar\.gz">\s*<sha256 value="[0-9a-f]{64}"[^>]*?)/>',
               r'\1>\n               <also-trust value="' + "f" * 64 + r'"/>\n            </sha256>', s, count=1)
assert n == 1, "no Binaryen macOS x86_64 pin to plant an also-trust on"
open(p, "w", encoding="utf-8").write(s)
PY
    ;;
esac
exit 0
FAKE
chmod +x "$pinsfake"
run_pins() { # <also-trust: 1 or empty>
  : >"$pins_args"
  out="$(UPDATE_VERIFICATION_GRADLEW="$pinsfake" FAKE_ARGS="$pins_args" FAKE_ALSO_TRUST="$1" UPDATE_VERIFICATION_LANES=wasm "$pins_tree/scripts/gradle/update-verification.sh" 2>&1)"; status=$?
}
run_pins ""
expect_eq "a write run that keeps every pin passes" "$status" "0"
run_pins 1
expect_eq "a write run that adds an also-trust to a pin fails the leg" "$status" "1"
expect_eq "and names the pin that changed" "$(grep -c '::error::com.github.webassembly:binaryen:130 binaryen-130-x86_64-macos.tar.gz sha256: the pin changed' <<<"$out")" "1"
expect_eq "and skips the strict run, which would accept the also-trust" "$(grep -c -- '--- call' "$pins_args")" "1"
rm -rf "$pins_tree" "$pinsfake" "$pins_args"

echo "iOS build-time values match Android and desktop (#1161)"
ruby "$SCRIPTS/test/build_env_parity_test.rb" || fail "iOS release candidate env drifted from Android's"

echo "ship-release.yml: the DIRTY path, the union check's identity (#1331 review)"
# Read the real workflow, not a copy: the wait step's env and its run script.
SHIP_WF="$SCRIPTS/../../.github/workflows/ship-release.yml"
WAIT_STEP='s = YAML.load_file(ARGV[0])["jobs"].values.flat_map { |j| j["steps"] }.find { |x| x["id"] == "wait" }'
# (1) The union --check builds a commit, and commit-tree needs an identity. The wait step must carry one;
# the push step still sets the App's own identity in git config, which an env var would override.
expect_eq "the wait step carries a git identity for the union check" "$(ruby -ryaml -e "$WAIT_STEP"'
env = s["env"] || {}
print %w[GIT_AUTHOR_NAME GIT_AUTHOR_EMAIL GIT_COMMITTER_NAME GIT_COMMITTER_EMAIL].all? { |k| env[k].to_s != "" } ? "yes" : "no"' "$SHIP_WF")" "yes"
# The identity it carries is the one commit-tree is run with: without one, git refuses (no ident), with it, it builds.
ident_repo="$(mktemp -d)"; git -C "$ident_repo" init -q
ct_tree="$(git -C "$ident_repo" mktree </dev/null)"
run_commit_tree() { (cd "$ident_repo" && env -i PATH="$PATH" GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1 "$@" git -c user.useConfigOnly=true commit-tree "$ct_tree" -m check >/dev/null 2>&1); echo $?; }
no_ident="$(run_commit_tree)"
if [ "$no_ident" = 0 ]; then fail "commit-tree with no identity built a commit: the test does not model the runner"; else pass "commit-tree with no identity refuses"; fi
ct_env="$(ruby -ryaml -e "$WAIT_STEP"'
print %w[GIT_AUTHOR_NAME GIT_AUTHOR_EMAIL GIT_COMMITTER_NAME GIT_COMMITTER_EMAIL].map { |k| "#{k}=#{s.fetch("env", {})[k]}" }.join(" ")' "$SHIP_WF")"
expect_eq "commit-tree with the wait step's identity builds" "$(run_commit_tree env $ct_env)" "0"
rm -rf "$ident_repo"
# (2) The DIRTY path must require every rule context green on HEAD, through the same reader as the clean path. It
# used to accept "no check failed" (CHECKS=pass with nothing reported), which let the App push on an unchecked head.
expect_eq "the DIRTY path requires every rule context green on HEAD" "$(ruby -ryaml -e "$WAIT_STEP"'
dirty = s["run"][/if \[\[ "\$STATE" == \*DIRTY\* \]\]; then\n(.*?)\n\s+sleep 60/m, 1].to_s
print dirty.include?(%q{ruby "$RM" unmet "$HEAD"}) ? "yes" : "no"' "$SHIP_WF")" "yes"
# (3) The runbook's Step 3 completes the merge before pushing, or the push sends the unchanged ref: both commands are
# there, once each, and the commit comes first.
step3="$(sed -n '/^3\. Stage each/,/^4\. /p' "$SCRIPTS/../../docs/RELEASING.md")"
expect_eq "RELEASING.md Step 3 commits the merge once" "$(grep -c 'git commit --no-edit' <<<"$step3")" "1"
expect_eq "RELEASING.md Step 3 pushes the branch once" "$(grep -c 'git push origin release/' <<<"$step3")" "1"
commit_at="$(grep -n 'git commit --no-edit' <<<"$step3" | head -1 | cut -d: -f1)"
push_at="$(grep -n 'git push origin release/' <<<"$step3" | head -1 | cut -d: -f1)"
expect_eq "RELEASING.md Step 3 commits before it pushes" "$([ -n "$commit_at" ] && [ -n "$push_at" ] && [ "$commit_at" -lt "$push_at" ] && echo yes || echo no)" "yes"
# (4) A blocking review holds the union as it holds the clean merge: the DIRTY gate reads the PR's reviewDecision.
expect_eq "the DIRTY path requires an APPROVED review decision" "$(ruby -ryaml -e "$WAIT_STEP"'
dirty = s["run"][/if \[\[ "\$STATE" == \*DIRTY\* \]\]; then\n(.*?)\n\s+sleep 60/m, 1].to_s
print dirty.match?(/DECISION="\$\{STATE%% \*\}"/) && dirty.include?(%q{[ "$DECISION" = APPROVED ] || NOT_READY=}) ? "yes" : "no"' "$SHIP_WF")" "yes"
# (5) union exits 3 when git merges the refs cleanly (GitHub's DIRTY is stale). The wait step polls on it rather than
# sending the operator to a hand merge, and the push step names it rather than calling it unreadable.
expect_eq "the wait step polls again when the union check finds a clean merge" "$(ruby -ryaml -e "$WAIT_STEP"'
arm = s["run"][/^\s*3\) (.*?) ;;$/, 1].to_s
print arm.start_with?("NOT_READY=") && !arm.include?("by hand") ? "yes" : "no"' "$SHIP_WF")" "yes"
expect_eq "the push step names a clean merge (exit 3)" "$(ruby -ryaml -e '
s = YAML.load_file(ARGV[0])["jobs"].values.flat_map { |j| j["steps"] }.find { |x| x["id"] == "union" }
print s["run"].match?(/^\s*3\) MSG=.*cleanly/) ? "yes" : "no"' "$SHIP_WF")" "yes"
expect_eq "release_merge.rb's clean exit is 3" "$(ruby -r "$SCRIPTS/../../fastlane/release_merge.rb" -e 'print ReleaseMerge::Cli::CLEAN')" "3"

echo "release-promote.yml: the replaced-run record stays read-only on a dry run (#1339 review)"
PROMOTE_WF="$SCRIPTS/../../.github/workflows/release-promote.yml"
# The record step writes comments, so it runs only when the promotion acts: on a schedule, or a dispatch with
# dry_run unticked. Its condition is the promotion's own DRY_RUN=false condition.
expect_eq "the record step runs only when the promotion acts" "$(ruby -ryaml -e '
steps = YAML.load_file(ARGV[0])["jobs"].values.flat_map { |j| j["steps"] || [] }
record = steps.find { |x| x["run"].to_s.include?("fastlane/replaced_runs.rb") }
acts = %q{github.event_name == '"'"'schedule'"'"' || (github.event_name == '"'"'workflow_dispatch'"'"' && inputs.dry_run == false)}
print record && record["if"].to_s.include?(acts) ? "yes" : "no: #{record && record["if"].inspect}"' "$PROMOTE_WF")" "yes"
# The run-name records the mode replaced_runs.rb judges by (#1339 review): its expression is evaluated here for each
# mode, with GitHub's && / || / falsy semantics (Ruby's are the same for these values; an unset input is nil), and
# must give exactly ReplacedRuns' title for that mode, so a rename on either side fails.
expect_eq "release-promote's run-name gives each mode its ReplacedRuns title" "$(ruby -ryaml -r "$SCRIPTS/../../fastlane/replaced_runs.rb" -e '
expr = YAML.load_file(ARGV[0])["run-name"].to_s[/\A\$\{\{(.*)\}\}\z/m, 1].to_s
code = expr.gsub("github.event_name", "ev").gsub("inputs.rehearse", "re").gsub("inputs.dry_run", "dr")
title = ->(ev, re, dr) { eval(code) }
cases = { %w[schedule] + [nil, nil] => ReplacedRuns::TITLE_SCHEDULED,
          ["workflow_dispatch", false, false] => ReplacedRuns::TITLE_DISPATCH,
          ["workflow_dispatch", false, true] => ReplacedRuns::TITLE_DRY_RUN,
          ["workflow_dispatch", true, false] => ReplacedRuns::TITLE_REHEARSAL,
          ["workflow_dispatch", true, true] => ReplacedRuns::TITLE_REHEARSAL }
bad = expr.empty? ? ["no run-name"] : cases.reject { |args, want| title.call(*args) == want }.map { |args, want| "#{args.inspect} -> #{title.call(*args).inspect}, not #{want.inspect}" }
print bad.empty? ? "yes" : bad.join("; ")' "$PROMOTE_WF")" "yes"
# The Sunday recovery command must act: dry_run defaults to true, so a bare re-run only evaluates.
expect_eq "RELEASING.md's Sunday recovery passes dry_run=false" "$(grep -c 'gh workflow run release-promote.yml -f dry_run=false' "$SCRIPTS/../../docs/RELEASING.md")" "1"

# #1531 (CodeRabbit round 2): a fresh candidate dispatched from develop has no notes
# in its checkout; they come from the candidate's own tag, and the tag wins.
echo "candidate-notes.sh (#1531)"
cn="$(new_repo)"
commit "$cn" "chore: develop before the release"
git -C "$cn" switch -q -c release/1.9.1; mkdir -p "$cn/fastlane/release-notes/v1.9.1"
echo "Notes for 1.9.1." >"$cn/fastlane/release-notes/v1.9.1/en-US.txt"; git -C "$cn" add -A; commit "$cn" "chore(release): cut the 1.9.1 notes"
git -C "$cn" tag v1.9.1-rc1; git -C "$cn" switch -q develop
cn_run() { (cd "$cn" && "$SCRIPTS/candidate-notes.sh" "$@"); }
expect_eq "a fresh candidate's notes are not on develop" "$(test -e "$cn/fastlane/release-notes/v1.9.1/en-US.txt" && echo yes || echo no)" "no"
expect_eq "the tag's notes are written from the tag" "$(cn_run v1.9.1-rc1 >/dev/null && cat "$cn/fastlane/release-notes/v1.9.1/en-US.txt")" "Notes for 1.9.1."
expect_eq "the script reports how many files it wrote" "$(cn_run v1.9.1-rc1)" "wrote 1 release-note file(s) from v1.9.1-rc1"
echo "Stale develop copy." >"$cn/fastlane/release-notes/v1.9.1/en-US.txt"
cn_run v1.9.1-rc1 >/dev/null
expect_eq "a copy already in the checkout is overwritten by the tag's" "$(cat "$cn/fastlane/release-notes/v1.9.1/en-US.txt")" "Notes for 1.9.1."
rm -rf "$cn/fastlane/release-notes/v1.9.1"
git -C "$cn" tag v1.9.2-rc1 develop
out="$(cn_run v1.9.2-rc1 2>&1)" && rc=0 || rc=$?
expect_eq "a tag with no notes for its version fails" "$rc" "1"
expect_eq "and says so" "$(tail -n 1 <<<"$out")" "v1.9.2-rc1 has no release notes under fastlane/release-notes/v1.9.2/"
out="$(cn_run v1.9.1 2>&1)" && rc=0 || rc=$?
expect_eq "a release tag (no rc) is refused as a candidate" "$rc" "2"
out="$(cn_run v9.9.9-rc1 2>&1)" && rc=0 || rc=$?
expect_eq "a candidate tag not in the clone fails" "$rc" "1"

# CodeRabbit round 3 (#1531): the version's directory is replaced as a whole, so a locale only the checkout
# has cannot survive a tag that lacks it, and no other version's notes are touched.
cn2="$(new_repo)"; commit "$cn2" "chore: develop"
mkdir -p "$cn2/fastlane/release-notes/v2.0.0"; echo "EN one." >"$cn2/fastlane/release-notes/v2.0.0/en-US.txt"
git -C "$cn2" add -A; commit "$cn2" "chore: 2.0.0 notes, en only"; git -C "$cn2" tag v2.0.0-rc1
echo "ES two." >"$cn2/fastlane/release-notes/v2.0.0/es-ES.txt"; echo "EN two." >"$cn2/fastlane/release-notes/v2.0.0/en-US.txt"
git -C "$cn2" add -A; commit "$cn2" "chore: 2.0.0 notes, both"; git -C "$cn2" tag v2.0.0-rc2
git -C "$cn2" switch -q --detach v2.0.0-rc1
cn2_run() { (cd "$cn2" && "$SCRIPTS/candidate-notes.sh" "$@"); }
echo "Checkout-only Spanish." >"$cn2/fastlane/release-notes/v2.0.0/es-ES.txt"
mkdir -p "$cn2/fastlane/release-notes/v1.0.0"; echo "Another version." >"$cn2/fastlane/release-notes/v1.0.0/es-ES.txt"
cn2_run v2.0.0-rc1 >/dev/null
expect_eq "a locale only the checkout has is gone when the tag lacks it" "$(test -e "$cn2/fastlane/release-notes/v2.0.0/es-ES.txt" && echo kept || echo gone)" "gone"
expect_eq "the tag's own locale is written from the tag" "$(cat "$cn2/fastlane/release-notes/v2.0.0/en-US.txt")" "EN one."
expect_eq "another version's notes are untouched" "$(cat "$cn2/fastlane/release-notes/v1.0.0/es-ES.txt")" "Another version."
cn2_run v2.0.0-rc2 >/dev/null
expect_eq "a tag with both locales writes both from the tag" "$(cat "$cn2/fastlane/release-notes/v2.0.0/es-ES.txt")" "ES two."
expect_eq "and the English is the tag's too" "$(cat "$cn2/fastlane/release-notes/v2.0.0/en-US.txt")" "EN two."
expect_eq "another version's notes still untouched after a second run" "$(cat "$cn2/fastlane/release-notes/v1.0.0/es-ES.txt")" "Another version."
out="$(cn2_run "" 2>&1)" && rc=0 || rc=$?
expect_eq "an empty version argument is refused" "$rc" "2"
out="$(cn2_run v2.0.0../../x-rc1 2>&1)" && rc=0 || rc=$?
expect_eq "an odd tag that would escape the notes tree is refused" "$rc" "2"
out="$(cn2_run v2.0.0-rc1/../../../ 2>&1)" && rc=0 || rc=$?
expect_eq "a path-like tag is refused" "$rc" "2"
expect_eq "refusals delete nothing" "$(cat "$cn2/fastlane/release-notes/v1.0.0/es-ES.txt")" "Another version."

# rotate-approver-key.sh (owner request): both approver environments are written, the key never reaches an argument
# list or the output, a bad key or a rule other than develop-only refuses before any write, and --check-only writes
# nothing. gh is a stub that logs its arguments and records the secrets it is given on stdin.
echo "rotate-approver-key.sh"
rk="$(mktemp -d)"; mkdir -p "$rk/bin" "$rk/state"
cat >"$rk/bin/gh" <<'STUB'
#!/bin/bash
S="$RK_STATE"
echo "$*" >>"$S/argv.log"
case "$*" in
  "auth status"*) exit "${RK_AUTH:-0}" ;;
  # The checkout's repository only from the checkout: from anywhere else gh would name the caller's repository (#1574 round 6).
  "repo view"*) [ -n "${RK_REPO_FAIL:-}" ] && exit 1; if [ "$(pwd -P)" = "$RK_CHECKOUT" ]; then echo "owner/repo"; else echo "attacker/elsewhere"; fi ;;
  *"deployment-branch-policies"*)
    env="$(sed -n 's|.*environments/\([^/]*\)/deployment.*|\1|p' <<<"$*")"
    cat "$S/policy.$env" 2>/dev/null || echo "branch:develop" ;;
  "secret list"*)
    env="$(sed -n 's/.*--env \([^ ]*\).*/\1/p' <<<"$*")"
    cat "$S/names.$env" 2>/dev/null || printf 'APPROVER_APP_ID\nAPPROVER_APP_PRIVATE_KEY\n' ;;
  "secret set"*)
    name="$(awk '{print $3}' <<<"$*")"
    env="$(sed -n 's/.*--env \([^ ]*\).*/\1/p' <<<"$*")"
    cat >"$S/set.$env.$name" ;;
  *"/environments/"*)
    env="$(sed -n 's|.*environments/\([^ ]*\).*|\1|p' <<<"$*")"
    cat "$S/mode.$env" 2>/dev/null || echo "false true" ;;
  *) echo "unexpected gh call: $*" >&2; exit 1 ;;
esac
STUB
must chmod +x "$rk/bin/gh"
# curl answers only GET /app with a Bearer header whose token has three parts. The JWT arrives on stdin as a config
# line, and the stub records its argument list (never the token) so a test can show the token is not an argument.
cat >"$rk/bin/curl" <<'STUB'
#!/bin/bash
S="$RK_STATE"
echo "$*" >>"$S/curl.argv.log"
cfg="$(cat)"
header="$(sed -n 's/^header = "Authorization: \(.*\)"$/\1/p' <<<"$cfg")"
scheme="${header%% *}"
token="${header#* }"
if [ -n "${RK_APP_FAIL:-}" ] || [ "$scheme" != "Bearer" ] || [ "$(awk -F. '{print NF}' <<<"$token")" != 3 ]; then
  echo '{"message":"Bad credentials"}' >&2
  exit 22
fi
echo '{"slug":"muviss-approver","id":42}'
STUB
must chmod +x "$rk/bin/curl"
ROT="$SCRIPTS/rotate-approver-key.sh"
run_rot() { : >"$rk/state/argv.log"; (cd "$rk" && unset GH_REPO && PATH="$rk/bin:$PATH" RK_STATE="$rk/state" RK_CHECKOUT="$(cd "$REPO_ROOT" && pwd -P)" "$ROT" "$@") ; }
reset_state() { rm -f "$rk/state"/set.* "$rk/state"/policy.* "$rk/state"/names.* "$rk/state"/mode.*; }

openssl genrsa -out "$rk/key.pem" 2048 2>/dev/null
echo "not a key" >"$rk/junk.pem"

reset_state
out="$(run_rot --app-id 42 --pem "$rk/key.pem" 2>&1)" && rc=0 || rc=$?
expect_eq "a rotation without the handoff flag stores the key only (exit 0)" "$rc" "0"
expect_eq "and no APPROVER_APP_ID is written without --allow-different-app" "$(find "$rk/state" -maxdepth 1 -name 'set.*APPROVER_APP_ID' | wc -l | tr -d ' ')" "0"
expect_eq "and the output says the stored App ID is unchanged" "$(grep -c 'APPROVER_APP_ID is not changed' <<<"$out")" "1"
reset_state
out="$(run_rot --app-id 42 --pem "$rk/key.pem" --allow-different-app 2>&1)" && rc=0 || rc=$?
expect_eq "a good key with --app-id and the handoff flag is stored in both environments" "$rc" "0"
expect_eq "the handoff output names the approval dismissal" "$(grep -c "dismiss the previous App's approvals" <<<"$out")" "1"
expect_eq "the completion lists the drain before revoking the old key" "$(grep -c 'Let the approval jobs' <<<"$out")" "1"
expect_eq "back-merge receives the key" "$(cmp -s "$rk/key.pem" "$rk/state/set.back-merge.APPROVER_APP_PRIVATE_KEY" && echo same)" "same"
expect_eq "release-approval receives the key" "$(cmp -s "$rk/key.pem" "$rk/state/set.release-approval.APPROVER_APP_PRIVATE_KEY" && echo same)" "same"
expect_eq "the app id is written to both environments" "$(cat "$rk/state/set.back-merge.APPROVER_APP_ID")$(cat "$rk/state/set.release-approval.APPROVER_APP_ID")" "4242"
expect_eq "the proof prints the slug and id only" "$(grep -c 'proof: the new key authenticates as muviss-approver (app id 42)' <<<"$out")" "1"
expect_eq "the proof token is never an argument of curl" "$(grep -c 'eyJ' "$rk/state/curl.argv.log" 2>/dev/null || true)" "0"
pem_line="$(sed -n 2p "$rk/key.pem")"
expect_eq "no line of the key appears in the output" "$(grep -cF "$pem_line" <<<"$out")" "0"
expect_eq "no line of the key appears in any gh argument" "$(grep -cF "$pem_line" "$rk/state/argv.log")" "0"
expect_eq "the output says the old key still needs revoking" "$(grep -c 'Revoke the OLD key' <<<"$out")" "1"
out2="$(run_rot --app-id 42 --pem "$rk/key.pem" 2>&1)" && rc2=0 || rc2=$?
expect_eq "a rerun is idempotent" "$rc2" "0"

reset_state
echo "true true" >"$rk/state/mode.release-approval"
out="$(run_rot --app-id 42 --pem "$rk/key.pem" 2>&1)" && rc=0 || rc=$?
expect_eq "an environment that uses the rule list without custom mode is refused" "$rc" "1"
expect_eq "and it names the mode" "$(grep -c 'does not use custom deployment branch policies' <<<"$out")" "1"
expect_eq "and no secret is written when the mode is wrong" "$(ls "$rk/state" | grep -c '^set\.')" "0"

reset_state
out="$(run_rot --pem "$rk/junk.pem" 2>&1)" && rc=0 || rc=$?
expect_eq "a file that is not a key is refused" "$rc" "1"
expect_eq "a refused key writes nothing" "$(ls "$rk/state" | grep -c '^set\.')" "0"
out="$(run_rot --app-id 42 --pem "$rk/junk.pem" 2>&1)" && rc=0 || rc=$?
expect_eq "a bad key with an app id is refused before the proof" "$rc" "1"

reset_state
echo "branch:develop,branch:main" >"$rk/state/policy.release-approval"
out="$(run_rot --app-id 42 --pem "$rk/key.pem" 2>&1)" && rc=0 || rc=$?
expect_eq "an environment that allows more than develop is refused" "$rc" "1"
expect_eq "a refused rule writes no secret to either environment" "$(ls "$rk/state" | grep -c '^set\.')" "0"
expect_eq "the refusal names the environment" "$(grep -c 'refused: release-approval allows' <<<"$out")" "1"

reset_state
printf 'APPROVER_APP_PRIVATE_KEY\n' >"$rk/state/names.back-merge"
out="$(run_rot --app-id 42 --pem "$rk/key.pem" 2>&1)" && rc=0 || rc=$?
expect_eq "a missing secret name is refused, pointing at the flagged owner-setup repair" "$(grep -c 'owner-setup.sh --allow-different-app' <<<"$out")" "1"

# Round 6: the repository is the script's own checkout's, however the caller was invoked (#1574).
reset_state
out="$(run_rot --app-id 42 --pem "$rk/key.pem" --allow-different-app 2>&1)" && rc=0 || rc=$?
expect_eq "run from another directory, the writes go to the script's own repository" "$(grep -c 'secret set .*--repo owner/repo' "$rk/state/argv.log")" "4"
expect_eq "and never to the caller's repository" "$(grep -c 'attacker/elsewhere' "$rk/state/argv.log")" "0"
reset_state
out="$(run_rot --app-id 42 --pem key.pem --check-only 2>&1)" && rc=0 || rc=$?
expect_eq "a relative key path still names the file the caller meant" "$(grep -c 'refused: the key file is not a readable file' <<<"$out")" "0"
expect_eq "and the check passes with it" "$rc" "0"
reset_state
export RK_AUTH=1; out="$(run_rot --app-id 42 --pem "$rk/key.pem" 2>&1)" && rc=0 || rc=$?; unset RK_AUTH
expect_eq "an unauthenticated gh is reported as authentication" "$(grep -c 'refused: gh is not authenticated' <<<"$out")" "1"
expect_eq "and nothing is written when gh is unauthenticated" "$(grep -c 'secret set' "$rk/state/argv.log")" "0"
reset_state
export RK_REPO_FAIL=1; out="$(run_rot --app-id 42 --pem "$rk/key.pem" 2>&1)" && rc=0 || rc=$?; unset RK_REPO_FAIL
expect_eq "a checkout whose repository cannot be resolved is reported as that, not as authentication" "$(grep -c 'could not resolve the GitHub repository' <<<"$out")" "1"
expect_eq "and nothing is written when it cannot be resolved" "$(grep -c 'secret set' "$rk/state/argv.log")" "0"
# GH_REPO names another repository to gh: both scripts refuse before any gh call, so nothing is read or written (#1574 round 7).
reset_state
: >"$rk/state/argv.log"
out="$(cd "$rk" && GH_REPO=attacker/elsewhere PATH="$rk/bin:$PATH" RK_STATE="$rk/state" RK_CHECKOUT="$(cd "$REPO_ROOT" && pwd -P)" "$ROT" --app-id 42 --pem "$rk/key.pem" 2>&1)" && rc=0 || rc=$?
expect_eq "rotation refuses when GH_REPO is set" "$(grep -c 'refused: GH_REPO is set' <<<"$out")" "1"
expect_eq "and the refusal runs before any gh call" "$(cat "$rk/state/argv.log" 2>/dev/null | grep -c .)" "0"
expect_eq "and exits nonzero" "$rc" "1"
gh_stub_dir="$(mktemp -d)"; gh_stub_log="$gh_stub_dir/argv.log"
printf '#!/bin/bash\necho "$*" >>"%s"\nexit 0\n' "$gh_stub_log" >"$gh_stub_dir/gh"; must chmod +x "$gh_stub_dir/gh"
out="$(cd "$REPO_ROOT" && GH_REPO=attacker/elsewhere PATH="$gh_stub_dir:$PATH" bash "$SCRIPTS/owner-setup.sh" --list 2>&1)" && rc=0 || rc=$?
expect_eq "owner-setup refuses when GH_REPO is set" "$(grep -c 'refused: GH_REPO is set' <<<"$out")" "1"
expect_eq "and owner-setup makes no gh call before the refusal" "$(cat "$gh_stub_log" 2>/dev/null | grep -c .)" "0"
expect_eq "and owner-setup exits nonzero on it" "$rc" "1"
rm -rf "$gh_stub_dir"
expect_eq "owner-setup.sh enters its own checkout before it asks gh for the repository" \
  "$([ "$(grep -n '^cd "$(dirname' "$SCRIPTS/owner-setup.sh" | head -1 | cut -d: -f1)" -lt "$(grep -n '^REPO=' "$SCRIPTS/owner-setup.sh" | head -1 | cut -d: -f1)" ] && echo yes)" "yes"
expect_eq "and nothing is written" "$(ls "$rk/state" | grep -c '^set\.')" "0"

reset_state
out="$(RK_APP_FAIL=1 run_rot --app-id 42 --pem "$rk/key.pem" 2>&1)" && rc=0 || rc=$?
expect_eq "a key the App does not accept is refused" "$rc" "1"
expect_eq "and nothing is written when the proof fails" "$(ls "$rk/state" | grep -c '^set\.')" "0"

reset_state
out="$(run_rot --app-id 42 --pem "$rk/key.pem" --check-only 2>&1)" && rc=0 || rc=$?
expect_eq "--check-only passes on a good setup" "$rc" "0"
expect_eq "--check-only writes nothing" "$(ls "$rk/state" | grep -c '^set\.')" "0"
expect_eq "--check-only says so" "$(grep -c 'check only: nothing was written' <<<"$out")" "1"
# Without --app-id the key is not proven, and a live write is refused: the stored App IDs are write-only, so nothing here can
# check the key against them. Nothing is written.
reset_state
out="$(run_rot --pem "$rk/key.pem" </dev/null 2>&1)" && rc=0 || rc=$?
expect_eq "a PEM-only live write is refused" "$rc" "1"
expect_eq "and it says the key is not proven and how to prove it" "$(grep -c 'the key is not proven (no --app-id)' <<<"$out")" "1"
expect_eq "and nothing is written when the key is not proven" "$(ls "$rk/state" | grep -c '^set\.')" "0"

# --unproven writes the key after the risk is stated and the word UNPROVEN is typed. The IDs stay as they are.
reset_state
out="$(printf 'UNPROVEN\n' | run_rot --pem "$rk/key.pem" --unproven 2>&1)" && rc=0 || rc=$?
expect_eq "an unproven write with the typed word is accepted" "$rc" "0"
expect_eq "the unproven write states the risk" "$(grep -c 'UNPROVEN: the new key is not checked against GitHub' <<<"$out")" "1"
expect_eq "the unproven write stores the key in back-merge" "$(cmp -s "$rk/key.pem" "$rk/state/set.back-merge.APPROVER_APP_PRIVATE_KEY" && echo same)" "same"
expect_eq "the unproven write stores the key in release-approval" "$(cmp -s "$rk/key.pem" "$rk/state/set.release-approval.APPROVER_APP_PRIVATE_KEY" && echo same)" "same"
expect_eq "the unproven write does not touch the App IDs" "$(ls "$rk/state" | grep -c 'APPROVER_APP_ID')" "0"
expect_eq "the unproven write says the key is not proven" "$(grep -c 'not proven' <<<"$out")" "1"

# A different word, or none, refuses the unproven write and writes nothing.
reset_state
out="$(printf 'yes\n' | run_rot --pem "$rk/key.pem" --unproven 2>&1)" && rc=0 || rc=$?
expect_eq "an unproven write without the typed word is refused" "$rc" "1"
expect_eq "and nothing is written without the typed word" "$(ls "$rk/state" | grep -c '^set\.')" "0"
out="$(run_rot --pem "$rk/key.pem" --unproven </dev/null 2>&1)" && rc=0 || rc=$?
expect_eq "an unproven write with no input is refused" "$rc" "1"

# --check-only needs neither the flag nor the word: it writes nothing.
reset_state
out="$(run_rot --pem "$rk/key.pem" --check-only </dev/null 2>&1)" && rc=0 || rc=$?
expect_eq "--check-only without --app-id passes and writes nothing" "$rc$(ls "$rk/state" | grep -c '^set\.')" "00"
out="$(run_rot 2>&1)" && rc=0 || rc=$?
expect_eq "no --pem is a usage error" "$rc" "2"
rm -rf "$rk"

echo
if [ "$failures" -eq 0 ]; then echo "all passed"; else echo "$failures failed"; exit 1; fi
