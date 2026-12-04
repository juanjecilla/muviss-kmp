# Triage decisions are a log beside the collection, not a flag on it

Triage (see `CONTEXT.md`) lets the user rule on a stream of candidate MediaItems in one pass. Its whole value rests on never asking twice, so every verdict has to be remembered — including the verdicts that save nothing.

## Decision

A `triageDecision` table, keyed by `mediaId`, holding the verdict, when it was decided, and a minimal title/poster snapshot. It carries the ADR 0002 change-log columns and syncs like any other user-owned table.

It has **no foreign key to `collectionEntry`**, following `listEntry` (EPIC 17). Three of the four verdicts do write a collection row, but `Skip` deliberately does not — and a Skip is precisely the verdict that has to be remembered, because nothing else records it. A boolean on `collectionEntry` could only describe titles the user had already saved, which is the opposite of what triage is for.

The decision is a **log of intent, not a status**. `CollectionEntry` and `WatchProgress` remain the only truth about what is saved and how far it has been watched; a `TriageDecision` says only "the user ruled on this, on this date". The two can legitimately diverge — a title triaged `CaughtUp` and later deleted from the collection keeps its decision — and that divergence is the feature, not a bug: it is what stops a tidied-up library from resurfacing card by card.

`CaughtUp` respects ADR 0005 rather than working around it. It does not write a `WatchStatus`; it writes real ticks — `markAllAiredSeen` for TV, `setMovieWatched` for a movie — and lets `WatchStatusCalculator` derive `Watched` or `Finished` from those. One swipe on a long-running show therefore writes many rows. That cost is accepted: the alternative, a "seen through here" watermark, would be a second representation of progress and exactly the contradictory-state problem ADR 0005 exists to prevent.

> Amended: this originally said `markPreviousSeen`, which is not what shipped. `markPreviousSeen` walks a contiguous prefix and so would also tick anything *unaired* positioned before the target — an undated season-0 special is the usual case — and `WatchProgress`'s `require(seenEpisodes <= airedEpisodes)` then throws when the library reads its own status back.

> Amended (#1071, #1064): a verdict that adds a library entry records its **claim** (`createdEntry`, with the entry's added-at stamp) only after the add has landed. The add and that claim write are one guarded unit: if either fails after the verdict brought the entry in, the entry is taken back, so a retry sees the library as it was before the verdict and claims the entry again. This does not cover a process that dies between the add and the claim write, which leaves the entry present and unclaimed; nothing in-process can close that window without a caller-chosen stamp on the add (#1076). Separately, a claim written before the stamp column (a row from an older build, left unresolved) cannot say which entry it names, so a retry retires it rather than transferring it. Undo then leaves whatever is in the library alone. The cost is that an entry this verdict did create can survive undo. That is accepted: the fail direction keeps a title the person may have added themselves, rather than removing one they did. The set of such rows can only shrink, since no current code path writes a claim without a stamp. A failed rollback, and a person's own add landing in the same few milliseconds as the verdict's add, are the other residuals (#1076).
> Amended again (#1076, #1154): the add, the claim and the ticks are one database transaction, opened through `ProgressApi.inTransaction`. The library presence read that decides the claim (`CollectionApi.presence`) runs inside it, so a person's own add from Detail cannot land between the read and this verdict's add, and the claim cannot be written without its entry or the entry without its claim. A crash or a failure at any point leaves none of the three, so there is no rollback code and nothing to retry for the add. The earlier guarded unit and its rollback (above) are superseded. A verdict's ticks now roll back with its add: a retry writes them again, and a verdict that fails has no viewings to undo. The seen set the ticks plan from is read before the transaction, the one read the transaction does not repeat; a viewing made in that gap is the only residual.

## Considered options

- **A skip list only.** The other three verdicts are already observable as collection membership, so one table of skipped ids would dedupe the deck for a fraction of the code. Rejected because deleting a title from the collection would make it deck-eligible again, and because there would be no way to undo a mis-swipe once the snackbar had gone.
- **A flag on `collectionEntry`.** Cheapest schema change, matches `favorite`/`notificationsMuted`. Rejected: it cannot represent a Skip, which never produces a collection row.
- **System-owned `MediaList`s.** Zero schema change, sync already covers `mediaList`/`listEntry`. Rejected: it puts rows the user did not create into the user's own lists UI, and `mediaList` has no system-vs-user distinction to hide them with.

## Consequences

- A second table can disagree with collection state. Mitigated by naming — it is a decision log — and by never reading it to answer "what is saved" or "how far have I watched".
- Skipped titles are filtered out of Discover's "For you" (a suggestion surface) but **not** out of search results or the Popular carousels, which must keep returning the whole catalogue.
- `CaughtUp` on a large show produces a burst of `episodeProgress` rows, all dirty, all pushed on the next sync. Deliberate.
- Adding a synced table costs the six touchpoints ADR 0009 enumerates, including hand-run SQL in `docs/SYNC.md`.
