# Sync & accounts (EPIC 9)

The optional cloud sync layer: `SyncEngine` (`:core:sync`) replays local
dirty rows to a backend and merges remote changes back in. See ADR 0009 for
the design rationale (multi-backend seam, plain Ktor over `supabase-kt`,
last-write-wins conflict resolution) — this document is the concrete
Supabase project setup and the SQL schema `SupabaseSyncBackend` talks to.

Sync is entirely **optional**, and gated by the build, a remote switch and the
entitlement (ADR 0018). **Automatic** sync is additionally gated (ADR 0021), see [Automatic sync](#automatic-sync-epic-40-adr-0021):

1. **Build gate** — `SYNC_ENABLED` *and* both Supabase keys must be present.
   Miss any of the three and `SyncAvailability` reports unconfigured,
   `di/SyncModule.kt` binds `NoOpSyncBackend`, and the profile screen hides
   the sync section outright. Nothing else about the app changes. Release CI
   sets `SYNC_ENABLED` and takes the keys from secrets (#1158).
2. **Remote switch** (#1158) — Remote Config's `syncEnabled`, and
   `coWatchEnabled` for co-watch, which needs both. Off hides the feature and
   `SyncEngine` returns `Disabled` for every trigger, `Manual` included; the
   session and local data are kept. The compiled defaults are off: set
   `SYNC_FLAG_DEFAULT=true` and `COWATCH_FLAG_DEFAULT=true` in
   `local.properties` to develop against sync. A fetched config overrides them,
   so a build with a `CONFIGCAT_SDK_KEY` follows that environment's values.
3. **Entitlement gate** — sync is a paid feature. `SyncEngine.syncNow()`
   consults an `EntitlementGate` and returns `NotEntitled` if the user has not
   paid, so no caller (the foreground hook included) can walk around it. There is
   no store wired up yet; the app graph binds an `EntitlementSource`, so
   `:core:billing` uses `SupabaseEntitlementProvider`, which reads the server's
   own record and grants sync to a signed-in account with a live grant. A graph
   without that source binds `NoEntitlementProvider`, which reports Inactive.
   Setting `SYNC_ENTITLEMENT_OVERRIDE=true` in `local.properties` makes your own
   build's client gate pass regardless. Since EPIC 32 the **server** enforces it too, through a `sync_until`
   claim the token hook stamps from `public.entitlement` — so against a project
   with those migrations the override alone is not enough, see
   [Entitlement](#entitlement-the-servers-half-of-the-paid-gate-epic-32-adr-0019).

Until a store SDK exists, the entitlement row is also the allow-list. Granting
access by hand is one upsert, and `active = false` revokes it from the next
token the hook mints: the server reads the token's `sync_until` claim, not the
row, so a token already issued keeps access until it expires or its claim
passes:

```sql
insert into public.entitlement (user_id, active, expires_at, source_event)
values ('<auth uid>', true, null, 'MANUAL:allowlist')
on conflict (user_id) do update set active = true, expires_at = null;
```

An unavailable or switched-off build renders no sync UI at all; an unentitled one renders the
row and a paywall. Those are deliberately opposite, see ADR 0018.

## Setting up a Supabase project

1. Create a free project at [supabase.com](https://supabase.com).
2. **Enable anonymous sign-ins** (Authentication → Providers → Anonymous
   Sign-Ins) only if you intend to use `SyncBackend.signInAnonymously`. The
   shipped UI does not: an anonymous user is per-device, so two devices get two
   identities and nothing syncs between them (ADR 0014). It stays on the
   interface for a future entry point, and this step is optional today.
3. **Sign-in is OAuth (ADR 0014).** Muviss sends no email at all — the email
   one-time-code flow was removed because Supabase's free tier refuses to
   customise the email templates, and its stock ones send a clickable link
   where the app asked for a typable code. Two things to set up:

   **a. Register an OAuth app with the provider.** For GitHub: Settings →
   Developer settings → OAuth Apps → New OAuth App. The **Authorization
   callback URL** is Supabase's, not the app's:

   ```
   https://<your-project-ref>.supabase.co/auth/v1/callback
   ```

   **b. Enable it in Supabase**: Authentication → Providers → GitHub, on, and
   paste the client ID and secret. Adding Google later is the same two steps
   plus one entry in `SyncUiState.providers` — the client takes the provider
   as a query parameter, so there is no second code path.

   The redirect back *into the app* is `muviss://auth-callback` on Android and
   iOS, and it has to be identical in three places that cannot reference each
   other: `OAUTH_REDIRECT_URI` in `core/sync/.../OAuthRedirect.kt`, the
   `auth-callback` intent filter in the Android manifest (plus iOS's
   `CFBundleURLSchemes`), and `additional_redirect_urls` in
   `supabase/config.toml`. The last one is a security control — GoTrue refuses
   to redirect anywhere not on that allow-list — and is applied with
   `supabase config push`.

   **Desktop is the exception**: it owns no URL scheme that survives
   `./gradlew run`, so it binds a loopback HTTP server and hands GoTrue
   `http://127.0.0.1:<port>/auth-callback` instead (**ADR 0017**). Ports
   53682-53684 are tried in order, and all three must be on the allow-list too
   — `LoopbackRedirectServer.PORTS` in `:app:desktopApp` is the same list.

   Know when a missing allow-list entry actually bites: GoTrue's `/authorize`
   accepts **any** `redirect_to` and 302s to the provider regardless, so the
   flow starts normally. Enforcement happens when GoTrue redirects *back*,
   after the user has authorized — which is why a drift presents as a browser
   landing on `site_url` with "cannot connect to the server", not as an error
   up front.

   Sign-in works on **Android, iOS and desktop**. Web is the one target left:
   `Pkce.js.kt` / `Pkce.wasmJs.kt` are still `unsupportedOnThisTarget()`, and
   it needs an in-page redirect rather than either mechanism above.
4. Apply the schema — six synced tables, their Row Level Security policies,
   the last-write-wins trigger and the pull-cursor indexes:

   ```bash
   brew install supabase/tap/supabase   # once
   supabase login                       # opens a browser
   supabase link --project-ref <your-project-ref>
   supabase db push
   ```

   The schema lives in `supabase/migrations/` and **that file is the source of
   truth**, not the SQL quoted below. It used to be the other way round: the
   only copy was fenced in this document, so standing up a project was a
   copy-paste job that left no record of what had actually been applied and no
   way to tell two projects apart. The block below is kept for reading; if the
   two ever disagree, the migration is right.

   The CLI never sees `SUPABASE_ANON_KEY` — it authenticates with your own
   account token from `supabase login`, and `supabase link` stores only the
   project ref. Neither belongs in `local.properties`.
5. Copy the project's URL and anon (public) key (Project Settings → API)
   into `local.properties` (gitignored, never commit real keys):

   ```properties
   SYNC_ENABLED=true
   SYNC_ENTITLEMENT_OVERRIDE=true
   SYNC_BACKGROUND_ENABLED=true   # optional: ships the "Sync automatically" switch (EPIC 40)
   SUPABASE_URL=https://your-project.supabase.co
   SUPABASE_ANON_KEY=your-anon-key
   ```

   `SYNC_BACKGROUND_ENABLED` only means anything on top of `SYNC_ENABLED` and the
   keys. Leave it out and the Profile screen renders no switch and nothing ever
   syncs by itself; a manual "Sync now" is unaffected.

   Note that Supabase's free tier **pauses a project after 7 days of
   inactivity**. A paused project fails in a way that reads like an app bug;
   check the dashboard before debugging the client.

   Same generated-constant mechanism as `TMDB_API_KEY` and `SENTRY_DSN` (ADR
   0007) — read by `core/sync/build.gradle.kts` at build time, baked into
   `MuvissBuildConfig`, never committed. CI and any clone without these two
   properties builds and runs exactly as before, with sync hidden.

## Dev and prod projects (EPIC 43)

Two Supabase projects, and nothing a person types by hand ever changes either
one's schema:

| | Dev | Prod |
|---|---|---|
| Ref | `mnleklzanxxpvmakrbxv` ("Muviss dev") | `sodjedenvnvsuktbxevt` ("Muviss app") |
| Data | test accounts and rows only | real users' libraries |
| Gets `supabase/` | `.github/workflows/supabase-dev.yml`, on every push to `develop` touching `supabase/`: migrations, Edge Functions, `config push`, then pgTAP against it | the Supabase GitHub integration, when a `release/*` merges into `main` |
| Credentials | `supabase-dev` environment (deployable from `develop` only); a PAT that gets 403 on prod | the integration; no CI secret |
| `scripts/sync/` | the default | `MUVISS_SUPABASE_TARGET=prod MUVISS_I_MEAN_PROD=yes` only |

**How a migration is promoted.** Every step is a merge, never a command:

1. A PR adds `supabase/migrations/<timestamp>_<name>.sql` (plus pgTAP in
   `supabase/tests/database/`). CI's `supabase` lane applies the whole chain to
   an empty local database and runs pgTAP and the Edge Functions' Deno tests
   (#280). No project is touched.
2. The PR merges into `develop` → `supabase-dev.yml` pushes it to **dev** and
   runs pgTAP there. Exercise it on dev: a debug build pointed at dev's
   `SUPABASE_URL`, and `scripts/sync/verify-*.sh` (dev by default).
3. The release train cuts `release/X.Y.Z` from `develop`; when it merges into
   `main` (ADR 0025/0030) the integration applies it to **prod**. A migration
   that must not reach prod yet stays off `develop` (the #283 hold is the
   example: its policies would refuse every sync until the auth hook is on).

**Working by hand.** Reads and experiments are fine; schema changes are not.

- `supabase link` is **per checkout** (it writes `supabase/.temp/project-ref`)
  and every `--linked` command — `db query --linked`, `db push`, `config push`
  — goes wherever it points. Check before any of them:

  ```bash
  cat supabase/.temp/project-ref    # mnleklzanxxpvmakrbxv = dev
  ```

  Keep checkouts linked to **dev** (`supabase link --project-ref
  mnleklzanxxpvmakrbxv`). A checkout linked to prod turns a habitual
  `supabase db push` into a production migration outside the release train.
- Prefer naming the target over trusting the link: `--project-ref <ref>` or
  `--db-url`, which is what `supabase-dev.yml` and `scripts/sync/lib.sh` do.
- Anything that creates accounts or throwaway rows — RLS checks with several
  users, `verify-pagination.sh` — runs against the **local** stack
  (`supabase start`) or dev, never prod. Prod has no safe way to make test
  accounts, by design.
- Never `supabase db push` / `config push` against prod. If prod and the repo
  have drifted, fix it with a migration through the steps above.

**Why a second free project and not Supabase branching.** Branching (a
preview database per PR) needs a paid plan and bills each branch's compute;
the second project is free and, with CI's local stack covering per-PR
checks, branching would add only a hosted copy per PR. Revisit if per-PR
checks ever need hosted-only features (the auth hook end to end, Edge
Functions behind the real gateway).

## Schema

> Reference copy of the **original** schema. The executable ones are
> `supabase/migrations/20260829000000_sync_schema.sql` and, since EPIC 39,
> `supabase/migrations/20260920000000_sync_server_seq.sql`, applied with
> `supabase db push` — see step 4 above. The second **replaces
> `discard_stale_write()` below** (it now also clamps `updated_at_epoch_ms` and
> stamps `server_seq`, and fires on insert as well as update), adds a
> `server_seq bigint not null` column to every table below, and indexes
> `(user_id, server_seq)`. The pull pages by that column, not by
> `updated_at_epoch_ms` — see "How a sync cycle works" and ADR 0020. Where this
> block and the migrations disagree, the migrations are right.

One table per synced local table (`collectionEntry`, `episodeProgress`,
`mediaList`, `listEntry`, `triageDecision`, `episodePlay` — see their `.sq`
files in `core/database`), each
keyed by `(user_id, <the local table's own natural key>)`. Column names are
`snake_case` versions of the local column names (PostgREST convention);
`SyncChangeSet`'s `@SerialName` annotations (`core/sync`) match these exactly.

```sql
-- Shared last-write-wins guard: silently discards an incoming write whose
-- updated_at_epoch_ms is older than what's already stored, by rewriting NEW
-- back to OLD rather than raising — the client's upsert still returns 200,
-- it just didn't move anything. This is what lets SyncEngine push
-- unconditionally (no read-before-write) and still converge correctly
-- regardless of which device's push physically arrives first — see ADR
-- 0009's "Engine order is push, then pull" section.
create or replace function discard_stale_write()
returns trigger as $$
begin
  if new.updated_at_epoch_ms < old.updated_at_epoch_ms then
    return old;
  end if;
  return new;
end;
$$ language plpgsql;

-- collection_entry --
create table collection_entry (
  user_id uuid not null default auth.uid() references auth.users(id) on delete cascade,
  media_id text not null,
  media_type text not null,
  title text not null,
  poster_url text,
  release_year integer,
  production_status text not null,
  total_episodes integer not null default 0,
  aired_episodes integer not null default 0,
  favorite boolean not null default false,
  genres text not null default '',
  genre_ids text not null default '',
  runtime_minutes integer,
  added_at_epoch_ms bigint not null,
  updated_at_epoch_ms bigint not null,
  deleted boolean not null default false,
  rating integer,
  note text,
  primary key (user_id, media_id)
);

alter table collection_entry enable row level security;
create policy "own rows only" on collection_entry
  for all using (auth.uid() = user_id) with check (auth.uid() = user_id);

create trigger collection_entry_lww
  before update on collection_entry
  for each row execute function discard_stale_write();

-- episode_progress -- (no `deleted`: ticks are idempotent booleans, see ADR 0009)
create table episode_progress (
  user_id uuid not null default auth.uid() references auth.users(id) on delete cascade,
  episode_id text not null,
  media_id text not null,
  season_number integer not null,
  episode_number integer not null,
  seen boolean not null default false,
  updated_at_epoch_ms bigint not null,
  primary key (user_id, episode_id)
);

alter table episode_progress enable row level security;
create policy "own rows only" on episode_progress
  for all using (auth.uid() = user_id) with check (auth.uid() = user_id);

create trigger episode_progress_lww
  before update on episode_progress
  for each row execute function discard_stale_write();

-- media_list --
create table media_list (
  user_id uuid not null default auth.uid() references auth.users(id) on delete cascade,
  id text not null,
  name text not null,
  created_at_epoch_ms bigint not null,
  updated_at_epoch_ms bigint not null,
  deleted boolean not null default false,
  primary key (user_id, id)
);

alter table media_list enable row level security;
create policy "own rows only" on media_list
  for all using (auth.uid() = user_id) with check (auth.uid() = user_id);

create trigger media_list_lww
  before update on media_list
  for each row execute function discard_stale_write();

-- list_entry --
create table list_entry (
  user_id uuid not null default auth.uid() references auth.users(id) on delete cascade,
  list_id text not null,
  media_id text not null,
  added_at_epoch_ms bigint not null,
  updated_at_epoch_ms bigint not null,
  deleted boolean not null default false,
  primary key (user_id, list_id, media_id)
);

alter table list_entry enable row level security;
create policy "own rows only" on list_entry
  for all using (auth.uid() = user_id) with check (auth.uid() = user_id);

create trigger list_entry_lww
  before update on list_entry
  for each row execute function discard_stale_write();

-- triage_decision --
create table triage_decision (
  user_id uuid not null default auth.uid() references auth.users(id) on delete cascade,
  media_id text not null,
  media_type text not null,
  verdict text not null,
  title text not null,
  poster_url text,
  decided_at_epoch_ms bigint not null,
  resolved boolean not null default true,
  updated_at_epoch_ms bigint not null,
  deleted boolean not null default false,
  created_entry boolean not null default true,  -- #767: undo removes the library entry only when true
  entry_added_at_epoch_ms bigint,  -- #902: the added-at stamp of that entry; undo removes it only while it matches
  ticked_episode_ids text not null default '',  -- #790: comma-separated episode ids the verdict newly ticked
  primary key (user_id, media_id)
);

alter table triage_decision enable row level security;
create policy "own rows only" on triage_decision
  for all using (auth.uid() = user_id) with check (auth.uid() = user_id);

create trigger triage_decision_lww
  before update on triage_decision
  for each row execute function discard_stale_write();

-- triage_snooze -- (EPIC 42, ADR 0023)
create table triage_snooze (
  user_id uuid not null default auth.uid() references auth.users(id) on delete cascade,
  media_id text not null,
  media_type text not null,
  title text not null,
  year bigint,
  poster_url text,
  overview text,
  snoozed_at_epoch_ms bigint not null,
  due_at_epoch_day bigint not null,
  updated_at_epoch_ms bigint not null,
  deleted boolean not null default false,
  primary key (user_id, media_id)
);

alter table triage_snooze enable row level security;
create policy "own rows only" on triage_snooze
  for all using (auth.uid() = user_id) with check (auth.uid() = user_id);

create trigger triage_snooze_lww
  before update on triage_snooze
  for each row execute function discard_stale_write();

-- episode_play -- (ADR 0013)
create table episode_play (
  user_id uuid not null default auth.uid() references auth.users(id) on delete cascade,
  id text not null,
  episode_id text not null,
  media_id text not null,
  watched_at_epoch_ms bigint not null,
  updated_at_epoch_ms bigint not null,
  deleted boolean not null default false,
  rewatch boolean not null default false, -- only ever set, even by a stale write (#1680); see 20261222000000
  merged boolean not null default false, -- the merge wrote this state, not the person (#1709); see 20261222000000
  primary key (user_id, id)
);

alter table episode_play enable row level security;
create policy "own rows only" on episode_play
  for all using (auth.uid() = user_id) with check (auth.uid() = user_id);

create trigger episode_play_lww
  before update on episode_play
  for each row execute function discard_stale_write();
-- Since 20261222000000 (#1680) this trigger runs `discard_stale_episode_play_write()`
-- instead: the same rule, plus a `rewatch` mark that a stale write still sets, and the
-- `merged` rules (#1709): no merge deletion of a marked play, no merge over a removal.
```

Notes:

- `user_id default auth.uid()` means the client's PostgREST requests never
  send `user_id` explicitly (`SyncChangeSet`'s change types don't carry one)
  — Postgres fills it in from the authenticated request, and RLS's `with
  check` refuses a write for any other user's id outright even if a client
  tried.
- `SupabasePostgrestClient.upsert` sends `Prefer:
  resolution=merge-duplicates` — PostgREST's upsert-on-conflict, which
  performs an `insert ... on conflict (primary key) do update`. The `do
  update` branch is exactly what fires `discard_stale_write()`'s `before
  update` trigger, so first-time inserts and later updates both go through
  the same client call.
- Every response's HTTP status is checked (`SupabaseHttp.kt`). The shared
  Ktor client has `expectSuccess` off, and `upsert` returns `Unit`, so a
  rejected push used to be indistinguishable from an accepted one —
  `SyncEngine` would clear `isDirty` on rows the server never took and never
  retry them, leaving a library that looks synced and restores incomplete.
- `episode_play`'s primary key is the *derived* id
  `episodeId@watchedAtEpochMs`, not a per-device surrogate — see ADR 0013.
  It carries `deleted` because last-write-wins cannot express a hard delete:
  a physically removed row has no timestamp left to compare, so the other
  device's older copy would just be pushed back.
- `triage_decision` (ADR 0010) carries its own `title`/`poster_url` because a
  `SKIP` verdict writes no `collection_entry` row to join against — the
  Skipped screen renders straight off these. Unlike
  `collection_entry.notifications_muted`, it *is* synced: a skip is user
  intent, and a title ruled on from one device must not resurface on another.
- `triage_snooze` (ADR 0023) is a **separate table, not a fifth
  `triage_decision.verdict`**. An unknown verdict makes
  `TriageVerdict.fromStored` return null, so the row vanishes from every read
  while `selectDecidedIds` still counts it — an older client would exclude the
  title from its deck forever with no way to undo. A table it does not know
  about is simply never pulled. It carries the whole card snapshot
  (`title`/`year`/`poster_url`/`overview`) because the receiving device has to
  render it when the Snooze comes due and `MetadataProvider` has no cheap
  `summary(id)`; `due_at_epoch_day` is a day, not a timestamp. Deletes are
  soft, like `episode_play`'s, for the same reason.
- `taste_profile` (EPIC 51, #402) holds one row per liked item, keyed by the
  derived `id` (`KIND:value`), so two devices each adding an item both keep
  it: a single column of likes would last-write-wins the whole set. Soft
  deletes and the LWW trigger are the same as `triage_snooze`. A disliked
  genre is a Muted Genre (ADR 0031) and is never sent here.
- No `deleted` filter is applied server-side on select — `SyncEngine` pulls
  tombstoned rows too (so it can propagate the delete locally) and relies on
  `updated_at_epoch_ms` for the `since` filter, same as every other row.
- `display_preferences` (EPIC 51, ADR 0036, #643) is the Display Preferences
  group of `appSettings` as **one row per account**, primary key `user_id`:
  the ten members, one `updated_at_epoch_ms` stamp for the group, and no
  `deleted` column, since the group is never removed. Device switches are not in
  it. Migration `20261228000000_display_preferences_sync.sql`, which also makes
  the entitlement gate and the privileges (#799); pgTAP in
  `supabase/tests/database/display_preferences_rls.test.sql`. Sync holds no
  `delete` grant on it: a hard delete leaves no tombstone, so other devices would
  keep their copy and one would write it back. Erasing the account removes the
  row through the `auth.users` cascade.
- `muted_genre_choice` and `muted_genre` (EPIC 51, ADR 0036, #644) are the Muted
  Genres marker and decisions. The marker is one row per account with no
  `deleted`: it is never removed, only written again. A decision is keyed by
  `(media_type, genre_id)`, and a tombstone (`deleted`) is an unmute, which has to
  travel as a row, because a plain delete leaves no timestamp for the other device to
  lose to. Decisions are ordinary last-write-wins rows, sent by the ordinary upsert.
  Migration `20261229000000_muted_genres_sync.sql`, gate and privileges included
  (#799); pgTAP in
  `supabase/tests/database/muted_genres_rls.test.sql`. The marker keeps the **earliest**
  choice, not the latest (#813): `discard_later_choice()` (migration
  `20261230000000_muted_genre_choice_earliest.sql`, pgTAP in
  `supabase/tests/database/muted_genre_choice_earliest.test.sql`) discards a push whose
  `(updated_at_epoch_ms, defaults_at_choice)` is later, and the device applies the same
  order in `MutedGenreChoiceOrder`. A stamp of `0` (a legacy conversion) yields to any
  dated choice. The effective set is computed on
  the device, never on the server: `muted(g) = decision(g)?.let { !deleted } ?: (g in
  marker.defaults)`.

## How a sync cycle works (EPIC 39, ADR 0020)

`SyncEngine.syncNow()` runs, under one mutex: **owner check, read a dirty
Display Preferences group, push, pull, reconcile**. The read is the one
table-specific step (ADR 0036, #643), and it is described under **Read before
push** below.

**Owner check.** `syncState.ownerAccountId` is the account this database's user
data belongs to. No owner (a fresh install, or any install from before it
existed) adopts the signed-in account, marks every local row dirty and resets
the cursors, so the first sync does one complete reconcile — this is what
uploads rewatch history from before plays synced. A *different* account returns
`SyncOutcome.AccountChanged` and moves nothing until
`resolveAccountChange(DiscardLocalData | MergeLocalDataIntoAccount)`. Plain
sign-out keeps the owner. `resyncEverything()` is the repair path: forget the
cursors, mark everything dirty, run a normal cycle.

**Read before push (ADR 0036, #643, #801).** A dirty Display Preferences group is
read from the account before the push, so a device that has never seen the
account cannot push its defaults over the account's values. This is the cycle's
only table-specific ordering. The read is `SyncBackend.pullAs` restricted to that
table, always from the beginning (it is one row per account, so one page), and
it does not move the cursor: the main pull does that at the end, as for every
table. What happens next depends on the stamps, not on the cursor:

**The Muted Genres marker is read first too (#644), but it is not merged.** It is
an earliest-choice snapshot (#813) sent by the ordinary upsert, never the Display
Preferences compare-and-set. A dirty marker is read from the account before the
push (from its cursor, or from the beginning when it is stamped `0`, a converted
legacy list) and that page is applied under the earliest-choice order
(`MutedGenreChoiceOrder`): the account's marker wins only when it is the earlier
choice, and a clean local marker that is strictly earlier is marked dirty so the next cycle sends it back. The push then sends the local one only if it is still
dirty and still the version that read saw: a marker written after the read
waits, dirty, for the next cycle (#814). Decisions are not read first: each one is its own row. Before any of
that, at the start of every cycle, the device converts its own legacy
`appSettings.mutedGenres` string if it has not yet (`PendingLocalConversion`,
bound by `:app:shared` to the settings feature): a marker pulled from the account
would otherwise make the conversion believe the person had already chosen, and a
custom list made before sync existed would be lost. A pulled marker replaces the
local one whole, snapshot included (#813); only a backup restore pins a converted
list's kept defaults as decisions first (#814, ADR 0036 "Conversion").

- The account has no group: the local group is sent as it is.
- The account's group is newer than the local unsent edits, or the local group
  is stamped `0` (the `26.sqm` backfill; a legacy restore raises a null or zero
  stamp to `1` and otherwise keeps the local stamp, so a restored group is never
  stamped `0`): the account's group is applied whole and clean, and
  nothing is sent.
- Otherwise the two are merged **for the push only**: a member this device
  changed since the account last saw the group keeps this device's value, every
  other member takes the account's, with the local stamp. The merged values are written to the row,
  clean, only once the push has landed and only if the group is still what was
  read, by stamp and by value (a legacy restore can change values and keep the
  stamp). `animationsEnabled` is the exception: the OS reduce-motion default
  written during the upload is not a change, so it is kept and the group is
  still marked clean; only a write that marked it after the read (a restore)
  holds it to the read. Until then the dirty row holds only this device's own edits, so a cycle
  that stops part-way never leaves an account value looking like a local choice.

A group that becomes dirty after the read (an edit while an earlier table is
uploading) is not sent by that cycle; the next one reads the account first. The
main pull replaces a clean, stamp-`0` or older group whole and leaves a dirty
group with newer or equal unsent edits as it is. After the read the engine asks
the remote switch and the session again, and every request of the cycle is bound
to the account it started with (`pushAs`/`pullAs`): a sign-in landing mid-cycle
answers `AccountChanged` and nothing is sent with the other account's token.

**The group's write is a compare-and-set (#801).** The merge is only right while
the account still holds the copy it was made against, so the group is never
upserted. With no account copy at the read it is a plain insert (a row created
since fails `23505`); otherwise a `PATCH ...?server_seq=eq.<seq>` with
`Prefer: return=representation`, where `<seq>` is the `server_seq` the read saw
(the read page's cursor). Another device's write in between moves `server_seq`,
the update matches nothing and answers `[]`. Either miss writes nothing, leaves
the group dirty and ends the cycle as `Success(displayPreferencesDeferred =
true)`. So does an update the last-write-wins trigger discards (the server clock
behind the stored stamp): it still matches the filter and comes back, but with
the `server_seq` it had, and only a new `server_seq` counts as landed. The miss
itself clears nothing; the main pull that follows applies the normal stamp rules,
so a newer account group still replaces the local one whole and clean, and a
deferred cycle can end with a clean group and nothing left to merge. Otherwise
the next cycle reads and merges again. Without it, a group from another device with a
lower stamp than this device's unsent edit would be overwritten by values this
device read before that group existed. The group is sent last, after the
library.

**The group never holds up the library (#801).** If the read fails (a failure
of that one table), the group is skipped for the cycle, stays dirty, and the
library is pushed as usual; the outcome is `Success(displayPreferencesDeferred =
true)` when the rest of the cycle, the library push and the main pull,
completes. If the same table error recurs on the main pull, the cycle ends in a
failure instead, and the coordinator retries it as it retries any failure. The skip itself clears nothing, but the main pull that follows applies
the normal stamp rules: a newer account group replaces the local one whole and
clean, so the cycle can end deferred with a clean group and no pending merge.
Cancellation and an account switch still end the cycle. A project without the
table (its migration not applied) answers PostgREST's `404`/`PGRST205`: the
read and the main pull take it as an empty table and leave its cursor where it
was, the write is a miss, and the library's pull, reconciliation and cursors
complete. Any other failure of the main pull still moves no cursor.

**A deferred cycle schedules no retry.** `Success(displayPreferencesDeferred =
true)` is a success to `SyncCoordinator`: it ends the retry loop, and nothing
re-runs the cycle for the group alone. The group stays dirty and the next
normal trigger (foreground, a change, periodic, manual) sends it. A deferred
cycle that also pushed library rows lowers the pending count the coordinator
watches (the dirty group is still counted), which can start one more
change-triggered cycle after the rate limit; it is one cycle, not a loop. That is deliberate: on a project without the table
every cycle defers, and a retry would loop every 15 minutes for nothing.

**Which members changed (#801).** Each stamped setter marks its member in a
bitmask; a legacy (unstamped) restore marks the members it changes, and a
stamped restore that wins marks every member, because it replaces the group as
a unit: a restored value equal to the local one must still win over an older
account group. A pull that writes the
group clean clears the mask. A push that lands marks the group clean and leaves
the stored mask row as it was: a clean group ignores that row, so a nonzero
stored value after a landed push is not a failed push. The row is rewritten
only when an edit during the upload keeps the group
dirty, the account still has every member that was sent, so their marks are
retired and only the members marked since the engine read the group stay
marked. A member changed during the upload keeps its mark even when it ends at
the value that was sent, because that edit can be newer than the account's
copy by the next merge. Which members were marked since the read is a second
reserved row, `_displayPreferencesMarkedSinceRead`, emptied just before the
read. The mask lives in `syncCursor` under the reserved name
`_displayPreferencesDirtyMembers` (no migration number was free; a column can
replace it once one is). `loadCursors` reads only table keys, so neither row is
a cursor; `resetCursors` (owner change, resync, the weekly full pull) leaves
both alone; Delete all data removes them. It means something only while the group is
dirty, and a dirty group without it (an older build's edit, the backfill) falls
back to "every member that differs from its first-run value". Owner adoption
and "resync everything" add the members that differ from their first-run value
to the marks; a group that is already dirty keeps the marks it has, including
one on a member changed back to its first-run value, so that member still
keeps its local value at the next merge.

A fresh install's region is seeded from the device (#1304), and the seed is
not a choice. A third reserved row, `_regionSeeded`, says so: the row that
creates the settings row writes it when the seed is not `US`, and every write
whose region a person, a backup or the account supplied removes it, even when
that region equals the seed (a region setter, a pull, a winning stamped
restore, a legacy restore that takes the file's region, a landed push that
took the account's region, discarding local data). A write that leaves the
seed in place keeps it: a legacy restore of `US` or a losing stamped one, a
change to another preference, a pull of this device's own group coming back,
a push made when the account had no copy, which sends the seed itself as an
older device sends its untouched `US`, and a push merged with the account's
copy of this device's own earlier upload of the seed. That copy is recognised
by the seed's upload records, one reserved row per push that sent the seed,
`_regionSeedSent:<stamp>` with `seq` the group stamp it sent. Each is added
just before its send, so an acknowledgement lost to a timeout still counts,
and only added to: a send that fails before it lands never replaces the record
of an earlier one that landed, so a retry still recognises the account's copy
at that older stamp. A landed push does not retire older records either: they
belong to the device, not to one account, and a merge back into an account this
device pushed to before finds its copy at one of them. The set keeps the
newest eight, and that is an accepted limit (#2050): an account this device
last pushed to more than eight seed pushes ago reads as having supplied its
region. An account copy holding the seed at a recorded stamp is this
device's own, and only then: a theme edit since then does not turn the seed
into a choice, a copy at an equal stamp holding another region is the
account's, and so is a copy holding the seed at a stamp no send recorded, even
the stamp being sent. Equal stamps prove nothing on their own: every legacy
restore writes the fixed stamp `1`, so two devices reach it independently.
Two limits are accepted, because the wire carries no provenance (#2050). Once
another device has pulled the uploaded seed and pushed the group again, its
copy has a stamp this device never sent, and its region is the account's (as
an older device's untouched `US` is). And a send that failed is still
recorded, since it may have landed, so an independent copy holding the same
region at that very stamp reads as this device's. While the
row exists, every value-derived mask leaves the region bit out, so
owner adoption never offers the seed over the account's region, and a legacy
restore fills the region as it fills `US`. The group stamp cannot carry this:
any other preference moves it. Every write that removes `_regionSeeded`
removes the upload records with it. `resetCursors` keeps both, so "resync
everything" and a merge into another account leave them as they were; discarding
local data for another account and Delete all data
remove them, and after Delete all data the re-seeded row writes the flag again.
`RegionSeedProvenanceGridTest` (`:core:sync`) pins the whole grid of events:
uploads, theme-only edits after one, lost acknowledgements, sends that fail
once or twice before a retry lands (after a newer edit, after a lost
acknowledgement, across an app restart, before an account change), a merge
back into an account pushed to before, account
copies older, equal and newer, stamp collisions (the legacy stamp `1`, a group
stamped `0`, an unsent copy at the read's own stamp), resync everything and an
account change either way.

One cost is accepted: an unsent edit to one member is replaced by an account
group that is newer than it, because the group is one row with one stamp.

**Push.** Table by table, parents first, at most 500 rows per request. Bodies
carry `null` explicitly (`"rating":null`) because PostgREST's merge-duplicates
upsert only writes the keys present in the body: an omitted key can never clear
a column. A chunk is marked clean only if the row is unchanged since it was
read (`clearDirty ... AND updatedAtEpochMs = :pushedAt`), so an edit made while
the request was on the wire is sent next time.

**Pull.** Per table, `order=server_seq.asc&limit=500&server_seq=gt.<cursor>`,
looped until an **empty** page: Supabase's `max_rows` cuts a response silently,
so a short page does not mean finished. Each page is applied in one
transaction. A pulled row replaces a local one when the local row is clean or
the pulled one is strictly newer than unsent edits (the Muted Genres marker is the
exception: the earliest choice wins, dirty or not, #813); a winning `collectionEntry`
takes user fields only (favorite, rating, note, tombstone, add date) and keeps
this device's snapshot fields.

**Reconcile.** After every table has drained, for the titles touched: an
episode with `seen = 1` and no live play gets one at the tick's timestamp, and
an episode with `seen = 0` has its plays tombstoned; near-simultaneous
duplicate plays of one episode from different devices (within 5 minutes) are
merged down to the earliest, so a race between two unsynced ticks does not
read as a rewatch (issues #87/#97, ADR 0013's 2026-09-28 amendment), except a
play recorded with "watched again", which always stays, and the earliest play
without that mark, which a rewatch from a slow clock can precede (#1680). The
merge's own tombstones are provisional (`merged`, #1709): it decides over every
play the person has not removed, so the answer does not depend on which device
synced first, and the server keeps it from deleting a marked play or undoing a
removal by the person; and `airedEpisodes` is raised to the number ticked. Only then do the six cursors
move, in one transaction. A pull that fails anywhere moves none of them.

**Cursors** are `syncCursor(tableName, seq)`: one row per table, the last
`server_seq` applied, opaque to the engine. An install with no rows does a full
pull. `appSettings.syncCursorEpochMs` is dead.

**What a device leaves behind.** `syncState` records the last attempt's outcome,
error text, time and consecutive failures. Nothing reads it yet (EPIC 40).

### Snapshot refresh is not a synced write

`CollectionRepository.refreshSnapshot` (Library visit, pull-to-refresh, the
Android worker) updates provider data only and never touches `isDirty` or
`updatedAtEpochMs`, and only on a live row. `upsertSnapshot` is "add to
library" and is a synced write. Before EPIC 39 both were one call that stamped
`now` and dirtied the row, so a device that merely looked at the Library beat
other devices' real edits.

### Known limitations

- **Commit order of sequence values.** A row from a slow transaction can become
  visible behind a cursor that already passed its `server_seq`. Bounded by
  `resyncEverything()` and, once EPIC 40 lands, a weekly full reconcile.
- **Two edits to one row in the same millisecond** are indistinguishable to
  `clearDirty`'s guard.
- **An interrupted first sync** re-downloads from the start, since no cursor
  moves until everything drained.

## Delete all data on a signed-in device (#645)

Settings > Delete all data signs out first, then erases everything locally,
including `syncState.ownerAccountId` and the persisted session (`syncAccount`).
The sign-out comes before the erase, and both run through `SyncIdleLock`
(`SyncEngine`'s cycle mutex): they wait for a cycle already in flight, and none
starts until the erase is done, so no sync can pull the library back in between.
The sign-out holds the session's refresh lock, so a refresh in flight cannot
save a new session after it. Once started the erase is non-cancellable. The server copy is untouched: there is no server delete. Signing in
again is a first sync, which downloads the account's copy. A sign-out the server
does not confirm (offline) still ends the session locally, and the erase
proceeds. Until a real device and a real Supabase project have run this path,
it rests on `LocalDataEraserTest` alone.

## Automatic sync (EPIC 40, ADR 0021)

Off by default, and per device. Three layers must all pass, all enforced inside
`SyncEngine.syncNow(trigger)` by the pure `AutoSyncPolicy`:

| Layer | Where | If it fails |
|---|---|---|
| Build flag `SYNC_BACKGROUND_ENABLED` (on top of `SYNC_ENABLED` + keys) | `SyncAvailability.isBackgroundAvailable()` | no switch on Profile; every automatic trigger returns `Disabled` |
| The **Sync automatically** switch, `appSettings.syncAutomatically`, default off, never synced | `FeatureFlags.syncAutomatically` | every automatic trigger returns `Disabled`, touching neither database nor network |
| Session and entitlement | unchanged (ADR 0018) | `NotSignedIn` / `NotEntitled` |

`SyncTrigger` is `Manual | Foreground | Change | Periodic | Resume`. **Manual
always runs** (it skips the first two layers only).

| Trigger source | Mechanism | Limits |
|---|---|---|
| Local writes, all platforms | `SyncCoordinator` watches the dirty-row count | 5 s debounce; at most one change run per 30 s; backoff `30 s * 2^n` capped at 15 min; only while the process is alive |
| App foreground, all platforms | `MuvissApp`'s `AutoSyncOnForeground` -> `SyncCoordinator.onForeground()` on `ON_START` and `ON_RESUME` | skipped if a cycle finished under 60 s ago |
| Android | `SyncWorker` (WorkManager) | 1 h, unique work `background_sync`, `KEEP`, `CONNECTED` + battery not low. Scheduled and cancelled as the switch flips |
| iOS | inside `IosBackgroundRefresh.handle`, before the episode refresh | best effort, the system chooses when; no new `Info.plist` identifier |
| Desktop | timer in `Main.kt` next to `DesktopEpisodeRefresh` | 15 min, only while the window is open |
| Web | `visibilitychange` (to visible) and `online` -> `onResume()` | inert until web sign-in exists (#46) |

A weekly full pull bounds the sequence-gap risk from ADR 0020: once a week a cycle
resets the cursors and pulls from the beginning. Its timestamp is the reserved
`syncCursor` row `_lastFullPullAt`.

**What the Profile section shows.** The switch (only when the build has it, only
usable when signed in and entitled), a per-platform description ("in the
background" / "when the system allows" / "while Muviss is open"), a status line
(`Synced 3m ago`, then `4 changes waiting` or `Last sync failed: <reason>` with
**Retry**), **Resync everything** behind a confirmation, and "Session expired,
sign in again" when the session died. `AccountChanged` opens a blocking
"Which library should this device keep?" dialog (#148, the ADR 0019 decision
on #75): **Replace with <account>'s library** (`DiscardLocalData`, the default) or
**Add this device's library to <account>** (`MergeLocalDataIntoAccount`). Both
reset the cursors and make the signed-in account the owner. "Decide later",
Back or Escape choose nothing: the status line keeps saying why nothing syncs
and offers **Choose** to bring the dialog back, and every trigger keeps
returning `AccountChanged` without pushing.

**Failures** are typed (`Offline | Unauthorised | Server | Unknown`); the reason
is the leading token of `syncState.lastError` (`REASON: diagnostic text`). Copy
is `feature/profile/ui`'s `SyncCopy.kt` (Compose Resources, en + es; the domain returns kinds, not strings), never an exception's message.

### Verifying it by hand

None of these run in CI or on an emulator. Tests cover the policy, the
coordinator's timing in virtual time, the engine gating, the WorkManager result
mapper, the schedule controller, the desktop timer, the Profile section and the
whole flow against `FakeSupabaseServer`. These need a device or a project:

- **Android.** With `SYNC_BACKGROUND_ENABLED=true`, sign in, turn the switch on,
  then `adb shell dumpsys jobscheduler | grep -A4 muviss` shows the job. Run it:
  `adb shell cmd jobscheduler run -f com.codingpit.muviss <jobId>`. Turn the
  switch off and confirm the job is gone from `dumpsys`. Also build
  `assembleRelease` and run it once: a missing `-keep` rule shows up as
  `ClassNotFoundException` for `SyncWorker` only in a minified build.
- **iOS.** Run on a device or simulator, pause in the debugger and evaluate
  `e -l objc -- (void)[[BGTaskScheduler sharedScheduler] _simulateLaunchForTaskWithIdentifier:@"com.codingpit.muviss.refresh"]`. Expect `syncState` to update and the Profile line to say "Synced ...". Check the expiration path by suspending mid-run.
- **Desktop.** Package (`packageDistributionForCurrentOS`), sign in, switch on, leave the app open 20 minutes, check the status line advanced. Close it and confirm nothing runs.
- **Web.** Two tabs on the same origin: change tabs and back, toggle the network offline and online, watch the requests. Expect nothing until web sign-in exists (#46).
- **Live project.** The end-to-end flow against a real Supabase project, with `SYNC_ENTITLEMENT_OVERRIDE=true`, is still unverified (#88, #100).

## Entitlement: the server's half of the paid gate (EPIC 32, ADR 0019)

The `EntitlementGate` inside `SyncEngine` keeps an honest client honest. The
server enforces the same rule on its own, because the anon key ships in every
binary and a patched client skips any check it likes.

**Pieces** (all under `supabase/`):

| Piece | What it does |
|---|---|
| `public.entitlement(user_id, active, expires_at, updated_at, source_event, source_event_at)` | The mirror of RevenueCat's answer. RLS on; a client may **select its own row** and nothing else; there is no insert/update/delete policy, so only the service role writes. A trigger refuses an update older than the one already applied (`source_event_at`, which holds the instant of the RevenueCat read the row came from, not the event's timestamp), because webhooks arrive at least once and in any order and two reads can finish in either order. |
| `public.custom_access_token_hook(event jsonb)` | Supabase Auth's custom access token hook, enabled in `config.toml` (`[auth.hook.custom_access_token]`). Runs on every token GoTrue mints (sign-in and every refresh) and stamps `sync_until` — the grant's end as `YYYY-MM-DDTHH:MM:SSZ`, or `9999-12-31T23:59:59Z` for an active grant with no end. Inactive, expired or absent → the claim is **omitted** (and stripped if it came in). |
| Every synced table's policy | `auth.uid() = user_id and (auth.jwt()->>'sync_until')::timestamptz > now()` in both `using` and `with check` (co-watch: `(auth.uid() = user_id or auth.uid() = recipient_id) and …` / `auth.uid() = user_id and …`). Still flat — ADR 0022's invariant 4. A missing claim casts to null and fails closed. |
| `functions/revenuecat-webhook` | RevenueCat → `entitlement`, as the service role. Checks `Authorization` against `REVENUECAT_WEBHOOK_SECRET` (constant time), only acts on entitlement id `sync`, requires `app_user_id` to be a Supabase uid, answers 200 for event types that do not change access. Reads each named user's Customer Info from RevenueCat's REST API with `REVENUECAT_SECRET_API_KEY` (a secret key, server-side only; without it every event is answered 500 and nothing is written). `REVENUECAT_ALLOWED_ENVIRONMENTS` (default `PRODUCTION`) decides whether `SANDBOX` purchases count. JWT verification is off for this function only. |
| `functions/delete-account` | `POST` with the caller's own access token. Resolves the user through GoTrue (`/auth/v1/user`) and hard-deletes exactly that user with the admin API; every table cascades from `auth.users`. Never takes a user id from the request. |

**Event mapping** (`revenuecat-webhook/logic.ts`, #1232): an event only says
*who* to look at. For `INITIAL_PURCHASE`, `RENEWAL`, `UNCANCELLATION`,
`NON_RENEWING_PURCHASE`, `PRODUCT_CHANGE`, `SUBSCRIPTION_EXTENDED`,
`TEMPORARY_ENTITLEMENT_GRANT`, `REFUND_REVERSED`, `CANCELLATION` (how a
refund arrives), `REFUND`, `BILLING_ISSUE` and `EXPIRATION` that concern
`sync`, the user is
`app_user_id`; for `TRANSFER` it is every Supabase uid on both sides, unless
its `entitlement_ids` list other entitlements and not `sync`. An event whose
`environment` is not accepted is ignored; `TRANSFER` and
`TEMPORARY_ENTITLEMENT_GRANT` may omit it (and the grant may name no
entitlement), and are read anyway, since the read refuses sandbox grants on
its own. Everything else, including unknown types, is a 200 no-op. Each user's row is then whatever
`GET /v1/subscribers/{app_user_id}` says at that moment: no `sync`
entitlement → inactive; `expires_date` null → active with no end; otherwise
the end is the later of `expires_date` and `grace_period_expires_date`. Since
RevenueCat folds every purchase that grants `sync` into one entitlement, two
overlapping purchases, events delivered out of order or with equal
timestamps, and a transfer racing a renewal all land on RevenueCat's current
answer. The row's `source_event_at` is that read's `request_date_ms`, so the
trigger also discards a slower, older read that finishes after a newer one
(two reads in the same millisecond are taken as the same instant).

All reads happen before any write: a failed, timed-out (10 s) or malformed
read answers 500, RevenueCat retries, and nothing is written. The read
**creates** a RevenueCat customer it does not know, which is why only uids an
event named are ever read. While `SANDBOX` is not accepted, a user whose
`sync` entitlement comes from a sandbox purchase (or from a purchase Customer
Info cannot place) is skipped, so a sandbox purchase neither grants sync nor
lowers a stored production grant. A row for a deleted account is skipped, not
the whole event. Logs carry status codes only, never the key or a payload.
Every outbound request from both functions has a 10 s deadline.

**What a client sees** (observed against the local stack):

| Situation | Result |
|---|---|
| Push (insert or `merge-duplicates` upsert over an existing row) without a valid `sync_until` | **HTTP 403**, PostgREST code **`42501`**, `new row violates row-level security policy for table "…"` |
| Pull without a valid `sync_until` | **HTTP 200 `[]`** — indistinguishable from "nothing new", so it must not be read as success when the engine already knows it is not entitled |
| Token minted before the purchase landed | still no claim: wait for the `entitlement` row to turn active, *then* refresh the session |
| Client writes `entitlement` | HTTP 403, `42501` `permission denied for table entitlement` |
| anon (no token) on any synced table or `entitlement` | HTTP 401, `42501` `permission denied for table …` (anon holds no privilege since `20261126000100`) |
| Push with a still-valid token after `delete-account` | HTTP 409, `23503` (the user row is gone) |

A lapse takes effect when the current token expires (`jwt_expiry`, one hour)
or `sync_until` passes, whichever is first. Server rows are kept, read-locked,
and readable again after a renewal.

### What the client does with it (#279)

The client half lives in `:core:sync` and `:core:billing`, joined in
`app/shared/.../di/BillingSyncBridge.kt` (`:core:sync` still never depends on
`:core:billing`).

- **The claim is read, not verified.** `SupabaseSyncBackend.syncGrantedUntil()`
  decodes `sync_until` from the access token's payload (`SupabaseClaims.kt`);
  anything malformed reads as no grant. That is enough: the server verifies the
  same token and compares the same claim on every request, so a forged claim
  buys a patched client a 403 and nothing else.
- **No grant, no cycle.** Before anything else — before adopting the account,
  before resolving an account change with Discard or Merge, before a push —
  `SyncEngine` checks the claim against the device clock. A token that has
  expired grants nothing whatever its claim says (the server refuses it). If
  the claim is missing or past, the engine renews the session **once** (the
  token may predate a purchase, made on this device or another) and checks
  again; still nothing is `SyncOutcome.NotEntitled`, with no table request
  sent, nothing recorded as a failure, and `lastSyncedAt` untouched. A token
  within a minute of expiry is renewed first even when it grants, because the
  cycle's first request would renew it anyway and a renewal without the claim
  must show up here, before the library is touched. This is what keeps the
  silent `200 []` from ever reading as a successful sync. The renewal only
  happens once the client gate (`EntitlementGate`) has already said yes, so a
  user who never paid costs no refresh — except under `SYNC_ENTITLEMENT_OVERRIDE`
  against a server with no `entitlement` row, which renews once per cycle.
- **One account per cycle.** A cycle stops, before an owner check, a discard,
  a merge or a push, if a renewal hands it another account's session (a
  sign-in landed meanwhile). Between those checks, every push chunk and pull
  page is bound to the cycle's account by the backend itself (`pushAs`,
  `pullAs`, `pushDisplayPreferencesAs`): each request, and its 401 retry, is
  sent only while the session is still that account's, and otherwise fails with
  `SyncAccountMovedException` unsent. A sign-in between two chunks or two pages
  therefore sends no row to the new account and reads none of its rows; the
  cycle answers `AccountChanged`, the rows not yet sent stay dirty, and no
  cursor moves (#1313, `SyncPushAccountPinTest`). Co-watch's transport is not
  bound yet (#1415). `resolveAccountChange` and `deleteAccount` are
  bound to the account signed in when they are called: if another one signs in
  before they run, they apply nothing and answer `AccountChanged`.
- **A refused push.** The backend turns a push answered 403 + `42501` into
  `SyncWriteRefusedException`. The engine reads it as `NotEntitled` only if the
  credentials *now* carry no live claim (it ran out mid-cycle, or a 401 renewal
  minted a token without one); with a live claim it stays
  `Failed(Unauthorised)` — co-watch forgeries get the same 403/`42501`. After the
  pull the claim is checked once more, without renewing (a renewal could grant
  again and hide that pages were read without one), so a grant that lapsed
  mid-pull does not advance "last synced" either.
- **`SupabaseEntitlementProvider`** (`:core:billing`, every platform) is bound by
  `billingModule` whenever `SYNC_ENTITLEMENT_OVERRIDE` is not set, over the
  `EntitlementSource` the bridge builds on the sync backend (the backend's own
  session and refresh lock: GoTrue rotates refresh tokens, so a second refresher
  would break the first). A live claim is `Active` with no request; otherwise
  `GET /rest/v1/entitlement?select=active,expires_at` decides (`active` and
  `expires_at` null or future → `Active`, else `Inactive`); a failed read is
  `Unknown`, which is not a grant. Signed out is `Inactive`.
- **After a purchase**, `EntitlementProvider.refreshAfterPurchase()` polls that
  row with backoff (8 reads, about 40 s; `PurchasePolling`) until it is active,
  **then** renews the session, and returns `Active` once the new token carries
  the claim. It answers `Unknown` ("processing", not a failure) if the webhook
  has not landed within the budget, if the renewal fails or brings no claim, or
  if another account signs in while it polls or renews (the wait is bound to
  the buyer's account id, so the same account renewing its token is fine); and
  `Inactive` when there is no account at all. The paywall (a later PR) calls it
  when the store reports the purchase done.
- **Delete account**: `SyncEngine.deleteAccount()` reads the signed-in account
  before anything else → `SyncBackend.deleteAccount(accountId)` → `POST
  /functions/v1/delete-account` with that account's token; if another account
  has signed in by then, nothing is sent. On 200 the session is cleared
  **locally** if it is still that account's (no `/logout`: the user is gone), and then this
  device's library is **erased** if it belongs to the account being deleted. If it
  belongs to another account (signed in over and not yet resolved), nothing local
  is erased and the library keeps its owner (`DeletedOtherAccountsLibraryKept`):
  that account can still sync and its unsent edits are not lost (#1372). Only the
  last failure is cleared, so a session-expired notice does not outlive the
  deleted sign-in. The
  erase goes through `AccountLocalDataEraser` — the same
  erase as Settings' "Delete all data" (`DeleteAllDataUseCase`, bound by
  `accountDeletionBridgeModule` in `:app:shared`, the same join as
  `TitleRefresher`; `:core:sync` cannot depend on settings). Erasing clears the
  library, the sync cursors and the `syncState` row, so the next sign-in is a
  first sync with nothing to ask about. The person must be told before this
  runs, and the confirmation must say whether the library on this device is
  theirs (erased) or another account's (kept): the copy is the calling UI's
  (none exists yet). Tracked for the UI in a follow-up issue.
  Before the request goes out, a library that never synced is adopted by the
  account that asked (owner recorded, every row marked for upload: what its
  first sync would do), so the library has an owner on disk whatever happens
  next, a killed process included. A failed server call leaves the library's
  data untouched; adopted or not, the same account's next sync does what it
  would have done anyway. It can still sign the device out: a 401 renews the
  session, and a rejected refresh token clears it, as any renewal does. If the
  server confirmed and the erase then throws, the account is gone regardless:
  the engine drops the cursors and the last failure, and reports
  `DeletedLocalDataNotErased(reason)`, not `Failed`. The erase is one
  transaction, so whether it throws, is cancelled or the process dies, the
  library keeps its owner: any other account that signs in next gets
  `AccountChanged` and chooses; it never adopts and uploads the leftover
  library unasked. The outcome is `AccountDeletionOutcome`: `Deleted`,
  `DeletedLocalDataNotErased(reason)`, `DeletedOtherAccountsLibraryKept`,
  `NotSignedIn`, `AccountChanged` (another
  account signed in before the deletion could start; nothing was deleted, so
  ask again for the account now signed in) or `Failed(reason)`. None carries
  text to show.
  Signing out (as opposed to deleting) still keeps the library; ADR 0019.

**Against a project without the `20261126…` migrations** no token ever
carries `sync_until`, so this client reports `NotEntitled` on every cycle even
with the override. Run against the local stack, or apply the migrations first
(#282).

`FakeSupabaseServer` models all of it: JWT-shaped tokens
(`FakeSupabaseServer.accessToken(userId, syncUntil)`), the claim gate on every
synced table, `entitlement` (own row readable, writes refused), tokens minted
with the claim the hook would stamp at that moment (`grantEntitlement` /
`revokeEntitlement` reach only tokens minted afterwards), and `delete-account`
(the still-valid token then gets 409 / `23503`). `signUp` defaults to an
entitled user; pass `entitled = false` for one who never paid.

**Developing against a project with these migrations**: `SYNC_ENTITLEMENT_OVERRIDE=true`
only opens the *client* gate. The server now also needs an `entitlement` row
for your user, written as `postgres` (SQL editor, or `psql` on the local stack):

```sql
insert into public.entitlement (user_id, active, expires_at, source_event)
values ('<your auth uid>', true, null, 'MANUAL:dev')
on conflict (user_id) do update set active = true, expires_at = null;
```

then sign out and in again (or wait for a refresh) so the token carries the
claim.

### Running the server tests locally

Local stack only — Docker, no project, nothing deployed. CI's `supabase` lane
runs both on every PR that touches `supabase/` (#280):

```bash
supabase start                      # once; applies config.toml (the hook included)
supabase db reset                   # every migration from empty
supabase test db                    # pgTAP: sync_server_seq + sync_entitlement
supabase stop
```

The Edge Functions' logic is tested with Deno, either installed or in a
container:

```bash
docker run --rm -v "$PWD/supabase/functions:/fn" -w /fn denoland/deno:2.1.4 \
  sh -c 'deno fmt --check && deno lint && deno check */index.ts && deno test --allow-net=jsr.io'
```

To exercise the functions against the local stack, put
`REVENUECAT_WEBHOOK_SECRET=…`, `REVENUECAT_SECRET_API_KEY=…` (the webhook
reads RevenueCat's real API with it; without it every event is a 500) and
`REVENUECAT_ALLOWED_ENVIRONMENTS=SANDBOX,PRODUCTION`
in an env file outside the repo and run `supabase functions serve --env-file <it>`;
they answer on `http://127.0.0.1:54321/functions/v1/<name>`. A local user with
a password (admin API, `email_confirm: true`) signs in with
`/auth/v1/token?grant_type=password`, which is how the hook's claim can be
seen end to end.

### Applying it to a hosted project (not done; owner step, #282)

Nothing above has been deployed. Applying it is one change, in this order,
because the policies refuse every sync the moment they land:

1. `supabase db push` (the three `20261126…` entitlement migrations).
2. Enable the hook on the project (Authentication → Hooks, or
   `supabase config push`) — without it no token carries `sync_until` and
   nobody can sync.
3. `supabase secrets set REVENUECAT_WEBHOOK_SECRET=… REVENUECAT_SECRET_API_KEY=…`
   (the webhook answers 500 to every event without either) and
   `supabase functions deploy revenuecat-webhook delete-account`.
4. In RevenueCat: webhook URL `https://<ref>.supabase.co/functions/v1/revenuecat-webhook`,
   Authorization header value = the same secret, entitlement identifier `sync`.
5. Insert an `entitlement` row for every account that should keep syncing
   (see above), then re-run `scripts/sync/verify-rls.sh`.

## Auth endpoints used

Plain HTTP against GoTrue (`{SUPABASE_URL}/auth/v1/...`), not the
`supabase-kt` SDK — see ADR 0009. Verified against
[GoTrue's OpenAPI spec](https://github.com/supabase/auth), not just SDK docs
(which don't publish the raw wire format):

| Endpoint | Used for |
|---|---|
| `POST /auth/v1/signup` (empty body) | `signInAnonymously` — GoTrue's anonymous sign-in shape, requires the project setting from step 2 above |
| `GET /auth/v1/authorize?provider=…&redirect_to=…&code_challenge=…&code_challenge_method=s256` | `beginOAuth` — **built, never requested**. It answers 302 to the provider, so following it from the HTTP client would authenticate the client rather than the user; the browser has to make this request |
| `POST /auth/v1/token?grant_type=pkce` `{ "auth_code", "code_verifier" }` | `completeOAuth` — redeems the `code` from the redirect. The verifier proves the code was issued to this device's attempt, which matters because `muviss://auth-callback` is a custom scheme any app can register (ADR 0014) |
| `POST /auth/v1/token?grant_type=refresh_token` `{ "refresh_token" }` | `refreshSession` — Supabase access tokens last about an hour, so without this a session stops syncing the same day it is created and only a re-login recovers. GoTrue **rotates** the refresh token on every use, so the returned one is the one to keep |
| `POST /auth/v1/logout` | `signOut` |

All require an `apikey: <anon key>` header; those acting on an existing
session additionally send `Authorization: Bearer <access_token>`.

## Verification status

Verified against the live project (`sodjedenvnvsuktbxevt`, eu-west-1) on
2026-08-29, on an Android device:

- **The schema applies.** All six tables with their primary keys and
  `(user_id, updated_at_epoch_ms)` indexes.
- **RLS blocks cross-user access.** An unauthenticated `GET` with the anon key
  returns `200 []` on every table and a `POST` is refused `401`. The `200` is
  the correct result, not a leak: `auth.uid()` is null without a token, so the
  policy matches no rows. A `200` *with rows* would be the leak.
- **OAuth round trip.** GitHub authorize → redirect → code exchange → session
  persisted, then a full push and pull. Device and server row counts matched
  exactly across all six tables.
- **`discard_stale_write()` fires on the upsert path.** A write with an older
  `updated_at_epoch_ms` returned `200` and left the row untouched; a newer one
  applied. This is the assumption the push-then-pull ordering rests on — push
  is unconditional *because* the server drops stale writes — and the 2xx on a
  discarded write is exactly why "the request succeeded" is not evidence.
- **Rewatch history crosses the wire**, carrying the derived ids `7.sqm`
  backfilled (ADR 0013).
- **The v7 → v8 migration runs on a real device**, against a seeded database:
  version bumped, `episodePlay` rebuilt, every row preserved with its id
  derived, `lastSyncedAtEpochMs` untouched.

Re-run any of these with `scripts/sync/` — see that directory's README.

Verified 2026-09-28, for EPIC 39's server-sequence work and EPIC 41's co-watch
RLS (#100, #88, #129) — partly against the live project (read-only SQL,
`supabase db query --linked`), partly against a local Docker stack running the
linked project's migrations byte-identical and from scratch (`supabase start`
+ `supabase test db --local`), since the live project intentionally has no
safe way to create throwaway test accounts (anonymous sign-in disabled, email
signup domain-restricted) — see EPIC 43 (#151), filed to give this a proper
home:

- **Server-seq backfill invariants hold on the live project.** No table has a
  null `server_seq`; `sync_change_seq`'s `last_value` is ≥ every table's max.
- **The pgTAP suite passes**: `sync_server_seq.test.sql`, 22/22 assertions,
  against migrations applied fresh from empty. This is also where
  `FakeSupabaseServer`'s two load-bearing claims get an independent check
  against the real triggers, not just the model: a discarded write is refused
  *and* keeps its old `server_seq`, so it never appears in anyone's feed.
- **Null clearing, both directions** (issue #88): a `merge-duplicates` upsert
  that omits a key never clears the column; the same upsert with the key set
  to `null` does. Confirms `SupabasePostgrestClient`'s `explicitNulls = true`
  is load-bearing, not incidental.
- **Co-watch RLS (#129), with three real accounts, not the fake.** An
  unlinked third account sees `200 []` on `cowatch_pool_entry` while two
  linked accounts see rows addressed to each other; a forged row (posting as
  a third account with someone else's `user_id`) is refused `403`; an
  unauthenticated `GET`/`POST` behave exactly as the six-table table above
  already describes. This is the actual claim ADR 0022 makes, tested for the
  first time.
- **Hosted `max_rows`** (issue #88) — the configured value itself is
  dashboard-only, not checkable via CLI/SQL; no table on the live project is
  within reach of even the local default of 1000 rows today, so this isn't
  currently biting anyone in practice.

Since 2026-10-17 (#129) the RLS claims above are also a **pgTAP suite**,
`supabase/tests/database/sync_rls.test.sql`, run by CI on every change to
`supabase/` against the migrations from empty: RLS and a policy on every
public table, three accounts (two Companions and a stranger) on the co-watch
tables, forged writes, anonymous reads and writes. Its first run found that
the co-watch addressee could hard-delete the author's rows (`using` governs
DELETE, `with check` does not); `20261017000000_cowatch_addressee_reads_only.sql`
splits the policy per command.

**Still not run**: the Android `9.sqm` upgrade and first-sync-after-upgrade
reconcile against a real seeded device (#100 items 5-6) — needs a deliberate
device pass, not attempted this round.

## Still open

- **Token refresh against a live session.** The logic is covered by
  `SupabaseSyncBackendTest` over a `MockEngine`, but nothing has yet watched a
  real Supabase token cross its one-hour expiry. Sign in, leave the app more
  than an hour, return, and confirm sync still succeeds.
- **Fresh-install restore** (issue #8's acceptance criterion). Clearing the app
  data and signing in again should bring the whole library back from the
  server. The pull path is exercised, but not from an empty database.
