#!/bin/bash
# Tests for scripts/ci/check-sqm-collision.sh (#1186), against a throwaway git repo and a fake gh.
#   scripts/ci/test/sqm-collision-test.sh
set -uo pipefail
CI="$(cd "$(dirname "$0")/.." && pwd)"
CHECK="$CI/check-sqm-collision.sh"
DIR="core/database/src/commonMain/sqldelight/com/codingpit/muviss/core/database"
failures=0
pass() { printf '  \033[32mok\033[0m   %s\n' "$1"; }
fail() { printf '  \033[31mFAIL\033[0m %s\n' "$1"; failures=$((failures + 1)); }
expect_eq() { if [ "$2" = "$3" ]; then pass "$1"; else fail "$1: expected '$3', got '$2'"; fi; }
expect_has() { if grep -qF -- "$3" <<<"$2"; then pass "$1"; else fail "$1: '$3' not in output: $2"; fi; }
expect_lacks() { if grep -qF -- "$3" <<<"$2"; then fail "$1: '$3' should not appear: $2"; else pass "$1"; fi; }

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
FAKE_GH_DIR="$WORK/fixtures"
mkdir -p "$FAKE_GH_DIR" "$WORK/bin"

# A fake `gh api --paginate <endpoint>`. It records every call, serves the fixture for the endpoint
# (pulls.json for the listing, files-<n>.json for a PR's files), and fails on demand: FAKE_GH_FAIL
# fails every call whose endpoint contains it, FAKE_GH_FLAKY fails only the first such call.
cat >"$WORK/bin/gh" <<'EOF'
#!/bin/bash
endpoint="${*: -1}"
echo "$endpoint" >>"$FAKE_GH_DIR/calls"
if [ -n "${FAKE_GH_FAIL:-}" ] && [[ "$endpoint" == *"$FAKE_GH_FAIL"* ]]; then
  echo "HTTP 502" >&2; exit 1
fi
if [ -n "${FAKE_GH_FLAKY:-}" ] && [[ "$endpoint" == *"$FAKE_GH_FLAKY"* ]] && [ ! -e "$FAKE_GH_DIR/flaked" ]; then
  touch "$FAKE_GH_DIR/flaked"; echo "HTTP 502" >&2; exit 1
fi
if [[ "$endpoint" =~ /pulls/([0-9]+)/files ]]; then
  f="$FAKE_GH_DIR/files-${BASH_REMATCH[1]}.json"
else
  f="$FAKE_GH_DIR/pulls.json"
fi
[ -f "$f" ] || { echo "no fixture for $endpoint" >&2; exit 1; }
cat "$f"
EOF
chmod +x "$WORK/bin/gh"

# A develop with 33.sqm, and a feature branch "pr" to add migrations on.
new_repo() {
  REPO_DIR="$(mktemp -d "$WORK/repo.XXXXXX")"
  git -C "$REPO_DIR" init -q -b develop
  git -C "$REPO_DIR" config user.email t@example.com
  git -C "$REPO_DIR" config user.name test
  git -C "$REPO_DIR" config commit.gpgsign false
  mkdir -p "$REPO_DIR/$DIR"
  echo "-- 33" >"$REPO_DIR/$DIR/33.sqm"
  git -C "$REPO_DIR" add -A
  git -C "$REPO_DIR" commit -q -m "chore: init"
  BASE_SHA="$(git -C "$REPO_DIR" rev-parse HEAD)"
  git -C "$REPO_DIR" switch -q -c pr
}
# Commits one file on the current branch and sets HEAD_SHA.
commit_file() { # <relpath> <content>
  mkdir -p "$(dirname "$REPO_DIR/$1")"
  printf '%s\n' "$2" >"$REPO_DIR/$1"
  git -C "$REPO_DIR" add -A
  git -C "$REPO_DIR" commit -q -m "feat: $1"
  HEAD_SHA="$(git -C "$REPO_DIR" rev-parse HEAD)"
}
# The blob sha a PR-files entry reports for a file with this content (git hashes it the same way).
blob_of() { printf '%s\n' "$1" | git -C "$REPO_DIR" hash-object --stdin; }
# The blob of our own file in HEAD, for a claim that carries it unchanged.
our_blob() { git -C "$REPO_DIR" rev-parse "HEAD:$1"; }

write_pulls() { printf '%s' "$1" >"$FAKE_GH_DIR/pulls.json"; }
write_files() { printf '%s' "$2" >"$FAKE_GH_DIR/files-$1.json"; }
reset_fixtures() { rm -f "$FAKE_GH_DIR"/*; }

# Runs the check for PR $1 against the current repo. Sets OUT, RC, and CALLS (the recorded calls).
run_check() {
  local pr="$1"
  : >"$FAKE_GH_DIR/calls"
  OUT="$(cd "$REPO_DIR" && PATH="$WORK/bin:$PATH" GH_RETRY_DELAY=0 FAKE_GH_DIR="$FAKE_GH_DIR" \
    FAKE_GH_FAIL="${FAIL:-}" FAKE_GH_FLAKY="${FLAKY:-}" \
    "$CHECK" --repo owner/repo --pr "$pr" --base-sha "$BASE_SHA" --head-sha "$HEAD_SHA" 2>&1)"
  RC=$?
  CALLS="$(cat "$FAKE_GH_DIR/calls")"
  FAIL="" FLAKY=""
}
calls_matching() { grep -cF -- "$1" <<<"$CALLS" || true; }

echo "check-sqm-collision.sh (#1186)"

# The claim below: PR 1300 is open and claims 34.sqm with other content.
CONTENT_OURS="-- ours"
CONTENT_THEIRS="-- theirs"
OPEN_1300='[{"number":1300,"draft":true,"base":{"ref":"develop"}}]'

new_repo
commit_file "$DIR/docs.md" "not a migration"
reset_fixtures; write_pulls "$OPEN_1300"
run_check 1305
expect_eq "a change that adds no .sqm passes" "$RC" "0"
expect_has "...and says so" "$OUT" "adds no numbered migration"
expect_eq "...and makes no API call" "$(wc -c <"$FAKE_GH_DIR/calls" | tr -d ' ')" "0"

new_repo
commit_file "$DIR/34.sqm" "$CONTENT_OURS"
reset_fixtures; write_pulls '[]'
run_check 1305
expect_eq "a new number no open PR claims passes" "$RC" "0"
expect_eq "...and asks only for the listing" "$(calls_matching files)" "0"

new_repo
commit_file "$DIR/34.sqm" "$CONTENT_OURS"
reset_fixtures; write_pulls "$OPEN_1300"
write_files 1300 "[{\"filename\":\"$DIR/34.sqm\",\"status\":\"added\",\"sha\":\"$(blob_of "$CONTENT_THEIRS")\"}]"
run_check 1305
expect_eq "a draft that claims the number, with other content, fails the later PR" "$RC" "1"
expect_has "...and names the other PR" "$OUT" "#1300"
expect_has "...and the file it claims" "$OUT" "34.sqm"

new_repo
commit_file "$DIR/34.sqm" "$CONTENT_OURS"
reset_fixtures; write_pulls "$OPEN_1300"
write_files 1300 "[{\"filename\":\"$DIR/34.sqm\",\"status\":\"renamed\",\"sha\":\"$(blob_of "$CONTENT_THEIRS")\"}]"
run_check 1305
expect_eq "a rename into the same number counts as a claim" "$RC" "1"

new_repo
commit_file "$DIR/34.sqm" "$CONTENT_OURS"
reset_fixtures; write_pulls "$OPEN_1300"
write_files 1300 "[{\"filename\":\"$DIR/34.sqm\",\"status\":\"added\",\"sha\":\"$(our_blob "$DIR/34.sqm")\"}]"
run_check 1305
expect_eq "the same migration carried by a stacked branch passes" "$RC" "0"
expect_lacks "...with no error" "$OUT" "::error::"

new_repo
commit_file "$DIR/34.sqm" "$CONTENT_OURS"
reset_fixtures; write_pulls "$OPEN_1300"
write_files 1300 "[{\"filename\":\"$DIR/34.sqm\",\"status\":\"removed\",\"sha\":\"$(blob_of "$CONTENT_THEIRS")\"}]"
run_check 1305
expect_eq "a removed file claims nothing" "$RC" "0"

# Tie-break: the lower number opened first. Only the later PR fails.
new_repo
commit_file "$DIR/34.sqm" "$CONTENT_OURS"
reset_fixtures; write_pulls "$OPEN_1300"
write_files 1300 "[{\"filename\":\"$DIR/34.sqm\",\"status\":\"added\",\"sha\":\"$(blob_of "$CONTENT_THEIRS")\"}]"
run_check 1290
expect_eq "the earlier PR (lower number) is not failed by a later claim" "$RC" "0"
expect_has "...but is warned, naming the later one" "$OUT" "::warning::"
expect_has "...and the warning names #1300" "$OUT" "#1300"

# A PR is never its own claimant, even when its own listing shows the number.
new_repo
commit_file "$DIR/34.sqm" "$CONTENT_OURS"
reset_fixtures; write_pulls '[{"number":1305,"draft":false,"base":{"ref":"develop"}}]'
run_check 1305
expect_eq "the PR's own listing is ignored" "$RC" "0"
expect_eq "...and its own files are never fetched" "$(calls_matching pulls/1305/files)" "0"

# Numbers match as whole basenames: 3 must not alias 30, 33 or 300.
new_repo
commit_file "$DIR/3.sqm" "$CONTENT_OURS"
reset_fixtures; write_pulls "$OPEN_1300"
write_files 1300 "[{\"filename\":\"$DIR/30.sqm\",\"status\":\"added\",\"sha\":\"$(blob_of "$CONTENT_THEIRS")\"},{\"filename\":\"$DIR/300.sqm\",\"status\":\"added\",\"sha\":\"$(blob_of "$CONTENT_THEIRS")\"}]"
run_check 1305
expect_eq "3.sqm does not collide with 30.sqm or 300.sqm" "$RC" "0"

new_repo
commit_file "$DIR/30.sqm" "$CONTENT_OURS"
reset_fixtures; write_pulls "$OPEN_1300"
write_files 1300 "[{\"filename\":\"$DIR/300.sqm\",\"status\":\"added\",\"sha\":\"$(blob_of "$CONTENT_THEIRS")\"}]"
run_check 1305
expect_eq "30.sqm does not collide with 300.sqm" "$RC" "0"

# Only the migration directory counts: a file with the same name elsewhere is not a claim.
new_repo
commit_file "$DIR/34.sqm" "$CONTENT_OURS"
reset_fixtures; write_pulls "$OPEN_1300"
write_files 1300 "[{\"filename\":\"other/dir/34.sqm\",\"status\":\"added\",\"sha\":\"$(blob_of "$CONTENT_THEIRS")\"}]"
run_check 1305
expect_eq "a 34.sqm outside the migration directory is not a claim" "$RC" "0"

# API failures fail closed: a listing that cannot be read never reads as clear.
new_repo
commit_file "$DIR/34.sqm" "$CONTENT_OURS"
reset_fixtures; write_pulls '[]'
FAIL='pulls?state' run_check 1305
expect_eq "a failing PR listing fails the check" "$RC" "1"
expect_has "...says so and asks for a re-run" "$OUT" "could not list open pull requests"
expect_eq "...after three attempts" "$(calls_matching 'pulls?state')" "3"

new_repo
commit_file "$DIR/34.sqm" "$CONTENT_OURS"
reset_fixtures; write_pulls "$OPEN_1300"
write_files 1300 "[]"
FAIL=/files run_check 1305
expect_eq "a failing files call fails the check" "$RC" "1"
expect_has "...naming the PR it could not read" "$OUT" "open pull request #1300"

new_repo
commit_file "$DIR/34.sqm" "$CONTENT_OURS"
reset_fixtures; write_pulls '[]'
FLAKY='pulls?state' run_check 1305
expect_eq "a transient listing failure is retried and passes" "$RC" "0"
expect_eq "...with a second attempt" "$(calls_matching 'pulls?state')" "2"

# A rename into a new number is a claim: git reports it as R100 unless renames are off, and the
# destination must still count (33.sqm moved to 34.sqm claims 34.sqm).
new_repo
git -C "$REPO_DIR" mv "$DIR/33.sqm" "$DIR/34.sqm"
git -C "$REPO_DIR" commit -q -m "feat: rename 33 to 34"
HEAD_SHA="$(git -C "$REPO_DIR" rev-parse HEAD)"
reset_fixtures; write_pulls "$OPEN_1300"
write_files 1300 "[{\"filename\":\"$DIR/34.sqm\",\"status\":\"added\",\"sha\":\"$(blob_of "$CONTENT_THEIRS")\"}]"
run_check 1305
expect_eq "a rename whose destination another open PR claims fails" "$RC" "1"
expect_has "...and names the other PR" "$OUT" "#1300"

# GitHub lists at most 3000 files per PR. A listing at the cap may hide a claim, so it fails closed.
new_repo
commit_file "$DIR/34.sqm" "$CONTENT_OURS"
reset_fixtures; write_pulls "$OPEN_1300"
write_files 1300 "$(jq -nc '[range(3000) | {filename: "docs/f\(.).md", status: "modified", sha: "x"}]')"
run_check 1305
expect_eq "a file listing at the 3000-file cap fails closed" "$RC" "1"
expect_has "...says the listing is capped" "$OUT" "3000"

# The warning names the later PR and says which one to renumber: here #1290 is the earlier number.
new_repo
commit_file "$DIR/34.sqm" "$CONTENT_OURS"
reset_fixtures; write_pulls "$OPEN_1300"
write_files 1300 "[{\"filename\":\"$DIR/34.sqm\",\"status\":\"added\",\"sha\":\"$(blob_of "$CONTENT_THEIRS")\"}]"
run_check 1290
expect_has "the warning says #1300 opened later" "$OUT" "which opened later"
expect_lacks "...and does not say #1300 opened first" "$OUT" "which opened first"

# The base took a number after this branch forked (#1280): develop has 33.sqm with other content, and
# the branch adds its own 33.sqm. The PR listing cannot see this (develop is not an open PR), so the
# check compares against the base itself and fails with no API call.
fork_from() { # <theirs content> <ours content>: develop gets 33.sqm after the fork, the branch adds its own
  REPO_DIR="$(mktemp -d "$WORK/repo.XXXXXX")"
  git -C "$REPO_DIR" init -q -b develop
  git -C "$REPO_DIR" config user.email t@example.com
  git -C "$REPO_DIR" config user.name test
  git -C "$REPO_DIR" config commit.gpgsign false
  mkdir -p "$REPO_DIR/$DIR"
  echo "-- init" >"$REPO_DIR/$DIR/.keep"
  git -C "$REPO_DIR" add -A
  git -C "$REPO_DIR" commit -q -m "chore: init"
  local fork
  fork="$(git -C "$REPO_DIR" rev-parse HEAD)"
  git -C "$REPO_DIR" switch -q -c pr "$fork"
  git -C "$REPO_DIR" switch -q develop
  echo "$1" >"$REPO_DIR/$DIR/33.sqm"
  git -C "$REPO_DIR" add -A
  git -C "$REPO_DIR" commit -q -m "feat: develop takes 33"
  BASE_SHA="$(git -C "$REPO_DIR" rev-parse HEAD)"
  git -C "$REPO_DIR" switch -q pr
  echo "$2" >"$REPO_DIR/$DIR/33.sqm"
  git -C "$REPO_DIR" add -A
  git -C "$REPO_DIR" commit -q -m "feat: pr adds 33"
  HEAD_SHA="$(git -C "$REPO_DIR" rev-parse HEAD)"
}

fork_from "-- develop's 33" "-- our 33"
reset_fixtures; write_pulls '[]'
run_check 1355
expect_eq "a number the base took with other content fails" "$RC" "1"
expect_has "...and says the base took it" "$OUT" "already on the base"
expect_eq "...with no API call" "$(wc -c <"$FAKE_GH_DIR/calls" | tr -d ' ')" "0"

fork_from "-- same 33" "-- same 33"
reset_fixtures; write_pulls '[]'
run_check 1355
expect_eq "the same migration on the base (a stacked copy) passes" "$RC" "0"

echo
if [ "$failures" -eq 0 ]; then echo "all passed"; else echo "$failures failed"; exit 1; fi
