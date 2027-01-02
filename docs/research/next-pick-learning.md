# Next Pick: learning from accepts and rejects (#405)

Status: **Proposed design, 2026-12-05. No implementation.** Owner decision of the same day: write the design now, build nothing. Follow-up to EPIC 51 (#396), post-v1. ADR 0032 says v1 has no implicit learning; this note says what a later version could do and what it would cost. If the owner accepts a recommendation, it becomes an ADR amending 0032 before any code. Owner decision, 2027-01-02: "Forget my picks" reaches the whole account through a synced reset marker ([Forgetting across devices](#forgetting-across-devices), #1933, #1934). Design only.

Vocabulary is `CONTEXT.md`'s (Completion, Pick Session, Next Pick, Taste Profile, Muted Genre, Skip, Snooze). Two new terms are proposed at the end.

## Verdict

- **Do not learn weights.** An adjustment the person cannot see is the thing ADR 0023 warns about, and nothing in the repo can show or reset it today.
- **Build the explicit version later, if at all:** Muviss *suggests* muting a genre the person keeps refusing, shows the evidence, and changes nothing until they tap. The mute is an existing Muted Genre decision, so it already has a screen, a reset and an export. Its sync is planned (#644), not on develop yet.
- **Prerequisite the ADR 0032 wording hides:** today nothing records *which* Next Pick a tap came from, or what genres a refused title had. A suggestion needs both, so the "no pick log" decision has to be reopened for the outcome side only.

## What exists today (verified against code)

- **Ranker.** `RuleBasedRanker` (`feature/nextpick/domain/.../PickRanker.kt`) is a scored sum. Weights are `private const` values in its companion (for example `LIKED_GENRE = 1.5`, `AFFINITY = 2.0`, `FAVORITE = 2.0`, `MAX_VOTE_BONUS = 1.5`). Nothing reads or writes a weight at runtime. Its KDoc says they are "a starting point to tune by looking at real picks".
- **History it reads.** `PickHistory` (`PickCandidate.kt`) holds `genreRatings` (the mean of the person's own library ratings per genre, from `CollectionSources.kt`), anchor genres, and the Taste Profile's liked genres (`TasteSignals.kt`, which already drops a liked-then-muted genre).
- **Exclusions.** `PickExclusions` is Triage's decisions plus pending Snoozes (`PickEngine.kt`). A Next Pick never repeats a title the person has ruled on.
- **The three buttons** (`NextPickActionsImpl.kt`): Add calls `collection().add(details)`; Not for me calls `triage().skip(summary)`; Not now calls `triage().snooze(...)` with the person's `triageSnoozePeriod`. Each writes an existing row. **Nothing records that the write came from a Next Pick.**
- **Genres are not stored on the refusal rows.** `triageDecision` (`TriageDecision.sq`) has `mediaId, mediaType, verdict, title, posterUrl` and no genres. `triageSnooze` carries a card snapshot without genres either. Only `collectionEntry.genres` (comma-joined) holds them, and only for titles the person added.
- **Skip is reversible.** Triage has a Skipped screen (`SkippedViewModel.onRestore`), so a refusal can be undone there. Not now is the Snooze of ADR 0023, not a verdict.
- **Question skips add nothing.** `PickSession.skip()` and `PickQuestions.kt` say a skipped question is "not an answer: it adds nothing". Session answers are not stored (CONTEXT, Pick Session).
- **Taste Profile is authored, not inferred.** CONTEXT says it is "never inferred from what they watch". Anything learned must not be written into it automatically.
- **Muted Genres** (`mutedGenre`, ADR 0036) are decisions over the defaults. Per device on develop; sync is planned in #644 (PR #814 is open, not merged). The Muted Genres screen already exists.
- **Erase and export.** `SqlDelightLocalDataEraser` hard-deletes `triageDecision`, `triageSnooze`, `tasteProfile`, `mutedGenre` and `mutedGenreChoice`. `SyncChangeSet` has `tasteProfileItems` and triage rows, not muted genres. `ExportShapeTest` and `SyncChangeSetShapeTest` pin both shapes.
- **Privacy.** `docs/PRIVACY.md` says progress "is stored only on your device" and that sync data goes to the sync backend. There is no analytics, and #29's analytics research (PR #1335) has no decision.

## Signals

| Signal | Where it is written today | Meaning | Counts toward learning? |
|---|---|---|---|
| **Add** | `collectionEntry` (no origin) | Positive on a title | Yes, once it carries an origin (below) |
| **Not for me** | `triageDecision` SKIP (no genres) | Negative on a title, and an exclusion from Discover too until restored from Skipped | Yes, as a negative on its genres |
| **Not now** | `triageSnooze` (no origin, no genres) | Timing, not taste: "ask again later" | **No.** Treating it as negative would punish good picks at a bad time |
| **Skip** (a question) | nothing (`PickSession.skip`) | No answer to a question | **No.** It is a non-answer by design (PickQuestions) |

Recommendation: only Add (+) and Not for me (−) carry a signal. The owner's list had four labels; two of them are not taste.

## What would be stored, and where

Two options exist. Both need a new row, because the current rows cannot answer "which genres did this pick have, and which pick was it".

**Option A: a `pickOutcome` table (recommended if anything is built).** One row per Add or Not for me made from a Next Pick: `id` (derived, `mediaId@decidedAtEpochMs`, the same key style as `episodePlay`), `mediaId`, `mediaType`, `genres` (comma-joined, snapshotted at the time), `outcome` (`ADDED` | `REFUSED`), `sessionId` (a random per-session id, so one session's picks count once per session), `decidedAtEpochMs`, `updatedAtEpochMs`, `isDirty`, `deleted`. Written in the same transaction as the Add or Skip it describes. Soft-deleted only by a "forget" (one outcome, all of them, or a row the reset marker covers), so sync can carry the tombstone (the `episodePlay` and `triageSnooze` lesson). Retention pruning is separate from forget and is not decided (open question 4); if pruning happens, it is a tombstone when synced.

**Option B: add `genres` and `origin` columns to `triageDecision` and `collectionEntry`.** No new table, but it changes two synced shapes that every Triage and Library user carries, and it cannot tell a Triage Skip from a Next Pick Skip without another column. Rejected for that reason, unless the owner wants Triage skips to count too (see open questions).

## Thresholds and decay

These are starting values, labelled as such, to be tuned on real use, like the ranker's constants.

- A genre's **evidence** is the decayed sum of its outcomes: an Add counts +1, a Not for me −1, each multiplied by `0.5^(ageDays / 90)` (half-life 90 days).
- A **suggestion** to mute a genre needs: at least **5** Not for me outcomes on that genre, from **at least 3 distinct sessions**, and a decayed net of at most **−2.0**. An Add of the same genre counts +1 in the same decayed net, so it offsets a refusal; it does not veto the suggestion. Five recent refusals and one Add give a net of about −4, which still passes the gate. Nothing is suggested from a single session, so one bad evening cannot mute a genre.
- The gate has **no fixed window**: the decay is the window. Five refusals from three sessions, all 100 days old, decay to a net of about −2.3 and pass the gate. How long rows are kept is open question 4.
- A suggestion is **never a weight**. It is a row in the Muted Genres screen, offered once, with its evidence shown. The evidence line names the count and the date of the oldest counted outcome (for example "You passed on 5 horror picks, the oldest 100 days ago"). Dismissing it records that dismissal, so it does not return unless the evidence doubles. That holds on the device that holds the dismissal. If dismissals are stored per device, another device can show the suggestion again without doubled evidence; the guarantee holds across devices only if dismissals sync (open question 10).
- Suggestions to **like** a genre are out of scope. Adding a like would be inference, which CONTEXT forbids for the Taste Profile.
- The ranker is unchanged in this option. If a later option adjusts ranking, its term is capped at ±1.0, below `LIKED_GENRE` (1.5). That keeps one learned term from erasing a liked genre's bonus, but it does not order candidates: a liked candidate with a −1.0 term scores 0.5 from these two terms, and an otherwise equal unliked candidate with +1.0 scores 1.0. Guaranteeing that order would need a rule of its own, which is not decided.

## How the person sees and resets it

- Suggestions appear in **Settings > Muted Genres**, as a short list above the genre list. Each row names the genre, the evidence count and the window, and has **Mute** and **Not now** (the latter is the tombstone above). Nothing changes until Mute is tapped.
- Every Muted Genre already has an unmute control, so reversal exists without a new screen.
- There is **no** learned-weight screen, because there are no weights. The reset for suggestions is "Forget my picks", which marks the `pickOutcome` rows this device holds as deleted, clears the suggestion dismissals it holds, and writes the account's reset marker, which covers outcomes this device has not received ([Forgetting across devices](#forgetting-across-devices)). It sits next to Delete all data's explanation, not inside it. Where suggestion dismissals are stored is open question 10.
- Each Next Pick's reason text stays the existing one. A mute can make a title disappear; the Muted Genres screen names the genre, so the disappearance is explained.

## Forgetting across devices

Marking the rows a device holds as deleted is not enough: an outcome recorded offline on another device can arrive after the forget. The owner's decision (2027-01-02) is an account-wide **reset marker**, a synced "forgotten at" time. Any outcome recorded before it is ignored, whatever device it arrives from.

**Storage.** `pickForget`, one synced row per account, shaped like `mutedGenreChoice` (ADR 0036): no `deleted` column, because a marker is never removed. The forgotten-at time is the row's `updatedAtEpochMs`. The server table has one row per `user_id` with `updated_at_epoch_ms` and `server_seq`, and the same row-level security, trigger and paging index as the other single-owner tables.

**Rule.** An outcome counts only if it is not deleted and, where a marker exists, `decidedAtEpochMs` is later than the marker.

- Every reader applies the rule when it reads. The tables drain one after another, so an outcome can be applied before or after the marker that covers it.
- After all tables have drained, reconciliation marks covered rows as deleted, so the server copy and the export agree with what the person was told. Until then, the export writes a covered row as deleted.
- A second forget moves the marker later. On the server it never moves back: a strictly older write is discarded (ADR 0020), so two devices that forget offline converge on the later time. A fast device's own copy can move back: the server clamps its marker, and the next pull replaces the clean local copy with the lower value, which stops that device's clock from hiding later picks.

**Clocks.** `server_seq` cannot say what "before" means. It orders arrival: an old offline outcome pushed after the forget gets a higher value than the marker, and a forget made offline and pushed late gets a higher value than picks made after it. It is used only to deliver the marker, like any other row. "Before" compares two device clocks (ADR 0020), so the writes are kept monotonic where a device knows enough to do it:

- A new marker is `max(now, known marker + 1)`.
- A new outcome's `decidedAtEpochMs` is `max(now, known marker + 1)`. A slow device that holds the marker cannot record a pick that the marker covers.
- A tombstone's `updatedAtEpochMs` is `max(now, row's stamp + 1)`, so a slow device's forget is not discarded as stale. A row it does not hold gets no tombstone from it; the marker covers that row.
- The server's clamp (server time plus 60 seconds) applies to the marker because its time is `updatedAtEpochMs`. A separate time column would be unclamped, and one fast clock could hide every later pick.

**What clocks can still get wrong.** These are accepted by this design, not solved:

- An outcome recorded before the forget, on a device whose clock is ahead of the forgetting device's by more than the time between the two, still counts if the forgetting device had not received it. The server does not clamp `decidedAtEpochMs`.
- An outcome recorded after the forget is ignored if its device had not yet pulled the marker and its clock is behind by more than the time between the two.

A stricter rule would avoid clocks: each outcome records the marker its device held, and counts only if that is the current one. It would also ignore every pick made after the forget on a device that had not pulled the marker yet, which goes further than "recorded before it". It is not proposed.

**Delete all data.** It erases this device only (#645), so it must not write or push a marker.

- The eraser hard-deletes `pickForget` next to `pickOutcome`. The server keeps both, and signing in again downloads both, so a forget that had already synced still holds.
- A forget that had not synced before the erase is lost, because the erase signs out without pushing first. The account's outcomes come back at the next sign-in and count again, unless the person forgets again.
- `DiscardLocalData` on an account change deletes the local marker with the outcomes.
- Deleting the account on the server removes both.
- Restore keeps the later of the backup's marker and the local one, so an older backup does not revive forgotten picks. With no marker left on the device or the account (erased, never synced), a backup made before the forget brings them back.

Whether a marker made before the first sign-in, or before a library merge, should hide the target account's earlier outcomes is open question 12.

## Interaction with Muted Genres and Taste Profile

- **Muted Genres.** The only write path a suggestion has is an existing Muted Genre decision. ADR 0031's rule holds: muting narrows suggestions and never touches the library, progress or a Snoozed Title. The in-session "show muted" choice still lifts a mute for one session.
- **Taste Profile.** Untouched. No suggestion adds to it, because it is authored by the person and inference is forbidden there (CONTEXT). A genre both liked and refused gets the Muted Genre winner rule that already applies.
- **Triage and Discover.** A Not for me also excludes the title from the Discover deck (existing behaviour). The outcome table records it for learning only; it does not change the deck.

## Offline

Recording an outcome and computing suggestions add no network dependency: an outcome is written in the same transaction as its Not for me, and suggestions are computed from local rows when the Muted Genres screen opens. Add keeps its existing dependency: `DefaultNextPickActions.add` fetches the title's details (`metadata.details`) before it adds the collection entry, so an offline Add fails before any outcome is written. Not for me works offline. Genres come from the snapshot, not a catalogue lookup, so a refused title offline still counts toward the genres it has. A refusal whose genre names map to no known genre is still written but adds no genre evidence, offline or online; whether to store the unmapped names instead is not decided (#2063). (A catalogue lookup at suggestion time would fail offline and is rejected for that reason.)

## Sync, export, erase

- **Sync:** recommended **yes**, as user data (like `triageDecision` and `tasteProfile`), because a new phone with no outcomes would show no suggestions and a suggestion must not depend on which device made the picks. This waits on #644 (Muted Genres sync), since a suggestion that mutes on one device should mute on all of them.
- **Reset marker:** synced and exported with the outcomes ([Forgetting across devices](#forgetting-across-devices)). It is pulled like any other table; the rule is applied on read, so the pull order does not matter.
- **Export:** yes, with the tombstones, under a defaulted field on `MuvissDataExport` (the checked-in `backups/v1-export.json` fixture must still parse). `ExportShapeTest` pins the new name.
- **Delete all data:** `SqlDelightLocalDataEraser` deletes both tables outright, next to `triageDecision`. Hard, as the other user tables are, and local only.
- **Migration:** the new tables need a `N.sqm` and fixture. CLAUDE.md's "next free migration" line is stale (develop already has `30.sqm` to `33.sqm`); re-check at build time.

## Privacy text (draft, for `docs/PRIVACY.md` and the landing, en + es, only if it ships)

> When you add a Next Pick to your library or choose "Not for me", Muviss notes the pick's genres on your device, and on your sync account if you use sync. If you refuse several picks in one genre, Muviss may offer to mute that genre. It never mutes anything without your tap. Forgetting your picks marks each one deleted, but the deletion record keeps the title's ID, the time of the pick and its genres, and it is included in your data export. Muviss also keeps the time you last forgot your picks, on your device and on your sync account, so that older picks from your other devices are ignored. Delete all data removes these notes from this device; if you use sync, the copy on your sync account stays.

This needs the `docs/PRIVACY.md` sync paragraph to name the new tables, and the landing copy only when it ships (EPIC 51 rule: free feature, same PR).

## Testing (when built)

- Migration test: `N.sqm` produces the `N+1.db` fixture; `verifyMigrations` green.
- Shape tests: `ExportShapeTest`, `SyncChangeSetShapeTest` updated deliberately; a backup written before the change still restores.
- Erase test: Delete all data leaves zero `pickOutcome` and `pickForget` rows and no suggestion.
- Engine tests on `commonTest` with `underscore_case` names (CLAUDE.md, Kotlin/Native): decay half-life; the 5-outcome and 3-session gates; one session cannot suggest; an Add offsets a refusal and does not veto (five refusals plus one Add: suggested at net −4); an unmapped refusal adds no genre evidence; Not now and question skip write nothing.
- A soft-delete test: a "forget" tombstone is read as absent everywhere (`deleted = 0`).
- Reset marker tests with two devices: an unsynced older outcome arriving after the forget is ignored, in either apply order; a pick made after pulling the marker counts on a slow clock; two offline forgets keep the later time; Delete all data writes no marker, and signing in again still ignores the covered outcomes; restoring an older backup revives nothing while a marker exists.
- Compose test for the suggestion row in `jvmTest`; a golden for it.
- Six-target parity: the suggestion is shared code, but `AppGraphTest` must resolve the new binding in both orders.

## Options

1. **No learning, ever (ADR 0032 stands).** Zero hidden state, zero new storage, nothing to privacy-document. Loses adaptation; the rules stay as good as their constants.
2. **Explicit mute suggestions from a `pickOutcome` table (recommended, later).** Visible, reversible through existing screens, offline, new synced tables. Costs: two new synced tables (outcomes and the reset marker), #644 first, and a wording change in ADR 0032.
3. **Visible learned weights.** A per-genre adjustment shown on a "what Muviss has learned" screen with reset and per-genre off switches. Most adaptive; the screen must explain a number to a person who never chose it, and the ranker's constants would then need a second, personal set. Rejected for v1.5; reconsider only with real outcome data.
4. **A learned ranker (ML, on device or cloud).** Already covered by #404 and `docs/research/next-pick-ai.md`: a cloud ranker needs a key or a service, which breaks ADR 0032's offline, free rule. Out of scope here.

## Recommendation

Option 1 now, which is what v1 already does. When the owner wants adaptation, build Option 2 as a separate epic after #644, and amend ADR 0032 to allow an **outcome** log (not a pick log, and not weights). Revisit Option 3 only after a release of real Option 2 data, since no thresholds can be checked without it. This also means no analytics: the thresholds can only be tuned by reading the person's own table on their device, which the app cannot do for us.

## Open questions

1. **Genre or title?** Does Not for me mean "not this title" (current Skip) or "not this kind" (what suggestions assume)? Most refusals are probably title-level, and a genre suggestion over-reads them. The owner should decide before any build.
2. **Triage Skips.** Should Triage's own skips count? They are data-less today; counting them needs forward-only genre snapshots, so the history starts at the release, not at install.
3. **Sync of outcomes.** Synced (recommended) or per device like Muted Genres were until #644? A per-device table would make a new phone start with no evidence, which is arguably right: the evidence is about the device's picks. The reset-marker decision (open question 9) assumes synced outcomes; per-device outcomes would need no marker.
4. **Window and prune.** 90-day half-life, pruned after how long? Pruning a synced table needs a tombstone policy; a longer window keeps more evidence and more stored data.
5. **Exposure bias.** Add and Not for me are only observed on picks the ranker chose. A genre it never offers is never judged. Accepting that is reasonable for mute suggestions (the person is not asked about unseen genres) but it means a genre can be suppressed by the ranker's own choices. Is that acceptable?
6. **Analytics for tuning.** The thresholds above are guesses. Tuning needs aggregate, opt-in data that does not exist (#29 has no decision). Is "tune by inspection" acceptable for a post-v1 feature?
7. **Question skips.** Confirm they are not signals (the owner's list had "skip").
8. **Timing of the Taste Profile rule.** CONTEXT forbids inference into the Taste Profile. Does the owner want that rule restated for "suggestions" explicitly, so a future suggestion to *like* is not argued from it?
9. **Forget across devices.** Decided 2027-01-02: an account-wide reset marker ([Forgetting across devices](#forgetting-across-devices), #1933, #1934).
10. **Where suggestion dismissals live.** A dismissal needs a record so the suggestion does not return. The note names no table. Per-device storage (like Muted Genres until #644) would let the same suggestion return on another device; a synced table would be a third new table beside `pickOutcome` and `pickForget`. Sync, export and erase of dismissals follow the choice. Not decided; tracked in #2063.
11. **Genres on a forgotten outcome.** Forget marks the row deleted and leaves its genres in place, so the synced deletion record keeps them (the privacy draft says so). The alternative clears genres in the same write. A device that receives that write drops them, but an offline device keeps its local copy until it syncs, so the redaction reaches other devices only through sync. Not decided; tracked in #2063.
12. **A marker made before adoption or a merge.** The first sync of a database with no owner, and `MergeLocalDataIntoAccount`, upload local rows. A local marker would go with them and hide the target account's earlier outcomes. Is that wanted, or should neither upload it? Not decided; tracked in #2063.

## Domain terms (proposed, not yet in CONTEXT.md)

- **Pick Outcome**: an Add or a Not for me made from a Next Pick, with the genres it had and the session it came from. Kept for suggestions only; never a status, never a second Skip.
- **Reset Marker**: the account's one "forgotten at" time, written by "Forget my picks". Pick Outcomes recorded before it are ignored. Not a deletion, and never written by Delete all data.
- **Genre Suggestion**: a visible offer, on the Muted Genres screen, to mute a genre the person keeps refusing. It changes nothing until tapped. _Avoid_: learning, recommendation (CONTEXT already reserves that word for a model).

## Verified against

`docs/EPICS.md` EPIC 51 (lines 376-400, #405 in the sub-issue list); `CONTEXT.md` (Completion, Pick Session, Next Pick, Taste Profile, Muted Genre, Snooze, Skip); `docs/adr/0020`, `0023`, `0031`, `0032`, `0036`; `docs/SYNC.md` (sync cycle, Delete all data); `supabase/migrations/20260920000000_sync_server_seq.sql`; `docs/research/next-pick-ai.md`; `feature/nextpick/{domain,data}` (`PickRanker.kt`, `PickEngine.kt`, `PickCandidate.kt`, `NextPickActionsImpl.kt`, `TasteSignals.kt`, `CollectionSources.kt`, `PickSession.kt`); `feature/triage/ui/SkippedViewModel.kt`; `core/database` `.sq` files (`TriageDecision`, `TriageSnooze`, `CollectionEntry`, `TasteProfile`, `MutedGenre`, `MutedGenreChoice`); `feature/settings/data/SqlDelightLocalDataEraser.kt`; `core/sync/.../SyncChangeSet.kt`; `docs/PRIVACY.md`.
