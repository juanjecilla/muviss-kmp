# Desktop checks for new episodes with an OS schedule, not a resident app

**Status:** accepted (#42).

Closing the desktop window quits the app, so the 12-hour timer only ran while a
window was open. The OS now starts the app with `--refresh-once`: one check, one
notification, exit. No window, no tray, nothing resident.

| OS | Schedule | Notification |
|---|---|---|
| macOS | LaunchAgent in `~/Library/LaunchAgents` | `osascript` |
| Linux | systemd user service and timer | `notify-send` |
| Windows | Task Scheduler task, no administrator rights | PowerShell tray balloon |

Considered: a login item that keeps the app in the tray. It reuses the timer and
the tray notification, but leaves a process, a database and a Compose runtime
running that the person did not expect.

## Opt-in

The switch is the existing notifications setting; no new one and no migration.

- The schedule is registered **only when the setting changes from off to on**
  while a window is open.
- At startup an existing schedule is repaired (the app moved) or removed (the
  setting is off). Startup never creates one.
- "Installed" is read from the definition files, not stored.

**Limitation:** someone who already had notifications on before this shipped gets
no schedule until they turn the setting off and on once. That is deliberate: on
an install older than the first-run introduction, "on" was a column default that
nobody chose, and an agent that runs in the background must not follow from it.

## The second process

- The window holds a shared lock on a file beside the database; the check needs
  it alone, so it does nothing while a window is open.
- The check never creates or migrates the database. It exits if the schema is not
  this build's.
- A window can still open while a check runs. SQLite's locking covers the writes;
  the migration itself re-reads the version inside its transaction.

## Consequences

- Only a packaged app registers. An unpackaged run, or a macOS app opened from
  its disk image, has no path that will still be there.
- macOS shows an `osascript` notification under Script Editor, not Muviss.
- Removing the app without turning notifications off first leaves a schedule that
  points at nothing and fails quietly.
- A schedule the OS refuses (a Linux without systemd) is not reported in the app.
  Turning the setting off and on tries again.
- The Windows task runs an unsigned binary until the installer is signed (#179).
