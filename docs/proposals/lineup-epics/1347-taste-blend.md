# Taste Profile follow-up: For you blend weights, Triage and other signals (#1347)

Follow-up to #406 (open draft #1351). Parent: EPIC 51 (#396). This note is the plan layer only.

## Premise check
- `TasteForYou`, `TasteForYou.MIN_SEEDS`, the `taste:<type>:<id>` cache keys and the third `genreKeyOf` exist only in draft #1351 (`feat/406-taste-for-you`). On develop there are two copies of `genreKeyOf` (`TasteRules` in `:feature:settings:domain`, `TasteSignals` in `:feature:nextpick:data`). Everything in #1347 builds on #1351 and cannot start before it merges.

## Scope (four decisions, each built or closed with a reason)
1. **Triage.** Should `DeckSource` read liked genres for order only, never to hide a title? Measure before changing the order.
2. **Blend weights.** Replace the "library first, taste appended" rule with a weighted blend (seed rank, genre match, recency).
3. **Other signals.** Languages (`with_original_language`), services (`watch_provider`), formats. Each needs its own request budget.
4. **Which genres to ask.** Recency of the like, or coverage by the library's seeds. Plus the `MIN_SEEDS` threshold and `genreKeyOf` in `:models`.

## Slices
- `:models`: `genreKeyOf` moves here once #1351 merges, so there is one copy (the three copies are kept in step by a comment today).
- `:feature:search:domain`: the blend as pure logic (`TasteForYou`), commonTest. Muted genres still hide a liked genre (the Taste Profile rule: a genre is liked or muted, never both).
- `:feature:search:data`: taste picks cached per genre in `discoverCache` (6 h, as #1351 does).
- `:feature:triage:domain`: `DeckSource` order, only if the measurement says so.
- `:feature:settings:api`: the Taste Profile read, if Triage reads it.

## Data and migration
- None. `tasteProfile` already exists (`24.sqm`). It has `updatedAtEpochMs`, which can stand in for recency of a like (approximate: it changes on any write and on sync).
- A real like date would need a column, and so a migration. Only if the approximation fails the measurement.

## TMDB cost
- A blend that reorders existing answers adds **zero** requests.
- Each new taste discover page is one request per (type, genre, language or provider, page) per 6 h. An unchanged profile costs nothing on refresh.
- Languages and services multiply the keys. A services signal adds `watch_provider` and needs `watchRegion`. The For you budget today is at most two extra genre requests per refresh; keep that cap for each new signal, and state the new cap in its PR.
- Triage order from taste: zero TMDB requests if it reads the local profile.

## Risks
- Measurement: there are no analytics (#29 was narrowed to analytics, and #1335 is a research draft with no decision). Without an instrument, the Triage change cannot be measured as the issue asks.
- A taste-ordered Triage deck could bias the person away from titles. The issue's rule is order only, never a hidden title. Keep it.
- Services depend on #585 and its drafts (#1287, #1302, #1312, #1329) for per-region ids.
- Learning from accepts and rejects (#405, research #1344) is a separate decision; do not fold it in.
- A new `FeatureFlag` for a Triage experiment means updating the four fakes and `FakeFeatureFlags` (CLAUDE.md).

## Dependencies on open drafts
- #1351 (#406): hard. `TasteForYou` and the cache keys live there.
- #585 and its drafts: for the services signal.
- #1344 (#405 research): informs blend weights; not a blocker.

## ADR
- **No** for blend weights (ranking inside ADR 0032's rules over history).
- **Short ADR yes** only if Triage reads the Taste Profile, because that changes what the deck is built from. Decide after the measurement.

## Ordered PR-sized work items
1. Wait for #1351 to merge.
2. Move `genreKeyOf` to `:models`; one copy, tests moved with it.
3. Blend as pure logic with weights and the `MIN_SEEDS` threshold; commonTest.
4. Which-genres rule (recency via `updatedAtEpochMs`, or coverage); commonTest.
5. Measurement decision (instrument or none); then the Triage order behind a flag, if decided.
6. One PR per additional signal, each stating its request cap and offline behaviour. Services after the #585 chain.
7. Close #1347's items with a reason where not built.

## Questions for the owner
1. What measures a Triage order change? There are no analytics. Without an answer, close item 5 as "not measured".
2. Approve the blend weights as a product choice, or keep "library first"?
3. Is `updatedAtEpochMs` a good enough recency for "which genres to ask", or should a like get its own date?
4. Per-signal request caps: is two extra genre requests the budget for every signal, or should each have its own?
