# "We watched this together": cross-ticking design

Issue #123. Follow-up to EPIC 41 (#118) and ADR 0022.

**Status: Accepted (2027-01-02), not built.** The owner accepted option A and the disclosure it needs (Question 1). `CONTEXT.md` and ADR 0022 are amended to match. Nothing is implemented until sync has launched. Some questions are still the owner's: see Questions for the owner. Written 2026-12-05 against `develop`; the sync side (#1932) was designed on 2027-01-02.

## Verdict

Accepted: **option A.** A sender announces one joint viewing, on purpose, for one element (a movie or one episode). The recipient's device shows a prompt. Only the recipient's own tap writes their Play and their tick, through the ordinary local progress path. Nothing another account publishes is ever applied without that tap. Declining is silent and writes nothing. The feature ships only after co-watch is live (see Preconditions).

It changes one stated rule. The Watch Pool definition in `CONTEXT.md` said watch history never leaves the device. A joint viewing discloses one Play (a title and a time) to one Companion. The owner accepted that, and the rule now names this one exception.

## Constraints that shape the design

- **RLS.** Every table's write policy is `auth.uid() = user_id`. One device cannot write another account's row, so the signal has to be a row the sender writes and the recipient's device reads and then acts on locally.
- **ADR 0005 and 0011.** Ticks (`episodeProgress.seen`) and Plays (`episodePlay`) are the stored truth. A wrong tick corrupts a count, and plays feed rewatch counts and the watch streak.
- **ADR 0022, invariant 1.** It said "A Companion's data is rendered, never applied." It now reads *"rendered, or applied only by an explicit local confirmation of the person who owns the data."*
- **ADR 0022, invariant 3 and the Watch Pool.** `cowatch_pool_entry` is purpose-limited (no ticks, plays, ratings or notes). A joint viewing is a new, separately purpose-limited disclosure and is not a Pool entry.
- **ADR 0013.** A Play's identity is `episodeId@watchedAtEpochMs`, derived from the viewing, so the same viewing collapses rather than duplicates.
- **ADR 0015 and 0037.** The episode catalog is cache and is empty on upgraded installs until the app runs once. A tick on an unsaved title adds the title to the library.

## The model: publish a signal, apply locally

**Sender.** After watching, the user taps "We watched this together" on a movie or an episode. The app writes one outbound row for one Companion: a random signal id generated once, the element id, the time of the sender's own Play, and the nonce of the pairing it was sent under. An announcement always refers to a Play the sender already has, and it is offered only while the pairing is current (see Pairing). It carries no rating, note, other ticks or title text. The sender's own progress does not change. The row syncs as an addressed row (see RLS).

**Recipient.** Each co-watch cycle stores the inbound rows in a cache table, which has no dirty flag and is never pushed (see The sync cycle). The inbound row becomes a **Joint Viewing Prompt** when all of these hold:

1. The pairing with the signal's sender is current, and the signal's `pairing_nonce` is that pairing's nonce (see Pairing). A signal sent under an earlier pairing therefore never prompts under a new one.
2. The element is saved in the recipient's library (Question 4).
3. The element has aired on the recipient's device, using the local catalog and `EpisodeOrdering.airedBy`.
4. The recipient has not already seen the element. If they have, the prompt is hidden. A seen element that is watched again is Question 8.
5. The signal is inside the retention window, and this viewing has not been dismissed on this device.

**Accept.** One call on `ProgressApi` ticks the single element and writes one Play. The Play uses the sender's `watchedAtEpochMs`. Both rows go in one transaction, and the snapshot raise from ADR 0037 runs inside it. This is a local write, so it works offline and syncs like any other tick. It must not use `markAllAiredSeen` or `markPreviousSeen`.

**Decline.** A per-device dismissal, keyed by the viewing: (sender, element, viewing time). Not by signal id, because one viewing can arrive under two ids (see Duplicates). Nothing else is written, and nothing is sent back to the sender.

**Why the sender's timestamp.** With the id derived from the viewing, the recipient's Play lands at the moment the two people watched, so "in March" and the streak are right. Accepting the same signal twice, or re-pulling it, produces the same id, so the write is an idempotent `INSERT OR REPLACE`. Choosing the accept time instead would misdate the Play and break that idempotency.

## Pairing

A nonce names one pairing. The random half of the invite code is already on both halves of the link, so no new identity is needed.

- **Current pairing.** Both halves are accepted, neither is revoked, and both carry the same nonce. Only then can a user announce, and only then can a signal with that nonce prompt.
- **The device keeps both nonces.** It stores the Companion's nonce next to `remoteState`, as cache. Today it drops it, so a Companion who unlinks and accepts a new code leaves two halves with different nonces that still read as active (#2070).
- **Different nonces mean the pairing waits.** The user is asked to confirm again, and confirming writes the Companion's nonce into their own half. If both confirm at the same moment the nonces swap, and one more confirmation settles it.
- **A nonce is not used twice in a row.** Accepting a code whose nonce this account's own revoked half already carries is refused, and the person asks for a new code. Older codes are not remembered. A signal from a pairing further back was redacted when that pairing ended, and is unreadable after 30 days in any case.
- **All of an account's devices must agree on its own half.** Today only the device that wrote it knows it (#2069). Without that fix, a second device cannot tell that its account unlinked.
- **An unlink must not lose to a clock.** The link table keeps `discard_stale_write()`, because a link is edited and can be made again. So an unlink from a slow device can be dropped with a 2xx, and the pull that #2069 adds would then undo it locally. Two rules prevent that, and #2069 carries them. A link write is stamped later than the row it changes (`max(now, stamp + 1)`, as #1744 does for the library). And an unlink counts as sent only when the server returns the row revoked. If it returns anything else, the device stamps the unlink later than that row and sends it again.

This is not the check #1887 found missing. That one asks whether this account *issued* the code. It guards against unsolicited links, needs a store that all of an account's devices read, and is tracked in #1913. A joint viewing does not need it: a stranger's half is never accepted on this side, so the pairing is never current.

## The sync cycle

Two rules make most of the sync problems disappear:

- **A signal is written once and can only be withdrawn.** It has two states, announced and withdrawn, and never goes back. There is no edit, so there is no contest between edits for last-write-wins to settle.
- **The table has no pull cursor.** Retention keeps it to 30 days of deliberate taps, so each cycle reads all of it. A row the read does not return is gone.

Joint viewings are a step of the co-watch cycle and use its gates: the co-watch switch, the session, the library's owner and the `sync_until` grant. In order:

1. **Push** link changes, pool changes and withdrawals, as today. A withdrawal never waits for a read.
2. **Pull** links and pools, as today. The device now knows the latest state of every pairing, its account's own half included.
3. **Read this account's own live signals**, and bring the outbound table in line. A signal another of its devices announced is added, clean. A clean local row the server no longer has live is deleted. Unsent rows are kept.
4. **Withdraw** every signal, sent or queued, whose pairing is no longer current or whose 30 days are up. A queued one counts from the moment it was announced. A pairing that only waits for a confirmation (the nonces differ, neither half is revoked) blocks sending but withdraws nothing until it is settled.
5. **Push** those withdrawals, then the new announcements.
6. **Read the signals addressed to this account** from Companions whose link is not revoked, and replace the inbound cache with those that carry the nonce of either half of that link. A pairing that is still waiting keeps its signals, hidden. With no such link, no request is made and the cache is emptied.

Each read pages by `server_seq` from the beginning until an empty page, as every pull does (ADR 0020). It is applied in one transaction, and only when it is **complete**: every page arrived, the same account is still signed in, and the grant is still live with the margin #1824 uses. A read without a grant answers `200 []`, which looks exactly like "everything was withdrawn". An incomplete read changes nothing.

The cost is two small requests per cycle, plus an empty page for each.

## Consent: per event, not per pairing

| Option | What it means | Verdict |
|---|---|---|
| **A1. Per-event announce, per-event confirm** | The sender taps to announce each viewing. The recipient taps to accept each prompt. | **Accepted.** Two deliberate taps, nothing automatic. |
| A2. Standing auto-announce of every tick | Every tick by the sender becomes a disclosed Play. | Rejected. Turns the sender's whole watch history into a signal stream. The Watch Pool rule exists to prevent exactly that. |
| A3. Standing auto-accept per pairing | Accepted pairings apply joint viewings without a tap. | Rejected. Breaks the "never auto-apply" rule and makes a mis-tap a count. |
| A4. Recipient-side switch "Companions may send joint viewings" | A per-device switch that hides all prompts. | Complementary to A1. Per device, like co-watch's other switches (ADR 0036). Default needs a decision (Question 3). |

## Accept, decline, undo

- **Accept** writes the tick and the Play in one transaction.
- **Undo** uses the ADR 0037 pattern. The snackbar reverses exactly what the accept wrote: the Play is soft-deleted, and the tick is cleared only if the accept created it. If a later progress write touched the element, Undo releases its claim and keeps the other changes.
- **Undo dismisses the signal** (Question 5). Otherwise the prompt would return straight after the user changed their mind.
- **Re-accept** after a soft-deleted play requires the upsert to write `deleted = 0` deliberately, and every read must still filter `deleted = 0` (CLAUDE.md, ADR 0011).
- **Dismissal** stays per device and is never synced (Question 11). Another device may show the prompt until its own sync brings in the seen tick, and then it hides. A reinstall forgets dismissals, so a declined prompt can come back while its signal is under 30 days old.

## Rewatches and episodePlay ids

- An accept on an element the recipient has already seen is **not a prompt** in the default design. Showing it would hide a Rewatch behind a tick the user did not make (Question 8).
- If Question 8 is answered "yes", the accept writes a Play with the sender's time, which is a Rewatch for the recipient (ADR 0012). The Rewatch is derived, never stored.
- Two joint viewings of one element have different timestamps and therefore different ids, but they survive as two Plays only when their timestamps are more than 5 minutes apart. Sync's `RemoteApplier.mergeDuplicatePlays` (`MERGE_WINDOW_MS`) groups the live plays of one element and tombstones any play within 5 minutes of the previous kept one, whatever its source. So two joint viewings 4 minutes apart, or a joint viewing within 5 minutes of the recipient's own Play, collapse into one Play after sync.
- This is accepted, not exempted. It is the ADR 0013 rule applied unchanged: a viewing that close counts as one. A joint viewing gets no special case, and the streak test in Preconditions must use spaced timestamps.

## Unaired episodes

- A prompt needs the element to have aired on the **recipient's** device. The sender's announce is also refused for an unaired element, but the recipient's catalog is the one that counts for ticks.
- If the recipient has no catalog rows (the upgrade case, ADR 0015), the prompt waits. It is not an error.
- Only single elements are offered. A bulk "caught up together" would have to pass `EpisodeOrdering.airedBy` for every element, and it would widen the disclosure. It is deferred (Question 2).
- For movies, the existing movie-tick path checks no date. `SetMovieWatchedUseCase` passes the movie as its own aired set, so the movie is always "aired". A joint-viewing prompt for a movie therefore needs its own rule: the recipient's device holds a release date for the movie, and that date is on or before today. The SQLDelight schema has no movie release-date field today, so this is a precondition (see Preconditions) and Question 12. If the date is missing, the prompt waits, as it does for an empty episode catalog.

## Offline, ordering, staleness

- There is no push channel (ADR 0022, #121). A prompt appears only after the recipient's device pulls. The UI labels it "as of last sync" and does not pretend otherwise.
- The sender offline: the outbound row stays dirty and goes out on the next cycle. If its pairing ends first, on this or another device, it is withdrawn instead of sent (see Unpairing).
- A signal that arrives after the recipient has watched the element alone is hidden, because the element is already seen.
- A signal older than the retention window is hidden, by the device's clock while offline and by the server on the next read.
- An accept needs no network. It syncs as a normal tick. The accept write transaction re-checks every prompt condition against what the device holds now (pairing current and its nonce matched, signal inside the retention window, element saved, aired, not seen), not only the conditions that showed the prompt. A successful write is ordinary recipient progress and survives a later unlink. The one gap is an unlink the device has not pulled yet. Accept then rests on last-synced link state, which is Question 12.
- **Commit order.** ADR 0020 accepts that a sequence value can become visible behind a cursor that already passed it. There is no cursor here, so a signal missed that way is in the next cycle's read.
- **Cursor resets, reinstalls.** Nothing to reset, for the same reason. Links are pulled before the signals, and a revoked half stays on the server with its nonce. So a fresh install knows which pairings ended before it stores any signal, and an old pairing's rows are not cached again.

## Duplicates

- **Double tap.** An announcement refers to an existing Play, so two taps carry the same viewing time. The outbound table has a unique index on (companion, pairing nonce, element, viewing time) over its live rows, and the announce is an `INSERT OR IGNORE`. The second tap finds the row and reports "already announced". A disabled button is a courtesy on top, not the mechanism. The index covers live rows only, so a withdrawn announcement can be made again. The nonce is in it so that a row left from an ended pairing cannot swallow an announcement under the new one.
- **Two devices of one sender** can announce the same Play while offline, under two random ids. When step 3 finds both under one pairing, it keeps the lower id and stores the other as withdrawn, in one transaction, so the index never sees two live rows. Every device picks the same one.
- **The recipient** shows one prompt per (sender, element, viewing time), and dismisses by the same key. So a second id for the same viewing never brings a declined prompt back.
- The signal id is random, so it reveals neither the element nor the time. An id derived from the viewing would remove duplicates by itself, but it could be guessed by hashing candidate titles and times.
- Two prompts for one element at different times collapse once one is accepted, because the element is then seen.
- Pairwise only. Groups of more than two are #120 and are not affected.

## Unpairing

- Unlinking is the existing soft unlink (ADR 0022, `companionLink`). In the same transaction this device withdraws every signal it holds for that Companion, sent or queued, and deletes that Companion's cached signals.
- **Withdrawing** sets `deleted` and removes the element, the media id, the viewing time and the nonce, on the device and on the server. It cannot be lost to a clock: see The write trigger.
- **Another device of the same account.** One that was offline may hold queued announcements from the ended pairing. It pulls links before it sends, sees the unlink or the new nonce, and withdraws them (steps 2, 4 and 5).
- **The remaining race.** An unlink can land between that device's pull and its push. The signal then reaches the server after the unlink. The next cycle of any of the sender's devices withdraws it (steps 3 and 4). Until then the recipient's app never shows it, because the pairing has ended. A modified client could read it, for 30 days at most.
- **The Companion unlinks.** The sender's device withdraws its signals once it has pulled that.
- **The recipient's cache** loses an ended pairing's signals at the recipient's own unlink, or in the next cycle after the sender's. This does not wait for the sender to clean up: a signal whose nonce is on neither half of a live link is not stored. Until the unlink is pulled, a cached prompt stays available and can be accepted offline. Question 12 decides whether that is acceptable.
- **Pairing again.** Signals of the new pairing carry its nonce, and are kept even if they arrive before this side has confirmed. Old ones carry the old nonce and never return.
- **Why this differs from the pool.** #1952 keeps an unlinked Companion's titles stored but hidden, because a pool is sent as changes and a new link would start empty. A joint viewing belongs to one pairing and is read whole every cycle, so nothing is gained by keeping it.
- **Confirmed ticks and Plays stay.** They are the recipient's own data, and an unlink cannot claw them back. That is the same reason ADR 0022 rejected full library replication. The privacy text must say so.

## Account deletion and account changes

- Deleting the **sender's** account cascades every `cowatch_*` row where they are `user_id` or `recipient_id`, because both foreign keys cascade (as in migration `20260921000000`). No tombstone is sent, and none is needed: the next complete read does not return the rows, so the cached prompts go. A signal still queued for that account is refused by the foreign key. It is sent again per recipient and then dropped, as #1740 does for links and pools, so it cannot block the other Companions. The same gap for the link and pool caches is #1341, and #1740 (open) fixes it with a weekly complete pull.
- Deleting the **recipient's** account removes their ticks with their data. The sender's outbound rows addressed to them cascade away.
- **Another account on this device.** `companionLink` and the companion caches do not record which account wrote them, and on `develop` they survive an account change. So they are **cleared, not scoped**: the outbound table, the inbound cache and the dismissals are deleted in the same transaction that changes the library's owner, for both choices:
  - "Replace with this account" already does this for links and pools in #1705 (open).
  - "Add this device's library" does it in #1834 (open, owner decision of 2026-12-23).
  - While the choice is pending, co-watch reads are empty and no cycle runs (#1809, #1506, both open).

  Plays already accepted are ordinary library data and follow the library.
- **Cost.** A withdrawal the previous account had not sent is lost with the rows, as an unsent unlink already is in #1834. That account's other devices, or its next sign-in, withdraw the signal only if the unlink itself had reached the server. Otherwise the 30 days end it.
- Signing out and back in to the same account keeps everything.
- "Delete all data" and deleting the account from the app clear the three tables as well (`SqlDelightLocalDataEraser`).

## RLS and retention

- **Table**, proposed `cowatch_joint_viewing`, primary key (`user_id`, `signal_id`). Columns: `user_id`, `recipient_id`, `signal_id` (random), `pairing_nonce`, `media_id`, `element_id` (the episode id, or the movie's synthetic id), `watched_at_epoch_ms`, `published_at_epoch_ms`, `deleted`, `server_seq`. The nonce, the two ids and the viewing time are nullable, for withdrawn rows. **No title, poster, genre or provider.** The recipient looks up the title in their own library, which is why Question 4 matters for the wire format too. There is no `created_at` or `updated_at`: nothing compares them.
- **Policies.** Split per command, as in migration `20261017000000`, and each with the `sync_until` check of `20261126000100`. Do not repeat the `for all` shape that #129 had to fix.
  - `select`: `auth.uid() = user_id or (auth.uid() = recipient_id and not deleted and published_at_epoch_ms > <now minus 30 days>)`.
  - `insert` and `update`: the author only.
  - No `delete` policy or grant. A row deleted and inserted again would start a new 30 days.
- **Flat.** Every term is `auth.uid()`, the token, the clock or a column of the row itself, so invariant 4 holds.
- **The cutoff is on the addressee's side only.** On the author's side it would stop the author from withdrawing an old row.
- **No receipt.** A withdrawn or expired row is not readable by the addressee at all. That hides its publication time and the fact that it existed. Nothing needs it: the recipient learns of a withdrawal from the row's absence. What the server keeps, readable by the author only, is `signal_id`, the two account ids, `published_at_epoch_ms`, `deleted` and `server_seq`.

### The write trigger

The table does not use `discard_stale_write()`. That function drops a write with an older stamp and still answers 2xx, which is how a withdrawal from a slow clock would be lost. This table gets its own, as `episode_play` did in `20261222000000`:

- **Insert:** set `published_at_epoch_ms` from the server clock, so a sender's clock cannot extend the window.
- **Update of a live row:** only `deleted` can change. Every other column goes back to its stored value. This keeps the publication time through a retried push, which an upsert would otherwise reset.
- **Withdrawal:** always accepted. There is no stamp to compare. The function clears the payload itself, whatever the client sent, also when the row arrives already withdrawn (one that was queued and never sent).
- **Update of a withdrawn row:** returns the stored row. Withdrawn is final, so a late push from another device cannot bring it back.
- An accepted write takes the next `server_seq`.

**When a withdrawal counts as sent.** The push asks for the stored rows back (`Prefer: return=representation`, as the Display Preferences write does, #801). The device clears its dirty flag only for a row that comes back with `deleted = true`. Anything else stays dirty and goes again next cycle. Sending it twice is harmless. An announcement's flag is cleared only if the local row is still live, so a withdrawal made during the push is not marked sent.

### Limits

- **A lapsed sender cannot withdraw.** Writes need a live grant (ADR 0019), as with the pool. The withdrawal waits on the device, and the 30 days cap what can be read.
- **Any account can be addressed.** The insert policy checks only the author, as the existing `cowatch_*` policies do. A modified client could address a row to an account it has no link with. The app never asks for it: step 6 names the Companions it reads from. Accepting this is part of Question 13.
- **Retention.** Proposed: 30 days (Question 7). The policy enforces it for the addressee without any scheduled job. The sender's device withdraws its own old rows (step 4). If it never syncs again, the payload stays on the server, readable only by its author, until the account is deleted. Whether the hosted project can run a scheduled expiry was **not verified**, and nothing here depends on it.
- **Revocation is not instant.** No option ends reads at unlink before the sender's write reaches the server. Only the age bound works without the sender.

### Option (b), if the owner picks it

Question 13 is open. Option (a) is the policy above. Option (b) adds a check that both link halves are live. It reads a second table, so it needs invariant 4 amended first. The cycle above works with it, and it raises three points:

- **Rows hidden from a read.** Nothing to replay: there is no cursor to pass them.
- **A link that is still pending.** Accepting it changes no signal row, and needs none to change. The next read returns what was hidden.
- **Pairing again.** The check must compare the signal's `pairing_nonce` with the nonce on both halves, not only the two accounts. Otherwise a new pairing could read the old one's rows.

### Tests

pgTAP in `supabase/tests/database/`:

- The addressee reads a live row, and cannot read a withdrawn or a 31-day-old one.
- The author can read and withdraw a 31-day-old row.
- The addressee cannot insert, update or delete. A third account reads nothing. A token without a grant reads and writes nothing.
- A withdrawal clears the payload. A live write after it changes nothing. A repeated announcement keeps its first publication time.

Then `scripts/sync/verify-rls.sh` against a hosted project with three accounts, as #129 did, and the same trigger rules in `FakeSupabaseServer`.

## Privacy text

- What a joint viewing discloses, to one Companion only: that the sender watched one named element at one time, and chose to announce it. Nothing else: no ticks beyond it, no rating, no note, no other Play.
- `CONTEXT.md` and ADR 0022 are amended already, and both say the feature is not built.
- Amend in the same change that ships it: `docs/PRIVACY.md`, `docs/store/DATA_SAFETY.md` and `docs/store/LISTING.md` (the co-watch paragraph and the "No social features" line). They describe what the app does, so they stay as they are until then.
- Co-watch is paid (ADR 0018), so the landing does not change (CLAUDE.md). The Play listing changes only if the description of what the app does changes.

## Domain terms

Added on 2027-01-02: **Joint Viewing** and **Joint Viewing Prompt**, and the amended **Watch Pool**. `CONTEXT.md` holds the definitions.

## Options

1. **A. Announce, then confirm (accepted).** Preserves invariant 1 with an amendment. Costs a disclosure of one Play per announced viewing, and two taps.
2. **B. Auto-apply on receipt.** Rejected. Breaks invariant 1 and ADR 0005. A mis-tap by the other person becomes the recipient's count.
3. **C. A co-owned "watched" state.** Rejected by ADR 0022: whole-row last-write-wins plus two writers.
4. **D. Acknowledge only, no tick and no Play.** Lower risk to counts and streaks. Still discloses the viewing, so it removes the write but not the disclosure. Value is low because the user still has to tick.
5. **E. Announce the element without the time.** Smaller disclosure. The recipient's Play then needs their accept time, which misdates the Play and loses idempotency. Not needed: Question 1 was answered yes.
6. **Granularity.** Single elements versus whole-season or whole-show bulk. Bulk is rejected for v1 because it reopens the aired-only and `seen <= aired` trap (CLAUDE.md) and widens the disclosure.

## Questions for the owner

**Decided on 2027-01-02**

- **1.** Yes: a joint viewing discloses one Play (title and time) to one Companion, and the Watch Pool rule says so.
- **10.** ADR 0022 is amended in place. No new ADR.

**Still the owner's choice.** None of them blocks the sync design above.

- **3.** The recipient's switch that hides all prompts: include it, and on or off by default? No recommendation was made.
- **7.** The retention window. 30 days is proposed and used throughout. Another length changes one number.
- **12.** Two parts:
  - Accepting a cached prompt offline, after an unlink this device has not pulled: is the last-synced link state enough, or must accept wait for a pull? Waiting would make accept need the network.
  - Which stored movie date does the recipient check (Unaired episodes)? The schema has only a release year today.
- **13.** The server-side cutoff: option (a), the age bound plus redaction, or option (b), which also checks the link and needs invariant 4 amended? Recommended: (a). The design above is written for (a) and lists what (b) would add.
- **14.** New: when the sender removes the Play they announced, is the announcement withdrawn too? Recommended: yes, in the same transaction, since it would otherwise announce a viewing the sender says did not happen.

**Recommendations that stand.** They are part of the accepted design, and the owner has not ruled on them one by one.

- **2.** Single elements only for v1: movies and single episodes. Bulk is deferred.
- **4.** Prompts only for titles already saved. This keeps titles off the wire.
- **5.** Undo dismisses the signal.
- **6.** Declining is silent. Telling the sender would need a row from recipient to sender, with its own table and policy.
- **8.** A joint viewing of an element already seen is hidden, not counted as a Rewatch.
- **9.** The sender keeps no local "with whom" record beyond the announcement itself.
- **11.** Dismissal is per device.

## The #1932 gaps, resolved

| Gap | Resolution | Where |
|---|---|---|
| A redaction may be discarded and still answer 2xx | A withdrawal is always accepted and final. It counts as sent only when the server returns the row withdrawn | The write trigger |
| Queued announcements from a revoked pairing, other devices included | Links are pulled before announcements are sent, and dead ones are withdrawn. One race remains, closed by the next cycle. The unlink itself cannot be lost to a slow clock (#2069) | Pairing, The sync cycle, Unpairing |
| Replay for rows the link check hides | No cursor, so nothing is passed over. Arises only under option (b) | Option (b) |
| Double tap | Unique index on (companion, pairing nonce, element, viewing time) over live rows | Duplicates |
| An old pairing's row is cached again after an unlink | Only rows with the nonce of a live link are stored. A new pairing's rows are kept while it waits | The sync cycle, Unpairing |
| Sequence values commit out of order | No cursor. The next cycle reads the row | Offline, ordering, staleness |
| The tombstone is a receipt of the publication time | The addressee cannot read a withdrawn or expired row | RLS and retention |
| Option (b): a new pairing reads the old one's rows | The check must bind to the nonce | Option (b) |
| Option (b): a pending link's rows never come back | The next read returns them | Option (b) |
| One account sees another's cached prompts | Cleared in the transaction that changes the owner. Depends on #1705, #1834 and #1809 | Account deletion and account changes |
| A local unlink leaves the cache, and the sender may never sync | The unlink's transaction deletes it, and the cache is filtered by the device's own link state | Unpairing |
| A cursor reset caches old rows again | Nothing to reset. Links are read first | Offline, ordering, staleness |

## Preconditions

- **EPIC 41 (#118) shipped** on real sync: Companion Link, Watch Pool and Shortlist running. Co-watch is blocked on EPIC 32 (#75), so there are no two entitled accounts until then.
- **The open co-watch stack merged**, in particular #1506 (the cycle runs at all, and only for the library's owner), #1705, #1834 and #1809 (account changes), #1740 (a row for a deleted account does not block the others), and #1824 (the grant margin). This design assumes their behaviour, which is not on `develop` yet.
- **An account's own link half reaches its other devices** (#2069). Without it a second device keeps announcing after an unlink. It includes the two rules that keep an unlink from being lost (see Pairing).
- **Both halves of a link agree on the nonce** (#2070). Without it, signals after a new link never match.
- **The new table's policies and trigger in its first migration**, verified with denied reads and writes before activation (see RLS and retention). Option (b) also needs an invariant 4 amendment (Question 13).
- **Movie release date** held on the recipient's device, or a decided alternative (Unaired episodes, Question 12).
- **Streak test with spaced timestamps.** A joint viewing within 5 minutes of another Play of the same element collapses under `mergeDuplicatePlays` (see Rewatches and episodePlay ids).
- **A progress write that takes an explicit element and an explicit Play time**, sharing ADR 0037's snackbar undo. Verify whether the existing tick API already takes a timestamp before assuming it does.
- **Migrations.** A local `.sqm` for the outbound, inbound and dismissal tables, and a Supabase migration. Claim the number in `docs/EPICS.md` when the branch opens.
- **Privacy documents amended** in the same change.
- **Tests.** The #123 "done" criterion: a dismissed prompt leaves the Play and streak counts unchanged. Add the `AtomicTickTest`-style rollback test for accept, and a `FakeSupabaseServer` case for the addressed rows. Add one test per row of the table above, and these: a signal read before its link is accepted shows once it is; after pairing again an old signal still on the server does not prompt; a `200 []` after the grant ends leaves the cache alone; two devices announcing one Play end with one signal; an unlink from a device with a slow clock reaches the account's other device, which withdraws its signals.

## Done criteria, from #123

- Prompt exists and is opt-in per event: covered by A1 and the recipient switch (Question 3).
- ADR 0022 invariant 1 amended to "rendered, or applied only by an explicit local confirmation": done on 2027-01-02, with invariant 3.
- Play and streak counts unaffected by a dismissed prompt: a required test, listed under Preconditions.
