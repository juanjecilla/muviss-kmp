#!/usr/bin/env bash
# Installs a debug APK on the one connected emulator and runs the Maestro flows against it (#484).
# Used by .github/workflows/maestro.yml and by hand; see maestro/README.md.
#
#   maestro/run.sh APK [FLOW...]       FLOW defaults to every flow
#
# With several devices connected, set ANDROID_SERIAL. Emulators only: the flows wipe the app's data.
set -euo pipefail

apk=${1:?usage: maestro/run.sh APK [FLOW...]}
shift
dir=$(cd "$(dirname "$0")" && pwd)
serial=${ANDROID_SERIAL:-$(adb devices | awk 'NR > 1 && $2 == "device" { print $1 }')}

case $serial in
  emulator-*) ;;
  *)
    echo "Need exactly one emulator, or ANDROID_SERIAL set to one (got: ${serial:-none})." >&2
    exit 1
    ;;
esac
# A newline means two devices.
if [[ $serial == *$'\n'* ]]; then
  echo "Several devices are connected; set ANDROID_SERIAL." >&2
  exit 1
fi

export MAESTRO_CLI_NO_ANALYTICS=1

# A slow emulator's "System UI isn't responding" dialog covers the app and fails every flow.
adb -s "$serial" shell settings put global hide_error_dialogs 1
adb -s "$serial" install -r "$apk"
adb -s "$serial" push "$dir/../feature/settings/data/src/jvmTest/resources/backups/v1-export.json" \
  /sdcard/Download/muviss-restore-fixture.json

if [[ $# -eq 0 ]]; then
  set -- "$dir/first_launch.yaml" "$dir/add_and_tick.yaml" "$dir/restore.yaml"
fi

# hide_error_dialogs does not close a dialog that is already up.
maestro --device "$serial" test "$dir/dismiss_system_dialog.yaml"

# Every flow runs, so one failure does not hide the next one's result.
failed=0
for flow in "$@"; do
  maestro --device "$serial" test "$flow" \
    --debug-output "${MAESTRO_OUTPUT_DIR:-$dir/../build/maestro}/$(basename "$flow" .yaml)" --flatten-debug-output ||
    failed=1
done
exit "$failed"
