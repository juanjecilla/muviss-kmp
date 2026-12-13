#!/usr/bin/env bash
# Proves Gradle dependency verification can go red (#480): a throwaway project,
# written here from literals, depends on one library its metadata does not list.
# The build must fail with "Dependency verification failed"; writing the metadata
# must then make the same build pass. Needs network (Maven Central) and the repo's
# Gradle wrapper; it does not touch the repo's own gradle/verification-metadata.xml.
set -uo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
# The helpers behind update-verification.sh (#850's --prune, #859's stale-version guard) need no
# Gradle, so they run first. The last one also checks the checked-in metadata has no stale entry.
python3 -I "$root/scripts/gradle/test/strip_generated_checksums_test.py" || exit 1
python3 -I "$root/scripts/gradle/test/check_hand_verified_test.py" || exit 1
python3 -I "$root/scripts/gradle/test/check_pins_kept_test.py" || exit 1
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp/gradle"

cat > "$tmp/settings.gradle.kts" <<'KTS'
rootProject.name = "verification-fixture"
KTS
cat > "$tmp/build.gradle.kts" <<'KTS'
plugins { java }
repositories { mavenCentral() }
dependencies { implementation("org.apache.commons:commons-lang3:3.14.0") }
tasks.register("resolveIt") { doLast { configurations.runtimeClasspath.get().files } }
KTS
cat > "$tmp/gradle/verification-metadata.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<verification-metadata xmlns="https://schema.gradle.org/dependency-verification" version="1.3">
   <configuration>
      <verify-metadata>true</verify-metadata>
      <verify-signatures>false</verify-signatures>
   </configuration>
   <components/>
</verification-metadata>
XML

gradle() { "$root/gradlew" -p "$tmp" --project-cache-dir "$tmp/.gradle" --no-daemon -q "$@"; }

fail=0
if out="$(gradle resolveIt 2>&1)"; then
  echo "FAIL: a dependency with no checksum entry resolved"; fail=1
elif ! grep -q "Dependency verification failed" <<<"$out"; then
  echo "FAIL: the build failed, but not on dependency verification:"; echo "$out" | tail -15; fail=1
else
  echo "ok   an unlisted dependency fails the build"
fi

if gradle --write-verification-metadata sha256 resolveIt >/dev/null 2>&1 && gradle resolveIt >/dev/null 2>&1 \
   && grep -q 'name="commons-lang3"' "$tmp/gradle/verification-metadata.xml"; then
  echo "ok   writing the metadata records the checksum and the build passes"
else
  echo "FAIL: writing the metadata did not make the build pass"; fail=1
fi

# A write run over a wrong pin does not fail: Gradle keeps the pin and adds the download's digest as
# <also-trust>, and the strict run after it passes (#1267 review). check-pins-kept.py must catch it.
before="$tmp/before.xml"
sed -E '/name="commons-lang3-3\.14\.0\.jar"/{n;s/value="[0-9a-f]{64}"/value="'"$(printf '0%.0s' $(seq 64))"'"/;}' \
  "$tmp/gradle/verification-metadata.xml" > "$before"
cp "$before" "$tmp/gradle/verification-metadata.xml"
if ! grep -q "value=\"$(printf '0%.0s' $(seq 64))\"" "$before"; then
  echo "FAIL: could not plant a wrong pin for commons-lang3"; fail=1
elif ! gradle --write-verification-metadata sha256 resolveIt >/dev/null 2>&1 || ! gradle resolveIt >/dev/null 2>&1; then
  echo "FAIL: a write run over a wrong pin failed, or the strict run after it did; the premise changed"; fail=1
elif ! grep -q "<also-trust " "$tmp/gradle/verification-metadata.xml"; then
  echo "FAIL: the write run did not add an also-trust; the premise changed"; fail=1
elif out="$(python3 -I "$root/scripts/gradle/check-pins-kept.py" "$before" "$tmp/gradle/verification-metadata.xml")"; then
  echo "FAIL: check-pins-kept.py accepted a write run that added an also-trust to a wrong pin"; fail=1
elif ! grep -q "commons-lang3:3.14.0 commons-lang3-3.14.0.jar sha256: the pin changed" <<<"$out"; then
  echo "FAIL: check-pins-kept.py failed for another reason:"; echo "$out"; fail=1
else
  echo "ok   a write run over a wrong pin adds an also-trust, the strict run passes, and check-pins-kept.py fails"
fi
exit $fail
