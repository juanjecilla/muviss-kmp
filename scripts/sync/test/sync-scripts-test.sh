#!/bin/bash
# Tests for the sync verification scripts (#940, #936). No device, no network,
# no Supabase: adb, supabase and curl are stubs that record every call and
# answer with the statuses a test asks for. sqlite3 and python3 are the real
# ones, because the local session writes a real database and reads real JSON.
#
# A refusal is proven by the call log staying empty, not by its message. A
# failure is proven by its exit status and by the success line being absent.
#
#   scripts/sync/test/sync-scripts-test.sh
#
# Needs bash, sqlite3 and python3 on the path (pr-guards.yml runs it on Ubuntu).
set -uo pipefail
SYNC="$(cd "$(dirname "$0")/.." && pwd)"
REPO_ROOT="$(cd "$SYNC/../.." && pwd)"
failures=0
pass() { printf '  \033[32mok\033[0m   %s\n' "$1"; }
fail() { printf '  \033[31mFAIL\033[0m %s\n' "$1"; failures=$((failures + 1)); }

# A developer's shell may carry these; the tests must not see them.
unset MUVISS_SUPABASE_TARGET MUVISS_PROJECT_REF SUPABASE_PROJECT_REF MUVISS_I_MEAN_PROD MUVISS_DEVICE

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
CALLS="$WORK/calls.log"
BIN="$WORK/bin"
mkdir -p "$BIN"

# adb: device calls fail, except the two sync-status needs on a device: the device
# list (one attached) and the app database, copied from FAKE_DEVICE_DB.
cat > "$BIN/adb" <<'EOF'
#!/bin/bash
echo "adb $*" >> "$CALLS"
case "$*" in
  devices) printf 'List of devices attached\nemulator-5554\tdevice\n'
    [ -n "${FAKE_TWO_DEVICES:-}" ] && printf 'emulator-5556\tdevice\n' ;;
  *"exec-out run-as"*"databases/muviss.db")
    [ -n "${FAKE_DEVICE_DB:-}" ] && cat "$FAKE_DEVICE_DB" || exit 1 ;;
  *) exit 1 ;;
esac
EOF

# supabase: `status -o json` on the local target, `projects api-keys` on hosted ones.
cat > "$BIN/supabase" <<'EOF'
#!/bin/bash
echo "supabase $*" >> "$CALLS"
[ -n "${SUPA_DOWN:-}" ] && exit 1
case "$*" in
  "status -o json")
    echo '{"API_URL":"http://127.0.0.1:54321","SERVICE_ROLE_KEY":"svc-key","ANON_KEY":"anon-key"}' ;;
  "projects api-keys"*)
    echo '[{"name":"anon","api_key":"anon-key"}]' ;;
  *) exit 1 ;;
esac
EOF

# curl: routes on the URL and answers with the status the test sets. With -w it
# prints the body and then the status, as the helper in lib.sh expects. A count
# request writes its Content-Range into the -D file. Its arguments carry keys, so
# only the route is logged.
cat > "$BIN/curl" <<'EOF'
#!/bin/bash
args="$*"
headers=""
prev=""
for a in "$@"; do
  [ "$prev" = "-D" ] && headers="$a"
  prev="$a"
done
# verify-rls (#1024) tells the anonymous and the owner reads apart: an owner request
# carries an Authorization header, an anonymous one does not. Its probe rows carry
# "rls-probe", its anonymous writes come without a token and are refused with 42501.
if [[ "$args" == *"/auth/v1/admin/users"* ]]; then route=auth-admin; code=${CURL_ADMIN:-200}; body='{"id":"x"}'
elif [[ "$args" == *"/auth/v1/token"* ]]; then route=auth-token; code=${CURL_TOKEN_CODE:-200}; body=${CURL_TOKEN_BODY-'{"access_token":"tok.ABC.def"}'}
elif [[ "$args" == *"/rest/v1/entitlement"* && "$args" == *"Bearer svc-key"* ]]; then route=entitlement-grant; code=${CURL_GRANT:-201}; body=''
elif [[ "$args" == *"count=exact"* ]]; then
  route=rest-count; code=${CURL_COUNT:-200}; body=''
  [ -n "$headers" ] && printf 'Content-Range: 0-0/%s\r\n' "${CURL_COUNT_TOTAL:-7}" > "$headers"
# A DELETE holds the grants the migrations give: the service role may delete anything, the
# app's token may not delete from the three tables with no DELETE grant (#1495, #814).
elif [[ "$args" == *"-X DELETE"* && "$args" == *"Bearer svc-key"* ]]; then route=rest-delete-admin; code=${CURL_ADMIN_DELETE:-204}; body=''
elif [[ "$args" == *"-X DELETE"* && ( "$args" == *"/rest/v1/display_preferences?"* || "$args" == *"/rest/v1/muted_genre_choice?"* || "$args" == *"/rest/v1/muted_genre?"* ) ]]; then route=rest-delete-denied; code=403; body='{"code":"42501","message":"permission denied for table"}'
elif [[ "$args" == *"-X DELETE"* ]]; then route=rest-delete; code=${CURL_DELETE:-204}; body=''
elif [[ "$args" == *"-X POST"* && "$args" == *Authorization* ]]; then route=rls-probe-write; code=${CURL_PROBE_WRITE:-${CURL_WRITE:-201}}; body=''
elif [[ "$args" == *"-X POST"* ]]; then route=rls-anon-write; code=${CURL_ANON_WRITE:-401}; body='{"code":"42501","message":"new row violates row-level security policy"}'
elif [[ "$args" == *"rls-probe"* && "$args" == *Authorization* ]]; then route=rls-probe-read; code=${CURL_PROBE_READ_CODE:-200}; body=${CURL_PROBE_READ-'[{"id":"rls-probe"}]'}
elif [[ "$args" == *"select=user_id"* ]]; then route=rls-own-row-read; code=${CURL_OWN_ROW_CODE:-200}; body=${CURL_OWN_ROW-'[{"user_id":"me"}]'}
elif [[ "$args" == *"select=title,rating"* ]]; then route=rest-row; code=${CURL_ROW_CODE:-200}; body=${CURL_ROW:-'[{"title":"seed","rating":8}]'}
elif [[ "$args" == *"select=*"* && "$args" != *Authorization* ]]; then route=rls-anon-read; code=${CURL_ANON_READ_CODE:-200}; body=${CURL_ANON_READ-'[]'}
elif [[ "$args" == *"select=*"* ]]; then route=rest-read; code=${CURL_READ_CODE:-200}; body=${CURL_READ:-[]}
elif [[ "$args" == *"episode_progress?select"* ]]; then route=rest-page; code=${CURL_PAGE_CODE:-200}; body=${CURL_PAGE:-[]}
elif [[ "$args" == *"/rest/v1/"* ]]; then route=rest-write; code=${CURL_WRITE:-201}; body=''
else route=other; code=200; body=''
fi
echo "curl $route" >> "$CALLS"
# A probe write whose response is lost: curl fails, though the row may have landed.
[ "$route" = rls-probe-write ] && [ -n "${CURL_LOST_RESPONSE:-}" ] && exit 28
case "$args" in
  *-w*) printf '%s\n%s' "$body" "$code" ;;
  *) printf '%s' "$body" ;;
esac
EOF
chmod +x "$BIN"/*

# Runs one script from the repo root against the stubs, with MUVISS_SUPABASE_TARGET
# set to $1 (empty for the default). Sets RC and OUT (stdout and stderr) and
# clears the call log first. Environment set by the caller reaches the stubs.
run() {
  local target="$1" script="$2"; shift 2
  : > "$CALLS"
  OUT="$(cd "$REPO_ROOT" && env PATH="$BIN:/usr/bin:/bin" ADB="$BIN/adb" CALLS="$CALLS" \
      ${target:+MUVISS_SUPABASE_TARGET=$target} bash "$SYNC/$script" "$@" 2>&1)"
  RC=$?
}

# Sources lib.sh with the stubs on the path, on the local target, and runs the
# snippet $1 in it. Sets RC and OUT the same way.
lib() {
  : > "$CALLS"
  OUT="$(cd "$REPO_ROOT" && env PATH="$BIN:/usr/bin:/bin" ADB="$BIN/adb" CALLS="$CALLS" \
      MUVISS_SUPABASE_TARGET=local bash -c ". scripts/sync/lib.sh; $1" 2>&1)"
  RC=$?
}

no_calls() { [ ! -s "$CALLS" ]; }

echo "device scripts refuse the local stack, before any call"

run local verify-migration.sh --force
if [ "$RC" -ne 0 ] && grep -q "needs an Android device" <<<"$OUT"; then
  pass "verify-migration refuses local, even with --force"
else fail "verify-migration local --force: rc=$RC out=$OUT"; fi
if no_calls; then pass "verify-migration local makes no adb, supabase or curl call"
else fail "verify-migration local called: $(cat "$CALLS")"; fi

run local verify-migration.sh
if grep -q "needs an Android device" <<<"$OUT" && no_calls; then
  pass "verify-migration refuses local before the --force check"
else fail "verify-migration local without --force: out=$OUT calls=$(cat "$CALLS")"; fi

run local sync-status.sh
if [ "$RC" -ne 0 ] && grep -q "needs an Android device" <<<"$OUT" && grep -q "verify-rls.sh" <<<"$OUT"; then
  pass "sync-status refuses local and names the scripts to run instead"
else fail "sync-status local: rc=$RC out=$OUT"; fi
if no_calls; then pass "sync-status local makes no adb, supabase or curl call"
else fail "sync-status local called: $(cat "$CALLS")"; fi

run local diagnose-signin.sh
if [ "$RC" -ne 0 ] && grep -q "needs an Android device" <<<"$OUT" && no_calls; then
  pass "diagnose-signin refuses local before its first request"
else fail "diagnose-signin local: rc=$RC out=$OUT calls=$(cat "$CALLS")"; fi

echo "hosted targets are not refused"

run "" verify-migration.sh
if [ "$RC" -eq 1 ] && grep -q "wipes the app's data" <<<"$OUT" && no_calls; then
  pass "verify-migration on the default target still asks for --force first"
else fail "verify-migration default: rc=$RC out=$OUT calls=$(cat "$CALLS")"; fi

echo "a local session that cannot be created fails closed"

D="$WORK/s-down"; mkdir -p "$D"
SUPA_DOWN=1 lib "pull_database '$D'"
if [ "$RC" -ne 0 ] && [ ! -e "$D/muviss.db" ]; then pass "stack not running: pull_database fails, no database written"
else fail "stack down: rc=$RC db=$(ls "$D")"; fi

D="$WORK/s-422"; mkdir -p "$D"
CURL_ADMIN=422 lib "pull_database '$D'"
if [ "$RC" -ne 0 ] && [ ! -e "$D/muviss.db" ]; then pass "admin create refused: pull_database fails, no database written"
else fail "admin 422: rc=$RC db=$(ls "$D")"; fi

D="$WORK/s-notoken"; mkdir -p "$D"
CURL_TOKEN_BODY='{"error":"invalid_grant"}' CURL_TOKEN_CODE=400 lib "pull_database '$D'"
if [ "$RC" -ne 0 ] && [ ! -e "$D/muviss.db" ]; then pass "no access token: pull_database fails, no database written"
else fail "no token: rc=$RC db=$(ls "$D")"; fi

D="$WORK/s-nogrant"; mkdir -p "$D"
CURL_GRANT=401 lib "pull_database '$D'"
if [ "$RC" -ne 0 ] && [ ! -e "$D/muviss.db" ] && ! grep -q "curl auth-token" "$CALLS"; then
  pass "entitlement grant refused: pull_database fails before minting a token"
else fail "grant 401: rc=$RC db=$(ls "$D") calls=$(cat "$CALLS")"; fi

D="$WORK/s-ok"; mkdir -p "$D"
lib "db=\$(pull_database '$D') && access_token \"\$db\""
if [ "$RC" -eq 0 ] && [ "$OUT" = "tok.ABC.def" ]; then pass "happy path: the token is in the stand-in database, and nothing else is printed"
else fail "happy path: rc=$RC out=$OUT"; fi

echo "a failed cleanup never reads as cleaned up"

lib "ANON=a; TOKEN=t; probe_cleanup 'http://x/rest/v1/collection_entry' 'media_id=eq.probe'"
if [ "$RC" -eq 0 ] && grep -q "cleaned up: collection_entry" <<<"$OUT"; then pass "a 204 delete reports cleaned up"
else fail "delete 204: rc=$RC out=$OUT"; fi

CURL_DELETE=503 lib "ANON=a; TOKEN=t; probe_cleanup 'http://x/rest/v1/collection_entry' 'media_id=eq.probe'"
if [ "$RC" -ne 0 ] && grep -q "CLEANUP FAILED (HTTP 503)" <<<"$OUT" && ! grep -q "cleaned up" <<<"$OUT"; then
  pass "a 503 delete reports failure, says rows may remain, and prints the filter"
else fail "delete 503: rc=$RC out=$OUT"; fi

CURL_PAGE_CODE=503 CURL_PAGE='<html>upstream</html>' CURL_DELETE=503 run local verify-pagination.sh
if [ "$RC" -ne 0 ] && grep -q "may remain" <<<"$OUT" && ! grep -q "cleaned up" <<<"$OUT"; then
  pass "verify-pagination with a refused page and a refused cleanup fails and says rows may remain"
else fail "pagination 503s: rc=$RC out=$OUT"; fi

CURL_WRITE=503 run local verify-pagination.sh
if [ "$RC" -ne 0 ] && grep -q "not every probe row was inserted" <<<"$OUT"; then
  pass "verify-pagination with refused inserts fails"
else fail "pagination refused inserts: rc=$RC out=$OUT"; fi

echo "sync-status lists every synced table, and never prints a blank cell"

status="$SYNC/sync-status.sh"
for t in collectionEntry episodeProgress episodePlay triageDecision mediaList listEntry triageSnooze tasteProfile; do
  if grep -q "^paste_row $t " "$status"; then pass "sync-status has a row for $t"
  else fail "sync-status has no row for $t"; fi
done
if grep -q "FROM syncCursor" "$status" && ! grep -q "SELECT.*syncCursorEpochMs" "$status"; then
  pass "sync-status reads the per-table syncCursor, not the dead appSettings column"
else fail "sync-status still reads appSettings.syncCursorEpochMs"; fi
if ! grep -qE '^paste_row .*\$\(sqlite3' "$status"; then
  pass "no device count bypasses db_count, so none can print blank"
else fail "a device count in sync-status is not routed through db_count"; fi

# A device with every table sync-status reads. Counts: 5 rows, 2 dirty, per table.
DEVICE_DB="$WORK/device.db"
{
  echo "CREATE TABLE syncAccount(accessToken TEXT, email TEXT, backendId TEXT, expiresAtEpochMs INTEGER);"
  echo "INSERT INTO syncAccount VALUES('tok.ABC.def','a@b.test','backend-1',1);"
  echo "CREATE TABLE appSettings(id INTEGER PRIMARY KEY, lastSyncedAtEpochMs INTEGER);"
  echo "INSERT INTO appSettings VALUES(0, 1234);"
  echo "CREATE TABLE syncCursor(tableName TEXT PRIMARY KEY, seq INTEGER);"
  echo "INSERT INTO syncCursor VALUES('collection_entry', 42);"
  for t in collectionEntry episodeProgress episodePlay triageDecision mediaList listEntry triageSnooze tasteProfile; do
    echo "CREATE TABLE $t(id TEXT, isDirty INTEGER);"
    echo "INSERT INTO $t VALUES('a',1),('b',1),('c',0),('d',0),('e',0);"
  done
} | sqlite3 "$DEVICE_DB"

# Rows of the device table: a name followed by three cells, each a count or "?".
table_rows() { grep -E '^(collectionEntry|episodeProgress|episodePlay|triageDecision|mediaList|listEntry|triageSnooze|tasteProfile) ' <<<"$OUT"; }

FAKE_DEVICE_DB="$DEVICE_DB" CURL_COUNT_TOTAL=7 run "" sync-status.sh
if [ "$RC" -eq 0 ] && grep -q "last synced : 1234" <<<"$OUT" && grep -q "  collection_entry = 42" <<<"$OUT"; then
  pass "the cursor and the last-sync time are printed"
else fail "cursor and last sync: rc=$RC out=$OUT"; fi

if [ "$(table_rows | wc -l | tr -d ' ')" -eq 8 ] && [ "$(table_rows | grep -cE ' +5 +2 +7$')" -eq 8 ]; then
  pass "all eight synced tables are listed, with device, dirty and server counts"
else fail "table listing: $(table_rows)"; fi

FAKE_DEVICE_DB="$DEVICE_DB" CURL_COUNT=503 run "" sync-status.sh
if [ "$(table_rows | grep -cE ' +5 +2 +\?$')" -eq 8 ]; then
  pass "a refused server count prints ? in every row, not a blank"
else fail "refused server counts: $(table_rows)"; fi

# A table the device does not have: its cells say ?, and the rest still print.
MISSING_TABLE_DB="$WORK/device-no-snooze.db"
cp "$DEVICE_DB" "$MISSING_TABLE_DB"
sqlite3 "$MISSING_TABLE_DB" "DROP TABLE triageSnooze;"
FAKE_DEVICE_DB="$MISSING_TABLE_DB" run "" sync-status.sh
if grep -qE '^triageSnooze +\? +\? +7$' <<<"$OUT" && grep -qE '^collectionEntry +5 +2 +7$' <<<"$OUT"; then
  pass "an unreadable device count prints ?, and the other rows are unchanged"
else fail "missing device table: $(table_rows)"; fi

NO_CURSOR_DB="$WORK/device-no-cursor.db"
cp "$DEVICE_DB" "$NO_CURSOR_DB"
sqlite3 "$NO_CURSOR_DB" "DROP TABLE syncCursor;"
FAKE_DEVICE_DB="$NO_CURSOR_DB" run "" sync-status.sh
if grep -q "^  ?$" <<<"$OUT"; then pass "an unreadable cursor table prints ?, not never pulled"
else fail "missing cursor table: out=$OUT"; fi

# The reserved `_lastFullPullAt` row is not a cursor: it is left out of the list,
# and a device with only that row has never pulled a table, so it says none.
RESERVED_DB="$WORK/device-reserved-and-cursor.db"
cp "$DEVICE_DB" "$RESERVED_DB"
sqlite3 "$RESERVED_DB" "INSERT INTO syncCursor VALUES('_lastFullPullAt', 1700000000000);"
FAKE_DEVICE_DB="$RESERVED_DB" run "" sync-status.sh
if grep -q "  collection_entry = 42" <<<"$OUT" && ! grep -q "_lastFullPullAt" <<<"$OUT"; then
  pass "a real cursor is listed and the reserved _lastFullPullAt row is not"
else fail "reserved row beside a cursor: out=$OUT"; fi

RESERVED_ONLY_DB="$WORK/device-reserved-only.db"
cp "$DEVICE_DB" "$RESERVED_ONLY_DB"
sqlite3 "$RESERVED_ONLY_DB" "DELETE FROM syncCursor; INSERT INTO syncCursor VALUES('_lastFullPullAt', 1700000000000);"
FAKE_DEVICE_DB="$RESERVED_ONLY_DB" run "" sync-status.sh
if [ "$RC" -eq 0 ] && grep -q "^  none$" <<<"$OUT" && ! grep -q "_lastFullPullAt" <<<"$OUT"; then
  pass "only the reserved row present: the list says none, as for a device that never pulled"
else fail "reserved row only: rc=$RC out=$OUT"; fi

echo "verify-rls checks each table against a row the owner wrote (#1024)"

# The table names a set of migration files create, one per line, each in full. A
# declaration whose name cannot be read, or that is outside public, fails the read, so
# a new form cannot slip past the gate unseen (#1698). Comments are stripped first, and
# statements are split on `;`, so a create table is read whatever its line breaks.
created_tables() {
  python3 -I - "$@" <<'PY'
import re, sys
# Any `create <words> table` is read, so a modifier cannot hide a table from the gate. Only
# plain and UNLOGGED tables are public tables the gate can name; any other modifier (TEMP,
# TEMPORARY, GLOBAL, ...) fails it, as does a name it cannot read.
CREATE = re.compile(r'\bcreate\s+(?:\w+\s+)*table\b', re.I)
DECL = re.compile(r'\s*create\s+((?:\w+\s+)*)table\s+(?:if\s+not\s+exists\s+)?'
                  r'((?:"[^"]+"|[A-Za-z_][A-Za-z0-9_]*)(?:\s*\.\s*(?:"[^"]+"|[A-Za-z_][A-Za-z0-9_]*))?)', re.I)
def fail(msg):
    print(msg, file=sys.stderr); sys.exit(2)
for path in sys.argv[1:]:
    text = re.sub(r'--[^\n]*', '', open(path, encoding='utf-8').read())
    for stmt in text.split(';'):
        if not CREATE.search(stmt):
            continue
        m = DECL.match(stmt)
        if not m:
            fail(f"{path}: cannot read a CREATE TABLE name: {' '.join(stmt.split())[:80]}")
        modifiers = [w.lower() for w in m.group(1).split()]
        if modifiers not in ([], ['unlogged']):
            fail(f"{path}: unsupported CREATE TABLE form ({' '.join(modifiers).upper()}): {' '.join(stmt.split())[:80]}")
        parts = [p.strip().strip('"') for p in re.split(r'\s*\.\s*', m.group(2))]
        if parts[-1].lower() == 'if':
            fail(f"{path}: cannot read a CREATE TABLE name: {' '.join(stmt.split())[:80]}")
        if len(parts) == 2 and parts[0] != 'public':
            fail(f"{path}: table outside public: {m.group(2)}")
        print(parts[-1])
PY
}

# The names in `created` that the RLS list `listed` (space separated) does not name.
# entitlement is exempt: no client may write it, so it has no probe row (#1698).
# Fails, printing nothing, when a declaration cannot be read.
unlisted_tables() {
  local listed=" $1 " created t
  shift
  created="$(created_tables "$@")" || return 2
  for t in $created; do
    [ "$t" = entitlement ] && continue
    case "$listed" in *" $t "*) ;; *) printf '%s ' "$t" ;; esac
  done
}

# Every table a migration creates, but entitlement, is in verify-rls's list (#1698).
rls_tables="$(sed -n '/^TABLES="/,/"$/p' "$SYNC/verify-rls.sh" | sed 's/^TABLES=//' | tr -d '"' | tr '\n' ' ')"
created="$(created_tables "$REPO_ROOT"/supabase/migrations/*.sql 2>/dev/null)"
unlisted="$(unlisted_tables "$rls_tables" "$REPO_ROOT"/supabase/migrations/*.sql 2>/dev/null)"
if [ -n "$created" ] && [ -z "$unlisted" ]; then pass "every table the migrations create is in verify-rls's list"
else fail "verify-rls does not check: $unlisted (or a CREATE TABLE could not be read)"; fi

# The extractor, on declarations the old pattern cut short or skipped: a digit in the
# name, a quoted name, a line break inside the statement, no schema, and a comment that
# mentions one. Each must come out in full.
FORMS_DIR="$WORK/forms"
mkdir -p "$FORMS_DIR"
cat > "$FORMS_DIR/forms.sql" <<'SQL'
create table if not exists public.muted_genre2 (id bigint);
CREATE TABLE "public"."quoted_one" (id bigint);
create table if not exists
  public.multi_line (
  id bigint
);
create table plain_one (id int); -- create table commented_out (x int);
SQL
if [ "$(created_tables "$FORMS_DIR/forms.sql" | tr '\n' ' ')" = "muted_genre2 quoted_one multi_line plain_one " ]; then
  pass "the table-name read gives every name in full: digits, quotes, line breaks, no schema, no comment"
else fail "name extraction: $(created_tables "$FORMS_DIR/forms.sql" | tr '\n' ' ')"; fi

# An unlisted table is caught even when its name starts with a listed one: the old pattern
# read muted_genre2 as muted_genre, and the gate passed.
printf 'create table if not exists public.muted_genre2 (id bigint);\n' > "$FORMS_DIR/unlisted.sql"
if [ "$(unlisted_tables " muted_genre " "$FORMS_DIR/unlisted.sql")" = "muted_genre2 " ]; then
  pass "a table named after a listed one (muted_genre2 beside muted_genre) is reported as unlisted"
else fail "prefix-named table not reported: $(unlisted_tables " muted_genre " "$FORMS_DIR/unlisted.sql")"; fi

# A declaration the read cannot parse, or one outside public, fails the gate and is not skipped.
printf 'create table if not exists (id int);\n' > "$FORMS_DIR/unparseable.sql"
printf 'create table auth.extra (id int);\n' > "$FORMS_DIR/other-schema.sql"
if ! created_tables "$FORMS_DIR/unparseable.sql" >/dev/null 2>&1 \
    && ! unlisted_tables " muted_genre " "$FORMS_DIR/unparseable.sql" >/dev/null 2>&1 \
    && ! created_tables "$FORMS_DIR/other-schema.sql" >/dev/null 2>&1; then
  pass "a CREATE TABLE that cannot be read, or sits outside public, fails the gate"
else fail "unreadable declaration was not refused"; fi

# UNLOGGED is a plain public table with one more word in front: it is read in full, in any case.
printf 'create unlogged table public.unlogged_one (id int);\nCREATE UNLOGGED TABLE IF NOT EXISTS "public"."unlogged_two" (id int);\n' > "$FORMS_DIR/unlogged.sql"
if [ "$(created_tables "$FORMS_DIR/unlogged.sql" | tr '\n' ' ')" = "unlogged_one unlogged_two " ]; then
  pass "an UNLOGGED table is read in full, so the gate sees it"
else fail "unlogged names: $(created_tables "$FORMS_DIR/unlogged.sql" | tr '\n' ' ')"; fi
if [ "$(unlisted_tables " muted_genre " "$FORMS_DIR/unlogged.sql")" = "unlogged_one unlogged_two " ]; then
  pass "an UNLOGGED table missing from verify-rls's list is reported as unlisted"
else fail "unlogged not reported unlisted: $(unlisted_tables " muted_genre " "$FORMS_DIR/unlogged.sql")"; fi

# Other qualifiers are not public tables the gate can name: a temp table is refused, not skipped.
printf 'create temp table scratch (id int);\n' > "$FORMS_DIR/temp.sql"
printf 'create global temporary table scratch2 (id int);\n' > "$FORMS_DIR/temporary.sql"
if ! created_tables "$FORMS_DIR/temp.sql" >/dev/null 2>&1 && ! created_tables "$FORMS_DIR/temporary.sql" >/dev/null 2>&1; then
  pass "a TEMP or TEMPORARY table fails the gate instead of being skipped"
else fail "temp table was not refused"; fi

# Thirteen tables, each with an owner probe row on the local stack. The cowatch pair needs a peer, which
# the local stack creates through the admin API. Hosted needs RLS_PEER_USER_ID.
run local verify-rls.sh
if [ "$RC" -eq 0 ] && grep -q "RLS looks correct." <<<"$OUT" \
    && [ "$(grep -c 'owner sees its probe row' <<<"$OUT")" -eq 13 ] \
    && [ "$(grep -c '^curl rls-probe-write$' "$CALLS")" -eq 13 ] \
    && [ "$(grep -c 'cleaned up: ' <<<"$OUT")" -eq 13 ] \
    && [ "$(grep -c '^curl rest-delete-admin$' "$CALLS")" -eq 3 ] && [ "$(grep -c '^curl rest-delete-denied$' "$CALLS")" -eq 0 ]; then
  pass "local: every table's probe row is written, seen by its owner, cleaned up, and the anon reads are empty"
else fail "local verify-rls happy path: rc=$RC out=$OUT"; fi

# A probe row in a table the app may not DELETE from is removed with the service role. A DELETE
# with the device's token there is refused by the grants, so the stub answers 403 and the cleanup
# would fail: this pins the route the cleanup takes.
lib 'REST=http://127.0.0.1:54321/rest/v1; ANON=anon-key; TOKEN=tok.ABC.def; probe_cleanup "$REST/muted_genre" "name=eq.x"'
if [ "$RC" -eq 0 ] && grep -q "cleaned up: muted_genre" <<<"$OUT" && grep -q '^curl rest-delete-admin$' "$CALLS" && ! grep -q 'rest-delete-denied' "$CALLS"; then
  pass "a no-DELETE-grant table is cleaned with the service role, never with the device's token"
else fail "no-grant cleanup: rc=$RC out=$OUT calls=$(cat "$CALLS")"; fi

# A privileged cleanup that fails must still print the retry filter, as the device-token path does.
CURL_ADMIN_DELETE=503 lib 'REST=http://127.0.0.1:54321/rest/v1; ANON=anon-key; TOKEN=tok.ABC.def; probe_cleanup "$REST/muted_genre" "name=eq.x"'
if [ "$RC" -ne 0 ] && grep -q "CLEANUP FAILED (HTTP 503)" <<<"$OUT" && grep -q "retry with: DELETE muted_genre where name=eq.x" <<<"$OUT" \
    && ! grep -q "cleaned up" <<<"$OUT" && ! grep -q "svc-key" <<<"$OUT"; then
  pass "a refused service-role cleanup prints the table, the retry filter, and no key"
else fail "privileged 503 retry: rc=$RC out=$OUT"; fi

# The same when the local stack has no service role key: the retry filter is still printed.
SUPA_DOWN=1 lib 'REST=http://127.0.0.1:54321/rest/v1; ANON=anon-key; TOKEN=tok.ABC.def; probe_cleanup "$REST/muted_genre" "name=eq.x"'
if [ "$RC" -ne 0 ] && grep -q "no service role key" <<<"$OUT" && grep -q "retry with: DELETE muted_genre where name=eq.x" <<<"$OUT" \
    && ! grep -q "cleaned up" <<<"$OUT" && ! grep -q "rest-delete" "$CALLS"; then
  pass "a missing service-role key prints the table, the retry filter, and sends no DELETE"
else fail "missing key retry: rc=$RC out=$OUT calls=$(cat "$CALLS")"; fi

CURL_ANON_READ='[{"media_id":"someone-else"}]' run local verify-rls.sh
if [ "$RC" -ne 0 ] && grep -q "LEAK" <<<"$OUT" && ! grep -q "RLS looks correct." <<<"$OUT"; then
  pass "an anonymous read that returns a row fails the check"
else fail "anon leak not caught: rc=$RC out=$OUT"; fi

CURL_PROBE_READ='[]' run local verify-rls.sh
if [ "$RC" -ne 0 ] && grep -q "proves nothing" <<<"$OUT" && ! grep -q "RLS looks correct." <<<"$OUT"; then
  pass "an owner that cannot read its own probe row fails, so an empty anon read is never taken as proof"
else fail "owner read empty not caught: rc=$RC out=$OUT"; fi

CURL_PROBE_WRITE=403 run local verify-rls.sh
if [ "$RC" -ne 0 ] && grep -q "could not write its probe row" <<<"$OUT" && [ "$(grep -c 'owner sees its probe row' <<<"$OUT")" -eq 0 ]; then
  pass "a refused probe write is reported, and its table is not counted as verified"
else fail "refused probe write: rc=$RC out=$OUT"; fi

CURL_LOST_RESPONSE=1 run local verify-rls.sh
if [ "$RC" -ne 0 ] && grep -q "cleaned up: collection_entry" <<<"$OUT"; then
  pass "a probe write whose response was lost is still cleaned up, and the run fails"
else fail "lost probe response: rc=$RC out=$OUT"; fi

CURL_TOKEN_BODY='{"error":"invalid_grant"}' CURL_TOKEN_CODE=400 run local verify-rls.sh
if [ "$RC" -ne 0 ] && ! grep -q "^curl rls-" "$CALLS"; then
  pass "no signed-in session: verify-rls stops before any probe or read"
else fail "no session: rc=$RC calls=$(cat "$CALLS")"; fi

RLS_PEER_USER_ID= FAKE_DEVICE_DB="$DEVICE_DB" run "" verify-rls.sh
if [ "$RC" -ne 0 ] && grep -q "RLS_PEER_USER_ID" <<<"$OUT" \
    && [ "$(grep -c 'owner sees its probe row' <<<"$OUT")" -eq 8 ] \
    && ! grep -q "^curl auth-admin$" "$CALLS"; then
  pass "hosted without a peer: the other tables are verified, the cowatch pair is reported, and no account is created"
else fail "hosted without peer: rc=$RC out=$OUT"; fi

RLS_PEER_USER_ID=peer-1 FAKE_DEVICE_DB="$DEVICE_DB" run "" verify-rls.sh
if [ "$RC" -eq 0 ] && [ "$(grep -c 'owner sees its probe row' <<<"$OUT")" -eq 10 ] \
    && [ "$(grep -c 'owner sees its own row (nothing written)' <<<"$OUT")" -eq 3 ] \
    && [ "$(grep -c '^curl rls-probe-write$' "$CALLS")" -eq 10 ] && [ "$(grep -c '^curl rest-delete$' "$CALLS")" -eq 10 ]; then
  pass "hosted with a peer: all thirteen tables are checked, and the three with no probe row on hosted are only read"
else fail "hosted with peer: rc=$RC out=$OUT calls=$(cat "$CALLS")"; fi

CURL_OWN_ROW='[]' RLS_PEER_USER_ID=peer-1 FAKE_DEVICE_DB="$DEVICE_DB" run "" verify-rls.sh
if [ "$RC" -ne 0 ] && [ "$(grep -c 'the account has no row here' <<<"$OUT")" -eq 3 ] && [ "$(grep -c '^curl rls-probe-write$' "$CALLS")" -eq 10 ]; then
  pass "hosted, an account with no display preferences, genre mute or marker: all three are reported as not verified, and none is written"
else fail "hosted without own rows: rc=$RC out=$OUT"; fi

echo "adb with two devices and no MUVISS_DEVICE stops the script"
MUVISS_DEVICE= FAKE_TWO_DEVICES=1 lib "adb_ shell true; echo after-adb"
if [ "$RC" -ne 0 ] && ! grep -q "after-adb" <<<"$OUT" && ! grep -q "adb shell" "$CALLS"; then
  pass "the ambiguity exits the script before any adb call"
else fail "two devices: rc=$RC out=$OUT calls=$(cat "$CALLS")"; fi

echo "verify-null-clearing checks the seed before it trusts the rest"
CURL_ROW='[{"title":"old-title","rating":null}]' run local verify-null-clearing.sh
if [ "$RC" -ne 0 ] && grep -q "the seed did not land" <<<"$OUT"; then
  pass "a seed that did not land (stale probe row) fails and says so"
else fail "stale probe row: rc=$RC out=$OUT"; fi
CURL_ROW='[{"title":"seed","rating":8}]' run local verify-null-clearing.sh
if ! grep -q "the seed did not land" <<<"$OUT"; then
  pass "a seed that landed prints no seed warning"
else fail "landed seed warned: out=$OUT"; fi
CURL_ROW_CODE=500 run local verify-null-clearing.sh
if [ "$RC" -ne 0 ] && grep -q "read-back failed" <<<"$OUT" && ! grep -q "did not land" <<<"$OUT" && ! grep -q "newer timestamp" <<<"$OUT"; then
  pass "a failed read-back is reported as a read failure, not as a newer row"
else fail "read-back failure: rc=$RC out=$OUT"; fi

echo "every sync script parses"

for f in "$SYNC"/*.sh; do
  bash -n "$f" || { fail "syntax: $f"; continue; }
done
pass "every sync script parses (bash -n)"

echo
if [ "$failures" -eq 0 ]; then
  echo "all passed"
else
  echo "$failures failure(s)"
  exit 1
fi
