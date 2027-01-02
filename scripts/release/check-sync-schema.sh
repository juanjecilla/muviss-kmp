#!/bin/bash
# Does the Supabase project a release build will sync with have collection_entry.genre_ids (#1974)? The app sends that
# key on every push of a library entry, so on a project without the column sync stops at the first chunk. The release
# workflows run this before they build, in a job the builds need.
#
# Read only, with the anon key the build itself ships: two GETs with limit=0, so no row is ever asked for. Postgres
# resolves column names before it checks the table's grant, so the answer shows through although anon may not read
# the table (seen on a local stack, PostgREST v16.1):
#   column missing                   400, code 42703
#   column present, no table grant   401, code 42501
#   column present, table readable   200, [] (row level security)
# 42501 also means "no usage on the schema", which hides a missing column. So the other GET asks for a column that
# never exists, and only a 42703 there makes the first answer count.
#
# Exit 0: the column is there, or neither secret is set (that build has no sync). Exit 1: it is missing, only one
# secret is set, or the project did not give one of the answers above.
#
# The logs are public: print the HTTP status and the error code, never the URL, the key or a reply.
#
# Usage: SUPABASE_URL=… SUPABASE_ANON_KEY=… scripts/release/check-sync-schema.sh
set -euo pipefail

TABLE=collection_entry
COLUMN=genre_ids
MIGRATION=20261205000000_collection_genre_ids
CONTROL=release_gate_no_such_column

url="${SUPABASE_URL:-}"
key="${SUPABASE_ANON_KEY:-}"

summary() { if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then printf '### Sync schema\n\n%s\n' "$1" >> "$GITHUB_STEP_SUMMARY"; fi; }
stop() { echo "::error title=Sync schema::$1"; summary "$1"; exit 1; }

if [ -z "$url" ] && [ -z "$key" ]; then
  message="Supabase schema not checked: SUPABASE_URL and SUPABASE_ANON_KEY are not set, so this build has no sync."
  echo "::notice title=Sync schema::$message"
  summary "$message"
  exit 0
fi
[ -n "$url" ] || stop "SUPABASE_ANON_KEY is set and SUPABASE_URL is not. Set both, or neither."
[ -n "$key" ] || stop "SUPABASE_URL is set and SUPABASE_ANON_KEY is not. Set both, or neither."

body="$(mktemp)"
trap 'rm -f "$body"' EXIT

# Prints what a read of one column came back as: the Postgres or PostgREST error code, "ok" for a JSON list, or a
# description of anything else. The key goes in on stdin, which keeps it off the command line.
probe() {
  local status code rc=0
  : > "$body"
  status="$(printf 'apikey: %s\n' "$key" | curl -s --globoff --connect-timeout 10 --max-time 30 \
    --retry 3 --retry-delay 5 --retry-all-errors -H @- -o "$body" -w '%{http_code}' \
    --url "${url%/}/rest/v1/$TABLE?select=$1&limit=0" 2>/dev/null)" || rc=$?
  if [ "$rc" -ne 0 ]; then echo "no reply (curl exit $rc)"; return; fi
  if [ "$status" = 200 ] && jq -e 'type == "array"' "$body" >/dev/null 2>&1; then echo ok; return; fi
  code="$(jq -r 'if type == "object" then .code // "" else "" end' "$body" 2>/dev/null | tr -cd 'A-Za-z0-9' | cut -c1-16)" || code=""
  # A code only counts on an error reply.
  if [ -n "$code" ] && [ "${status:0:1}" = 4 ]; then echo "$code"; else echo "HTTP $status, no usable code"; fi
}

control="$(probe "$CONTROL")"
answer="$(probe "$COLUMN")"
echo "$TABLE.$COLUMN: $answer; a column that does not exist: $control"

if [ "$control" = 42703 ]; then
  case "$answer" in
    ok | 42501)
      message="The Supabase project has $TABLE.$COLUMN."
      echo "$message"
      summary "$message"
      exit 0
      ;;
    42703)
      stop "The Supabase project has no $TABLE.$COLUMN, so sync would fail in this build. Apply every pending migration in supabase/migrations/ (the column is $MIGRATION.sql), then re-run the failed jobs."
      ;;
  esac
fi
stop "The probe could not tell whether the Supabase project has $TABLE.$COLUMN ($answer; control: $control), so the build stops. Check the project is up and the two secrets are right, then re-run the failed jobs."
