# Muviss

Muviss is a personal, user-focused tracker for movies and TV shows. Users discover titles, save them to a collection, and track how far they've watched. Offline-first; no social features, with one narrow exception — two people who have linked as Companions can each publish a Watch Pool and get a Shortlist of what to watch together (ADR 0022). There is nothing else: no feeds, no profiles others can see, no activity, no way to find anyone.

## Language

**MediaItem**:
A movie or TV show. The umbrella concept for anything trackable.
_Avoid_: title (ambiguous with a name), entry (that is the saved form).

**MediaId**:
Source-namespaced identity of a MediaItem, rendered as `tmdb:tv:1399` (`source:type:externalId`). Uniquely locates a title within a source and never collides across sources.
_Avoid_: id, key.

**SourceId**:
The origin of media data (e.g. `tmdb`). Open-ended — new sources are added without changing stored data.
_Avoid_: provider (that is the code that talks to a source).

**MetadataProvider**:
The code that fetches media data from one source. TMDB is the only one today; the interface is the extension point for others.
_Avoid_: client, api, service.

**MediaSummary / MediaDetails**:
Summary is the lightweight form used in search results and lists; Details is the full form (genres, runtime, seasons/episodes, production status).

**Backdrop / Poster / Still**:
The three kinds of artwork a source holds. A Backdrop is wide art for a title, a Poster is tall art for a title, and a Still is a frame from one episode. A title's artwork is never mixed across kinds.
_Avoid_: image (too wide), thumbnail, banner, cover.

**Gallery**:
Every piece of artwork of one kind that a source offers for one title (or, for Stills, one episode). It begins as the single image the person tapped and fills in when the source answers, so it can be as small as one.
_Avoid_: album, carousel, slideshow.

**Image Viewer**:
The full-screen page that shows a Gallery, one image at a time, starting on the image the person tapped. The person pages through it, zooms into an image, and leaves it.
_Avoid_: lightbox, preview, fullscreen mode.

**Person**:
Someone credited on a title, such as an actor, a director or a creator. Shown only through the titles they are credited on; Muviss has no accounts, profiles or following for them, and nothing about a Person is kept.
_Avoid_: actor, talent, celebrity, cast member (a cast member is one kind of Credit, not a kind of Person).

**Credit**:
One Person's part in one title: the character they played or the job they did. A Person with two jobs on the same title has two Credits.
_Avoid_: role (ambiguous between the part played and the job done), appearance.

**Filmography**:
Every title a Person has a Credit on, arranged for reading: one row per title with that Person's roles, newest first, with unreleased titles on top and undated ones last. The one exception is an acting Credit on a TV title in TMDB's Talk or News genres (a talk-show or news appearance), which is not a Credit and is left out; crew Credits on those titles stay. It is a record of their work, so Muted Genres do not hide anything in it; the Talk and News exclusion is fixed, not a Muted Genre, and unmuting Talk does not bring those appearances back. "Known for" only ever picks released titles.
_Avoid_: portfolio, known for (that is only the best-known handful at the top of it).

>**ProductionStatus**:
Whether a title is still in production. For TV it distinguishes an ongoing show (Returning) from a completed one (Ended/Canceled) — the basis for Watched vs Finished.

**CollectionEntry**:
A MediaItem the user has saved, together with a denormalized snapshot taken at save time so it is browsable offline.
_Avoid_: favourite (that is a separate flag), bookmark.

**Snapshot**:
The copy of render- and status-relevant fields (title, poster, aired count, production status) stored locally when a title is saved, so a CollectionEntry is browsable offline. Written once, at save time, and refreshed with the library — not the episode list, which is the EpisodeCatalog and has its own lifecycle.
_Avoid_: cache (that is the EpisodeCatalog).

**EpisodeCatalog**:
A show's seasons and episodes as the source reported them, stored locally and refreshed on its own cadence. Not the user's data — nobody authors it, a refetch always wins over what is stored, and it is neither synced nor exported. Distinct from a Snapshot, which is the user's saved row.
_Avoid_: snapshot, episode list, seasons (as a stored thing).

**WatchNext**:
The titles a user is part-way through, each paired with the next episode they have not seen. Derived from CollectionEntry, EpisodeCatalog and WatchProgress together, never stored. Ordered by when each title was last watched, newest first (a title with no Play sorts by when it was collected), so ticking an episode moves its title to the top. The same answer wherever it is asked — the Progress tab and the home-screen surfaces are renderings of it, not variants of it.
_Avoid_: up next, continue watching, queue (a watchlist is a CollectionEntry with NotStarted status); upcoming (that is future air dates, a different question).

**WatchProgress**:
The user's per-episode ticks (and movie seen flag). The single source of truth for how far they've watched.
_Avoid_: history, visibility.

**WatchStatus**:
A value derived from WatchProgress (never stored independently): NotStarted → Watching → Watched → Finished for TV; NotStarted → Watched for movies. Manual status actions mutate progress to keep the two consistent.
_Avoid_: state, phase.

**Tick**:
The user's act of marking one episode seen. It writes WatchProgress (and a Play); it is never a status. Planned (ADR 0037, #721; today a tick on a title that is not in the collection writes progress only): when the user makes it on such a title it also creates the CollectionEntry, or restores the soft-deleted one if the user had removed the title (it never re-creates from stale data); an import, a sync pull or a restore never does. What the app shows in response — the row confirming it, the Undo — is feedback on the tick, and is separate from the tick itself.
_Avoid_: check, mark (as a noun); watch (that is the viewing, a Play).

**Milestone**:
A tick that finishes a season (a later one has aired) or leaves nothing aired unseen for the show (it is caught up). Derived from the tick and WatchNext, never stored. The only ticks that get more than the row's own feedback.
_Avoid_: achievement, streak (that is a count of days, a different thing).

**Special**:
A show's season 0: the extras TMDB lists apart from the numbered seasons. Shown under its own header and tickable. Counted in a title's progress only if the person turns that on for their device (ADR 0038); never in the Snapshot, never "next".
_Avoid_: extra, bonus, episode 0 (a special is not a numbered episode).

**Favorite**:
An independent boolean flag on a CollectionEntry, orthogonal to WatchStatus.

**Play**:
One recorded viewing of one element — an episode, or a movie via its single synthetic element. Carries the moment it happened. Progress answers whether something was seen; a Play is the event that made it so, and the reason "three times, most recently in March" is answerable at all. A Play's identity comes from the viewing itself, not from the device that recorded it, which is what lets rewatch history cross devices (ADR 0013).
_Avoid_: watch, view (verbs, not records); tick (that is the act of marking seen); play count (that is derived from these, never stored).

**Rewatch**:
A Play with an earlier Play of the same element behind it, at any date. Derived, never stored. The unit every "most rewatched" number counts: a title's score is its Plays beyond the first, per element, so a first watch-through scores zero however long it is. A time window bounds the Rewatch itself and never the Play before it — an episode first seen in December and watched again in March is a Rewatch *in March*.
_Avoid_: "most seen" (_seen_ is the stored boolean tick); replay; play count (that is a total, not the beyond-the-first count).

**SyncEngine**:
The abstraction (`:core:sync`) that pushes/pulls local changes to an optional cloud backend, replaying the `isDirty`/`updatedAt`/soft-`deleted` change-log ADR 0002 put on every user-owned table before any backend existed. Talks to backends only through `SyncBackend` (ADR 0009) — Supabase is the only implementation today. Conflict resolution is last-write-wins on `updatedAtEpochMs`, per row, between unsent edits (a clean local row just takes the server's copy). What gets pulled is decided by a server-assigned change sequence, one cursor per table, never by a client clock (ADR 0020). Records whose library the local database belongs to, and stops on a different account. Refuses to run without an Entitlement (ADR 0018).
_Avoid_: backend, cloud (those are vendors behind this seam).

**Entitlement**:
Whether the user currently holds the paid feature. Distinct from whether the build *has* the feature at all: a build without it shows nothing, a build with it that the user has not paid for shows the feature and a way to buy it. A different thing from being signed in — one is bought, the other is an account (ADR 0018) — but not separable from it: buying needs an account to hold it, and a signed-out user holds none. Belongs to the account, not the device: bought once on a phone, it holds on every device signed in to that account, including those that cannot sell it. Acquired by subscribing, so it ends unless renewed (ADR 0019).
_Avoid_: subscription, purchase, licence (those are how an Entitlement is acquired, and vendors behind that seam); premium, pro (those name a tier this app does not have).

**Sync Switch**:
The remote on/off for sync, with a second one for co-watch, which needs both. Off, the feature is not offered at all; nobody is signed out and nothing is erased. It says nothing about who has paid: that is the Entitlement.
_Avoid_: feature flag (that names the mechanism, and `FeatureFlags` is the person's own preferences); kill switch (it is also how the feature is launched).

**Lapsed**:
An account whose Entitlement has ended. Its synced data is kept but out of reach — nothing syncs, nothing is deleted — and renewing picks up where it stopped. The device's own library is unaffected either way.
_Avoid_: expired account, cancelled (cancelling is what the user does in the store; the Entitlement only lapses when the paid period runs out); deleted (that is what "Delete account" does, and only that).

**Discover**:
The browse screen a person lands on: a column of Shelves, beside the Triage entry. What people call "home".
_Avoid_: home (a place on the screen, not a concept), feed (this product has none).

**Shelf**:
One titled row on Discover: seasonal, editor's picks, a Person's Filmography, a chart, "For you". Chosen for everyone by the Lineup, apart from what a Shelf Source derives from the person's own library. Muted Genres apply to every Shelf, including a Person's Filmography Shelf, which is a narrowed view of that Filmography; the Filmography itself, as its own page, is never muted. The same holds for a studio or network Shelf and its Studio page.
_Avoid_: section, row (UI mechanics), collection (that is the user's library), list (a list is the user's own).

**Studio page**:
Everything one production company or one TV network has of one media type, opened from the header of that studio's Shelf, or from its Search Chip. A company is who produced a title, not who distributed it.
_Avoid_: distributor page.

**Search Chip**:
One condition on what Search lists: a Person, a keyword, a studio, a genre, a decade, a lowest rating, an original language, or the person's own services, over films or shows, one at a time. The first three come from what typed text names; the rest are always on offer. People and keywords narrow (a title has all of them), studios and genres widen (any of them). Chips and typed text are separate: typing looks for something to add and never narrows the chips' list. A film series is not a chip: tapping one opens its page.
_Avoid_: filter (as a name for the thing), tag, collection (that is the user's library; TMDB's "collection" is a film series).

**Shelf Source**:
Where a Shelf's titles come from: picked titles, a query, a Person, a franchise, a chart, or something built in.
_Avoid_: shelf type, provider (that is MetadataProvider or a streaming service).

**Lineup**:
The ordered set of Shelves Muviss publishes, changed without an app release. It says what to show and when; it holds no user data.
_Avoid_: feed, config, layout.

**Set**:
A published list of titles too large to sit inside a Lineup, such as a distributor's catalogue. A Shelf Source can point at one.
_Avoid_: collection (taken), catalog (that is EpisodeCatalog).

**Shelf Copy**:
One Shelf's content exactly as its source returned it, with the time it was fetched, kept so Discover opens offline. A cache: nobody authors it, a refetch always replaces it, it is neither synced nor exported, and Muted Genres are applied when it is read, not when it is stored. A first launch offline with nothing stored still shows the error. Distinct from a Snapshot (the user's saved row) and an EpisodeCatalog (a show's episodes).
_Avoid_: snapshot, cache (as a name for the thing), Discover Shelf (its old name).

**Triage**:
Deciding rapidly, one MediaItem at a time, whether it belongs in the collection and how far the user has already watched it. The mechanism that fills an empty collection quickly, and afterwards keeps offering newly-surfaced MediaItems the user has never ruled on, plus Snoozed Titles that have come due.
_Avoid_: swipe, deck, stack, card (those are UI mechanics, not domain).

**TriageDecision**:
The persisted record of one TriageVerdict on one MediaItem — a log of what the user decided, never a status. Outlives the CollectionEntry it created: removing a MediaItem from the collection does not erase the decision, so triage never asks about it twice.
_Avoid_: dismissal, rejection (Skip is reversible); triage state (a decision is an event, not a state).

**TriageVerdict**:
The four outcomes of triaging one MediaItem. Skip — not for me. Later — collected, not started. Watching — collected, started (TV only; a movie is never in progress). CaughtUp — collected, every aired episode seen. The last three write a CollectionEntry and, for Watching and CaughtUp, real WatchProgress ticks; none of them stores a WatchStatus, which stays derived (ADR 0005). CaughtUp is one verdict but presents as two words: a film has a single element, so its button reads **Watched** — the WatchStatus its ticks derive — while a show reads **Caught up**. The distinction is wording only; the persisted verdict and the sync payload are identical.
A Snooze is not among them: it is the refusal to reach one.
_Avoid_: watchlist (that is a CollectionEntry with NotStarted status), seen (that is an episode tick).

**Snooze**:
Postponing the decision on one MediaItem, with a date it should be raised again. The absence of a TriageVerdict rather than one of them: Triage's promise is never to ask twice about something already ruled on, and a Snooze is the user saying they have not ruled. Recording any verdict retires it, so a MediaItem never holds both.
_Avoid_: skip (that is the "not for me" verdict), later (that is a CollectionEntry with NotStarted status), defer, dismiss (TriageDecision already reserves that word).

**Snoozed Title**:
A MediaItem with a Snooze not yet due. Carries the date it comes back and a snapshot of how it looked when snoozed, so it can be shown again without asking the provider. It becomes deck-eligible on its due date, and a Snooze is never the reason a MediaItem is kept out of the deck twice.
_Avoid_: reminder (nothing notifies); queue (the deck is not a list the user owns); postponed item.

**Muted Genre**:
A genre the user has chosen to leave out of what Muviss suggests. A title is hidden from a suggestion when *any* of its genres is muted; a title that carries no genres is never hidden, because nothing says what it is. Muted by default: Talk, News and Reality, for every install. A genre is identified by its type as well as its id — a movie genre and a TV genre can share a number. Muting only ever narrows suggestions: it never touches the collection, progress, Watch Next, notifications or a Snoozed Title, and a title the user opens, searches for by name (unless they opted in) or picks a genre for is shown regardless. The "Show muted" chip lifts it for one session.
_Avoid_: blocked, blacklisted, filtered out (a filter is something the user narrows by in the moment; muting is a standing preference); hidden (that suggests the title is gone from the collection).
Once sync ships it belongs to the account like the rest of the user's choices: a set of decisions over the defaults, so a device that never chose and a device that chose to mute nothing are different (ADR 0036).

**Display Preferences**:
The choices about how the library looks, moves and reads, which the person expects to find the same on every device they sign in to: theme, language and region, the motion switches, the triage control and snooze choices, and whether Muted Genres also apply to typed search. They travel as one group, so they change together, and a backup carries them too. Belongs to the account (synced and exported; ADR 0036).
_Avoid_: settings (that is the word for Device Switches); preferences on its own (Taste Profile means what the person likes, not how the app looks).

**Device Switch**:
A setting that describes this device or this install rather than the person: notification permission, background sync, crash reporting, device backup, the one-time introductions and their marks, and the co-watch defaults. Never synced or exported, and a restore or a pull never writes one (ADR 0036).
_Avoid_: preference (a Display Preference when it belongs to the account); setting (too general to say whose it is).

**Device Backup**:
A per-device switch that lets the OS's own backup (iCloud or a device backup on iOS; Google's backup and device-to-device transfer on Android) include this device's library. Off by default: the library is left out of OS backups until the person turns it on, in the first-run introduction or in Settings. Muviss copies nothing itself: the copy the OS makes lives wherever that backup lives, which is the person's own iCloud or Google account, a computer they back their iPhone up to, or the new phone in a device-to-device transfer, never with Muviss. Muviss never offers KSafe's secrets, including the Own TMDB Key, to it: on Android they are excluded; on iOS they sit in the Keychain, which Muviss does not exclude, and whether an encrypted device backup carries them is not verified. Per-device, never synced, never in the data export (ADR 0034).
_Avoid_: cloud backup, sync (sync is the paid, Muviss-hosted copy), export (a file the person makes and keeps).

### First run and data source

**Onboarding**:
The introduction a fresh install shows once, before anything else: what the app does, plus the few choices worth making up front (new-episode alerts; an Own TMDB Key when offered). Skippable from its first page; skipping keeps whatever was already chosen. An install that existed before Onboarding did never sees it. Everything chosen in it can be changed later in Settings, and it can be replayed from there.
_Avoid_: tutorial (Triage has its own in-deck tutorial; that is a different thing), welcome screen, setup wizard (nothing in it is required).

**Notification Nudge**:
A single, dismissible suggestion to turn on new-episode alerts, offered when it first becomes relevant — the user saving their first TV show while alerts are off. Offered at most once, never blocking, and never when the system has notifications blocked.
_Avoid_: permission prompt (the system dialog is what turning alerts on may lead to, not the nudge itself), reminder.

**Own TMDB Key**:
A TMDB credential the user supplies so their requests are made under their own TMDB account rather than Muviss's. When present it is always the one used; if TMDB rejects it the user is told, and Muviss's credential is never substituted behind their back (ADR 0027). Belongs to the device, like other per-device settings: never synced, never exported.
_Avoid_: API key unqualified (the app has its own), BYOK in user-facing copy, token.

**TMDB Credential Chain**:
The order in which a TMDB request picks its credential: the user's Own TMDB Key, then the fallback token Remote Config serves, then the one built into the app. A level is skipped only when it is absent, never because TMDB rejected it (ADR 0027). Resolved once per request, so a change applies without a restart.
_Avoid_: fallback (it suggests moving on after a failure, which the chain never does), key rotation (that is what the remote level is for, not what the chain is).

**Remote Config**:
Values Muviss can change after a build has shipped — whether an optional feature is offered, which fallback TMDB credential to use — each with a built-in default that applies offline. It reads nothing about the user (ADR 0026); deciding per user is not something it does today.
_Avoid_: feature flag (that is the in-code seam both Remote Config and per-device settings sit behind), A/B test, analytics.

### Talking to us

**Feature Request**:
Something the user asks Muviss to do that it does not yet, sent from Settings through a form hosted outside the app, with only the app version, platform, OS version (where known) and device language alongside. One-way: the app never receives an answer, and a request is not a bug report. The user may leave an email address on the form; the app never sees it.
_Avoid_: feedback (too wide: it would take in bug reports and praise), suggestion box, ticket, survey.

**Bug Report**:
What went wrong with the app, sent the same way as a Feature Request, from the row under it in Settings, with the same four values and the same one-way rules. Kept apart from a Feature Request because it is triaged as a defect, not a wish.
_Avoid_: crash report (that is the automatic, opt-out Sentry kind), feedback.

**Routine Failure**:
A failure Muviss already explains to the person on screen and that says nothing about a defect in Muviss: no connection, the movie database throttling or down, or the person's own TMDB key being rejected. It is never sent as a crash report. A request the movie database refuses as malformed, or an answer Muviss cannot read, is not routine: that one is a defect, and it is reported.
_Avoid_: expected error (every handled error is expected somewhere), noise.

### Co-watch

**Companion**:
Another person's Muviss account the user has linked with, in order to work out what to watch together. The only concept in the product that refers to another Muviss user, and it goes no further than this: there is no way to find, follow or be seen by one. (A Person is someone credited on a title, not a user.)
_Avoid_: friend, follower, contact (they imply a social graph this product does not have); partner.

**Companion Link**:
The mutual, consented relation between the user and one Companion. Either side ends it alone, and ending it stops anything further reaching them.
_Avoid_: connection, pairing, share (a share is a thing handed over; this is a standing relation).

**Invite Code**:
What one person hands another to start a Companion Link. It names its sender, is good for one Companion, and redeeming it is only half of the consent — both sides still confirm.
_Avoid_: pairing code, referral, friend code (the last two imply a social graph this product does not have).

**Invite Link**:
An Invite Code carried as a tappable address that opens the app at the point of redeeming it. Opening one never redeems it: the person still chooses to.
_Avoid_: deep link (that is the mechanism, not the thing handed over).

**Watch Pool**:
The MediaItems the user publishes to a Companion — what they are willing to watch with that person. The only thing that ever leaves the device for another person to see; watch history, ticks, ratings and notes never do.
_Avoid_: watchlist (that is a CollectionEntry with NotStarted status, and only the default source of a Pool); shared list (nobody co-owns a Pool); profile.

**Revisit Willingness**:
The user's standing answer to whether they would watch an already-seen MediaItem again with someone. Intent the user authors and the app stores — unlike a Rewatch, which is derived from Plays and never stored.
_Avoid_: rewatch flag (Rewatch is the derived record, not an intention); seen-again; replay.

**Shortlist**:
The ranked answer to what Companions could watch together, derived from their Watch Pools and never stored. A different question from WatchNext, which answers what one person is part-way through.
_Avoid_: recommendation (nothing enters a Shortlist that a Companion did not already put in a Pool); shared list; queue.

### What's next?

**Completion**:
The moment a title becomes Watched (a movie, or a show whose aired episodes are all seen but which is still airing) or Finished (a show that has ended and is fully seen). Derived from the change in WatchStatus, never stored. Two kinds, told apart because the sentence differs: **Finished** (a movie watched, or a show that has ended and is fully seen) and **Caught up** (a show that is still airing, with no aired episode left unseen). Only a tick the user makes counts: a status reached by an import, a sync pull, a restore or a bulk "mark seen" is not a Completion, because the user did not just finish anything.
_Avoid_: finished (that is one WatchStatus, and Completion includes Watched); done, completed.

**Pick Session**:
The short, adaptive run of questions that follows a Completion or is opened on purpose from Discover, Progress, Library or Detail, shown to the user as "What's next?". Every question can be skipped, the user chooses how long it may be, and its answers are used once and not stored. Ends in a Next Pick.
_Avoid_: quiz, survey, wizard (nothing in it is required); recommendation flow; What's next (unquoted, it reads as WatchNext).

**Next Pick**:
A MediaItem Muviss offers at the end of a Pick Session, always with the reason it was chosen. Drawn from the user's own backlog, from the catalogue, or both, as the user said; it never repeats a title the user has ruled on, never includes a Muted Genre unless the user picked it in the session, and is derived, never stored. Accepting adds a CollectionEntry; refusing writes a Skip (TriageDecision) or a Snooze, nothing of its own. Shown as one pick, as Top Picks (three to five), or as a Triage deck.
_Avoid_: recommendation (it implies a model that learned the user; this is the user's own answers over their own history), suggestion (Muted Genre uses it for the broader class), WatchNext (that is what the user is part-way through), Shortlist (that is what Companions could watch together).

**Taste Profile**:
What the user has said they like, written down once so a Pick Session can ask less: liked genres, formats, streaming services, languages and who they usually watch with. Authored by the user and editable at any time, never inferred from what they watch. What they do not want is not in it: that is a Muted Genre, and a genre is liked or muted, never both; when both are recorded (a like from another device or a backup), the Muted Genre wins until it is unmuted. Belongs to the account like the rest of the user's data (synced and exported).
_Avoid_: preferences, settings (those are per-device switches); taste, interests; algorithm; disliked genres (that is a Muted Genre).

### Release train

**Stage**:
Where one platform's build of a version stands on the weekly train: internal, then open beta, then production. Each platform has its own Stage for the same version (ADR 0033), so Play can be in production while iOS is still on beta.
_Avoid_: track (Play's word for a channel), phase (see Phased Release).

**Phased Release**:
Apple's seven-day rollout of an App Store version to a growing share of devices with automatic updates on (1%, 2%, 5%, 10%, 20%, 50%, then 100%). It can be paused, and a paused release resumes where it stopped. Play's equivalent is the staged-rollout ramp.
_Avoid_: ramp (Play's word), staged rollout.
