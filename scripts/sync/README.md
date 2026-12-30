# Sync verification scripts

Sync is the one feature whose correctness lives partly on a server this repo
does not build. `verifyMigrations`, the jvmTest suites and CI all stop at the
`SyncBackend` seam — everything past it (RLS policies, the last-write-wins
trigger, whether an OAuth provider is actually enabled) is a live-project
property that no unit test can see. These scripts check the far side.

They exist because each one was written to answer a real failure, and each
failure looked like something it wasn't. That reasoning is in the header of
every script; read it before trusting the output.

## Running them

Everything runs from the repo root, against the **dev** project
(`mnleklzanxxpvmakrbxv`, EPIC 43) by default, and a connected device whose
build points at the same project (`SUPABASE_URL` in `local.properties`):

```bash
scripts/sync/sync-status.sh                                        # dev
MUVISS_SUPABASE_TARGET=prod MUVISS_I_MEAN_PROD=yes scripts/sync/sync-status.sh   # prod, on purpose
```

They no longer read the CLI's linked project. Prod's migrations are applied
by the Supabase GitHub integration when a release merges into `main`; dev's
by `.github/workflows/supabase-dev.yml` on every push to `develop` that
touches `supabase/`. See `docs/SYNC.md`, "Dev and prod projects".

Two things break these more often than any bug:

- **More than one device attached.** A phone plugged in to charge counts. Set
  `MUVISS_DEVICE=emulator-5554` (see `adb devices`) instead of unplugging.
- **A debuggable build.** They read the app database through `run-as`, which
  release builds refuse.

Requires `adb`, `sqlite3`, `curl`, `python3` and the `supabase` CLI.

## The scripts

| Script | Answers |
|---|---|
| `sync-status.sh` | Device rows vs server rows vs dirty rows, and the two sync timestamps. Start here. Refuses `MUVISS_SUPABASE_TARGET=local`: there is no device to compare. |
| `verify-rls.sh` | Can the anon key — which ships inside the app — read or write anyone's data? Each table is checked against a row the signed-in device user writes first, so an empty read proves something. Hosted runs need `RLS_PEER_USER_ID` (another account's id, with no cowatch link to the device user yet; a 409 on the cowatch tables means it has one) for the two cowatch tables (#1024). `display_preferences` and `muted_genre_choice` hold one row per account, and `muted_genre` is soft-deleted with no DELETE grant for the app, so a hosted run writes nothing to any of the three and needs the device user to have synced a row in each (#1698). Their local probe rows are removed with the service role, since the app may not DELETE them. |
| `verify-lww-trigger.sh` | Does `discard_stale_write()` fire on the upsert path the client actually uses? |
| `diagnose-signin.sh` | Why OAuth sign-in didn't complete, walked boundary by boundary. Refuses `MUVISS_SUPABASE_TARGET=local`: its logcat and device steps need a phone. |
| `verify-server-seq.sh` | Does the `server_seq` trigger stamp, skip stale writes, clamp future timestamps and ignore a client-sent value? Run after `supabase db push` applies `20260920000000_sync_server_seq.sql` (EPIC 39, ADR 0020). |
| `verify-null-clearing.sh` | Does `"rating":null` clear the column while an omitted key leaves it alone? The check that `FakeSupabaseServer`'s model of PostgREST is right (issue #88). |
| `verify-pagination.sh` | Does paging by `server_seq` return every row under the project's real `max_rows`? Reports the effective cap (issue #88). |
| `verify-migration.sh` | Does a schema migration run on a real device against a seeded old database? **Wipes app data.** Refuses `MUVISS_SUPABASE_TARGET=local`. |

`lib.sh` is shared helpers; source it, don't run it.

### The local stack

`MUVISS_SUPABASE_TARGET=local` points the scripts at the stack `supabase start`
runs. There is no device there, so the signed-in session is a throwaway account
made through the local admin API, and its token goes into a stand-in database
with only `syncAccount.accessToken`. The helper first writes that account an
`entitlement` row (`MANUAL:probe`), because every synced table requires the
`sync_until` claim (ADR 0019).

- **Run against local:** `verify-rls.sh`, `verify-lww-trigger.sh`,
  `verify-null-clearing.sh`, `verify-pagination.sh`, `verify-server-seq.sh`.
  They read nothing from the database but the token.
- **Refuse local** (`refuse_local` in `lib.sh`, before any read or `adb` call):
  `sync-status.sh`, `diagnose-signin.sh`, `verify-migration.sh`. The last one
  runs `pm clear`, so the refusal has to come first.

A session that cannot be created fails closed: no database is written, and
`pull_database` returns non-zero, so a failed setup never reads as "signed out".
Every request whose status matters goes through `http_call` in `lib.sh`, which
returns non-zero unless the status is 2xx, and every "ok" or "cleaned up" line
depends on it. A cleanup that fails says the probe rows may remain and prints
the table and filter to retry with.

`scripts/sync/test/sync-scripts-test.sh` covers the refusals and that failure
handling against stubs for `adb`, `supabase` and `curl`, with no device, network
or Supabase. It needs `sqlite3` and `python3` on the path, and runs in
`pr-guards.yml`.

## Two things worth knowing before reading any output

**A 200 does not mean a write landed.** `discard_stale_write()` rewrites `NEW`
back to `OLD` rather than raising, so a rejected stale push returns 2xx with
the row untouched. That is deliberate — it is what lets `SyncEngine` push
without a read-before-write round trip (ADR 0009) — but it means "the request
succeeded" is never evidence. Only re-reading the row is. `verify-lww-trigger.sh`
is built entirely around that distinction.

**An empty 200 from an unauthenticated read is correct.** `auth.uid()` is null
without a token, so `using (auth.uid() = user_id)` matches nothing and
PostgREST returns `[]`. A 200 *with rows* is the leak. `verify-rls.sh` says so
in its own output rather than leaving you to interpret a status code.

## Credentials

Several scripts read the signed-in session's access token off the device,
because exercising the server as the app does is the entire point. **None of
them print it**, and none should be changed to: a token that reaches stdout
ends up in a scrollback buffer, a screenshot, or a pasted bug report.

The anon key comes from `supabase projects api-keys`, so nothing here needs a
key checked into the repo or added to `local.properties`.

These are development tools. They are not wired into CI, and
`verify-lww-trigger.sh` writes a synthetic row to the live project (and hard-
deletes it afterwards), so don't point them at anything you would mind
touching.
