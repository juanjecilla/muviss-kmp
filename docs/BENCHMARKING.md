# Benchmarking

Wall-clock performance on a real device: startup, scrolling, navigation, memory, traced hot paths. Why it is built this way: ADR 0044. Work is tracked in EPIC 58 (#2033).

> **Status: planned.** Nothing below exists yet except the baseline-profile module, which is still `:app:baselineprofile`. Each section names the issue that builds it; replace "planned" with the real command when that issue lands.

## What measures what

| Question | Metric | Notes |
|---|---|---|
| How long until the first frame? | `StartupTimingMetric` → `timeToInitialDisplayMs` | `COLD`, `WARM`, `HOT` are different tests |
| How long until content is on screen? | `StartupTimingMetric` → `timeToFullDisplayMs` | Only reported if the screen calls `ReportDrawnWhen` (Compose: never `reportFullyDrawn()` by hand) |
| Does it drop frames? | `FrameTimingMetric` | Read P95/P99 of `frameDurationCpuMs` and `frameOverrunMs` (positive = missed deadline, API 31+). Never the mean |
| How much memory at peak? | `MemoryUsageMetric(Mode.Max)` | Process memory; do not claim GPU memory |
| How long does this code path take? | `TraceSectionMetric("Name")` | Needs a `traceSection("Name") { }` in the app (experimental API) |

Every journey runs twice, `CompilationMode.Partial(BaselineProfileMode.Require)` and `None()`. The gap between the two is the profile's value.

## Running (planned: #2043, #2044)

- **Local:** `scripts/benchmark/run-local.sh` on a physical **API 34+** device (`ANDROID_SERIAL`). Not an emulator.
- **Weekly:** `.github/workflows/benchmark.yml` on a Firebase Test Lab physical device, sharded to fit the free tier, then `to-bmf` and `bencher run`. A failed threshold opens an issue.
- **On a PR:** assemble-only (`:app:benchmark:assembleBenchmarkRelease`). No device run.

## Reading the results (planned: #2045)

Bencher testbed per device model; thresholds on the median for startup and on P95/P99 for frames. Retune a threshold in a PR that says why.

## Field data (planned: #2046)

Play Console > Android Vitals: slow cold/warm/hot start, slow and frozen frames, ANR. Empty until enough opted-in users exist. The app sends nothing itself (`docs/PRIVACY.md`).

## Selector rules

1. Find nodes by text, content description or role through UiAutomator 2.4 `onElement { }`. The setup pins the app locale to en-US.
2. Do not add a `testTag` for a benchmark. If a node has no semantic handle, first ask whether it needs a content description for accessibility; only if it truly has none, opt that one node into `testTagsAsResourceId`. Never enable it globally.
3. Wait on a condition (`Until.hasObject`, `onElement` with a timeout) and fail the run if it never comes true. No `sleep`, and never ignore the result of a wait.
4. Rows off screen of a `LazyColumn` are not composed: scroll by gesture, do not look for them.

## Adding a new Benchmark Journey

1. **Name the question.** One sentence: "how long / how smooth is X on a populated library". If you cannot, it is not a journey yet.
2. **Pick the metric** from the table. Frames for motion, startup metrics for a launch, `TraceSectionMetric` for a code path, memory only for a journey that scrolls a lot.
3. **Reuse setup.** Start from `Journeys` (onboarding completed, fixture restored, locale pinned). Do not restore the fixture inside `setupBlock`.
4. **Add the hook if the question is about a code path.** `traceSection("Area.what") { }` in the code, a `TraceSectionMetric("Area.what")` in the benchmark. Suspend paths use the async variant.
5. **Write the class** under `app/benchmark/.../benchmarks/`, one `@Test` per compilation mode, `iterations` from the shared config, selectors per the rules above.
6. **Run it** locally on API 34+ and check the JSON has the metric you expect. A journey that records nothing is a bug.
7. **Wire it into the weekly shard** it fits (startup, or frames) and give it a Bencher threshold.
8. **Tell the glossary** if you introduced a term (CONTEXT.md).

## Traps from the article this started from

The "12 tests" article this plan reviewed sets no compilation mode, omits `ReportDrawn`, uses a fixed `sleep` for animations, ignores the result of a wait in its pagination test, and measures background/foreground with frame timing (use `StartupMode.HOT`). None of that is copied here.
