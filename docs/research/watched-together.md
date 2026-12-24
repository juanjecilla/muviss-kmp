# "We watched this together": cross-ticking design

Issue #123. Follow-up to EPIC 41 (#118) and ADR 0022.

**Status: Proposed. Design only, no implementation.** ADR 0022 is not amended by this document and no ADR status changes. Everything below is a recommendation for the owner to accept, reject or amend. Written 2026-12-05 against `develop`.

## Verdict

Recommended: **option A.** A sender announces one joint viewing, on purpose, for one element (a movie or one episode). The recipient's device shows a prompt. Only the recipient's own tap writes their Play and their tick, through the ordinary local progress path. Nothing another account publishes is ever applied without that tap. Declining is silent and writes nothing. The feature ships only after co-watch is live (see Preconditions).

Before this can be built, one stated rule has to change. The Watch Pool definition in `CONTEXT.md` says watch history never leaves the device. A joint viewing discloses one Play (a title and a time) to one Companion. That is the real decision, and it is Question 1 below.

## Constraints that shape the design

- **RLS.** Every table's write policy is `auth.uid() = user_id`. One device cannot write another account's row, so the signal has to be a row the sender writes and the recipient's device reads and then acts on locally.
- **ADR 0005 and 0011.** Ticks (`episodeProgress.seen`) and Plays (`episodePlay`) are the stored truth. A wrong tick corrupts a count, and plays feed rewatch counts and the watch streak.
- **ADR 0022, invariant 1.** "A Companion's data is rendered, never applied." Any version of this feature has to amend that sentence. The amendment proposed here: *"rendered, or applied only by an explicit local confirmation of the person who owns the data."*
- **ADR 0022, invariant 3 and the Watch Pool.** `cowatch_pool_entry` is purpose-limited (no ticks, plays, ratings or notes). A joint viewing is a new, separately purpose-limited disclosure and is not a Pool entry.
- **ADR 0013.** A Play's identity is `episodeId@watchedAtEpochMs`, derived from the viewing, so the same viewing collapses rather than duplicates.
- **ADR 0015 and 0037.** The episode catalog is cache and is empty on upgraded installs until the app runs once. A tick on an unsaved title adds the title to the library.

## The model: publish a signal, apply locally

**Sender.** After watching, the user taps "We watched this together" on a movie or an episode. The app writes one outbound row for one Companion: a random signal id generated once, the element id, the sender's viewing time, and the nonce of the pairing it was sent under. It carries no rating, note, other ticks or title text. The sender's own progress does not change. The row syncs as an addressed row (see RLS).

**Recipient.** A pull stores the inbound row in a cache table, which has no dirty flag and is never pushed (the same shape as `companionPoolIn`). The inbound row becomes a **Joint Viewing Prompt** when all of these hold:

1. The companion link is accepted on both sides, and it is the link keyed by the signal's `user_id` in the device's `companionLink` (the other party, in either role). That table is not scoped to an account today: an account switch leaves it and the companion caches in place. Isolation is a precondition (#1932). The signal's `pairing_nonce` must equal the stored link's nonce, so a signal sent under an earlier pairing never prompts under a new one. The role decides what that nonce is matched against:
   - **Inviter role** (this account issued the code): the stored link's nonce matches a code this account issued (ADR 0022).
   - **Invitee role** (this account accepted the sender's code): the stored link's nonce is the code this account accepted. It is not a code this account issued, so the inviter-side rule does not apply.

   The nonce match is **not enforced today**: `recordIssuedInvite` stores nothing and `CompanionSyncer.applyLink` never compares nonces (#1887). It is a precondition of this feature, not an existing guard. Nonces must also be fresh: re-pairing must not restore a prior nonce from a reused code, or an old signal with the same `pairing_nonce` would match the new link. The link itself needs no schema change, because `companionLink` is already keyed by the other party's `user_id`.
2. The element is saved in the recipient's library (Question 4).
3. The element has aired on the recipient's device, using the local catalog and `EpisodeOrdering.airedBy`.
4. The recipient has not already seen the element. If they have, the prompt is hidden. A seen element that is watched again is Question 8.
5. The signal is inside the retention window and has not been dismissed on this device.

**Accept.** One call on `ProgressApi` ticks the single element and writes one Play. The Play uses the sender's `watchedAtEpochMs`. Both rows go in one transaction, and the snapshot raise from ADR 0037 runs inside it. This is a local write, so it works offline and syncs like any other tick. It must not use `markAllAiredSeen` or `markPreviousSeen`.

**Decline.** A per-device dismissal keyed by signal id. Nothing else is written, and nothing is sent back to the sender.

**Why the sender's timestamp.** With the id derived from the viewing, the recipient's Play lands at the moment the two people watched, so "in March" and the streak are right. Accepting the same signal twice, or re-pulling it, produces the same id, so the write is an idempotent `INSERT OR REPLACE`. Choosing the accept time instead would misdate the Play and break that idempotency.

## Consent: per event, not per pairing

| Option | What it means | Verdict |
|---|---|---|
| **A1. Per-event announce, per-event confirm** | The sender taps to announce each viewing. The recipient taps to accept each prompt. | **Recommended.** Two deliberate taps, nothing automatic. |
| A2. Standing auto-announce of every tick | Every tick by the sender becomes a disclosed Play. | Rejected. Turns the sender's whole watch history into a signal stream. The Watch Pool rule exists to prevent exactly that. |
| A3. Standing auto-accept per pairing | Accepted pairings apply joint viewings without a tap. | Rejected. Breaks the "never auto-apply" rule and makes a mis-tap a count. |
| A4. Recipient-side switch "Companions may send joint viewings" | A per-device switch that hides all prompts. | Complementary to A1. Per device, like co-watch's other switches (ADR 0036). Default needs a decision (Question 3). |

## Accept, decline, undo

- **Accept** writes the tick and the Play in one transaction.
- **Undo** uses the ADR 0037 pattern. The snackbar reverses exactly what the accept wrote: the Play is soft-deleted, and the tick is cleared only if the accept created it. If a later progress write touched the element, Undo releases its claim and keeps the other changes.
- **Undo dismisses the signal** (recommended, Question 5). Otherwise the prompt would return straight after the user changed their mind.
- **Re-accept** after a soft-deleted play requires the upsert to write `deleted = 0` deliberately, and every read must still filter `deleted = 0` (CLAUDE.md, ADR 0011).
- **Dismissal** stays per device and is never synced (Question 11). Another device may show the prompt until its own sync brings in the seen tick, and then it hides.

## Rewatches and episodePlay ids

- An accept on an element the recipient has already seen is **not a prompt** in the default design. Showing it would hide a Rewatch behind a tick the user did not make (Question 8).
- If Question 8 is answered "yes", the accept writes a Play with the sender's time, which is a Rewatch for the recipient (ADR 0012). The Rewatch is derived, never stored.
- Two joint viewings of one element have different timestamps and therefore different ids, but they survive as two Plays only when their timestamps are more than 5 minutes apart. Sync's `RemoteApplier.mergeDuplicatePlays` (`MERGE_WINDOW_MS`) groups the live plays of one element and tombstones any play within 5 minutes of the previous kept one, whatever its source. So two joint viewings 4 minutes apart, or a joint viewing within 5 minutes of the recipient's own Play, collapse into one Play after sync.
- This is accepted, not exempted. It is the ADR 0013 rule applied unchanged: a viewing that close counts as one. A joint viewing gets no special case, and the streak test in Preconditions must use spaced timestamps.

## Unaired episodes

- A prompt needs the element to have aired on the **recipient's** device. The sender's announce is also refused for an unaired element, but the recipient's catalog is the one that counts for ticks.
- If the recipient has no catalog rows (the upgrade case, ADR 0015), the prompt waits. It is not an error.
- Only single elements are offered. A bulk "caught up together" would have to pass `EpisodeOrdering.airedBy` for every element, and it would widen the disclosure. Question 2 asks whether to defer it.
- For movies, the existing movie-tick path checks no date. `SetMovieWatchedUseCase` passes the movie as its own aired set, so the movie is always "aired". A joint-viewing prompt for a movie therefore needs its own rule: the recipient's device holds a release date for the movie, and that date is on or before today. The SQLDelight schema has no movie release-date field today, so this is a precondition (see Preconditions) and Question 12. If the date is missing, the prompt waits, as it does for an empty episode catalog.

## Offline, ordering, staleness

- There is no push channel (ADR 0022, #121). A prompt appears only after the recipient's device pulls. The UI labels it "as of last sync" and does not pretend otherwise.
- The sender offline: the outbound row stays dirty and goes out on the next cycle. Whether a queued announcement is dropped when its pairing is revoked, including from another device, is **not decided** (#1932).
- A signal that arrives after the recipient has watched the element alone is hidden, because the element is already seen.
- A signal older than the retention window is hidden. The sender's device or a later pull never resurrects it.
- An accept needs no network. It syncs as a normal tick. The accept write transaction re-checks every prompt condition against what the device holds now (nonce match, link accepted on both sides and not revoked, signal inside the retention window, element saved, aired, not seen), not only the conditions that showed the prompt. A successful write is ordinary recipient progress and survives a later unlink. The one gap is an unlink the device has not pulled yet. Accept then rests on last-synced link state, which is Question 12.
- Pull ordering uses the server-assigned `server_seq` (ADR 0020). No client clock decides what is new.

## Duplicates

- The signal id is random, so it reveals neither the element nor the time, and the tombstone can keep it. A random id per write does not dedupe a double tap. How a double tap is deduplicated is **not decided**. Candidates are a local unique key on (companion, element, viewing time) written with `INSERT OR IGNORE`, and a disabled button until the write lands.
- The recipient shows one prompt per (sender, element, time). Two prompts for one element collapse once one is accepted, because the element is then seen.
- Pairwise only. Groups of more than two are #120 and are not affected.

## Unpairing

- Unlinking is the existing soft unlink (ADR 0022, `companionLink`).
- The sender's outbound joint-viewing rows are soft-deleted, and the tombstones are pushed. A soft delete alone does not remove the server copy: the row keeps its payload with `deleted = true`, and the addressee's SELECT policy still returns it. So the tombstone is **redacting**. In the same push it nulls `element_id`, `media_id` and `watched_at_epoch_ms`. The server keeps `signal_id`, the owner ids, `published_at_epoch_ms`, the created and updated timestamps, `deleted` and `server_seq`. The pull needs these to propagate the deletion. So the publication time stays readable after the cutoff (#1932). Those payload columns must therefore be nullable. Whether the server applies a redaction is **not verified**: the last-write-wins trigger can discard an older write and still return success. Not decided, tracked in #1932.
- The recipient deletes that companion's cached joint-viewing rows when the unlink is pulled, and pending prompts disappear then. Until that pull the device cannot know of the unlink, so a cached prompt can stay available and can be accepted offline. Question 12 decides whether that is acceptable (see Offline).
- **Confirmed ticks and Plays stay.** They are the recipient's own data, and an unlink cannot claw them back. That is the same reason ADR 0022 rejected full library replication. The privacy text must say so.
- The pull refuses nothing on link state. Every joint-viewing row is cached, whether its link is pending or revoked, and condition 1 gates it at prompt time. A row under a revoked link is removed by the next unlink pull or by reconciliation by absence. Because nothing is refused, the cursor never skips a signal.

## Account deletion

- Deleting the **sender's** account cascades every `cowatch_*` row where they are `user_id` or `recipient_id`, because both foreign keys cascade (as in migration `20260921000000`). The recipient's pending prompts for that sender then have no server copy.
- **Gap, to verify before implementing:** a cascade sends no tombstone. The current cache rule removes a row only when a *pulled tombstone* arrives (`deleteIn` in `CompanionPool.sq`, `CompanionSyncer.kt` line 155). So a cached row for a deleted companion may stay on the recipient's device indefinitely. Cache reconciliation has to drop rows that are *absent* from a complete pull, not only rows that are tombstoned. The same fix applies to `companionPoolIn`. Filed as #1341.
- Deleting the **recipient's** account removes their ticks with their data. The sender's outbound rows addressed to them cascade away.
- "Delete all data" (ADR 0020, local) clears the cache tables as well.

## RLS and retention

- New table, proposed `cowatch_joint_viewing`. Use the **split** policies from migration `20261017000000` from day one: one `select` for author or addressee, and `insert`, `update` and `delete` for the author only. Do not repeat the `for all` shape that #129 had to fix.
- Columns: `user_id`, `recipient_id`, `signal_id` (random, reveals neither element nor time), `pairing_nonce` (the pairing the signal was sent under), `media_id`, `element_id` (the episode id, or the movie's synthetic id), `watched_at_epoch_ms`, `published_at_epoch_ms` (set once on insert by a server trigger from the server clock, so a sender's clock cannot extend the window), `created_at_epoch_ms`, `updated_at_epoch_ms`, `deleted`, `server_seq`. **No title, poster, genre or provider.** The recipient looks up the title in their own library, which is why Question 4 matters for the wire format too.
- pgTAP cases in `supabase/tests/database/`: the addressee reads; the addressee cannot insert, update or delete the author's row; a third account reads nothing. Then `scripts/sync/verify-rls.sh` against the hosted project with three accounts, as #129 did.
- **Known limit.** The insert policy checks only the author, as the existing `cowatch_*` policies do. A modified client could therefore address a row to an account it has no link with, and that reader is bounded by age only. Accepting this is part of Question 13.
- **The SELECT policy must enforce the cutoff.** The split policies above check neither the link's state nor the row's age, and the addressee's read covers soft-deleted rows. Hiding a prompt or syncing a soft delete therefore does not end database read access. Before activation, one of two options must ship, and both need an age bound:
  - **(a) Age bound plus redaction.** The addressee's read also bounds `published_at_epoch_ms` by 30 days, as a flat clause with no subquery. A sender's clock cannot move that window. Redaction on tombstone (see Unlinking) applies once the sender's device syncs it, and redaction alone leaves reads open until then, so the age bound is what caps exposure. Fully redacted tombstones (element and watched time null) pass the bound, so deletion still reaches the addressee. They carry no title, element or viewing time. The publication time remains.
  - **(b) Mutual-link check.** The addressee's read also requires the mutual active `cowatch_link`, plus the age bound. This is a cross-table policy, which ADR 0022 invariant 4 forbids. It is only an option after the owner amends invariant 4 and states the access-control tradeoff. The pull cursor advances past rows the check hides, and no replay is designed yet (#1932).

  Neither option revokes reads at unlink without the sender's write reaching the server. Only the age bound is sender-independent. Question 13 chooses. This extends an existing Watch Pool limitation to viewing history, which the base contract does not publish.
- **Retention.** Proposed: 30 days, applied on read (the recipient ignores older signals), and by the sender's device, which soft-deletes and redacts its own old joint-viewing rows on sync. Residual risk: a sender who never syncs again leaves their rows in place, and their device cannot run that cleanup. The server-side cutoff above is what closes that gap. Whether the hosted project can run a scheduled expiry was **not verified**. The repo contains only the `discard_stale_write()` trigger and no scheduled jobs (ADR 0022 records that there are no edge functions).

## Privacy text

- What a joint viewing discloses, to one Companion only: that the sender watched one named element at one time, and chose to announce it. Nothing else: no ticks beyond it, no rating, no note, no other Play.
- Amend in the same change that ships it: `docs/PRIVACY.md`, `docs/store/DATA_SAFETY.md`, `docs/store/LISTING.md` (the co-watch paragraph and the "No social features" line), `CONTEXT.md`'s Watch Pool entry, and ADR 0022's invariants 1 and 3.
- Co-watch is paid (ADR 0018), so the landing does not change (CLAUDE.md). The Play listing changes only if the description of what the app does changes.

## Domain terms to add to CONTEXT.md

- **Joint Viewing.** One Play the user chooses to announce to one Companion as watched together. It carries one element and one time, and nothing else. It is the only Play that leaves the device.
- **Joint Viewing Prompt.** The recipient's rendering of a Joint Viewing. It is offered and never applied. Accepting it writes a Play and a tick that belong to the recipient.
- Avoid: "cross-tick", "shared watch", "sync watch".
- Amend **Watch Pool**: "watch history, ticks, ratings and notes never do" becomes "apart from a Joint Viewing the user chooses to announce".

## Options

1. **A. Announce, then confirm (recommended).** Preserves invariant 1 with an amendment. Costs a disclosure of one Play per announced viewing, and two taps.
2. **B. Auto-apply on receipt.** Rejected. Breaks invariant 1 and ADR 0005. A mis-tap by the other person becomes the recipient's count.
3. **C. A co-owned "watched" state.** Rejected by ADR 0022: whole-row last-write-wins plus two writers.
4. **D. Acknowledge only, no tick and no Play.** Lower risk to counts and streaks. Still discloses the viewing, so it removes the write but not the disclosure. Value is low because the user still has to tick.
5. **E. Announce the element without the time.** Smaller disclosure. The recipient's Play then needs their accept time, which misdates the Play and loses idempotency. Only worth choosing if Question 1 is answered "no, but only just".
6. **Granularity.** Single elements (recommended) versus whole-season or whole-show bulk. Bulk is rejected for v1 because it reopens the aired-only and `seen <= aired` trap (CLAUDE.md) and widens the disclosure.

## Open questions for the owner

1. **Blocker.** Accept that a joint viewing discloses one Play (title and time) to one Companion, and amend `CONTEXT.md`'s Watch Pool rule to say so?
2. Single elements only for v1 (movies and single episodes), or defer bulk?
3. Recipient-side switch to hide all prompts: include it, and what is its default?
4. Prompts only for titles already saved? This keeps titles off the wire. The alternative is ADR 0037's add-on-tick.
5. Does Undo dismiss the signal (recommended) or return it to pending?
6. Decline silent (recommended), or should the sender see "not confirmed"? The second needs a recipient-to-sender row, a new table and a new policy.
7. Retention window (30 days proposed), and can the hosted project expire rows server-side? Not verified.
8. A joint viewing of an already-seen element: count as a Rewatch and say "watched again together", or hide it (recommended for v1)?
9. Does the sender keep any local "with whom" record? Recommended no: the Play itself is unchanged.
10. ADR: a new ADR (proposed number to be claimed when the branch opens, per AGENTS.md) plus an ADR 0022 amendment line, or an in-place amendment of ADR 0022?
11. Dismissal per device (recommended) or synced?
12. Offline accept of a cached prompt after a remote unlink the device has not pulled yet: is last-synced link state enough authority, or must accept refuse until a pull has run? Which stored movie date does the recipient check (Unaired episodes)?
13. Server-side cutoff: approve option (a), the age bound plus redaction, which keeps the flat-policy contract of invariant 4? Or approve option (b), the mutual-link check, which needs an invariant 4 amendment and a recorded tradeoff? Neither revokes at unlink until the sender's write arrives. Recommended: (a).

## Preconditions

- **EPIC 41 (#118) shipped** on real sync: Companion Link, Watch Pool and Shortlist running. Co-watch is blocked on EPIC 32 (#75), so there are no two entitled accounts until then.
- **Entitlement gate on the companion path.** `EntitlementGate` must apply to companion sync. The `sync_until` gate for the companion syncer is in flight in #1112. The new table needs the same server-side `sync_until` check on reads and writes (the pattern in `20261126000100_sync_requires_entitlement.sql`), verified with denied reads and writes before activation.
- **The #129 RLS pattern** for the new table: split policies, a pgTAP suite and a live `verify-rls.sh` run.
- **Cache reconciliation by absence** for `companionPoolIn` and the new cache table (see Account deletion).
- **Nonce match enforced** in `recordIssuedInvite` and `applyLink` (#1887). Until then no inbound row can be a prompt.
- **Movie release date** held on the recipient's device, or a decided alternative (Unaired episodes, Question 12).
- **Server-side access cutoff** in the addressee's read, with an age bound in both options and redaction on tombstone, in the table's first migration. The mutual-link check also needs an invariant 4 amendment (Question 13).
- **Streak test with spaced timestamps.** A joint viewing within 5 minutes of another Play of the same element collapses under `mergeDuplicatePlays` (see Duplicates).
- **A progress write that takes an explicit element and an explicit Play time**, sharing ADR 0037's snackbar undo. Verify whether the existing tick API already takes a timestamp before assuming it does.
- **Migrations.** A local `.sqm` for the cache and outbound tables. The highest `.sqm` on `develop` is 33; re-check the next free number when the branch opens. CLAUDE.md's "next free is 30.sqm" is stale (#1342). A Supabase migration after `20261126000200`.
- **Privacy documents amended** in the same change.
- **Tests.** The #123 "done" criterion: a dismissed prompt leaves the Play and streak counts unchanged. Add the `AtomicTickTest`-style rollback test for accept, and a `FakeSupabaseServer` case for the addressed rows. Add a case where a signal is pulled before its link is accepted and shows once the link is accepted. Add a re-pairing case where an old signal stays on the server and does not prompt under the new link.

## Done criteria, from #123

- Prompt exists and is opt-in per event: covered by A1 and the recipient switch (Question 3).
- ADR 0022 invariant 1 amended to "rendered, or applied only by an explicit local confirmation": proposed wording above, to be applied with the feature.
- Play and streak counts unaffected by a dismissed prompt: a required test, listed under Preconditions.
