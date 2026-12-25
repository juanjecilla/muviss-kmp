# Muviss — Epics

Roadmap. v1 (**Android, Play Store, local-only**) is feature-complete: EPICs 0–8 ✅. v2 targets **all platforms** (iOS, Desktop, Web) plus the next feature tier. Each epic maps to one GitHub issue and is scoped so a single agent can implement it end-to-end. Benchmark: [TV Time](https://www.tvtime.com) feature set, minus social/community (Muviss is user-focused, no social — see `CLAUDE.md`; EPIC 41 carves one narrow, deliberate exception and ADR 0022 states its limits).

## TV Time parity map

| TV Time feature | Muviss v1? | Epic |
|---|---|---|
| Track everything you watch (episode check-off) | Yes | E2, E3 |
| Watchlist / "watch next" | Yes | E2, E3 |
| Discover / trending / genres | Search + trending done; discover browse pending | E6 |
| New-episode notifications | Yes (local notifications, Android) | E5 |
| Viewing stats (episodes, hours, genres) | Yes (computed locally) | E4 |
| Where to watch (streaming availability) | Yes — TMDB watch/providers | E6 |
| Community / social / comments | **No — excluded by product principle**; the one exception is co-watch (pairwise, opt-in, no feeds or profiles — ADR 0022) | E41 |
| Accounts + cloud sync | Post-v1 | E9 |

## Dependency graph

```
E2 Collection ──► E3 Progress ──► E4 Stats     E7 Release Eng. (parallel from day 1)
      │                └────────► E5 Notifications
      └─────────────────────────► E6 Discovery+Providers (parallel after E2)
E8 Settings+Polish (parallel, light deps on E2/E3)          E9 Sync (post-v1)
```

| Wave | Parallel epics |
|---|---|
| 1 | E2 Collection, E7 Release Engineering |
| 2 | E3 Progress, E6 Discovery, E8 Settings & Polish |
| 3 | E4 Stats, E5 Notifications |
| 4 | Release candidate: QA pass, store listing, closed-track rollout |

---

## EPIC 0 — Foundation & Setup ✅
Repo config + `.gitignore`, rename to Muviss, version catalog, `build-logic` convention plugins, TMDB key via generated `MuvissBuildConfig`, Koin, SQLDelight, Ktor client, Coil3, kotlinx.serialization, Navigation Compose, Spotless + Detekt + pre-commit + CI, all `:core:*` and `:models` modules, all five feature slices as compiling skeletons, agent docs.

## EPIC 1 — Search & Discovery ✅
Real end-to-end reference slice. `TmdbProvider`, debounced search + weekly trending, media detail (movie + TV with seasons/episodes). Repository over `MetadataProviderRegistry`; `SearchViewModel`/`DetailViewModel`; unit + ViewModel tests.

## EPIC 2 — Collection (Library) ✅
Wire `:core:database` into DI (new `databaseModule`, register in `AppModules.kt`); implement `feature/collection` for real, copying the search slice structure.
- `CollectionRepository` (domain interface + SQLDelight impl in data) over `CollectionEntry.sq`: add/remove (soft-delete), favorite toggle, observe library as `Flow`.
- Expose add-to-collection + favorite in `collection:api`; consume from search's DetailScreen (cross-feature via `:api` only).
- Collection screen: tabs/filters by derived `WatchStatus` (Not started / Watching / Watched / Finished) + Favorites; grid of `PosterImage` cards.
- Snapshot refresh: on app open, re-pull saved titles from TMDB to update `airedEpisodes` / `productionStatus`.
- Tests: repository (JVM in-memory driver), ViewModel.

## EPIC 3 — Progress (episode tracking) ✅
The core tracking loop: tick episodes seen.
- `ProgressRepository` over `EpisodeProgress.sq`: per-episode seen toggle, mark-season/mark-all, movie watched toggle.
- Derive `WatchStatus` via existing `WatchStatusCalculator` (`:core:model`) — never stored.
- Detail screen: checkmarks per episode, season progress bars, "mark previous as seen".
- Progress tab = "Watch next": currently-Watching shows with next unseen episode, one-tap tick.
- Status transitions (Watched→Watching when new episode airs) surfaced after snapshot refresh.
- Tests: repository + status-derivation integration + ViewModel.

## EPIC 4 — Profile & Stats ✅
- Local profile (name, avatar from a preset set) persisted via DataStore or a new settings table.
- Stats computed from DB: titles by status, episodes seen, estimated hours (episode runtime from TMDB details — extend `TmdbProvider` DTOs), genre breakdown, streaks.
- Simple charts (Compose canvas; no new heavy deps — verify wasm-js publish before adding any lib).

## EPIC 5 — New-episode notifications (Android) ✅
- Background refresh via WorkManager (androidApp; scheduling behind an expect/actual or Android-only Koin binding).
- Compare stored `airedEpisodes` vs fresh TMDB data → local notification "S02E05 of X is out".
- Notification permission flow (API 33+), settings toggle global and per-show.

## EPIC 6 — Discovery & Where-to-Watch ✅
- Extend `TmdbProvider`: `/discover/movie|tv` (genre/popularity), `/genre/*/list`, `/watch/providers` (region-aware; JustWatch attribution required by TMDB terms), pagination in search results.
- Discover browse UI in the search tab (genre rows, "popular now"); "where to watch" section in Detail.
- Region/language plumbed from settings (E8).

## EPIC 7 — Release Engineering ✅ (manual pre-tag steps in RELEASING.md §7)
Everything between "builds" and "on the Play Store".
- Release signing config (keystore via env/`local.properties`, never committed) + Play App Signing.
- R8: enable minify, keep rules (Ktor / kotlinx-serialization / SQLDelight / Koin pitfalls).
- Versioning automation (versionCode from git tag / CI run number).
- Sentry KMP integration (`:core:common` init seam; DSN via build config).
- Explicit `INTERNET` permission, review `allowBackup`, Material3 theme in manifest, current `targetSdk`.
- CI release job: tag → signed AAB → artifact (Gradle Play Publisher or manual first release).
- LICENSE file + OSS attribution screen (license-report plugin); privacy policy; TMDB attribution ("This product uses the TMDB API but is not endorsed or certified by TMDB"); Play data-safety answers.
- Store listing assets: screenshots, feature graphic, description.

## EPIC 8 — Settings & UX polish ✅
- Settings for real: theme (light/dark/system), TMDB language/region (feeds E6), about + licenses, data export (JSON dump of DB).
- Bottom-nav icons (bundle vector assets manually; `material-icons` unpublished for this Compose version).
- Empty states, error states, pull-to-refresh, loading skeletons across screens.
- Baseline profile + startup performance pass (nice-to-have).

---

# v2 — All platforms + next feature tier

## Dependency graph (v2)

```
E10 Data parity ──► E13 Web release          E9 Sync ──► (cross-device value)
       │                                          ▲
       ├──► E12 Desktop release        E18 Import ┘ (shares id-mapping work)
E11 iOS release (independent)
E14 Calendar   E15 Ratings&Notes   E16 Recommendations   E17 Lists  (feature epics, all platforms)
```

| Wave | Epics |
|---|---|
| 5 | E10 Data parity, E14 Calendar |
| 6 | E11 iOS release, E12 Desktop release, E15 Ratings & notes |
| 7 | E13 Web release, E16 Recommendations, E17 Custom lists |
| 8 | E9 Sync & accounts, E18 Import |
| 9 | E19 Triage, E20 Detail rework, E21 Most rewatched, E22 Home-screen widgets |

## EPIC 10 — Platform data parity ✅ — wave 5
The DB works everywhere or the "all platforms" story is fiction.
- Fix #10: `:core:model` JS-target serialization compile break.
- SQLDelight web worker driver for JS + Wasm (`DatabaseFactory.{js,wasmJs}.kt` currently throw); verify wasm support in current SQLDelight, document limits.
- File-backed JVM driver (desktop) replacing in-memory, with real `.sqm` migrations + `verifyMigration` wired now that the schema is stable (retro-baseline current schema as migration 1).
- `DataExporter` real impls for iOS (share sheet), JVM (file save dialog), web (download).

## EPIC 11 — iOS productionization ✅ — wave 6
- Xcode project polish: signing, bundle id, version from git (match Android scheme), Sentry iOS init.
- Local notifications: `UNUserNotificationCenter` + `BGAppRefreshTask` background refresh reusing `RefreshAndFindNewEpisodesUseCase` diff (already common code).
- TestFlight pipeline (CI or documented manual), App Store listing docs (reuse `docs/store/`).

## EPIC 12 — Desktop productionization ✅ — wave 6, depends on E10
- Compose Desktop packaging: DMG / MSI / DEB via `compose.desktop` `nativeDistributions`; app icon.
- File-backed DB (from E10), window size/position persistence, desktop-appropriate navigation polish.
- CI job attaching installers to tagged releases.

## EPIC 13 — Web productionization ✅ — wave 7, depends on E10
- Wasm build deployed (GitHub Pages or similar) from CI.
- PWA manifest + icons; document offline limits.
- Web-specific UX pass (responsive grid, keyboard focus).

## EPIC 14 — Calendar & Upcoming ✅ — wave 5, all platforms
TV Time parity: upcoming schedule. Air dates already mapped (`airDateEpochDay`).
- "Upcoming" view (new tab or Progress section): next air dates for saved shows, grouped by day; agenda list first, month grid optional.
- No new endpoints. It reads the same episode catalog watch-next does — in memory until EPIC 22 stored it (ADR 0015), so despite what this line used to claim, it was a network read per show until then; it is genuinely offline now.

## EPIC 15 — Ratings & notes ✅ — wave 6, all platforms
Personal (local, no social): 1–10 rating + free-text note per title.
- Schema: columns or small table; surfaced in Detail + Collection sort/filter; ratings feed Profile stats (avg rating, top genre by rating).

## EPIC 16 — Recommendations ✅ — wave 7, all platforms
- TMDB `/recommendations` + `/similar` behind `MetadataProvider` seam.
- "More like this" row in Detail; "For you" section in Discover seeded from library favorites/top-rated.

## EPIC 17 — Custom lists ✅ — wave 7, all platforms
TV Time parity: user lists ("Marathon 2026", "With Ana").
- Schema: `list` + `listEntry` join tables (dirty-tracked for future sync); CRUD UI in Library; add-to-list from Detail.

## EPIC 18 — Import ✅ — wave 8
- Import from Trakt export / TV Time takeout / generic CSV: map external ids (IMDb/TMDB) → `MediaId`, create collection entries + progress ticks.
- Groundwork shared with additional `MetadataProvider`s (TVmaze/Trakt) from the backlog.

## EPIC 9 — Sync & Accounts ✅ — wave 8 (moved from post-v1 backlog)
`SyncEngine` (`:core:sync`) over the existing `isDirty` / `updatedAt` / soft-delete change-log, behind a backend-agnostic `SyncBackend` seam; Supabase implemented first via plain Ktor (Firebase swappable later), optional email-OTP auth, last-write-wins conflict resolution, tombstone propagation. See ADR 0009 and `docs/SYNC.md`. Issue #8.

## EPIC 19 — Triage ✅ — wave 9
Swipe-deck triage (`:feature:triage`) for filling a library fast and then keeping up with what's new. Four verdicts — Skip / Later / Watching / Caught up — recorded in a `triageDecision` log (ADR 0010) so the deck never asks twice, even after a title is later removed from the collection. Caught up writes real aired-episode ticks and lets `WatchStatusCalculator` derive Watched/Finished (ADR 0005); nothing stores a status. Entered from Discover and Settings, not a sixth bottom-bar tab. Two drag schemes behind a `FeatureFlags` seam, keyboard parity on desktop/web, decisions synced like any other user-owned table. See ADR 0010.

## EPIC 20 — Detail rework & rewatch history ✅ — wave 9

Collapsible seasons with aired-only bulk marks, a five-star rating (display-only; storage stays 1-10), the note behind a one-line affordance, a per-episode detail screen, and `episodePlay` — real rewatch history (ADR 0011, schema v7). Also fixed the Library's never-ending pull-to-refresh spinner (no `HttpTimeout` + a fully sequential refresh) and the crash where marking a currently-airing season seen pushed `seenEpisodes` past `airedEpisodes`.

## EPIC 21 — Most rewatched ✅ — wave 9

The ranking ADR 0011 kept the door open for. A "Most rewatched" card on Profile opening a full screen: shows and movies ranked separately by *rewatches* — viewings beyond the first, per element, so a first watch-through scores zero and a long show cannot outrank a film by being long — under an All time / This year toggle, over a fixed trailing-twelve-month trend chart. A rewatch is a play with an earlier play of the same element **at any date**, so a window never re-reads a December first viewing as March's first watch. No schema change: two queries over `episodePlay` alone, joined onto the library in Kotlin, which is also why a removed title leaves the ranking while its history stays on disk. See ADR 0012.

## EPIC 22 — Home-screen widgets ✅ — wave 9

"Watch next" on the home screen, on both platforms that have one: shows in progress, each with its next unseen aired episode and a one-tap tick with Undo. Android is Glance in `:app:androidApp` (a receiver runs in the app process, so it resolves the existing Koin graph like `NewEpisodesWorker` does); iOS is a SwiftUI WidgetKit extension under `app/iosApp/MuvissWidget`, since Compose cannot draw in a widget.

The feature turned on something the roadmap had not noticed: the episode catalog was in-memory and cold each launch, so "next unseen episode" could not be computed offline at all. It is stored now — new `episode` table, schema v9, provider cache with no sync columns and no backfill (**ADR 0015**) — which also makes ADR 0002's offline-first promise true for episodes and fixes E14's claim above. The watch-next join moved out of `ProgressViewModel` into `WatchNextUseCase` behind `ProgressApi.observeWatchNext()`, so the screen and both widgets share one answer.

On iOS the database moved into a `group.com.codingpit.muviss` App Group with a one-time move-on-open (**ADR 0016**): a widget extension is a separate process, and its interactive buttons write. Signing it needs a real Apple team and a registered App Group — manual steps in `docs/RELEASING.md` §11; the Kotlin side falls back to the old Documents path without them.

Colour is one source: `MuvissPalette` (`:core:designsystem`) holds the literals, the M3 schemes are built from it, Glance builds `ColorProviders` from those, and the SwiftUI widget carries the same hexes. Refreshes are pushed from the write itself through a `WidgetRefresher` seam in `:core:common`, plus a reload at local midnight so the "aired by today" boundary moves.


## EPIC 23 — Desktop parity ✅ — wave 9 — issue #38

Desktop was not rotting the way iOS was before #37: CI compiled it on every PR,
every `expect` had a real JVM `actual`, and no feature slice was excluded from
`jvm()`. Four things were wrong anyway, two of them visible to a user.

**Sign-in dead-ended in silence.** `ProfileScreen` is `commonMain` and ungated,
so desktop offered the button, opened the browser, and `muviss://auth-callback`
had nowhere to land — no scheme in `nativeDistributions`, no `oauthCode` passed
to `MuvissApp()`. `CompleteOAuthOnRedirect` never fired and so `SignInFeedback`
never reported: precisely the failure ADR 0014 was written to prevent, on a
platform it did not cover. Fixed with a loopback HTTP server (RFC 8252) behind a
Koin-bound `OAuthRedirectTarget` — **ADR 0017**, which also records why the
custom scheme is not available to desktop and why a missing allow-list entry
fails only *after* the user authorizes.

**The Settings notifications switch did nothing**, and its "coming soon" copy
also understated Android and iOS, where it has worked since EPIC 5 and EPIC 11.
Desktop now has tray notifications and a 12h in-app refresh over the same
`RefreshAndFindNewEpisodesUseCase` both other platforms use, with per-platform
copy that admits desktop only checks while the app is open (#42).

**CI compiled desktop and nothing more** — never linked, packaged or launched,
though a wrong jlink module is a runtime failure rather than a build one. It now
packages and smoke-launches the *packaged* binary on every PR, builds the DMG on
the macOS runner, and `release.yml` gained `workflow_dispatch` plus the
Windows/MSI leg it had been avoiding. `desktop-release` had never run at all:
it triggers on a `v*` tag and this repo has none.

`:app:desktopApp` got its first tests, and the hand-maintained `jvmTest`
allowlist became the task name — 34 modules instead of 14, all passing. That is
half of **#25**; its other half (JS/Wasm tests, and `:app:androidApp`'s own unit
test, which is not a `jvmTest` task) is still open.

Filed rather than fixed: unsigned installers (#39), placeholder icon art (#40),
no menu bar or shortcuts (#41), no refresh while closed (#42), the jlink list
being unverifiable (#43), the MSI never having been installed (#44), no GitHub
Release object (#45), and web as the last target without sign-in (#46).

## EPIC 24 — Durable web persistence ✅ — issue #28

Web was the one platform that forgot everything on a page reload. SQL.js keeps
the database in the worker's memory and EPIC 13 shipped that as a deliberate cut
(ADR 0008), which made triage's whole promise — never asking about the same
title twice — false on the web, and blocked web sign-in (#46) besides: a session
kept in a database that dies on reload signs the user straight back out.

**The fix was not a configuration.** `@cashapp/sqldelight-sqljs-worker` is sixty
lines with `new SQL.Database()` hard-coded and no `export()`, no VFS and no
hook, so the only way through was to ship our own worker — which is legitimate,
because `WebWorkerDriver` speaks nothing but a `postMessage` protocol. Ours
restores an IndexedDB snapshot on open and re-exports the database ~500ms after
the last committed write, with a `flush` on `pagehide`. It is a **local npm
package** rather than a loose file so that webpack still bundles its own
`sql.js` import — the trap ADR 0008 documents, which presents as a worker that
loads with a 200 and then hangs silently.

Two things fell out of it. **Web gained an upgrade path it never had**:
`SchemaEnsuringDriver` used to run `Schema.awaitCreate` unconditionally, correct
only while the database was always empty, and now reads `PRAGMA user_version`
and creates, migrates or leaves alone — so the `.sqm` chain covers web instead
of covering it vacuously. And **multi-tab became a real question**: two tabs are
two workers over one IndexedDB slot, so a Web Lock elects a single writer rather
than letting a stale tab overwrite a live one's work. Chosen against OPFS, whose
`opfs-sahpool` VFS would simply refuse the second tab; ADR 0008's amendment
records the trade and the trigger to revisit.

That amendment also **corrects** the previous one: `{ type: "module" }` never
reaches the browser (webpack emits `{type: void 0}` and a classic chunk), so the
worker is classic and its `importScripts` guard is what installs the handler.

# v3 — Production

Written 2026-09-19 after a repo, docs and CI audit. Roadmap code-complete (EPICs 0-24) is not the same as releasable: nothing has ever been signed, tagged, uploaded or listed, and CI has been refused for billing reasons since 2026-09-05 (last green `main` was `27715d6` on 2026-09-04, so everything after `a54f656` is unverified by CI).

**Decisions (2026-09-19).** All five targets ship (Play, App Store, signed DMG/MSI/DEB, web). The repo stays private until ready, then goes public as a release step. Sync ships as a **paid** feature sold through **RevenueCat**; that makes accounts real and drags in account deletion, Sign in with Apple, a privacy rewrite and a Supabase deploy pipeline (EPIC 32). Only a Play Console account exists today.

**v1 is local-only, published through fastlane from one tag (2026-10-05, ADR 0024).** Overrides the "sync ships" half of the decision above *for v1 only*: every store gets a local-only build first and paid sync (EPIC 32) follows as an update. Sign in with Apple, the in-app purchase product and the sync redirect ports therefore move out of EPIC 35/36 into EPIC 32. A `vX.Y.Z` tag uploads to Play internal and TestFlight and creates the GitHub Release; production promotion is manual per store. The Play account predates November 2023, so no closed-test gate. The Windows MSI ships unsigned until #179. ADR **0024** is this decision's.

**Web is deferred (2026-10-04).** The owner postponed the web launch, overriding the "all five targets ship" decision above for web only. EPIC 37 (#80) waits. What changes: CI's `web-tests` job is switched off (`if: false` in `.github/workflows/ci.yml`, definition kept) instead of running non-blocking and failing. It was never green: #172 (cowatch's JS test bundle cannot resolve `os`/`path`) and #49 (compiler OOM under parallel load), and it spent its full 30-minute timeout on PR #166. What does not change: `build` still compiles JS and Wasm (`compileKotlinJs compileKotlinWasmJs`), because that is what catches `commonMain` code a browser target cannot take (#10), and the web code stays in the repo and keeps building. GitHub Pages deploy was already manual-only. To resume: fix #172, restore the job's `if:`, then pick up #80.

**Web exemptions while web is deferred (2026-11-13).** The owner's decision: web is exempt from the checks that cannot pass, so the default build is green without web tests. One switch does it: `muviss.webTests` in `gradle.properties` (default `false`). While it is false, `build.gradle.kts` disables in every module the JS and Wasm test lifecycle tasks (`jsTest`, `jsBrowserTest`, `wasmJsTest`, `wasmJsBrowserTest`, the `compileTest*` tasks for those targets) and the Compose UI checks for those targets (`checkComposeUiTestConfigurationFor{Js,WasmJs}`, #686). That closes #686 and #687 as the default build sees them. Still compiled and still blocking: the web main compiles, the webpack bundles, the npm lockfile check, and `allMetadataJar`. To resume: set `muviss.webTests=true`, restore the `web-tests` job's `if:` in `ci.yml`, and fix #172 (cowatch's `os`/`path` bundling) and #49 (the compiler OOM) before picking up #80. #25's JS/Wasm half and #172 stay open for that: revisit when web returns.

**Git flow, a weekly release train, and production gets the tested RC (2026-10-07, ADR 0025).** Supersedes ADR 0024's "one tag triggers everything" mechanism. `develop` is the default branch; `main` takes only `release/*` and `hotfix/*` merges. Every push to a release branch is an RC (`vX.Y.Z-rcN` → Play internal + GitHub pre-release); merging it into `main` tags `vX.Y.Z`, promotes **that RC** to production at 20% behind the `production` environment, and a daily job ramps it 50% (day 2) → 100% (day 4) unless halted. A nightly cron on `RELEASE_TRAIN_DAY` (Monday) cuts the next release from `develop` when there is anything new, versioned from conventional commits. Rulesets need one approving review from any reviewer (CodeRabbit on ordinary PRs; the back-merge approver on back-merges), with admin bypass. Owner setup is `scripts/release/owner-setup.sh` (#66). **Every free feature reaches the landing in the PR that ships it** (`landing-guard`, `AGENTS.md`).

**Order of work from 2026-10-07** (one PR at a time, each green before the next; sync, co-watch, web and iOS store work wait): git flow + train (this) → Play-readiness (material3/lifecycle stable, baseline profile, R8 keep rule and dark window theme pulled from EPIC 30) → `release/1.0.0` RC to **internal only**, then deleted → error bugs #183 #159 #177 #165 → EPIC 30 (#73) → EPIC 31 (#74) → StoreShot screenshots for Play and the landing (#76, #168) → re-cut `release/1.0.0` → **production** → EPIC 29 (#72), EPIC 28 (#70, `15.sqm`), EPIC 31b (#164) on the weekly trains. `14.sqm` (schema v15) went to EPIC 30's Discover intro; `15.sqm` (schema v16) to EPIC 28's indexes.

**Schema numbers, as they actually landed** (`AGENTS.md`). The claims made here on 2026-09-19 were overtaken by the order things merged, so this records the outcome rather than the plan: **`9.sqm` (schema v10) is EPIC 39's** — it merged first (#95) and carries `syncCursor`, `syncState` and EPIC 40's `appSettings.syncAutomatically` switch column; `10.sqm` (schema v11) is EPIC 26's (#103); `11.sqm` (schema v12) is EPIC 28's. **EPIC 40 needs no migration of its own** — its column came with EPIC 39's. ADR **0019** is EPIC 32's, **0020** is EPIC 39's, **0021** is EPIC 40's, **0022** is EPIC 41's. EPIC 41 takes **`11.sqm` (schema v12)** — one column on `collectionEntry` plus the co-watch tables. **It collides with EPIC 28 (#70), which claimed `11.sqm` first and has not merged**; the chain must stay contiguous, so whichever of the two merges second renumbers to `12.sqm` and regenerates its fixture. This is the collision the paragraph below describes, caught by rebasing rather than by a tool. **Outcome: EPIC 41 merged first (#134) and kept `11.sqm` (schema v12); EPIC 42 then took `12.sqm` (schema v13); #122's watch-provider cache took `13.sqm` (schema v14), so EPIC 28 takes `14.sqm`.** ADR **0023** is EPIC 42's, **0024** is the local-only fastlane release, **0025** is git flow and the release train.

`verifyMigrations` cannot see a collision between branches: each one is self-consistent and green on its own, and the clash only appears at merge. So claim the number here when the branch opens, and check again before merging: if it was taken in the meantime, renumber (`AGENTS.md`). Check this line, not a plan, before adding a `.sqm`. CI's `sqm-collision` check (#1186) also fails a PR whose number another open PR adds, so the clash shows on the PR (a stacked branch carrying the same migration does not count).

| Wave | Epic | Issue |
|---|---|---|
| 0 | Manual actions only the owner can take (billing, accounts, certs, artwork) | #66 |
| 10 | EPIC 25 CI that gates again — 2026-10-08: Android Lint on every module (#245), app/desktop unit tests and R8 + licensee on every PR (#248); left: iOS tests and release framework (#49, #50), lockfiles, signed-AAB check | #67 |
| 10 | EPIC 26 Crash reporting that reports | #68 |
| 10 | EPIC 27 Network hardening — **merged 2026-09-20** (#96); follow-ups #89-#94 | #69 |
| 10 | EPIC 28 Data-layer performance — **merged 2026-10-07** (#228 one-query Library, #229 indexes `15.sqm`, #232 lazy Detail) | #70 |
| 10 | EPIC 38 Repo hygiene and shared test infrastructure | #71 |
| 11 | EPIC 29 A backup you can restore — **merged 2026-10-07** (#224, #225, #226, #227, #230); iOS device check #240 | #72 |
| 11 | EPIC 30 Error, empty, offline and first-run UX; Android host fixes — **merged 2026-10-07** (#202, #203, #208, #209, #212, #213) | #73 |
| 11 | EPIC 31 Localization (Spanish + app-language selector) — **merged 2026-10-07** (#214-#223, #239); #219 merged 2026-10-08 (#243), iOS widget in #253; left: #217 (sync copy, before sync launches) and #222's desktop loopback messages | #74 |
| 11 | EPIC 31b Accessibility — in progress (#233, #238); Lint with a11y as errors and the search-field / settings-switch labels in #245; left: a spoken TalkBack/VoiceOver pass | #164 |
| 11 | EPIC 32 Sync goes live, paid via RevenueCat — ADR 0019 written 2026-10-10 (subscription, RevenueCat → Edge Function mirror, `sync_until` JWT claim, Android + iOS launch together); needs EPIC 43 first | #75 |
| 11 | EPIC 39 Sync correctness: server sequence cursor, paged pull, null clearing, races. **Prerequisite for EPIC 40** — client and schema **merged 2026-09-20** (#95); #85 stays open for the live-project checks (#88, #100); follow-ups #97-#102 | #85 |
| 11 | EPIC 40 Opt-in automatic sync: build flag `SYNC_BACKGROUND_ENABLED`, per-device switch (default off), background triggers per platform | #86 |
| 11 | EPIC 41 Co-watch: a Shortlist of what two Companions can watch together (**blocked on EPIC 32**; needs ADR 0022, `11.sqm` — collides with EPIC 28, see the claims note) | #118 |
| 11 | EPIC 42 Snooze: postponing a triage decision (ADR 0023, `12.sqm`) | #135 |
| 11 | EPIC 44 Invite links: `https://muvissapp.com/invite#…` opens Watch together with the code prefilled (verified App Links / Universal Links; iOS blocked on TEAM_ID; needs an ADR on the fragment) | #185 |
| 11 | EPIC 45 Remote config via ConfigCat behind `FeatureFlags`, split from #29 (ADR 0026) | #297 |
| 11 | EPIC 46 Bring your own TMDB key: user → remote → built-in, never a silent fallback (ADR 0027; KSafe spike for secure storage) | #298 |
| 11 | EPIC 47 First-run onboarding; notifications become opt-in, Notification Nudge, cold Android prompt removed | #299 |
| — | EPIC 48 Ops Bridge: tool connectors as GitHub Actions (ADR 0028); connector #1 is Sentry → GitHub (#300) | #301 |
| 12 | EPIC 33 Store assets: fastlane metadata as listing source, `StoreShot` screenshots and feature graphic (public-domain films + fictional shows), privacy URL via GitHub Pages at the public flip (ADR 0024) | #76 |
| 12 | EPIC 34 Android to Google Play: fastlane `supply`, tag → internal, dispatch → production; local-only v1 (ADR 0024) | #77 |
| 13 | EPIC 35 iOS to TestFlight and the App Store: fastlane + App Store Connect API key, local-only v1 (ADR 0024) | #78 |
| 13 | EPIC 36 Desktop on a GitHub Release: notarised DMG, **unsigned** MSI for v1 (signing is #179), DEB (ADR 0024) | #79 |
| 13 | EPIC 37 Web to production — **deferred 2026-10-04**, see "Web is deferred" | #80 |
| — | EPIC 49 Lapsed-account data retention: what keeping a lapsed account's server rows costs, and whether to purge (ADR 0019) | #257 |
| — | EPIC 50 Staged releases: a week on internal, a week on open beta, then production automatically; milestone + release issue per version, fixes forward-propagate, `versionCode` from the version (ADR 0030) | #342 |
| — | EPIC 51 What's next?: a Pick Session after a Completion (and from Discover, Progress, Library, Detail) that ends in a Next Pick; Taste Profile; rules over the user's own history behind a ranker seam (ADR 0032) | #396 |
| — | EPIC 53 Feature Request: a Settings row that opens a hosted Tally form in the browser, Typeform behind a Remote Config switch, dark until the owner sets the URL (ADR 0035) | #447 |
| — | EPIC 52 Tick animations: Progress and Detail confirm a tick, a burst on milestones, `tickAnimations` setting (`19.sqm`) | #391 |
| — | People on Detail: cast and key crew on Detail with a full credits list, a Person screen with a Filmography, and IMDb / Wikipedia / TMDB links; network-only TMDB data, no schema change | #988 (pieces #989, #990; follow-ups #993, #994, #995) |
| 14 | Public flip and v1.0.0 launch | #81 |

EPIC 38 sits in wave 10 despite its number: it is parallel, low risk and speeds up the rest.

Filed as follow-ups rather than epics: desktop auto-update (#82, from EPIC 36) and web crash reporting (#83, from EPIC 26) — **fixed 2026-09-29**, web now loads Sentry's browser SDK from Sentry's CDN instead of waiting on `sentry-kotlin-multiplatform`'s web target. From the sync audit: duplicate plays when two devices tick the same episode (#87, filed twice as #97) — **fixed 2026-09-28** (#142, ADR 0013's amendment) — and confirming null clearing and the hosted `max_rows` against the live project (#88, owner-only).

**EPIC 39 and 40 (added 2026-09-20).** The owner reported that data after syncing is "not well done". An audit confirmed it: pull is unpaginated against a 1000-row server cap and its cursor is a max of client clocks, so a large library or an offline edit pushed late is silently never pulled; nulls are dropped from the push, so clearing a rating or note does not reach the server; `clearDirty` can mark an edit made during a push as clean; the snapshot refresh re-dirties and un-deletes rows and overwrites other devices' edits; and a pull can leave more seen than aired episodes, which throws. EPIC 39 fixes those with a server-assigned sequence cursor, paged and chunked transfer, transactional apply and a post-pull reconciliation. EPIC 40 then adds automatic sync that is off by default: a build flag, a per-device user switch, and platform triggers (WorkManager, BGAppRefreshTask, a desktop timer, web visibility events, plus a debounced push after local writes), gated inside `SyncEngine` rather than only in the UI. EPIC 32 keeps the account-switch policy and account deletion; 39 builds the mechanism. Details are in the two issues.

## What the audit found, by epic

- **EPIC 25 (#67).** `:app:androidApp` and `:app:desktopApp` tests run nowhere (a recurrence of #25 for the two non-KMP modules). Android Lint, `licensee`, R8 and every iOS test never run in CI. `kotlin-js-store/` is gitignored so web builds are unpinned. Release signing silently falls back to debug.
- **EPIC 26 (#68).** Android initialises Sentry inside a composable, so background-worker, Koin-startup and pre-first-frame crashes are invisible. No R8 mapping upload, so traces are obfuscated. No opt-out.
- **EPIC 27 (#69).** TMDB 429 and 401 responses parse as empty result pages ("No titles found"). No retry or HTTP cache. The API key is in URLs that leak into user-visible errors and Sentry. Serial season and catalog fetches.
- **EPIC 28 (#70).** The Library opens one Flow per entry and rebuilds all of them on any write: about 10,000 queries on a 100-title refresh. Missing indexes. Detail composes every episode eagerly.
- **EPIC 29 (#72).** Export omits ratings, notes and every custom list, has no version, and cannot be imported (the detector sends it to the Trakt parser). No "delete all data". iOS import is a dead button.
- **EPIC 30 (#73).** Six screens have no error retry. Refresh failures are silent. No offline detail. No onboarding. Notification permission asked cold. Light-only window theme flashes white in dark mode. `WidgetMidnightRefreshWorker` has no R8 keep rule, so the midnight refresh breaks in release builds.
- **EPIC 31 (#74).** Zero localised strings (~112 `Text("` + 84 named-arg literals in commonMain UI, plus English copy in `MetadataError`, `SyncCopy`, widgets and notifications) against a Spanish store listing; no in-app UI-language selector.
- **EPIC 31b (#164).** Accessibility, split from #74: the genre donut announces nothing, colour-only state, 44dp targets.
- **EPIC 32 (#75).** Sync is built but unobtainable (every paywall is `HandRolledPaywall`). Turning it on needs account deletion, Sign in with Apple, a privacy rewrite, safe sign-out (the sync cursor is never reset) and a Supabase deploy pipeline.
- **EPIC 33 (#76).** The Android launcher icon is the Android Studio template. No screenshots, feature graphic or fastlane. No hosted privacy-policy URL, which both stores require.
- **EPIC 34 (#77).** `material3` alpha and `lifecycle` beta ship in production UI. No baseline profile. The release path has never run.

## EPIC 41 — Co-watch (added 2026-09-21)

**Blocked on EPIC 32 (#75).** Not a preference: until sync ships and someone can pay, there are no two entitled users to co-watch. EPIC 39's client and schema (#95) are a hard dependency and have landed — the design assumes the `server_seq` cursor, paged pull and `syncState.ownerAccountId`.

Two accounts link by mutual consent and each publishes a **Watch Pool** — `NotStarted` entries by default, or a nominated `MediaList` — addressed to the other. Each device computes a **Shortlist** locally: a pure ranking function over data already in `collectionEntry` (both pinned → in both pools and neither started → in both pools → shorter runtime first). No scoring model; this app has no analytics to tune one, and adding them would itself reverse a stated principle (#29).

The whole design falls out of four invariants, stated in **ADR 0022**: a Companion's data is **rendered, never applied** (nothing another user publishes writes your `WatchProgress`); **no co-owned state** (pins are per-person, so last-write-wins is never asked a question it cannot answer); **purpose-limited** (only the Pool crosses the wire, so unlinking means something); and **flat RLS policies only** (`auth.uid()` comparisons, no subquery, no `security definer` RPC — RLS is the only boundary and the anon key ships in the binary).

Consequences worth knowing before touching it. Pool rows are **addressed** (`using (auth.uid() = user_id or auth.uid() = recipient_id) with check (auth.uid() = user_id)`) rather than shared, so N companions means N copies — chosen over a link-table subquery whose failure mode is a silent cross-user read. The invite code **carries the inviter's `user_id`** plus a nonce, because RLS cannot express "readable if you know the secret" without an RPC this project has never had. Companion data gets its own **`CompanionBackend`** seam beside `SyncBackend`; `SyncChangeSet` keeps meaning *the user's own change-log* and `SyncChangeSetShapeTest` should keep failing if anyone adds to it. A new `collectionEntry.revisitWillingness` column (**Revisit Willingness**, stored intent — deliberately not called a rewatch flag, since `Rewatch` is derived and never stored) is what makes already-seen titles reachable at all: a `WATCHED`/`FINISHED` title can never re-enter `WatchNextUseCase`, which filters `WATCHING`.

**The Shortlist is not WatchNext.** `CLAUDE.md`'s "one implementation" rule still holds for *what do I watch next* — that question is about `WATCHING`. The Shortlist asks *what should two people start*, over `NOT_STARTED` and `WATCHED`, the two sets WatchNext excludes. Do not fold them together.

Linking and unlinking live in Profile beside the sync row; the Shortlist is a section in Progress. No sixth bottom-bar tab, following Triage. Android, iOS and Desktop only — **web has no OAuth sign-in at all** (#46), an inherited gap rather than a new one. Both sides must be entitled; `EntitlementGate` inside `SyncEngine` stays the only check.

Explicitly out of scope, each with an issue: web (#119, blocked on #46), group (N > 2) UI (#120), any push channel to freshen a Companion's Pool (#121 — only their device can publish, so staleness is labelled rather than solved), watch-provider signals in ranking (#122 — `WatchProviders` is fetched live and never persisted), and cross-ticking "we watched this together" (#123, excluded by the first invariant).

**`docs/PRIVACY.md`, `docs/store/DATA_SAFETY.md` and `docs/store/LISTING.md` all become false** and are deliberately *not* amended yet — the feature does not exist, and amending them now would make them false in the other direction. They are amended in the same change that ships it, alongside the rewrite EPIC 32 already owes. The listing currently promises *"No social features — no feeds, no friends, no comments"* in words a store reviewer could quote back.

## EPIC 42 — Snooze: postponing a triage decision — wave 11 — issue #135

**ADR 0023**; `12.sqm` (schema v13). Started as "give a film a fourth action, *don't decide now*" and became something else once `CONTEXT.md` was read: a `TriageDecision` is a log of what the user **decided**, and exists so triage never asks twice. Declining to decide is not a fifth verdict — it is the absence of one.

So **Snooze** is its own concept: a `triageSnooze` table with a due date and a card snapshot, synced, soft-deleted. Reached from a button on the card (all six targets), with long press and `S` as accelerators. A settings PickerRow chooses how long it waits (1 week default / 1 month / 3 months / ask each time) and a second chooses where due titles re-enter the deck (mixed in by default, capped at two per batch — first or last on request). Undo, a "Snoozed" screen and a Detail banner are all there, because ADR 0010 already refused to leave that gap for skips.

Making it a fifth `TriageVerdict` would have been actively dangerous, not merely untidy: `fromStored` returns null for an unknown verdict, so the row vanishes from every read while `selectDecidedIds` still counts it — an older build or peer device would exclude the title from its deck forever with nothing able to show or undo it. See ADR 0023.

**Not done, deliberately**: a freely chosen date under "ask each time" (Material3's `DatePicker` is unverified on `js`/`wasmJs` and there is no `kotlinx-datetime`) — #137. Snoozes are absent from the data export — noted on EPIC 29 (#72). The deck header now carries three text actions and its title wraps on a phone — #138.

**Not verified by any test**: the live Supabase `triage_snooze` table and its RLS (same gap as #88/#129), and the gesture on a real touch device — `runComposeUiTest` renders the desktop path.

## EPIC 43 — A Supabase dev/staging project, separate from production — wave 0 — issue #151

There is exactly one linked Supabase project (`sodjedenvnvsuktbxevt`, "Muviss app"), and it is both production and the only place any live-project verification work can run: #88 (null-clearing, hosted `max_rows`), #100 (EPIC 39's server migration + pgTAP suite), #129 (co-watch RLS — including creating throwaway multi-account test data), and EPIC 42's own noted gap (`triage_snooze`'s RLS, same category). Every one of those either applies a real migration (`supabase db push`) or creates test rows against the project real users' data lives in.

Stand up a second free-tier project dedicated to dev/verification; decide and document the dev/prod switching workflow for the CLI (hard to get backwards by construction, not just convention); point `scripts/sync/verify-*.sh` at it by default with an explicit opt-in flag required to target prod; define a promotion workflow (verify on dev, then a deliberate, separate step applies to prod); evaluate Supabase's paid database-branching feature as an alternative. Once CI's billing outage (#66) is resolved, wire CI to run migration/RLS checks against the dev project automatically.

Top priority alongside #66 — every RLS/migration verification task in the backlog is unsafe to fully automate without this existing first. Done means a second project exists, is documented in `docs/SYNC.md` alongside the existing verification log, and at least one of #88/#100/#129 has been re-run against it end-to-end before anything is promoted to prod.

## EPICs 45–48 — remote config, BYOK, onboarding, Ops Bridge (added 2026-10-10)

From one grilling session. The details, testing and parity sections are in each issue.

- **EPIC 45 (#297) — Remote config.** ConfigCat behind the existing `FeatureFlags` seam, compiled defaults offline, no user object (ADR 0026). Split from #29, which now covers analytics only. First keys: `byokEnabled` and `tmdbFallbackReadToken`, so our TMDB credential can be rotated without a release.
- **EPIC 46 (#298) — Own TMDB Key.** Not a rate-limit fix (TMDB limits per IP, and each device calls from its own); it is insurance against our key being revoked, and user control. Precedence user → remote → built-in, skipping only absent levels; a rejected user key is reported, never silently replaced (ADR 0027). Storage is KSafe on all six targets: Android Keystore, iOS Keychain, and on desktop the OS credential store (DPAPI / Keychain / Secret Service) with a software-key fallback where none is reachable; the browser has no OS store, so on web the key is encrypted with key material the browser holds. Threat model: those last two stop casual copying (a synced folder, a backup, a screenshot of a file), not someone who can already read the user's profile; accepted because a TMDB key is free, read-only and revocable at themoviedb.org, and web is deferred. A packaged desktop build needs KSafe's JDK modules for OS custody — check it on the DMG/MSI/DEB. Never synced or exported. Remote parts depend on EPIC 45.
- **EPIC 47 (#299) — Onboarding.** Skippable from page 1, first run only (the migration marks upgraded installs done), notifications **off** for fresh installs only, `MainActivity`'s cold prompt deleted, a one-time Notification Nudge on the first saved TV show, "Show introduction again" in Settings. Takes the next free `.sqm`. The TMDB-key page arrives with EPIC 46.
- **EPIC 48 (#301) — Ops Bridge.** Source → item → sink connectors as scheduled GitHub Actions (ADR 0028), never called "sync". Connector #1, Sentry crash → GitHub issue with close-resolves, is the standalone task #300; a hosted service and n8n/Zapier are recorded as future options.

Found on the way: a paid tier makes Muviss a commercial TMDB user whoever's key is used, so EPIC 32 (#75) also needs a TMDB commercial licence (#302).

## EPIC 51 — What's next? — issue #396

Added 2026-10-17 from a grilling session. **ADR 0032**; vocabulary in `CONTEXT.md` (Completion, Pick Session, Next Pick, Taste Profile). Free, so the landing and the Play listing change in the PR that ships it.

**What.** After a **Completion** (movie Watched; show Finished or caught up) the app offers "What's next?": a short adaptive Pick Session that ends in a **Next Pick** with a reason. Also reachable from Discover, Progress (prominent when WatchNext is empty, a quiet entry above the rows otherwise, #599), Library, Detail of a completed title, a desktop shortcut and the widget's empty state.

**Entry-point follow-ups.** #599 (Progress entry with titles) and #600 (Detail reads one title's status through its membership, not the whole library; `CollectionMembership.status`) are in the entry-point PR, stacked on #603. Open: #601 goldens for the entry points, #602 device and desktop runs (unverified until then), and #659 the duplicated outlined button (Progress keeps a private copy until it moves to `:core:designsystem`).

**Migration claim (#853, closes #820 too).** `30.sqm` (schema v31, fixture `31.db`): `appSettings.nextPickResultMode` becomes nullable, NULL = never chose, resolved on read by `AppSettingsNextPickPreferences`; the table is rebuilt because SQLite cannot drop NOT NULL. Claimed on this branch when develop's chain ended at `29.sqm`. Any other branch that claims `30.sqm` renumbers.

**Migrations.** `22.sqm` (schema v23, fixture `23.db`), #400: `appSettings.completionPromptShownAtEpochMs`, per device, the once-a-day mark (#553). It was claimed 2026-10-29 as `22.sqm` because #394 had taken `21.sqm` on develop. The claims made in that stack all landed in the order claimed: `23.sqm` #403 (#543), `24.sqm` #588 Taste Profile, `25.sqm` #563 review prompt, then `26.sqm` #642 (#744), `27.sqm` #722 (#754), `28.sqm` #724 (#760) and `29.sqm` #767 (#795). Nothing in `22.sqm`..`29.sqm` is still a claim in flight.

**Follow-ups filed 2026-10-29 (EPIC 51 review of the draft stack):** #656 the once-a-day What's next? rule and snooze dates use UTC days; the repo has no time zone seam yet (the snooze half of #551 is done in #543). #657 the Pick Session does not read Settings' session length and result mode (placeholder `NextPickSettings` still bound to defaults). #552 (session length default) is settled by #403 moving the enum to `SessionLength` with `DEFAULT = STANDARD`. #557 (result-format copy) stays open until Top Picks and Deck ship (#401) and the Deck handoff exists.

**Decisions.**
- Rules + TMDB + local history; no model in v1. A ranker seam keeps an AI option open (`docs/research/next-pick-ai.md`, spike #404).
- Questions: source (my list / something new / either), format + time, mood to genre sets, anchor, era + services, company, commitment, rewatch OK. All skippable; Quick (up to 2) / Standard (up to 4) / No questions in Settings; a filled Taste Profile shortens it.
- Anchored Standard with services known (owner, #928, 2026-12-04): mood gives way to the services question. The session asks ANCHOR, SOURCE, FORMAT and ERA_AND_SERVICES; Standard stays four questions and the services question is not dropped. Implemented by `PickSession`'s services order (KDoc there), pinned in `PickSessionTest`. A session with no services known still asks mood.
- Result modes: **One Pick** (default, with "another"), **Top Picks** (3-5), **Deck** (Triage through a session-seeded `DeckSource`). Pluggable so other formats can be tried; the default can come from Remote Config. Not called "Shortlist", which is co-watch's.
- Actions reuse existing writes: Add = CollectionEntry, Not for me = TriageDecision Skip, Not now = Snooze. No pick log. Session answers are not stored.
- **Completion is a user tick only** — never import, sync pull, restore or bulk mark. At most one prompt a day, Settings switch.
- **Taste Profile** is explicit, synced and exported: liked genres, formats, services, languages, usual company. Dislikes are **Muted Genres** (ADR 0031), not a second list.
- **Muted Genres apply**; an explicit in-session choice beats a standing mute.
- Offline: backlog only, and the screen says so. No implicit learning in v1.
- **Day basis (#656).** The once-a-day rule and Snooze due days count the person's **local** day (`localTodayEpochDay`, `:core:common`). Aired comparisons still count UTC days and move together in #675, because the stored aired count and the `seen <= aired` invariant depend on them. A Snooze due day written before #656 is at most one day off, once.

**Sub-issues.** #397 Completion detection · #398 Pick Session domain · #399 pick engine · #400 UI, completion sheet, entry points · #401 result presentations · #402 Taste Profile · #403 Settings · #404 AI ranker spike · #405 follow-up: learn from outcomes · #406 follow-up: Taste Profile feeds For you and Triage. Raised by the #404 research (`docs/research/next-pick-ai.md`, rules stay for v1): #594 measure the on-device Gemma option (the remainder of #404), #595 make `PickRanker` suspend and enforce its output in `PickEngine`.

**Order.** #397 and #398 first and in parallel; #399 needs #398; #402 can start with #398 (claim its `.sqm` number when the branch opens); #400, #401 and #403 after #399.

**Taste Profile (#402), `24.sqm` (schema v25, fixture `25.db`).** A synced `tasteProfile` table, one row per liked item keyed `KIND:value` with soft deletes, so two devices adding different items both keep them. Synced (`SyncChangeSet.tasteProfileItems`, `taste_profile` in Supabase `20261027000000`) and exported as a defaulted `tasteProfile` field that does not bump the format version, so older builds still read the file. Settings > Your taste is the editor. A genre is liked or muted, never both (`TasteRules`). The onboarding page is built (#583: the Taste page of the introduction, after Muted genres, formats/services/languages only, formats, services and company, writing through `TasteProfileApi`; genres stay in Settings; the fixed lists moved to `TasteChoices` in `:feature:settings:api`). Scoped out: the engine's rules (#584), a regional services catalogue (#585), pgTAP (#586) and the goldens and device walk (#587).

**#548 (candidate sources, closes #399's budget).** `RECOMMENDED` and `SIMILAR` are gathered for the anchor title only: `AnchorCandidates`, two page-1 requests, none for "something different", a format other than the anchor's, offline or "my list". A failed TMDB call is no candidates from that source, not a failed session. The anchor comes from the Completion sheet through `NextPickRoute(anchor)`. ANCHOR is asked **first** when a Completion opened the session, so a Quick session reaches it. "Another" is served from one gather. The request budget is pinned by `NextPickRequestBudgetTest`. Follow-ups, each with its own issue: #661 seed from `ForYouSeeding` when there is no anchor · #662 send the Muted Genres to `/discover` (`excludedGenreIds`) · #663 the streaming-services question and `onlyMyServices` · #664 entry points other than the Completion sheet pass no anchor. The anchor's genre overlap waits on #547 (the library stores genre names, not ids).

## EPIC 52 — Tick animations — issue #391

**`19.sqm`.** A tick on the Progress tab played a button pop and a snackbar, then the row snapped to the next episode, so it was easy to miss. Now the row confirms it (a sweep with "S1E3 seen", the episode line slides, the bar fills, a caught-up row fades out), a Milestone (a season finished, or nothing aired left unseen) adds a hand-drawn burst over the list, and Detail gets a lighter version (row wash, count and bar animate, the season checkbox pulses once, a burst only when a single tick catches the show up — bulk marks never burst).

Controlled by Settings > Appearance > "Animate episode ticks" (`appSettings.tickAnimations`, default on, per device, not synced). It narrows `animationsEnabled` the way `triageDeckAnimations` does: `FeatureFlags.tickAnimationsActive` is the AND, and the haptic is never gated. The milestone also changes the snackbar copy, so with motion off it is still said. Both pre-existing tick pops used to ignore the master switch; they honour it now. Outcome is decided in `ProgressViewModel.tick` (Progress, after the list settles) and `DetailViewModel.toggleEpisodeSeen` (Detail, at the tap).

**Widgets (#393).** The home-screen widgets confirm a tick in text: the row's Undo state names the episode it marked ("Marked S1 · E3 ✓", `widget_marked_episode` / `xcstrings` `Marked %@ ✓`). It is deliberately not gated by `tickAnimationsActive`: it is copy, not motion, and Glance has no animation to gate. The line lasts as long as Undo does: until the next refresh, which on Android includes the midnight one (`WidgetMidnightRefresh` goes through `AppWidgets.refresh()`, which clears the marker). On iOS the midnight timeline rebuild only re-reads the marker, so the confirmation stays until the app's next write refreshes the widgets (`IosWidgetRefresher`); the cross-process clear is unverified on a device (#414). Device verification: #653. Scoped out (haptic, a timed revert, a row tint): #654.

**Not done, deliberately:** the OS reduce-motion setting (#394), syncing display preferences (#392 — `appSettings` is in neither sync nor export).

**Not verified by any test:** the haptic, and how the sweep and burst feel on a device. Tests assert presence and absence under a hand-driven clock (`ProgressTickFeedbackTest`), not the look.

---

## EPIC 35 — iOS to TestFlight and the App Store — issue #78 (status 2026-10-17)

- **Status.** The repo side is merged: #426 (privacy manifests, version stamping, App Store metadata), #427 (the Fastfile lanes and the release-rc iOS job), #432 (ADR 0033's train, #411), and #433 (the owner runbook and `apple-setup.sh --verify`). Nothing has run against a live Apple account: as of 2026-10-20 the Individual enrolment is not recorded (no `APPLE_TEAM_ID` variable on the repository), so step 1 below is still open. Every Apple-facing step is unverified until the first live run (RELEASING.md section 9.6).
- **Ordered next steps for the owner** (each step, with its exact clicks and where its value goes, is RELEASING.md section 9.2):
  1. Enrol in the Apple Developer Program as an **Individual** (ID check, 24 to 48 hours, 99 USD a year). Copy the Team ID; the wizard stores it as `APPLE_TEAM_ID`.
  2. Register the App Group `group.com.codingpit.muviss` and both App IDs (`com.codingpit.muviss`, `com.codingpit.muviss.MuvissWidget`), App Groups only: no Sign in with Apple in v1.
  3. Set `TEAM_ID` in `app/iosApp/Configuration/Config.xcconfig` on your Mac (never commit it), run a signed build on your own iPhone, and do the airplane-mode widget test.
  4. Create the App Store Connect app record: name Muviss, bundle `com.codingpit.muviss`, SKU `muviss`, English (U.S.), Full Access.
  5. Create an App Store Connect API key with the **Admin** role; the wizard stores `APP_STORE_CONNECT_KEY_ID`, `APP_STORE_CONNECT_ISSUER_ID` and `APP_STORE_CONNECT_KEY_P8`.
  6. Store the Sentry secrets `SENTRY_AUTH_TOKEN`, `SENTRY_ORG`, `SENTRY_PROJECT`.
  7. Create the TestFlight internal and external groups and the external public link; store `TESTFLIGHT_EXTERNAL_GROUPS` (required) and `TESTFLIGHT_GROUPS` (optional) as variables. Fill in the Beta App Review information.
  8. Answer App Privacy (Crash Data, not linked, no tracking), the age rating (expect 4+), price (free), the EU DSA trader declaration, and export compliance (already declared `NO` in both Info.plists).
  9. Fill the three review-contact placeholders still open (first name, last name, phone number; the email is support@muvissapp.com) (see the decision below) and confirm the support URL (#423).
  10. Run `scripts/release/apple-setup.sh --verify`; it lists every name CI reads and, with the key, reads the app record. It uploads nothing.
  11. Cut the first release candidate. Expect the iOS job to build and upload to TestFlight internal; then the Sunday beta step; then the first-live-run checklist (RELEASING.md 9.6, #429), with each answer on the release issue.
  12. Work through the device checklist (RELEASING.md 9.8): #240, #186/#415, #324, #322, #388, #114, #92, #23, #414, #417, the Sentry symbolicated test crash, and the Device Backup restore once #409 lands.
- **Owner decisions** (the agent cannot make these): the DSA trader answer (a legal statement about your own status); whether the remaining review-contact details (name, phone) live in git (the repo is public) or in App Store Connect's own box (a small code change); the support URL until #423 lands; the store name if `Muviss` is taken; and whether to accept the Admin-key requirement given the cloud-signing 403 reports.
- **Tracked follow-ups, all open:** #412 (parity leftovers from the 2026-10-17 audit); #414 to #417 (widget, iPad share sheet, `keyWindow`, background refresh, verify on device); #422 (shared Sentry release string, now split); #423 (support page); #424 (privacy manifests against Xcode's report); #425 (device-class screenshots); #428 (dSYM line tables); #429 (ADR 0033's Apple assumptions on the first live run); #430 (Play's Sunday complete closes the release issue while iOS ramps); #431 (iosTest coverage for the iOS namespace). Device verification from earlier epics: #23, #186, #240, #322, #324, #388, #114, #92. Deferred by design: #33 (ASWebAuthenticationSession), #34 (icon dark and tinted slots), #35 (arm64-only).
- **Related epics, for the record:** #409 Device Backup has its own entry on its branch (`feat/device-backup`), and its restore test is in the device checklist. #410 In-app review is post-v1 and not started.

## iOS joins the staged train — issue #411 (added 2026-10-17)

- **#411 — iOS on the staged train.** iOS walks the same three weeks as Play (TestFlight internal, then external public-link beta, then App Store with a seven-day phased release), with each platform's stage and gates recorded separately. Decision and Apple's rules, with their open assumptions: ADR 0033.
  - Status: the per-platform stage marker (`release_stages.rb`, old Play-only markers still parse), the iOS decider (`ios_train.rb`), the App Store Connect client (`app_store_connect.rb`), the runner (`ios_promote.rb`), the Sunday step in `release-promote.yml`, `app-store-phased-ramp.yml`, `app-store-brake.yml`, and the per-platform Sentry namespace (#422) all live in PR #432. Unverified against a live account. The train's behaviour, its holds and the first-live-run checklist are RELEASING.md section 9.4 and 9.6; the owner runbook is section 9.2.

## Sequencing

Wave 0 first (nothing else runs without CI; EPIC 43 belongs here too — every live-project verification task depends on it existing before it can run safely). Wave 10 in parallel; start EPIC 32's ADR at the same time because it is the long pole. Wave 11 after the wave-10 network and migration work lands (EPIC 30 needs EPIC 27's `MetadataError`; EPIC 30 and EPIC 26 share a migration). Waves 12-13 need Wave 0 accounts and certificates. Wave 14 is the public flip.

Every epic's issue carries its own Testing section by layer and a platform-parity section (`muviss-test-and-platform-bar`): unit, migration, repository or integration, sync, UI (light and dark), performance by operation count, and an explicit note per target.

## The 2026-09-20 merge of the open-PR board

Nine PRs had been open since 2026-09-05 — the whole backlog of #55-#60 plus the
roadmap and the two epics — because **every check on every one of them was red
for the same reason**: Actions refuses to start a job while account billing is
failing (#66). None of those reds was a test failure.

All nine merged that day, reviewed by reading rather than by CI, with local
runs standing in where they could. What that did and did not buy:

- Merged: #56 (agent worktrees gitignored, #48), #57 (shared `MuvissWidget`
  scheme, #36), #84 (this roadmap), #58 (`verifyJlinkModules`, #43), #59
  (desktop menu bar, #41), #60 (the non-persisting tab says so, #53), #55
  (a tag produces a real GitHub Release, #45), #95 (EPIC 39) and #96 (EPIC 27).
- Three defects were found by review and fixed on their branches before merge:
  six unused imports in `MuvissApp.kt` that `spotlessCheck` would have failed
  on; a `PersistenceStatus` Koin binding declared in a module that never loads
  on Android, iOS or desktop, which would have crashed the first frame on three
  targets; and a `BoundedRefreshTest` fake that stopped compiling once EPIC 39
  split `refreshSnapshot` out of `upsertSnapshot`.
- The last of those is the shape of the risk this whole exercise carries: it
  was invisible in either PR alone and only appeared when the two were rebased
  together. `./gradlew jvmTest` on the final tree passed 2449 tests across 28
  modules, which is the `build` lane's test step and nothing more.
- **Still unverified on `main`:** Android Lint, R8, the packaged desktop app,
  every iOS target, both web targets at runtime, and anything against the live
  Supabase project. The first real signal arrives when #66 is done.

## Cross-cutting / backlog

- **Remote switches for sync and co-watch** (#1158, part of EPIC 32 #75): `syncEnabled` / `coWatchEnabled`; ships in the same release as the entitlement gate (#283, #288, #1112).
- **RevenueCat webhook round trip** (#1159, part of EPIC 32 #75): configure the webhook and prove purchase → row → sync with a sandbox purchase.
- **Second AI reviewer beside CodeRabbit** (#1031). Any one approving review satisfies the ruleset. For ordinary PRs, CodeRabbit is the only approver in use, and its free budget is about one review an hour per developer. The second App already approves back-merges to `develop` (`back-merge-auto.yml`). The queue log shows rate limits are 9 of about 170 stops against 94 changes-requested rounds, so the issue weighs two roles apart: a draft pre-pass (trial Gemini Code Assist, then Sourcery) and a backup approver for ordinary PRs (no free hosted tool verified to approve; Qodo's open-source program and self-hosted PR-Agent to check). One trial issue per tool: Gemini #1033, Sourcery #1034, Qodo #1035, self-hosted PR-Agent #1036, Greptile #1037. Not trialled.

- **Security scanners against what already runs** (#1038). A gap analysis, not a request to add a tool: Aikido's free plan, OpenSSF Scorecard and OSV-Scanner to check against CodeQL, Dependabot, dependency review and secret scanning; Veracode, Mend AppSec and Wiz discarded as not free. Not run.

- **Triage undo keeps a library entry the person added while the deck was open** (#767, `docs/adr/0010-triage-decision-log.md`). Landed as `29.sqm` (fixture `30.db`), which takes a v29 database to v30, in #795 after `28.sqm` (#724's Discover cache, merged first). `triageDecision.createdEntry` records whether the verdict created the entry; undo removes the entry and ticks only then. The protection applies to verdicts recorded after the migration. Legacy verdicts default to `createdEntry = 1`, so undo can still remove an entry the person added before one of them saved it; there is no record to reconstruct that rare case from. Synced as `created_entry` (`supabase/migrations/20261113000000_triage_created_entry.sql`) and carried by backups with a default. Follow-ups: #790 (ticks the verdict wrote), #791 (claim read before the fetch), #792 (undo while a verdict is in flight).

- **Triage undo takes back exactly what its verdict wrote** (#902, #790, #791, #792, `docs/adr/0010-triage-decision-log.md`). Schema claim: `32.sqm` (fixture `33.db`), which takes a v32 database to v33 (renumbered from `30.sqm` when #853 and #785 took 30 and 31 on develop). Adds `triageDecision.entryAddedAtEpochMs` (the added-at stamp of the entry the verdict created; undo removes the entry only while it still matches) and `tickedEpisodeIds` (the viewing ids the verdict wrote, `episodeId@watchedAtEpochMs`; undo removes only those viewings through `ProgressApi.removePlay`, so a later rewatch survives and the episode stays seen while one remains). Both sync (`entry_added_at_epoch_ms`, `ticked_episode_ids`, `supabase/migrations/20261117000000_triage_undo_stamp.sql`) and are carried by backups with defaults. A re-add of a removed title now takes a new `addedAtEpochMs`, which is what makes the stamp mean "this add". Undo and a verdict's apply serialise per title, with the network fetch outside the lock. Test-only follow-ups to #795 and #769 are #904 and #889. Residual tick gaps (the ticked set is inferred from the pre-verdict state; near-duplicate play merge on sync can tombstone a verdict's viewing first): #919.

- **Sentry MUVISS-4 (`InvisibleActionTrampolineActivity`, "List adapter activity trampoline invoked without specifying target intent") has no trigger in the current home-screen widget** — #630 (no fix PR: Glance 1.1.1 and 1.2.0 both throw the same guard, and the non-lazy `MuvissWidget` never builds that intent). Root cause and the release it came from are open in #635; the device and Sentry check is #636.
### 2026-12-22

Open issues filed on 2026-12-22 that are not yet in a section above, grouped by area. Each is a tracked gap, not a plan: `bug` issues are defects in shipped behaviour, `follow-up` issues finish an earlier change.

#### Sync and accounts

- **First sign-in can erase ratings and notes already in the account** (#1677, bug).
- **Replace with this account keeps the previous account's companions** (#1679, bug).
- **Muting a show's notifications can overwrite another device's edits or revive a removed title** (#1678, bug).
- **An edit from a device with a slower clock is silently discarded** (#1681, bug).
- **Editing the same row during a push does not trigger another sync** (#1682, bug).
- **A rewatch logged within 5 minutes of the first tick is deleted after sync** (#1680, bug). The fix is in draft #1709.
- **A For you fetch in flight can write the old account's copy back after Replace** (#1774, bug).
- **Replace keeps the Triage cursor and For you cache; manual Sync now skips the pending recheck** (#1707, follow-up).
- **Two edge cases after #1686: a deleted-session retry and a clock offset after a clock change** (#1687, follow-up).
- **Three coverage gaps around the newer sync tables** (#1698, follow-up).
- **Gaps left after #1740, #1743 and #1744 in sync and co-watch** (#1752, follow-up).
- **An interrupted push can still leave an extra viewing in three cases** (#1800, bug).
- **An older unsynced viewing lets the merge delete today's original viewing** (#1801, bug). Applies once draft #1709 merges.

#### Co-watch

- **One row addressed to a deleted account blocks co-watch with everyone** (#1741, bug).
- **A Companion known to be deleted is still shown as active** (#1775, bug).
- **Smaller cowatch and web gaps left after #1739 and #1740** (#1742, follow-up).
- **The co-watch cycle does not run after an account choice or a full resync** (#1802, follow-up). Applies once draft #1506 merges.

#### Import

- **A CSV with a byte-order mark is rejected or loses every row** (#1671, bug).
- **Rating 0 aborts the apply halfway, and a blank watched cell marks a movie watched** (#1670, bug).
- **TV Time movies import as watched even when only rated** (#1780, follow-up; needs owner input).
- **Two decisions left after #1699 and #1701** (#1702, follow-up).

#### Library, progress and refresh

- **A refused Rewatch still adds the title to the library** (#1776, bug).
- **A Rewatch of an unaired episode is accepted when the stored catalog lacks it** (#1805, bug). Applies once draft #1743 merges.
- **Library pull-to-refresh says nothing when offline** (#1675, bug).
- **Pull-to-refresh never retries a show whose episode catalog failed to load** (#1672, bug).
- **A 404 on one season makes the whole show look removed** (#1781, bug).

#### Discover and search

- **Discover can stay empty after typing or picking a genre during its first load** (#1673, bug).
- **A failed next page replaces the loaded search or genre results with an error page** (#1674, bug).
- **A first offline launch shows the error screen, not the bundled Lineup the spec promises** (#1777, bug).
- **ShelfScreen duplicates the paged poster grid in SearchScreen** (#1778, follow-up).

#### Triage

- **A failure for an undone verdict shows a retry that records it again** (#1676, bug).

#### Localization

- **Background refresh can fetch TMDB in the default language before the stored language applies** (#1762, bug).
- **JustWatch attribution is English in the Spanish UI** (#1658, bug).

#### Data export and Delete all data

- **Temporary export file survives Delete all data on iOS; narrow write/clear race on Android** (#1693, bug).
- **Delete all data reports success when a retained export file could not be deleted** (#1769, bug).
- **IosExportedFiles treats a failed listing of the temporary directory as no legacy exports** (#1770).

#### Widgets and iOS

- **Every iOS widget row sets widgetURL, so tapping a row can open the wrong title** (#1661, bug).
- **The running iOS app does not show a tick made from the widget** (#1660, bug).
- **Widget row limits are too high, so rows clip on medium iOS and probably Android** (#1718, bug).
- **Leftovers from the widget and Triage accessibility fixes** (#1719, follow-up).
- **A declined iOS sign-in is silent on the Safari fallback** (#1771, bug).

#### Desktop

- **Desktop closed-app episode check: remaining gaps (Windows, notification name, opt-in, uninstall)** (#1779, follow-up).
- **People with their own TMDB key get no episode check while Muviss is closed** (#1803, follow-up). Applies to draft #1761.
- **The OS key store is probed on every desktop launch** (#1804, follow-up).

#### Privacy and crash reporting

- **Crash reports may include HTTP data that PRIVACY.md says they do not** (#1668, bug).
- **Web crash reporting sends session envelopes that the consent switch does not cover** (#1692, bug).
- **Web crash breadcrumbs drop the contents of Map, Set and Promise console arguments** (#1794, bug).

#### Docs

- **PRIVACY.md, AGENTS.md, CLAUDE.md, CONTEXT.md, SYNC.md, EPICS.md and README state things the code does not do** (#1669, bug). Draft #1683 addresses it.

#### Accessibility

- **Triage card cannot open the title detail without a pointer** (#1657, bug).
- **Snooze date picker shows the selected day by colour only** (#1659, bug).
- **Widget Seen and Undo pills are below the minimum touch target** (#1662, bug).

#### Release tooling

- **A failed latest-RC read can record a merged release with an empty rc_tag** (#1787, follow-up).
- **Drop the unused build_id and the real 3 s retry sleep in the release tests** (#1773, follow-up).
- **merged_on_main? reports a failed GitHub read as not merged** (#1772, bug).
- **Release approval: verify_sync needs a git identity that release-pr-approve.yml does not set** (#1753).
- **A sync PR merged by squash can lose the ancestry the sync is meant to establish** (#1750).
- **The release-to-main judge reuses a sync review that was issued for a different head or base** (#1749).
- **Nightly sync: closing an unapproved sync PR can release the Sunday hold without a resolution** (#1748).
- **The Sunday union's merge_commit raises on unrelated histories instead of returning a reason** (#1735).
- **Sync merge: a merge driver can bypass the path allowlist; verify_sync does not authenticate the producer** (#1726).
- **update-verification.sh exits 1 on macOS in write mode** (#1717, bug).
- **Conflict paths in the marker commit message are not encoded** (#1697).
- **A genuinely empty cherry-pick with an unrelated untracked file is reported as refused** (#1696).
- **An ADR union that equals the target leaves nothing to commit and ends the run without an owner issue** (#1695).
- **Forward conflict classification reads the post-pick attributes, not the merge-time ones** (#1694).
- **A conflicting forward from main or a release branch still opens as an empty, mergeable PR** (#1807, bug).

#### Build, CI and tests

- **sentryCocoa pin is behind the version sentry-kotlin-multiplatform 0.30.0 is built against** (#1756, bug).
- **Warnings-as-errors and web bundle licence check gaps left after #1714 and #1728** (#1738, follow-up).
- **StoreShotTest hangs with -Pstoreshot; other snackbar tests may share the #1689 flake; badge sampler reads high** (#1736, follow-up).
- **ListsSnackbarTest large-font undo snackbar case fails on Linux CI** (#1689, bug).
- **Four script tests are never run** (#1667, bug).
- **Build and desktop checks are skipped, not failed, when the lane filter job fails** (#1666, bug).
- **Lane filter misses detekt-rules/ and kotlin-js-store/** (#1664, bug).
- **Website build does not type-check translations** (#1665, bug).
- **No job runs verifyComposeStringEscapes** (#1663, bug).
- **The licenses-filtered golden shows 24 results while the list has 29** (#1806, bug).

### 2026-11-16
- **Back-merge PRs never got an approval** — #890: `back-merge-auto.yml` approves an untouched `back-merge/vX.Y.Z` PR as a second App (its key fenced in a `develop`-only environment) and merges it with a merge commit as the release App; the nightly train run flags one open for more than a day (ADR 0030, amendment of 2026-11-16). First live run is the 1.5.0 back-merge.
- **The tag job warned that a deleted release branch moved after its RC** — #891: `scripts/release/rc-is-branch-head.sh`, with `git rev-parse --verify -q`. A release branch cut before the fix still prints it.
- **CodeQL `Analyze (java-kotlin)` fails intermittently on `main` and `develop`** — #892, open.

### 2026-11-09
- **Staged versions conflict on CHANGELOG.md** — #711, fixed: `start-release.sh` writes `docs/changelog/X.Y.Z.md` and leaves `CHANGELOG.md` frozen, so two release branches cut before a back-merge no longer edit the same lines. Raised by the 1.3.0 refusal (#708).
- **The Sunday merge resolves a CHANGELOG.md-only conflict** — #712, fixed: when GitHub refuses the merge as not mergeable and only `CHANGELOG.md` conflicts, `fastlane/release_merge.rb` builds the union of both sides and pushes it to main as the App (plain push, never forced). Any other conflict holds with its paths.
- **A nightly check that release branches still merge** — #713, fixed: `release-train.yml`'s `mergeability` job merges each live release branch onto main in memory, in version order, and raises a `release-blocker` issue plus one comment for a conflict the promotion cannot resolve. Clears it when the branch merges again.
- **The train day is judged from the scheduled time** — #714, fixed: `scripts/release/train_day.rb` counts a Monday 23:00 run that starts at 02:24 on Tuesday as Monday. Audited `release-promote.yml`'s Sunday cron: no change needed (`beta_done_day`).
- **Verify #711–#714 live** — #716: the self-resolve push and the App's ruleset bypass for a push, the nightly job's first scheduled run, the train day on a real cron. Not run against the live repository here.
- **Ship release's manual merge still conflicts on CHANGELOG.md** — #717: `ship-release.yml` uses `gh pr merge`, so 1.4.0 merged by hand needs a hand resolution.
- **A late train run after a manual dispatch reports a false hold** — #1169, fixed: the cut step and the missed-cut check find the slot's cut (`release-issue.sh cut-in-slot`, a release issue whose `cut_on` is on or after the slot's date) and exit 0 with one summary line, so no "Release train blocked" issue opens. Last week's version still in internal is still a hold.
- **A hand edit to `docs/changelog/X.Y.Z.md` conflicts when forwarded** — #718: the forward-fix rule covers release notes only (#529), not the changelog file.
### 2026-11-09
- **Detail primary action** (#721, ADR 0037, `docs/proposals/detail-primary-action.md`): the filled button follows library state (Add / Mark seen / Caught up), remove moves to a bookmark with an Undo that un-deletes, and a user tick adds the title. Not built.
- **Triage deck buffer** (#722, `docs/proposals/triage-deck-buffer.md`): one in-flight refill, low-water 5 / target 10, overflow kept, cursor persisted with a 24 h TTL and a two-page rewind. Landed as `27.sqm` (fixture `28.db`, #754): a per-device `triageDeckCursor` table, one row per deck key, not synced, exported or restored, and wiped by Delete all data.
- **Home skeleton and wave** (#723, `docs/proposals/home-skeleton-wave.md`): skeleton matches the loaded Discover layout; a travelling wave in a standalone `:lib:shimmer`. Not built.
- **Discover offline cache** (#724, `docs/proposals/discover-offline-cache.md`): `discoverCache` table: genre lists stored raw, Popular shelves store the `without_genres` answer and filter again at read, shown instantly and revalidated. Built: landed as `28.sqm` (fixture `29.db`, #760, 4fc96b69), a table with no sync and no export. Follow-ups: #759/#835 (the cache keeps the muted-filtered answer). For you has its own copy (#785, next entry).
- **Discover "For you" offline copy** (#785, with #758, the same work). `forYouCache` table: one row for the seed set in force, keyed by a hash of the sorted seeds and the TMDB language, holding each seed's raw answer with its own fetch time; muting and the library are applied at read, and a seed set change is a miss. Schema claim: `31.sqm` (fixture `32.db`), taking v31 to v32, as the assignment set it. `30.sqm` (#853) is on develop now, so the chain is whole. If another schema change merges first, the one merging second renumbers. Its follow-ups are closed: #922 (a TTL refresh was answered by the in-memory HttpCache) and #924 (For you did not retry on reconnection or refresh on demand).
- **Sync launch checklist** (#725, `docs/proposals/sync-launch-readiness.md`): nothing RevenueCat exists in code; the list of what stands between today and paid sync.
- **Dependabot** (#726, draft PR #731): 60 npm alerts, all in `kotlin-js-store` locks; same-major packages pinned with Yarn resolutions, the rest (serialize-javascript 6 to 7, minimatch, glob, diff) to be dismissed with a reason. Raised by it: **#730**, develop's dependency-verification metadata misses five JS `kotlin_resources.zip`, so web bundling fails. **#283** was refreshed (develop merged, `taste_profile` gated by `20261027000100`, pgTAP 94/94); its own migrations still need re-timestamping at release-merge time (#727).

### 2026-10-29
- **Display Preferences and Muted Genres across devices** (ADR 0036, glossary: Display Preferences, Device Switch). A decision record and no code: the verdict for every `appSettings` column, the group as one synced row with one stamp, Muted Genres as per-genre decisions over the defaults (amends ADR 0031's #385 note), and the wire shape. Built as four issues: #642 export the group with a stamp (landed as `26.sqm` in #744); #643 sync the group (needs #642); #644 sync Muted Genres, which implements #385 (needs #642's table); #645 **bug**: Delete all data on a signed-in device is undone by the next sync (decided 2026-10-29: erase locally, sign out and clear the sync owner; the server copy is untouched; free and user-visible, so the landing check applies).
- **Confirmed by the owner, 2026-10-29** (ADR 0036): motion, tick, triage control and snooze choices sync, reversing `AppSettings.sq`'s comments and #391; the group's two costs are accepted; `language` and `region` sync with the group; co-watch's two switches stay per device; a legacy string equal to the defaults follows future defaults; #645 is option (a). Sequencing as decided on 2026-10-29 (all of it has since merged; the **Migrations** paragraph records the numbers that landed): #642 after #553, #543 and #588, and after #563's `25.sqm`, since SQLDelight's migration check rejects a gap before `26.sqm`; #643 and #644 follow #642.
- **Tick snackbar race** (#613, fixed): the newest tick's Undo takes the slot through a keyed effect, as #569 did for triage. No test fails on the old code, because the window is a real-thread lookup the Compose clock cannot schedule. Raised as **#650**, now covered: the message lookup is injectable (`WatchNextScreen`'s `resolveTickMessage`), and `an_older_tick_whose_message_resolves_last_does_not_replace_the_newer_snackbar` fails on the pre-#613 logic.
- **`CompletionDetector` lock** (#649, fixed in its PR): the `Mutex` now covers only the status reads, never the write, and `CompletionDetector.None` is a getter, so each use gets its own detector. Found by #613's held-save test, which was dropped.
- **Snackbar clearance helper** (#610): `SnackbarClearance` and `measureSnackbarHeight` in `:core:designsystem` replace seven copies. Device verification of the clearance is **#611**, still open.
- **sql.js unified at 1.15.2** (#618, Dependabot #631): the worker's `package.json` is the one declaration; the Kotlin/JS build reads it (`sqlJsVersion`), so Dependabot can no longer move the worker without the build following. The worker now defers a snapshot that comes due inside a transaction (#637, in the same PR), since 1.15.2 throws from `export()` during one. #638: `dependabot-worker-locks.yml` regenerates the kotlin-js-store locks on Dependabot's worker bumps and pushes them with the release App's token, split into a secret-free job that runs the build and a token job that runs no repo code. Not yet run live; #667 verifies it on the next bump.
- **Release marker race, residual window** (#647, follow-up to #623): the marker writes now re-read, merge and read back (`ReleaseStages.write_marker`), with stage and TestFlight monotonic. Two API calls remain unguarded, and the REST issue API has no precondition, so closing it needs a git-ref lock across every marker writer.
- **About > Licenses coverage** (#562, stacked: #617, #616): `verifyOssLicenses` now fails both ways, on an artifact the Android release report lists with no entry and on an entry for an artifact the report no longer lists; the comparison is `build-logic`'s `OssLicensesList`, unit-tested there. #615 (this PR): the list is the union of the Android, desktop (every OS), web JS and Wasm, and iOS arm64 licensee reports, and an artifact may carry two licence records. Left open: npm and SPM/CocoaPods runtime dependencies (#825), the JNA Apache-2.0 election (#826), and a device check of the 755-entry screen (#827).

### 2026-10-27
- **In-app review prompt** (#410): the Play / App Store review sheet after a user-made Completion, guarded by install age, ticks, a 90-day cooldown and once per version. Per-device counters on `appSettings`. Took `25.sqm` (schema v26, fixture `26.db`), renumbered from the `21.sqm` it was written against once #553, #543 and #588 had taken 22 to 24. Device verification of the dialog (Android and iOS, quota behaviour) is tracked in #559; the "not right after an error" guard sees sync failures only, #560.

### 2026-10-17
- **Device Backup** (EPIC #409 WS6, ADR 0034): an opt-in switch, off by default, that lets iCloud / Google's backup carry the library; `20.sqm` (schema v21, fixture `21.db`) because Muted Genres took `18.sqm` and tick animations `19.sqm`. Raised: device verification of the iOS exclusion and the Android agent #419; the Own TMDB Key's iOS Keychain backup behaviour #420; the stale CLAUDE.md migration note #421.
- **OS reduce-motion default** (#394): a fresh install turns animations off when the OS asks for less motion, once per install; `21.sqm` (schema v22, fixture `22.db`) adds `appSettings.motionDefaultApplied`, marked on every existing row, because keying the default to the introduction let a deep-link launch's later Settings choice be overwritten.


- **iOS, EPIC 35 and #411 (the owner runbook).** The owner runbook is RELEASING.md section 9; `scripts/release/apple-setup.sh --verify` checks the names CI reads. Raised by the iOS work and not done in it, each with its issue: #412 (parity leftovers from the audit), #414 (widget Undo, colours and crash reporting on a device), #415 (iPad share sheet and file picker, #186), #416 (`topViewController` uses the deprecated `keyWindow`, which can be nil on multi-scene iPad), #417 (background refresh KEEP and pending list on a device), #422 (the shared Sentry release string, now split per platform), #423 (the App Store support URL has no page), #424 (verify `PrivacyInfo.xcprivacy` against Xcode's report), #425 (StoreShot device-class screenshots), #428 (the release dSYM's Kotlin line tables and the Sentry framework dSYM), #429 (ADR 0033's Apple assumptions on the first live run), #430 (Play's Sunday complete closes the release issue while iOS is still ramping), #431 (no iosTest coverage for the iOS Sentry namespace). Not verified on a device: #240, #186, #324, #322, #388, #114, #92, #23. Nothing here was run against a live Apple account.

- **Muted-genre gap in the Discover offline copy** (#759, #835): decided to keep the muted answer and document the gap in ADR 0031 (a genre unmuted offline can stay absent from a fresh saved copy until Discover next refreshes it; which actions refresh it is decided in `SearchViewModel`, not promised here; see ADR 0031). No code. The raw-answer alternative is not pursued.
- **Muted Genres built** (ADR 0031, glossary: Muted Genre): talk, news and reality TV are left out of the triage deck, Discover, For you and More like this by default; any TMDB genre can be muted in Settings, Onboarding offers four, and a "Show muted" chip lifts it per session. `18.sqm`, `19.db`. Raised and not done: #385 (sync it across devices), #386 (titles with no genres, e.g. award shows: closed as a documented limit, `type` does not catch them either), #387 (stored genre names keep the language they were muted in: fixed here, names resolve from the catalogue), #388 (verify on a device, per target; nothing was run on one).

### 2026-10-14

- v1.1.0 shipped. #363/#364 (the owner's Settings > About test crashes, a pre-1.0 dev build) closed as completed, #71 (EPIC 38) closed: every item merged. #151 (EPIC 43) stays open for the live re-run of #88/#100/#129 against dev.
- #198 is owner-only now: the Sentry scrubbing rule for `$user.geo.**`, then the docs revert (see the issue).
- #340 → #368 (the release bundle and its verify tasks run in PR CI's `build` job); #335 → the HttpCache fallback has a regression guard again (the engine throws `InvalidCacheStateException`, since Ktor 3.6 offers no way to make `HttpCache` lose an entry).

### 2026-10-12

- **#300 built** (`.github/workflows/sentry-issues.yml`): an hourly run opens one `from-sentry` issue per new unhandled production crash, and closing it as completed resolves the crash in the next release (a close as "not planned" or duplicate does not). Needs `event:write` on `SENTRY_AUTH_TOKEN`.
- **EPIC 48 (#301) built**: the Ops Bridge (`fastlane/ops_bridge/`, README says how to add a connector). #300's script is refactored onto its source / item / sink shape, and connector #2 opens an issue per Play review of 3 stars or fewer (daily; the Reviews API keeps one week; no reviewer name). Owner step: tick *Reply to reviews* for the Play service account.

### 2026-10-10

- Planning session (grilled): order of work is **v1 hardening → EPIC 38 → EPIC 43 → EPIC 32 → store epics**. EPIC 32's decisions are ADR 0019 (#270): subscription, RevenueCat → Edge Function mirror, `sync_until` claim, sign-out keeps / account switch asks, Google + Apple + GitHub, Android and iOS gain sync together. Lapsed-account retention cost is EPIC 49 (#257; first filed as EPIC 45, renumbered when remote config took 45). Desktop DMG, MSI and DEB ship together once notarisation exists; the owner is enrolling in the Apple Developer Program (`scripts/release/apple-setup.sh`, #272).
- #197 verified on an emulator against the v1.0.0 AAB and closed; its misleading copy is #258 (#266). #34, #40 closed — #163 had already shipped the icons. #222 folded into EPIC 32.
- EPIC 25: npm lockfiles tracked and gated (#259), debug-signed AAB refused (#260), Kotlin/Native tests and the release framework on the iOS lane (#262 — it found 43 iOS tests that failed on a Spanish-language Mac).
- EPIC 38: repo files + Dependabot (#261), `:server` removed (#263), `MuvissVersion` + catalog SDK levels (#264), generated CHANGELOG (#265), Kover (#268), shared fakes (#269), goldens in both themes 41 → 76 (#278).
- EPIC 32 in flight, all dark: account-switch dialog (#276), server entitlement + claim + deletion on the local stack only (#283; hosted rollout order is #282), client half (#279).
- Found: #267, #271, #273, #274, #275, #277, #280, #281.
- EPICs 45–48 filed (#297, #298, #299, #301) with ADRs 0026–0028; Sentry → GitHub connector #300.
- **EPIC 45 (#297) built, dark until the owner creates the ConfigCat product** (`docs/RELEASING.md` §12): `RemoteConfig` seam, `:core:remoteconfig`, `16.sqm` config cache, per-request `TmdbCredentialSource`. Takes `16.sqm`; EPIC 47 (#299) therefore takes `17.sqm`.
- **EPIC 46 (#298) built, dark until `byokEnabled` is flipped**: `SecretStore` + `:core:secrets` (KSafe), `OwnTmdbKey` with shape detection and validation against TMDB, `MetadataError.OwnKeyRejected`, Settings > TMDB data source, scrubber shapes. Landing and Play copy wait for the flag (they would advertise a row nobody can see yet).
- **EPIC 47 (#299) built**: `:feature:onboarding`, `17.sqm`, notifications off for fresh installs only and asked at the moment of turning them on (`NotificationPermissionRequester`; the Android and iOS cold prompts are gone), the Notification Nudge on Detail, "Show introduction again" in Settings. ADR 0030. The TMDB key page appears only while `byokEnabled`.
- #302 — TMDB commercial licence needed before any paid tier (blocks #75).
- #29 narrowed to analytics; remote flags moved to EPIC 45.

### 2026-10-08

- Android 1.0.0 is live on Google Play; the landing's Play badge links to it (#247). Desktop stays "Coming soon" until EPIC 36's notarised DMG.
- **#251 — iOS aborted on 5 of 8 fresh installs** (also v1.0.0): two drivers created the schema at once at startup (`CrashReportsConsent` and the graph). Fixed by serializing iOS `DatabaseDriverFactory.create()` and opening the first connection inside the lock (#252). Android's v1.0.0 → `develop` upgrade (which runs `14.sqm` + `15.sqm`) was checked on an emulator: clean, library kept.
- #249 — an "offline" screen now reloads when the connection returns (`ConnectivityMonitor`, #250); desktop has no signal and keeps a manual Retry.
- #193 — the Play ramp holds while Sentry shows a new unhandled issue in the release, fail-closed (#255); needs `event:read` on `SENTRY_AUTH_TOKEN`.
- Play release notes for 1.1.0 are written ahead of the train (#254).
- Closed as already done or not reproducible: #98 (fixed in #140), #115 (ADR 0021), #176 (no idle churn on current code). #162 and #231 fixed (#246, #244).

**Everything here has an issue.** The tracker is the source of truth for undone
work; this list is the map. Nothing should appear below without a number beside
it — see `AGENTS.md` for why.

- **Landing site follow-ups** — the Astro landing in `website/` owns this repo's Pages at `muvissapp.com` and lists free features only (sync and co-watch are paid). Scoped out: **the Wasm web app** has no host now that the landing took the Pages root, moving to `app.muvissapp.com` #167; **screenshots** are an owner capture, shot list in `website/README.md` #168; **DNS + first deploy** blocked on the public flip #169; **store badges** flip live per channel in `website/src/config/links.ts` #170.
- **Full-build traps found verifying EPIC 41** — **#131**: Kotlin 2.4's Wasm incremental compilation corrupts its own cache and fails an *arbitrary* module with `NoSuchElementException: Key ic#… is missing in the map`, naming a stdlib symbol — it moved through four untouched modules across five runs. `-Pkotlin.incremental.wasm=false -Pkotlin.incremental.js=false` makes the build pass first try, which is the evidence. It compounds #49: between them, the full-build check `AGENTS.md` asks for is unreliable. **#132**: `spotlessKotlin` fails with no violation text inside a parallel `build`, and passes standalone.
- **Co-watch share on iOS/iPad/web unverified** — **#186**: `TextSharer` was only exercised on Android; iPad likely crashes with no popover anchor (same gap as `DataExporter.ios.kt`).
- **Co-watch follow-ups** — raised by EPIC 41 (#118), all deliberately scoped out: **web** #119 (blocked on #46 — web has no OAuth sign-in, so no `auth.uid()` to publish a Watch Pool as); **groups larger than two** #120 (the domain models a set of participants, the UI ships pairwise; a 5-way intersection is usually empty and needs scoring rather than intersection); **a push channel** #121 (only a Companion's own device can publish their Pool — a structural ceiling, so staleness is labelled rather than solved; overlaps #86); **persisted watch providers** #122 (`WatchProviders` is fetched live and never stored, so "on a service you both have" needs a fan-out that does not exist — **done**: `titleWatchProviders` (cache, `13.sqm`) plus `companionPoolOut`/`In.flatrateProviderIds`, TTL/region-gated via `WatchProviderRefresher` so the Shortlist reads a local cache rather than fetching on open); **cross-ticking** #123 (forbidden by ADR 0022's first invariant, and by RLS).
- **Analytics + remote feature flags** — #29. `AnalyticsTracker` and `FeatureFlags` are seams in `:core:common` with no vendor behind them. Choosing one means a `wasm-js`-capable SDK, a consent flow, and a rewrite of `docs/PRIVACY.md`, which reverses a stated product principle — ADR-worthy on its own. Until then E19's two control schemes ship as a user preference and **cannot be compared empirically**.
- **`:app:macrobenchmark` + baseline profile** — #30. Frame timing for the triage drag, deck cold start, commit latency. Blocked on an emulator in CI, which is why the perf tests we do have use deterministic operation-count budgets instead.
- **Additional `MetadataProvider`s (TVmaze/Trakt)** — #31. Cross-source reconciliation via IMDb id. ADR 0001 and ADR 0006 built the seams; TMDB is still the only implementation, so neither has been exercised by a second source.

### Raised by EPIC 22, deliberately not done

- **The iOS widget extension has never run on a device** — #23. CI builds and links the Xcode target on every PR, but a signed build needs a real `TEAM_ID` and a registered App Group, and the App Group database relocation (ADR 0016) is unverified until it runs (RELEASING.md section 9.8).
- **Android widget polish** — #27. The widget picker preview is still the KMP template's green robot (the app icon was never replaced), a tall widget with one show leaves empty space, and `WidgetMidnightRefresh` has never been observed firing.

### Raised by getting iOS running on the simulator (2026-09-02)

The app had not been built since EPIC 11 in July, because nothing in CI ever
compiled it — `ci.yml` was Linux-only and `allMetadataJar` compiles `iosMain`
to a metadata klib without invoking Kotlin/Native or Xcode. Two hard link
failures had accumulated unseen (Sentry and sqlite3 symbols left unresolved by
the static `Shared` framework); both are fixed, and CI now has a `macos-latest`
job so it cannot happen silently again.

- **iOS sign-in should use `ASWebAuthenticationSession`** — #33. OAuth works
  now, but through `UIApplication.openURL` — an app switch to Safari with an
  "open in app?" prompt. A UX improvement, not a correctness fix; `Pkce.ios.kt`
  claimed it was required, which was wrong.
- **The iOS app icon is still the KMP template's blue** — #34, alongside #27's
  Android equivalent. Its App-Store-blocking alpha channel is fixed.
- **iOS is Apple-Silicon only** — #35 (closed). No `iosX64` target, `ARCHS = arm64` everywhere; `app/iosApp/README.md` records it ("Architectures: arm64 only"); CLAUDE.md does not yet.
- **`MuvissWidget` has no shared scheme; `productReference` is misnamed** —
  #36. Both KMP-template leftovers in the hand-maintained `project.pbxproj`.

The widget target now *links* (see #23, which stays open: nothing about the
widget has been run).

### Found while landing EPIC 22, not caused by it

- **`OAuthRedirectCompletionTest` fails on js/browser** — #24. **Fixed
  2026-09-04**: moved to `jvmTest`. The two tests assert Compose *runtime*
  semantics against hand-rolled subjects and reach no OAuth code on any
  platform — and web has no OAuth to reach (`Pkce.js.kt` throws), so running
  them there verified an arrangement for a feature that target does not have.
- **CI compiles JS/Wasm but never tests them**, and its explicit `jvmTest`
  module list has drifted behind the modules that exist — #25. **Reopened**:
  only the `jvmTest` half was done in EPIC 23. A `web-tests` job runs
  `jsBrowserTest wasmJsBrowserTest`, `continue-on-error: true` pending #49 and
  gated by the `changes` job (#65); `:app:androidApp`'s own unit test still
  does not run anywhere. Whether ~18 CI-minutes per PR is worth the
  platform-divergence signal — both web targets run the *same* 445 `commonTest`
  tests, all of which already run on the JVM — is EPIC 25's (#67) call.
- **The Kotlin compiler OOMs under parallel load** — #49. **Documented and
  deliberately not fixed**: the workaround is in `AGENTS.md` and the committed
  heap numbers are left alone, because the same values must hold on CI runners
  with ~14-16 GB and picking one blind trades an intermittent flake for a hard
  failure on the iOS job. Wants one deliberate CI experiment, not a guess. Six
  `:feature:*:domain` modules died with "Internal compiler error" on the first
  full JS/Wasm run and every one of them passed on a rerun; the same session's
  `./gradlew build allMetadataJar` then failed three iOS tasks with an explicit
  `java.lang.OutOfMemoryError: Java heap space` after 2h35m. Not wasm-specific
  and not about physical memory — the machine had 36 GB and the cap is
  `org.gradle.jvmargs=-Xmx4096M` (Gradle said so itself), which cannot simply be
  raised because the same value has to hold on CI runners with ~14-16 GB.
  `--max-workers=3` is **not** enough; raising the heap for the run is
  (`-Dorg.gradle.jvmargs=-Xmx12288M`), and `AGENTS.md` carries the command. It
  is why the `web-tests` job is non-blocking, and it must be resolved before
  that job can gate a PR.
- **CI never links the release iOS framework** — #50. The `ios` job runs
  `linkDebugFrameworkIosSimulatorArm64` and builds Xcode `-configuration Debug`;
  `linkRelease*` is reached only through `./gradlew build`, which no job runs.
  Found via #49: the release link dies in `DevirtualizationAnalysis`, a pass the
  debug link cannot reach. The shipping configuration is the unverified one.
- **Two ADRs are both numbered 0012** — #26. **Fixed 2026-09-04**:
  `0012-sync-is-gated-twice.md` became **ADR 0018** (0017 had been taken by
  EPIC 23 in the meantime, so the fix suggested in the issue was stale), and
  the rewatch ADR kept 0012 because it owned the number in roughly three times
  as many places. `AGENTS.md` gained the convention that closes the class:
  claim ADR and `.sqm` numbers when the branch opens, not when it merges.

### Raised by the "By genre" donut refinement (2026-09-08)

- **The profile screen's identity/sync/rewatch spacing still bypasses
  `MuvissSpacing`** — #63. The stats half was normalised onto the 4dp token
  grid while the donut was reworked; `IdentitySection`, `SyncSection`,
  `RewatchTrendChart` and `RewatchScreen` were left on raw `.dp` literals.
  `RewatchTrendChart` in particular is skipped because snapping its off-grid
  `6.dp`/`4.dp` forces a re-record of all five `rewatch-*.png` goldens.
- **The genre legend stretches the full width of a tablet** — #64. The wide
  layout gives the legend `weight(1f)` and two equal columns, so at ~1200dp a
  selected row's highlight pill spans ~500dp for a two-word label. Needs a width
  cap or more columns, plus a golden recorded at a genuinely tablet-sized frame —
  the committed wide goldens are 892dp, which is phone-landscape.

## EPIC 40 — Opt-in automatic sync — wave 11 — issue #86

Depends on EPIC 39 (#85, merged). **ADR 0021**; no schema number of its own (the `syncAutomatically` column and `syncState` came with EPIC 39's `9.sqm`). Off by default and gated three ways, all inside `SyncEngine.syncNow(trigger)`: a build flag (`SYNC_BACKGROUND_ENABLED`), a per-device switch on Profile, and the session and entitlement. Triggers: a debounced push after local writes and a foreground sync everywhere (`SyncCoordinator`), plus WorkManager (`SyncWorker`, hourly), a piggyback on iOS's background refresh, a 15 minute desktop timer while open, and web `visibilitychange`/`online` events (inert until web sign-in, #46). A weekly full pull bounds the sequence-gap risk. Failures are typed and finally visible on Profile; the switch's status line, "Resync everything" and "Session expired" are in. `AccountChanged` is surfaced and left to EPIC 32. See `docs/SYNC.md` "Automatic sync" and ADR 0021.

**Not verified by any test**, tracked as a checklist on #86: a real WorkManager run and the release-build `-keep` rule, iOS `BGAppRefreshTask` and its expiration handler, a packaged desktop app left open, two browser tabs, a live Supabase project (#88, #100).

## EPIC 53 — Feature Request — issue #447

Added 2026-10-19 from a grilling session. **ADR 0035**; vocabulary in `CONTEXT.md` (Feature Request). Ships as `no-landing`: a support affordance, not something the app does for the user (#451 is the optional landing line). No schema change, so no migration number.

**What.** A **Request a feature** row in Settings > About, on all six targets, that opens a Tally form in the system browser with `version`/`platform`/`os`/`locale` as hidden fields. Remote Config serves `featureRequestProvider` (`tally` | `typeform` | `off`) and `featureRequestUrl`; the compiled defaults are `FEATURE_REQUEST_PROVIDER`/`FEATURE_REQUEST_URL`, blank so it ships dark. `scripts/feedback/tally-form.sh` creates/updates/publishes the form from `scripts/feedback/tally-form.json`; owner steps in `docs/RELEASING.md` §13. Responses arrive by Tally's email notification.

**Follow-ups, each with an issue:** responses become GitHub issues through a polled Ops Bridge connector (#448, connector #3); a Bug Report form and row with its own connector (#449); verifying on devices (#450: desktop confirmed from the real app, Android, iOS, web and Typeform pending); the landing line (#451); a desktop DB migration error (#453).

## EPIC 53 follow-up: specials (#938, ADR 0038)

**Schema claim: `33.sqm` (fixture `34.db`)**, taking a v33 database to v34: `appSettings.countSpecialsTowardProgress`, per device, default off. `30`-`32` have landed on develop (#853, #785, the triage undo), so the chain is whole; `33` was the next free number when #938 merged develop in, and the number should be re-checked before merging. Specials load from TMDB on their own request (`TmdbProvider`) and are counted by choice at read time only (`SpecialsCounting`, ADR 0038). Follow-ups are issues.

## EPIC 701 — Android AppFunctions — issue #701 (ADR 0039)

Let a system agent read and update the library without opening the app (`androidx.appfunctions` 1.0.0, Android 16+). Nine functions: reads, and silent progress writes plus the user's own favorite and rating; no destructive ones. Code lives in `:app:androidApp`; no schema change. ADR **0039** is claimed here (0038 is taken by #938, merged). Follow-ups: #1114 device checks (debug and minified release, `app_metadata.xml`); #1115 the tick could pass the snapshot's aired count (ADR 0037), resolved by #1126: a progress write raises the stored count in the same transaction; #1116 (move to the current `androidx.appfunctions` release) is resolved: the library is at 1.0.0 and this PR closes the issue; #1060 landing copy, once the platform leaves private preview.

## EPICs 54-57 — Discover Lineup, chip search, Personalization, Criterion (added 2026-11-28)

From one grilling session. Spec: `docs/proposals/discover-lineup.md`; **ADR 0040** (served static file, deployed from develop); later backend: `docs/proposals/lineup-backend.md`. Not built. No migration number is reserved.

- **EPIC 54 (#1132) — Discover Lineup.** Server-published, schedulable shelves with seven source kinds, `lineupUrl`, offline copy. First.
- **EPIC 55 (#1133) — Chip search.** People, keywords, collections and studios as chips over `/discover`. After 54.
- **EPIC 56 (#1134) — Personalization.** Settings submenu; synced shelf-category switches. After 54.
- **EPIC 57 (#1135) — Criterion Collection.** Set generated from Wikidata spine numbers, plus a Criterion Channel shelf. After 54.

**Follow-ups:** "On my services" (#1136), Snooze cards through `summary(id)` (#1137), a people shelf (#1138), studio and network pages (#1139), Supabase-hosted Lineup (#1140).
