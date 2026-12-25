# Second metadata source, lapsed-account retention, and the Device Backup and contact leftovers

Status: **design draft, no code.** Covers #31 (TVmaze or Trakt as additional
`MetadataProvider`s, with reconciliation), #257 (EPIC 49, lapsed-account data retention), and
the leftovers from EPIC #409 (Device Backup, #436) and the contact-address work (#438, #467).
Written 2026-12-12 against develop.

Migration numbers are not claimed anywhere in this document. Each `.sqm` or Supabase
migration takes the number that is free when its PR merges.

---

## 1. A second metadata source (#31)

### What exists

- `MetadataProvider` (`core/network`) is the seam (ADR 0001). TMDB is the only implementation.
  Most of its methods have defaults that return empty results, so a second provider can
  implement only what it has. `findByExternalId(externalId, type)` already exists, and
  `TmdbExternalIdResolver` (settings data) already resolves an IMDb id to a TMDB id.
- `MediaId` is source-namespaced (ADR 0006). A TMDB id and a TVmaze id are different
  identities, and nothing merges them automatically.
- `MediaAnchors.imdbId` is populated by the TMDB mapper and is the intended cross-source key.
  Nothing reads it for reconciliation yet.
- `episode` is a cache of what the metadata source says a show contains (ADR 0015).

### The decision that matters most

**TMDB stays the canonical identity. A second source is a supplement, not a peer.** Two
readings of #31 are possible, and they lead to very different work:

- **Peer**: a title can exist under TMDB and TVmaze, the library holds whichever the person
  added, and the app reconciles duplicates. This touches identity, dedupe, every stored
  snapshot, and the library's primary key semantics. It is a large migration and it
  contradicts ADR 0006's point that identity is per source.
- **Supplement (recommended)**: every title keeps its TMDB `MediaId`. For episode dates, the
  app asks the second source for the same show, matched through `imdbId`, and writes what it
  learns into the `episode` cache. The library, sync and export never see a second id.

The supplement reading answers the question #31 actually asks, which is "is the TMDB episode
schedule wrong or late for this show, and can another source fix it?". It is also the only
reading that does not reopen ADR 0006.

### Reconciliation under the supplement reading

- Match: TMDB details give `anchors.imdbId`. If it is blank, there is no match, and the app
  shows TMDB's data unchanged. No fuzzy title matching.
- Store the second source's id only in the cache. A new column on the title or a small cache
  table, either way a schema change that takes its number at merge. Whether it needs a
  `.sqm` depends on whether it is cache (a new table, like `remoteConfigCache`) or
  canonical (a column, which would be synced and exported and therefore needs far more care).
  **Recommend cache-only.**
- Conflicts: when the two sources disagree on an air date, prefer the source the title's
  `MediaId` already comes from (TMDB), and show the second source's date only when TMDB has
  none. Make the rule explicit in the ADR, because "which date is right" is a product decision.

### TVmaze versus Trakt

| | TVmaze | Trakt |
|---|---|---|
| What it offers | Show and episode schedules, lookups by IMDb id | Ratings, history, lists, trending, scrobbling |
| Fit for a supplement | Good: schedule and lookup | Poor for schedules; the rest overlaps the no-social principle (history and lists are user data that belongs to Trakt's accounts) |
| Account | Public API, no account | OAuth and an API client id |

**Recommendation: TVmaze only.** Trakt's useful surface is mostly per-user data held on
another service, which runs against ADR 0022's stance and would need its own design. Revisit
Trakt only for public trending, if at all.

### Unverified and needs checking before any code

- TVmaze's terms on caching, attribution, and whether its data is under a licence that
  requires a credit line in the app. **Not checked in this draft.** The attribution text goes
  in the about screen and the store copy if required.
- TVmaze's rate limits, to size the cache refresh.
- Whether the IMDb lookup gives the episode schedule for every show TMDB has, or only some.
  Measure on a sample of titles.

### Dependencies

- #1340 is unrelated. No open draft touches `MetadataProvider` in a way that conflicts, but
  check the draft list before starting.
- Taste and triage read the catalog. A changed episode date must not alter a title's
  `WatchStatus` derivation. The `WatchProgress` invariant (`airedEpisodes` is a count of aired
  episodes, raised by sync) means a date change can move `airedEpisodes`. It has to go
  through the same aired-only rules as today (`EpisodeOrdering.airedBy`). This is the main
  risk.

### ADR needed?

**Yes.** It changes which source decides an episode's air date, amends ADR 0015's cache
description, and records the TMDB-canonical rule. ADR 0006 stays as it is: the design does not
add a second identity.

### Ordered PR-sized work

1. ADR: TMDB canonical, TVmaze as an episode-date supplement, the conflict rule.
2. `TvmazeMetadataProvider` (or a narrower supplement interface, if a full `MetadataProvider`
   is more than needed) in `core/network`, with the IMDb lookup and tests against recorded
   responses (`MockEngine`).
3. Cache write path into `episode`, reusing the refetch-replaces-wholesale rule.
4. Attribution if the terms require it.

---

## 2. Lapsed-account data retention (#257, EPIC 49)

### What is decided

ADR 0019 and `docs/SYNC.md`: when an entitlement lapses, the account's server rows are kept,
read-locked by RLS, and readable again after a renewal. Only "delete account" removes server
data. The device's local copy is always intact. This design does not reopen that decision for
launch. It asks whether keeping rows forever stays affordable.

### What to measure (no numbers recorded here)

- Rows and stored bytes per account, per synced table, on the **dev** project (EPIC 43),
  using the relation-size functions on each synced table, aggregated per account.
- The count of accounts whose entitlement is inactive, and for how long. Lapse time comes from
  the entitlement row's update time.
- The growth rate per month, to project storage for the plan in use.

The decision rule is the design's core. Keep-forever is acceptable while projected storage
stays inside the plan's included allowance for the planning horizon. Otherwise a retention
window is needed. The threshold is an owner decision, and the measured figures go in the
owner's notes, not the repository, because the repository is public.

### If a window is needed

- A scheduled job (pg_cron, if the plan supports it) that hard-deletes a lapsed account's
  synced rows after the window. Deletes go through the same paths as delete-account, so the
  `server_seq` and tombstone rules are not bypassed.
- **The purge must not race a resubscription.** The job locks the account's `entitlement`
  row, re-reads it, and only then deletes, in one transaction. The entitlement trigger already
  refuses an older write, so a late RevenueCat webhook cannot re-activate a purged account
  with stale data. The re-check is what makes the purge safe against a resubscription that
  lands mid-run.
- **Notice.** A lapsed person may never open the app again, so an in-app notice on the next
  launch does not reach everyone. An email notice needs an address: the sync session holds the
  email the sign-in provider returned, server-side only. Whether Supabase's auth email can carry
  a custom notice is not verified here. ADR 0014 records that the free tier's templates cannot
  be edited, which limits the option. This is an open question.
- `docs/PRIVACY.md` and the store Data safety answers must state the window once it exists.

### Testing

pgTAP, against the dev project first, never production: lapsed past the window, rows gone;
active or inside the window, rows untouched; resubscribe mid-window, rows untouched; a
resubscription that lands during the purge's transaction, rows untouched. The
`verify-*.sh` scripts (`scripts/sync/`) check the RLS assumptions live and should gain a
retention case.

### Dependencies

- EPIC 32 (sync entitlement) is the prerequisite for any real lapsed account. Until it ships
  to users, this is design only.
- The notice question depends on the contact decisions in section 4.

### ADR needed?

**Yes, if a window is chosen.** It amends ADR 0019's keep-forever line. The measurement step
needs no ADR.

### Ordered PR-sized work

1. Measurement on dev (no code; results in the owner's notes).
2. Owner decision: keep forever, or a window and a notice route.
3. If a window: ADR, the purge function and its pgTAP suite, the scheduled job, and the
   privacy text.

---

## 3. Device Backup leftovers (#409 and #436)

### #436: golden and full build

- **The Onboarding Device Backup page golden is already recorded** (commit `ab702021`, #513).
  Its light, dark and Spanish PNGs are in `feature/onboarding/ui/src/jvmTest/resources/screenshots/`.
  The item is done; the issue is stale on this point.
- **`INTRODUCTION_PAGES` is 9 and matches the comment** in
  `app/baselineprofile/.../BaselineProfileGenerator.kt`: nine Next taps from Welcome to Done,
  including the Taste page. The issue's "8" predates the Taste page. No code change is needed
  for the count.

**Ready to implement (verification only):**

1. Run the full build with the heap flags in `CLAUDE.md` and the metadata jar task:
   `./gradlew build allMetadataJar`. Expect the web tasks to be governed by
   `muviss.webTests=false`, as recorded in `docs/EPICS.md`. Record any failure as its own issue.
2. Run the baseline profile generator on an emulator or device, confirm the walk reaches the
   main tabs, and note the result on #436. This needs a device and is not something a design
   document can check.

No code is expected from either step. If the build or the walk finds a defect, file it.

### #409 leftovers

These are the items #409's epic left open, from `docs/EPICS.md`:

- **#419**: device verification of the iOS exclusion of the database files from backup, and
  of the Android backup agent. Verification only.
- **#420**: whether the Own TMDB Key in the iOS Keychain is backed up by the device backup.
  Depends on the platform's Keychain behaviour, which needs a device check. The design rule
  already in `ADR 0027` (the key is never backed up by the app's own export) does not answer
  it, because that rule covers the app's export, not the OS backup.
- **#421**: the CLAUDE.md migration note. **On develop, the note is current**: it names the
  schema version and the next free migration, consistent with the chain. The stale copy the
  design author saw was in a different checkout. Verify on develop and close only after the
  owner confirms, since the issue is still open.

### Ordered work

1. Device checks for #419 and #420 (no code unless a check fails).
2. Verify #421 on develop; the orchestrator decides whether to close.

---

## 4. Contact address leftovers (#438 and #467)

### Repository state, checked on develop

- The address `codingpit@gmail.com` **does not appear anywhere in the repository**.
- `docs/PRIVACY.md`, `docs/SUPPORT.md`, `website/src/config/links.ts` and the iOS review
  contact file all name `support@muvissapp.com`.
- `docs/PRIVACY.md` already names that address as the private channel for data requests and
  for deleting a submitted request, so #467's "done when" text is satisfied in the repo.

### What remains

Everything left for #438 and #467 is outside the repository: the mailbox itself, the store
listings, and the store consoles' developer contact fields. Those are owner steps, and the
repository is public, so they are recorded in the owner's notes and not here. The orchestrator
receives them in the sweep report.

### Design note for the repository

No code change is needed in the repository. One thing to keep true: any new surface that
publishes a contact must use the same `supportEmail` value in `website/src/config/links.ts`,
not a second literal. Add a test or a grep check if a second copy ever appears.

---

## Questions for the owner

1. **Second source.** Agree that TMDB stays canonical and TVmaze only supplies episode dates
   (recommended), and that Trakt is out of scope?
2. **Conflict rule.** When TMDB and TVmaze disagree on an air date, is TMDB the winner
   (recommended) or should the later date be shown?
3. **TVmaze attribution.** Do you accept a credit line in the about screen and the store copy
   if TVmaze's terms require one? (The terms have not been checked in this draft.)
4. **Retention.** Keep lapsed accounts forever, or set a window? That decision waits for the
   measurement in section 2.
5. **Lapse notice.** If a window is set, is an email to the sign-in address acceptable, or only
   an in-app notice?
6. **Device checks.** Who runs the device checks for #419, #420 and the #436 walk?
