# Analytics: which questions, which tool, and when to decide (#29)

Status: **research; decided 2026-12-25: no analytics (ADR 0043).** Nothing here changes the code, the dependencies or `docs/PRIVACY.md`. Owner decision (2026-12-05): keep #29 open and research option C, a privacy-friendly opt-in analytics option.

All web sources were checked **2026-12-05** unless a line says otherwise. `[UNVERIFIED]` marks a claim the research could not confirm from a primary source. Where a vendor page was summarised by a fetch tool and not read in full, that is noted.

## Verdict

- **Do not add a vendor yet.** `docs/PRIVACY.md` says "no analytics, no advertising, no telemetry, no third-party trackers", and `EPICS.md` (#29 entry) says that reversing it needs an ADR and a consent flow. That reversal is the real cost, more than any SDK.
- **If the owner says yes, the option that fits the product best is an opt-in, default-off, event-counts-only signal with no persistent identifier**, sent to an EU-hosted endpoint. Within that, the shortlist is: (1) a hosted EU product with an SDK that covers our targets, (2) our own minimal endpoint. See Recommendation.
- **Play Console and App Store Connect's own aggregate statistics** answer some questions (installs, crashes, retention by cohort) with no code and no consent. They do not answer feature questions. Use them regardless.

## Questions we actually want answered

Each one must be answerable from a count, with no library content, no title, and no identifier that survives the session.

| Question | Event (name, properties) | Already in code? |
|---|---|---|
| Does the triage deck get used, and does it finish? | `triage_deck_opened`; `triage_deck_exhausted` | Yes, `feature/triage/domain/.../TriageAnalytics.kt` (no-op tracker) |
| Which control scheme (buttons vs gestures) mis-hits? | `triage_decision_recorded` (`verdict`, `input`, `scheme`); `triage_decision_undone` (`verdict`) | Partly: decisions by scheme yes; undos by scheme no. `DecisionUndone` (`TriageAnalytics.kt`) carries no scheme, and `TriageViewModel.onUndo` emits it from the verdict only. A future event change must add the original decision's scheme, read from the stored undoable decision, not the current control scheme (which can change mid-deck). |
| Do people finish onboarding or skip it? | `onboarding_completed` (`skipped` bool) | No |
| Is Next Pick used, and in which result mode? | `next_pick_requested` (`mode`, `session_length`) | No |
| Is import/export used at all, and which format? | `export_created` (`format`); `import_completed` (`source_kind`, no counts of titles) | No |
| Do people turn notifications on, and do they stay on? | `notifications_enabled` / `notifications_disabled` | No |
| Which platform and app version are we shipping to? | Store-side only (see Play and App Store) | Store statistics already answer this |

Events we explicitly **do not** want: anything carrying a title, TMDB id, overview, search text, episode number, library size, a free-text feature request, or a Muted Genre. The existing `TriageEvent` properties are already within this rule (verdict names and a control-scheme string).

## Consent and privacy frame

- **Opt-in, default off.** The question is new work, not an existing page: EPIC 47's `OnboardingPage` (`feature/onboarding/ui`) has no analytics or privacy page. Either add a page to it or place the same toggle elsewhere explicitly (for example `Settings > Privacy`, shown on first launch). The toggle has the same shape as the crash-reports toggle. Off means no request at all, not a queued one.
- **No persistent identifier.** A per-session random id (the TelemetryDeck and Aptabase model) or none. A device or advertising id would make the data "linked" under Apple's definitions and would need a Data Safety entry for identifiers.
- **Not "tracking" in Apple's sense.** Apple defines Tracking by linkage to third-party data for advertising or sharing with a data broker, not by intent. Event counts sent to a processor that only serves us are "Collected" but not "Tracking", provided no identifier is linked and the vendor does not reuse the data. `[UNVERIFIED]` for the exact label choice; the App Store answer must be checked against the vendor's data flow before submitting.
- **GDPR / ePrivacy.** Whether an analytics SDK that reads or writes device storage needs consent under ePrivacy Art. 5(3) depends on the national DPA. CNIL's 4 July 2025 audience-measurement guidance (secondary summary, the CNIL sheet itself was not reachable) exempts tools configured to a list of criteria (no cross-site linking, no third-party cookies, anonymised data, limited collection). Vendors such as Matomo and Piwik PRO have published self-assessments against it. **We could not find the EDPB's own position on analytics SDKs or the strictly-necessary exemption** (Guidelines 2/2023 v2.0 PDF was not readable through the tool). `[UNVERIFIED]` for everything in this bullet beyond "opt-in makes the question moot".
- **Opt-in makes the consent question moot.** If the default is off and consent is asked, the ePrivacy question does not decide the design, which is why the recommendation is opt-in.

## Candidates

Sources are primary vendor pages unless noted. "Licence" is the repository licence where a repo was read.

### 1. Aptabase (hosted EU, or self-hosted)

- **Kotlin SDK:** `com.github.aptabase:aptabase-kotlin` via **JitPack**, version 0.0.8 in docs, 0.1.0 shown on the repo page. Licence **MIT**. **Android only**: the repo and the guide describe an Android `Application`. **No KMP, JVM, iOS or JS Kotlin SDK.** Its iOS SDK is Swift (SPM), its web SDK is `@aptabase/web` (npm). Desktop uses Electron/Tauri/.NET MAUI SDKs. So on our targets it means either Android's Kotlin SDK plus Swift/JS wrappers, or our own HTTP client on JVM, iOS and wasm. The HTTP API is `[UNVERIFIED]` (not read).
- **Data:** event name, custom properties, app version and build, OS and version, device model, locale; country/region from IP at the server; a random short-lived session id; no device ids or cookies. IP "not stored", used for a 24-hour rotating anonymous hash (aptabase.com/docs).
- **EU hosting:** yes, every plan (EU app keys prefixed `A-EU-`). Default for EU keys `[UNVERIFIED]`.
- **Price:** free 20,000 events/month; $10/month for 200,000; $20 for 1M; $450 for 50M. No overage fees; analytics pause when the limit is hit (aptabase.com/pricing, checked 2026-12-05).
- **Self-host:** the repo is open source, but the docs have no self-hosting section. Cost and licence of the server `[UNVERIFIED]`.
- **Play / Apple impact:** one processor, no identifier sent: "Collected: Analytics, not linked" is the likely answer, to be checked against the vendor's data flow.

### 2. TelemetryDeck (hosted, EU)

- **Kotlin SDK:** `com.telemetrydeck:kotlin-sdk` 7.3.1 on Maven Central per the GitHub repo summary (`github.com/TelemetryDeck/KotlinSDK`). The vendor's Kotlin page says "Android and Kotlin", installs via JitPack, and does not list JVM/JS/Wasm/iOS. **Platform coverage `[UNVERIFIED]`; the vendor page and the repo disagree on the install channel.** Licence **not** confirmed: the LICENSE fetch returned MIT with attribution clause removed (`MIT-0`-like, `[UNVERIFIED]` for the exact SPDX id). Confirm before use.
- **Data:** event name, custom properties (strings and numbers), app/OS/device model/locale, country/region from IP, random short-lived session id. No device ids, advertising ids, cookies, IP not stored (vendor says "does not process any PII"; the IP is used for country). `[UNVERIFIED]` that this applies to the Kotlin SDK specifically.
- **EU hosting:** the vendor says EU-based; a third-party listing says Netherlands hosting; FAQ says other countries only for enterprise on request.
- **Price:** free allowance fell from 100,000 to **50,000 events/month** for accounts created on or after 1 July 2026 (telemetrydeck.com/blog/pricing-update-2026, updated 12 Oct 2026). Paid entry price could not be verified (third-party listings say €9 or €19). `[UNVERIFIED]`.
- **Self-host:** no.
- **Play / Apple impact:** as Aptabase, same shape.

### 3. PostHog (hosted, EU Cloud region; Kotlin SDK)

- **KMP SDK:** `com.posthog:posthog-kmp`, **MIT** (repo page). Targets per the docs: Android, iOS, macOS (arm64), Kotlin/JS and Kotlin/Wasm (web), and JVM desktop. Wasm marked "experimental while Kotlin/Wasm remains in Beta" in the README. Requires **Kotlin 2.4.0** for 1.0.0 (we are on Kotlin 2.4). iOS needs `./gradlew :shared:integrateLinkagePackage`. Pre-1.0 churn is noted by third parties; the "1.+" coordinate is in the docs.
- **Opt-out API:** `optOut = true` in config, `PostHog.optOut()`, `optIn()`, `isOptedOut()`. Session replay and surveys can be turned off. Good fit for opt-in.
- **Identity:** `getDistinctId()` returns an SDK-generated id; the docs do not say how it is generated or persisted except on the JVM (`~/.posthog-kmp`). `[UNVERIFIED]` for Android/iOS/wasm persistence. A distinct id is a persistent identifier, so it would need `reset()` on the opt-out path and a "linked" Data Safety answer. This is the main reason it is the heaviest option.
- **EU host:** `PostHogConfig.HOST_EU` = `https://eu.i.posthog.com` (SDK), EU Cloud chosen at sign-up on the product side.
- **Price:** product analytics free tier **1,000,000 events/month** (posthog.com/pricing, checked 2026-12-05), shared across the organisation. EU Cloud is the same price `[UNVERIFIED]`. Whether the region can be changed later is not stated.
- **Self-host:** possible (PostHog is open source) but a heavy stack; not evaluated.
- **Play / Apple impact:** the widest data set (autocapture and session replay are off only if we turn them off). Most likely "Linked" unless we configure and document the id away.

### 4. Matomo (Cloud EU, or self-hosted)

- **SDK:** no Kotlin/KMP or mobile SDK on the pricing page; the only tracking interface named is the **HTTP Tracking API** (matomo.org/pricing). So every target is our own HTTP client. Mobile/Kotlin SDK licence `[UNVERIFIED]` (none found).
- **Hosting:** Cloud stores data in **Frankfurt, Germany**; entry tier 29/month (excl. tax) for 50,000 hits, per the pricing page (`[UNVERIFIED]` which tier the price belongs to). Free trial only. Self-hosted "On-Premise Community" listed as free (`[UNVERIFIED]` licence name; Matomo core is GPL-3.0 per general knowledge, not verified here).
- **CNIL:** Matomo publishes a CNIL self-assessment and a configuration guide for the exemption (vendor-published, no CNIL certification). Relevant only for web; the exemption is French law and is not the EU answer.
- **Fit:** strong for the web target if we ever launch it (web is deferred, `docs/EPICS.md`), weak for the app: we would hand-roll events on five targets.

### 5. Own endpoint (Supabase table or Cloudflare-style worker in an EU region)

- A table of `(event_name, app_version, platform, day_bucket, dimensions, count)`, incremented by a single RPC. `dimensions` is a fixed set of permitted, low-cardinality keys per event, which keeps the questions above answerable without a row per user: `input` and `scheme` for `triage_decision_recorded`; `skipped` for `onboarding_completed`; `mode` and `session_length` for `next_pick_requested`; `format` and `source_kind` for the export and import events. Undo events have no scheme dimension until `DecisionUndone` carries one (see the questions table). No identifier, no IP stored (the function would drop it). Sent only when opted in, batched daily.
- **Cost:** a new piece of server code, the project's first analytics infrastructure, and a privacy-policy statement that Muviss runs a server. ADR 0019 already says an entitlement webhook would be the first server-side code. `[UNVERIFIED]` free tiers, not checked.
- **Licence / SDK:** none needed; plain Ktor, works on all six targets.
- **Strength:** the data never leaves our control and the policy statement is short. **Weakness:** we do the aggregation, retention and dashboards ourselves, and the "no identifier" promise is only as good as our code, which is what the Play and App Store reviewers and users have to trust.
- Using the existing Supabase project would mean a new processor line for the same vendor already used for sync. Whether an event table in the sync project is acceptable is an owner call `[UNVERIFIED]` about Supabase regions for this project.

### 6. Play Console and App Store Connect only (no code)

- Play Console gives installs, crashes, ANRs, and a Data safety form with no SDK. App Store Connect gives analytics and crash data from Apple. Neither reports in-app feature use.
- **Zero impact** on Data safety beyond what already exists, and on Apple's labels. Answers "is it used" only indirectly.

## Store disclosure, checked against primary pages

- **Google Play Data safety** (support.google.com/googleplay/android-developer/answer/10787469, checked 2026-12-05): "collect" means transmitting data off the device kept longer than needed for the real-time request. Data processed only on device needs no declaration. Data sent to an analytics third party must be declared even if it is not sold. Encryption in transit can be declared only if it applies to all data sent. Deletion mechanism must be declared if we offer one; the 90-day auto-delete path is mentioned.
- **Apple App Privacy** (developer.apple.com/app-store/app-privacy-details, checked 2026-12-05): "Collect" means transmitting off the device with retention beyond real-time servicing. "Linked to the user" unless de-identified before collection and not re-linked. Third-party SDK behaviour is the developer's responsibility to declare.
- **Impact of option C as recommended** (an opt-in, no-identifier, event-count signal sent to an EU processor): likely "Analytics, not linked" on both stores and no Tracking label, **if** the vendor does not reuse the data and no identifier is linked. `[UNVERIFIED]` until a vendor's data flow is read against the form.
- `docs/PRIVACY.md` lines 144–145 ("no analytics ... no telemetry") and the opening paragraph would need rewriting. The Sentry item (item 2) is the precedent for describing an optional signal with what it sends and where it is hosted. It is not a precedent for the default: Sentry is on by default in release builds and the user can turn it off, whereas an analytics option would be off by default.

## Shortlist (for the owner's decision)

| Option | Targets we can cover | Licence | Identifier | EU hosting | Free tier | Self-host | Effort |
|---|---|---|---|---|---|---|---|
| Aptabase | Android SDK; others by hand `[UNVERIFIED]` | MIT (Kotlin SDK) | None (rotating hash) | Yes | 20k/mo | `[UNVERIFIED]` | Medium |
| TelemetryDeck | Android SDK per vendor; wider `[UNVERIFIED]` | `[UNVERIFIED]` | Session id only | Yes (NL/EU) | 50k/mo (new accounts) | No | Low if SDK covers us |
| PostHog | All six (per docs) | MIT | Persistent distinct id | Yes (EU Cloud) | 1M/mo | Yes, heavy | Low, most data |
| Matomo | None (HTTP only) | `[UNVERIFIED]` | Visitor id | Yes (Frankfurt) | Trial; 29/mo entry | Yes, free | High |
| Own endpoint | All six | n/a | None by design | Our choice | n/a | n/a | High, new infra |
| Store statistics only | n/a | n/a | n/a | n/a | free | n/a | None |

## Recommendation

1. **Owner decision stays open** (as requested). Nothing to implement now.
2. **If opt-in analytics is wanted, prefer a no-identifier design**: the session-id model of TelemetryDeck or Aptabase, or our own endpoint. Reject PostHog for the first version: it is the best SDK coverage, but its distinct id is a persistent identifier and it would push the store answers from "not linked" to "linked", which is the trade this issue is meant to avoid.
3. **First spike (when triggered):** confirm the Kotlin SDK targets and licence for TelemetryDeck and Aptabase by reading their repos, and confirm the EU default for both. A one-day spike on the `triage_decision_recorded` event only.
4. **Decide when** (any one):
   - v1 is in production and the owner wants to compare the two triage control schemes, which `TriageAnalytics.kt` says cannot be done today;
   - an EPIC in `docs/EPICS.md` needs an adoption number (Next Pick result mode, onboarding skips) that store statistics cannot give;
   - the store statistics show a retention or crash pattern that needs feature-level context.
   Any decision reverses a stated product principle, so it needs an ADR, a `docs/PRIVACY.md` rewrite and the store answers in the same PR as the code. The landing and Play listing rules in `CLAUDE.md` apply only to free user-visible features; analytics would be a free opt-in feature, so the landing rule applies too.

## Unverified points (summary)

- Aptabase: HTTP API shape, self-host licence and cost, EU default, SDK coverage beyond Android.
- TelemetryDeck: Kotlin SDK platform coverage, SDK licence id, paid price, whether the Kotlin SDK sends only a session id.
- PostHog: persistence of distinct id on Android/iOS/wasm, EU Cloud price and region change, Kotlin 2.4 minimum for future versions.
- Matomo: Kotlin/mobile SDK existence and licence, which tier the 29/month price belongs to, licence of the community server.
- Supabase option: region and cost for a non-sync analytics table.
- EDPB position on analytics SDKs under Art. 5(3): not found. CNIL criteria are from secondary summaries; the CNIL sheet itself was not reached.
- Store label outcome for every option: a prediction from the definitions, not a checked answer.
