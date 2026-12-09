#!/bin/bash
# Prints the UDID of an available simulator of the given family (iPhone by
# default, or iPad) on the newest installed iOS runtime, for
# `xcodebuild test -destination "platform=iOS Simulator,id=…"`.
#
#   scripts/ios/simulator-udid.sh          # an iPhone
#   scripts/ios/simulator-udid.sh iPad     # an iPad
#
# A device *name* is not stable: GitHub's macOS images drop older models (the
# UI smoke step pinned "iPhone 16" and failed once the runner only had
# "iPhone 16e" and "iPhone 17"), and a developer's Mac has whatever Xcode made.
set -euo pipefail
family="${1:-iPhone}"
case "$family" in
  iPhone|iPad) ;;
  *) echo "usage: $0 [iPhone|iPad]" >&2; exit 2 ;;
esac
xcrun simctl list devices available -j | FAMILY="$family" python3 -c '
import json, os, re, sys
family = os.environ["FAMILY"]
devices = json.load(sys.stdin)["devices"]
def version(runtime):
    return [int(n) for n in re.findall(r"\d+", runtime.rsplit("iOS", 1)[-1])]
for runtime in sorted((r for r in devices if ".iOS-" in r), key=version, reverse=True):
    for device in devices[runtime]:
        if device["name"].startswith(family):
            print(device["udid"])
            sys.exit(0)
sys.exit(f"no available {family} simulator; install an iOS runtime in Xcode")
'
