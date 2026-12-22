#!/usr/bin/env bash
# Proves the supabase lane of ci.yml goes red (#1300): a broken migration, a
# failing pgTAP assertion and a failing Deno test. Everything is generated at run
# time in a throwaway directory, with its own Supabase project id and database
# port, so it never touches supabase/ or another local stack. Each red case has a
# control. Needs Docker, the Supabase CLI and Deno (without a `deno` on PATH, a
# Deno container is used).
set -uo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../../.." && pwd)"
ci="$repo/.github/workflows/ci.yml"
db_port="${SUPABASE_RED_DB_PORT:-55532}"
deno_image="denoland/deno:2.1.4"
fail=0

command -v supabase >/dev/null || { echo "FAIL fixture: no supabase CLI"; exit 1; }
docker info >/dev/null 2>&1 || { echo "FAIL fixture: Docker is not running"; exit 1; }

# The services the lane leaves out, read from the lane itself so the two cannot drift.
excluded="$(sed -n 's/^ *run: supabase start -x \([a-z0-9,_-]*\)$/\1/p' "$ci")"
[ -n "$excluded" ] || { echo "FAIL fixture: no 'supabase start -x ...' line in ci.yml"; exit 1; }
grep -q '^ *run: supabase test db$' "$ci" || { echo "FAIL fixture: ci.yml no longer runs 'supabase test db'"; exit 1; }
grep -q '^ *deno test --allow-net=jsr.io$' "$ci" || { echo "FAIL fixture: ci.yml no longer runs 'deno test --allow-net=jsr.io'"; exit 1; }

tmp="$(mktemp -d)"
proj="$tmp/project"
cleanup() {
  supabase stop --no-backup --workdir "$proj" >/dev/null 2>&1
  rm -rf "$tmp"
}
trap cleanup EXIT

mkdir -p "$proj/supabase/migrations" "$proj/supabase/tests/database" "$proj/supabase/functions/fixture"
sed -e "s/^project_id = .*/project_id = \"muviss-red-$$\"/" \
  -e "/^\[db\]\$/,/^\[db\./ s/^port = .*/port = $db_port/" \
  -e "/^\[db\]\$/,/^\[db\./ s/^shadow_port = .*/shadow_port = $((db_port - 2))/" \
  "$repo/supabase/config.toml" > "$proj/supabase/config.toml"
grep -q "^port = $db_port\$" "$proj/supabase/config.toml" || { echo "FAIL fixture: could not move the database port"; exit 1; }
cp "$repo/supabase/functions/deno.json" "$proj/supabase/functions/"

# check <name> <want: red|green> <text a red run must print> <command...>
check() {
  local name="$1" want="$2" text="$3" got
  shift 3
  "$@" >"$tmp/run.log" 2>&1; got=$?
  if [ "$want" = green ] && [ "$got" -eq 0 ]; then
    echo "ok   $name (exit 0)"
  elif [ "$want" = red ] && [ "$got" -ne 0 ] && grep -qF -- "$text" "$tmp/run.log"; then
    echo "ok   $name (exit $got)"
  else
    # A red run without the expected text failed for some other reason, which proves nothing.
    echo "FAIL $name: exit $got, wanted $want"; tail -30 "$tmp/run.log"; fail=1
  fi
}

start() { supabase start -x "$excluded" --workdir "$proj"; }
stop() { supabase stop --no-backup --workdir "$proj" >/dev/null 2>&1; }

migration="$proj/supabase/migrations/20200101000000_fixture.sql"
printf 'create table public.fixture (id integer primary key references public.no_such_table (id));\n' > "$migration"
check "migrations: a broken migration fails supabase start" red 'does not exist (SQLSTATE 42P01)' start
stop

printf 'create table public.fixture (id integer primary key);\n' > "$migration"
check "migrations: a good migration starts" green - start

pgtap="$proj/supabase/tests/database/fixture_test.sql"
pgtap_file() { # <expected column name>
  cat > "$pgtap" <<SQL
begin;
create extension if not exists pgtap with schema extensions;
select plan(1);
select has_column('public', 'fixture', '$1', 'fixture has the column');
select * from finish();
rollback;
SQL
}
pgtap_file no_such_column
check "pgTAP: a failing assertion fails supabase test db" red 'Failed test' supabase test db --workdir "$proj"
pgtap_file id
check "pgTAP: a passing assertion passes" green - supabase test db --workdir "$proj"
stop

deno_test() {
  if command -v deno >/dev/null; then
    (cd "$proj/supabase/functions" && NO_COLOR=1 deno test --allow-net=jsr.io)
  else
    docker run --rm -e NO_COLOR=1 -v "$proj/supabase/functions:/functions" -w /functions "$deno_image" test --allow-net=jsr.io
  fi
}
test_file="$proj/supabase/functions/fixture/fixture_test.ts"
printf 'Deno.test("fixture", () => {\n  throw new Error("fixture red case");\n});\n' > "$test_file"
check "Deno: a failing test fails deno test" red 'fixture red case' deno_test
printf 'Deno.test("fixture", () => {});\n' > "$test_file"
check "Deno: a passing test passes" green - deno_test

exit $fail
