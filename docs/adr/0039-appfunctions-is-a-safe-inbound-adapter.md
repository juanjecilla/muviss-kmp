# AppFunctions is an inbound adapter in the Android app, with a safe surface

Android's AppFunctions (`androidx.appfunctions` 1.0.0, EPIC #701) let a system agent that holds
`EXECUTE_APP_FUNCTIONS` call Muviss without opening the app. We expose a small, fixed set of functions and
nothing else.

## Decision

- **Placement.** The adapter lives only in `:app:androidApp`, package `com.codingpit.muviss.appfunctions`. It is
  Android-only, so no dependency, KSP processor or code goes into `commonMain` (the same trap as RevenueCat).
  It delegates to the feature `:api` contracts and to `MetadataProviderRegistry`, never to `:domain` (ADR 0004).
- **Surface.** Nine functions: reads `getWatchNext`, `searchTitles`, `getLibrary`, `getTitleProgress`; writes
  `tickEpisode`, `addToLibrary`, `setFavorite`, `rateTitle`, `markMovieWatched`. Anything destructive (remove,
  clear progress or plays, delete a list, erase, restore), lists, notes, co-watch, sync, the Own TMDB Key and the
  triage verdicts stay out. Adding a function is a new decision, not a tweak.
- **Progress writes are silent and forward-only.** `tickEpisode` calls `ProgressApi.setEpisodeSeen(id, true)` and
  `markMovieWatched` calls `setMovieWatched(…, true)`. Both write no completion prompt, the same as the home-screen
  widget. Neither un-ticks: `setEpisodeSeen(…, false)` clears an episode's history and is never called from here.
  Nothing bulk-ticks (`markPreviousSeen` would tick unaired episodes and break `WatchProgress`'s invariant).
  The user's own flags are not forward-only: `setFavorite(…, false)` removes a favorite, and `rateTitle` replaces
  any rating already set.
- **A write on a title needs the title in the library first.** `tickEpisode`, `setFavorite`, `rateTitle` and
  `markMovieWatched` fail with a not-found error for a title that is not saved, so an agent cannot leave progress the
  user cannot see (ADR 0037). `addToLibrary` is the only way in.
- **Tick validation.** A tick needs a TV episode in the stored catalog that has aired by the person's local day.
  Unknown or unaired episodes are rejected. The progress write itself raises the title's stored `airedEpisodes` in
  the same transaction (#1115, ADR 0037), so a tick on an episode that aired after the snapshot was last refreshed
  cannot leave `seenEpisodes` above it.
- **Errors.** Each function body runs through one guard. An `AppFunctionException` passes through, and so do the
  messages of `InvalidAgentArgument` and `MissingAgentItem`. Those messages are constants written in this module
  (the argument help texts, the tick refusals, "not in the library"), never a value the agent sent back and never
  text from a network or library exception. A `MetadataError` maps to a fixed text with no cause kept. Any other
  failure is recorded to crash reporting and answered with the fixed `GENERIC_FAILURE_TEXT`, and that catch-all is
  the only branch that drops the exception message, because Ktor messages can carry the request URL and a TMDB key.
- **Personal data.** The functions hand library data to any caller that Android lets reach them, and that caller may
  process it on a server. `docs/PRIVACY.md` says so.
- **Gating.** The functions are on by default in the manifest and declare no `AppFunctionAccessLevel`, so the
  platform's default applies: any caller holding `EXECUTE_APP_FUNCTIONS` can reach them. That permission is granted
  by Android and can include privileged system apps, not only assistants the user picked. Restricting it further is
  a separate decision. The platform is a private preview today.

## Why not the alternatives

- *A broader surface (deletes, lists, sync).* An agent acting on destructive or sync-bound data is not a change to
  make quietly. Each one needs its own decision.
- *Silent ticks replaced by the Detail tick path.* The Detail path can produce a Completion. Keeping the widget
  path keeps the agent's writes as small and as quiet as the widget's.
- *Searching through `SearchApi`.* It is an empty interface. Reaching `MetadataProviderRegistry` directly keeps the
  adapter one hop from the provider it needs.

## Consequences

- The manifest, `app_metadata.xml` and the R8 release build are checked only against the library's shipped resources
  and a build. The device check on Android 17 is #1114, not something this ADR claims is verified.
- The build sets no `aggregateAppFunctions` option, and none must be added: the migration from beta01 removes it from rc01 onward.
