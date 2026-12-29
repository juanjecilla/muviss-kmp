#!/bin/bash
# Tests for scripts/ios/simulator-udid.sh (#521). xcrun is faked on PATH with a
# canned `simctl list devices available -j`, so the test never touches a
# simulator and runs on any host with python3.
#   scripts/ios/test/simulator-udid-test.sh
set -uo pipefail
SCRIPTS="$(cd "$(dirname "$0")/.." && pwd)"
failures=0
pass() { printf '  \033[32mok\033[0m   %s\n' "$1"; }
fail() { printf '  \033[31mFAIL\033[0m %s\n' "$1"; failures=$((failures + 1)); }
expect_eq() { if [ "$2" = "$3" ]; then pass "$1"; else fail "$1: expected '$3', got '$2'"; fi; }

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

# A fake xcrun that prints the JSON file named by FAKE_DEVICES.
BIN="$WORK/bin"
mkdir -p "$BIN"
# shellcheck disable=SC2016 # the fake reads $FAKE_DEVICES when it runs, not now
printf '#!/bin/sh\ncat "$FAKE_DEVICES"\n' > "$BIN/xcrun"
chmod +x "$BIN/xcrun"

# Two runtimes, each with an iPhone and an iPad, plus a watch the family match must skip.
# The newest runtime must win for each family.
cat > "$WORK/full.json" <<'JSON'
{"devices": {
  "com.apple.CoreSimulator.SimRuntime.iOS-17-0": [
    {"name": "iPhone 15", "udid": "OLD-IPHONE"},
    {"name": "iPad (10th generation)", "udid": "OLD-IPAD"}
  ],
  "com.apple.CoreSimulator.SimRuntime.iOS-18-5": [
    {"name": "iPhone 16e", "udid": "NEW-IPHONE"},
    {"name": "iPad Pro 11-inch (M4)", "udid": "NEW-IPAD"}
  ],
  "com.apple.CoreSimulator.SimRuntime.watchOS-11-0": [
    {"name": "Apple Watch Series 10", "udid": "WATCH"}
  ]
}}
JSON

# A runtime with no iPad at all.
cat > "$WORK/no-ipad.json" <<'JSON'
{"devices": {
  "com.apple.CoreSimulator.SimRuntime.iOS-18-5": [
    {"name": "iPhone 16e", "udid": "ONLY-IPHONE"}
  ]
}}
JSON

run() { FAKE_DEVICES="$WORK/full.json" PATH="$BIN:/usr/bin:/bin" "$SCRIPTS/simulator-udid.sh" "$@" 2>/dev/null; }

echo "family selection"
expect_eq "no argument picks the newest iPhone" "$(run)" "NEW-IPHONE"
expect_eq "iPhone picks the newest iPhone" "$(run iPhone)" "NEW-IPHONE"
expect_eq "iPad picks the newest iPad, not the iPhone" "$(run iPad)" "NEW-IPAD"

echo "no simulator of the family"
out="$(FAKE_DEVICES="$WORK/no-ipad.json" PATH="$BIN:/usr/bin:/bin" "$SCRIPTS/simulator-udid.sh" iPad 2>&1)"
rc=$?
expect_eq "missing iPad exits non-zero" "$([ "$rc" -ne 0 ] && echo failed)" "failed"
case "$out" in
  *"no available iPad simulator"*) pass "missing iPad names the family" ;;
  *) fail "missing iPad message: $out" ;;
esac

echo "bad argument"
FAKE_DEVICES="$WORK/full.json" PATH="$BIN:/usr/bin:/bin" "$SCRIPTS/simulator-udid.sh" Watch >/dev/null 2>&1
expect_eq "unknown family is rejected with status 2" "$?" "2"

echo
if [ "$failures" -eq 0 ]; then
  echo "all simulator-udid tests passed"
else
  echo "$failures failed"
fi
[ "$failures" -eq 0 ]
