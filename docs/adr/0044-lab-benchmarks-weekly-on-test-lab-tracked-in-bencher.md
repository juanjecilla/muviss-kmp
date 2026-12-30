# Lab benchmarks run weekly on Test Lab and are tracked in Bencher; field data comes from Play Vitals

**Status:** accepted (EPIC 58, #2033). Nothing is built yet; the tasks are #2034-#2047.

Muviss measures performance by counting operations (`LibraryQueryBudgetTest`, `TriagePerformanceBudgetTest`, ...). That catches an N+1 query and says nothing about frame time, startup or memory on a real device. #30 asked for a macrobenchmark and was parked because it assumed an emulator in CI, and the owner ruled on 2026-12-05 that macrobenchmarks stay manual on a device. The result is no wall-clock number anywhere, and a baseline profile (`:app:baselineprofile`) that nothing verifies.

## Decision

**Android Macrobenchmark is the harness, on a physical device, never on an emulator.** The official guidance says emulators give unrepresentative numbers and the library errors on them unless suppressed. Device floor is **API 34**: `set-app-locales` needs 33, `frameOverrunMs` 31, and below 34 `CompilationMode.None()` reinstalls the APK, which would wipe the seeded library.

**Runs are a local script plus a weekly scheduled Firebase Test Lab run**, not a PR gate and not an emulator lane. This keeps the #30 ruling about the emulator lane (#460) and amends the part that said "by hand only": a weekly run is what gives a trend. PRs touching `app/benchmark/**` get an assemble-only check.

**Results are tracked in Bencher** (open source, free for public repos). Its `json` adapter takes Bencher Metric Format, not the androidx output, so a converter (`scripts/benchmark/to-bmf`) maps median startup, frame-time percentiles, peak memory and trace sums. Thresholds on the median (startup) and P95/P99 (frames) fail the weekly run, and a failing run opens a GitHub issue.

**Field data is Play Console Android Vitals, read by hand.** No performance SDK ships in the app, so `docs/PRIVACY.md` stays true and Sentry tracing stays off (`tracingInstrumentation.enabled = false`). Vitals is empty until enough users opt in, so the lab number leads and the field number confirms.

**Every journey runs under two compilation modes**, `Partial(BaselineProfileMode.Require)` and `None()`, so the baseline profile's value is a measured number rather than an assumption. Journeys are shared with the profile generator in one module, `:app:benchmark`.

**Selectors are semantic**: text, content description and role, through UiAutomator 2.4 `onElement {}`, with the app locale pinned to en-US in setup. A resource id (`testTagsAsResourceId`) is opted into per node, only where a node has no semantic handle, never globally. A global switch turns every `testTag` in the app into an externally visible id and ties the benchmark to test-only names.

**Seed data is a backup fixture restored through the real import path**, once per compilation, never per iteration. It exercises the restore code the user has, and needs no benchmark-only code in the shipped app.

## Why not the alternatives

- *Emulator in CI.* Unrepresentative numbers, and already ruled out in #30.
- *Self-hosted runner with a phone.* Steadiest numbers, but always-on hardware for a one-person project.
- *`github-action-benchmark` to gh-pages.* Zero services, but no per-testbed history or threshold statistics.
- *Grafana or SigNoz self-hosted.* The dashboards of a Datadog-like tool, with infrastructure to run.
- *Sentry Performance for field data.* Real-user traces, but it needs a consent and privacy change, and #29 records that choosing a usage-analytics vendor reverses a product principle.
- *testTag on everything.* Quick to write; see the selector rule above.

## Consequences

- Two maintainer-only steps (a Test Lab project and a Bencher project, both with CI secrets) sit outside the repo; the tasks that need them carry `needs-owner`.
- A benchmark that cannot find its node fails the run instead of recording a wrong number; waits are conditions, never sleeps.
- iOS gets its own epic (XCTest metrics, #2048); desktop and web have no standard harness and stay out.
