#!/usr/bin/env bash
# Regenerates gradle/verification-metadata.xml (#480) by running every lane CI
# runs, plus resolving every configuration, with checksum writing on. Gradle adds
# what it sees and keeps what it already trusted, so a version bump adds the new
# artifacts' sha256 and leaves the old entries (prune with --prune below).
#
# Run it once per OS CI builds on (macOS, Linux, Windows): some artifacts are chosen by
# the host (aapt2, Skiko's native runtime, the Kotlin/Native toolchain), so each OS adds
# its own and Gradle keeps what the others wrote. The iOS lanes run on macOS only.
# gradle-verification.yml does all three in turn.
#
#   scripts/gradle/update-verification.sh          add what a bump needs
#   scripts/gradle/update-verification.sh --prune  also drop the checksums Gradle wrote that
#                                                   no lane resolves any more, and the
#                                                   hand-verified ones for unpinned versions
set -euo pipefail
cd "$(dirname "$0")/../.."

# --prune drops the checksums Gradle wrote and keeps the hand-verified ones (cross-host
# archives such as Linux aarch64's, which no leg resolves, #850). Deleting the
# whole file dropped those too. Each host's lanes then write their own again. It also drops
# the hand-verified ones for a version the pins do not list (#859), so a bump retires them.
if [ "${1:-}" = "--prune" ]; then
  python3 -I scripts/gradle/check-hand-verified.py --prune gradle/verification-metadata.xml gradle/libs.versions.toml
  python3 -I scripts/gradle/strip-generated-checksums.py gradle/verification-metadata.xml
fi

# UPDATE_VERIFICATION_LANES=all (the default) runs every lane below. =wasm runs only the Wasm
# production lane's Binaryen and Node downloads and its npm lock, which is all the Intel macOS
# leg of gradle-verification.yml needs to write or verify the x86_64 entries (#1157). The Intel
# runner has about 14 GB, so it gets the same two-worker budget as Linux, whatever the OS.
lanes="${UPDATE_VERIFICATION_LANES:-all}"
case "$lanes" in
  all | wasm) ;;
  *) echo "::error::UPDATE_VERIFICATION_LANES must be all or wasm, not '$lanes'"; exit 2 ;;
esac

case "$(uname -s)" in
  # iosArm64 too: Xcode's build resolves the device klibs and their resource zips (#497).
  Darwin)
    ios_tasks=(iosSimulatorArm64Test linkReleaseFrameworkIosSimulatorArm64
      compileKotlinIosArm64 iosArm64ResolveResourcesFromDependencies linkDebugFrameworkIosArm64)
    host_args=(-Dorg.gradle.jvmargs="-Xmx8g -Dfile.encoding=UTF-8") ;;
  *)
    ios_tasks=()
    # The Linux leg died in every attempt (#1211): the runner lost communication with the server
    # ("starves it for CPU/Memory", run 47223991426; exit 143 in run 47169691061). This one Gradle
    # invocation runs every lane in one daemon, so 8 GiB of Gradle heap sat on top of the 6 GiB
    # Kotlin daemon from gradle.properties, with the default four workers all in lint and test
    # JVMs on a ~16 GB runner. Linux keeps gradle.properties' 4 GiB heap and two workers, the
    # budget ci.yml's Linux jobs run under. Darwin keeps the 8 GiB heap, which its leg passes with.
    host_args=(--max-workers=2) ;;
esac
if [ "$lanes" = wasm ]; then
  host_args=(--max-workers=2)
fi

# The Wasm production lane is its Binaryen optimize task, not wasmJsBrowserDistribution: the
# distribution runs wasmJsProductionExecutableCompileSync, which writes the packages directory
# that wasmJsBrowserDevelopmentWebpack reads, and Gradle 9.9 rejects the two in one build as an
# implicit dependency (#873). The optimize task still downloads Binaryen (the checksum #836 added).
#
# A lane can fail on a host for reasons that have nothing to do with dependencies (golden images and
# font rendering differ on Windows, say). The checksums of what that lane resolved are written
# regardless, and CI is what judges the tests. So a failed *test* task only warns. Any other failed
# task (a compile error, a Gradle validation error, packaging) is a real build break: it is named
# in an ::error:: annotation and fails the leg once the checksums are written (#880).
classify_failures() { # <log> -> prints "test <task>" or "build <task>" per failed task
  awk '{ sub(/^\033\[[0-9;]*m/, ""); if ($1 == ">" && $2 == "Task" && $NF == "FAILED") print $3 }' "$1" | sort -u |
    while read -r task; do
      case "${task##*:}" in
        jvmTest | test | testDebugUnitTest | *Test) echo "test $task" ;;
        *) echo "build $task" ;;
      esac
    done
}

# A named test failure explains a nonzero exit only when Gradle's "What went wrong" causes are all
# failed test tasks (exit 0 then). A lost daemon, a configuration error or any other cause is not
# explained by a test failure next to it, so it must still fail the leg (#880 review).
explained_by_tests() { # <log> -> exit 0 when there is at least one such cause and no other
  awk '
    /What went wrong:/ { want = 1; next }
    want && NF { want = 0
      if ($0 ~ /^Execution failed for task .:[^ ]*[Tt]est.\.$/) tests++; else other++ }
    END { exit !(tests > 0 && other == 0) }' "$1"
}

log="${UPDATE_VERIFICATION_CLASSIFY_ONLY:-$(mktemp)}"
# Classify-only runs (the release-scripts tests) take the exit status from here instead of Gradle.
status="${UPDATE_VERIFICATION_CLASSIFY_STATUS:-0}"
run_gradle() {
  set +e
  local -a init=() tasks=()
  # Both Yarn lock upgrades come first in each list. A store check on a stale lock fails the run
  # (#1180), and the store checks are not only the ones named here: each webpack task depends on its
  # store task (Kotlin 2.4's postInstallTasks), so a webpack task named before the upgrades pulls its
  # store check ahead of them. Gradle runs requested tasks in the given order, each after its own
  # dependencies, so upgrades named first run before any store check (`./gradlew -m` shows the order;
  # #1267 review).
  if [ "$lanes" = wasm ]; then
    # The Intel leg writes the JS lock too, so the JS lock must be current on that leg as well.
    tasks=(kotlinUpgradeYarnLock kotlinWasmUpgradeYarnLock kotlinNpmInstall kotlinWasmNpmInstall
      kotlinStoreYarnLock kotlinWasmStoreYarnLock
      kotlinWasmNodeJsSetup kotlinWasmBinaryenSetup :app:webApp:compileProductionExecutableKotlinWasmJsOptimize)
  else
    init=(--init-script scripts/gradle/resolve-all.init.gradle.kts)
    tasks=(kotlinUpgradeYarnLock kotlinWasmUpgradeYarnLock
      resolveAllDependencies
      spotlessCheck detekt
      jvmTest :app:androidApp:testDebugUnitTest :app:desktopApp:test
      compileKotlinJs compileKotlinWasmJs allMetadataJar
      :app:webApp:jsBrowserDevelopmentWebpack :app:webApp:wasmJsBrowserDevelopmentWebpack
      :app:webApp:compileProductionExecutableKotlinWasmJsOptimize
      "${ios_tasks[@]}"
      :app:androidApp:assembleDebug :app:androidApp:lintDebug
      :app:androidApp:assembleRelease :app:androidApp:bundleRelease
      :app:androidApp:licenseeAndroidRelease :app:androidApp:verifyOssLicenses :app:androidApp:verifyReleaseExceptionClasses
      :app:desktopApp:packageDistributionForCurrentOS :app:desktopApp:verifyJlinkModules
      verifySqlDelightMigration koverHtmlReport
      kotlinNpmInstall kotlinWasmNpmInstall kotlinStoreYarnLock kotlinWasmStoreYarnLock)
  fi
  # ${init[@]+...} and ${ios_tasks[@]+...} keep an empty array from tripping `set -u` on older bash.
  "${UPDATE_VERIFICATION_GRADLEW:-./gradlew}" ${init[@]+"${init[@]}"} \
    --write-verification-metadata sha256 \
    "${host_args[@]}" \
    --no-configuration-cache --continue --console=plain \
    "${tasks[@]}" 2>&1 | tee "$log"
  status=${PIPESTATUS[0]}
  set -e
}

# Write mode does not fail on a download that differs from the entry already in the file: it keeps
# the entry and adds the download's digest under it as <also-trust> (checked with a throwaway
# project, #1157; scripts/gradle/test/verification-test.sh repeats it). A strict run after that
# accepts either digest, so before trusting one, every existing pin must still trust exactly what it
# did before the write run (#1267 review). New entries are what the write run is for.
check_pins_kept() {
  if ! python3 -I scripts/gradle/check-pins-kept.py "$before_write" gradle/verification-metadata.xml; then
    echo "::error::the write run changed what an existing checksum trusts (an also-trust or a replaced value): a download does not match its pin; see the lines above"
    failed_build=1
    return 1
  fi
}

# The Wasm lane's downloads are verified again in a run without the write flag, which fails on any
# mismatch. With the pins checked first, that run is what proves the hand-verified macOS x86_64
# archives on the Intel leg.
verify_wasm_downloads() {
  echo "::group::strict verification of the Wasm lane's downloads"
  set +e
  "${UPDATE_VERIFICATION_GRADLEW:-./gradlew}" "${host_args[@]}" --no-configuration-cache --console=plain \
    kotlinNpmInstall kotlinWasmNpmInstall kotlinWasmNodeJsSetup kotlinWasmBinaryenSetup
  local verify_status=$?
  set -e
  echo "::endgroup::"
  if [ "$verify_status" -ne 0 ]; then
    echo "::error::strict verification of the Wasm lane's downloads failed (a checksum mismatch or a download error); see the log"
    failed_build=1
  fi
}

if [ -z "${UPDATE_VERIFICATION_CLASSIFY_ONLY:-}" ]; then
  # What the file trusted before this run wrote to it (after --prune, which removes on purpose).
  # A repository path, like every other path handed to python3 here: on the Windows leg python3 is
  # a native program, and a POSIX /tmp path from mktemp would rely on MSYS rewriting it.
  mkdir -p build
  before_write=build/verification-metadata.before.xml
  cp gradle/verification-metadata.xml "$before_write"
  run_gradle
  # A repository that answers 429 is disabled for the rest of the build, so whatever resolves next
  # fails (checkRuntime in run 47300851544, #1211). One more run after a pause; the second decides.
  if [ "$status" -ne 0 ] && grep -q "Received status code 429 from server" "$log"; then
    delay="${UPDATE_VERIFICATION_RETRY_DELAY:-300}"
    echo "::warning::a repository answered 429 Too Many Requests; running Gradle once more in ${delay}s"
    sleep "$delay"
    run_gradle
  fi
  # A changed pin makes the strict run meaningless, so it is skipped and the leg fails.
  if check_pins_kept && [ "$lanes" = wasm ]; then
    verify_wasm_downloads
  fi
  rm -f "$before_write"
fi

failures="$(classify_failures "$log")"
build_failed="$(grep '^build ' <<<"$failures" | cut -d' ' -f2- | paste -sd, - || true)"
test_failed="$(grep '^test ' <<<"$failures" | cut -d' ' -f2- | paste -sd, - || true)"
[ -z "$test_failed" ] || echo "::warning::test tasks failed on this host (checksums still written): $test_failed"
if [ -n "$build_failed" ]; then
  echo "::error::build tasks failed on this host: $build_failed"
  [ -z "${UPDATE_VERIFICATION_CLASSIFY_ONLY:-}" ] || exit 1
  failed_build=1
elif [ "$status" -ne 0 ]; then
  if [ -n "$test_failed" ] && explained_by_tests "$log"; then
    : # the test failures above are the whole cause; the warning already names them
  else
    echo "::error::gradle exited $status and no failed task explains it (a configuration, validation or infrastructure error, e.g. a lost daemon); see the log"
    failed_build=1
  fi
fi

# Binaryen's Wasm optimizer archive is resolved per host. The Intel macOS leg (lanes=wasm) is the
# CI host that resolves the macOS x86_64 one (#1157); say so when a --prune left any of them out.
# The versions come from the pins, not a literal, so a Binaryen bump warns about its archives (#1401). The
# aarch64-linux one is hand-verified (no leg writes it), so a --prune that drops it is named here too.
binaryen_versions="$(python3 -I scripts/gradle/check-hand-verified.py --versions com.github.webassembly:binaryen)" || exit 1
for version in $binaryen_versions; do
  for binaryen in binaryen-$version-arm64-macos binaryen-$version-x86_64-linux binaryen-$version-x86_64-macos \
    binaryen-$version-x86_64-windows binaryen-$version-aarch64-linux; do
    grep -q "<artifact name=\"$binaryen.tar.gz\">" gradle/verification-metadata.xml ||
      echo "::warning::no checksum for $binaryen.tar.gz; see docs/RELEASING.md (Dependency verification) for restoring it"
  done
done

echo "gradle/verification-metadata.xml updated: $(grep -c '<component ' gradle/verification-metadata.xml) components"

# A hand-verified checksum for a version the pins do not list, or a pins file for another Kotlin
# version, fails here (#859); --prune removes the former.
python3 -I scripts/gradle/check-hand-verified.py gradle/verification-metadata.xml gradle/libs.versions.toml
[ -z "${failed_build:-}" ] || exit 1
