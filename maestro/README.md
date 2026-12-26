# Maestro golden-path flows (#484)

End-to-end flows for the paths a release smoke pass checks by hand (`docs/RELEASING.md` §8), on an Android
emulator:

| Flow | Path |
|---|---|
| `first_launch.yaml` | A fresh install shows the introduction; Skip lands on Search; it stays gone after a restart. |
| `add_and_tick.yaml` | Find a show, add it to the Library, tick an episode; restart; the tick and the status are kept. |
| `restore.yaml` | Restore a backup through the system file picker; restart; its titles and ticks are in the Library. |

## Rules for these flows
- Select by what a screen reader announces: visible text or accessibility label. Never by index or coordinates.
- Do not duplicate a `runComposeUiTest`. These cross navigation, persistence, the real database and the system
  file picker, which no in-process test reaches.
- The emulator's language must be English.
- iOS is not covered. The selectors may port, but nothing has been tried on the simulator.

## In CI
`.github/workflows/maestro.yml` runs all three weekly and on demand (Actions → Maestro → Run workflow). It is
not a required check. It uses the `TMDB_READ_TOKEN` secret and talks to TMDB, so read a red run's screenshots
(the `maestro-output` artifact) before blaming the code.

## Running locally
You need [Maestro](https://docs.maestro.dev) (`brew install mobile-dev-inc/tap/maestro`; CI pins the version in
the workflow), one running emulator, and a TMDB credential in `local.properties` (CLAUDE.md, "Setup gotchas").

```bash
./gradlew :app:androidApp:assembleDebug
maestro/run.sh app/androidApp/build/outputs/apk/debug/androidApp-debug.apk              # every flow
maestro/run.sh app/androidApp/build/outputs/apk/debug/androidApp-debug.apk maestro/restore.yaml
```

The flows wipe the app's data, so `run.sh` refuses anything but an emulator. A slow emulator can show a "System UI
isn't responding" dialog that covers the app and fails every flow; `run.sh` asks the system not to show new ones
and taps "Wait" on one that is already up. Screenshots and logs
are written under `build/maestro/`.

## Seeing a flow go red
A check that never fails proves nothing. Break the **behaviour**, not a label (renaming a string only shows that
the selector reads text), build, run the flow, see it fail at the expected step, and revert.

| Flow | Break | Expected failure |
|---|---|---|
| `first_launch` | In `OnboardingViewModel.finish`, remove the `onFinished()` call. | `"Search movies & TV" is visible` |
| `add_and_tick` | In `SqlDelightProgressRepository.setSeen`, skip `recordFirstPlayIfUnseen`. | `"Mark season 1 episode 2 as seen" is visible` |
| `restore` | In `SqlDelightBackupRestorer`, skip the `backup.progress` loop. | `"Not started 1" is visible` |

All three were seen to fail that way, and to pass again after reverting, on 2026-12-25 (Maestro 2.14.0, API 36
arm64 emulator).
