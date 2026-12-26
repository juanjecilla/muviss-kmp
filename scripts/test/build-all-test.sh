#!/usr/bin/env bash
# Proves scripts/build-all.sh's argument handling, lane selection, daemon
# stops and failure behaviour (#689). The script runs in a throwaway repository
# with a fake ./gradlew that logs its arguments, so nothing here builds anything.
set -uo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../build-all.sh"
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT

repo="$tmp/repo"
mkdir -p "$repo/scripts"
cp "$script" "$repo/scripts/build-all.sh"
cat > "$repo/gradlew" <<'FAKE'
#!/usr/bin/env bash
# Logs every invocation; fails when FAKE_FAIL occurs in its arguments.
echo "$*" >> "$BUILD_ALL_CALLS"
# Stands in for the packaged app: records the data directory it was given and whether that
# directory existed, then opens a "database" in it unless FAKE_NO_DB says the app ignored it.
if [[ "$*" == *runDistributable* ]]; then
  dir="${MUVISS_DATA_DIR:-}"
  if [ -n "$dir" ] && [ -d "$dir" ]; then
    echo "$dir" > "$BUILD_ALL_CALLS.data-dir"
    [ -n "${FAKE_NO_DB:-}" ] || : > "$dir/muviss.db"
  fi
  [ -z "${FAKE_FIRST_FRAME:-}" ] || echo "muviss: first frame composed"
fi
if [ -n "${FAKE_FAIL:-}" ] && [[ "$*" == *"$FAKE_FAIL"* ]]; then exit 1; fi
exit 0
FAKE
chmod +x "$repo/gradlew"
export BUILD_ALL_CALLS="$tmp/calls"

# run [args...] sets $out (combined output), $code (exit status), $calls (fake gradlew log).
# FAKE_FAIL, when set in the caller's environment, reaches the fake gradlew.
run() {
  : > "$BUILD_ALL_CALLS"
  out="$("$repo/scripts/build-all.sh" "$@" 2>&1)"; code=$?
  calls="$(cat "$BUILD_ALL_CALLS")"
}

fail=0
report() { # name, then 0 for pass / non-zero for fail
  local name="$1" ok="$2"
  if [ "$ok" -eq 0 ]; then
    echo "ok   $name"
  else
    echo "FAIL $name (exit $code)"
    while IFS= read -r l; do echo "     out| $l"; done <<< "$out"
    while IFS= read -r l; do echo "     gradlew| $l"; done <<< "$calls"
    fail=1
  fi
}
has() { case "$1" in *"$2"*) return 0 ;; *) return 1 ;; esac; } # has haystack needle

is_macos=0; [ "$(uname -s)" = Darwin ] && is_macos=1

run --help
if [ "$code" -eq 0 ] && has "$out" "jvm-tests" && [ -z "$calls" ]; then r=0; else r=1; fi
report "--help exits 0, lists the lanes, runs nothing" $r

run bogus-lane
if [ "$code" -eq 2 ] && [ -z "$calls" ]; then r=0; else r=1; fi
report "unknown lane exits 2 without running gradle" $r

run --nope
if [ "$code" -eq 2 ] && [ -z "$calls" ]; then r=0; else r=1; fi
report "unknown option exits 2 without running gradle" $r

run --dry-run jvm-tests
if [ "$code" -eq 0 ] && has "$calls" "jvmTest" && has "$calls" "--dry-run" && ! has "$calls" "--stop"; then r=0; else r=1; fi
report "--dry-run passes Gradle's --dry-run and stops no daemon" $r

run jvm-tests
first_line="$(head -n 1 "$BUILD_ALL_CALLS")"
unit_line="$(grep -n -- 'jvmTest' "$BUILD_ALL_CALLS" | head -n 1 | cut -d: -f1)"
cov_line="$(grep -n 'koverXmlReport' "$BUILD_ALL_CALLS" | head -n 1 | cut -d: -f1)"
if [ "$code" -eq 0 ] && [ "$first_line" = "--stop" ]; then r=0; else r=1; fi
report "real run stops the daemon before the first heavy step" $r
if [ "$code" -eq 0 ] && [ -n "$unit_line" ] && [ -n "$cov_line" ] && [ "$unit_line" -lt "$cov_line" ]; then r=0; else r=1; fi
report "real run runs unit tests before coverage" $r
# The lane dispatcher's stop alone would pass the check above with the per-step
# stops removed, so look at the call logged just before each heavy step.
before_unit="$(sed -n "$((unit_line - 1))p" "$BUILD_ALL_CALLS")"
before_cov="$(sed -n "$((cov_line - 1))p" "$BUILD_ALL_CALLS")"
if [ "$code" -eq 0 ] && [ "$unit_line" -gt 1 ] && [ "$before_unit" = "--stop" ] && [ "$before_cov" = "--stop" ]; then r=0; else r=1; fi
report "each heavy step stops the daemon right before it runs" $r

export FAKE_FAIL=jvmTest
run jvm-tests
unset FAKE_FAIL
if [ "$code" -eq 1 ] && ! has "$calls" "koverXmlReport"; then r=0; else r=1; fi
report "a failing step stops the lane before the next step" $r
# A red run must not leave the daemon it started running: the last call is --stop.
if [ "$code" -eq 1 ] && [ "$(tail -n 1 "$BUILD_ALL_CALLS")" = "--stop" ]; then r=0; else r=1; fi
report "a failing step still stops the daemon on exit" $r

export FAKE_FAIL=jvmTest
run --dry-run jvm-tests
unset FAKE_FAIL
if [ "$code" -eq 1 ] && ! has "$calls" "--stop"; then r=0; else r=1; fi
report "a failing dry-run step stops no daemon" $r

run "shared release"
if [ "$code" -eq 2 ] && [ -z "$calls" ]; then r=0; else r=1; fi
report "two lane names passed as one argument exit 2 and run nothing" $r

run --dry-run static
if [ "$code" -eq 0 ] && has "$out" "would run: scripts/gradle/test/verification-test.sh"; then r=0; else r=1; fi
report "dry-run prints shell steps instead of running them" $r

run --dry-run shared release
if [ "$code" -eq 0 ] && has "$out" "==> [shared]" && has "$out" "==> [release]"; then r=0; else r=1; fi
report "named lanes run in the order given" $r

# The web lane's lockfile check reads git. A failing git must fail the lane closed:
# its empty output is not a clean store. The fake git sits first on PATH for these runs.
mkdir -p "$tmp/bin"
cat > "$tmp/bin/git" <<'FAKE'
#!/usr/bin/env bash
# Stands in for git in the web lane's `git status --porcelain -- kotlin-js-store/`.
if [ -n "${FAKE_GIT_FAIL:-}" ]; then echo "fatal: not a git repository" >&2; exit 128; fi
if [ -n "${FAKE_GIT_STALE:-}" ]; then echo " M kotlin-js-store/yarn.lock"; fi
exit 0
FAKE
chmod +x "$tmp/bin/git"
export PATH="$tmp/bin:$PATH"

export FAKE_GIT_FAIL=1
run web
unset FAKE_GIT_FAIL
if [ "$code" -eq 1 ] && has "$out" "cannot check kotlin-js-store" && ! has "$out" "done (web)"; then r=0; else r=1; fi
report "a failing git fails the web lane closed, not as a clean store" $r

export FAKE_GIT_STALE=1
run web
unset FAKE_GIT_STALE
if [ "$code" -eq 1 ] && has "$out" "kotlin-js-store/ is stale"; then r=0; else r=1; fi
report "a stale kotlin-js-store fails the web lane" $r

run web
if [ "$code" -eq 0 ] && has "$out" "done (web)" && has "$calls" "wasmJsBrowserDistribution"; then r=0; else r=1; fi
report "a clean kotlin-js-store lets the web lane finish, with CI's production Wasm distribution" $r

# The desktop smoke launch is a full launch of the packaged app, so a default run
# skips it and only --desktop-smoke runs it.
run desktop
if [ "$code" -eq 0 ] && has "$out" "desktop smoke launch skipped" && ! has "$calls" "runDistributable" && has "$calls" "verifyJlinkModules"; then r=0; else r=1; fi
report "default desktop lane skips the smoke launch and runs its Gradle steps" $r

run --dry-run --desktop-smoke desktop
if [ "$code" -eq 0 ] && has "$out" "would run: MUVISS_DATA_DIR=<temp dir> MUVISS_EXIT_AFTER_FIRST_FRAME=1" && ! has "$out" "desktop smoke launch skipped"; then r=0; else r=1; fi
report "--desktop-smoke dry-run prints the smoke launch instead of skipping it" $r

# Off macOS the launch goes through xvfb-run; this one drops its -a and runs the rest.
cat > "$tmp/bin/xvfb-run" <<'FAKE'
#!/usr/bin/env bash
[ "${1:-}" = -a ] && shift
exec "$@"
FAKE
chmod +x "$tmp/bin/xvfb-run"

# The launch must get a data directory of its own that exists while it runs and is
# gone afterwards, or it opens and migrates the developer's real library (#1398).
smoke() { # sets $data_dir to the directory the launch was given, empty when it got none
  rm -f "$BUILD_ALL_CALLS.data-dir"
  run --desktop-smoke desktop
  data_dir="$(cat "$BUILD_ALL_CALLS.data-dir" 2>/dev/null)"
}

export FAKE_FIRST_FRAME=1
smoke
if [ "$code" -eq 0 ] && has "$calls" "runDistributable" && [ -n "$data_dir" ] && [ ! -e "$data_dir" ]; then r=0; else r=1; fi
report "--desktop-smoke launches against a temp data directory and removes it" $r

export FAKE_NO_DB=1
smoke
unset FAKE_NO_DB
if [ "$code" -eq 1 ] && has "$out" "did not open its database in" && [ -n "$data_dir" ] && [ ! -e "$data_dir" ]; then r=0; else r=1; fi
report "a launch that ignores the temp data directory fails" $r
unset FAKE_FIRST_FRAME

smoke
if [ "$code" -eq 1 ] && has "$out" "did not reach a first frame" && [ -n "$data_dir" ] && [ ! -e "$data_dir" ]; then r=0; else r=1; fi
report "a launch without a first frame fails and still removes its data directory" $r

if [ "$is_macos" -eq 0 ]; then
  run --dry-run
  if [ "$code" -eq 0 ] && has "$out" "skipping the ios lane" && ! has "$out" "[ios]"; then r=0; else r=1; fi
  report "no lane selection skips ios off macOS, with a notice" $r

  run ios
  if [ "$code" -eq 2 ] && [ -z "$calls" ]; then r=0; else r=1; fi
  report "naming ios off macOS is an error that runs nothing" $r
else
  echo "skip ios-off-macOS checks (this is macOS)"
  # The iOS UI smoke must build before the daemons stop and run after it: a test
  # run that rebuilds would start Gradle again inside the simulator's run.
  run --dry-run ios
  build_at="$(printf '%s\n' "$out" | grep -n 'would run: xcodebuild build-for-testing' | head -n 1 | cut -d: -f1)"
  stop_at="$(printf '%s\n' "$out" | grep -n 'would stop the Gradle and Kotlin daemons' | head -n 1 | cut -d: -f1)"
  run_at="$(printf '%s\n' "$out" | grep -n 'would run: scripts/ios/with-memory-sample.sh xcodebuild test-without-building' | head -n 1 | cut -d: -f1)"
  if [ "$code" -eq 0 ] && [ -n "$build_at" ] && [ -n "$stop_at" ] && [ -n "$run_at" ] \
    && [ "$build_at" -lt "$stop_at" ] && [ "$stop_at" -lt "$run_at" ]; then r=0; else r=1; fi
  report "ios smoke order: build-for-testing, stop daemons, test-without-building" $r

  # The iPad export run comes after the iPhone run and the simulator shutdown.
  ipad_at="$(printf '%s\n' "$out" | grep -n '<ipad-udid>' | head -n 1 | cut -d: -f1)"
  shutdown_at="$(printf '%s\n' "$out" | grep -n 'shut the iPhone simulator down' | head -n 1 | cut -d: -f1)"
  if [ "$code" -eq 0 ] && [ -n "$ipad_at" ] && [ -n "$shutdown_at" ] && [ -n "$run_at" ] \
    && [ "$run_at" -lt "$shutdown_at" ] && [ "$shutdown_at" -lt "$ipad_at" ]; then r=0; else r=1; fi
  report "ios dry-run: iPad export run comes after the iPhone run and the shutdown" $r
fi

# Real iOS lane with fake Xcode tools (macOS only: the lane needs macOS). The fakes
# replace the simulator lookup, the wrapper, xcodebuild, xcrun, pkill and the
# script tests in a throwaway repo, so no simulator or Gradle heap is touched.
if [ "$is_macos" -eq 1 ]; then
  mkdir -p "$repo/scripts/ios/test"
  cat > "$repo/scripts/ios/simulator-udid.sh" <<'FAKE'
#!/usr/bin/env bash
# Fake lookup: prints a UDID per family; an iPad lookup fails when FAKE_NO_IPAD is set.
family="${1:-iPhone}"
echo "simudid $family" >> "$BUILD_ALL_CALLS"
if [ "$family" = iPad ] && [ -n "${FAKE_NO_IPAD:-}" ]; then
  echo "no available iPad simulator; install an iOS runtime in Xcode" >&2
  exit 1
fi
echo "udid-$family"
FAKE
  cat > "$repo/scripts/ios/with-memory-sample.sh" <<'FAKE'
#!/usr/bin/env bash
# Fake wrapper: logs the command it wraps, then runs it.
echo "wrap $*" >> "$BUILD_ALL_CALLS"
exec "$@"
FAKE
  cat > "$repo/scripts/ios/test/set-version-test.sh" <<'FAKE'
#!/usr/bin/env bash
echo "version-test" >> "$BUILD_ALL_CALLS"
FAKE
  cat > "$repo/scripts/ios/test/with-memory-sample-test.sh" <<'FAKE'
#!/usr/bin/env bash
echo "sampler-test" >> "$BUILD_ALL_CALLS"
FAKE
  cat > "$tmp/bin/xcodebuild" <<'FAKE'
#!/usr/bin/env bash
echo "xcodebuild $*" >> "$BUILD_ALL_CALLS"
FAKE
  cat > "$tmp/bin/xcrun" <<'FAKE'
#!/usr/bin/env bash
echo "xcrun $*" >> "$BUILD_ALL_CALLS"
FAKE
  cat > "$tmp/bin/pkill" <<'FAKE'
#!/usr/bin/env bash
echo "pkill $*" >> "$BUILD_ALL_CALLS"
FAKE
  chmod +x "$repo/scripts/ios/simulator-udid.sh" "$repo/scripts/ios/with-memory-sample.sh" \
    "$repo/scripts/ios/test/"*.sh "$tmp/bin/xcodebuild" "$tmp/bin/xcrun" "$tmp/bin/pkill"

  run ios
  iphone_at="$(grep -n 'xcodebuild test-without-building.*id=udid-iPhone' "$BUILD_ALL_CALLS" | head -n 1 | cut -d: -f1)"
  shut_at="$(grep -n '^xcrun simctl shutdown all' "$BUILD_ALL_CALLS" | head -n 1 | cut -d: -f1)"
  ipad_at="$(grep -n 'xcodebuild test-without-building.*id=udid-iPad.*-only-testing:iosAppUITests/MuvissSmokeUITests/testExportPresentsTheShareSheetWithoutCrashing' "$BUILD_ALL_CALLS" | head -n 1 | cut -d: -f1)"
  if [ "$code" -eq 0 ] && [ -n "$iphone_at" ] && [ -n "$shut_at" ] && [ -n "$ipad_at" ] \
    && [ "$iphone_at" -lt "$shut_at" ] && [ "$shut_at" -lt "$ipad_at" ] \
    && has "$calls" "wrap xcodebuild test-without-building"; then r=0; else r=1; fi
  report "real ios lane: iPhone run, then shutdown, then the iPad export run (wrapped)" $r

  export FAKE_NO_IPAD=1
  run ios
  unset FAKE_NO_IPAD
  if [ "$code" -eq 1 ] && has "$out" "no iPad simulator is available" && ! has "$calls" "build-for-testing" && ! has "$calls" "only-testing"; then r=0; else r=1; fi
  report "a missing iPad simulator fails closed, before any simulator run" $r
fi

if [ "$fail" -eq 0 ]; then echo "all build-all tests passed"; fi
exit $fail
