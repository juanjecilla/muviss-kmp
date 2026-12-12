# Lineup: a people shelf (#1138)

Spec: `docs/proposals/discover-lineup.md`, "Later" lists the people row. This note is the plan layer only.

## Scope
- A Shelf Source that shows People (faces) instead of titles, for example trending people. Each face opens `PersonRoute`.
- Nothing about a Person is stored, and there is no following (the spec's rule).

## Slices
- `:core:network`: a `trending/person/{day|week}` endpoint and a person list mapping (id, name, profile path). Not `person/{id}`, which the `person` kind uses for one person.
- `:feature:search:domain`: a shelf item type that is either a title or a person. Today a shelf holds `MediaSummary`, so this is a sum type, not a field.
- `:feature:search:data`: the response is a Shelf Copy under `discoverCache`, keyed by shelf id and language.
- `:feature:search:ui`: a face row (circular images), `PersonRoute` on tap, goldens.

## Data and migration
- None locally, beyond the Shelf Copy in `discoverCache` (no schema change, per 1132).
- The `lineupCache` from 1132 covers the Lineup itself.

## TMDB cost
- One `trending/person` request per shelf per 6 h. Image loads go through Coil's cache.

## Risks
- **Conflict with the spec:** "Nothing about a Person is stored" versus a Shelf Copy that keeps a person's name and profile path offline. Needs a ruling; the Shelf Copy reading is the likely answer, and the glossary says a Shelf Copy stores what its source returned.
- The Lineup schema needs a new kind, or a people option on `chart`. An additive kind is fine for schema v1, but older builds skip it silently (see 1132's `minAppVersion` question).
- TMDB person images are third-party images. Same handling as posters.

## Dependencies on open drafts
- Requires EPIC 54 (served shelves).

## ADR
- **No.** An additive Lineup kind does not change `schemaVersion`.

## Ordered PR-sized work items
1. Schema and validator: the new kind, with a sample in `docs/samples/lineup`.
2. `trending/person` endpoint and mapping, MockEngine test.
3. Domain sum type for shelf items; commonTest.
4. Face row UI, `PersonRoute` navigation, Compose test and golden.
5. Landing copy, if the People row is announced; otherwise covered by the EPIC 54 copy.

## Questions for the owner
1. Is a Shelf Copy of a person's name and profile path acceptable under "nothing about a Person is stored"?
2. Day or week for trending people?
3. Should an older build show a gap, or a reason?
