# Lineup: host on Supabase (#1140)

Design, needs and risks: `docs/proposals/lineup-backend.md` (not restated). Decision context: ADR 0040. This note is the plan layer only.

## Scope
- Move the Lineup from the static file to a `content` schema on the sync project, served through an Edge Function that renders the same v1 JSON. The app does not change: `lineupUrl` points at the function.
- Not scheduled. Do it when editing by PR, or the file's size, hurts.

## Slices
- Remote only: a Supabase migration (schema, tables, grants, RLS), a pgTAP test, an Edge Function, and a seeding script from the checked-in JSON.
- App: none, if `lineupUrl` is the only switch. The Remote Config key already exists (`lineupUrl` in `RemoteValues`).

## Data and migration
- A `content` schema: `content.lineup`, `content.shelf`, `content.title_set`. `anon` gets select only, through RLS. No join to any user table.
- No local migration.
- `supabase/config.toml` exposes `[api] schemas` only if the function is not used.

## TMDB cost
- None beyond the Lineup's own requests.

## Risks
- Free-tier projects pause when idle. The static file stays published, so a pause costs freshness, not Discover.
- Anonymous traffic shares the sync project's quota with paying users. A separate project is the way out.
- `docs/PRIVACY.md` must describe the anonymous read.
- The first Edge Function in the project is new operational surface.

## Dependencies on open drafts
- EPIC 54 shipped first.
- #151 (staging project, EPIC 43) is still open, and the spec says to test there first.
- #316 (ConfigCat product) is needed to switch `lineupUrl` remotely.

## ADR
- **Yes.** Supersede or amend ADR 0040 when this is built: the hosting decision changes.

## Ordered PR-sized work items
1. Wait for the trigger (quota or edit pain). No work before that.
2. Staging project (#151).
3. Migration and pgTAP test: anon reads `content`, cannot write it, cannot read a user table.
4. Seeding script, validated by the same schema as 1132.
5. Edge Function with ETag and Cache-Control.
6. Owner switches `lineupUrl` (remote, no app release).
7. ADR and `docs/PRIVACY.md`.

## Questions for the owner
1. Accept sharing the sync project's quota with anonymous Lineup reads, or use a separate project from the start?
2. Who may write `content`: dashboard only, or a CI job with the service role (kept out of the app and the repo)?
