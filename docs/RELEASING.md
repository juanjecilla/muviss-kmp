# Releasing Muviss

Everything needed to go from "the code builds" to "a signed AAB in hand" —
for a local machine and for CI. See ADR 0007 for the generated-build-config
pattern this reuses (TMDB key, Sentry DSN); EPICS.md / issue #6 for the wider
release-engineering scope this document is part of.

## 1. Release keystore

Muviss never generates or commits a real keystore — `local.properties` and
CI secrets are the only places one lives. To create one for yourself:

```bash
keytool -genkeypair -v \
  -keystore release.keystore.jks \
  -alias muviss \
  -keyalg RSA -keysize 2048 -validity 10000 \
  -storetype JKS
```

`keytool` will prompt for the store/key passwords and your distinguished
name (org, name, etc.) interactively. Store the resulting `.jks` file
**outside the repo** (it's already covered by `.gitignore` via
`*.jks`/`*.keystore` if you do put it inside, but outside is safer).

Then either:

- **Locally**: add to `local.properties` (gitignored):
  ```properties
  RELEASE_STORE_FILE=/absolute/path/to/release.keystore.jks
  RELEASE_STORE_PASSWORD=...
  RELEASE_KEY_ALIAS=muviss
  RELEASE_KEY_PASSWORD=...
  ```
- **CI**: base64-encode the keystore and store it plus the three passwords
  as repository secrets (`KEYSTORE_BASE64`, `RELEASE_STORE_PASSWORD`,
  `RELEASE_KEY_ALIAS`, `RELEASE_KEY_PASSWORD`) — see
  `.github/workflows/android-release-build.yml`. `scripts/release/owner-setup.sh`
  does this for you.
  ```bash
  base64 -i release.keystore.jks | pbcopy   # macOS; use -w0 on Linux
  ```

When none of the four values are present — the default for a fresh clone —
`app/androidApp/build.gradle.kts` falls back to **debug signing** for the
`release` build type, so `assembleRelease`/`bundleRelease` still work for
every contributor; they just don't produce a Play-Store-installable
artifact. CI's release build (`android-release-build.yml`) refuses that
fallback: it fails unless the AAB is signed and its certificate is not the
Android debug key, so a missing secret stops the RC instead of uploading a
debug-signed bundle. Both paths are exercised as part of this epic's verification (a
disposable throwaway `keytool` keystore was used to prove the signing path
works end-to-end, then discarded — never committed).

Play App Signing enrollment (letting Google re-sign the AAB with its own
key for distribution) happens once, by hand, in the Play Console on first
upload — nothing to configure in the repo for that.

## 2. R8 / minification

`isMinifyEnabled = true` and `isShrinkResources = true` are set on the
`release` build type. Keep rules live in `app/androidApp/proguard-rules.pro`,
each block commented with which library it's for and why the rule is
needed (most libraries — SQLDelight, Koin — ship their own consumer rules
and need nothing from us; Ktor's OkHttp engine and our own
`@Serializable` types do).

To verify R8 after touching a dependency or the rules file:

```bash
./gradlew :app:androidApp:assembleRelease
```

Check `app/androidApp/build/outputs/mapping/release/missing_rules.txt` —
if R8 generated one, something is being stripped that shouldn't be; if the
file doesn't exist, R8 had nothing to complain about. A cosmetic
`R8: An error occurred when parsing kotlin metadata` warning is expected on
this toolchain (R8 lags the newest Kotlin metadata version) and is
harmless — it's a warning about *reading* metadata for reflection helpers,
not a missing-class error.

### Baseline profile (EPIC 34 / #77)

`app/androidApp/src/release/generated/baselineProfiles/` holds the committed
baseline and startup profiles, packaged into release builds as
`assets/dexopt/baseline.prof` and installed by `profileinstaller` where Play's
cloud profiles have not reached yet. `:app:baselineprofile` generates them by
walking cold start and every bottom-bar tab (`BaselineProfileGenerator`).

It needs a device and is not in CI. Regenerate when startup or the main screens
change materially, on an emulator **of its own** — generation reinstalls and
recompiles the app, so never point it at a device whose Muviss data you care
about:

```bash
avdmanager create avd -n Muviss_Baseline -k "system-images;android-36;google_apis_playstore;arm64-v8a"
emulator -avd Muviss_Baseline -port 5556 -no-window &
ANDROID_SERIAL=emulator-5556 ./gradlew :app:androidApp:generateReleaseBaselineProfile
```

`ANDROID_SERIAL` matters: `useConnectedDevices` runs on every attached device
otherwise.

## 3. Versioning

`versionCode`/`versionName` are derived from git in
`app/androidApp/build.gradle.kts` — there is no hardcoded version anywhere:

- `versionCode` = `major·1 000 000 + minor·10 000 + patch·100 + rcN` on an
  exact release tag, `vX.Y.Z` or `vX.Y.Z-rcN` (so 1.1.0-rc4 is 1010004). A
  release code is unique per candidate and rises with every version and RC. From
  1.0.0 on (major ≥ 1, so ≥ 1 000 000) it sits above every count-based code
  already uploaded (the highest was under 200, ADR 0030); a 0.x tag would land in
  that old range and can collide, so never tag one. Any other
  build (untagged, ahead of a tag, dirty) keeps `git rev-list --count HEAD`, so
  local builds still install over each other. minor, patch and rcN are capped at
  99 and refused above it, rather than wrapped into a code that is already taken.
  The formula is `MuvissVersion.releaseCode` in `build-logic` (tested by
  `./gradlew -p build-logic test`, a CI step) and `scripts/release/version-code.sh`,
  which the workflows and fastlane call. They must agree; both test suites pin
  the same values.
- `versionName` = the latest reachable tag (`git describe --tags --always
  --dirty`, `v` prefix stripped) when one exists, otherwise
  `0.1.0-dev.<count>+<short-sha>` (and `0.1.0-dev.<count>` if git itself
  isn't available, e.g. a source-only archive).

**An in-place install of a develop debug build over a released build needs `-d`.** A debug build that is not on an exact tag keeps the commit count (411 on develop), and that sorts below every released code (1.3.0 is 1030000). So `adb install -r <apk>` fails with `INSTALL_FAILED_VERSION_DOWNGRADE`. Use `adb install -r -d <apk>`. `-d` only works for a debuggable build, and the base install must be a debug build signed with the same debug keystore: a Play or release-signed install fails on the signature whatever flags you pass. This is not a user-facing downgrade, because Play builds always carry their tag. The debug versionCode is deliberately unchanged (#932): `versionCode` is set once in `defaultConfig`, shared by debug and release. A debug-only code would need a per-variant override, and it would have to sort above the release's own code, so `installRelease` over a debug build would then fail the same way in reverse.

Release candidates are tagged `vX.Y.Z-rcN` and carry the **final** versionName
`X.Y.Z` — the pattern drops `-rcN` — because production promotes the RC binary
itself (ADR 0025). Nothing is bumped by hand; how versions are chosen and tagged
is §5.

The tags are **annotated**, not lightweight, because `git describe` prefers
annotated tags — and `git describe` is what becomes `versionName`. Version
ordering everywhere uses `sort -V`, so `1.9.0` → `1.10.0` is an upgrade; a
string comparison would call it a downgrade.

Implementation note: the git commands run through Gradle's
`providers.exec {}` (not raw `ProcessBuilder`) — this project runs with
`org.gradle.configuration-cache=true`, and starting an external process
directly at configuration time is incompatible with the configuration
cache.

## 4. Crash reporting (Sentry)

Sentry Kotlin Multiplatform (`io.sentry:sentry-kotlin-multiplatform`,
pinned in `gradle/libs.versions.toml` as `sentryKmp`) is wired behind a
`CrashReporter` seam in `:core:common`
(`core/common/src/commonMain/.../crash/CrashReporter.kt`), following the
same expect/actual convention already used there for `AppDispatchers`:

- **android / iOS / jvm**: `SentryBackend` (the shared `sentryMain` source
  set) calls `Sentry.initWithPlatformOptions`/`captureException` from
  `sentry-kotlin-multiplatform`.
- **js / wasmJs**: `WebCrashBackend` drives Sentry's browser SDK, loaded from
  Sentry's CDN only when a DSN is configured (#83). The KMP artifact's web
  variants are no-op stubs. Web launch is deferred, and so are its source
  maps (#161).

**The Sentry project.** One org in Sentry's **EU region** (Frankfurt), chosen
at org creation and not changeable afterwards, and **one** project, `muviss`,
for every platform; filter by the SDK's `os`/`platform` tags. One project is
what one baked-in `SENTRY_DSN` gives, and the cost is release health blended
across platforms — which nothing reads, since session tracking is off (#125).
Project settings that the privacy policy relies on: Data Scrubber and default
scrubbers on, **Prevent Storing of IP Addresses on**. Rate limits on individual
DSN keys need a Business plan, so on the free plan Spike Protection is the only
guard against a crash loop eating the quota. The upload credential is an **organization auth token**: it embeds
the region URL, so neither the Gradle plugin nor `sentry-cli` needs
`SENTRY_URL`.

The DSN is baked in via a generated `MuvissBuildConfig` in `:app:shared`,
the same mechanism ADR 0007 describes for the TMDB key: it reads
`SENTRY_DSN` from `local.properties` or the environment, defaulting to `""`.
`CrashReporter.init` with a blank DSN no-ops, so building/running without a DSN (the
default for every contributor and most CI runs) never touches Sentry.

To enable it locally: add `SENTRY_DSN=https://<key>@o<org>.ingest.sentry.io/<project>`
to `local.properties`. In CI: set the `SENTRY_DSN` repository secret (see
`.github/workflows/android-release-build.yml`).

**Where it starts (EPIC 26).** Every host starts reporting *first*, before Koin:
`MuvissApplication.onCreate` (Android), `main()` in the desktop `Main.kt`, and
`IosAppStartup.start` (iOS), all through `MuvissCrashReporting.start` in
`:app:shared`. It used to happen inside a composable, so a process started by
`NewEpisodesWorker`, a Koin graph failure and any pre-first-frame crash were
invisible. `MuvissApp()` still calls `MuvissCrashReporting.ensureStarted()` as a
guard; `CrashReporter.init` is idempotent, so it is a no-op wherever a host
already started, and it starts with reporting *off* if it is ever the first
caller (it cannot know the stored consent). Web has a reporter too (#83): it
loads Sentry's browser SDK from Sentry's CDN rather than
`sentry-kotlin-multiplatform` (which publishes no-op web stubs), and since the
web build has no pre-Koin startup hook to call `MuvissCrashReporting.start`
from, `MuvissApp()`'s `followSettings()` call is the *only* place its consent
is applied, not just a guard — see `docs/PRIVACY.md`.

**Consent.** "Send crash reports" (Settings → Privacy, default on) lives in
`appSettings.crashReportsEnabled` (`10.sqm`). Because reporting has to start
before the graph that opens the database exists, `CrashReportsConsent` reads it
through a short-lived driver of its own, and any failure reads as *on* — the
default. A runtime gate in the SDK's `beforeSend` makes the toggle effective at
once; `MuvissCrashReporting.followSettings()` keeps it in step. The simpler
alternative would be to initialise first and gate afterwards, at the cost of an
opted-out person's crash in that first window being sent.

**`release`, `dist`, `environment`.** `release` is
`<namespace>@<versionName>+<versionCode>` and `dist` the versionCode. The
namespace is per platform (`crashReleaseNamespace`, ADR 0033): Android, desktop
and web report `com.codingpit.muviss`, exactly what the Sentry Gradle plugin
stamps on the R8 mapping it uploads, and they must stay identical or a trace
cannot find its mapping (`MuvissCrashReporting.releaseOf` and
`app/androidApp/build.gradle.kts`); iOS reports `com.codingpit.muviss.ios`, so
its crash gate never reads Play's crashes. `fastlane/sentry_gate.rb`'s
`NAMESPACES` names the same two strings, and a change to either side changes both. `environment` is `SENTRY_ENVIRONMENT`
(env or `local.properties`) if set, otherwise `production` when a release
artefact was requested and `development` otherwise.

**Deobfuscation.** `io.sentry.android.gradle` (`:app:androidApp`) uploads the R8
mapping on release builds when **all three** of `SENTRY_AUTH_TOKEN`,
`SENTRY_ORG` and `SENTRY_PROJECT` are present (env or `local.properties`);
without them it does nothing, so a fresh clone still builds. Nothing here has
been exercised against a real Sentry project yet — see "Sentry test crash" below.

**Scrubbing.** `CrashScrubber` removes `api_key=`, tokens and `Bearer …` from
messages, exceptions and breadcrumbs in `beforeSend`/`beforeBreadcrumb`.

**Version pairing.** `sentryKmp` and `sentryCocoa` move together (see the catalog);
last checked 2026-09-20: 0.27.0 is the latest KMP release and pins Cocoa 8.58.2.

### The Ops Bridge: Sentry and Play reviews to GitHub issues (#300, EPIC 48)

Both connectors share one shape (`fastlane/ops_bridge/`, see its README for how to add a third): a connector polls its source, a sink opens one GitHub issue per new item, an optional reverse mapping acts on a closed issue.

#### Sentry crash to issue (#300, connector #1)

`.github/workflows/sentry-issues.yml` opens one GitHub issue per new **unhandled
production** crash and resolves the crash in Sentry when that issue is closed.
Sentry's own GitHub integration can do the first half automatically only on its
Business plan; this runs on any plan, with the token the Play ramp's crash gate
(`fastlane/sentry_gate.rb`) already uses.

- **Hourly** (and by hand, dry by default): lists `is:unresolved error.unhandled:true
  environment:production`, narrowed to `SENTRY_PROJECT` when it is set, and opens an issue
  labelled `crash` + `from-sentry` for each one that has none. The body is counts and names
  only (short id, culprit, first and last release, events, users, link) and ends in
  `<!-- sentry:MUVISS-N -->`; never a raw event.
- **Idempotent**: the marker is looked up in the existing `from-sentry` issues (open and
  closed, not the search index, which lags) before anything is created, so re-running changes
  nothing. A crash that comes back after its issue was closed does **not** reopen it (#327).
- **Closing a `from-sentry` issue** resolves the Sentry issue *in the next release*
  (`PUT /organizations/{org}/issues/?id=…`, the id from `/shortids/{short_id}/`). Reopening
  does not unresolve it.
- **Token scope: `event:write` is new.** The gate only reads (`event:read`, `org:read`);
  resolving needs `event:write` on the same `SENTRY_AUTH_TOKEN`. Without it the hourly run
  still works and only the close-to-resolve step fails (HTTP 403 in the run log).
- **Secrets**: `SENTRY_AUTH_TOKEN`, `SENTRY_ORG`, optionally `SENTRY_PROJECT` (all already
  set for the mapping upload and the gate). With no token the workflow does nothing.
- **Try it**: Actions > "Sentry issues" > Run workflow (dry run is on by default and prints
  what it would open). Tests: `ruby fastlane/test/sentry_connector_test.rb` and `ops_bridge_test.rb`, run by `pr-guards`.
  Partly run against the live project on 2026-10-14 (#328): a dry run listed the existing
  issues and the crash gate answered for a real release. Not yet run live: opening an issue,
  close-to-resolve and the regressed-reopen path; #328 tracks them.

#### Play reviews to issue (EPIC 48, connector #2)

`.github/workflows/play-reviews.yml` opens one issue per Google Play review of **3 stars or
fewer**, labelled `from-play-review` + `user-feedback`.

- **Daily, not weekly**: the Reviews API returns only reviews **with text**, created or edited
  in the **last week**, and only for production versions. A gap longer than a week loses reviews
  for good (the console's CSV export is the only way back). One issue per review id, so an
  edited review does not open a second.
- **The reviewer's name is never copied** (the repository goes public). The body has the rating,
  app version, Android API level, device model, language and date, and the review text in a code
  fence, so an `@name` inside it cannot ping anyone. Reviews of 4 and 5 stars are praise, not work.
- **No reverse mapping**: closing the issue changes nothing in Play.
- **Owner step: a Play Console grant.** The service account behind `PLAY_SERVICE_ACCOUNT_JSON`
  (the upload account) needs the permission **Reply to reviews** (Users and permissions >
  the account > App permissions). Play has no read-only reviews permission, so the account
  *could* reply; nothing here does, and the key lives only in Actions. Without the grant the run
  fails with HTTP 403 and opens nothing. It also needs the Google Play Android Developer API
  enabled in the account's Cloud project (the upload already needs that).
- Stdlib only: the OAuth token is a signed JWT exchanged at Google (`PlayReviews#access_token`),
  no gems. Try it: Actions > "Play reviews" > Run workflow (dry run is on by default).
  Tests: `ruby fastlane/test/play_reviews_test.rb`. Never run against the live API.

#### Feature requests and bug reports to issue (#448, #449, connectors #3 and #4)

`.github/workflows/feature-requests.yml` opens one issue per completed submission of the in-app
**Request a feature** form (section 13), labelled `from-feature-request` + `user-feedback`, and of
the **Report a problem** form, labelled `from-bug-report` + `bug` + `user-feedback`.

- **Hourly** (and by hand, dry by default). Polling rather than a Tally webhook: Tally's webhook
  sends its own fixed JSON and cannot call GitHub's dispatch API, so it would need a hosted
  receiver, which ADR 0028 rules out. Tally keeps every submission, so nothing is lost between runs.
- **The respondent's email is never copied** (the repository goes public); the issue only says
  whether one was left, and the owner replies from the Tally dashboard. The text goes in a code
  fence, so an `@name` cannot ping anyone. The hidden fields (`version`, `platform`, `os`,
  `locale`) are shown, sanitised, since a query parameter is anything someone types.
- **Capped**: an empty submission is skipped and one run opens at most 10 issues, oldest first, so a
  flood of junk costs an hour at a time. One issue per submission id; re-running opens nothing.
- **No reverse mapping.** Closing the issue changes nothing in Tally.
- **Secrets**: `TALLY_API_KEY` (Tally > Settings > API keys) and `TALLY_FEATURE_REQUEST_FORM_ID`
  (the id `scripts/feedback/tally-form.sh create` printed); `TALLY_BUG_REPORT_FORM_ID` for the Bug
  Report form. With the key or a form's id unset, that form's step does nothing. `scripts/release/owner-setup.sh` asks for both. Scheduled workflows only run from the
  default branch, so nothing happens until this reaches `main`.
- **Try it**: `DRY_RUN=1 TALLY_API_KEY=… TALLY_FEATURE_REQUEST_FORM_ID=… GITHUB_REPOSITORY=… GITHUB_TOKEN=… ruby fastlane/ops_bridge.rb sync tally-feature-requests`,
  or Actions > "Feature requests" > Run workflow (dry run is on by default). Tests:
  `ruby fastlane/test/tally_feature_requests_test.rb`, run by `pr-guards`.

## 5. Branches, the release train and CI (ADR 0025)

### The flow

```
feature/x ──squash──► develop ──(Monday train)──► release/1.3.0 ── every push: tag vX.Y.Z-rcN
                         ▲                          │             → signed AAB → Play INTERNAL
                         │                          │
                         │        Sunday, week 0    ▼
                         │        gates pass ──► Play BETA (open testing), same RC binary
                         │                          │
                         │        Sunday, week 1    ▼
                         │        gates pass ──► PR release/1.3.0 → main, merged as the App
                         │                          │  then beta → production 20% by the same run
                         │                          │  (release.yml: tag v1.3.0)
                         │                          │  ramp 50% day 2, 100% day 4 (play-rollout-ramp.yml)
                         └── back-merge PR ◄────────┘  GitHub Release: the RC's AAB + DMG/DEB/MSI
hotfix/1.3.1 is cut from main (start-release.sh 1.3.1 --hotfix) and goes the same way.
```

Every version walks three stages (ADR 0030). See **Staged releases** below for
the schedule, the gates and where a fix goes.

| workflow | trigger | does |
|---|---|---|
| `ci.yml` | PRs into `develop`/`main`; pushes to `develop`, `main`, `release/**`, `hotfix/**` | build, tests, desktop, iOS, build-logic tests (versionCode) |
| `pr-guards.yml` | PRs into `develop`/`main`, incl. retitle/relabel | `main-source-guard`, `release-notes-guard`, `landing-guard`, release tooling tests |
| `release-train.yml` | nightly 23:00 UTC; the cut acts on `RELEASE_TRAIN_DAY` (default `1`, Monday), judged from the scheduled time, not the start (#714); dispatch | cut `release/<next>` if `develop` has new commits and no version is still in internal; create its milestone and "Release X.Y.Z" issue. The `mergeability` job runs every night, after the cut: each live release branch is merged onto main in memory, and a conflict git cannot resolve raises `release-blocker` (#713) |
| `release-rc.yml` | push to `release/**`, `hotfix/**` | tag `vX.Y.Z-rcN`, choose its Play track (`release_promote.rb rc-track`), build (`android-release-build.yml`), upload to that track (none for a hotfix), record the track on the release issue, pre-release |
| `release-promote.yml` | Sunday 10:00 UTC; dispatch (`dry_run` defaults on) | every gate, then internal → beta, or merge beta's release PR into `main` as the App and promote beta → production (20%). A merge GitHub refuses over `CHANGELOG.md` alone is resolved by the union of both sides and pushed as the App (#712) |
| `release.yml` | release/hotfix PR merged into `main`; dispatch | tag `vX.Y.Z`, delete the branch, on a manual merge promote → production (20%; a hotfix goes to production at the staged fraction or 100%, from its pre-release), desktop installers, GitHub Release, back-merge PR |
| `back-merge-auto.yml` | CI or PR guards finished green on a `back-merge/v*` PR | approve the untouched back-merge PR as the approver App, merge it into `develop` with a merge commit as the App (#890) |
| `release-forward.yml` | a PR merged into `release/*`, `hotfix/*` or `main` | open the fix again into every newer `release/*` and `develop`; a PR into `main` is always a release or hotfix branch (`main-source-guard`), so it is skipped, its own merge having forwarded it, unless it comes from a fork |
| `forward-auto.yml` | CI or PR guards finished green on a `forward/*` PR | approve the forward PR as the approver App and merge it with a merge commit as the release App, only when it is the fix already merged (#573) |
| `release-train.yml` mergeability (nightly, #c) | nightly, for each live release branch | when a release branch's conflict with main is only in `docs/adr/*.md`, release notes, `docs/changelog/` or `CHANGELOG.md`, push the nightly's merge of main to `sync/main-into-release-X` and open the PR into `release/X`; any other conflict stays a `release-blocker` for a person; a sync that depends on an earlier version's unlanded sync is held and not pushed; a release that merges into main again closes its stale sync PR |
| `release-milestone.yml` | a PR opened into `release/*` or `hotfix/*` | milestone `X.Y.Z` on it |
| `play-rollout-ramp.yml` | daily 08:00 UTC; dispatch | raise the production fraction along the ramp; close the release issue at 100% |
| `play-promote.yml` | dispatch | `rollout`, `halt`, `resume` (and `promote`, by hand); `upload` puts a candidate on a track (`tag`, optional `run_id`, `track`, `fraction`, `branch`), a no-op when the track already holds it (#1520) |

A sync PR (`sync/main-into-release-X`, #c) is judged by recomputing the merge from its two parents: the first must be the `release/X` head the PR is based on, the second a commit on `main`, and the merge must be exactly the one the parents give. The approver also needs a non-draft PR with green checks, and approves nothing it cannot recompute. A sync PR that is not approved is left for a person to merge or close; the nightly closes its App-owned sync PR only when the release merges into main again. `release-forward.yml` skips a sync PR only when it is the nightly's own merge, which the same judge the nightly uses confirms (`verify_sync`); a sync-branch PR that is not is forwarded as a fix, for a person to review. A sync branch holding a commit that is not the nightly's own merge is never overwritten: the blocker says so, and a person judges it.

A manual dispatch that changes production (`promote`, `rollout`, and `upload` with `track=production`) waits for the `production` environment's approval; `halt`, `resume`, and uploads to internal or beta do not (#1545). The routine release paths are not gated.

The approval is its own job (`approve-production`) with no concurrency group, and the production change (`promote-production`) takes the `play-promote` group only after that approval passes. A run waiting for approval therefore holds nothing: a `halt` dispatched meanwhile runs at once, and the daily ramp is not blocked by it. Halt, resume, rollout and promote all edit the same staged production release, so they share `play-promote` and never overlap. GitHub keeps one pending run per group (see "A production run replaced before it started" above), so a `halt` queued behind a production change that is itself queued can cancel a `halt` that is waiting: dispatch it again when a halt shows as cancelled.

**Recheck after the approval (#1562).** A production change can wait for days, so the
state the approver saw may be gone by the time it runs. A read-only job
(`snapshot-production`, no environment) records production at the start of the run: its
staged release (the versionCodes, the status, the fraction) and the newest versionCode on
the track. That is the run's first successful read, shortly after the dispatch, not the
dispatch instant: a change made between the dispatch and that read is part of the
baseline, and the recheck does not refuse on it (#1620). After the approval, the work job
reads production again and runs `fastlane/production_guard.rb`, and it refuses the change,
before anything is changed, when, since that baseline:

- **halted**: the staged release is halted now and was not halted in the baseline (a
  release already halted in the baseline is acted on as before; resume is the separate
  action);
- **replaced**: the staged release's versionCodes differ (another release was staged, or
  the staged one completed and left the track), or the newest versionCode on production
  differs.

A change of the fraction alone, from the daily ramp, is not a replacement. A refusal
names the reason and exits non-zero; dispatch the action again to act on the current
state. Halt and resume are not rechecked: they are not gated, and the work job holds the
`play-promote` group from the recheck to its end, so a halt cannot land between the
check and the change.

The snapshot is not in the `play-promote` group (#1563). It opens a Play edit, and Play
invalidates an open edit of the same account when another opens, so it can make a halt's
or the ramp's open edit fail. A halt that Play refuses this way is retried twice after a
pause, by its own job; the ramp is not retried (#1635). The snapshot stays out of the group because one pending run per
group is replaced when another queues, and nothing reports a replaced halt: a snapshot
there could cancel a halt waiting behind a running edit, and the rollout would continue.
Its own group means only snapshots replace snapshots, which change nothing. The approver
is asked only after the snapshot (`approve-production` needs it), and the approval records
the snapshot attempt it was given against.

Limits, stated as they are: a halt that is still refused after its retry fails visibly
and must be dispatched again. The baseline is the first successful read of the run, not
the dispatch instant (#1620). A production change or resume queued in `play-promote` can
still replace a pending halt (#1619).

**Reruns of a failed run.** A rerun of failed jobs keeps the outputs of the jobs that
succeeded, and reruns the failed jobs and the jobs that depend on them. Two cases, and
neither produces an attempt mismatch:

- **Only `promote-production` failed.** The rerun runs that job alone. The snapshot and
  approval outputs come from the first attempt, and their attempt numbers still match, so
  the work job accepts them and asks for no new approval. The recheck still compares
  production with the first snapshot, and refuses if production has moved since (#1614).
- **`snapshot-production` failed.** The rerun runs the snapshot again, and
  `approve-production` with it, so the approver is asked afresh and the new approval names
  the new attempt.

Rerunning one job that already succeeded gives no mismatch either: GitHub reruns the jobs
that depend on it too. Rerunning `snapshot-production` reruns `approve-production` with it,
so the approver is asked again and the approval names the new attempt. The work job's
attempt check is a guard that these rules keep from firing; it refuses the change only if
an approval and a snapshot from different attempts ever reach it.

### Staged releases (ADR 0030)

| When | Stage | What happens |
|---|---|---|
| Monday 23:00 UTC (week 0) | internal | The train cuts `release/X.Y.Z`; the RC goes to the internal track. |
| Sunday after (week 0) | open beta | The same RC binary is promoted from internal to the `beta` track (open testing). |
| Sunday a week later (week 1) | production | `release/X.Y.Z` merges into `main` as the release App (`release.yml` tags it), and the same run promotes the beta build to production at 20%. The daily ramp takes it to 100%. |

- **Up to three versions in flight, one per stage.** The train holds only while
  a version is still in internal, because a new RC would replace it on that one
  track. A version in beta, or ramping in production, does not stop a cut.
- **Production is fully automatic** on the Sunday path: the `production`
  environment's approval is not asked (the gates and the crash gate that holds
  the ramp stand in for it). A manual merge into `main` still asks for it.
- **Production leaves beta before the next version arrives.** The Sunday step
  runs production before beta and promotes production itself, so a newer RC
  never takes the beta track while an older one is still being read from it,
  for every version the release issues track (a build put on beta by hand in
  Play Console is invisible to it; see the gates below).
  If Play refuses the promotion after the merge, the version stays on beta
  with `merged_on` in its marker, and the next run (or a dispatch) retries
  only the promotion, never the merge; the newer beta waits for it.
- **Every step is gated.** A held version says why on its "Release X.Y.Z" issue
  and is retried the next Sunday, or by a dispatch of `release-promote.yml`
  (`dry_run` defaults on: it prints every decision and changes nothing). The gates:
  - an open issue or PR labelled `release-blocker` in the version's milestone;
  - an open PR into `release/X.Y.Z` (a fix in flight);
  - the newest RC is not the branch head (a commit landed after it was built),
    or that RC's `release-rc.yml` run did not succeed;
  - CI on the branch head is not green. Judged per check name: the newest
    finished run that was not cancelled decides, so the duplicate runs the
    release PR starts on the same commit (cancelled by concurrency, or still
    running) neither hold nor clear a version (#699). The Sunday merge does
    **not** wait for the release PR's own checks: the release App's bypass skips
    them, and the branch head's CI, which ran on the push, is the gate (#351).
    Some `main` checks run only on PR events (`Release notes are final`, `PRs
    into main come from release/*`, `Release tooling tests`), so on the Sunday
    path they are skipped too; generated notes never carry `DRAFT:`, and
    nothing on that path reads the notes;
  - the Sentry crash gate (`fastlane/sentry_gate.rb`) finds an unhandled issue
    first seen in that build;
  - another version is still on the beta track (one per stage). This is read from
    the release issues' markers, not from Play: a version promoted to beta by hand,
    or whose marker is missing or stale, is not seen here. Production also checks
    Play itself before merging, that beta's newest build is the RC (#349);
  - for production: the version has not had its full week on beta. A held beta
    step pushes production back with it.
- **A beta step run by hand early in the week keeps the cadence.** Promoted on a
  Monday or Tuesday (a Sunday held on its gates, then dispatched), it is recorded
  as the Sunday before, so production stays due the Sunday a week later. Counted
  as the Monday, production would fall due a day after the Sunday cron and cost
  the whole train a week (1.2.0 → 1.4.0, November 2026). Later in the week the
  step counts as the day it ran. `release_promote.rb` also writes `production_on`.
- **Changelog conflicts resolve themselves unless both sides wrote different text for one version; anything else holds.** `CHANGELOG.md`
  is frozen history: each cut writes `docs/changelog/X.Y.Z.md` (#711), so the
  release branches of versions in flight no longer edit the same lines. A
  branch cut before that still does, and GitHub refuses its merge into `main` as
  not mergeable. When the only conflict is `CHANGELOG.md`, the Sunday step builds
  the merge itself: the union of both sides' version sections, each version once,
  newest first, with main's header. It pushes that to main as the release App
  with a plain push (never forced), then records the merge as usual. A main that
  moved in the meantime holds the step, and the next Sunday retries. Any other
  conflict holds before a PR is opened, and the hold names the paths
  (`fastlane/release_merge.rb`, #712), with the pointer to **A release branch
  conflicts with main** (a person merges main into the branch by hand, #882).
  A dry run says `would self-resolve`; the union is verified (#854) when it is built. If both sides wrote different text for the same version's section, the union refuses it (`Unresolvable`) and the run fails for a person to resolve: merge main into the release branch, resolve that section by hand, and the next run judges it again.
- **The nightly check finds a conflict before the Sunday.** The `mergeability` job
  of `release-train.yml` merges every live release branch onto main, in version
  order, each one on top of the merges before it, in memory. A conflict only in
  `docs/adr/*.md`, release notes, `docs/changelog/` or `CHANGELOG.md` is pushed
  as the nightly's merge of main to `sync/main-into-release-X`, with its PR into
  `release/X`. Any other conflict raises a `release-blocker` issue in its
  milestone, which holds the Sunday step, and one comment on its "Release X.Y.Z"
  issue naming the paths. A sync that depends on an earlier version's sync that
  is not on main yet is not pushed; it raises the blocker "depends on a sync not
  yet on main" and waits. A release that merges into main again closes its stale
  sync PR before the blocker clears. The run fails visibly while any version is
  blocked, a held dependent sync included. A fix clears the blocker and closes it,
  and a rerun adds nothing (`fastlane/release_mergeability.rb`, #713). The
  blocker clears on the next night, so a fix that lands in the meantime holds the
  version until then; to clear it sooner, close the "Release X.Y.Z does not merge
  into main" issue (`release-blocker`) by hand once the branch merges. Do not dispatch `release-train.yml` to re-check: a
  dispatch bypasses the day gate, so the cut runs too.
- **A scheduled run is judged by the time it was due.** GitHub can start a cron
  hours late, past midnight. `release-train.yml` judges its train day from the
  scheduled time, not the start (`scripts/release/train_day.rb`, #714): the UTC
  day of the start less 23 hours, so any start up to a day late counts (a fixed
  6-hour bound skipped 1.7.0 on a start 7h47m late, #1050). The nightly check
  also raises a "Release train blocked" issue the day after a train day that cut
  nothing although develop had changes at the slot.
  `release-promote.yml` needs no such judgement: its due checks compare with `>=`,
  and a beta step run on a Sunday, Monday or Tuesday counts as that Sunday
  (`beta_done_day`), so a late run keeps the cadence (audited under #714).
  Scheduled runs read their workflow files and scripts from the default branch,
  which is `develop`, so a change to them takes effect on the first scheduled run
  after it merges there.
- **A slot's cut is recorded, not inferred (#1249, #1178, #1250).** The train
  cuts for a slot (its scheduled date) and records that slot in two places: the
  release issue's marker (`"slot"`) and a `Muviss-Release-Slot:` trailer on the
  branch's first commit (`start-release.sh --slot`). An issue is the slot's cut
  only when its `slot` is that date and it is not marked `"adopted": true`. A
  branch that records the slot is the slot's cut even with no issue, which is
  what a retry after a failed issue creation finds: the retry creates the
  missing issue and exits, instead of adopting its own branch and reporting a
  stagger hold. An adopted issue (a hand-made branch, or one the train found
  without its issue, `release-issue.sh adopt`) is never a slot's cut, so its
  hold is reported again on the next run. A `cut_on` no longer decides the slot
  for a new issue. Limits: an issue written before the `slot` field (and a branch
  cut before the trailer) keeps the old `cut_on`-on-or-after rule, and nothing
  backfills it, so an adopted issue of that age can still read as a cut; a
  `slot` that is not a real date reads as no match and is not named by the
  unreadable-date hold; a branch with no trailer is adopted as before.
- **Ship release never pushes to a release branch (#882), and resolves a
  CHANGELOG.md-only conflict the Sunday way (#717, #854).** A release PR that
  conflicts with main gets no PR-only checks (GitHub runs none on a PR it cannot
  merge). For `ship`, when the only conflict is `CHANGELOG.md`, the run waits for
  the head's approval, an `APPROVED` review decision, every required context green
  on that head and the newest RC built from it, then pushes the verified union (`release_merge.rb union`, the same
  `verify_union` check as the Sunday step) to main as the release App. Any other
  conflict holds at once with its paths, and nothing is pushed. A PR that conflicted
  before its PR-only checks ran on the head never gets them, so ship holds on it
  every time: merge main into the branch by hand. `merge` never
  resolves a conflict. `release_merge.rb sync` and its push to the release branch
  stay gone. See **A release branch conflicts with main** below.
- **The Sunday union is checked before it is pushed (#854).** When the only
  conflict is `CHANGELOG.md`, the Sunday step builds the union merge and reads it
  back before pushing it to main as the release App (`ReleaseMerge::Repo#verify_union`,
  also run by `rehearse`). The commit must have the parents `[main, head]` in that
  order and one merge base; every path other than `CHANGELOG.md` must equal the
  three-way clean result (main's change where only main changed, the head's where
  only the head changed, and a path both changed differently holds, even when git
  merged it cleanly); and `CHANGELOG.md` must be the union of both sides,
  recomputed. Any difference holds with the path named on the release issue, and
  nothing is pushed. A main that moved since the build holds too (no force).
  Main's own changes since the merge base (for example a hotfix the release
  branch does not contain) pass this check, because they are exactly main's side.
  They were checked when they merged into main, not together with this head, and
  `release.yml` promotes the RC built from the branch head, which does not contain
  them. That gap is tracked in a follow-up issue; nothing here gates it.

### The track a candidate goes to (#1519)

Each candidate is uploaded to the track its version's stage calls for, and the
release issue records where it reached (`rc_track`), once the upload succeeded:

- a `release/*` candidate in the internal stage goes to **internal**;
- a fix to a version already in the beta stage goes to **beta**, and the beta
  week is not reset by it;
- a hotfix is **not uploaded when pushed**: its merge sends the AAB to
  production (see below);
- a version with no release issue goes to internal (as before).

The Sunday beta step reads the record: a candidate recorded on beta is already
where that step puts it, so the step is a no-op and the beta week starts then.
Production still checks that beta carries the candidate before it merges (#349).

### Hotfixes go straight to production (ADR 0030)

A `hotfix/X.Y.Z` candidate never visits Play's internal track or open beta.
Play refuses an upload whose versionCode is below the newest one already on
the track it goes to ("does not allow any existing users to upgrade"). Internal
held 1.9.0-rc1 (1090001) when the 1.7.1 and 1.8.0 candidates were refused there,
so a hotfix cut now could never reach users through internal.

- **Candidates.** `release-rc.yml` tags, builds and publishes the pre-release for
  a `hotfix/*` push, but skips the internal upload. iOS is unchanged.
- **Merging.** Merging `hotfix/X.Y.Z` into `main` runs `release.yml`'s promote
  job. It downloads the candidate's AAB from its pre-release (never rebuilt) and
  runs `fastlane android upload track:production branch:hotfix`.
  `PlayTarget.decide` (`fastlane/play_target.rb`) refuses before the upload if
  production holds a higher code, and does nothing if production already holds
  this one (a re-run). The release notes ride with the upload; listing and
  screenshots stay on the internal lane.
- **Other tracks.** `fastlane android upload track:<internal|beta|production>`
  places a candidate on any track, with the same check. Play allows one
  versionCode per app across every track, so a code already on another track is
  not uploaded again: the lane promotes it from the track that holds it
  (`PlayTarget`'s `:promote`). Overriding to a track that a newer code shadows
  fails with the named track and code, not Play's error. (That the rule holds
  across tracks as Google documents it is still to be confirmed live, #1522.)
- **The fraction** (owner decision, 2026-12-12). If production has a release
  staged (in progress or halted), the hotfix replaces it and goes out at that
  release's fraction, so 1.8.1 arriving during 1.8.0 at 50% goes out at 50%.
  With nothing staged, it ships at 100%. A hotfix whose code is below the
  newest on production is refused whatever is staged. The fraction argument
  of `upload` applies to release promotions only.
- **A fix on beta does not reset the beta week.** The Sunday step still counts
  beta from the original beta step. The release issue does not yet record a fix
  RC's beta placement: that lands with per-track recording (#1530).
- **The ramp** is unchanged: `play-rollout-ramp.yml` times the release from its
  `vX.Y.Z` tag. The Sunday step never reads a hotfix (no release issue), so
  `release_promote.rb` records nothing for it.
- **A hotfix replaces a staged release.** When production has a release staged,
  the hotfix takes it over at that release's fraction. The supersede is a small
  state machine, below; the lane runs it around every production change.
- **A candidate at 20% is replaced** when the next version's Sunday step promotes
  beta to production. The fix must be forward-merged into every newer
  `release/*` branch before then (`release-forward.yml`, #573); an open forward
  PR holds that version's promotion.

#### The supersede state machine (CodeRabbit round 3, #1518)

A production change (a hotfix upload, a promotion to production) can take over
a staged release. Each displaced release's issue marker moves through these
states. Every trigger is re-runnable, and each one observes only what it names.

Both lanes write these marks: `upload` (a hotfix or a track change) and
`promote` (the Sunday step, or `release.yml`, moving beta to production while
an older release is still staged). A promotion displaces a staged release only
when the caller names its code, since Supply otherwise picks the source by
status; a promotion without a code therefore writes no mark. That gap is #1540.

| State | Marker on the displaced release's issue | Reached by | Holds until |
|---|---|---|---|
| S0 staged | stage `production`, no `superseding` | the Sunday step or a hotfix | a production change is about to run |
| S1 marked | `superseding: {by, code}`, stage unchanged | `mark-superseding`, **before** the change | Play lists `code` on production (S2), or it never does |
| S2 confirmed | as S1; Play lists `code` on production | the change happened | `finalize-superseded` runs |
| S3 done | stage `done`, `superseded_by`; issue closed (or open while iOS is still ramping) | `finalize-superseded` → `record_superseded` | nothing: a rerun closes an open issue and does nothing else |

The triggers:

- **`mark-superseding X BY CODE`** (the lane, before the change; not for a
  no-op or a refusal). It observes the marker: an issue with no readable marker
  fails the command, so the change never goes ahead with no recoverable identity.
  Writing the same mark again changes nothing. Not written under `SUPPLY_VALIDATE_ONLY`.
- **`finalize-superseded CODES`** (the lane, before a production change, to
  reconcile what is already confirmed, and after it, with the codes Play lists on
  production when it re-reads them). A run under `SUPPLY_VALIDATE_ONLY` writes no
  mark and finalizes nothing, since it publishes nothing. It observes Play, not the marker's history: a
  mark is finalized only when its own `code` is listed on production. So a
  change that failed before it reached Play stays at S1, and a later change never
  finishes a mark for a change that did not happen.
- **`record_superseded`** (from finalize). It observes the issue's end state, not
  just the stage: DONE with the issue still open, and not held for iOS, is a close
  that did not land, so the next finalize closes it.

Known limit: a mark whose post-change read failed stays pending while its code is
still listed on production. Nothing reads production between releases, so it is
finished by the next production change (an upload or a promotion, which both
reconcile before they change anything), not by the clock. Until then the
displaced release's issue stays open (#1544).

Kill points, and what a rerun does from each:

1. Killed before the mark: nothing changed. The next run plans the change again.
2. Killed after the mark, before the change: S1. A rerun marks the same code
   again (no-op), then makes the change.
3. Killed after the change, before finalize: S2. The next run's first finalize
   (or the noop path) reaches S3.
4. Killed after the save to DONE, before the close: S3 with the issue open. The
   next finalize closes it.
5. Killed between the mark of an earlier change and a later one: each mark is
   finalized by its own code, so a later change cannot finish or lose an earlier
   one.

Limits (documented, with issues): a mark whose change never reached Play stays
S1 until someone removes it by hand (#1528); a comment lost after the save to DONE
is not reposted (#1529); the track a candidate uploads to is read at tag time, so
a stage that moves between tag and upload can misplace it (#1527); whether Play
still lists a long-superseded release on the production track is not confirmed
live (#1522).

The branch needs this change before its next candidate: a branch cut earlier
keeps the old `release-rc.yml`, which still uploads to internal. Merge the change
into `hotfix/X.Y.Z` (a PR into that branch) so the next candidate is built with it.

### Release PR approval (#1521)

A release or hotfix PR into `main` is approved by the approver App, not by the
release App (which authored it and cannot approve it), when every commit on it is
one of three things:

- a fix merged into the branch through an **approved** PR (its base is the
  branch, and it has an approving review);
- on a `release/*` branch, a commit it was cut from **`develop`** with (#1990): the
  commit is on `develop`, by SHA, and it is the squash or merge commit of an
  **approved** PR into `develop`. When `develop` cannot be read, nothing is
  approved. A `hotfix/*` branch is cut from `main`, so this never counts there;
- a **bot notes commit**: authored by `github-actions[bot]` or the release App,
  touching only `fastlane/release-notes/vX.Y.Z/*.txt`, its `.generated` ledger
  (#1991), `docs/changelog/X.Y.Z.md` or `CHANGELOG.md` for that branch's own
  version, and nothing else, and **pushed by the release App** (below). Such a commit
  qualifies on its files and its pusher: its associated PRs and their reviews are never
  read, so a failed read there cannot fail the judgement. A bot commit that
  changes anything else is judged through its PRs, and a failed read for it
  still fails closed (nothing approved).

**Who pushed a bot commit (#1587, #1624).** A commit records its own author and
committer, and anyone with push access can write the bot's there. So the rule also
reads the branch's activity, GitHub's own record of pushes: the first event that
brought the commit must be a push (forced or not) or a branch creation by the release App. It
applies to bot notes commits and to a forward's head, in both forward judges. No
such event is a refusal, and an activity that cannot be read approves nothing. The
record names only the **tip** of each push, so a bot commit below the tip is
refused even when the App pushed it: the train must push its commits one at a time,
as it does. A forward whose head a person pushed waits for a person.

Anything else is refused, and the job summary names the commit. Approval is for
the head SHA only, so a new push is judged again; GitHub still requires the
checks before a merge. `release-pr-approve.yml` runs the judgement
(`fastlane/release_approval.rb check`) once a CI or PR guards run completes, for
the open release PRs whose head is that commit, and approves a PR only when the
judgement passes on that head. It runs through `workflow_run`, so GitHub takes
its definition, and the script it checks out, from the default branch (`develop`),
never from a pull request. The `release-approval` environment's key is released
only to that branch (owner step 1). A head that moves during the judgement is not
approved, and a head that is still running its checks is judged again when the
last of those checks completes. Until the workflow and the script are on
`develop`, nothing is approved and the PR stays with a person.

**Who approves what.** The approver App approves each PR below when its rule
passes, on the head SHA, and a new push (a `synchronize`) is judged again. GitHub
still requires the checks before any merge. The release App never approves its own PR.

| PR | Opened by | Approved when | Refused |
|---|---|---|---|
| `release/*` or `hotfix/*` into `main` | release App | every commit is an approved fix merged into the branch, a commit the `release/*` branch took from `develop` (it is on `develop`, as the merge of an approved PR, #1990; never on a hotfix), or a bot notes commit, and every check on the head has finished and passed, with every commit status on it `success` | the refused commit is named, or the unfinished or failed check or status |
| `back-merge/vX.Y.Z` into `develop` | release App | its file list is only the release notes of `vX.Y.Z` (`fastlane/release-notes/vX.Y.Z/*.txt` and its `.generated`, `docs/changelog/X.Y.Z.md`, `CHANGELOG.md`), it merges cleanly, and its checks are green | the first file that is not notes, or the check. Both the head's change since the merge base and what the merge changes in `develop` are checked, so a note that `develop` moved since is judged at its new path (#1625) |
| `forward/pr-N-to-TARGET` into `develop` or `release/*` | release App | it is one commit beyond its base (not empty, and no second commit), that commit's recorded committer is the release App (the identity the commit names, not a verified signature), the release App pushed it (#1624), it changes the same lines, in the same order and with the same file operations, in the same files as the merged PR #N, with the same unchanged lines around each hunk (line numbers ignored, #1608), its diff shows every line GitHub counts as changed (#1595), it merges cleanly, and its checks are green | an **empty** forward is never approved: the workflow posts one comment per judged commit, starting "Empty forward at commit `<sha>`", and logs the refusal as `refused: empty forward: close`; a new head that is still empty gets its own comment; the approver does not close it |
| a merge of `develop` into a release PR's head | a person | never by this rule: develop's approved commits count on a release branch, but the merge commit itself has no PR | the develop merge commit is named |

Each fix PR's review standing is each reviewer's last decisive review: an approval
that a later request for changes overturned does not count, and a later comment does
not erase an approval. A refusal is a successful run with the reasons in the job
summary. A head that moved during the judgement is a stale target (exit 5), not a
refusal, unless the judged commit was refused on its own: the run succeeds, approves
nothing, dismisses clean (an approval on a head that came back is kept), and the run
for the new head judges it. A judgement
that could not be made (an API error) fails the job and approves nothing. A read that
GitHub answers with a secondary rate limit or a 5xx is tried again up to three times first
(after 5, 20 and 60 seconds, within one deadline for the whole step); when that runs out the
job fails and its summary says so, and a rerun later judges the PR (#1584). Writes (the approval,
a dismissal) are never retried. It is not a
refusal either: its cleanup is the clean one, so an approval that still stands behind the
live head and base is kept, and only an approval for another head or base is dismissed.
Only a refusal withdraws the approval on the judged head (exit 1). A refusal of a forward's
change, or of a check that has not finished, and of nothing else (exit 8) leaves a tree-verified one standing (#1626, below).
GitHub computes whether a PR merges cleanly in the background. The judge's first read of a back-merge or a forward
usually has the answer, and then that answer stands: a clean answer can approve, a conflict refuses, and the final read's
mergeability is not consulted, so a final read that reports it unknown does not give exit 6. The final read decides only
when the first read reported mergeability as not computed yet and no other rule refused the PR: it is then repeated up to
three times (after 5, 10 and 20 seconds, #1542) while the PR keeps the same head and base, a clean answer
approves, and a conflict refuses. One still not computed then (exit 6) is not a
refusal: nothing is approved and nothing is
dismissed because of it, and the job summary says to rerun the PR's checks to have it judged again. The clean dismissal
every judged PR gets before the judgement still runs, so an approval the live target does not stand behind (one for
another head or base, or one with no base marker) may already be gone by then.
A back-merge that nothing refused is judged once more, on the merge GitHub has made of it with the current `develop`
(the PR's test merge). When that merge is missing or was made on an older `develop`, the result is the same exit 6 (#1625).

A back-merge is judged on what its merge would introduce, not on its history:
a back-merge that a person resolved by merging `develop` in is approvable when
the only files left are its notes, because `develop`'s tree wins everywhere else.
A forward into `release/*` is approved too, so a fix forwarded into a release
branch passes the release rule once it is merged there (the merge commit then
names that approved PR). A merged forward counts in one of two ways. A forward whose
standing approval is the owner's or CodeRabbit's, with no other approver, counts as
it is, with no automatic comparison: that is how a manually resolved forward
qualifies (see "A manually resolved forward" below). A forward approved by the
approver App counts only when it passes this rule's forward check, which the release
rule runs again on the merged forward. When that check refuses its change, for any reason (a binary
file, other lines around the edit, a restored file, a rename across versions), the tree rule decides instead:
`forward-approve.sh verify` applies the original's change to the forward commit's parent,
both pinned by SHA, and the forward counts when that gives its tree (#1608). The text of
the approval is never the evidence.

Two bash workflows still decide some of these PRs on their own, and their results can
differ from this rule's:

- `back-merge-auto.yml` owns an untouched tagged back-merge (its head is the release
  tag's commit): it approves and merges it, and this approver skips it (see "Which
  workflow owns which PR" below).
- `forward-auto.yml` (`scripts/release/forward-approve.sh`) judges forwards by
  rebuilding the cherry-pick and comparing git trees. It can approve a clean forward
  that changes a binary file, which this rule refuses because a binary diff does not
  show its content. It is also the authority on *where* a change lands: this rule
  sees only the lines around each hunk, so it holds a forward whose surrounding lines
  differ, and it cannot tell apart two sections whose surrounding lines are the same
  (#1608). A forward that restores a file its target deleted is refused here too (#1601).
  When the original renames another version's notes into the target's own, the forward keeps only the new file, so this
  rule compares that file itself (mode and content) on both commits, and every other path line by line (#1593).

All three approve as the approver App. Tell them apart by the review body: this
rule's approval ends with a `release-approval: base=… ref=…` marker,
`forward-auto.yml`'s has the same marker followed by `release-approval:tree-verified`,
and `back-merge-auto.yml`'s has none. Before judging a PR,
`release-pr-approve.yml` runs a clean dismissal: it dismisses the approver App's
approvals that are not on the live head with a marker for the live base commit and
branch (a PR the back-merge workflow owns is left alone). The two forward workflows do not
make the same decisions, so a tree-verified approval on a forward survives a refusal here
when it is only about the change (a binary file, other lines around an edit) or about a check
or commit status that has not finished, while the head, the base commit and the base branch are the ones it names (owner decision of
2026-12-25, #1626). Every other refusal dismisses it: the original's approval was withdrawn, a
check or a commit status on the head is red (required or not, and also when another is still running), the PR conflicts. So does a push, a
base move or a retarget. `forward-auto.yml` asks the same questions before it approves and again right before it
merges: the original's approval (`forward-approve.sh decide`) and any red check or status
(`release_approval.rb red`), so it does not approve again what this judge dismissed (#1971).
It does not wait for a check that is not required. A red check that is rerun green starts it again only through a `CI` or
`PR guards` run; for any other workflow, rerun one of those too.
A withdrawn approval on the original starts no run: the dismissal happens on the next run for the forward's head. This rule's own approval still goes with
its refusal.

**Commit statuses (#1586).** After the check runs, the judge reads the head's commit
statuses and refuses one that is not `success` (pending, failure or error), naming its
context. A head with no statuses passes that step, but at least one check run is always
needed. A status that turns green later starts no run: rerun the PR's checks to have it judged again.

**A cancelled check.** A GitHub Actions job cancelled before it got a runner (its job record has `runner_id` 0 and no
steps) ran nothing, so it counts as not finished: nothing is approved on it, and it dismisses no tree-verified approval. A job
cancelled on its runner is red, and so is a cancelled check of another app or a job whose record does not say. A job GitHub ends
without a runner under another conclusion (`failure`, `timed_out`) is red too: only `cancelled` is looked up.

**What the approval rule reads (#1521).** A back-merge or a forward is judged on the
comparison of its base commit with the head being judged, both read by SHA, so a head
that moves during the judgement cannot change what was read. That comparison lists at
most 300 files: a change that reaches the limit is refused, and a person judges it. A
forward must be one commit ahead of its target, and that commit must have exactly one
parent and the release App as its committer, as `forward-approve.sh` requires: a merge
commit, or a commit the comparison does not list, is held for a person. A
forward's original is judged from its merge commit against that commit's first parent.
When the target is a release branch, the other versions' release notes are dropped from
the original first, as `forward-fix.sh` drops them, and a forward whose change includes a
binary file is refused, because a binary diff does not show its content. A header's
path is read the way git writes it: a non-ASCII or special name arrives C-quoted with
octal escapes, and both forms name the same bytes.

The approval is bound to the PR's head **and** base as the listing read them: the base commit and the base branch name. Each
approval names both in its body (a marker the approve step writes), and an approval counts as current only when its commit is
the live head and its named base commit and branch name are the live ones. A refusal dismisses the approval on the refused
head (except a tree-verified one when only a forward's change was refused or a check has not finished, #1626) and any approval judged against another base; a base change dismisses every approval that does not match the live target,
and an approval that names no base, or names a commit without a branch, is dismissed too, so the run that judged the live
target approves it again. A PR retargeted to another branch that points at the same commit is a different target, so its
approvals do not stand. A base commit or branch that differs from the listed one, before or during the judgement, is a stale
target (exit 5), not a refusal: nothing is judged on that base, so the workflow dismisses clean (an
approval the live target does not stand behind goes, one that does stays) and moves on to the next PR. Every
dismissal reads the PR's ownership again on its own live read and leaves a back-merge the back-merge workflow owns alone,
so a retarget away from `develop` and back between the `owned` read and the cleanup does not remove that workflow's approval.
A release, hotfix, back-merge or main-into-release sync head on a base this rule does not judge (a back-merge retargeted from `develop` to `main`, say)
is not judged, but it gets the same clean dismissal first, so an approval judged against its old base does not stay standing.
The approve step reads both again right before it submits (`release_approval.rb still`). When this head already has a
standing approval for that target, the step reads the target again after it reads the saved review, before it reports the
approval as current: a base that moved meanwhile goes through the same cleanup and summary as above, and nothing is approved
in place of a dismissed approval in that run.

**A push during the cleanup (#1597).** The cleanup compares each approval with the live head, and a push can land right
after. So it reads the head again after its pass, and repeats the pass, listing the reviews again, when the head moved:
three passes at most, and a head that still moves fails the job. The window that is left is a push after that last read.
The approval of the older head then stands until the run for the new head's checks dismisses it.

**A dismissal is not atomic (#1640, accepted).** GitHub's dismissal takes a review id and nothing about the PR's target, so
a base that moves away and returns between the cleanup's live read and its dismissal costs an approval that is current
again. The window is about one API call, and it fails closed: it only ever withdraws an approval. After a
retarget and back, `PR guards` runs and the PR is judged again by itself. When the same branch's base commit returns, nothing
starts a run: rerun the PR's latest `PR guards` or `CI` run, or push to the PR.
A dismissal another run already made is not a failure: the review is read again, and `DISMISSED` counts as done (#1585).

Compatibility: an approval posted before the branch name was recorded has no name in its marker, so it is treated as stale
and the approve step approves the live target again. That is a one-time re-approval, not a loss of protection.

A fix (an ordinary PR merged into a release or hotfix branch) counts any standing approval, bots included, and a PR a bot
opened counts too when it is approved. That is the base behaviour, restored at the owner's decision: an earlier change had
narrowed it to approvals from people and refused bot-opened fixes, and both narrowings are reverted. A forward's original
keeps the strict rule: the owner or CodeRabbit, with no other approver.

The judge also reads the PR's state at the final read: a PR that is closed or a draft by then is not approved, whatever its
SHAs say (`release_approval.rb still` exits 4 and the approve step skips it). A draft is never judged, so on an open draft
that read first runs the clean dismissal, whatever moved: an approval for an older head or an older base goes, and one that
matches the live target stays. The listing includes open drafts for the same reason: a release, hotfix, back-merge, forward or
sync head that is a draft gets that clean dismissal and nothing else (no ownership read, judgement or approval), so a run for its
head (a push, or a rerun of its checks) withdraws an approval it no longer stands behind (#1636). Every run of the workflow
also gives that dismissal to all the open drafts with such a head, whatever commit the run is for, because a base that moves
starts no run for the draft; the push that moved it runs CI on the base branch, which starts one. A draft made ready before that
run completes keeps the old approval until something runs for its head. A closed PR is left alone.
The judged branch name is passed to the dismissal, so a refusal for one branch never dismisses an approval that stands for
another branch at the same commit.

The judge reads only what can still change its verdict. A refusal it has already confirmed is returned before the next
read: the PR's own shape (branch, author, target, a confirmed conflict, then a draft) before the comparison, a back-merge's file
allow-list or a release PR's commits before the head's checks, a forward's original before the forward's checks, the
original's merge, branch and author before its reviews, a red check before the commit statuses, both before the original's patch (on a forward an unfinished check waits for the statuses, since a red one there decides more), and what the
original's patch alone decides (a rename of this version's notes into another version's, a binary change) before the forward's diff. A release PR's
commits are judged one at a time: a commit with an incomplete file listing is refused before its PRs are read, one with no
PR merged into the branch before any review is read, and a refused commit is reported even when another commit cannot be
read. A read that fails after a confirmed refusal would otherwise end the run unjudged (exit 2), whose clean cleanup keeps
an approval the refusal withdraws. With no refusal established, every read stays mandatory, and one that fails fails the
run. The ownership read stays first: who owns a back-merge decides whether anything here judges or dismisses it. The order
is written once, in `fastlane/release_approval.rb` ("The read order"), and a table test makes each read fail in turn.

The refusal cleanup leaves a PR that is closed on its live read alone, and keeps, on a PR that is a draft on that read, the
approval its live target stands behind, as the clean dismissal does.

A draft is a state of the PR, not a verdict on it (review on #1558, round 32). A back-merge, forward or sync PR that the judge
reads as a draft, with nothing else on the PR object refusing it, exits 7: nothing is judged, approved or refused, the workflow
dismisses clean (an approval the live target stands behind is kept, so a PR made a draft during the judgement and ready
again before the cleanup keeps it; one for another head or base goes), and the job summary says to rerun its checks, or
push to it, once it is ready. A draft that the PR object also refuses (a confirmed conflict, a wrong target) exits 1 for
that reason and takes the refusal cleanup. A draft whose head moved during the judgement is a stale target (exit 5).

The judge compares a diff by what it changes and the unchanged lines around it: the paths (read from the rename and copy lines or the ---/+++ lines, so a path
containing " b/" is read whole), the file operations and modes, the ordered edits, and each hunk's lines without its line numbers and heading. A rename's similarity score is not part
of that comparison, and neither is a `\ No newline at end of file` marker after an unchanged line (one after an added or
removed line is part of the edit).

The re-read is the last gate before the submission, and the target is read once more after it: a PR closed or made a draft in between has the review it just received dismissed (#1613); a retarget in that gap is the window that remains (#1599).

**Which workflow owns which PR (#1558).** Two workflows act on a back-merge into develop,
and they must not both act on the same PR. `back-merge-auto.yml` merges a back-merge
the release App opened when its head is exactly the release tag's commit, once that
commit's required checks have passed (`scripts/release/back-merge.sh decide` decides the
first part; the workflow waits for the second). `release-pr-approve.yml`
(the approver App) judges the other release PRs and back-merges. For an untouched,
tagged back-merge it first asks `release_approval.rb owned`, which runs the same
`decide` predicate: when it says yes, the approver neither judges, refuses nor
dismisses that PR, so a refusal can never remove the approval the merge needs. A
back-merge that moved past its tag, or carries anything the tag does not, is not owned
by `back-merge-auto`, and the approver judges it as before. The ownership check needs
the `RELEASE_APP_SLUG` repository variable: when it is missing, `owned` returns false and
the old behaviour returns (every back-merge is judged), and the approver job logs a
notice saying so. Without the variable the approver still never dismisses what may be
`back-merge-auto`'s approval: on a back-merge into develop whose head is its release
tag's commit, an approval on that head with no base marker is kept (the approver's own
approvals carry the marker, so a stale one of those is still dismissed).

**Invalidation on a push (#1521).** Main's ruleset dismisses a stale approval when its
head moves (`dismiss_stale_reviews_on_push`, an owner decision of 2026-12-15), and
`scripts/release/owner-setup.sh` creates it that way. `require_last_push_approval` stays
off. Develop and the release/hotfix ruleset are unchanged (develop's stale dismissal stays
off, #986). The owner set the flag on the existing main ruleset by hand; the script only
creates a missing ruleset, so a fresh setup gets it from the script. The approver App
then re-approves each safe head on the run for it, so a push to a release PR costs one
approval round, not a person's review.

This workflow adds a second, in-repository invalidation for the same PR, which covers
the gap GitHub cannot: a run that refuses, holds or moves on a head dismisses every
approval the approver holds on the PR (except a tree-verified one on a forward whose head and
base are unchanged, when only its change was refused or a check has not finished, #1626), and before judging, every approval for an earlier
head is dismissed. A dismissal that fails fails the job, so a stale approval is never left
standing silently. The approver's token already has the pull-request write it needs to
approve, so no permission is added. Until the run for the new head completes (CI first,
then this workflow), the ruleset's dismissal is what removes the old approval.

**Owner steps** (not done by this change):
1. The `release-approval` environment exists, with a deployment branch rule that
   allows only `develop` (the default branch), so a pull request's branch cannot
   reach the key. It holds the approver App's `APPROVER_APP_ID` and
   `APPROVER_APP_PRIVATE_KEY`, the same credentials `back-merge` holds.
   `scripts/release/owner-setup.sh` writes only the `back-merge` environment until
   the change that adds `release-approval` to it lands, so until then create
   `release-approval` by hand, with the same two secrets and the `develop` branch
   rule as `back-merge`. Once that change has landed, the script checks and writes
   both environments.
   To rotate the approver App's private key, generate a new key on the App's settings
   page, store it as `APPROVER_APP_PRIVATE_KEY` in both environments
   (`gh secret set APPROVER_APP_PRIVATE_KEY --env back-merge < '/path/to/new-approver-key.pem'`
   and `gh secret set APPROVER_APP_PRIVATE_KEY --env release-approval < '/path/to/new-approver-key.pem'`,
   with the example path replaced by the downloaded key's path: the key arrives on
   stdin, not in the command line). GitHub reads an environment's secrets when a job
   starts, so a job that started before the change still holds the old key: one in
   `forward-auto.yml` can still be checking the PR before it mints its token. Let the
   jobs that were already running finish, then delete the old key on the App's page.
   A job that still fails when it mints its token only needs a re-run, which reads the
   new key. Only secret names appear here; the key itself never goes in
   a command line or a file in the repository.
2. Set the repository variable `RELEASE_APP_SLUG` to the release App's slug, so
   its notes commits are recognised as bot commits.
3. Let the change reach `develop` (the default branch): the workflow and the script run from there.

### A release branch conflicts with main

**Ship resolves a `CHANGELOG.md`-only conflict itself (#717, #854).** With
`action=ship`, a conflict whose only path is `CHANGELOG.md` is resolved without a
hand edit, once the head is approved, the PR's review decision is `APPROVED` (a
request for changes holds it), every context the rules require is green on
that head, and the newest RC is built from it. The run builds the union of both sides (the same
`ChangelogUnion` rule as the Sunday step) and the run stops, for a person to resolve, when a version's section differs on the two sides; the union that is built is then read back with `verify_union`
(parents `[main, head]`, every other path the clean three-way result, the
changelog recomputed), and pushes it to **main** as the release App with a plain
push that holds if main moved, or if the release branch is no longer at the
approved head when the push starts. It never pushes to the release branch. GitHub then
marks the PR merged, and `release.yml` should tag the merge commit (not yet run
live: a PR closed by a push, rather than by `gh pr merge`, is unproven, and the
run's summary asks for the tag to be checked). The required contexts are read
on the head the PR had before the conflict, not on the union, and a context that
has not reported on that head holds the run. The union commit itself gets no
checks: the PR-only contexts never ran on it (#882), so, as on the Sunday step
(#854), nothing reads it. Any other conflict holds at once, with its paths.
`action=merge` never resolves a conflict.

When a `release/X.Y.Z` PR cannot merge into main by that route, a person merges
main into the branch by hand. Nothing else does it. That is the case when:

- ship holds on a path outside `CHANGELOG.md`;
- `merge` says `conflicts with main`, or the Sunday step holds on a conflict
  outside `CHANGELOG.md`;
- ship holds on a required context that never reported on the head because the
  PR conflicted before its PR-only checks ran (for example `Release tooling
  tests`): GitHub runs no `pull_request` checks on a conflicted PR, so a retry
  against the same head never clears it. The context stays required; the hand
  merge gives the PR a new head that merges cleanly, and the checks run on it.

The same runbook clears a drift hold (main carries a change the candidate was
not built from; see the section after this one). A drift hold needs no conflict.
When `git merge origin/main` in step 1 finishes cleanly, git has already made the
merge commit: skip step 2 and the `git add`/`git commit --no-edit` of step 3, and
continue with step 3's checks and push, then steps 4 to 6 (new RC, beta
promotion, approval).

1. In a worktree of the release branch: `git fetch origin && git switch release/X.Y.Z && git merge origin/main`.
2. Resolve each conflict. For `CHANGELOG.md`, keep one `## X.Y.Z — date` section
   per version, each once, newest first, under main's header (the same rule as
   `ChangelogUnion`). Any other conflict is resolved by reading both sides; if the
   two sides cannot be reconciled, stop and say so on the release issue.
3. Stage each resolved file and complete the merge: `git add <resolved paths>`
   then `git commit --no-edit` (after a clean merge there is nothing to commit;
   skip to the checks). Run the checks you can locally that CI would run for
   the files you touched, then `git push origin release/X.Y.Z`. The push sends the
   merge commit; without the commit the ref does not move and no new CI run or RC
   starts. The release branches are checks-only
   rulesets (no approval, no PR), so the owner's push is allowed; the push is not
   a PR, so `release-forward.yml` does not run for it, and the merge needs no
   forward (main's changes reach develop through the back-merge).
4. The push starts CI on the new head and `release-rc.yml` builds a new RC
   (`vX.Y.Z-rcN+1`) that goes to the internal track. Wait for both to be green.
5. If the version is already on beta, production needs the beta track to carry the
   new RC (`beta_has_rc`). Nothing moves a new RC onto beta by itself: the Sunday
   beta step runs only while the version is internal. Promote the new RC from
   internal to beta by hand (Play Console, or `bundle exec fastlane android beta
   version_code:N`) before the Sunday step, or it holds on the beta track.
6. Approve the new head (`ship` requires an approval of the head it merges), then run
   `ship-release.yml` (`action=ship`). Nothing from before the push carries over:
   an approval of the old head does not count.

**Limits of the manual merge (#882, #717).** A hand merge has no bot in the loop,
so: its merge commit is not checked by the union guard (the `ship` union is, the
Sunday one is too); nothing enforces that the hand resolution is the union; the new
head is not compared with what was approved before, so a bad resolution is
caught only by tests and review; a missed beta promotion is caught only by the
Sunday hold on `beta_has_rc`, not by the manual run; and it depends on one
person remembering all six steps. Possible later improvements, to revisit:
(a) a bot merge through `release_merge.rb` with the union guard and a release
candidate gate on the result, which #882 ruled out for now; (b) running the
release guards on `push` to `release/**` and `hotfix/**` (the option #882 left
open), so a hand push is judged before it is tagged; (c) a `ship` step that
checks the beta track before it waits, so the missed promotion fails early.

- **Rehearse the Sunday merge without moving main (#732).** Dispatch
  `release-promote.yml` with `rehearse` and `version` (`rehearse_push` also puts the
  merge commit on `rehearsal/X.Y.Z` as the App, then deletes it). It prints the
  verdict, the tree and the paths the merge changes; main does not move.
- **A production run replaced before it started (#885).** The Sunday step and the
  daily ramp share one concurrency group, `play-promote`. GitHub keeps one pending run
  per group, so a newer run that queues cancels an older one that has not started,
  without running a job, and nothing else says so. Both schedules stay: the ramp runs
  daily at 08:00 UTC, the Sunday step at 10:00. Each production run starts with
  `fastlane/replaced_runs.rb`, which finds the production runs of the last three days
  that were cancelled before their production step began (for release.yml, its promote
  job: a merge's promotion can be replaced after its tag job ran), and posts one comment per run on every open
  "Release X.Y.Z" issue, with a marker so it is posted once. The comment names the run
  and its link. **Nothing re-dispatches it:** a person decides whether the step is still
  due, and re-runs it: `gh workflow run release-promote.yml -f dry_run=false` for the
  Sunday step (`dry_run` defaults to true, so a bare dispatch only evaluates; run that
  first to see what it would do), `gh workflow run play-rollout-ramp.yml` for the ramp.
  A dry run records nothing, and is never reported as missed: the API lists no dispatch
  inputs, so `release-promote.yml`'s `run-name` puts the mode in the run's title (`Release
  promote` for the schedule, `: dispatch`, `: dry run`, `: rehearsal`), and only a
  schedule, an acting dispatch or a ramp run counts. A run whose `promote` job was
  skipped (a rehearsal) never counts either. A run that finds nothing is silent; a read or
  write that fails is a `::warning::` and never holds a release.
  - **What it cannot detect:** a replaced run when no production run starts afterwards
    (the record waits for the next run, and a last run never records anything); a
    manual cancel, which reads the same as a replacement; a replaced run older than the
    three-day window; anything but the two production workflows; a `release-promote.yml`
    dispatch from before the `run-name` existed (its mode is unknown, so it is not
    reported). It also cannot say whether the replaced step was still due, which is the
    person's call.
  - **Before it can be trusted:** the `actions: read` and `issues: write` the record uses
    come from the workflow's own token. A live run (a replaced run in a real queue) is
    the only proof that the listing sees a cancelled-before-start run as one; the tests
    use recorded API shapes.
  - **Possible later improvements:** a daily watchdog job that records without waiting
    for the next production run; removing the overlap (the ramp skips the Sunday, so
    the two never queue together); or a record in a channel the owner reads, not only the
    release issue.
- **Brakes.** `gh workflow run play-promote.yml -f action=halt` stops a production
  rollout (the ramp leaves a halted release alone until `resume`). A
  `release-blocker` issue or PR in the milestone holds the next Sunday step. The
  Sunday step does not read Play's halt state, so a halted release can still be
  moved to beta or merged into `main`: halt it, and put a `release-blocker` on
  its milestone, to stop both.
- **Where a fix goes.** A fix for a version in flight is a PR into
  `release/X.Y.Z` (or `hotfix/X.Y.Z`), labelled into that milestone
  automatically. When it merges, `release-forward.yml` opens it again, as the
  release App, into every newer open `release/*` branch and into `develop`, each
  linking the original. A forward PR that conflicts is still opened, and it carries
  the pick with its conflict markers in place, so the change is visible and a person
  resolves it there. A binary file has no markers: git keeps the target's bytes, the PR
  says so under "Binary conflicts", and before merging a person compares each such path
  with the original fix and applies its change by hand; it is never an empty commit; an open forward whose target gets the fix another way is closed with a comment, and its branch is deleted when it is this repository's own, only when the forward bot runs for that forward's original PR
  (owner decision 2026-12-15, after the 2026-12-13 close left a line without its fix).
  Only a docs/ADR conflict that both sides changed is resolved by the bot, keeping
  both sides' lines (a union). The PR carries `needs-owner`, and a person must judge the
  union before it merges. The auto-merge (`forward-auto.yml`) never merges it, but the
  App's approval workflow (`release-pr-approve.yml`, judged by `release_approval.rb`) can
  still approve it, because that judge does not refuse unions yet (#1656). A code
  conflict, or a file the line lacks, is a person's too. A forward PR that conflicts
  stays open for a person.
  It is opened with `needs-owner` beside `no-landing`, so `needs-owner-notice.yml`
  posts the notice; remove the label once it is resolved. A forward PR into a release branch holds that
  version's promotion until it merges. Each push to a release branch is a new RC.
  Two conflicts open no PR. The first is a fix whose cherry-pick leaves nothing to commit
  (a deletion of a file the line modified, for example). The second is a conflicting
  submodule pointer (a `160000` stage), even when other changes of the fix would make the
  forward nonempty: the bot refuses it before it stages anything. In both, no branch is
  pushed and no PR is opened, so no PR holds promotion; the only signal is the
  `needs-owner` issue the bot opens (`Forward #N to TARGET needs a decision`). Close it
  once a person has decided. A resolved pick whose commit a hook refuses is a failed run,
  not a conflict: nothing is pushed and the run exits non-zero. So is a pick git refuses
  outright (an untracked file in the checkout that it would overwrite): it is never
  taken for "already there".
  A hand edit to the release notes (`fastlane/release-notes/`), which exist only
  on the release branch, makes git report a delete/modify conflict, which the
  forward resolves by itself: it takes the notes as the release branch wrote
  them and continues, so the PR carries them (#529) and nobody has to step in.
  A notes file that both branches changed still opens as a conflict when the
  target may receive it (develop, or that version's own line). On a release line,
  another version's notes are left out of the forward instead: the target keeps its
  copy, and the script resolves the conflict by itself (below). Only a note whose
  leaving-out would drop a change of the fix stays a conflict for a person.
  **CodeRabbit does not review a forward PR** (the App authored it, and it skips
  App-authored PRs). `forward-auto.yml` approves and merges one only when it is
  provably the fix already merged (see **Forward PRs** below). Every other forward
  PR, a conflicting one included, stays open for a person: approve it, or resolve
  it on its branch and merge it, as #528 did for #527. Its job summary says why.
- **Merges into main.** `main` takes only `release/*` and `hotfix/*` heads
  (`main-source-guard` in `pr-guards.yml`, ADR 0025), so a PR into `main` from any
  other head cannot merge and nothing is forwarded from one. A release or hotfix merged
  into `main` from this repository is skipped: its own merge already forwarded its fix.
  One from a fork is forwarded like any other fix, and its forwards are held for a
  person: `forward-approve.sh` approves only originals merged into a release or hotfix
  branch (#1559).
- **Present or not (the one rule).** `forward-fix.sh` decides per target, before
  it cherry-picks anything. A fix is **present** on a target when every path the
  fix changes, outside the release-only notes and the changelog, holds the same
  file mode and blob on the target as in the fix commit (so a mode-only change, such
  as an executable bit, counts); a path the fix deletes must be absent there too.
  The paths are read NUL-separated from `git diff --raw -z`, so a non-ASCII or quoted
  path is compared as the bytes it is. The comparison is on the resulting state, so a
  fix that landed by another route (a squash, a copy) counts, and a target that differs
  on any one path does not, so a line lacking the fix is never skipped. A lookup that
  fails is not present either (the check fails closed). The release notes and changelog
  count only where they are forwarded: a line compares its own version's notes, and
  develop compares every version's; another version's notes are dropped on a line and
  never count. A fix whose only changes are other versions' notes is never present.
  The target is read again just before the forward is published, so a fix that reached
  it meanwhile opens no PR; this narrows the window in which two forwards of one fix can
  both open, it does not close it (#1561).
  - Present: no PR, no branch, **no new RC**. The line's existing RC is the
    carrier. An open forward PR for that line is closed with a comment. Present
    means the line has the fix's code, not that a candidate built from it was
    published. Check the carrier even when the line's latest RC run succeeded: a
    successful run can predate a fix pushed afterwards, and the presence check reads
    the branch, so it still says present and opens nothing. Find the commit the
    candidate was built from (the run's head SHA, or the tag's commit) and check that it
    contains the fix. If the latest run failed before it published, the line has no
    carrier: rerun that run only while its commit is still the branch head. A rerun
    builds the commit that run used (and reuses that run's tag when its tag job had
    succeeded), so it lacks a fix pushed after that run. When the branch has moved past
    the run's commit, or the candidate lacks the fix, push a new commit with no skip
    marker in its message, pushed with the release App's token. That push starts a new
    RC run from the branch head. A push made with `GITHUB_TOKEN` starts no RC run (the
    header of `release-rc.yml` says so), and a commit whose message quotes a skip marker
    starts no push or pull request run at all.
    If the line's version is already tagged, that push fails the RC tag job and builds
    no candidate. A person deletes the leftover branch, and the fix ships in a new
    version, as under "Not present".
  - Not present: the forward opens unless its cherry-pick comes out empty (below). A
    code conflict still opens it, with its markers in place (a binary file has none, and
    the PR names it), for a person. A conflicting submodule pointer opens no PR at all, as
    above. The merged
    forward is a push to the release branch, so it is a new RC on that
    line's own track. Unless that line's version is already tagged: a release branch
    can outlive its shipping, because its delete is best-effort (`release.yml`
    logs a notice and goes on). Its next push then fails the RC tag job before it
    builds anything (`release-rc.yml` refuses `v<version> is already released`), so
    no pre-release exists and the fix reaches only that branch. The fix ships in a
    new version; a person deletes the leftover branch so later forwards stop
    targeting it.
  - Not present, but the cherry-pick is empty: the presence check compares blobs, so
    a later commit on the target that edited the same file reads as not present, yet
    the pick can still come out empty because the target already holds the change.
    Then the forward opens no PR, pushes nothing and starts no RC; it logs
    `already there, skipped`, or `nothing left once the other version's release notes
    are skipped` when the fix also carried another version's notes (the bullet below).
    Check the line's candidate for the fix, as under "Present": when the candidate's
    commit contains the fix, that RC is the carrier. When it lacks the fix, push a new
    commit with no skip marker, using the release App's token, as described there.
  - A fix whose only changes are another version's release notes or changelog: the
    forward opens no PR, pushes nothing and starts no RC, and it logs `nothing left once
    the other version's release notes are skipped`, not `already there, skipped`. The
    line needs no new RC for that, because the candidate never contains those notes.
    The same log line also appears when the fix changes code as well and the target
    already holds that code under a different blob. Before you skip the RC, list the
    fix commit's paths (`git show --stat <sha>`, or the PR's file list). If any path
    is not another version's release notes or changelog, the fix is mixed: check the
    line's candidate for the code change, as under "Present", and push a new commit
    with no skip marker when the candidate lacks it, as described there.
  - Scope: this is checked on the fix commit's paths only. A line can differ on
    other files for unrelated reasons and still be present for this fix.
- **The marker is written by several workflows.** The release RC job's TestFlight
  record (`release_promote.rb record-testflight`), the Sunday step, the ramp, the
  brake and the manual merge (`record-production`) all rewrite the issue body. Each
  write starts from the body as it is now and applies only its own change
  (`ReleaseStages.write_marker`), reads the body back, and writes again if its change
  was replaced. A stage never moves backwards, and the TestFlight record never moves
  to an older RC. What remains: a write that lands between a writer's fresh read and
  its own write is overwritten, and the read back cannot see it. That window is two
  API calls. The REST API takes no precondition on an issue update, so only a lock
  would close it (a follow-up, see `docs/EPICS.md`).
- **Owner prerequisites.** The `beta` (open testing) track must exist in Play
  Console with a tester opt-in URL. The release App needs **Contents**,
  **Pull requests**, **Issues** and **Workflows** write, **Actions** read (the RC
  run check) and **Checks** read (the branch head's check runs);
  it must also be a bypass actor on the `main` ruleset, or the Sunday merge is
  refused (the step then holds, with that reason). A self-resolved merge (#712)
  is a direct push to `main` rather than a merge, so that bypass has to cover
  pushes as well. Not verified against the live ruleset yet (#716).

### A stuck train: how to recover

The train is stuck when a release cannot move on its own: the nightly check raised a `release-blocker` issue ("Release X.Y.Z does not merge into main"), the release issue shows a hold, or the Sunday step refuses. Find the cause first; each kind has one way out.

1. **A conflict only in CHANGELOG.md, docs/adr amendments, release notes or `docs/changelog/`.** The nightly does this itself (#c). A conflict only in `CHANGELOG.md` is resolved by the union of both sides, the one the Sunday step builds, and the blocker clears with no PR. Any other conflict in these paths builds the merge of main into the release branch, pushes it to `sync/main-into-release-X` and opens the PR into `release/X`, unless a version's section in `CHANGELOG.md` differs on the two sides: then the nightly holds with the blocker and no PR, whatever else conflicts. Merge main into `release/X` by hand, resolve that section and any other conflict, and the next nightly judges the head again. The approver approves that PR only after recomputing the merge from its two parents, and no workflow merges a sync PR, so a person merges it. If that PR is not there, the blocker says why: a sync branch holding something a person pushed is left alone, and a sync that depends on an earlier version's sync not yet on main is held with no push and no PR until that sync lands. A release that merges into main again closes its own App-owned stale sync PR before its blocker clears.
2. **Any other conflict (code).** The nightly never resolves code. A person merges main into `release/X` (or lets the forward of a fix land there), resolves the conflict, and pushes. The next nightly run clears the blocker when the branch merges again. A conflict between two release lines is different: the nightly judges a later line against main plus the earlier line, so merging main into the later line does not clear it. Resolve the conflict between the two lines by hand (for example, bring the earlier line's change into the later one), and the next run judges it again. Do not dispatch `release-train.yml` to check sooner: a dispatch runs regardless of the day gate, so the cut runs too.
3. **A version in internal.** It holds the next cut, since the new RC would replace it on the one internal track; a version in beta does not hold the cut. The Sunday step moves it to open beta when every gate passes, which releases the hold; a version whose gate fails is held with the reason on its release issue. A version that should never ship is retired instead (`release_promote.rb retire VERSION BY`, run by `retire-release.yml`, #1571 and #1572). `BY` must be a newer live release with its own release issue, and the command does not check that `BY` carries `VERSION`'s changes, so the operator confirms that before dispatching it (#1879). A retired version is `done` and holds nothing (the stagger plan tests). If the version must not go to open beta and no newer live release exists, neither recovery clears the hold; that is a decision for the owner, not a workflow.
4. **A fix missing from a live release line.** A fix merged into a `release/*` or `hotfix/*` branch is forwarded by `release-forward.yml` as a PR into each newer open `release/*` branch and into `develop`. A PR into `main` from this repository is skipped, since the release or hotfix merge it came from already forwarded the fix; a fork's PR into `main` is forwarded. A forward with a text conflict is opened with its markers in place and waits for a person. A binary or modify/delete path has no markers: the commit message names it, and a person compares each binary path with the original fix. A conflicting submodule pointer, or a conflict that leaves nothing to commit, opens no PR; a `needs-owner` issue asks for a decision instead. A docs/ADR conflict that both sides changed is resolved as a union of both sides' lines, and its PR carries `needs-owner`. `release-pr-approve.yml` can approve that union, since its judge does not refuse unions yet (#1656), but `forward-auto.yml` holds it for a person, so a person merges it even when that approval is present. A target that already has the fix gets no PR. An open forward for such a target is closed with a comment, and its branch is deleted when it is this repository's own, only when the forward bot runs for that forward's original PR and every path the fix changes matches the target; a later merge of the fix into the target does not run it for the original. A rerun closes it only when every path the fix changes matches the target; otherwise close it by hand after confirming the fix is on the target. An empty forward is never approved, and the approver only comments on it. A release that merges cleanly with main but lacks a non-colliding hotfix is not blocked at all.

Whatever the kind, a rerun reads the current heads again; the nightly and the approver judge the head they read.

### Who approves what

Approval is by rule for release App PRs and by a person for everything else. The approver App approves only the head it judged, and only when the rule for that PR holds (`fastlane/release_approval.rb`, `release-pr-approve.yml`).

| PR | Approved by | When |
|---|---|---|
| `forward/pr-N-to-X` into `release/*` or `develop` | the approver App, by `forward-auto.yml` (`forward-approve.sh`, which compares trees, so it can approve a clean binary forward, and whose approval stands when this judge refuses only the change or waits for a check, #1626) or by `release-pr-approve.yml` (`release_approval.rb`, which refuses a binary change, or other unchanged lines around an edit) | the cherry-pick is the same change as the merged PR N, not empty, and its checks are green; the original PR N has a standing approval from the owner or CodeRabbit and no other standing approval, a condition both judges check |
| `back-merge/vX.Y.Z` into `develop` | the approver App: `back-merge-auto.yml` approves an untouched back-merge whose head is the commit the release tag is on, with its required checks green; `release-pr-approve.yml` judges any other back-merge notes-only (it touches only the release notes of its own version, merges cleanly, and its checks are green) | an untouched tagged back-merge is approved by `back-merge-auto.yml` on its tag commit, not by the notes-only rule; any other back-merge by `release-pr-approve.yml`'s notes-only rule |
| `release/*` or `hotfix/*` into `main` | the approver App (`release-pr-approve.yml`) | every commit is an approved fix, an approved commit from `develop` (release branches only) or a bot notes commit, and the checks are green |
| `sync/main-into-release-X` into `release/X` | the approver App (`release-pr-approve.yml`) | it is not a draft, its checks are green, and the merge recomputes exactly from its two parents (the first must be the PR's base) |
| any other PR | a person | no rule here judges it: the approver does not approve it, and `release-pr-approve.yml`'s job summary says it was not judged |
| the production change | a person, at the `production` environment | a manual dispatch of `promote`, `rollout`, or an upload to `production` waits for it; the Sunday step and the daily ramp do not (see the production environment paragraph above) |

Two rulesets matter here. `develop` and `main` each require one approval, which the approver App or CodeRabbit provides. The `release/*` and `hotfix/*` ruleset requires only the status checks, so a sync PR or forward into a release line needs its checks and the approver's judgement, not a second reviewer. `forward-auto.yml` merges a forward as the release App once the approver has approved it, which happens only when its cherry-pick is judged the same change as the merged fix and it is not a docs/ADR union. A forward that is not (a manual resolution, an extra commit, a union) stays open for a person to review and merge, even when `release-pr-approve.yml` has approved it. A sync PR has no automatic merge, so a person merges it. The approver App never merges; the release App does.

### main carries what the release candidate lacks (#1332)

The Sunday step and `ship-release.yml` hold a merge into main that would ship a
change the release candidate was not built from. The check compares the tree of
the merge result with the newest candidate's commit
(`ReleaseMerge::Repo#drift`, `release_merge.rb drift BRANCH SHA`; the Sunday step
runs the same method, and `rehearse` prints the verdict). Anything that differs
holds, with the paths named, and points at the runbook above. Two kinds are exempt,
and only these:

- `CHANGELOG.md`, which the union resolves.
- Another version's release metadata, matched exactly: `docs/changelog/<V>.md`
  and `fastlane/release-notes/v<V>/<file>` (one level, a canonical `X.Y.Z`), with
  `V` not the version being shipped. No prefix matching (`1.0.01`, `1.0.0x`), no
  nested paths.

Why the exemption is needed: ADR 0030 cuts the next release while the previous one
is in beta, so its branch starts without the previous version's notes and changelog
section (`start-release.sh` writes them on the branch start commit, and forwards do
not carry them). The back-merge that brings them to develop lands after that cut.
Without the exemption every staggered release would hold. A simulation (real git,
throwaway repos) confirms it: a normal staggered 1.1.0 passes; a hotfix merged to
main that the branch lacks holds with `app/hotfix.txt` named. A fix that was
forwarded to the branch has equal content, so it does not hold.

**The fix is the runbook above** (merge main into the branch by hand, approve the new
head, a new RC is built). A hold on the metadata paths of an earlier version is the
same fix; it is not a sign that the release is wrong.

**Limits and gaps (for later):**

- **A manual merge in the GitHub UI is not gated.** Only `ship-release.yml` and the
  Sunday step judge before merging. A PR merged by hand goes through `release.yml`,
  whose tag job only *warns* when the branch moved after the newest RC
  (`rc-is-branch-head.sh`), after the merge, and promotes the newest RC regardless.
  Nothing holds it.
- The Sunday step and ship hold on a branch head that is not the newest RC
  (`head_is_rc`, `release_merge.rb rc`); `release.yml` only warns. The two checks
  agree, so the hold covers the same cases the warning does.
- The check runs when the merge is judged. A commit that lands on main after that is
  not re-judged; the Sunday push is refused only if main moved (expected-sha push),
  and `ship-release.yml` merges the PR without re-reading main.
- Exemptions are by path, not content. A stray edit to another version's notes on
  main passes silently, and a file under those directories with another name holds.
- `rehearse` compares against the branch head, not the newest RC. They are equal
  whenever the head gate holds, and the rehearsal says nothing about a moved branch.
- Tested with throwaway repos and the CLI; the live Sunday run and a live `ship`
  have not been exercised against GitHub for this change.

### iOS in the train

iOS walks the same three stages as Play, one week apart, on the same RC binary (ADR 0033).
Its table, rules, lanes and the owner runbook are in section 9 ("9.4 The staged train for iOS").

### Retiring a version (#1572)

`release_promote.rb retire VERSION BY` ends a version that never reached production, its changes shipping in `BY`. The command checks that `BY` is a newer live release with a release issue; it does not check that `BY` carries `VERSION`'s changes, which the operator confirms before dispatching it (#1879).
It refuses while the TestFlight lists a build for one of the version's release candidates and the iOS track has no record
of it, and a version cut before the iOS track is checked the same way (a build with no marker is an upload, not an empty
track). It refuses a version whose production has begun, and it closes the release issue only with the replacement the
marker records. A retirement the marker already records is finished by a rerun naming that replacement or the live
release its chain resolves to (a replacement that retired after the first close failed); the marker keeps the replacement
it recorded. A new retirement naming a replacement that is already retired is refused.

Two checks read the retirement afterwards, and they answer differently when the marker cannot be read:

- **The RC workflow's iOS upload** asks `ios-retired` before it uploads. A retired version is not uploaded again. A marker
  that cannot be read answers `false`, so the upload goes on as before, and a stalled iOS job cannot hold Play.
- **The production job's promote step** asks `retired` before either promote path (`release.yml`, step "Refuse to promote
  a retired version"). It replays a candidate tagged earlier, and a retirement recorded after the tag must stop it. A
  marker that cannot be read **fails closed**: the step fails, nothing reaches production, and rerunning the job asks
  again. A version with no release issue is not retired. No permission is added for either check.

**Running it by hand: the retire workflow.** The command needs the Play and App Store Connect credentials, which only the
repository's CI holds, so a retirement is run from the manual workflow `retire-release.yml`, not from a laptop. Dispatch it
from the default branch with `version` and `by` (both X.Y.Z). `dry_run` is ticked by default: that run checks everything
the command checks and prints what it would do in the job summary; it saves and closes nothing. To retire, dispatch again
with `dry_run` unticked and approve the `production` environment deployment, as for a production promotion. Set
`ios_never_built` only when TestFlight truly lists no build for the version's release candidates; the command refuses
otherwise, and says why. With no App Store Connect key set, TestFlight cannot be asked, and `ios_never_built` is
the only record that the retirement rests on. Only the apply job runs in the `play-promote` concurrency group, so it waits for a Sunday step or a
ramp change rather than editing production beside it. It joins that group only after the approval, which is a job of
its own outside the group (as in `play-promote.yml`), so a retirement waiting for approval never holds back a Play halt or
resume. The dry run takes no group: it only reads, and a preview queued in
`play-promote` could replace a pending Play halt, which the replaced-run reporter does not watch. The dry run's report
names the replacement the marker keeps, which for a retry after a failed close is the one already recorded, not the one
named. Apply re-reads the marker after it closes the issue, and fails if the marker no longer records the retirement.
The workflow's only write is the release issue (`issues: write`). Two races remain between the retirement and the other
writers, and neither is closed by that re-read: a Release RC upload decided on an earlier marker read (#1617), and a
whole-body marker write from Release RC after the close (#1618). Until they are fixed, do not retire a version while a
release candidate for it is being built.

Their answers are written to GITHUB_OUTPUT or a gate, so their stdout is the answer alone: diagnostics go to stderr
(`ReleasePromotion::CAPTURED_ANSWERS`, pinned against the workflows).

### Release notes

The train writes them; nobody has to (`scripts/release/release-notes.sh`, run
with no `--write` to preview). One file per listing locale,
`fastlane/release-notes/vX.Y.Z/<locale>.txt`, within Play's 500 characters:

- **What is in them.** The `feat` and `fix` subjects since the previous release,
  features first, without issue references. Left out: infrastructure scopes
  (`release`, `ci`, `build`, `ops`, `supabase`, ...), other platforms (`ios`,
  `web`, `desktop`), and anything paid or remotely dark (sync, co-watch, the own
  TMDB key), which never appear in public copy. Phrase a `feat`/`fix` subject
  as something a user would recognise; it is the store text.
  - **Opting a PR out.** A PR labelled `no-notes` is left out of both the English
    list and the Spanish count, by the PR number that ends its squash subject
    (`#572`; one `gh pr list --label no-notes` per run). It is for a `feat` with
    nothing a user can see yet. A `feat` labelled `no-landing` that changes
    `feature/` or `app/` must carry `no-notes` too (`landing-guard.sh`). Without
    a token the label cannot be read: the notes still write, with a notice, and
    only the trailer below counts. A read that fails is a warning.
  - **Opting a commit out by trailer (before #572).** A commit whose body ends
    in a `Notes: none` trailer (key and value in any case, anywhere in the
    trailer block) is still left out of both lists, so commits already on a
    release branch keep their meaning. A `Notes: none` line in prose above the
    last paragraph does not count. Neither opt-out changes the version bump: a
    `feat` still makes the next release a minor, which is kept on purpose (the
    version follows the commit type, ADR 0025).
- **Spanish (and any other non-English locale)** gets one sentence that counts
  the changes ("Muviss 1.2.0 trae 3 novedades y 1 corrección de errores."): a
  commit subject cannot be translated here.
- **When.** `start-release.sh` writes them with the cut. Every push to the
  release branch (`release-rc.yml`) writes them again first; when a merged fix
  changed them it commits them as the release App and stops, and the run that
  push starts tags and builds the commit that carries them. So the RC on Play,
  the GitHub pre-release and the file in the repo always agree.
- **Editing by hand is allowed, never required.** `.generated` records what the
  script last wrote per locale; a file that no longer matches is a person's and
  is kept from then on. A file that still starts with the old `DRAFT:` marker is
  replaced. `release-notes-guard` still refuses a `DRAFT:` file on a PR into
  `main`, which generated notes never carry.
- **Forwarded notes.** A notes edit in a fix forwards to develop and to its own
  version's release line only. On any other release line `forward-fix.sh` leaves
  those notes out and logs `skipped vX.Y.Z notes for release/A.B.C`, so no stray
  `vX.Y.Z/` directory lands there (#575). When that line already has its own copy
  of those notes, it keeps it. A forward that conflicts on code says in its PR
  which notes were left out, so the person resolving it leaves them out too.
  When putting a note back would drop another file the fix changes (the fix made
  the note's path a directory, or put a file where the note's directory is), the
  note is not put back: the forward carries the pick as it applied and waits for
  a person, as a conflict does, and its PR names that file; `forward-approve.sh`
  holds such a forward too.
  Leaving notes out stops at that note, so the branch may still carry other
  versions' notes, and its PR asks the person to put every other version's
  notes back to the line's state by hand, except the one in the way.

### Cutting a release

The train does it on Mondays. By hand (the first release, or an off-cycle one):

```bash
scripts/release/start-release.sh 1.0.0            # release/1.0.0 from origin/develop
scripts/release/start-release.sh 1.0.1 --hotfix   # hotfix/1.0.1 from origin/main
scripts/release/start-release.sh 1.0.0 --dry-run  # checks only
scripts/release/next-version.sh                   # what the train would cut
```

The train's version (and the range its notes and changelog cover) starts at the
previous release **including one still in flight**: with 1.2.0 in open beta and
no `v1.2.0` tag yet, the next cut is 1.2.1 or 1.3.0, counted from where
`release/1.2.0` left `develop`. `scripts/release/previous-release.sh` is that
lookup (an RC tag or a `release/*` branch names a version in flight).

It refuses when the tree is dirty, the branch or tag exists, the version is not
newer than the last release, the Play listing is over a limit, or (releases
only) a `release/*` branch is open. The train applies ADR 0030's stagger rule
itself and passes `--stagger-checked`; a hand cut refuses while any release
branch is open, unless you pass that flag after checking that none is still in
internal. The branch starts with one commit:
the release notes for every listing locale, and this version's section in
`docs/changelog/X.Y.Z.md` (every `feat`/`fix` with its scope, uncapped).
`CHANGELOG.md` is frozen history and nothing writes to it any more (#711).
The changelog is generated, not edited: a fix merged into the
release branch later is in the RC but not in that section.

Then:

1. Install the RC from Play's internal track and run §8.
2. Fix anything on the release branch (PRs into `release/x.y.z`). Each push is a new RC.
3. Nothing for the notes: they never hold a release (see **Release notes** below).
4. Nothing, on the scheduled path: the Sunday step after the beta opens the PR
   `release/x.y.z → main` and merges it as the App (see **Staged releases**). To
   merge by hand instead, open that PR and **merge with a merge commit** — or
   Actions > **Ship release** > Run workflow (`action: ship`), which opens it,
   waits for the approval and checks, and merges it that way.
5. On a manual merge, approve the `production` deployment in the run. The ramp
   takes it from there; halt with `gh workflow run play-promote.yml -f action=halt`.
6. The back-merge PR into `develop` merges by itself once its checks are green
   (`back-merge-auto.yml`, see **Back-merges** below). When it does not, merge
   it **with a merge commit** (it is labelled `no-landing`; resolve conflicts on
   its `back-merge/vX.Y.Z` branch) — or run **Ship release** with
   `action: back-merge` (pass the version as `branch` when more than one
   back-merge PR is open).

Production gets the build on the beta track: the RC that the Sunday step promoted
to beta, which its gates required to be the branch head. If the branch has moved
since, the gates hold the Sunday step until a new candidate is built. A manual
merge is not gated that way, so `release.yml` warns and still promotes the RC.
It promotes from beta, or from internal when the approved RC never went to beta
(a hotfix, or a version shipped ahead of its Sunday). A release with no RC fails
at the tag step.

### Branch protection

Rulesets (applied by `scripts/release/owner-setup.sh`), admins may bypass:

- **main**: PR, 1 approval, merge commits only, checks `build`, `desktop`, `ios`,
  `Release tooling tests`, `PRs into main come from release/* or hotfix/*`,
  `Release notes are final`. The `muviss-release` App is a **bypass actor** here:
  the Sunday step merges the release PR as the App, without a CodeRabbit approval
  (ADR 0030). Its gates, not the approval, are what stand in for it.
- **develop**: PR, 1 approval, squash or merge, checks `build`, `desktop`, `ios`,
  `Release tooling tests`, `Features reach the landing`.
- **release-and-hotfix** (`release/*`, `hotfix/*`): status checks only (`build`,
  `desktop`, `ios`, `Release tooling tests`). No approval, deletion or
  non-fast-forward rule, so the release App and people can push the branch.
- **release-tags** (`refs/tags/v*`): only admins and the `muviss-release` App
  create, move or delete them.

The approval is any one approving review. On ordinary PRs it is **CodeRabbit**'s
(`.coderabbit.yaml`, request-changes workflow): it approves once every comment it
made is resolved. If it is unavailable, an
admin merges with `gh pr merge --admin` and says so in the PR. Skipped jobs (for
example `ios` on a docs-only PR) count as passing.

### Migration order (#727, #1281)

`scripts/ci/check-migration-order.sh` fails a change that adds a migration to
`supabase/migrations` with a timestamp at or before the newest one on its base.
Supabase applies the files in name order, so such a migration is applied out of
order on any database that already has the newer one.

It runs in three places, each with its own base:

- **A pull request** (ci.yml's `supabase` job, on the supabase lane): the base is
  `origin/<base_ref>`, so develop, `release/*` and `hotfix/*` each compare with
  their own tip.
- **A pull request into main** (pr-guards.yml's `migration-order` job, always on
  for `main`): the release PR is checked against `origin/main` on its own, rather
  than only when the supabase lane happens to run. This is a status, not a
  required check: main's ruleset does not list it, so a release PR whose check
  fails can still be merged (#1396).
- **A push** to develop, main, `release/*` or `hotfix/*` (ci.yml, `--push`): the
  base is the branch's tip before the push (`github.event.before`), so every
  commit in a multi-commit push is judged against what the branch had. A new
  branch (all-zero before) is judged against `origin/develop`, the branch it is
  cut from. Comparing a push with its own tip adds nothing and passes, which is
  what the check did on develop before #1281.

Every path fails closed: a base that is not a commit in the checkout (a
force-pushed tip that was garbage-collected, a missing fetch depth) is an error,
never an empty comparison. `scripts/ci/test/migration-order-test.sh` proves the
red and green cases on throwaway repositories, including the race below.

Limits, so nobody reads more into it than it checks:

- **It is a signal after a develop merge, not a block.** develop's ruleset does
  not require branches to be up to date (`strict_required_status_checks_policy:
  false`), so a PR can merge on a green run taken before a newer migration landed.
  The push check then fails develop's CI run, and the owner renames the file in a
  new PR. Nothing stops a bad migration reaching production today: the release
  PR's check is not required on main (#1396), and the automatic Sunday promotion
  does not wait for it (#1395). The develop check only makes the drift visible
  early. A strict ruleset would prevent the develop case, and this change does
  not touch rulesets.
- **It judges file names, not contents or applied state.** It cannot tell that a
  migration was applied by hand to a hosted database. The pgTAP job checks the
  chain on a fresh database, not the order on a database that already ran the
  newer one.
- **Migrations in one push are judged against the base, not against each other.**
  A push lands atomically on develop, so no database sees one of them without the
  others.
- **A force-push that rewrites develop** removes the previous tip from the new
  push, and the check has two outcomes. If the checkout does not have that commit,
  the check errors. If another ref still holds it, the check judges the migrations
  added since the common ancestor and does not error.
- **A later push never cancels an earlier one.** ci.yml cancels only pull-request
  runs, and each push has its own concurrency group. A push run that a newer push
  cancelled before its migration step ran would be judged against the wrong base,
  or not at all, so the push check would be lost.
- **A release PR into main is judged against main's tip when the check runs.** If
  main moves afterwards, the push to main is judged against its own previous tip,
  so the gap closes at merge time, after the fact.
- **The automatic Sunday promotion does not run this check.**
  `fastlane/release_promote.rb` checks the release branch head, then opens and
  merges the release PR as the release App, which bypasses the approval. Neither
  the PR status nor the push check is a precondition on that path (#1395).
- **The main job and the supabase job can both run on a PR into main** (the
  supabase job only when its lane is on). The duplicate costs seconds and both
  compare with `origin/main`.

### Renaming a migration

A migration's version is its timestamp prefix, and the database records that
version when it applies the file. So renaming a file changes the version the
history holds. `supabase db push` applies pending files in name order, and a
failed run can leave the older file recorded and the newer one not, so the first
step is always to read every database's history before the file moves.

1. **List each database's history.** `supabase migration list --linked` shows
   the linked project; `supabase migration list --db-url <url>` shows any other
   database (the URL carries the password: percent-encode it and never paste it
   into a log, a comment or the shell history). A version with a Local entry and
   an empty Remote column is not applied on that database.
2. **Find the old version** in the Remote column of every database a migration
   can reach. A database that cannot be listed counts as applied until it is
   listed.
3. **Take the case that matches.**

| State of the old version X | Rename X? | What to do |
|---|---|---|
| Not applied on any database (a held migration that never deployed) | yes | Rename it to a timestamp after the newest migration, commit. No history changes; `db push` applies it in the new order. |
| Applied on some database, not on others (for example develop ran X, then the newer migration N failed, so X is recorded and N is not) | no | Keep X's name. Renaming it leaves X's version recorded with no file, and later `db push` runs fail on that mismatch. Fix forward: put any remaining change in a new migration with a timestamp after N, and leave X where it is. |
| Applied on every database | no | Never rename it. Any later change goes in a new migration. |
| Applied, and its effects are reverted by hand on that database | yes, on that database only | Run `supabase migration repair --status reverted X` (it changes the history table and runs no SQL), rename, then `db push` applies the new version. This runs X's SQL again under the new name, so it is valid only if the SQL is idempotent or the effects are verifiably gone. |
| Effects already present, the new name must be recorded without rerunning SQL | yes, after the rename | Confirm by hand that every effect is present, then `supabase migration repair --status applied <new-version>` on that database. Never repair a version whose effects you have not checked. |

When in doubt, do not rename. An applied migration is never moved; a
correction is a new migration, and the order check (above) judges that new
file against the newest migration on its base.

### Back-merges (#890)

`release.yml` opens `back-merge/vX.Y.Z → develop` as the release App. `develop`
asks for one approval, and CodeRabbit does not review an App-authored PR, so
until 1.4.0 that PR waited for a person every week.

`back-merge-auto.yml` now approves it as a second App, the approver, and merges
it with a merge commit as the release App. It bypasses nothing: `develop`'s ruleset still
requires the approval and the checks, and GitHub refuses the merge without them.

- **Untouched only, for this workflow.** `back-merge-auto.yml`'s approval says
  "this is the release that already shipped", not "this code was reviewed". It
  gives it only while the PR head is the commit the `vX.Y.Z` tag is on
  (`scripts/release/back-merge.sh decide`). A branch someone pushed to, to
  resolve a conflict, is new code and this workflow leaves it alone, and the
  "Release X.Y.Z" issue says so once. The approval rule then judges it (see
  **Release PR approval** above): a resolution whose only change against
  `develop` is the release notes of `vX.Y.Z` can be approved there. A
  resolution the rule refuses waits for a person, and the job summary names
  the file or check that refused it.
- **A conflicting back-merge never reaches the workflow.** GitHub runs no CI on
  a PR it cannot merge, so nothing triggers it. The nightly train run comments
  on the release issue when a back-merge PR has been open for more than a day
  (`back-merge.sh stale`).
- **The approver is a second App, and its key is fenced.** The release App is
  the PR's author and GitHub does not count an author's approval. The approver
  App holds Pull requests write and nothing else. Its key is a secret of two
  environments, `back-merge` (the back-merge and forward approvals) and
  `release-approval` (the release PR approval, #1532). Each is restricted to
  `develop`: a `workflow_run` job runs on the default branch and can read it, a
  workflow on a pushed branch cannot. `owner-setup.sh` creates and checks both
  environments' rules and secret names. To replace the key, run
  `scripts/release/rotate-approver-key.sh --app-id N --pem <new .pem>`: it checks
  the .pem parses, checks both environments (custom deployment policies on, develop
  only, both names present), writes the key to both, and proves the new key with a
  short-lived token sent as a Bearer header to `GET /app`, printing only the App's
  slug and id. `--check-only` verifies without
  writing. The App ID is required for a live write: the stored IDs cannot be read back, so a key
  without the ID cannot be checked against GitHub, and the script refuses to write it. A key the
  owner cannot prove may still be written with `--pem <new .pem> --unproven`, which states the
  risk and asks for the word UNPROVEN to be typed; nothing else about it is checked. The
  rotation replaces the key only: the stored `APPROVER_APP_ID` is written only with
  `--allow-different-app`, the same handoff the wizard requires, and then the previous App's
  approvals must be dismissed by hand. Before the OLD key is revoked, let the approval jobs
  that started before the rotation finish (or cancel and rerun them after it): a running job
  keeps the secrets it started with, and one about to mint its token fails once the old key
  is revoked. Then revoke the OLD key in the App's settings and delete the .pem; the script
  says so in this order and cannot do either.
  Without the App the workflow fails at its first step and says why; the PR stays open.

  The approver is one App, and its key is rotated, not replaced by another App. The setup
  wizard refuses to store a different App's ID over a stored one, because a stored ID cannot
  be read back to tell the two apart; it stores nothing and says so. Running it with
  `--allow-different-app` is the rare repair case. A repair that fails part-way is recorded in
  this clone's `.git/owner-setup.done`: until it completes the wizard reports the approver not
  ready, and a rerun with `--allow-different-app` finishes it (on another machine, run that too,
  since it has no record). Then the previous App's approvals must be
  dismissed by hand: revoking its key does not remove reviews it already posted, and the
  approval workflow only dismisses the approver App's own login. Revoke the previous App's
  key and dismiss its approvals on each open release and forward PR, or they stand.
- **Actions is not allowed to approve pull requests, on purpose.** That setting
  covers the whole repository: any workflow on any pushed branch that asks for
  `pull-requests: write` could approve its own PR, which makes `develop`'s one
  approval self-service. Leave it off.
- **A push after the approval does not dismiss it on develop yet (#986).** The
  merge is pinned to the approved commit, and a failed merge tries to dismiss
  the approval (if that call fails, the run says so and the approval must be
  dismissed by hand); a person merging a moved head by hand is the open case.
- **The same App approves green Dependabot PRs** (`dependabot-approve.yml`,
  from the same environment). It runs when CI or PR guards completes, and
  approves only a PR Dependabot opened whose required checks are green on the
  commit it is pinned to. It does not wait for the other workflow: a required
  check that has not reported yet is not waited for (#1385). Merging is still
  gated by the required checks, and it never merges.
  A Dependabot branch that a bot commit changed (checksums, worker lockfiles)
  waits for a person. Not yet run on a real bump.
- **Forward PRs are covered only when they are the same change.** See
  **Forward PRs** below (#573).

### Who does what (propagation, #1493)

The routine flow is automatic. The one human gate is the `production` approval on
`release.yml`. Everything else below is automatic, or a person is needed only
where the table says so.

| Event | Automatic | A person |
|---|---|---|
| A release or hotfix merged into `main` | `release.yml` ships a manual merge; its promotion waits on the `production` environment. The Sunday step's merge (labelled `auto-release`) is promoted by `release-promote.yml` with no environment, on the stage gates | Approves the `production` deployment for a manual merge, the only approval the routine flow needs; the Sunday path asks for none |
| A push to `release/*` or `hotfix/*` | `release-rc.yml` builds the RC. A release still in internal or beta uploads it to **its own track** (beta stays beta, internal stays internal), refusing a candidate below its track's or production's newest by name. A hotfix, or a release already in production, gets a pre-release with no Play upload (track `none`). A branch whose version is already tagged builds nothing, because its tag job refuses the version (see "Present or not") | Nothing |
| A fix merged into `release/*` or `hotfix/*` | `release-forward.yml` forwards it; a line that already has it gets no PR and no RC; a clean forward that meets every criterion (see Forward PRs below) is approved and merged by `forward-auto.yml`, and its merge is a new RC on a release line (none on `develop`) | Nothing for a clean forward that meets the criteria; a person approves or resolves the rest |
| A fork's release or hotfix PR merged into `main` (the guard admits no other head) | `release-forward.yml` forwards it to every open `release/*` line and `develop`, by the same presence rule (this repository's own merges are skipped). `forward-auto.yml` does not approve these: it approves only originals merged into a release or hotfix branch (#1559) | Approves and merges each clean forward |
| A forward that conflicts | Opened and held (a forward into a release line holds its promotion). A conflict that is only deleted-by-us release notes or changelog files is resolved by `forward-fix.sh`, so that forward opens with its change and is approved or held like a clean one | Resolve it on its branch and merge it, unless the script already resolved its only conflicts (release notes or changelog files). A notes file that both sides changed is still a conflict for a person, except another version's notes on a release line: the script leaves those out unless that would drop a change of the fix, and then the forward needs a person |
| The back-merge of a shipped release | `release.yml` opens it; `back-merge-auto.yml` approves and merges it when it is untouched | Any conflict with `develop`, notes-only included, is resolved by a person on its `back-merge/vX.Y.Z` branch (`ship-release.yml` refuses a dirty back-merge; the notes resolver applies to forwards only). Then it merges as step 6 of the release checklist says. Resolving the release-already-on-develop case is #1550 |
| The Sunday promotion and the daily ramp | `release-promote.yml` and `play-rollout-ramp.yml`, on the stage gates | Nothing, unless a run was replaced before it started: nothing re-dispatches it (see the note on #885 in the Sunday section) |

### Forward PRs (#573)

`release-forward.yml` opens `forward/pr-N-to-TARGET` as the release App, the
fix #N cherry-picked into `develop` or a newer `release/X.Y.Z`. `forward-auto.yml`
approves and merges one as the approver App and the release App, under the same
`back-merge` environment (`develop` only) and the same approver key as the back-merge
(the `release-approval` environment holds a copy for the release PR approval, rotated with it).
It approves a forward PR only when all of these hold
(`scripts/release/forward-approve.sh decide`, checked against git objects, never
the PR's title, body or commit messages):

- the PR is into the base its branch names (`develop`, or `release/X.Y.Z` for
  `release-X.Y.Z`), from this repository, opened by the release App;
- its head is still the commit CI ran on;
- the original #N is merged into a `release/*` or `hotfix/*` branch, was not
  opened by a bot, and has a standing approval from the repository owner or
  CodeRabbit (matched by exact login and bot type). A later changes-request or a
  dismissal by that reviewer voids it. An approval from anyone else holds the PR
  for a person;
- the head is one commit on top of the base, whose recorded committer is the
  release App (an identity anyone with push access can record, not a verified
  signature), and which the release App pushed (the branch's activity, #1624);
- git's cherry-pick of the original's change onto that commit's parent gives
  exactly that commit's tree. A conflict, a person's edit or extra commit, and a
  release-notes file the forward left out (a fix into a newer line, whose notes
  belong to their own line) all fail this, and the PR stays open for a person.

The required checks must be green on that commit. The approval is pinned to it
(`commit_id`), and the merge is `--match-head-commit` with a merge commit, so the
verified commit is what lands; a head a person pushed to after the approval is
refused, and the workflow tries to dismiss the approval. If that dismissal call
fails, the approval stays standing and the run's error says so; the recovery is
to dismiss the approval by hand from the PR's Reviews before merging anything
else. A push after the approval and before the merge is the open case of #986:
develop does not dismiss the approval itself. A forward into `release/*` needs
no approval (that ruleset has none), so the approval there only records the
check.

Owner decision (2026-12-03): no ruleset, secret, environment or App permission
changed. The approver App already has Pull requests write on this repository.
The approval rests on the original's review by the owner or CodeRabbit only. A
`release/*` fix needs no approval to merge (that ruleset asks for checks only),
so an original that merged without either review holds here. Until a live
forward PR has run, nothing here is verified end to end (#573).

**A manually resolved forward.** When the automatic cherry-pick does not give the
original's tree (a conflict, a person's edit, or a second commit), the PR stays open
for a person. A person who resolves it and merges it is not covered by the App's
approval: the App's rule judges the automatic comparison only, so the App's approval
cannot stand in for a manual resolution. The release judge reads the forward PR's own
reviews and counts only an approval from the owner or CodeRabbit, with no other
approver on that PR (the strict rule, unchanged). In practice:

- **Ask the owner to approve the forward PR before it merges.** A merge adds no approval:
  the release judge reads the forward's reviews, not who merged it. CodeRabbit skips
  App-opened PRs, so it does not review a forward, and the owner's approval is the one
  that counts.
- **An approval from another maintainer does not count, and it blocks the forward while
  it stands.** The rule requires that no other approver is on the PR, so a maintainer's
  approval must be dismissed for the owner's to count.
- **Before merging, confirm that no approval other than the owner's still stands on the
  forward, including one from either automation workflow** (the forward auto-approval or
  the release PR approval). An approval the approver App gave the forward's earlier,
  automatic head is not always dismissed by the push of the resolution: if the forward
  merges before the cleanup for its new head runs, that approval stays and counts as
  another approver, so the release PR's judge refuses the commit even though the owner is
  the only person who approved the resolution. If one stands, have a maintainer who may
  dismiss reviews dismiss it, then merge.
- Until the forward meets this rule, the release PR's judge refuses the commit it
  brought in, and a person judges that commit there.

### The release App

`muviss-release` is a private GitHub App (secrets `RELEASE_APP_ID`,
`RELEASE_APP_PRIVATE_KEY`; variable `RELEASE_APP_ID`). The train, the RC tags,
the back-merge PR, the Sunday promotion, and the forward PRs use its token
because anything done with `GITHUB_TOKEN` starts no workflow: a train branch
would never build an RC, and a PR opened with it would never get CI. Without
the App, the RC and release jobs fall back to `GITHUB_TOKEN` (and the tag
ruleset will refuse them), and the train fails.

Its permissions (ADR 0030): **Contents** write (train branches, forward
branches, RC tags), **Pull requests** write (back-merge, forward and release
PRs, merging), **Issues** write (the release issues, milestones, and the
blocked-train issue), **Workflows** write (train and back-merge branches carry
`.github/workflows` changes), **Actions** read (the Sunday step checks the RC's
run), and **Checks** read (it reads the branch head's check runs before
promoting). An App set up before the last two were listed keeps working until a
Sunday holds with "could not be read"; `owner-setup.sh` asks for them as its own
step.
It is a bypass actor on the `main` ruleset (see **Branch protection**).

### Dependabot's worker bumps (#638)

Dependabot bumps `core/database/src/webWorker/package.json` (sql.js), but it
cannot run Gradle, so the two `kotlin-js-store` locks stayed stale and every
bump failed `kotlinStoreYarnLock` (#631). `.github/workflows/dependabot-worker-locks.yml`
regenerates them (`./gradlew kotlinUpgradeYarnLock kotlinWasmUpgradeYarnLock`)
and pushes the result onto the Dependabot branch, so the bump arrives green.

It is two jobs, split by secrets:

- `regenerate` has no secrets and read-only permissions. It checks out the PR
  head, runs the Gradle tasks (which execute the PR's build scripts), and
  uploads the two lock files.
- `push` holds the release App's token, scoped to this repository and to
  `contents: write` only. It executes no repository code: it
  downloads the artifact outside the workspace, accepts only the two lock paths
  as regular files with yarn's lockfile header, copies them in, and commits.

Both jobs run only when Dependabot both opened the PR and triggered the run,
on a `dependabot/npm_and_yarn/` branch of this repository. The author check
says who opened the PR. The actor check skips the run that the App's own push
triggers.

Dependabot-triggered runs read **Dependabot** secrets, not Actions secrets, so
`RELEASE_APP_ID` and `RELEASE_APP_PRIVATE_KEY` must also be set under Settings >
Secrets and variables > **Dependabot**. The `push` job fails with that message
when they are missing.

The push is made with the App's token because a push by `GITHUB_TOKEN` starts no
workflow run, and CI would never run on the lock commit.

**Dependabot stops rebasing or updating a PR after a push by someone else**, and
this workflow's push is one. A bump that later needs a rebase will not get one
on its own. Close the PR and let the next weekly run open a fresh one, which
this workflow then covers; a maintainer can also rebase the branch by hand.

Not yet verified live: the workflow is written and shape-tested
(`scripts/ci/test/dependabot_worker_locks_test.rb`) but has not run on a real
Dependabot bump. Follow-up #667 checks the next one.

### Shared build

`android-release-build.yml` (`workflow_call`) checks out full history
(`fetch-depth: 0`, needed for versionCode/versionName), decodes
`KEYSTORE_BASE64`, runs `:app:androidApp:bundleRelease` with the signing,
TMDB and Sentry secrets, uploads the AAB as an artifact and, for RCs, runs
`fastlane android internal`. `release.yml`'s dispatch path calls it without the
upload to exercise the build.

### Dependency verification (#480)

`gradle/verification-metadata.xml` pins every artifact Gradle resolves by sha256, so
a substituted jar on a permitted repository fails the build instead of shipping. It
covers Maven Central, Google, the Gradle plugin portal and the Sentry Cocoa zip (an
ivy repository, so it is an ordinary artifact to Gradle).

- **Signatures: considered, not used.** Many Kotlin Multiplatform and Compose
  artifacts publish no usable PGP key, so signature verification would be a long list
  of `ignored-keys`, which is a weaker statement than a checksum, not a stronger one.
  Checksums it is; revisit if the ecosystem signs consistently.
- **Per-host downloads the Kotlin plugin makes** (outside the build's dependencies, one archive per host): Binaryen (`com.github.webassembly:binaryen:130`, the Wasm optimizer, needed by the production Wasm build, whose optimize task `update-verification.sh` runs, not the distribution: #873) and Node (`org.nodejs:node`, 24.16.0 for the JS lanes and 26.2.0 for Wasm). Yarn is one archive for every host. The plugin names a host `<arch>-<os>`: `uname -m` on macOS and Linux, `os.arch` on Windows. Coverage:

  | Host | Binaryen | Node |
  |---|---|---|
  | macOS arm64 | hand-verified (#849), also resolved by the macOS leg | the macOS leg |
  | macOS x86_64 | hand-verified (#850); Wasm distribution built under Rosetta (#859); the Intel macOS leg resolves it (#1157) | 26.2.0: hand-verified (#850), Wasm distribution built under Rosetta (#859); 24.16.0: hand-verified (#850), JS lane run under Rosetta (#859) |
  | Linux x86_64 | official release asset (#836), also resolved by the Linux leg | the Linux leg |
  | Linux aarch64 | hand-verified (#850); downloaded and verified by a Wasm distribution run in a linux/arm64 container, optimizer not executed (#859) | 26.2.0: hand-verified (#850), downloaded and verified by the same run (#859); 24.16.0: hand-verified (#850), JS lane run in a linux/arm64 container (#859) |
  | Windows x86_64 | official release asset (#836), also resolved by the Windows leg | the Windows leg |

  "Leg" here is one of the regeneration legs of `gradle-verification.yml` (macOS arm64, Linux x86_64, Windows x86_64, and the Intel macOS Wasm lane, #1157), which run only on a Dependabot Gradle PR or a dispatch. Two things are recorded here and they are different.

  **Provenance:** `scripts/gradle/check-hand-verified.py` counts every checksum whose origin is not `Generated by Gradle` as hand-verified, whatever its group. Today those are the Binaryen entries (origin `Official GitHub release asset version_130, …`, matched to GitHub's asset digest) and the Node entries (origin `Official nodejs.org tarball, …`, matched to the release's `SHASUMS256.txt`), each computed from the downloaded archive. `--prune` keeps a hand-verified entry only while `scripts/gradle/hand-verified-pins.txt` lists its component's version; once the version leaves the pins, `--prune` removes it. When Gradle writes the metadata and a downloaded archive's digest differs from the entry already in the file, it keeps the entry and adds the downloaded digest under it as `<also-trust>` instead of failing (observed with a Maven artifact). `update-verification.sh` fails when its write run changed what an existing entry trusts, an added `also-trust` or a replaced value, and names the entry (`scripts/gradle/check-pins-kept.py`, #1402). The push job of `gradle-verification.yml` also refuses any `also-trust`. Once an entry is removed, a leg that resolves that archive writes a replacement from whatever it downloads, without comparing it to anything. For macOS x86_64 that leg is the Intel macOS leg (#1157), whose Binaryen and Node setup runs with checksum writing on. Its strict run afterwards only checks the archive against the entry the same leg just wrote from that download, so a written entry says nothing about provenance until it is compared with the publisher's digest (the block below). For Linux aarch64 nothing writes one at all. Never remove one without re-verifying it.

  **Coverage:** CI's `web-distribution` job builds the production Wasm on Linux x86_64 only. Each leg runs the Binaryen optimize task, so the legs resolve the macOS arm64, Linux x86_64 and Windows x86_64 Binaryen archives. macOS x86_64 is a CI host only for the Intel macOS leg (#1157), which runs the Wasm lane alone (`UPDATE_VERIFICATION_LANES=wasm`) and verifies its downloads in a run without `--write-verification-metadata`. Linux aarch64 is not a CI host. On each, two runs were made once by hand, with strict verification from an empty Gradle home (#859). The first was `:app:webApp:wasmJsBrowserDistribution`, which downloaded and verified Binaryen 130 and Node 26.2.0. On macOS x86_64 (an x86_64 JDK under Rosetta) it built the distribution. In the linux/arm64 container the distribution task was up to date from an earlier run in the same build directory, so that run verified both downloads but did not execute the optimizer. The second was `:kotlinNodeJsSetup :kotlinNpmInstall :app:webApp:jsBrowserDevelopmentWebpack`, which downloaded and verified Node 24.16.0, ran npm install and built the JS bundle. The extracted binary reports `v24.16.0` on each host. No test or lint task ran on either host. The manual block below only compares digests with the publisher's and does not build with them.

  **Pins:** `scripts/gradle/hand-verified-pins.txt` records the Kotlin version and the tool versions those checksums were checked against. `check-hand-verified.py` runs in CI (`scripts/gradle/test/verification-test.sh`) and at the end of `update-verification.sh`. It fails when the pins' `kotlin` line differs from `gradle/libs.versions.toml`, or when a hand-verified checksum's version is not in the pins. It compares version strings only. It does not check that the pinned versions are the ones the plugin downloads, or that a pinned version has entries for the hosts outside CI (#1401).

  **Host requirement:** a bare Linux image needs `libatomic1` (apt) for Node 26.2.0's Wasm tooling, on both aarch64 and x86_64. Without it the checksum passes and the run fails at execution (`libatomic.so.1`, #870, #874). GitHub's ubuntu runners have it.

  **Unsupported:** Windows on ARM. The plugin asks for `binaryen-130-aarch64-windows.tar.gz`, but the release publishes `arm64-windows`, so the download 404s (#860). 32-bit x86 hosts map to a name no release publishes (`x86_86`).
- **After a Binaryen or Node version bump,** add the Linux aarch64 entries by hand,
  because no leg writes them (#859), and check the macOS x86_64 ones the same way. The
  Intel macOS leg (#1157) writes those from its own download when they are missing, and
  a written entry only proves Gradle saw that archive, not that the publisher shipped
  it. Add them by hand too if you run no leg. Set the versions once, then run
  this block. It downloads the four archives into a fresh directory outside the repo,
  and prints each one's SHA-256 beside the value the publisher lists for it:

  ```sh
  BINARYEN=130      # Binaryen release tag version_$BINARYEN
  NODE=24.16.0      # the JS lane's Node; run again with the Wasm lane's Node (26.2.0 today)
  dir=$(mktemp -d)  # a fresh directory outside the repo
  for asset in binaryen-version_$BINARYEN-x86_64-macos.tar.gz binaryen-version_$BINARYEN-aarch64-linux.tar.gz; do
    curl -fsSL -o "$dir/$asset" "https://github.com/WebAssembly/binaryen/releases/download/version_$BINARYEN/$asset"
    echo "$asset computed $(shasum -a 256 "$dir/$asset" | cut -d' ' -f1)"
    echo "$asset published $(gh api "repos/WebAssembly/binaryen/releases/tags/version_$BINARYEN" --jq ".assets[] | select(.name == \"$asset\") | .digest" | sed 's/^sha256://')"
  done
  for asset in node-v$NODE-darwin-x64.tar.gz node-v$NODE-linux-arm64.tar.gz; do
    curl -fsSL -o "$dir/$asset" "https://nodejs.org/dist/v$NODE/$asset"
    echo "$asset computed $(shasum -a 256 "$dir/$asset" | cut -d' ' -f1)"
    echo "$asset published $(curl -fsSL "https://nodejs.org/dist/v$NODE/SHASUMS256.txt" | awk -v f="$asset" '$2 == f { print $1 }')"
  done
  ```

  Each archive needs its two lines equal. Stop at the first that differs. The Gradle
  artifact names drop `version_` and `v`: `binaryen-$BINARYEN-x86_64-macos.tar.gz`,
  `binaryen-$BINARYEN-aarch64-linux.tar.gz`, `node-$NODE-darwin-x64.tar.gz`,
  `node-$NODE-linux-arm64.tar.gz`. Compare the computed value with the entry the file
  already holds, if there is one, for example
  `grep -A1 "<artifact name=\"binaryen-$BINARYEN-x86_64-macos.tar.gz\">" gradle/verification-metadata.xml`.
  A missing entry goes in its component, in the same LF file, as:

  ```xml
  <artifact name="binaryen-130-x86_64-macos.tar.gz">
     <sha256 value="<computed>" origin="Official GitHub release asset version_130, sha256 computed locally and matched to the release digest"/>
  </artifact>
  ```

  For Node the origin is `Official nodejs.org tarball, sha256 computed locally and
  matched to the SHASUMS256.txt of the release`. For Binaryen, write `version_$BINARYEN`
  in the origin text where the example above says `version_130`.
- **Not covered, on purpose:** the Kotlin/Native toolchain (`~/.konan`, downloaded by
  the Kotlin plugin outside dependency resolution), npm packages (pinned by
  `kotlin-js-store/yarn.lock`, which CI already checks is current), the JDK and
  Gradle wrapper (the wrapper has its own SHA-256 in `gradle-wrapper.properties`),
  and GitHub Actions (pinned to commit SHAs).
- **After a Kotlin bump** (a Dependabot toolchain patch included), the pins decide what
  `check-hand-verified.py` accepts, so verify before you edit them. First, with the new
  `kotlin` in `gradle/libs.versions.toml`, ask the plugin which versions it will
  download:

  ```sh
  ./gradlew -q --no-configuration-cache --dependency-verification=lenient \
    --init-script scripts/gradle/print-tool-versions.init.gradle help
  ```

  It reads `:app:webApp`'s `kotlinWasmBinaryenSpec`, `kotlinNodeJsSpec` and
  `kotlinWasmNodeJsSpec` after configuration; it downloads no Binaryen or Node archive and
  writes nothing to `gradle/verification-metadata.xml`. With Kotlin 2.4.21
  it prints `com.github.webassembly:binaryen 130`, `org.nodejs:node 24.16.0` (JS lanes)
  and `org.nodejs:node 26.2.0` (Wasm lanes), then Gradle's `help` text; with the
  catalog set to 2.4.0 it printed 125, 24.10.0 and 25.0.0. `lenient` is needed because
  the new plugin's own jars have no checksums yet (strict, configuration fails with
  "Dependency verification failed"); it runs that plugin unverified, as a regeneration
  does. Do not read the versions off a regeneration's diff: a version whose checksum is
  already in the file adds no line. If the three versions are the ones the pins list,
  change only the `kotlin` line. If one moved, replace that line in the pins, add the
  new version's macOS x86_64 and Linux aarch64 entries with the block above, and change
  the `kotlin` line last. Then the old version's entries fail the check until a
  `--prune` removes them. Changing only the `kotlin` line makes the check pass with the
  old tool pins even when the defaults moved, and leaves the new version with no entry
  for those two hosts (#1401). Run on 2026-12-10: the command above at 2.4.21 and 2.4.0,
  the block above for Binaryen 130 and Node 24.16.0 and 26.2.0 (every computed digest
  equals the published one and the file's entry), and the checker against each pins
  edit. Not run: a full Kotlin bump through the three regeneration legs.
- **Pins before any `--prune`:** `check-hand-verified.py --prune` removes every
  hand-verified checksum whose version the pins do not list, so an entry added for a
  version not yet pinned is lost. It prunes even when the `kotlin` line does not match,
  then fails, and `update-verification.sh --prune` stops there, before stripping or
  running Gradle. Without `--prune` an unpinned entry fails the check instead. Once the
  pins drop a version, its old hand-verified entries fail the check until a `--prune`
  removes them.
- **Regenerating:** `scripts/gradle/update-verification.sh` resolves every
  configuration (`scripts/gradle/resolve-all.init.gradle.kts`) and runs every CI lane.
  Run it on **all three** hosts in turn, macOS, then Linux, then Windows, and then the Intel macOS Wasm lane (#1157), each starting
  from the file the previous one wrote: some artifacts are chosen by the host (aapt2,
  Skiko's runtime, the Kotlin/Native toolchain), and the iOS lanes only resolve on
  macOS. It only adds, and it fails, naming the entry, when its write run changed what an
  existing checksum trusts (an `also-trust` added or a value replaced, #1402). `--prune` first removes the hand-verified checksums whose version
  the pins do not list (`check-hand-verified.py --prune`), then drops every checksum
  Gradle wrote (through `scripts/gradle/strip-generated-checksums.py`). It keeps only the
  hand-verified entries for pinned versions, so the host order is mandatory after a
  prune: a macOS-only prune drops the Linux and Windows checksums and fails those lanes.
  A version bump removes nothing by itself: the old version's hand-verified entries stay
  until a `--prune` runs after the pins drop it (#859). By hand, the easy way is
  `gh workflow run gradle-verification.yml --ref <feature-branch>`, which runs the four
  legs; it refuses `develop`, `main`, `release/*` and `hotfix/*`, because the push job's
  App can bypass those branches' rulesets. Fix their checksums through a PR. It is also
  how a Dependabot PR that a maintainer reopened is regenerated: the automatic run
  starts only for Dependabot's own events. A lane CI adds that resolves something new belongs
  in that script, or CI fails on a missing checksum.
- **A Dependabot bump** regenerates the file by itself, unless it moves Kotlin:
  `.github/workflows/gradle-verification.yml` runs the script on `dependabot/gradle/*`
  PRs and pushes the new checksums as a commit, so a reviewer reads the added lines.
  A bump that moves Kotlin fails the macOS leg at the script's final check, after
  Gradle has written the checksums but before the upload, so nothing is pushed and CI's
  `verification-test.sh` fails too. Follow "After a Kotlin bump" on its branch, then
  regenerate with a dispatch (#1401).
  The legs that run the build hold no secrets; a separate job with an App token
  scoped to `contents: write` commits the result and runs no repository code. It
  commits only checksum **additions**: the `<configuration>` block (the verification
  policy) must be unchanged, every existing checksum kept, and each new entry shaped
  as Gradle writes it, so a build that tried to write a trust-all rule fails the job.
  The regeneration also runs `kotlinUpgradeYarnLock` and `kotlinWasmUpgradeYarnLock` before
  any task that reads a lock (a webpack task depends on its store check), and the push commits the two `kotlin-js-store` Yarn locks they rewrite
  with the checksums, so a Dependabot bump that moves an npm lock arrives green (#1180).
  The job accepts a lock only if every line is one yarn v1 writes for a registry package:
  semver ranges or dist tags in keys and dependencies (no URL, git remote, GitHub shorthand
  or `file:`/`link:`/`portal:`/`workspace:`/`npm:` source), and a `resolved` tarball on
  `https://registry.yarnpkg.com` that is the entry's own package at its own `version`. A
  line outside that passes only if the checked-in lock already holds it verbatim (the
  local SQL.js worker's `file:` entry). Any other form fails the job, closed.
  Removing stale entries is a person's job (`--prune`, by hand, in a reviewed PR).
  **Owner setup, once:** copy `RELEASE_APP_ID` and `RELEASE_APP_PRIVATE_KEY` into
  Settings → Secrets and variables → **Dependabot** (Dependabot-triggered runs cannot
  read the Actions secrets). Without them the PR stays red until someone runs the
  script and pushes.
- **Proof it can fail:** `scripts/gradle/test/verification-test.sh` (a CI step) builds
  a throwaway project with an unlisted dependency and expects "Dependency verification
  failed".

### Publishing to Google Play (ADR 0024, EPIC 34 / #77)

Wired in `android-release-build.yml` (`fastlane android internal`, from
`release-rc.yml`), `release-promote.yml` (`android beta`, from the Sunday step),
`release.yml` (`android promote`), `play-rollout-ramp.yml` (`android ramp`) and
`play-promote.yml` (`promote`, `rollout`, `halt`, `resume`). The ramp policy is
`fastlane/play_rollout.rb`, tested by
`fastlane/test/play_rollout_test.rb`. The Fastfile is
`fastlane/Fastfile`; run any lane locally with `bundle exec fastlane <lane>`
(Ruby 3.1+, `.ruby-version` pins 3.3 — macOS's system Ruby 2.6 is too old).

- **First uploads are drafts.** Play refuses any release status but `draft`
  until the app's first production release exists, so the workflows default
  `PLAY_RELEASE_STATUS` to `draft`; set the repository variable to `completed`
  once production is live. The very first AAB must be uploaded by hand in the
  Console anyway, because the API cannot create the app — that upload is also
  where Play App Signing enrolment happens.
- **No secret, no upload.** Without `PLAY_SERVICE_ACCOUNT_JSON` every Play step
  logs a notice and passes; dispatch runs never upload.
- **Release notes are mandatory once listing metadata exists**, one file per
  listing locale at `fastlane/release-notes/vX.Y.Z/<locale>.txt` (max 500
  characters), written on the release branch; every RC of that version uses
  them. They are keyed by version, not by versionCode, because the versionCode
  comes from the RC tag, which exists only once the candidate is built. The lane copies them
  to supply's `changelogs/<versionCode>.txt` (generated, gitignored).
- **The first production release is a draft too**: with
  `PLAY_RELEASE_STATUS=draft`, `promote` creates a draft production release
  with no fraction, which you send for review in the Console. After it is
  approved, `gh variable set PLAY_RELEASE_STATUS --body completed`.
- **A release build refuses to guess its versionCode**: without git, or in a
  shallow clone, `:app:androidApp`'s release tasks fail at configuration
  instead of shipping `versionCode = 1`.

The decisions behind it:

- **fastlane `supply`**, not gradle-play-publisher: it consumes the built `.aab`,
  so AGP/Gradle upgrades cannot break publishing. Ruby is pinned by a
  `Gemfile`/`Gemfile.lock` at the repo root.
- **An RC uploads to the internal track only, and the track moves it on.** The
  Sunday step after the train's cut promotes it internal → `beta` (Play's open
  testing track, `fastlane android beta`), and the Sunday a week later merges the
  release into `main` and promotes the beta build to production at 20%
  (`fastlane android promote`, which checks the beta track's latest is the
  approved RC). On a manual merge `release.yml` promotes instead, behind the
  `production` environment's approval (ADR 0030; it was the whole of ADR 0025's
  gate), and may take an RC that never went to beta from internal.
- **Listing copy and screenshots live in `fastlane/metadata/android/<locale>/`**
  and are the source of truth (`docs/store/LISTING.md` explains them).
- Secret: `PLAY_SERVICE_ACCOUNT_JSON` (a Play Console service account with
  release permission on `com.codingpit.muviss`).
- The Play account is a personal one created before November 2023, so the
  12-tester / 14-day closed-test requirement does not apply.
- v1 is **local-only** (ADR 0024). Release builds carry sync since #1158, but it
  stays switched off remotely, and unconfigured while the Supabase secrets are
  unset (§12).

### The GitHub Release (issue #45)

`release.yml`'s `github-release` job attaches the RC's own AAB (downloaded from
its `vX.Y.Z-rcN` pre-release, never rebuilt) and all three desktop installers to
a real GitHub Release for `vX.Y.Z`. RCs get pre-releases of their own from
`release-rc.yml`, which also keeps each candidate's AAB past the 90-day
workflow-artifact limit.

- **Release-only.** A `workflow_dispatch` run builds the AAB and installers as
  workflow artifacts and creates no tag and no Release.
- **It uses `gh`**, not a third-party release action: it ships on the runner and
  adds no supply-chain trust to a repo that vets its own app dependencies
  against a licence allow-list.
- **A failed installer leg blocks the Release.** `desktop-release` is
  `fail-fast: false`, so a broken MSI still lets the DMG and DEB finish, but
  `github-release` needs every leg green, so the result is no Release rather
  than a partial one.

The notes say plainly that the desktop installers are unsigned (#39, #179),
that the `.aab` is not directly installable, and that sync and co-watch are
switched off (ADR 0018).

## 6. OSS attribution / license report

The epic asked for an OSS-attribution screen fed by a license-report
Gradle plugin. `com.github.jk1.dependency-license-report` (3.1.4, the
current release) was tried first and dropped: its report task calls
`Task.project` at execution time and isn't
configuration-cache-compatible — `generateLicenseReport` failed with
"cannot serialize object of type `DefaultProject`" against this project's
`org.gradle.configuration-cache=true` setting.

**EPIC 8 tried `app.cash.licensee` next and it works.** Applied to
`:app:androidApp` only (see that module's `build.gradle.kts`):
`./gradlew :app:androidApp:licenseeAndroidDebug` and
`licenseeAndroidRelease` both run clean and store a configuration-cache
entry — no `DefaultProject`-style failure. The plugin's own `check` task
integration means `./gradlew check` runs it too. It fails the build if any
dependency resolves to a license outside the `allow(...)`/`allowUrl(...)`
list in that build file; bump the list deliberately (not by blanket-allowing
"unknown") if a legitimately-new license shows up.

What it does *not* do, by itself: feed the Settings screen live. Each report
is written into a module's build directory that nothing in the KMP
`:feature:settings:domain` can depend on, and reading them from there would need
a cross-module generated-resource pipeline or Compose Multiplatform's
raw-resource mechanism, well beyond the epic's timebox. Instead,
`feature/settings/domain/.../OssLicenses.kt` is a **checked-in** `List<OssLicense>`.

**#615: the list covers every shipped target, not only Android.** Each target
has its own licensee report, all written by the `muviss.licensee` convention
(build-logic) and all held to one allow-list:

| Target | Task | Report |
| --- | --- | --- |
| Android release | `:app:androidApp:licenseeAndroidRelease` | `app/androidApp/build/reports/licensee/androidRelease/artifacts.json` |
| Desktop (every OS) | `:app:desktopApp:licensee` | `app/desktopApp/build/reports/licensee/artifacts.json` |
| Web JS | `:app:webApp:licenseeJs` | `app/webApp/build/reports/licensee/js/artifacts.json` |
| Web Wasm | `:app:webApp:licenseeWasmJs` | `app/webApp/build/reports/licensee/wasmJs/artifacts.json` |
| iOS (arm64) | `:app:shared:licenseeIosArm64` | `app/shared/build/reports/licensee/iosArm64/artifacts.json` |

The list is the **union** of the five. Two rules keep it independent of the
machine that builds it:

- The desktop report is taken over a configuration that is the runtime
  classpath plus the Skiko runtime of every desktop OS Compose ships
  (`licenseeDesktopAllPlatforms` in `app/desktopApp/build.gradle.kts`).
  `compose.desktop.currentOs` alone would name a different Skiko artifact on
  each OS, and the list would then depend on whoever ran the build. The
  configuration is only ever analyzed, never packaged.
- The iOS report is arm64 only, since the simulator build is not shipped.

An artifact two targets ship under the same coordinates is one entry. Its name
must agree across the reports (the screen shows one), and it may carry **at
most two licence records** (the owner's decision, #615). A second record is
written as the optional trailing `secondLicenseName`/`secondLicenseUrl` pair of
`OssLicense(...)`, and the Licenses screen shows both. A third is refused at
generation, so the build stops and asks for a decision rather than widening the
screen. `Apache-2.0` alongside `LGPL-2.1-or-later` (JNA, dual-licensed, #826) is
the case that uses the second record today.

**JNA licence choice (the owner's decision, 2026-12-04, #826).** The desktop
runtime uses `net.java.dev.jna:jna` and `net.java.dev.jna:jna-platform` under
the **Apache-2.0** election of their dual licence. The Licenses screen keeps
showing both records (Apache-2.0 and LGPL-2.1-or-later), so the attribution is
complete either way. Nothing else changes: JNA stays in the desktop runtime, and
the list stays as it is. If JNA is ever dropped, regenerate the list
(`./gradlew :app:androidApp:regenerateOssLicenses`) so its entries go with it,
run `verifyOssLicenses` to confirm the list matches the reports, and remove this
paragraph in the same PR. The verifier itself needs no change.

To refresh the list after a dependency change:

```bash
./gradlew :app:androidApp:regenerateOssLicenses   # runs all five report tasks, then rewrites OssLicenses.kt
git diff feature/settings/domain/src/commonMain/kotlin/com/codingpit/muviss/feature/settings/domain/OssLicenses.kt
```

If the regeneration also changes `gradle/verification-metadata.xml` (a new
artifact on some target), the file stays LF whatever host wrote it (`.gitattributes`,
#861), so the diff shows only the real change.

Commit the rewritten file with the dependency change. The generated entries
come from the reports' names and licences exactly as licensee gives them; the
hand-written tail at the bottom (the bundled Schibsted Grotesk font, which is
not a Maven artifact) is kept. `verifyOssLicenses` runs in `check` and fails
when a report lists an artifact with no entry (missing; the failure names the
target it is from), or when an entry names an artifact no report lists any
more (stale), or lists one artifact twice (the Licenses screen keys its rows by
artifact), so an artifact added or removed without a regeneration breaks CI
rather than under-reporting or over-reporting on the About screen (#562, #616,
#615). It also fails when an entry's name, licence or licence URL differs from
the union at the same coordinates (a version bump that changes what the artifact
says it is licensed under, #666). Each entry is compared with the text the
generator writes for that artifact, fallbacks included, so the check and
`regenerateOssLicenses` cannot disagree. Its failure message names every list
and the regenerate command. The comparison lives in build-logic's
`OssLicensesList` (unit-tested in `build-logic/src/test`).

Not covered by licensee, so not in the list (#825): the npm packages the web
bundle ships (`sql.js` and the SQLDelight worker), and any iOS framework pulled
in through SPM or CocoaPods (Sentry's Cocoa SDK, for one).

**Not Maven (#825).** licensee reads Maven artifacts only, so the runtime
dependencies it cannot see are checked by the same task, against what the build
declares. The npm packages each web target ships are the `dependencies` of the
package.json Kotlin/JS generates for `:app:webApp` (`build/js` and
`build/wasm`), closed over the checked-in `kotlin-js-store/yarn.lock` and
`kotlin-js-store/wasm/yarn.lock`; a lock entry's own version is what counts, not
the range that names it. Sentry's browser SDK is the version in
`SENTRY_BROWSER_SDK_VERSION` (the CDN bundle `WebCrashBackend` loads), and the
iOS native SDK is `sentryCocoa` in `gradle/libs.versions.toml`. The app has no
Swift Package Manager or CocoaPods dependencies. Their entries are hand-written
in the tail of `OssLicenses.kt`, with the version in the artifact id
(`npm:sql.js@1.17.0`). A new or bumped package fails `verifyOssLicenses` until
an entry says it, and an entry whose package no longer ships is stale. The
check cannot fetch a licence, so read it from the package itself (its
package.json and LICENSE, or the tag in the repository) when writing the entry.
A licence outside Apache-2.0, MIT and BSD-3-Clause fails the check, and a
package that needs one is a decision for the owner, not a silent entry. The
decisions live in build-logic's `OssNonMavenLicenses` (unit-tested there).

`docs/PRIVACY.md` and the TMDB attribution constant in
`feature/settings/domain/.../TmdbAttribution.kt` remain the source of truth
for attribution text; both are now surfaced on the Settings "About" screen.

## 7. Desktop installers (EPIC 12 / issue #14)

`:app:desktopApp` produces native installers via Compose Multiplatform's
`compose.desktop.application.nativeDistributions` DSL (a wrapper over the
JDK's own `jpackage`) — see `app/desktopApp/build.gradle.kts`.

### Build commands

```bash
./gradlew :app:desktopApp:packageDmg   # macOS — only runs on macOS
./gradlew :app:desktopApp:packageMsi   # Windows — only runs on Windows
./gradlew :app:desktopApp:packageDeb   # Linux — only runs on Linux
./gradlew :app:desktopApp:packageDistributionForCurrentOS   # whichever format matches the host OS
```

Each is cross-compile-incapable by construction — `jpackage` calls into the
host OS's own native packaging tool under the hood (`hdiutil`/`pkgbuild` for
DMG, WiX for MSI, `dpkg-deb` for DEB) — which is why CI needs one runner per
format (see below) rather than a single job producing all three.

Artifacts land under `app/desktopApp/build/compose/binaries/main/<format>/`,
e.g. `.../dmg/Muviss-1.0.12.dmg`. The unpacked `.app`/image (pre-installer)
is at `.../app/Muviss.app` (macOS) — useful for a faster launch check than
mounting the DMG.

### Versioning

`packageVersion` is derived from git the same way `versionCode`/`versionName`
are (see item 3), duplicated into `app/desktopApp/build.gradle.kts` rather
than shared, consistent with the existing per-module convention — but mapped
differently, because jpackage's installer backends are far stricter about
version *syntax* than an Android `versionName` string:

- **DMG** (`pkgbuild`): parses as up to 3 dot-separated integers, and the
  first one can't be `0` — `packageDmg` fails outright with
  `Invalid Package-Version` on anything like `0.1.0-dev.12` (this repo's
  actual `versionName` today, since there are no tags yet).
- **MSI** (WiX): up to 4 dot-separated integers.
- **DEB**: Debian policy version syntax — far more permissive than the other
  two, no reason to diverge though.

One scheme satisfies all three: a real, exact `vMAJOR.MINOR.PATCH` tag (with
`MAJOR >= 1`) is used verbatim; every untagged/dev build — the norm today —
falls back to `1.0.<commitCount>`. That's monotonic (commit count only ever
grows) and always clears every format's "major can't be 0" rule, with no
dev-suffix to strip since it never had one. Once real `v1.x.x`+ tags exist
this stops mattering, but nothing needs to change when that day comes.

### jlink modules

`jlink` keeps only the JDK modules reachable from the roots declared in
`app/desktopApp/build.gradle.kts`'s `jlinkModules`; anything else is stripped,
and a module that is genuinely needed and simply absent surfaces as a runtime
`NoClassDefFoundError`/`module not found` rather than a build failure.

**The list is verified, not remembered** (issue #43). `verifyJlinkModules`
re-derives what the app actually needs and fails if the declaration cannot
supply it. It is wired into `:app:desktopApp:check` and runs as its own step
in CI's `desktop` job, so you should never need to run it by hand — but it is
one command if you want to:

```bash
./gradlew :app:desktopApp:verifyJlinkModules
cat app/desktopApp/build/reports/jlink-modules.txt
```

It asks two questions, because the answer is not simply "is every required
module declared":

- `jdeps --print-module-deps` over the uber jar says what is **required**.
- `java --limit-modules <roots> --list-modules` says what those roots
  **resolve to**, which is what jlink will actually put in the image.

A missing module fails the build. Two other findings are reported and do not:

- **Declared but never named by jdeps.** jdeps sees static references only, so
  a module reached by reflection or JNI looks exactly like dead weight.
  Removing one on that evidence alone would be a mistake.
- **Required but resolving only transitively.** Nothing is broken while it
  does, but it is load-bearing by accident and disappears the moment whichever
  root happens to require it is dropped.

That second case was not hypothetical: `java.prefs` — `java.util.prefs`, where
`DesktopWindowState.kt` stores the window geometry — had never been declared,
and survived only because `java.desktop requires java.prefs`. The check found
it on its first run and it is now a root.

Two roots are worth knowing by name, because nothing in application code names
the module and so nothing would remind you:

- `java.sql` is what `:core:database`'s `sqlite-jdbc` driver
  (`DatabaseFactory.jvm.kt`) needs.
- `jdk.httpserver` (EPIC 23) is `com.sun.net.httpserver`, which
  `LoopbackRedirectServer` uses for desktop's OAuth redirect (ADR 0017).

The other CI steps narrow this but never closed it, which is why the check
exists: `packageDistributionForCurrentOS` runs jlink, and jlink fails on a
module *name* it cannot resolve, so a typo was caught — but a needed-and-absent
module was not. The headless smoke launch exercises the packaged runtime image
along the startup path only, and `jdk.httpserver` is not touched until someone
clicks sign in.

### App icon

`app/desktopApp/icons/{icon.icns,icon.ico,icon.png}` are the real app icon,
rasterised from the SVG masters in `docs/design/icon-src/` (#163), like every
other platform's. Regenerate them from there; the build depends only on
their presence/format (`.icns` for `macOS { iconFile }`, `.ico` for
`windows { iconFile }`, `.png` for `linux { iconFile }`).

### Sign-in ports

Desktop's OAuth redirect is a loopback HTTP server on 53682, 53683 or 53684 —
whichever is free — rather than the `muviss://` scheme Android and iOS use
(**ADR 0017**). Every one of those ports must appear in `supabase/config.toml`'s
`additional_redirect_urls` and be applied with `supabase config push`;
`LoopbackRedirectServer.PORTS` is the same list. The listener is opened when a
sign-in starts and closed on the code, an error, a five-minute timeout, or a
second attempt — nothing listens while the app is idle.

Where a drift shows up is worth knowing, because it is not where you would look:
GoTrue's `/authorize` accepts **any** `redirect_to` and redirects to the provider
regardless, so the flow starts normally. The allow-list is enforced when GoTrue
redirects *back*, after the user has authorized, and presents as the browser
landing on `site_url` with "cannot connect to the server".

### Window size/position persistence

`app/desktopApp/src/main/kotlin/com/codingpit/muviss/DesktopWindowState.kt`
persists the window's size/position across restarts via
`java.util.prefs.Preferences` (per-user, JVM-only, schema-less) rather than
the shared `appSettings` SQLDelight table. That table is `commonMain` schema
shared by every target (ADR 0004); adding window-geometry columns nobody but
desktop reads or writes would need a `.sqm` migration + updated verification
fixture (ADR 0008) for a value that only exists as a concept on one of five
targets — Android/iOS get equivalent behavior for free from their own window
managers, and web has no native window to persist at all. Verified locally:
launching the packaged `.app`, letting it settle, and inspecting
`~/Library/Preferences/com.codingpit.muviss.plist` showed the expected
`width`/`height`/`x`/`y` keys under `desktop/window/`.

### Verifying locally

Only the current host OS's format can be exercised:

```bash
./gradlew :app:desktopApp:packageDmg          # macOS
open app/desktopApp/build/compose/binaries/main/app/Muviss.app   # launch check
```

`packageMsi`/`packageDeb` can't run on macOS (or vice versa) — CI is what
exercises them (see below).

Launching the packaged app is worth doing rather than trusting `./gradlew run`:
`run` executes against your full JDK and says nothing about the stripped jlink
runtime image users actually get. `MUVISS_EXIT_AFTER_FIRST_FRAME=1` makes either
one quit as soon as it has drawn, which is what CI's smoke step uses — an
environment variable and not a `-D`, because Gradle does not forward system
properties to the JVM a JavaExec forks.

### CI

`.github/workflows/release.yml`'s `desktop-release` job runs a 3-entry OS
matrix: `ubuntu-24.04` → `packageDeb`, `macos-15` → `packageDmg`,
`windows-2025` → `packageMsi`. Each format can only be produced on its native
OS (jpackage delegates to the OS's own packaging tool), which is why this is a
matrix of jobs rather than one job running three tasks, and `fail-fast: false`
keeps one broken leg from taking the other two down.

Windows/MSI used to be left out, on the grounds that it was the one leg nobody
here could verify locally before merging. EPIC 23 put it in: nobody can verify
it locally *either way*, and a CI run is better evidence than a reading of the
config. WiX ships preinstalled on `windows-2025` per `actions/runner-images`.
What CI still cannot say is whether the resulting `.msi` installs and launches —
that needs a Windows machine, and is issue #44.

The job runs when a release branch merges into `main` (built from the new
`vX.Y.Z` tag) **or** on `workflow_dispatch`. Dispatch exists because until
EPIC 23 this job had never executed once, so every packaging path was verified
by reading it. `packageVersion` falls back to `1.0.<commitCount>` when
untagged, so a dispatch run exercises the same code a release does.

Per-PR coverage is separate and lighter: `ci.yml` runs
`packageDistributionForCurrentOS` on Ubuntu (so the DEB path and jlink run on
every change), smoke-launches the packaged Linux binary under Xvfb, and runs
`packageDmg` on the macOS runner the iOS job already pays for.

Installers upload as workflow artifacts (`muviss-desktop-<os>-<tag>`) and, on a
release, are attached to the GitHub Release (see §5).

#### Runner images (#481)

Every `runs-on:` names a specific image (`ubuntu-24.04`, `macos-15`,
`windows-2025`), never `-latest`: GitHub is moving `ubuntu-latest` to Ubuntu 26
on its own schedule, and a migration can break the Xvfb smoke launch, `verifyJlinkModules`
or the iOS Kotlin/Native build on an unrelated PR. `pr-guards.yml`'s "Runner
images are pinned" step (`scripts/ci/check-runner-pins.rb`) fails a floating
label. Dependabot does not bump images, so the owner does, on a branch: change
the label, let `ci.yml` run (it covers Linux, macOS and the packaged-binary
smoke launch; `release.yml`'s Windows leg runs by `workflow_dispatch`), and merge
only when it is green. GitHub announces a retiring image well ahead; watch
`actions/runner-images` releases.

### Signing / notarization (manual follow-up, not attempted)

Every installer produced above is **unsigned**:

- **macOS**: no Developer ID signing or notarization. Gatekeeper will block
  the DMG/`.app` on another machine with "cannot be opened because it is
  from an unidentified developer" until the user right-click → Open's past
  it once. Fixing this needs an active Apple Developer Program membership, a
  Developer ID Application certificate, and `notarytool` wired into the
  build/CI (secrets for the Apple ID/team ID/app-specific password) — real
  money and an enrolled account, out of scope for this epic.
- **Windows**: no Authenticode signing. SmartScreen will warn on first run.
  Needs a code-signing certificate (EV or OV) from a CA — also real money,
  also out of scope here.
- **Linux**: DEB packages are conventionally unsigned for direct
  distribution outside an APT repository (which Muviss isn't published to);
  nothing missing here relative to how most non-repo `.deb`s ship.

None of this blocks producing working installers — it only affects the
first-run trust prompt a user sees. Revisit if/when Muviss gets a real
distribution channel beyond "download the file from a GitHub artifact."

## 8. Manual smoke test before a real release

Automated checks (`spotlessCheck`, `detekt`, unit tests, `assembleRelease`)
catch regressions but not "does it actually work minified on a device."
Before tagging a real release:

1. Install the release build on a device/emulator:
   `./gradlew :app:androidApp:installRelease`.
2. Search for a title, open its detail screen (movie and a TV show with
   seasons), confirm posters load.
3. Add something to the collection, tick an episode, confirm the status
   derivation still works under R8.
4. If Sentry is configured, force a test crash and confirm it shows up in
   the Sentry project within a few minutes.

## 9. iOS (TestFlight / App Store) — EPIC 35 / issue #78, EPIC 11

`app/iosApp` is a thin SwiftUI host embedding `:app:shared`'s Compose UI. Everything on the
repo side is built and checked in (ADR 0033; PRs #426, #427 and #432). What is left is the Apple
account, which only the owner can create. This section is that runbook, followed by how the
release train treats iOS once it is set up.

Status on 2026-12-03: no Apple account exists yet, so release candidates skip the iOS job. #78 tracks readiness.
Nothing in this section has been run against a live Apple account. Where Apple's own pages
could not be confirmed, the step says **verify in UI**.

### 9.1 Ordered checklist for the owner

Who is in brackets: **Owner** does it by hand, **CI** does it on a tag or a schedule, and
**wizard** means `scripts/release/apple-setup.sh` does it for you.

1. Enrol as an **Individual** (O1). **Owner**
2. Copy the Team ID (O2). **Owner**, then the wizard stores `APPLE_TEAM_ID`.
3. Register the App Group and both App IDs (O3, O4). **Owner**
4. Build and run on your own iPhone with your team (O5). **Owner**, and the airplane-mode widget test (device checklist, 9.8).
5. Create the App Store Connect app record (O6). **Owner**
6. Create the App Store Connect API key with the **Admin** role (O7). **Owner**, then the wizard stores three secrets.
7. Sentry token, org and project (O8). **Owner**, then the wizard stores three secrets.
8. TestFlight internal and external groups, the public link, Beta App Review information (O10). **Owner**, then the wizard stores two variables.
9. App Privacy, age rating, price and availability, EU DSA trader answer, export compliance (O12 to O16). **Owner**
10. Fill the three review-contact placeholders still open (O11), confirm the support URL (O17). **Owner**
11. Run `scripts/release/apple-setup.sh --verify` (9.3). **Owner**, read-only.
12. Cut the first release candidate (O18). **Owner** cuts it, **CI** builds and uploads it.
13. Work through the first-live-run checklist (9.6) and record each answer on the release issue. **Owner**

### 9.2 The runbook, step by step

Each step says what it yields and where the value goes. "Verify" is how you know it worked.

**O1. Enrol in the Apple Developer Program as an Individual.** Owner.
- Open <https://developer.apple.com/programs/enroll/>. Sign in with an Apple Account that has two-factor authentication on. Choose **Individual / Sole Proprietor** (verify in UI: the label has changed before). Enter your legal name and address; the name must match your government ID. Pay 99 USD a year.
- Apple checks your identity. The page for it says "usually within 48 hours" (verify in UI); plan for a day or two.
- Yields: an active membership.
- Verify: the Apple confirmation email arrives, and <https://developer.apple.com/account> opens with a Membership section.

**O2. Copy the Team ID.** Owner, and the wizard stores it.
- On <https://developer.apple.com/account>, open Membership details (verify in UI). Copy the 10-character **Team ID**.
- Yields: `APPLE_TEAM_ID`. Goes to the **GitHub variable** `APPLE_TEAM_ID` (the wizard sets it, or `gh variable set APPLE_TEAM_ID --body <id>`). For local device builds it also goes to `TEAM_ID=` in `app/iosApp/Configuration/Config.xcconfig`. **Do not commit that line.** The repo's copy stays blank.
- Verify: `gh variable list` shows `APPLE_TEAM_ID`.

**O3. Register the App Group.** Owner.
- Open <https://developer.apple.com/account/resources/identifiers/list/applicationGroup>. Click **+**, choose **App Groups**, Continue. Description `Muviss`, Identifier `group.com.codingpit.muviss`, Register (verify in UI).
- Yields: the group. The widget reads the app's database through it (ADR 0016). The identifier must match, character for character, the two `.entitlements` files, `MUVISS_APP_GROUP` in `core/database/src/iosMain/.../DatabaseFactory.ios.kt`, and `UserDefaults(suiteName:)` in `app/iosApp/MuvissWidget/WidgetIntents.swift`.
- Verify: the group is in the list.

**O4. Register both App IDs and enable the group on each.** Owner.
- Open <https://developer.apple.com/account/resources/identifiers/list>. Click **+**, choose **App IDs**, then **App**.
- The app: Description `Muviss`, Bundle ID **Explicit** `com.codingpit.muviss`. Under Capabilities tick **App Groups** and nothing else. Do **not** tick Sign in with Apple: v1 is local-only (ADR 0024), and sync's Sign in with Apple moves to EPIC 32 (#75). Register. Open it again, **App Groups → Configure**, tick `group.com.codingpit.muviss`, Save.
- The widget: Description `Muviss Widget`, Bundle ID `com.codingpit.muviss.MuvissWidget`, App Groups only, the same group.
- If Xcode already created either App ID during automatic signing, edit it rather than adding a second one.
- Yields: two App IDs, both with App Groups configured. Neither target signs without both.
- Verify: both show App Groups as configured (verify in UI for the label).

**O5. First signed build on your own iPhone.** Owner. This is not CI.
- On your Mac: open `app/iosApp/iosApp.xcodeproj`. Under Signing & Capabilities, pick your team (Automatic signing lets Xcode create the provisioning profiles, so there is nothing to download by hand). If you want the team stored in the working copy, set `TEAM_ID` locally as in O2. Do not commit it.
- On the iPhone, turn on Developer Mode (Settings → Privacy & Security; verify in UI). Connect it, select it as the run destination, Run.
- Yields: the app running on a device signed by your team, which is the first real test of the App Group and the widget.
- Verify: the app launches with no dyld error; the widget can be added and shows a title once the app has run (device checklist 9.8, items 1 to 6).

**O6. Create the app record in App Store Connect.** Owner.
- Open <https://appstoreconnect.apple.com/apps>. Click **+**, then **New App**. Platforms: **iOS**. Name: `Muviss`. Primary language: **English (U.S.)**. Bundle ID: `com.codingpit.muviss` (from O4, it appears in the list). SKU: `muviss` (internal; users never see it). User Access: **Full Access**.
- Name availability is store-wide. If `Muviss` is taken, pick the closest free name and change `name.txt` in `fastlane/metadata/ios/en-US` and `es-ES` to match. Tell the agent, so the subtitle and listing stay consistent.
- Yields: the app record. CI does not need its numeric Apple ID; it finds the app by bundle id.
- Verify: `scripts/release/apple-setup.sh --verify` with `APPLE_ASC_KEY_ID`, `APPLE_ASC_ISSUER_ID` and `APPLE_ASC_P8_PATH` set (9.3) reports "app record found".

**O7. Create the App Store Connect API key, role Admin.** Owner, then the wizard stores three secrets.
- Open <https://appstoreconnect.apple.com/access/integrations/api>. If the page offers **Request Access**, the Account Holder must grant it first. Under **Team Keys**, click **+**. Name `Muviss CI`. **Access: Admin**. Generate.
- Copy the **Issuer ID** (above the keys table) and the new key's **Key ID**. Download `AuthKey_<KeyID>.p8`. Apple lets you download it **once**. Store it in a password manager.
- Why Admin and not App Manager: cloud-managed signing (`-allowProvisioningUpdates`, the `ios beta` lane) asks Apple for distribution certificates. App Manager does not get certificate access by default; an Admin has to grant "Certificates, Identifiers & Profiles". An Apple developer forum report also describes an Admin-role key getting a 403 "You haven't been given access to cloud-managed distribution certificates" (Apple developer forums, thread 776036: a report, not an Apple statement). If the first `ios beta` fails that way, the Account Holder grants the key's user access to Certificates, Identifiers & Profiles, and the failure is recorded on the release issue. **verify in UI** for the role list.
- Yields: `APP_STORE_CONNECT_KEY_ID`, `APP_STORE_CONNECT_ISSUER_ID`, `APP_STORE_CONNECT_KEY_P8` (the file's contents, the wizard reads the file). They are **secrets**.
- Verify: `gh secret list` shows all three; the `--verify` read in O6 succeeds with the key.

**O8. Sentry: token, organisation and project.** Owner, then the wizard stores three secrets.
- In Sentry, create an auth token (Settings → Account → API → Auth Tokens; verify in UI for the scopes needed: releases and org read). Note the organisation slug and the project slug. The Android build uses the same project.
- Yields: `SENTRY_AUTH_TOKEN`, `SENTRY_ORG`, `SENTRY_PROJECT`, all **secrets** (`release-rc.yml`, `release-promote.yml` and the Sentry workflows read them as secrets). Without all three, the dSYM upload is skipped with a notice, and the iOS crash gate cannot read anything.
- Verify: `gh secret list` shows the three names.

**O9. Store the GitHub secrets and variables.** The wizard does this. Summary of the names CI reads:

| Kind | Name | Set by | Read by |
|---|---|---|---|
| Variable | `APPLE_TEAM_ID` | O2 | `release-rc.yml` ios job, `ios beta` (signing) |
| Variable | `TESTFLIGHT_EXTERNAL_GROUPS` | O10 | `release-promote.yml` iOS step, `ios beta_external`. **Required** by the Sunday beta step |
| Variable | `TESTFLIGHT_GROUPS` | O10 | `ios beta` (internal group, optional) |
| Secret | `APP_STORE_CONNECT_KEY_ID` | O7 | every iOS leg |
| Secret | `APP_STORE_CONNECT_ISSUER_ID` | O7 | every iOS leg |
| Secret | `APP_STORE_CONNECT_KEY_P8` | O7 | every iOS leg |
| Secret | `SENTRY_AUTH_TOKEN`, `SENTRY_ORG`, `SENTRY_PROJECT` | O8 | `ios upload_dsyms`, the iOS crash gate (`app-store-phased-ramp.yml`, `app-store-brake.yml`, `release-promote.yml`) |

Verify: `scripts/release/apple-setup.sh --verify` lists each name as present (names only; it never prints a value).

The iOS job in `release-rc.yml` **skips with a notice**, not a failure, while `APPLE_TEAM_ID` or any of the three App Store Connect secrets is missing. That is deliberate: it is the reason the first pushes to a release branch stay green before the account exists. A skip is therefore not proof of anything. Check the job summary for "iOS release candidate skipped".

Not stored: the Developer ID `.p12` (`MACOS_DEVELOPER_ID_P12_BASE64`, `MACOS_DEVELOPER_ID_P12_PASSWORD`). That is desktop's DMG signing (EPIC 36, section 7), and no workflow reads it yet.

**O10. TestFlight groups, public link and Beta App Review information.** Owner, then the wizard stores two variables.
- Open the app in App Store Connect, then the **TestFlight** tab (verified against Apple's help page on 2026-10-17).
- **Internal Testing:** create a group, for example `Muviss internal`. Its name goes into `TESTFLIGHT_GROUPS` (optional).
- **External Testing:** click **+** next to External Testing, enter a group name (for example `Muviss beta`), Create. Its name goes into `TESTFLIGHT_EXTERNAL_GROUPS`. **Required**: the Sunday beta step fails without it.
- Select the external group, open the **Testers** tab, click **Create Public Link**. Choose **Open to Anyone**. The tester limit is optional: **Set Limit** accepts 1 to 10,000. Copy the link.
- **Beta App Review:** the first build of each version needs a review by Apple. The **Test information** dialog asks for a feedback email and contact information (both required; verify in UI which fields are mandatory). Demo notes: the repo's text says there is no account and no sign-in, that search needs the internet, and that the library works offline once titles are added. It is in `fastlane/metadata/ios/review_information/notes.txt`. Paste it if the dialog has a notes box (verify in UI).
- Yields: two group names and a public link.
- Verify: open the public link in Safari on a phone that is not signed in to Apple's TestFlight. It should offer to join the group.

**O11. Fill the review-contact placeholders.** Owner. Decision needed (below).
- `fastlane/metadata/ios/review_information/email_address.txt` is `support@muvissapp.com`. `first_name.txt`, `last_name.txt` and `phone_number.txt` still say `REPLACE_BEFORE_SUBMIT`. `ios release` refuses to run while any file under `fastlane/metadata/ios` still contains that string.
- **Owner decision:** these files live in git, and the repo is public, so a personal name or phone number there is public too. Either (a) fill them with a contact you are happy to publish, or (b) enter the contact in App Store Connect's App Review Information box and change `IosRelease.placeholder_files` (and the Fastfile check) to skip those files. (b) is a small code change: ask the agent before the first `ios release`.
- Verify: `grep -rn REPLACE_BEFORE_SUBMIT fastlane/metadata/ios` prints nothing.

**O12. App Privacy questionnaire.** Owner. verify in UI for the labels.
- App Store Connect → Muviss → **App Privacy** → Get Started / Edit.
- Data collected: **Crash Data** only. Used for **App Functionality**, **Not linked to you**, **not used for tracking**. Our crash reports (Sentry) are sent only when the user keeps "Send crash reports" on (Settings → Privacy).
- Answer "no" for everything else. Accounts, analytics and advertising do not exist in v1.
- Device Backup (when it lands, #409) is the operating system's iCloud backup. We do not collect it, so do not declare it as our data. Apple's own backup is outside the questionnaire.
- Keep `app/iosApp/iosApp/PrivacyInfo.xcprivacy` and the widget's file consistent with this answer (#424 checks them against Xcode's privacy report).
- Yields: the published "Data Not Linked to You: Crash Data" label.
- Verify: the App Privacy page shows that label and no tracking.

**O13. Age rating.** Owner. verify in UI for the questions.
- App Information → **Age Rating** → answer the questionnaire. The app generates no user content and has no chat or purchases in v1. It does show third-party catalogue metadata (TMDB titles, posters and overviews), and that can include mature titles. Answer about the app's own content and check the result. The plan expects **4+**. If Apple gives a higher rating, record it on the release issue and do not argue it away.
- Verify: the rating shown on the App Information page.

**O14. Price and availability.** Owner.
- Pricing and Availability: **Free**. Choose the territories. Nothing in v1 is paid (sync and co-watch are EPIC 32, after v1).
- Verify: price shows 0 for all territories.

**O15. EU Digital Services Act: trader status.** Owner. A legal answer, not ours to give.
- Apple asks each developer in the EU DSA flow whether they are a **trader**. verify in UI for the page: the prompt arrives from App Store Connect and the answer is made there.
- If you are a **trader**, the EU App Store shows your address, phone and email on the app's page. For an Individual that is the address you gave in O1. If you are a **non-trader**, the address is not shown. Third-party summaries of Apple's rules say that a developer distributing free apps with no ads, no purchases and no other revenue may not need to provide the information. v1 is free with no ads, so the honest answer is probably non-trader, but the decision is yours.
- Apps without this answer were removed from the EU App Store in 2025 (reported). Do not leave it blank.
- Yields: a trader or non-trader declaration on the account. Verify: the declaration shows in App Store Connect and no "trader status" prompt remains.

**O16. Export compliance.** Owner confirms, CI already declares it.
- `ITSAppUsesNonExemptEncryption` is `NO` in both `app/iosApp/iosApp/Info.plist` and `app/iosApp/MuvissWidget/Info.plist` (checked in the repo). That answers Apple's encryption question for every build. The value assumes the app uses only exempt encryption (HTTPS and the system's cryptography). Confirm that is still true.
- Verify: on the first upload, no per-build compliance question appears (ADR 0033 assumption (d); #429 item 7).

**O17. Support URL and privacy URL.** Owner.
- `support_url.txt` is `https://muvissapp.com/support/` (`en-US`) and `https://muvissapp.com/es/support/` (`es-ES`). Open both in a private window and check the contact link works.
- `privacy_url.txt` is `https://muvissapp.com/privacy/`. Open it in a private window before submitting; a 404 blocks the listing.
- Verify: both URLs open in a private window.

**O18. Cut the first release candidate and see what happens.** Owner cuts; CI builds.
- Cut with `scripts/release/start-release.sh X.Y.Z` (or let the Monday train do it). Pushing `release/X.Y.Z` runs `release-rc.yml`: it tags `vX.Y.Z-rcN`, uploads the Android build, then runs the iOS job on macOS.
- The iOS job: checks the secrets (O9); sets up Xcode and Kotlin/Native; archives the Release build with cloud-managed signing; checks its `CFBundleVersion` equals the RC's version code; uploads it to TestFlight **internal** testers with `ios beta`; uploads dSYMs to Sentry if the three Sentry names are set.
- Expect: the upload takes a while to process. The build then appears under TestFlight, with the RC's version number and its build number equal to the versionCode from `scripts/release/version-code.sh`. The job summary says "iOS candidate … uploaded to TestFlight (internal)".
- Failure to watch for: the 403 about cloud-managed certificates (O7). Anything else, paste the first error into the release issue.
- Verify: `gh run list --workflow=release-rc.yml --limit 3`, then the build in TestFlight.

**O19. Beta App Review (Sunday, before the App Store).** CI does it; the owner watches it.
- On the Sunday step, `release-promote.yml`'s iOS step runs `ios beta_external`: it sends the RC's build to the external group and submits it to Beta App Review. Apple reviews the first build of a version. Latency is unknown (third-party guides say about a day; verify on the first live run).
- Record submit-to-approval time on the release issue (#429 item 5). If Apple rejects the RC, iOS holds with the reason; Play is not held (9.4).

**O20. App Store production (after the merge).** CI does it when everything is in place.
- The App Store step runs only once `release/X.Y.Z` is in `main` (Play's production step does that merge) and Beta App Review has approved the build. `ios release submit_for_review:true` sends the TestFlight build with its metadata, submits it for review, with automatic release and a seven-day phased release.
- Before the first submission you need: O11 done, O12 to O17 answered, screenshots for the device classes in App Store Connect (`fastlane/screenshots/ios`; #425 tracks the 6.9-inch, 6.5-inch and 13-inch iPad sets), and the app record's price and availability.
- `ios release` refuses while any metadata file holds `REPLACE_BEFORE_SUBMIT`.

### 9.3 Checks you can run yourself

```bash
scripts/release/apple-setup.sh --verify
# with the key in hand, it also reads the app record (read only):
APPLE_ASC_KEY_ID=… APPLE_ASC_ISSUER_ID=… APPLE_ASC_P8_PATH=~/Downloads/AuthKey_….p8 \
  scripts/release/apple-setup.sh --verify
```

`--verify` reads the repository's secret and variable **names** with `gh secret list` and `gh variable list`, reports anything CI needs that is missing, and exits non-zero if a required name is absent. With the three `APPLE_ASC_*` variables set it makes one read-only App Store Connect call (`GET /v1/apps?filter[bundleId]=…`) through `fastlane/app_store_connect.rb`. It also checks that fastlane lists the `beta_external` lane. It uploads nothing and changes no setting. It does **not** prove the key's role: only the first cloud-managed signing run does that (O18).

### 9.4 The staged train for iOS (ADR 0033)

iOS walks the same three stages as Play, one week apart, on the **same RC binary**. Each platform has its own stage in the release issue's marker. Shared gates (release-blocker, a fix PR into the branch, CI) hold both platforms. The iOS steps are skipped with a notice while the App Store Connect key is unset, and Play runs as before.

| When | iOS step | What happens | Where |
|---|---|---|---|
| Monday, after the RC | internal | `ios beta` uploads the RC to TestFlight internal testers | `release-rc.yml`, `ios` job |
| Sunday, week 0 | external (Beta App Review) | `ios beta_external` sends the RC's build to the external group and submits it to Beta App Review | `release-promote.yml`, iOS step |
| Sunday, week 1 | App Store | Once `release/X.Y.Z` is in `main` and Beta App Review has approved the build: `ios release submit_for_review:true` (automatic release, seven-day phased) | `release-promote.yml`, iOS step |
| Daily | phased ramp | Pauses the live phased release while the iOS crash gate fails; resumes only its own pause once the gate passes | `app-store-phased-ramp.yml` |
| Any time | brake | `pause`, `resume`, or `ios-only-override` for a version | `app-store-brake.yml` (manual) |

Rules the train enforces:

- **App Store needs the merge.** iOS production runs only after `release/X.Y.Z` is in `main`, which Play's production step does. A Play hold therefore holds iOS production. An iOS hold never holds Play.
- **One unreleased version at a time (supersede, ADR 0033 rule (a)).** When N is due and N-1 is in Waiting for Review or In Review, N-1 is removed from review and marked superseded on its issue; N is submitted in its place (its fixes are already in N, because ADR 0030 forwards them). A rejected N-1 is superseded when N is due, and the rejection reason is copied onto N's issue. N-1 in *Pending Developer Release* is never superseded: N waits, because submitting N could end N-1's rollout.
- **A new release ends the previous phased rollout (unverified).** This is the owner's premise, not something Apple documents. It is the first thing to check on the first live run (9.6, item 1). If N ends N-1's ramp early, the release issue says so.
- **`ios-only-override`** (`app-store-brake.yml`, `action: ios-only-override`, `version`) is the one way past a Play hold. It merges the release PR itself, submits iOS, and records on the issue that Play is **not** promoted. The Sunday Play step will not touch that version (`ios_override_on`). Promote Play by hand (`play-promote.yml`) once its gates pass.
- **Crash gate, per platform.** iOS builds report release `com.codingpit.muviss.ios@<name>+<code>` (`crashReleaseNamespace` in `app/shared`, #422). Android keeps `com.codingpit.muviss@…`. `sentry_gate.rb` asks for its own platform's namespace, so an iOS crash never holds Play and the reverse. A Sentry outage pauses nothing: the ramp reads it as "could not look" and leaves the rollout alone.
- **Pause budget (unverified).** The train assumes Apple allows 30 paused days per version, cumulative across pauses; the first live run confirms it (9.6, item 11). A version that has used them is left for an owner decision, and its issue says so.
- **Brake.** Use `app-store-brake.yml`, not "Remove from Sale". Removing the app from sale ends that version's phased release for good.
- **Holds are recorded per platform**, on the release issue's marker. Markers written before iOS joined the train still parse and render "not on this train".

### 9.5 Lanes and scripts

`fastlane/Fastfile`, `platform :ios` (helpers in `fastlane/ios_release.rb`, tests in `fastlane/test/`):

- `ios beta`: archives the RC (`iosApp`, Release, App Store export, cloud-managed signing), refuses a build whose `CFBundleVersion` is not the RC's version code, and uploads it. With `TESTFLIGHT_GROUPS` set it waits for Apple's processing and distributes the build to those internal groups (never a beta review); without it, it only uploads.
- `ios beta_external`: sends the RC's build to the external group (public link) and submits it to Beta App Review. It uses `pilot`'s distribute-only mode (`distribute_only: true`): the build is picked by version and build number and never re-uploaded. The version's `fastlane/release-notes/vX.Y.Z/en-US.txt` is its *What to Test*, which external testing requires (#429 item 9).
- `ios upload_dsyms`: sends the archive's dSYMs to Sentry. Skips with a notice unless `SENTRY_AUTH_TOKEN`, `SENTRY_ORG` and `SENTRY_PROJECT` are all set.
- `ios release`: sends the TestFlight build to the App Store listing. It takes the **RC** tag (`tag:vX.Y.Z-rcN`, or `RELEASE_TAG`) and refuses any other: the build was uploaded under the RC's version code, and the final tag's matches no TestFlight build. Submits only with `submit_for_review:true`. Refuses while `fastlane/metadata/ios` still holds `REPLACE_BEFORE_SUBMIT`.

Scripts: `ruby fastlane/ios_promote.rb run | ramp | brake pause|resume X.Y.Z | override X.Y.Z` (dry run unless `DRY_RUN=false`), and `scripts/release/apple-setup.sh --verify`.

The Kotlin/Native release framework has line tables only because `app/shared/build.gradle.kts` passes `-Xadd-light-debug=enable` to the release binary. Without it the dSYM symbolicates Kotlin frames by name only (#428 checks the result).

### 9.6 The first-live-run checklist (#429)

Each item is an Apple behaviour that ADR 0033 assumes. Record the answer on the release issue. Nothing here is verified yet.

1. A newer release ends the previous phased rollout. Read N-1's `phasedReleaseState` after N is released.
2. The phased-release states are Apple's documented `PhasedReleaseState` (`INACTIVE`, `ACTIVE`, `PAUSED`, `COMPLETE`); only `PAUSED` reads as paused. Confirm with `GET /v1/appStoreVersions/{id}/appStoreVersionPhasedRelease` after the first pause.
3. A `PATCH` to `ACTIVE` in Pending Developer Release answers 409 (a forum report). The train only pauses a live rollout; confirm it never reaches that state.
4. Cancelling a review uses `PATCH /v1/reviewSubmissions/{id}` with `canceled: true`, found through `GET /v1/reviewSubmissions` and its `items`.
5. Beta App Review latency: record submit to approval.
6. Beta App Review on a second RC of the same version: does it need a full review?
7. No per-build export-compliance question once `ITSAppUsesNonExemptEncryption = NO` is in both Info.plists.
8. TestFlight builds expire after 90 days; the cut-to-submit gap is about thirteen days.
9. `pilot`'s distribute-only mode in `ios beta_external` (`distribute_only: true`, `submit_beta_review: true`, the release notes as *What to Test*): the build reaches the external group and Beta App Review.
10. Resume after a Sentry pause: the gate resumes only its own pause, after it passes on a daily run.
11. The 30-day pause budget is cumulative per version, gate and brake pauses alike. A gate pause still holding at 30 days is handed to the owner. At 25 paused days, decide before it runs out.
12. `GET /v1/builds` (`filter[version]`, `filter[preReleaseVersion.version]`) and `GET /v1/builds/{id}/betaAppReviewSubmission` have the shapes the code assumes.
13. The iOS crash release string `com.codingpit.muviss.ios@…` appears on a real iOS build in Sentry (#422).

Plus #428 (the release dSYM has Kotlin line tables and the Sentry framework's dSYM ships) and #424 (the privacy manifests match Xcode's report).

Follow-ups for this train: #430 (Play's Sunday complete closes the release issue while iOS is still ramping), #431 (iosTest coverage for the iOS namespace).

### 9.7 Versioning and the bundle identifier

- `CFBundleVersion` is the Android `versionCode` (`scripts/release/version-code.sh` on an exact `vX.Y.Z[-rcN]` tag, the same formula as §3). `CFBundleShortVersionString` is the numeric `X.Y.Z` with any `-rcN` dropped (App Store Connect rejects a suffix).
- Both targets (`iosApp` and `MuvissWidget`) run the "Set version from git" phase, which calls `scripts/ios/set-version.sh`. They must agree, or Apple rejects the upload (ITMS-90473). An untagged build reads `0.1.0`, and `Config.xcconfig`'s `CURRENT_PROJECT_VERSION`/`MARKETING_VERSION` are only a fallback for a non-git checkout. Details in `app/iosApp/README.md`.
- Bundle identifier `com.codingpit.muviss` (`PRODUCT_BUNDLE_IDENTIFIER` in `Config.xcconfig`), the same as Android's `applicationId`. The widget is `com.codingpit.muviss.MuvissWidget`.
- Export compliance is declared in both Info.plists (O16). The background-refresh identifier `com.codingpit.muviss.refresh` appears in `BGTaskSchedulerPermittedIdentifiers`, and `UIBackgroundModes` is `fetch`.

### 9.8 Device checklist: what only a signed build can show

Run on a TestFlight build (or your own device build, items 1 to 6), on an iPhone and an iPad where the item says so.

1. **Widget and App Group** (#23, #414): add the Watch next widget; it names the next unseen episode; Seen then Undo behave, and the Progress tab agrees.
2. **Airplane mode**: force-quit, turn on airplane mode, check the widget still names an episode. This proves the App Group carries the catalogue (ADR 0016, ADR 0015). A blank widget means the extension is reading its own empty database.
3. **Widget colours**: light and dark, against the app (#414).
4. **Share sheet and copy** (#186, #415): copy and share on iPhone and iPad, from Settings and from a title. On iPad the popover must anchor (#416 is the `keyWindow` risk on multi-scene iPad).
5. **Import, Spanish UI, notifications** (#240): import picker, share, Spanish strings, and the notification prompt on a fresh install.
6. **Onboarding and the notification nudge** (#324): fresh install, then the prompt on the first notifications switch.
7. **Background refresh** (#417): the BGTask runs and resubmits itself; the pending request exists after a run.
8. **KSafe** (#322): the Keychain item for the Own TMDB Key survives a relaunch, on device.
9. **Muted genres** (#388): mute a genre and check the deck, per target.
10. **Sync triggers** (#114): the background trigger and foreground behaviour with sync turned on (EPIC 40), if a build with sync is in use. v1 builds have no sync UI.
11. **Darwin engine and live TMDB** (#92): search, popular rows and a detail page on the Darwin engine.
12. **Sentry test crash, symbolicated** (#428): Settings → About, tap the version seven times, press **Send test crash**. Relaunch. In Sentry, the event is `MuvissTestCrash`, with release `com.codingpit.muviss.ios@<name>+<code>`, `environment=production`, and Kotlin frames by name (not raw addresses). A raw address means the dSYM upload or the line tables failed (#428).
13. **Device Backup restore** (#419, #420): only after the Device Backup epic (#409) lands. Turn the setting on, back up, restore onto a second device, check the library and that the Keychain items behave as the Device Backup decision record says.
14. **Simulator facts, for reference**: the iOS 26 runtime is needed for `-destination`; the App Group works on the Simulator without a team, so the Documents fallback in `DatabaseFactory.ios.kt` is exercised only on device builds without a team. A passing Simulator run is not evidence that the fallback works.

Expect OAuth sign-in to fail with "cannot connect to the server" if a sign-in is left open for about ten minutes: the PKCE state expires. That is not a configuration fault; retry.

### 9.9 When Apple rejects

- **Beta App Review rejects the RC.** The iOS production step is held with the reason, and the reason is copied to the release issue. Read the reason in the TestFlight build's review message (verify in UI). Fix it on the release branch, so the fix forwards (ADR 0030), and cut a new RC. A rejection the RC cannot answer is a `release-blocker`. Play is not held.
- **App Review rejects the App Store submission.** Read the reason in App Store Connect's Resolution Center (verify in UI). If the fix needs code, follow the RC route above. If it needs only metadata or review notes, change the files under `fastlane/metadata/ios` and run `ios release` again. The rejected version is marked superseded when the next version is due (9.4).
- **Apple asks for information in the Resolution Center.** Answer there. The answer belongs on the release issue too.
- **You need to withdraw a version.** Use the brake (`app-store-brake.yml`, `pause`). Do not use "Remove from Sale".
- If the rejection is a policy question you cannot settle, ask the agent to file it as an issue with the Apple reference and the reason copied in. Do not guess an answer to App Review.

### 9.10 Deferred, and not part of v1

Sign in with Apple, the in-app purchase product and `ASWebAuthenticationSession` (#33) belong to EPIC 32 (#75). The dark and tinted icon slots are empty (#34). iOS is arm64-only (#35). The App Store screenshots for the device classes are #425.

### Startup wiring, notifications and the widget (reference)

- **`AppDelegate.swift`** calls `IosAppStartup.shared.start()` from `application(_:didFinishLaunchingWithOptions:)`, the one hook Apple guarantees runs on every launch, including a background BGTask launch. `IosAppStartup.kt` starts crash reporting first (`MuvissCrashReporting.start`), then Koin, registers the `BGTaskScheduler` task and configures `UNUserNotificationCenter`.
- **`MainViewController.kt`** feeds `IosNotificationCenter.pendingDeepLinkMediaId` into `MuvissApp(deepLinkMediaId, onDeepLinkConsumed)`.
- **Notifications** mirror Android's new-episodes trio in Kotlin (`IosBackgroundRefresh.kt`, `IosNotificationCenter.kt`). Permission is requested through `SettingsApi.setNotificationsEnabled`, which asks the OS first (ADR 0029). Nothing asks cold.
- **Widget:** Swift under `app/iosApp/MuvissWidget`, reaching Kotlin only through `IosWidgetBridge` (flat strings). CI builds and links it on every PR, but nothing about its behaviour has run on a device (9.8).
- **Database:** `muviss.db` lives in the App Group container (ADR 0016). `DatabaseFactory.ios.kt` moves a pre-v9 database there once, and falls back to the Documents path when the entitlement is missing. Do not remove that fallback: without it a fresh clone crashes on launch.
- **Sentry** reads its DSN from `SENTRY_DSN` at build time, the same as Android.
- **Static framework:** `Shared` is a static framework, so The Xcode targets link `-framework Sentry -lsqlite3` and the app embeds `Sentry.framework` through a script phase (`SENTRY_XCFRAMEWORK_SLICE`). These were the 50 missing symbols found on the Simulator on 2026-09-02, and CI's `ios` job on `macos-latest` now builds them on every PR.

## 10. Web: the landing (muvissapp.com) and the Wasm app — EPIC 13 / issue #16

### The landing owns GitHub Pages

`.github/workflows/deploy-pages.yml` builds the Astro site in `website/` and
deploys `website/dist` to this repo's GitHub Pages on every push to `main`
that touches `website/**` or `docs/PRIVACY.md` (plus manual
`workflow_dispatch`). `website/public/CNAME` claims `muvissapp.com`. The
site's `/privacy/` page is rendered at build time from `docs/PRIVACY.md`,
which is why that file triggers a deploy: it is the Privacy Policy URL the
store listings give (`docs/store/LISTING.md`). PRs touching the site get a
cheap `website.yml` check (one `npm run build`, no Gradle), path-filtered so
it runs only for the site and a website-only PR runs no Gradle lane.

```bash
cd website && npm install && npm run dev   # local dev server
cd website && npm run build                # → website/dist
```

What the landing lists is every **free** feature. Sync and co-watch are paid
(they need an Entitlement, ADR 0018/0022) and are deliberately absent. Keep
it that way when adding copy (`website/src/i18n/{en,es}.ts`). Store badges are
driven by `website/src/config/links.ts`: `null` renders "Coming soon" (#170).
Screenshots are captured by hand, shot list in `website/README.md` (#168).

**The Wasm web app is not hosted anywhere right now.** It used to deploy
from this same workflow to the Pages root. A Pages site carries one custom
domain and the landing owns it, so the app moves to `app.muvissapp.com`
(#167). The old steps are in this file's git history.

### Going live (blocked on #81 / #66)

**This repo is private, and GitHub Pages on a private repo needs a paid
plan.** This was confirmed directly, not assumed:

```bash
gh api -X POST repos/{owner}/{repo}/pages -f "build_type=workflow"
# → 422 "Your current plan does not support GitHub Pages for this repository."
```

Once the repo is public (#81), the one-time setup is #169:

1. DNS at the registrar:
   - Apex `A` records to `185.199.108.153`, `185.199.109.153`, `185.199.110.153` and `185.199.111.153`.
   - Apex `AAAA` records to `2606:50c0:8000::153` through `2606:50c0:8003::153`.
   - `CNAME www → juanjecilla.github.io`.
2. **Settings → Pages → Build and deployment → Source → GitHub Actions**,
   then run the workflow.
3. Set the custom domain to `muvissapp.com`, then **Enforce HTTPS** once the
   certificate is issued.

### Build commands

```bash
./gradlew :app:webApp:wasmJsBrowserDevelopmentRun    # local dev server, Wasm
./gradlew :app:webApp:wasmJsBrowserDistribution       # production build → app/webApp/build/dist/wasmJs/productionExecutable
./gradlew :app:webApp:jsBrowserDistribution           # production build, JS target → app/webApp/build/dist/js/productionExecutable
```

Either distribution can be smoke-tested locally without Gradle by serving
the output directory statically, e.g. `python3 -m http.server 8080` from
inside the `productionExecutable` directory, then opening
`http://127.0.0.1:8080/index.html` — real browsers, not `file://`, are
required (module workers and the wasm fetch both need an HTTP origin).

### PWA manifest + icons

`app/webApp/src/webMain/resources/manifest.webmanifest` + `icons/` (192,
512, a maskable 512, a 32×32 favicon, and a 180×180 Apple touch icon) are
regenerated from the same `docs/design/icon-src/` masters as every other
platform's icon (#163). `theme_color`/`background_color`
in the manifest and the `<meta name="theme-color">` in `index.html` match
`MuvissPalette` (`:core:designsystem`), corrected from the old purple
placeholder in #163. Verified installable in Chrome (the manifest
resolves, icons load, `display: "standalone"` is honored) as part of this
epic's live-browser check — an actual "Install" prompt/App icon on a home
screen was not captured (no mobile device in this environment), but the
manifest itself validates and every icon file 200s.

No service worker: offline asset caching was explicitly scoped out of this
epic (manifest + installability is the v1 bar) — the app still needs a live
network for TMDB search/discover regardless, so full offline support is a
separate, larger follow-up (a cache-first service worker for the shell plus
whatever staleness story the collection/progress screens would need for
already-fetched poster images).

### Web persistence (SQL.js in a Web Worker)

See `docs/adr/0008-migration-baseline-and-deferred-web-persistence.md`'s
2026-07-16 amendment for the full story. Short version: real read/write
persistence now works on both `js` and `wasmJs`, backed by SQLDelight's
`web-worker-driver` running SQL.js (SQLite-to-wasm) inside a Web Worker —
and since EPIC 24 it is **durable on a best-effort basis** — in the tab
that holds the writer lock, and as long as IndexedDB writes succeed. A
second tab runs in memory only (`ReadOnlyTab`), and a browser without Web
Locks never persists (`NotPersisted`); a snapshot write that fails is only
logged by the worker and reported nowhere (#292). So:
our fork of the worker
(`core/database/src/webWorker`) restores an IndexedDB snapshot on open and
re-exports it shortly after each committed write, and only one tab persists
(CLAUDE.md, "Web + DB"). Getting the worker to actually load in a webpack-bundled build needed
two non-obvious fixes, both in `app/webApp/webpack.config.d/copy-sqljs-wasm.js`
and both discovered only by driving a real build's output in a real browser
(a clean `wasmJsBrowserDistribution` alone does not catch either):

1. The `new Worker(new URL(...))` construction has to appear as one
   untouched `js(...)` string (see `sqljsWorker()` in `core/database`'s
   `DatabaseFactory.web.kt`) — split across two Kotlin calls, it still
   compiles and still produces a webpack asset, but webpack's *native*
   worker-chunking never triggers, so the worker's own `import "sql.js"`
   never gets bundled and the browser can't resolve it (silent hang, no
   console error — the failure is inside the worker's own module load).
2. `sql.js`'s loader references Node's `fs`/`path`/`crypto` for a code path
   this browser build never takes; webpack 5 still needs `resolve.fallback`
   entries disabling all three or the build fails outright.

### Manual smoke test before relying on the deployed web build

1. `./gradlew :app:webApp:wasmJsBrowserDistribution`, serve the output
   locally (see above), open it in a real browser.
2. Confirm the splash spinner clears and the app renders (bottom nav +
   Search screen) within a few seconds.
3. Settings screen: toggle the theme; confirm it round-trips (proves a
   write + reactive re-read against the real web driver, not just that the
   canvas painted).
4. Library/Progress/Profile screens: confirm they load without an error
   state (each screen's `.catch { }` would otherwise surface a visible
   error instead of a silent hang or crash — see ADR 0008).
5. Reload the page; confirm the theme you chose in step 3 is still set.
   That shows a snapshot was written and restored — not that every write
   since was, since a failed snapshot write is silent (#292).

## 11. Home-screen widgets — EPIC 22

Android needs nothing here: the Glance widget ships in the debug and release
APK, and appears in the launcher's widget picker under **Muviss** with no
extra setup.

iOS is the opposite. The Kotlin side, the Swift sources and the Xcode target
are all checked in and compile, but a widget extension that shares the app's
database needs an **App Group**, and an App Group needs a real Apple
Developer team. Nothing in this repo can create one. Until the steps below
are done, `DatabaseFactory.ios.kt` falls back to the app's Documents
directory (ADR 0016) — the app works exactly as before and the widget shows
an empty library.

### iOS: one-time setup

The Apple side is section 9, steps O2 to O4 (Team ID, App Group, both App IDs), and the
owner's checklist is section 9.1. Four identifiers must agree, character for character:
the two entitlement files (`app/iosApp/iosApp/iosApp.entitlements`,
`app/iosApp/MuvissWidget/MuvissWidget.entitlements`), `MUVISS_APP_GROUP` in
`core/database/src/iosMain/.../DatabaseFactory.ios.kt`, and the
`UserDefaults(suiteName:)` in `app/iosApp/MuvissWidget/WidgetIntents.swift`.
On a device build, until the App Group is registered and enabled on both App IDs,
`DatabaseFactory.ios.kt` falls back to the Documents directory (ADR 0016) and the widget
shows an empty library. The Simulator has the App Group without a team (item 14).

### iOS: what to check in Xcode

The `MuvissWidget` target is built by CI's `ios` job, as a dependency of
`iosApp` under `CODE_SIGNING_ALLOWED=NO`, so it compiles and links on every
PR. What CI cannot show is behaviour on a signed device, so expect to adjust:

- **Framework linking.** The target links the static `Shared` framework via
  `OTHER_LDFLAGS = -framework Shared` and a `FRAMEWORK_SEARCH_PATHS` entry
  pointing at `app/shared/build/xcode-frameworks/$(CONFIGURATION)/$(SDK_NAME)`.
  If the linker cannot find it, check where
  `:app:shared:embedAndSignAppleFrameworkForXcode` actually wrote the
  framework for your Xcode version and fix the search path.
- **Deployment target and Swift version** are set to match the app (18.0,
  Swift 5.0). Interactive widget buttons (`Button(intent:)`) need iOS 17+, so
  18.0 is comfortably fine.
- **The scheme.** Xcode will offer to create a `MuvissWidget` scheme the
  first time; the shared `iosApp` scheme builds the extension as a dependency
  either way.

### iOS: manual smoke test

1. Run the app once on a device or simulator so the episode catalog fills
   (it ships empty — ADR 0015).
2. Long-press the home screen > add the **Watch next** widget.
3. Confirm it names the next unseen episode of a show you are part-way
   through, in the app's amber, and resizes between one, three and five rows.
4. Tap **Seen**; confirm the row shows "Marked seen" with **Undo**, and that
   the app's Progress tab and that episode's watch history both agree.
5. Tap **Undo**; confirm both the tick and its play row are gone.
6. **Turn on airplane mode, force-quit the app, and check the widget still
   names an episode.** This is the whole point of the stored catalog; if it
   goes blank, the App Group is not wired up and the extension is reading its
   own empty database.

## 12. Remote config (ConfigCat) — EPIC 45 / issue #297

Remote Config (ADR 0026) serves values without a release. The full set is
`RemoteValues` in `:core:common`: among them `byokEnabled`,
`tmdbFallbackReadToken`, and the sync switches `syncEnabled` and
`coWatchEnabled` (booleans, default `false`, #1158). It is **off until you create the product**: a
build with a blank `CONFIGCAT_SDK_KEY` binds a defaults-only implementation
that never makes a request, which is what every local, CI and current release
build does.

Owner steps to switch it on:

1. Create a ConfigCat account and a product ("Muviss") with **EU data
   governance** (the code asks for it; a product on the global CDN would
   mismatch). Free tier is enough: two settings, one fetch per active device
   per hour at most.
2. Create the two settings with exactly these **keys**:
   `byokEnabled` (boolean, default `false`) and `tmdbFallbackReadToken`
   (text). ConfigCat will not save an empty text value, so give it a
   placeholder such as `none`: the app only uses the value when it has the
   shape of a TMDB v4 read token (`eyJ…`, three dot-separated parts), and
   anything else means "use the built-in credential".
3. Copy the environment's **SDK key**. It ships in the binary like the TMDB
   credential, so it must be the read-only key ConfigCat shows; never a
   management API credential.
4. `gh secret set CONFIGCAT_SDK_KEY` (or `scripts/release/owner-setup.sh`), and
   `CONFIGCAT_SDK_KEY=…` in `local.properties` for a local build. Set
   `BYOK_ENABLED=true` locally to see the compiled default flip.

**Rotating the TMDB credential** (the reason this exists): put the new v4 read
token in `tmdbFallbackReadToken`. Installs pick it up on their next foreground
(within an hour), and a cold start applies the stored copy before its first
TMDB request. Background workers (new-episode checks, background sync) never
fetch; they use whatever the last foreground stored. The served token is no more
secret than the one in the APK — the point is rotation, not secrecy. Set it back to
`none` to fall back to the built-in credential.

`docs/PRIVACY.md` and `docs/store/DATA_SAFETY.md` already describe the request
(it exposes the device IP to ConfigCat and sends nothing about the user), so
setting the secret needs no further copy change.

**Sync switches** (#1158): `syncEnabled` and `coWatchEnabled`. Release builds
read them as off until the config serves `true`. An install fetches the config
only on a foreground at least an hour after its previous attempt, so a change
can take longer than an hour to reach a device, and longer still if a fetch
fails; background workers use the stored copy and never fetch. Release builds only contain sync when the
`SUPABASE_URL` and `SUPABASE_ANON_KEY` secrets are set, and those are added only
after `docs/PRIVACY.md` and `docs/store/DATA_SAFETY.md` describe sync.

## 13. Feature Request form (Tally) — EPIC 53 / issue #447

The **Request a feature** row in Settings > About is built in but **dark**: it only appears once the app has a form URL. See ADR 0035. Owner steps, once:

1. In Tally, create an API key (Settings > API keys). Run `read -rs TALLY_API_KEY && export TALLY_API_KEY` (bash or zsh) and paste the key at the silent prompt, so it never lands in your shell history. It stays with you; it never goes in the app or in CI.
2. `scripts/feedback/tally-form.sh create` makes a **draft** from `scripts/feedback/tally-form.json` and prints the form id and `https://tally.so/r/<id>`. **First run, check the draft in the dashboard** (issue #450): the four hidden fields (`version`, `platform`, `os`, `locale`), the optional email, and that "Email me on each submission" is on. The script's block shapes were not verified against the live API, and the create response has no URL field, so the script derives it from the id.
3. `scripts/feedback/tally-form.sh publish <id>` publishes it, sending the blocks along with the status (a status-only PATCH leaves the public page with no fields, only a Submit button). `update <id>` re-applies the checked-in definition as a draft after you edit the JSON, so run `publish` again afterwards.
4. Turn it on, either way:
   - **Compiled default:** `FEATURE_REQUEST_URL=https://tally.so/r/<id>` in `local.properties` / CI secrets (needs a release).
   - **ConfigCat** (no release needed): create two text settings in the product from §12 with exactly these keys: **`featureRequestProvider`**, default `tally`, and **`featureRequestUrl`**, default the published `https://tally.so/r/<id>`. A setting that does not exist falls back to the compiled default, and that default for the URL is blank, so until `featureRequestUrl` exists with a real URL the row stays hidden. ConfigCat will not save an empty text value; to keep the setting while the row is off, use a placeholder such as `none`.

   Only an absolute `https://` URL shows the row. A blank value, a placeholder, a URL without its scheme or an `http://` one all hide it.
5. Verify end to end: open the app, tap the row, and submit a test response; confirm the email arrives and `version`, `platform` and `locale` are filled. `os` is filled on Android, iOS and desktop only; the web app cannot read the OS version and leaves it empty.

**Switching to Typeform** (the fallback, if Tally ever fails us): create the form by hand in Typeform with the same four **hidden fields** (`version`, `platform`, `os`, `locale`), turn on **Send email for new responses** in the form's notification settings (Typeform does not email responses by default) and confirm it with a test submission, then set ConfigCat `featureRequestProvider` = `typeform` and `featureRequestUrl` = its public URL. Typeform reads hidden fields from the URL fragment, so the provider key must change with the URL. Its free plan stops collecting after about 10 responses a month, so treat it as a stop-gap. `featureRequestProvider` = `off` hides the row whatever the URL is.

Each response (of either form) reaches you by email. It also becomes a GitHub issue within the hour once its form's id is an Actions secret next to `TALLY_API_KEY`: `TALLY_FEATURE_REQUEST_FORM_ID` for feature requests, `TALLY_BUG_REPORT_FORM_ID` for bug reports (below). See 'Feature requests to issue' under the Ops Bridge.

### Bug Report form (#449)

A second row, **Report a problem**, sits under **Request a feature** in Settings > About and opens a second Tally form (`scripts/feedback/tally-bug-report.json`: what happened, what was expected, an optional email, the same four hidden fields). It follows the same rules: dark until its URL is set, the same provider switch (`featureRequestProvider`, which governs both rows; `off` hides both), no new data in the link. Because the switch is shared, **switching to Typeform moves both forms**: create the bug report form in Typeform too and set `bugReportUrl` to it in the same change, or clear `bugReportUrl` to hide the row. A Tally `bugReportUrl` left behind would still show the row, but its link would carry the four values in a fragment that Tally does not read.

1. `TALLY_FORM_DEFINITION=scripts/feedback/tally-bug-report.json scripts/feedback/tally-form.sh create`, then `publish <id>` with the same variable set (publish re-sends the definition).
2. `BUG_REPORT_URL=https://tally.so/r/<id>` in `local.properties` / CI secrets, or the ConfigCat text setting **`bugReportUrl`**.
3. Add the Actions secret `TALLY_BUG_REPORT_FORM_ID` so the Ops Bridge turns each report into an issue.

## 14. Discover Lineup URL (EPIC 54, ADR 0040)

Remote Config `lineupUrl` says where the Discover Lineup is published. **Nothing reads it yet** (#1132).

- Compiled default: `LINEUP_URL` in `local.properties` / CI, else `https://muvissapp.com/lineup/v1.json`. `off` means the copy shipped in the app only; a blank value counts as unset.
- ConfigCat: text setting **`lineupUrl`**. An `https://` URL replaces the default, `off` turns it off, anything else (including a missing setting) keeps the default.
