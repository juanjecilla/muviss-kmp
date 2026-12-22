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
- **Checked when Settings opens, and nowhere else.** There is no launch-time or background
  request: the check runs when the Settings screen's view model is created, and when the switch
  is turned on. A desktop user who never opens Settings is never asked, which is the cheapest
  way to keep the request inside what the person is looking at.
- **Off by default, no request when off.** The switch is a per-device `appSettings` column
  (migration `34.sqm`). With it off, nothing reaches the network, not even on launch.
- **Stable releases only.** The endpoint `releases/latest` already skips pre-releases and
  drafts; the client checks the `prerelease` and `draft` flags anyway, so a pre-release
  (`v1.8.0-rc1` is one today) can never raise the notice.
- **Versions compare numerically.** A tag's leading `v` is dropped and the dot-separated
  numeric parts are compared in order, so `1.10.0` is newer than `1.9.0`. A version string
  that does not parse (a developer build's label) raises no notice.
- **At most daily, including failures.** The attempt time is stored before the request is
  judged, so an offline or rate-limited machine is not asked again until the next day. A
  failure is silent: no snackbar, no report, the notice just does not change.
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

- The notice is the only desktop network call that is not triggered by a user action on a
  feature. It is documented in `docs/PRIVACY.md` (item 4) and the privacy statement's "no
  other network calls" line now reads "apart from the optional calls listed above".
- The notice lives in Settings > About, and since #1348 also as a dismissible banner above the screens (see the
  amendment below).
- Pre-releases are never offered, so a release candidate is only reachable by downloading it
  from GitHub directly, as today.
- `releases/latest` is unauthenticated and rate-limited per IP by GitHub (60 requests an hour).
  At one request per install per day that limit is not a concern.

## Amendment: a banner, dismissed per version (#1348, #1464)

The notice's placement is decided here, so the consequences above no longer say "not a global banner".

- **Placement.** The same notice also shows as a one-line banner at the top of the app, above every screen, on desktop
  only. It is composed by the app shell only where `platformCanCheckForUpdates` holds, and its view model reads that
  flag too, so no other platform creates it or shows it. The Settings row stays as it was.
- **Dismissal.** The banner has a dismiss control. Dismissing a version hides the banner until a **newer** version is
  found, across launches too (#1464; at first it lasted only for the session). The dismissed version is a per-device
  `appSettings` column (migration `40.sqm`), not synced, not exported, and gone with Delete all data. The comparison is
  "newer", not "different", so a withdrawn release does not bring the banner back for the version before it. The
  Settings row ignores the dismissal.
- **The check is unchanged.** It still runs only when Settings opens, or when the switch is turned on, at most once a
  day. So the banner can only show a version that a Settings visit has already found. A person who turned the switch on
  once and never opens Settings again is not told about a newer release. Checking at launch would change when the app
  makes a request, which is a product and privacy decision, so it is not made here.
- **Privacy.** The request and what it sends are as before. `docs/PRIVACY.md` item 4 names the banner as a place the
  result shows.
