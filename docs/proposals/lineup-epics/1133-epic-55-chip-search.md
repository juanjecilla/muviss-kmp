# EPIC 55: Chip search (#1133)

Spec: `docs/proposals/discover-lineup.md`, "Chip search (EPIC 55)". This note is the plan layer only.

## Scope
- Typed search returns entities: titles, People, Keywords, Collections, Studios.
- Tapping an entity makes a chip. Entity chips and fixed chips (Movie/TV, Genre, Decade, Min rating, Original language) build one `discoverFiltered` query.
- A person chip on TV falls back to that person's Filmography.
- Typed text and chips are separate modes. `/discover` takes no text.
- Muting follows the "Muted genres in search" Display Preference (`mutedGenresInSearch`). A chosen genre chip always shows its genre (ADR 0031).
- "On my services" is out of scope here (see Dependencies).

## Slices
- `:core:network`: `search/person`, `search/keyword`, `search/collection`, `search/company` endpoints. `DiscoverFilters` gains `companyIds` (for 1139 too), `castIds` and `crewIds` (films only), and keeps `keywordIds` from EPIC 54.
- `:core:network` mapper: `search/multi` persons are dropped today (`TmdbMappers.kt`, "drops non movie/tv rows"). Persons need a distinct result type, not a `MediaSummary`.
- `:feature:search:domain`: a pure `ChipQuery` model that turns chips into `DiscoverFilters`, the TV person fallback rule, and the muting rule per chip kind. commonTest.
- `:feature:search:ui`: a `ChipRow` (entity and fixed chips), the two modes in `SearchViewModel`, a result list for entities, goldens and a Compose test for the row.
- No new module, no new route beyond what `SearchRoute` already has.

## Data and migration
- **None.** No table, no column, no export or sync change. Search history is not in scope.

## TMDB cost
- Typed entity search: one request per entity endpoint per debounced query. Up to four or five in parallel, bounded by the 4-in-flight cap. Debounce and a minimum length are required before this is built.
- Chip query: one `discover/{movie|tv}` request per page. Page 1 on submit, further pages on scroll.
- TV person fallback: one `person/{id}` with `combined_credits`, which bypasses `HttpCache` by design.
- Entity lookups for studios and keywords are not cached today. Cache them in `discoverCache` under a search key, 6 h, or accept the cost and say so.

## Risks
- Per-keystroke fan-out. Without debounce, a typed word costs four or five requests per character.
- Mixing persons into the title list changes what a typed query returns. Persons as a separate section is safer.
- Two modes (text and chips) can confuse a person who types a name and then taps a chip. Needs a clear empty state.
- Muting: a chosen genre chip overrides the mute, but a keyword chip whose titles include a muted genre is hidden. Rule must be written and tested.

## Dependencies on open drafts
- Needs EPIC 54's `DiscoverFilters` fields (`keywordIds`) first.
- #1455 (On my services chip and shelf, #1136) adds a chip to the same row. Merge order matters. The spec's "deferred" line for On my services is now stale.
- #1450 (the muted-genres chip in Spanish): same row, small conflict risk.

## ADR
- **No.** The muting rules are ADR 0031 and the Display Preference is ADR 0036, both as written.

## Ordered PR-sized work items
1. `search/person`, `search/keyword`, `search/collection`, `search/company` endpoints and the persons result type; MockEngine tests per endpoint.
2. `DiscoverFilters` additions (`companyIds`, `castIds`, `crewIds`) with mapping tests (coordinate with 1132 item 3 and 1139).
3. `ChipQuery` domain model and muting rules, commonTest (underscore names: commonTest rule).
4. `SearchViewModel` modes: text and chips, TV person fallback, both muting settings.
5. `ChipRow` UI, Compose test (tag-based), golden.
6. Landing en and es, plus Play description if what the app does changes, in the PR that ships the chips (`feat` PRs touching `feature/` need `website/` or `no-landing`).

## Questions for the owner
1. Should persons appear as their own section in typed results, or only as a chip-producing row?
2. A keyword chip whose titles include a muted genre: hidden, or shown because the keyword was chosen on purpose? ADR 0031 says a chosen genre shows, a chosen keyword is not a genre.
3. Is On my services (#1455) a sixth fixed chip, and in which position?
4. Cache entity lookups (6 h) or fetch them every time?
