#!/usr/bin/env bash
# Runs what a full `./gradlew build` covers, as separate sequential Gradle
# invocations that mirror CI's lanes (.github/workflows/ci.yml), with the
# daemon stopped around the memory-heavy steps (#689).
#
# Why not `./gradlew build`: one invocation holds every task's heap at once.
# On a full build the iOS framework links, the R8 passes, lint analysis and the
# wasm test compile each ran out of memory when run inside it, and each passes
# alone. Splitting the work into invocations keeps the peak at one lane's.
#
#   scripts/build-all.sh [--dry-run] [LANE...]
#   scripts/build-all.sh --help
#
# Lanes, in order: static jvm-tests android web shared release desktop ios.
# No LANE runs every lane; `ios` is macOS only and is skipped with a notice
# elsewhere. Naming `ios` explicitly on another OS is an error.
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

dry_run=0
lanes=()
for arg in "$@"; do
  case "$arg" in
    -h|--help) usage; exit 0 ;;
    --dry-run) dry_run=1 ;;
    -*) echo "build-all: unknown option '$arg' (see --help)" >&2; exit 2 ;;
    *)
      case " $ALL_LANES " in
        *" $arg "*) lanes+=("$arg") ;;
        *) echo "build-all: unknown lane '$arg'; lanes: $ALL_LANES" >&2; exit 2 ;;
      esac
      ;;
  esac
done

root="$(cd "$(dirname "$0")/.." && pwd)"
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
    if [ -n "$(git status --porcelain -- kotlin-js-store/)" ]; then
      git status --short -- kotlin-js-store/
      echo "build-all: kotlin-js-store/ is stale. Run ./gradlew kotlinUpgradeYarnLock kotlinWasmUpgradeYarnLock and commit the result." >&2
      fail
    fi
  else
    echo "==> [$lane] kotlin-js-store is current (skipped in dry-run)"
  fi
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
  echo "==> [$lane] $step"
  if [ "$dry_run" -eq 1 ]; then
    echo "    would run: MUVISS_EXIT_AFTER_FIRST_FRAME=1 ./gradlew :app:desktopApp:runDistributable (and grep 'first frame composed')"
    return 0
  fi
  stop_daemons
  local log status
  log="$(mktemp "${TMPDIR:-/tmp}/muviss-desktop-smoke.XXXXXX")"
  # Linux CI runs this under xvfb; macOS has a display of its own.
  local runner=()
  is_macos || runner=(xvfb-run -a)
  MUVISS_EXIT_AFTER_FIRST_FRAME=1 ${runner[@]+"${runner[@]}"} ./gradlew :app:desktopApp:runDistributable --stacktrace 2>&1 | tee "$log"
  status=${PIPESTATUS[0]}
  if [ "$status" -ne 0 ] || ! grep -q "first frame composed" "$log"; then
    echo "build-all: desktop smoke launch did not reach a first frame (log: $log)" >&2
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
  if [ "$dry_run" -eq 1 ]; then
    echo "    would run: xcodebuild test -project app/iosApp/iosApp.xcodeproj -scheme iosApp -destination <simulator-udid> CODE_SIGNING_ALLOWED=NO"
    return 0
  fi
  local udid
  udid="$(scripts/ios/simulator-udid.sh)" || fail
  xcodebuild test -project app/iosApp/iosApp.xcodeproj -scheme iosApp \
    -destination "platform=iOS Simulator,id=$udid" CODE_SIGNING_ALLOWED=NO || fail
}

echo "build-all: lanes: ${lanes[*]}$([ "$dry_run" -eq 1 ] && echo ' (dry run)')"
for lane in "${lanes[@]}"; do
  lane_fn="lane_${lane//-/_}"
  stop_daemons
  "$lane_fn"
done
stop_daemons
echo "build-all: done (${lanes[*]})"
