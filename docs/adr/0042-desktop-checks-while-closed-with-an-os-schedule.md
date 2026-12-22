# Desktop checks for new episodes with an OS schedule, not a resident app

**Status:** accepted (#42). macOS and Linux only; Windows is deferred.

Closing the desktop window quits the app, so the 12-hour timer only ran while a
window was open. The OS now starts the app with `--refresh-once`: one check, one
notification, exit. No window, no tray, nothing resident.

| OS | Schedule | Notification |
|---|---|---|
| macOS | LaunchAgent in `~/Library/LaunchAgents` | `osascript` |
| Linux | systemd user service and timer | `notify-send` |

Windows gets no schedule yet: the installer is unsigned (#179), and a
background task that runs an unsigned binary is not something to register on
someone's machine. A Windows app checks only while a window is open, and its
settings note says so.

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

## The secret store

Building the desktop secret store (KSafe) tests the OS key store by writing,
reading and deleting an item. A scheduled run has no window to explain a prompt,
so it binds a store that never builds it. It reads KSafe's file only to learn
whether an Own TMDB Key is stored, and if one is, it checks nothing: reading the
key means building the store, and ADR 0027 keeps other credentials out of that
person's requests.

A window's own launch does not build it either unless a secret is stored, or one is
being saved or cleared (`LazySecretStore`, #1804).

## Consequences

- Only a packaged app registers. An unpackaged run, or a macOS app opened from
  its disk image, has no path that will still be there.

## Known gaps

- No schedule on Windows until the installer is signed (#179).
- Someone using an Own TMDB Key gets no check while Muviss is closed.
- macOS shows an `osascript` notification under Script Editor, not Muviss.
- People who already had notifications on must turn them off and on once.
- A schedule the OS refuses (a Linux without systemd) is not reported in the app.
  Turning the setting off and on tries again.
- Removing the app without turning notifications off first leaves a schedule that
  points at nothing and fails quietly.
- Registration and delivery are unverified on real macOS and Linux systems.
