# Sign-in on iOS and web, and desktop checks while closed

Status: **design draft, no code.** Covers #33 (iOS sign-in through
`ASWebAuthenticationSession`), #46 (web OAuth sign-in) and #42 (desktop checks for new
episodes while the app is closed). Written 2026-12-12 against develop.

Related open work:

- #1420 and #1424 (sign-in mid-cycle, sign-in saves under the refresh lock). Both change the
  session path this design reads. Land or rebase first.
- #1340 (draft, ADR 0041, desktop update notice). Any ADR in this document takes the next
  free number at merge. Do not reserve one here.
- #1350 and #1456 (desktop update notice, app-wide banner). They touch desktop's
  notification surface, so the #42 settings copy may need to share it.

## Corrections to the issue text

Two premises in the issues are out of date on develop:

- **#46 says web sessions are lost on reload ("session-only", #28).** That was true before
  EPIC 24. Web's database is now durable: an IndexedDB snapshot is restored on open and
  re-exported after writes (`CLAUDE.md`, "Web + DB"). `SqlDelightSyncSessionStore` keeps the
  sync session in the same local database (`syncAccount`), so a session written on web
  **does** survive a reload. The comments in `Pkce.js.kt` and `Pkce.wasmJs.kt` still say
  otherwise and should be corrected when #46 lands.
- **#33 implies `Pkce.ios.kt` was wrong about the mechanism.** It was not wrong about
  sign-in working: the current `LocalUriHandler` route works, and the comment in that file
  already says `ASWebAuthenticationSession` is a UX improvement, not a requirement.

What is still true for web is the refresh token at rest. On web it would sit in the
IndexedDB snapshot, readable by any script on the origin. That is the real security question
(see the owner questions), and it is not a persistence problem.

---

## 1. iOS sign-in with ASWebAuthenticationSession (#33)

### Current route

`ProfileScreen` calls Compose's `LocalUriHandler.openUri(authorizeUrl)`. On iOS that is
`UIApplication.openURL`: Safari opens, iOS shows "Open in Muviss?", and the redirect returns
through `muviss://auth-callback`, handled by `.onOpenURL` into `IosDeepLinks`.

### Design

**Keep the feature code untouched, and override the seam on iOS only.** The issue offers two
options. The draft recommends the second: iOS provides its own `LocalUriHandler`, and that
handler recognises the OAuth authorize URL by its host and path and routes it to
`ASWebAuthenticationSession`. Every other URL goes to the default handler.

Why not a per-platform seam in `ProfileScreen`: it changes common code to serve one platform
and adds a branch that tests on every target would need to cover. The override confines the
change to iOS and to one host check.

**Mechanics.**

1. The Swift side creates `ASWebAuthenticationSession(url: authorizeUrl,
   callbackURLScheme: "muviss")` and implements `ASWebAuthenticationPresentationContextProviding`
   to anchor it to the key window. Keep `#416` in mind: `keyWindow` can be nil on multi-scene
   iPad, so the anchor lookup needs the same care as `topViewController`.
2. The completion handler receives the callback URL. Hand it to the same Kotlin entry point
   `IosDeepLinks.handle` uses. Do not write a second parser. The `.onOpenURL` path stays as
   the fallback for a cold-start redirect that does not go through the session.
3. The Kotlin side reaches Swift through a flat bridge (strings only, the same pattern as
   `IosWidgetBridge`), so `Shared`'s headers do not widen.

**Ephemeral or not.** `prefersEphemeralWebBrowserSession = false` keeps the person's GitHub or
Google cookies, so a returning user is not asked to log in again. `true` means a clean login
each time. It is a privacy-versus-convenience choice. The draft recommends `false` and a
settings note, because the whole point of the change is less friction. Owner question.

**Cancel and timeout.** The session reports `canceledLogin` when the person closes the sheet.
That should show a quiet "Sign-in cancelled" message, not the generic failure. The GoTrue
flow-state expiry (about 10 minutes, recorded in #33) still applies: if the redirect never
arrives, the app currently shows nothing. The draft adds a timeout message on the Kotlin side
that reads "The sign-in took too long, try again", reached only when the session completes
with no callback and no error.

### Risks

- `LocalUriHandler` is used by other links on iOS (Detail's external links). The override must
  match only the authorize URL's host and path, or it swallows them.
- Associated apps and the callback scheme do not need entitlements, so this is not blocked on
  TEAM_ID. The simulator can verify the round trip. The app-switch confirmation disappearing
  is a device-only observation.

### ADR needed?

**No.** It is a UX change with a clear rollback (remove the override). The seam decision is
recorded here.

### Ordered PR-sized work

1. Swift: session wrapper and presentation anchor, behind a flat bridge. iOS simulator
   test through the existing UI test target.
2. Kotlin: iOS `LocalUriHandler` override for the authorize URL, with a unit test for the host
   check (iosTest, underscore names).
3. Cancel and timeout copy in `values/` and `values-es/` through `UiText`.

---

## 2. Web OAuth sign-in (#46)

### What blocks it

`Pkce.js.kt` and `Pkce.wasmJs.kt` make `sha256` and `secureRandomBytes` throw. Three things
are needed:

1. **PKCE primitives on web.** `crypto.getRandomValues` is synchronous, so it is fine as is.
   `crypto.subtle.digest` is asynchronous, which is the interesting part.
2. **A redirect target.** The browser is the user agent, so the redirect is an in-page return
   to the app's own origin. That is a third redirect form beside the custom scheme (ADR 0014)
   and the loopback server (ADR 0017).
3. **A session store that survives reload**, which exists now (see Corrections) but has an
   at-rest exposure question.

### The async digest: contained, and the call graph says so

`newPkcePair()` is called from exactly one production site: `SupabaseSyncBackend.beginOAuth`,
which is already `suspend`. The other callers are tests. So the change is:

- `newPkcePair()` becomes `suspend`, and `sha256` becomes `suspend` on every target. The
  Android, JVM and iOS actuals stay synchronous inside it. Only the web actual awaits.
- The alternative, "web pre-computes", does not work: the challenge depends on the verifier,
  which is generated at attempt start, so there is nothing to pre-compute.

Changing `sha256` to `suspend` in `commonMain` touches the `expect`/`actual` on all five
targets. It is a small diff, but it is an `expect` signature change, so each actual needs a
recompile on every target. Budget a full `build` for that PR.

### Redirect and allow-list

- Web's redirect is the deployed origin's root (or a dedicated path). The app reads `code`
  from the query string before Compose starts, calls `completeOAuth`, and strips the query with
  `history.replaceState`.
- That origin must be added to `additional_redirect_urls` in `supabase/config.toml` and
  applied with `supabase config push`. This is a **fourth** place the redirect is written (ADR
  0014 says three, ADR 0017 adds desktop). Each copy must match byte for byte, so the design
  should add a test that reads the config file and the web redirect constant together.
- The known failure mode applies: `/authorize` accepts any `redirect_to` and only refuses the
  redirect back. Symptom: the browser lands on `site_url` with "cannot connect". Document it in
  the same place as the existing note.

### Session storage on web (the real question)

The session is in the SQL.js database (`syncAccount`), which is snapshotted to IndexedDB. That
means the refresh token is at rest in a place any script on the origin can read. Options:

- **Accept it, as a standard SPA choice**, and state it in the privacy text. The anon key is
  public anyway, and RLS is the access-control story (ADR 0022). A refresh token is the
  sensitive part, and it is reachable by any XSS.
- **Keep the refresh token out of the snapshot**, held in memory and re-derived on reload
  through a fresh sign-in (poor UX), or in a separate origin-scoped store (no better against
  XSS).

The draft recommends accepting it with an explicit privacy line, because the alternatives do
not improve the threat model much and cost the first-run experience. This is an ADR decision
in its own right.

### Risks

- The `OAuthRedirectCompletionTest` failure on the js/browser target (#24). Fix it as part of
  this work, or the web redirect path is untested.
- Web tests are disabled in the default build (`muviss.webTests=false`). Same blocker as
  co-watch on web (#119, #172, #49).
- Web is deferred (`docs/EPICS.md`). The design can be built, but the owner may not want it
  shipped before the web launch.

### ADR needed?

**Yes.** It adds a redirect form and a credential-at-rest decision on web. It should amend or
sit beside ADR 0014 and 0017, and record the refresh-token choice.

### Ordered PR-sized work

1. ADR: web redirect form and refresh-token storage (number at merge).
2. Make `sha256` and `newPkcePair` `suspend`; update `PkceTest`. Full build.
3. Web actual of `sha256` (`crypto.subtle`) and `secureRandomBytes`
   (`crypto.getRandomValues`), with a Node test or a browser test once web tests are back.
4. Web `OAuthRedirectTarget` and the query-string reader in the web host. Config test that
   matches the allow-list entry.
5. Correct the stale comments in `Pkce.js.kt` and `Pkce.wasmJs.kt`.

---

## 3. Desktop checks for new episodes while closed (#42)

### What is true today

- `DesktopEpisodeRefresh` runs on a 12-hour timer from `main()` (`INTERVAL`), gated on the
  notification setting. It only runs while the window is open.
- **Closing the window quits the app.** `Window(onCloseRequest = quit)` calls
  `exitApplication()`, and the tray does not keep the process alive. So "closed" means
  "not running". A login item that only starts the app is not enough on its own: the app
  would start and then quit when its window is closed, and nothing would be checked in
  between.
- The Settings row's copy ("Reminders for new episodes, while Muviss is open",
  `notificationsSupportNote`) is what the issue wants removed or narrowed.

### Options

**A. A login item that starts the app minimised to the tray, and stays resident.**
Needs: a "start minimised" flag, a tray-resident mode in place of `exitApplication()` on
close (behind a setting), and the OS login mechanism (macOS `SMAppService` login item on
13+, Windows `HKCU\...\Run` or a Startup shortcut, Linux `~/.config/autostart` entry).
Reuses `DesktopEpisodeRefresh` unchanged. Cost: a resident process the person did not
expect, always holding a database and a Compose runtime. It is the surprising option.

**B. A scheduled headless check.** The OS schedules a run every 12 hours (launchd
`StartInterval` on macOS, a systemd user timer on Linux, Task Scheduler on Windows) that
starts the app with a `--refresh-once` argument. The run opens the same SQLite file, calls
`DesktopEpisodeRefresh.runOnce()`, posts one notification and exits. Cost: a second entry
point, plus per-OS notification code (`osascript` / `notify-send` / a PowerShell toast),
because the tray API needs a running app. Benefit: nothing stays resident.

**Recommendation: B**, because it matches "installing a background agent is not something to
do quietly" and keeps the footprint to a schedule. It has real unknowns, listed below.

### Unknowns to verify before choosing B

- **Two processes on one SQLite file.** The desktop driver opens through
  `ImmediateTransactionSqliteDriver` (`BEGIN IMMEDIATE`), which handles contention within one
  process. Across processes it relies on SQLite's file locking and a busy timeout. Whether a
  busy timeout is set on the JVM driver was not checked here. This must be verified: a
  headless refresh that collides with an open window must wait, not fail.
- **Notification from a headless process.** macOS notifications from a non-bundled process
  need `osascript` or an app bundle; verify on a device which is acceptable.
- **Unsigned Windows build.** The MSI is unsigned until #179. A scheduled task from an unsigned
  binary is a harder sell and may trip policy on managed machines.
- **Path stability.** A LaunchAgent that points at the app bundle breaks if the person moves
  the app. Option A has the same problem with login items, less visibly.

### Opt-in and state

- The switch is an explicit Settings row, off by default. Turning it on installs the schedule
  and turning it off removes it.
- **Store nothing new in the database.** Read the state from the OS (the plist exists, the
  autostart entry exists). That avoids a migration and avoids a second source of truth that
  could disagree with what is installed. If the owner prefers a stored flag, that is a
  `.sqm`, numbered at merge, and the FeatureFlag rules apply.
- The notification gate stays where it is. The headless run honours
  `notificationsEnabled` exactly as the timer does, so turning notifications off still stops
  everything.
- The copy in `notificationsSupportNote` is narrowed to "Reminders run while the app is open,
  or on a schedule you turned on in Settings" once the row exists.

### ADR needed?

**Yes**, as the issue says. A login item or a scheduled agent is hard to reverse and surprising,
and the choice between A and B is the decision the ADR records. Recommend recording it before
any code.

### Ordered PR-sized work

1. ADR: the choice between A and B, with the verification results above (number at merge).
2. Headless entry point `--refresh-once` in `app/desktopApp`, with the busy-timeout check and
   a jvmTest on a temp database (the `DatabaseFactoryJvmTest` pattern).
3. Per-OS schedule installer behind the Settings row, opt-in, with uninstall on switch-off.
   Settings copy in `values/` and `values-es/`.
4. Narrow `notificationsSupportNote` per platform.

---

## Questions for the owner

1. **iOS ephemeral sessions.** Keep the GitHub or Google cookie between sign-ins (recommended,
   less friction) or start clean each time?
2. **Web refresh token at rest.** Accept the refresh token in the local database snapshot
   with a privacy line (recommended), or keep it out of storage and accept re-login on reload?
3. **Web launch timing.** Build web sign-in now, or hold it until the web launch (web is
   deferred)?
4. **Desktop option.** A resident tray app (A) or a scheduled headless check (B, recommended)?
5. **Desktop schedule state.** Read it from the OS (no migration, recommended) or store an
   opt-in flag?
6. **Windows.** Is an unsigned scheduled task acceptable until #179 lands, or should the Windows
   half wait for signing?
