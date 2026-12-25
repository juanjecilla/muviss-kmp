# Muviss collects no usage analytics

**Status:** accepted (#29, owner decision 2026-12-25). Research: `docs/research/analytics.md`.

#29 asked whether Muviss should send usage analytics, so the team could see which features
are used and compare EPIC 19's two triage control schemes with data. The research (PR #1335)
compared a hosted EU product (Aptabase, TelemetryDeck), PostHog, Matomo and an own endpoint, and
found every option either reverses `docs/PRIVACY.md` ("no analytics, no advertising, no telemetry,
no third-party trackers") or needs a consent flow and a persistent identifier to be useful. The
owner decided on 2026-12-25 that Muviss collects no usage analytics.

## Decision

- **No analytics vendor, no event counts, no usage telemetry.** Nothing is sent to a third party
  or to an endpoint of ours for product measurement.
- **`docs/PRIVACY.md` stays as it is.** It already says so; this ADR records why it stays true.
- **The seams stay no-op.** `TriageAnalytics` and the other analytics hooks in the code remain
  no-op trackers. No new event is added to them.
- **Crash reporting is not analytics.** Sentry crash reports (ADR-era, opt-out in Settings) are
  governed by `docs/PRIVACY.md` and are unchanged by this decision.
- **Store statistics are the only usage signal.** Play Console and App Store Connect aggregate
  figures (installs, crashes, retention by cohort) are read by the owner, with no code and no
  consent.

## Consequences

- EPIC 19's two triage control schemes (buttons and gestures) ship as a user preference. They
  cannot be compared empirically, and no feature-usage question is answered from our data.
- Product choices that would have been tuned from usage counts are made from direct user
  feedback (the Feature Request link, EPIC 53, ADR 0035) and from the research notes.
- Reversing this needs a new ADR that supersedes this one, a consent flow designed first, and a
  rewrite of `docs/PRIVACY.md` before any code. The research document lists the shortlist and its
  unverified points, so that ADR does not start from zero.
