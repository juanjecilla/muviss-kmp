# Maestro golden-path flows (#484)

Two end-to-end flows for the paths a release smoke pass used to check by hand (`docs/RELEASING.md` §8):

| Flow | Path |
|---|---|
| `first_launch.yaml` | A fresh install shows the introduction; Skip lands on Search. |
| `add_and_tick.yaml` | Find a show, add it to the Library, tick its next episode, see it in the Library. |

Restore is not written. Its import goes through the Android system file picker, whose screens differ
by Android version, and nothing here could observe them. Add it only after someone has run it by hand.

**Status: unrun.** Written on 2026-12-25 with no Maestro CLI and no emulator on the machine that wrote them.
Nothing here has been seen to pass or to fail.

## Rules for these flows
- Select by what a screen reader announces: visible text or accessibility label. Never by index or coordinates.
- Do not duplicate a `runComposeUiTest`. These cross navigation, persistence and the real database, which no
  in-process test reaches.
- Not in CI. The add-and-tick flow needs a TMDB key, and CI here has no secrets, so a CI lane could only run
  the first-launch flow. That is too little to justify an emulator job.
- iOS is not covered. The selectors may port, but nothing has been tried on the simulator.

## Running locally (Android emulator)
You need Maestro installed (its own installer, not part of this repo) and a running emulator.

```bash
./gradlew :app:androidApp:assembleDebug
adb install -r app/androidApp/build/outputs/apk/debug/androidApp-debug.apk   # adjust the path if the output differs
maestro test maestro/first_launch.yaml
maestro test maestro/add_and_tick.yaml   # needs a TMDB key in local.properties, see CLAUDE.md
```

## Before trusting a flow: see it go red
A check that never fails proves nothing. Before a flow is relied on, a person must see it fail on a
deliberately broken build, and the result must be recorded. For example:

- `first_launch.yaml`: change `onboarding_skip` in `feature/onboarding/ui/src/commonMain/composeResources/values/strings.xml`
  to another word, run the flow, expect failure at `tapOn: "Skip"`.
- `add_and_tick.yaml`: change `add_to_library` in `feature/search/ui/src/commonMain/composeResources/values/strings.xml`,
  run the flow, expect failure at `tapOn: "Add to Library"`.

Revert the change before committing. Record the device, the build and the failing step in #484.
