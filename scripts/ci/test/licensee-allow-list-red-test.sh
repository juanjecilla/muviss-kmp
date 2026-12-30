#!/usr/bin/env bash
# Proves the licensee allow-list goes red (#490). The fixture is a throwaway
# Gradle project written at run time: one dependency from a local Maven
# repository whose POM names a licence the allow-list does not hold (red),
# and ones it does (controls). Both run through the same `licensee` task the
# blocking `licenseeAndroidRelease` uses. The fixture applies the real
# `muviss.licensee` convention (build-logic), not a copy of its list, so a bad
# edit to that list fails a control here (#1299). Needs normal Gradle resolution
# for the licensee plugin, the same as any build of this repo.
set -uo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../../.." && pwd)"
gradlew="$repo/gradlew"
convention="$repo/build-logic/src/main/kotlin/muviss.licensee.gradle.kts"
# Versions the fixture must share with the build come from the catalogue, never a copy here (#1299).
catalog="$repo/gradle/libs.versions.toml"
catalog_version() { # <key>: the value of a [versions] key, or nothing
  sed -n "s/^$1 = \"\([^\"]*\)\"\$/\1/p" "$catalog" | head -1
}
licensee_version="$(catalog_version licensee)"
[ -n "$licensee_version" ] || { echo "FAIL fixture: no licensee version in $catalog"; exit 1; }
[ -f "$convention" ] || { echo "FAIL fixture: no muviss.licensee convention at $convention"; exit 1; }
fail=0
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT

# make_project <dir> <licence name> <licence url>
make_project() {
  local dir="$1" name="$2" url="$3"
  mkdir -p "$dir/repo/fake/lib/1.0" "$dir/project"
  cat > "$dir/repo/fake/lib/1.0/lib-1.0.pom" <<POM
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>fake</groupId>
  <artifactId>lib</artifactId>
  <version>1.0</version>
  <licenses><license><name>$name</name><url>$url</url></license></licenses>
</project>
POM
  cat > "$dir/project/settings.gradle.kts" <<'KTS'
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
rootProject.name = "licensee-fixture"
KTS
  # The plugin comes from the artifact the build itself resolves (build-logic's libs.licensee.gradlePlugin,
  # from Maven Central), not the Plugin Portal marker, which failed to resolve in CI's clean Gradle home
  # (run 47461975079). A resolution failure is never read as a licence result (see expect).
  cat > "$dir/project/build.gradle.kts" <<KTS
buildscript {
    repositories {
        google()
        mavenCentral()
    }
    dependencies {
        classpath("app.cash.licensee:licensee-gradle-plugin:$licensee_version")
    }
}
plugins {
    java
}
repositories {
    maven { url = uri("file://$dir/repo") }
}
dependencies {
    implementation("fake:lib:1.0")
}
KTS
  # The real allow-list: the muviss.licensee convention spliced in verbatim (its imports hoisted, since
  # a Kotlin script takes imports first). apply(from =) does not compile its lambdas against the plugin here.
  { grep '^import ' "$convention"; cat "$dir/project/build.gradle.kts"; grep -v '^import ' "$convention"; } > "$dir/project/build.tmp" \
    && mv "$dir/project/build.tmp" "$dir/project/build.gradle.kts"
}

# expect <name> <want exit> <licence name> <licence url>
expect() {
  local name="$1" want="$2" dir="$tmp/$1"
  make_project "$dir" "$3" "$4"
  "$gradlew" -p "$dir/project" licensee --max-workers=2 -q >"$dir/out.txt" 2>&1; got=$?
  # A red result must be the allow-list speaking; anything else is a broken fixture (forced to FAIL).
  if [ "$want" -ne 0 ] && [ "$got" -ne 0 ] && ! grep -q "is NOT allowed" "$dir/out.txt"; then got=0; fi
  if { [ "$want" -eq 0 ] && [ "$got" -ne 0 ]; } || { [ "$want" -ne 0 ] && [ "$got" -eq 0 ]; }; then
    echo "FAIL $name: exit $got, wanted $want"; tail -20 "$dir/out.txt"; fail=1
  else
    echo "ok   $name (exit $got)"
  fi
}

expect control-apache-licence-passes 0 "Apache License, Version 2.0" "https://www.apache.org/licenses/LICENSE-2.0"
# The MIT control names MIT by its SPDX URL, which the convention's allowUrl does not list (that one is
# opensource.org/license/mit). So it passes only through allow("MIT"): drop that line and this control fails.
expect mit-licence-passes            0 "MIT License" "https://spdx.org/licenses/MIT.html"
expect gpl-licence-fails             1 "GNU General Public License, version 3" "https://www.gnu.org/licenses/gpl-3.0.txt"
exit $fail
