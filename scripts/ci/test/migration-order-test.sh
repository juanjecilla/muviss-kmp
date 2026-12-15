#!/bin/bash
# Tests for scripts/ci/check-migration-order.sh (#727), against throwaway git repos.
#   scripts/ci/test/migration-order-test.sh
set -uo pipefail
CI="$(cd "$(dirname "$0")/.." && pwd)"
failures=0
pass() { printf '  \033[32mok\033[0m   %s\n' "$1"; }
fail() { printf '  \033[31mFAIL\033[0m %s\n' "$1"; failures=$((failures + 1)); }
expect_eq() { if [ "$2" = "$3" ]; then pass "$1"; else fail "$1: expected '$3', got '$2'"; fi; }

# A repo whose develop has one migration, with a feature branch cut from it.
new_repo() {
  local dir
  dir="$(mktemp -d)"
  git -C "$dir" init -q -b develop
  git -C "$dir" config user.email t@example.com
  git -C "$dir" config user.name test
  git -C "$dir" config commit.gpgsign false
  mkdir -p "$dir/supabase/migrations"
  echo "-- base" >"$dir/supabase/migrations/20261027000000_taste_profile.sql"
  git -C "$dir" add -A
  git -C "$dir" commit -q -m "chore: init"
  echo "$dir"
}
add_on() { # <repo> <branch> <file>  adds a migration on a branch, ready to check
  git -C "$1" switch -q -c "$2" develop 2>/dev/null || git -C "$1" switch -q "$2"
  echo "-- $3" >"$1/supabase/migrations/$3"
  git -C "$1" add -A
  git -C "$1" commit -q -m "feat(sync): $3"
}
check() { (cd "$1" && "$CI/check-migration-order.sh" develop >/dev/null 2>&1); echo $?; }

echo "check-migration-order.sh (#727)"

r="$(new_repo)"
git -C "$r" switch -q -c nothing develop
expect_eq "a change that adds no migration passes" "$(check "$r")" "0"

r="$(new_repo)"; add_on "$r" after 20261101000000_cowatch.sql
expect_eq "a migration after develop's newest passes" "$(check "$r")" "0"

r="$(new_repo)"; add_on "$r" before 20261020000000_held.sql
expect_eq "a migration before develop's newest fails" "$(check "$r")" "1"

# #1395: the promotion names the release head without checking it out; the checkout stays on develop.
r="$(new_repo)"; add_on "$r" before 20261020000000_held.sql; git -C "$r" switch -q develop
expect_eq "MIGRATION_HEAD judges a head that is not checked out" \
  "$(cd "$r" && MIGRATION_HEAD=before "$CI/check-migration-order.sh" develop >/dev/null 2>&1; echo $?)" "1"
expect_eq "MIGRATION_HEAD naming no commit fails, never passes" \
  "$(cd "$r" && MIGRATION_HEAD=no-such-ref "$CI/check-migration-order.sh" develop >/dev/null 2>&1; echo $?)" "1"

r="$(new_repo)"; add_on "$r" same 20261027000000_same.sql
expect_eq "a timestamp equal to develop's newest fails (strictly after)" "$(check "$r")" "1"

r="$(new_repo)"; add_on "$r" noprefix add_something.sql
expect_eq "a name with no 14-digit timestamp fails" "$(check "$r")" "1"

# The held migration: the branch is cut before develop gains a newer one, so its own
# timestamp is later than the branch base but earlier than develop's newest now.
r="$(new_repo)"; add_on "$r" held 20261030000000_held.sql
git -C "$r" switch -q develop
echo "-- later" >"$r/supabase/migrations/20261101000000_later.sql"; git -C "$r" add -A; git -C "$r" commit -q -m "feat(x): later"
git -C "$r" switch -q held
expect_eq "a branch overtaken by develop's newer migration fails" "$(check "$r")" "1"

# The same migration committed independently on both sides: develop took it after the branch was
# cut, so the three-dot diff lists it as added, but it is already on develop and is not judged.
r="$(new_repo)"; add_on "$r" both 20261101000000_both.sql
git -C "$r" switch -q develop
echo "-- both" >"$r/supabase/migrations/20261101000000_both.sql"; git -C "$r" add -A; git -C "$r" commit -q -m "feat(x): both"
git -C "$r" switch -q both
expect_eq "a migration develop also committed, identically, passes" "$(check "$r")" "0"

# A migration already on develop is not an addition: a rename of it is not judged here.
r="$(new_repo)"; git -C "$r" switch -q -c touch develop
echo "-- edited" >>"$r/supabase/migrations/20261027000000_taste_profile.sql"; git -C "$r" add -A; git -C "$r" commit -q -m "fix(x): edit"
expect_eq "an edit to a migration already on develop passes" "$(check "$r")" "0"

# An unreadable base fails closed rather than passing every file.
r="$(new_repo)"; add_on "$r" after 20261101000000_cowatch.sql
expect_eq "a base that is not a commit fails closed" "$(cd "$r" && "$CI/check-migration-order.sh" origin/missing >/dev/null 2>&1; echo $?)" "1"

# --push (#1281): the base is the branch's tip before the push, not the tip itself.
push_check() { (cd "$1" && "$CI/check-migration-order.sh" --push "$2" >/dev/null 2>&1); echo $?; }
tip() { git -C "$1" rev-parse "$2"; }
ZERO=0000000000000000000000000000000000000000

echo "check-migration-order.sh --push (#1281)"

# A push that adds a migration after develop's newest passes.
r="$(new_repo)"; before="$(tip "$r" develop)"
echo "-- later" >"$r/supabase/migrations/20261101000000_later.sql"; git -C "$r" add -A; git -C "$r" commit -q -m "feat(x): later"
expect_eq "a develop push adding a migration after its previous tip passes" "$(push_check "$r" "$before")" "0"

# RED: the develop push compares with its own tip, so the old check was vacuous here. The new
# mode judges the same push against the tip it was pushed on top of.
r="$(new_repo)"; before="$(tip "$r" develop)"
echo "-- held" >"$r/supabase/migrations/20261020000000_held.sql"; git -C "$r" add -A; git -C "$r" commit -q -m "feat(x): held"
expect_eq "the old self-comparison is vacuous on the same push (why --push exists)" \
  "$(cd "$r" && "$CI/check-migration-order.sh" HEAD >/dev/null 2>&1; echo $?)" "0"
expect_eq "a develop push adding a migration before its previous tip fails" "$(push_check "$r" "$before")" "1"

# The race from #1281: a PR is green against an older develop, develop takes a newer migration,
# then the stale PR lands (its own check already passed, and develop is not strict).
r="$(new_repo)"; add_on "$r" stale 20261030000000_stale.sql
git -C "$r" switch -q develop
echo "-- newer" >"$r/supabase/migrations/20261101000000_newer.sql"; git -C "$r" add -A; git -C "$r" commit -q -m "feat(x): newer"
before="$(tip "$r" develop)"
git -C "$r" cherry-pick stale >/dev/null
expect_eq "a stale green PR landing after a newer migration fails on the develop push" "$(push_check "$r" "$before")" "1"

# A multi-commit push: the bad migration is in the middle commit, not the last one.
r="$(new_repo)"; before="$(tip "$r" develop)"
echo "-- a" >"$r/supabase/migrations/20261101000000_a.sql"; git -C "$r" add -A; git -C "$r" commit -q -m "feat(x): a"
echo "-- bad" >"$r/supabase/migrations/20261020000000_bad.sql"; git -C "$r" add -A; git -C "$r" commit -q -m "feat(x): bad"
echo "-- c" >"$r/supabase/migrations/20261201000000_c.sql"; git -C "$r" add -A; git -C "$r" commit -q -m "feat(x): c"
expect_eq "a multi-commit push with a bad migration in the middle fails" "$(push_check "$r" "$before")" "1"

r="$(new_repo)"; before="$(tip "$r" develop)"
echo "-- a" >"$r/supabase/migrations/20261101000000_a.sql"; git -C "$r" add -A; git -C "$r" commit -q -m "feat(x): a"
echo "-- b" >"$r/supabase/migrations/20261102000000_b.sql"; git -C "$r" add -A; git -C "$r" commit -q -m "feat(x): b"
expect_eq "a multi-commit push of in-order migrations passes" "$(push_check "$r" "$before")" "0"

# A push that adds no migration passes, even with later commits on top.
r="$(new_repo)"; before="$(tip "$r" develop)"
echo "x" >"$r/README"; git -C "$r" add -A; git -C "$r" commit -q -m "docs: x"
expect_eq "a push that adds no migration passes" "$(push_check "$r" "$before")" "0"

# A new branch (all-zero before) is judged against origin/develop, the branch it is cut from.
r="$(new_repo)"; git -C "$r" update-ref refs/remotes/origin/develop develop
git -C "$r" switch -q -c release/1.0.0 develop
echo "-- early" >"$r/supabase/migrations/20261020000000_early.sql"; git -C "$r" add -A; git -C "$r" commit -q -m "feat(x): early"
expect_eq "a new branch adding a migration before develop's newest fails" "$(push_check "$r" "$ZERO")" "1"
r="$(new_repo)"; git -C "$r" update-ref refs/remotes/origin/develop develop
git -C "$r" switch -q -c release/1.0.1 develop
echo "-- late" >"$r/supabase/migrations/20261101000000_late.sql"; git -C "$r" add -A; git -C "$r" commit -q -m "feat(x): late"
expect_eq "a new branch adding a migration after develop's newest passes" "$(push_check "$r" "$ZERO")" "0"

# An unreadable previous tip fails closed (a force-pushed or fetched-away commit is not an empty base).
r="$(new_repo)"; add_on "$r" after 20261101000000_cowatch.sql
expect_eq "a push whose previous tip is not in the checkout fails closed" \
  "$(push_check "$r" 1111111111111111111111111111111111111111)" "1"
expect_eq "a push without a before sha is a usage error" "$(cd "$r" && "$CI/check-migration-order.sh" --push >/dev/null 2>&1; echo $?)" "1"

# A push's check is judged against its own before-sha, so a later push must never cancel an earlier
# push's run before its migration step runs (#1334). Only pull requests may be cancelled, and each
# push gets its own concurrency group so GitHub cannot replace a queued push run either.
echo "ci.yml concurrency keeps every push's run (#1334)"
WORKFLOW="$CI/../../.github/workflows/ci.yml"
conc="$(ruby -ryaml -e 'c = YAML.load_file(ARGV[0])["concurrency"]; puts c["group"], c["cancel-in-progress"].to_s' "$WORKFLOW" 2>/dev/null)"
expect_eq "cancel-in-progress is true only for pull requests" \
  "$(sed -n 2p <<<"$conc")" "\${{ github.event_name == 'pull_request' }}"
expect_eq "a push gets its own group (its run_id), so no push run is cancelled or replaced" \
  "$(sed -n 1p <<<"$conc")" "\${{ github.workflow }}-\${{ github.event_name == 'pull_request' && github.ref || github.run_id }}"

echo
if [ "$failures" -eq 0 ]; then echo "all passed"; else echo "$failures failed"; exit 1; fi
