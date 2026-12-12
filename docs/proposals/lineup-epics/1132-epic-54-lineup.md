# EPIC 54: Discover Lineup (#1132)

Spec: `docs/proposals/discover-lineup.md` (not restated here). Hosting: ADR 0040. This note is the plan layer only.

## Scope
- Lineup JSON (`schemaVersion`, shelves, categories, scheduling, regions, per-locale titles), parsed and validated on device.
- Built-in sections (`forYou`, `movieGenres`, `tvGenres`, `popularMovies`, `popularTv`) become Shelves the Lineup orders. Intro card, Triage entry, What's next and the Show-muted chip stay fixed above the shelves.
- Bundled copy for the first offline launch; stored last-good copy; fetch on foreground, at most once per 6 h, with ETag.
- `ShelfRoute(shelfId)` paged grid for "See all".
- `website/lineup.schema.json`, `scripts/lineup/validate.sh` (`--live` resolves ids), CI job, deploy workflow, landing en/es, Play description, `docs/PRIVACY.md` entry.

## Slices
- `:feature:search:domain`: Lineup model, parser and validator (pure, commonTest), schedule window with year wrap, region and locale fallback, muting rules (title shelf under 6 hides; genre-chip shelves exempt), unknown kind and invalid shelf skipped, higher major keeps stored copy.
- `:feature:search:api`: `observeShelves()` for the Discover UI and for the category switches of EPIC 56.
- `:core:network`: `MetadataProvider.summary(id)` (draft #1272); `DiscoverFilters.keywordIds` first (the other fields move to EPIC 55 and 1139); TmdbProvider endpoints for collection, list, chart, person.
- `:feature:search:data`: `LineupFetcher` (https only, `off` or blank means bundled only), `lineupCache` repository, shelf resolution through the Discover cache.
- `:feature:search:ui`: shelves on Discover, `ShelfRoute` grid, goldens.
- Bundled copy: see Questions. Its owner must not be a UI module's internal `Res`, because `:feature:search:data` cannot read it.

## Data and migration
- New `lineupCache` table: one row, raw JSON of the last good Lineup. A cache, like `remoteConfigCache`: no `isDirty`, no soft delete, absent from `SyncChangeSet` and the export, wiped by Delete all data. Needs one `.sqm` (number claimed when the branch opens), a fixture from `generateCommonMainMuvissDatabaseSchema`, and `ExportShapeTest`, `SyncChangeSetShapeTest` and the eraser test updated.
- `discoverCache` needs **no schema change**: `cacheKey` is an opaque TEXT primary key (checked in `DiscoverCache.sq`). Shelf keys are `shelf:<id>:<lang>:<page>`.
- The key must include a hash of the shelf's `source`. Otherwise an edited shelf keeps serving its old titles until the TTL ends.
- Nothing prunes rows for shelves that left the Lineup. Needs a `deleteOthers`-style query, not a migration.
- The proposal's "check the key columns" is answered: no change needed. #759 and #835 are both closed; the store-raw, filter-on-read model holds.

## TMDB cost
- Lineup file: 0 TMDB requests. One HTTP request to muvissapp.com per 6 h, usually a 304.
- `discover` shelf: 1 request per page per 6 h.
- `titles` shelf: 1 `summary` per **visible** item per 6 h, 4 in flight at most. A long Criterion-sized set is covered in `57-criterion.md`.
- `chart`, `tmdbCollection`, `tmdbList`: 1 request per page per 6 h.
- `person` shelf: 1 `person/{id}` request with `combined_credits`, per 6 h.
- Today's Discover is 4 calls plus Popular pages. The Lineup adds a bounded number per shelf, all cached.

## Risks
- **Deploy path does not work as written (blocking).** The `github-pages` environment allows deployments only from `main` (checked 2026-12-12: custom branch policy, one branch). The default branch is `develop`. `deploy-pages.yml` deploys only on pushes to `main` that touch `website/**`. So a Lineup PR merged to `develop` does not go live, and a release merge would redeploy the site without the overlay unless the deploy overlays `lineup/`. ADR 0040's "Unverified" line is now answered and needs an amendment before the workflow is written.
- Unknown kinds are skipped silently. An operator cannot see that a shelf is missing for older builds. Consider an additive `minAppVersion` field.
- Schedule windows are evaluated on the device. Local date or UTC? #656 already records that the repo has no time-zone seam.
- Muted genres and the Show-muted chip must apply the same way to served shelves as to built-in ones.
- Offline first launch: the bundled copy must pass the same validator in CI.
- Privacy: a new anonymous request to muvissapp.com. No user data. `docs/PRIVACY.md` must say so.
- Drift: #1132's body says `keywords` and `vote_count.desc`; the proposal and samples say `keywordIds` and `popularity`. The proposal governs.

## Dependencies on open drafts
- #1272 (`summary(id)`): needed by `titles` shelves. #1287, #1302, #1312 and #1329 stack on it.
- #1455 (On my services, #1136): adds a Discover chip and shelf. Not in the spec's fixed list. Merge-conflict risk in `SearchScreen`.
- #316 (ConfigCat product): not blocking, because `LINEUP_URL` is the compiled default.
- Not blocking: #151 (staging) only matters for `1140`.

## ADR
- **Yes, amend ADR 0040** (deploy path: the overlay must run from a `main`-ref job, and the trigger for a `develop` merge must be decided). Not a new ADR.

## Ordered PR-sized work items
1. ADR 0040 amendment: deploy path and trigger (docs only).
2. `website/lineup.schema.json`, `scripts/lineup/validate.sh`, CI job, `docs/samples/lineup` checked against it (no app code).
3. `DiscoverFilters.keywordIds` and TMDB mapping with MockEngine tests (`keywordIds` only).
4. Domain parser, schedule, region and locale, muting rules, with the `docs/samples/lineup/edge/*` files as test data.
5. `lineupCache` `.sqm` and fixture, fetcher (ETag, 6 h, https), repository, migration test.
6. Shelf resolution for built-in and `discover` and `chart` sources, cache keys with the source hash.
7. `summary(id)` (after #1272 merges); `titles` shelves.
8. Discover UI: served shelves behind the bundled copy; goldens and Compose tests.
9. `ShelfRoute` grid and "See all".
10. Deploy workflow (after item 1) and the `docs/PRIVACY.md` entry.
11. Landing en and es, Play description (trim full_description to fit 4000 chars: es-ES is near the limit), in the PR that ships the shelves.
12. Device check: offline first launch, Spanish titles.

## Questions for the owner
1. Approve the deploy-path amendment (dispatch from a `develop` merge to a `main`-ref job, or a different host)?
2. Bundled copy: a generated Kotlin constant owned by `:feature:search:data`, or a Compose resource in `:feature:search:ui`? The constant works on all six targets without `Res`.
3. Approve `keywordIds` and `popularity` as the spec, and update the #1132 body?
4. Schedule windows: device local date or UTC?
5. Add `minAppVersion` so an older build's missing shelf is explainable?
6. Should the built-in `forYou` shelf always be in the Lineup, even when For you is empty?
