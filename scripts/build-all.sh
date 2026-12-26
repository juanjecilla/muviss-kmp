#!/usr/bin/env bash
# Runs the checks CI's lanes run (.github/workflows/ci.yml) as separate
# sequential Gradle invocations, with the daemon stopped around the
# memory-heavy steps (#689). It is not every task `./gradlew build` runs:
# device-framework links, and some packaging and compile tasks, are not covered
# (gaps tracked in #1368). The web-tests job is disabled in CI (if: false), so
# it is not run here either.
#
# Tasks a full `./gradlew build` runs that no lane runs, and why (#1368). Each is
# either covered by a neighbouring task that a lane does run, or costs more than
# the check is worth on every run:
#   - :app:shared device iOS links (*IosArm64*): the same Kotlin as the simulator links
#     the ios lane runs, for a different target; about 450 mostly transitive tasks.
#   - :app:androidApp:packageDebug, the non-minified and benchmark packages, and
#     minifyBenchmarkReleaseWithR8: the android and release lanes assemble and bundle
#     the variants that ship. The benchmark build type is the profile generator's.
#   - :app:androidApp:test: testDebugUnitTest (the jvm-tests lane) is its debug half.
#   - :app:baselineprofile:test: a BaselineProfileRule generator that needs a device
#     or emulator, not a unit test.
#   - Web tests (compile, jsTest, wasmJsTest, *BrowserTest, allTests): switched off with
#     muviss.webTests=false while web is deferred. Production web bundles are the
#     exception: the web lane builds the Wasm distribution (#851).
#   - koverVerify, licensee* for desktop, web and debug Android, and the JVM-source lint
#     tasks: reported or gated by no CI lane either. CI gates licenseeAndroidRelease.
# Why not `./gradlew build`: one invocation holds every task's heap at once.
# On a full build the iOS framework links, the R8 passes, lint analysis and the
# wasm test compile each ran out of memory when run inside it, and each passes
# alone. Splitting the work into invocations keeps the peak at one lane's.
#
#   scripts/build-all.sh [--dry-run] [--desktop-smoke] [LANE...]
#   scripts/build-all.sh --help
#
# Lanes, in order: static jvm-tests android web shared release desktop ios.
# No LANE runs every lane; `ios` is macOS only and is skipped with a notice
# elsewhere. Naming `ios` explicitly on another OS is an error.
#
# --desktop-smoke adds the desktop lane's first-frame launch of the packaged
# app. The launch runs against a throwaway data directory (MUVISS_DATA_DIR, a
# temp dir removed afterwards), so it never opens or migrates your real library
# database (#1398). It stays opt-in because it is a full launch, and on Linux it
# needs xvfb. Its secret store is not hermetic yet: KSafe on the JVM still uses
# the OS keychain (#1398). Without the flag the desktop lane prints a skip line
# and runs its Gradle steps only.
#
# --dry-run passes Gradle's own --dry-run to each Gradle step, which resolves
# every task name and prints the graph without running it, and prints the
# shell steps instead of running them. It stops no daemons.
#
# A failing step stops the run, as `./gradlew build` does without --continue.
# Where CI passes --continue, so does this script.
set -uo pipefail

ALL_LANES="static jvm-tests android web shared release desktop ios"

usage() {
  sed -n '2,/^set -uo/p' "$0" | sed '$d; s/^# \{0,1\}//'
}

# Exact match against one lane name. A substring test let "shared release",
# passed as one argument, through as a lane that does not exist.
is_lane() {
  local known
  for known in $ALL_LANES; do
    [ "$1" = "$known" ] && return 0
  done
  return 1
}

dry_run=0
desktop_smoke=0
lanes=()
for arg in "$@"; do
  case "$arg" in
    -h|--help) usage; exit 0 ;;
    --dry-run) dry_run=1 ;;
    --desktop-smoke) desktop_smoke=1 ;;
    -*) echo "build-all: unknown option '$arg' (see --help)" >&2; exit 2 ;;
    *)
      if is_lane "$arg"; then
        lanes+=("$arg")
      else
        echo "build-all: unknown lane '$arg'; lanes: $ALL_LANES" >&2; exit 2
      fi
      ;;
  esac
done

root="$(cd "$(dirname "$0")/.." && pwd)" || { echo "build-all: cannot resolve the repository root" >&2; exit 1; }
cd "$root" || exit 1

is_macos() { [ "$(uname -s)" = "Darwin" ]; }

explicit_ios=0
for lane in ${lanes[@]+"${lanes[@]}"}; do [ "$lane" = ios ] && explicit_ios=1; done
if [ "${#lanes[@]}" -eq 0 ]; then
  read -r -a lanes <<< "$ALL_LANES"
  if ! is_macos; then
    echo "build-all: skipping the ios lane (macOS only; this is $(uname -s))"
    lanes=(static jvm-tests android web shared release desktop)
  fi
elif [ "$explicit_ios" -eq 1 ] && ! is_macos; then
  echo "build-all: the ios lane needs macOS (Xcode, simulator); this is $(uname -s)" >&2
  exit 2
fi

step=""
stop_daemons() {
  [ "$dry_run" -eq 1 ] && return 0
  ./gradlew --stop >/dev/null 2>&1 || true
}

fail() {
  echo "build-all: FAILED in step '$step' (lane $lane)" >&2
  exit 1
}

# Every exit after argument handling stops the daemon, a failed step included,
# so a red run does not leave a Gradle heap resident. The usage and argument
# errors above exit before this and run nothing.
trap stop_daemons EXIT

# A Gradle step. `heavy` steps get a fresh daemon: it is stopped before and
# after, so one step's heap is not still resident for the next.
gradle_step() { # heavy|light name args...
  local weight="$1" name="$2"; shift 2
  step="$name"
  [ "$weight" = heavy ] && stop_daemons
  echo "==> [$lane] $name"
  local extra=()
  [ "$dry_run" -eq 1 ] && extra=(--dry-run)
  ./gradlew "$@" ${extra[@]+"${extra[@]}"} || fail
  [ "$weight" = heavy ] && stop_daemons
}

# A step that is not Gradle: a script, node, xcodebuild. Printed in dry-run.
shell_step() { # name command...
  local name="$1"; shift
  step="$name"
  echo "==> [$lane] $name"
  if [ "$dry_run" -eq 1 ]; then
    echo "    would run: $*"
    return 0
  fi
  "$@" || fail
}

lane_static() {
  gradle_step light spotlessCheck spotlessCheck --stacktrace
  gradle_step light detekt detekt --stacktrace
  gradle_step light build-logic-tests -p build-logic test --stacktrace
  shell_step "dependency verification" scripts/gradle/test/verification-test.sh
  gradle_step light verifyModuleGraph verifyModuleGraph --stacktrace
  shell_step "web worker tests" node --test core/database/src/webWorker/test/snapshot-write.test.mjs core/database/src/webWorker/test/snapshot-generation.test.mjs
  gradle_step light verifySqlDelightMigration verifySqlDelightMigration --stacktrace
  gradle_step light verifyComposeStringEscapes verifyComposeStringEscapes --stacktrace
}

lane_jvm_tests() {
  gradle_step heavy unit-tests jvmTest :app:androidApp:testDebugUnitTest --continue --stacktrace
  gradle_step heavy coverage :koverXmlReport :koverHtmlReport --stacktrace
}

lane_android() {
  gradle_step heavy assemble-debug :app:androidApp:assembleDebug :app:androidApp:verifyDebugApkComposeResources --stacktrace
  gradle_step heavy android-lint :app:androidApp:lintDebug :app:shared:lintAndroidMain --stacktrace
}

lane_web() {
  gradle_step heavy web-compile-and-bundle compileKotlinJs compileKotlinWasmJs :app:webApp:jsBrowserDevelopmentWebpack :app:webApp:wasmJsBrowserDevelopmentWebpack --stacktrace
  gradle_step light binaryen-setup :app:webApp:kotlinWasmBinaryenSetup --stacktrace
  gradle_step light npm-lockfiles kotlinNpmInstall kotlinStoreYarnLock kotlinWasmNpmInstall kotlinWasmStoreYarnLock --stacktrace
  if [ "$dry_run" -eq 0 ]; then
    step="kotlin-js-store is current"
    # Check git's exit status before reading its output: an empty answer from
    # a failed git (not a checkout, no git) must not pass as a clean store.
    store_status="$(git status --porcelain -- kotlin-js-store/)" || {
      echo "build-all: cannot check kotlin-js-store/ (git status failed); run from the repository checkout" >&2
      fail
    }
    if [ -n "$store_status" ]; then
      printf '%s\n' "$store_status"
      echo "build-all: kotlin-js-store/ is stale. Run ./gradlew kotlinUpgradeYarnLock kotlinWasmUpgradeYarnLock and commit the result." >&2
      fail
    fi
  else
    echo "==> [$lane] kotlin-js-store is current (skipped in dry-run)"
  fi
  # CI's production Wasm job (ci.yml, "Production Wasm distribution").
  gradle_step heavy web-distribution :app:webApp:wasmJsBrowserDistribution --stacktrace
}

lane_shared() {
  gradle_step heavy shared-metadata allMetadataJar --stacktrace
}

lane_release() {
  gradle_step heavy release-build :app:androidApp:assembleRelease :app:androidApp:licenseeAndroidRelease :app:androidApp:verifyOssLicenses :app:androidApp:bundleRelease :app:androidApp:verifyReleaseBundleComposeResources :app:androidApp:verifyReleaseExceptionClasses --stacktrace
  shell_step "R8 mapping and missing rules" scripts/ci/check-r8-output.sh
}

lane_desktop() {
  gradle_step heavy desktop-compile :app:desktopApp:compileKotlin --stacktrace
  gradle_step heavy desktop-tests :app:desktopApp:test --stacktrace
  gradle_step heavy desktop-package :app:desktopApp:packageDistributionForCurrentOS --stacktrace
  gradle_step light desktop-jlink :app:desktopApp:verifyJlinkModules --stacktrace
  step="desktop smoke launch"
  if [ "$desktop_smoke" -eq 0 ]; then
    echo "==> [$lane] desktop smoke launch skipped (pass --desktop-smoke to run it against a temp data directory; #1398)"
    return 0
  fi
  echo "==> [$lane] $step"
  if [ "$dry_run" -eq 1 ]; then
    echo "    would run: MUVISS_DATA_DIR=<temp dir> MUVISS_EXIT_AFTER_FIRST_FRAME=1 ./gradlew :app:desktopApp:runDistributable (and grep 'first frame composed')"
    return 0
  fi
  stop_daemons
  local log data_dir status opened=0
  log="$(mktemp "${TMPDIR:-/tmp}/muviss-desktop-smoke.XXXXXX")" || { echo "build-all: cannot create the smoke log" >&2; fail; }
  # The launch's database goes to a scratch directory, not the developer's per-user app-data one (#1398).
  data_dir="$(mktemp -d "${TMPDIR:-/tmp}/muviss-smoke-data.XXXXXX")" || { echo "build-all: cannot create the smoke data directory" >&2; fail; }
  # Linux CI runs this under xvfb; macOS has a display of its own.
  local runner=()
  is_macos || runner=(xvfb-run -a)
  MUVISS_DATA_DIR="$data_dir" MUVISS_EXIT_AFTER_FIRST_FRAME=1 ${runner[@]+"${runner[@]}"} ./gradlew :app:desktopApp:runDistributable --stacktrace 2>&1 | tee "$log"
  status=${PIPESTATUS[0]}
  [ -f "$data_dir/muviss.db" ] && opened=1
  rm -rf "$data_dir"
  if [ "$status" -ne 0 ] || ! grep -q "first frame composed" "$log"; then
    echo "build-all: desktop smoke launch did not reach a first frame (log: $log)" >&2
    fail
  fi
  # A first frame means a database was opened. Not here means the override was ignored and it was the real one.
  if [ "$opened" -eq 0 ]; then
    echo "build-all: the desktop smoke launch did not open its database in MUVISS_DATA_DIR (log: $log)" >&2
    fail
  fi
  rm -f "$log"
  stop_daemons
}

lane_ios() {
  local mem=(scripts/ios/with-memory-sample.sh ./gradlew)
  local heap=(-Dorg.gradle.jvmargs="-Xmx5g -Dfile.encoding=UTF-8" --max-workers=2)
  shell_step "iOS framework link (debug, simulator)" "${mem[@]}" :app:shared:linkDebugFrameworkIosSimulatorArm64 --stacktrace
  stop_daemons
  gradle_step heavy ios-tests iosSimulatorArm64Test "${heap[@]}" --continue --stacktrace
  shell_step "iOS framework link (release, simulator)" "${mem[@]}" :app:shared:linkReleaseFrameworkIosSimulatorArm64 "${heap[@]}" --stacktrace
  stop_daemons
  shell_step "Xcode build" xcodebuild -project app/iosApp/iosApp.xcodeproj -scheme iosApp -configuration Debug -sdk iphonesimulator CODE_SIGNING_ALLOWED=NO build
  shell_step "iOS version script tests" scripts/ios/test/set-version-test.sh
  shell_step "iOS memory sampler tests" scripts/ios/test/with-memory-sample-test.sh
  step="iOS UI smoke tests"
  echo "==> [$lane] $step"
  # CI's order (ci.yml, "Run the iOS UI smoke tests"). `xcodebuild test` would
  # run the Kotlin build phase, which starts Gradle again, right before the
  # simulator launches, so the build and the run are split. The daemons stop
  # between them, and test-without-building runs no build phase.
  local export_test="iosAppUITests/MuvissSmokeUITests/testExportPresentsTheShareSheetWithoutCrashing"
  if [ "$dry_run" -eq 1 ]; then
    echo "    would run: xcodebuild build-for-testing -project app/iosApp/iosApp.xcodeproj -scheme iosApp -destination <iphone-udid> CODE_SIGNING_ALLOWED=NO"
    echo "    would stop the Gradle and Kotlin daemons (./gradlew --stop; pkill -f KotlinCompileDaemon)"
    echo "    would run: scripts/ios/with-memory-sample.sh xcodebuild test-without-building -project app/iosApp/iosApp.xcodeproj -scheme iosApp -destination <iphone-udid> CODE_SIGNING_ALLOWED=NO"
    echo "    would shut the iPhone simulator down (xcrun simctl shutdown all)"
    echo "    would run: scripts/ios/with-memory-sample.sh xcodebuild test-without-building -project app/iosApp/iosApp.xcodeproj -scheme iosApp -destination <ipad-udid> -only-testing:$export_test CODE_SIGNING_ALLOWED=NO"
    return 0
  fi
  local udid ipad_udid
  udid="$(scripts/ios/simulator-udid.sh)" || fail
  [ -n "$udid" ] || { echo "build-all: no simulator UDID was returned" >&2; fail; }
  # Resolve the iPad before the long iPhone run, so a machine without an iPad
  # simulator fails now rather than after the iPhone tests.
  ipad_udid="$(scripts/ios/simulator-udid.sh iPad)" || {
    echo "build-all: no iPad simulator is available (install an iPad simulator runtime in Xcode); the iPad export smoke cannot run" >&2
    fail
  }
  [ -n "$ipad_udid" ] || { echo "build-all: no iPad simulator UDID was returned" >&2; fail; }
  step="iOS UI smoke build (build-for-testing)"
  xcodebuild build-for-testing -project app/iosApp/iosApp.xcodeproj -scheme iosApp \
    -destination "platform=iOS Simulator,id=$udid" CODE_SIGNING_ALLOWED=NO || fail
  # The Kotlin daemon is also stopped: it is a separate process, and CI kills it
  # too. On a developer's Mac that includes an IDE's Kotlin daemon, which the IDE
  # starts again.
  stop_daemons
  pkill -f KotlinCompileDaemon || true
  step="iOS UI smoke tests (test-without-building)"
  scripts/ios/with-memory-sample.sh xcodebuild test-without-building \
    -project app/iosApp/iosApp.xcodeproj -scheme iosApp \
    -destination "platform=iOS Simulator,id=$udid" CODE_SIGNING_ALLOWED=NO || fail
  # CI's iPad run (ci.yml, "Run the export smoke test on an iPad simulator", #521).
  # The iPad popover path is the one the iPhone run never reaches. It runs only
  # this one test and reuses the products built above, so no build phase runs.
  # The iPhone simulator goes down first: two booted at once roughly double what
  # the simulator needs from RAM (#784).
  step="iOS iPad export smoke (test-without-building)"
  xcrun simctl shutdown all || true
  scripts/ios/with-memory-sample.sh xcodebuild test-without-building \
    -project app/iosApp/iosApp.xcodeproj -scheme iosApp \
    -destination "platform=iOS Simulator,id=$ipad_udid" \
    -only-testing:"$export_test" CODE_SIGNING_ALLOWED=NO || fail
}

echo "build-all: lanes: ${lanes[*]}$([ "$dry_run" -eq 1 ] && echo ' (dry run)')"
for lane in "${lanes[@]}"; do
  lane_fn="lane_${lane//-/_}"
  stop_daemons
  "$lane_fn"
done
stop_daemons
echo "build-all: done (${lanes[*]})"
