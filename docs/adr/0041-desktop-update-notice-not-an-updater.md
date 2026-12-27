# Desktop tells you a newer version exists; it does not update itself

**Status:** accepted (#82, option A). Real auto-update is option B, tracked in #1337.

Desktop installers are downloaded by hand and never update, so a desktop user stays on
whatever version they first installed. #82 asked for a way to change that. The options were
Sparkle (macOS), WinSparkle (Windows), Conveyor (all platforms), or a plain check against the
GitHub Releases API.

## Decision

Build the cheap option now: an **opt-in notice** on desktop. It asks the GitHub Releases API
for the latest stable release, at most once a day, and links to that release's download page.
It installs nothing.

- **Desktop only.** Android, iOS and web bind a platform flag that is false, so they show no
  row and make no request. Android and iOS have their own store update paths; web is the
  latest version by definition.
- **Started when Settings opens, and nowhere else.** Nothing schedules a check at launch or
  periodically: one starts each time the Settings screen is resumed, and when the switch is
  turned on. A check that has started can finish after the person leaves Settings. A desktop
  user who never opens Settings is never asked, which is the cheapest way to keep the request
  close to what the person is looking at.
- **Off by default, no request when off.** The switch is a per-device `appSettings` column
  (migration `34.sqm`). With it off, nothing reaches the network, not even on launch.
- **The database is the arbiter, across processes.** Two desktop processes can open one
  profile, and they share only the database file, so every fence is a conditional write
  there. Each claim stores a random token in the row. Off clears it, and Delete all data
  removes the row, so an answer is stored only while its own token is still there with the
  switch on. The request is sent only if that token is still current immediately before
  sending. A switch tap records when it was made. Off is always written: withdrawing consent
  never waits on a clock. An On is dropped when a tap made after it has already been written,
  in any process, so a pending On cannot undo a newer Off. It is also dropped when Delete all
  data ran at or after it: the erase stamps a one-row `localErase` table that it keeps
  rather than deletes, since it holds a time, not user data. How long a tap waited plays no
  part. A stamp counts unless it is more than five minutes ahead of the moment of the write:
  a real write from another process is never in the future while the clock is stable, so
  only a clock that was wrong then can put it there, and it must not lock the switch off. A
  late older Off keeps a newer tap's stamp rather than lowering it. A refused On is visible:
  the switch stays Off and can be tapped again. These gaps remain (#1935). A clock moved back
  by more than five minutes between a real write and a pending On can let that On through,
  and a copy of the app older than this change erases without the stamp. Off can commit in
  another process between the last read and the request leaving the machine, and a request
  already on the wire cannot be recalled. Closing those would need a lock held across a
  network call, which would block the whole database file; in both, the answer is discarded.
- **Stable releases only.** The endpoint `releases/latest` already skips pre-releases and
  drafts; the client checks the `prerelease` and `draft` flags anyway, so a pre-release
  (`v1.8.0-rc1` is one today) can never raise the notice.
- **Versions compare numerically.** A tag's leading `v` is dropped and the dot-separated
  numeric parts are compared in order, so `1.10.0` is newer than `1.9.0`. A version string
  that does not parse (a developer build's label) raises no notice.
- **At most daily, including failures.** The attempt time is stored before the request is
  judged, so an offline or rate-limited machine is not asked again until the next day. A
  failure is silent: no snackbar, no report, the notice just does not change. Three cases
  can send another request sooner. A clock set back by more than a day: a stored time that
  far ahead counts as stale, so the check runs and the spacing starts again from it,
  otherwise a bad clock could silence the notice for as long as it stayed wrong. A clock set
  forward by a day or more, which makes the stored time look a day old. And Delete all data,
  which removes the stored time with everything else, so turning the switch back on checks
  again straight away.
- **No identifiers.** The request sends a generic `Muviss` user agent and nothing else: no
  version, platform, locale, library or token. The IP address reaches GitHub as with any
  request, and `docs/PRIVACY.md` says so.
- **Its own HTTP client.** It is derived from the shared base client, never added to it. The
  shared client is also used by the Supabase sync client, and a default header there would
  ride to every host.

## Why not an updater now

Sparkle and WinSparkle install in place, and both require signed artifacts: Sparkle an EdDSA
update key and a notarised Developer ID app (#179), WinSparkle an Authenticode-signed
installer (#44). Shipping an updater before those exist would ship an updater that either
refuses to install or installs unsigned code. Conveyor could generate both the packages and
the update feed, but it wants its own hosting and signing set-up, which the release train
does not have yet. None of the three is a one-line change, and the notice removes most of
the pain (a user who does not know a version exists) for the cost of one JSON request a day.

## Consequences

- Apart from remote config (`docs/PRIVACY.md`, item 3), which fetches on app start and on
  return to the foreground in builds that have a key, the notice is the only desktop network
  call not triggered by a person opening a feature. It is documented in `docs/PRIVACY.md`
  (item 4), and the privacy statement's "no other network calls" line now reads "apart from
  the calls listed above".
- The notice is the only desktop network call that is not triggered by a user action on a
  feature. It is documented in `docs/PRIVACY.md` (item 4) and the privacy statement's "no
  other network calls" line now reads "apart from the optional calls listed above".
- The notice lives in Settings > About, and since #1348 also as a dismissible banner above the screens (see the
  amendment below).
- Pre-releases are never offered, so a release candidate is only reachable by downloading it
  from GitHub directly, as today.
- `releases/latest` is unauthenticated and rate-limited per IP by GitHub (60 requests an hour).
  The app's own daily cap is per install, but installs behind one IP (a household, an office)
  share GitHub's limit: 61 of them checking within the same hour would exceed it. Those checks
  fail silently and the notice simply does not change, so this is accepted as a self-limiting
  degradation, and it is the first thing to revisit if reports of a missing notice arrive.
## Amendment: a banner, dismissed for the session (#1348)

The notice's placement is decided here, so the consequences above no longer say "not a global banner".

- **Placement.** The same notice also shows as a one-line banner at the top of the app, above every screen, on desktop
  only. It is composed by the app shell only where `platformCanCheckForUpdates` holds, and its view model reads that
  flag too, so no other platform creates it or shows it. The Settings row stays as it was.
- **Dismissal.** The banner has a dismiss control. Dismissing a version hides the banner for that version until the
  process ends. The dismissal is **not stored**: a relaunch shows the banner again while the version is still newer.
  Keeping it across launches needs a per-device column, which is left as an open question (see #1348) rather than
  added without a migration number.
- **The check is unchanged.** It still runs only when Settings opens, or when the switch is turned on, at most once a
  day. So the banner can only show a version that a Settings visit has already found. A person who turned the switch on
  once and never opens Settings again is not told about a newer release. Checking at launch would change when the app
  makes a request, which is a product and privacy decision, so it is not made here.
- **Privacy.** The request and what it sends are as before. `docs/PRIVACY.md` item 4 names the banner as a place the
  result shows.
