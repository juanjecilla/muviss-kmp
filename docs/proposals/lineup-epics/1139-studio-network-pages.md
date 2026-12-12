# Discover: studio and TV network pages (#1139)

Spec: `docs/proposals/discover-lineup.md`, "Later". This note is the plan layer only.

## Scope
- A paged grid for one company (`with_companies`) or one TV network (`with_networks`).
- Reachable from a shelf header or from a studio chip (EPIC 55).

## Slices
- `:core:network`: `DiscoverFilters.companyIds` and `networkIds`, mapped to `with_companies` and `with_networks`; a `company/{id}` and `network/{id}` lookup for the name. The lookup is a details call, so it bypasses `HttpCache` (CLAUDE.md rule).
- `:feature:search:domain`: a studio page is `discoverFiltered` with one company or network, and nothing else.
- `:feature:search:data`: pages cached under `discoverCache` keyed by company or network id, page and language.
- `:feature:search:ui`: a `StudioRoute` (or one route with a kind), the grid shared with `ShelfRoute` from 1132, a header with the name.

## Data and migration
- None beyond the `discoverCache` keys. No schema change.

## TMDB cost
- One `discover` request per page per 6 h.
- One name lookup per company or network per visit, cached.

## Risks
- `with_companies` is production companies, not distributors. Same limit as Criterion (57): a studio page can miss most of a distributor's catalogue. Say so on the page or in the spec.
- Logos are branding. The Criterion rule (no logo) was written for a distributor. Studio logos are a separate call.
- Muted Genres on a studio grid: ADR 0031 says muting narrows suggestions, and a title opened or searched by name is shown regardless. A studio grid is browsing, not suggesting, so the rule is unclear.

## Dependencies on open drafts
- Requires EPIC 54 (shared grid, `DiscoverFilters`) and EPIC 55 (the studio chip).

## ADR
- **No**, unless the answer to the muting question changes ADR 0031. Then a short amendment.

## Ordered PR-sized work items
1. `companyIds` and `networkIds` in `DiscoverFilters`, with mapping and MockEngine tests.
2. Name lookup endpoints for company and network.
3. Domain page use case and data cache keys; commonTest.
4. Route and grid UI (shared with `ShelfRoute`); Compose test.
5. Entry points: shelf header and studio chip (with 1133).
6. Landing and Play copy if user-visible, in that PR.

## Questions for the owner
1. Do Muted Genres narrow a studio or network grid?
2. Show studio logos, or names only?
3. Say on the page that a studio page lists production companies, not every distributor's titles?
