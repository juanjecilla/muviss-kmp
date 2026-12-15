#!/usr/bin/env bash
# Proves SQLDelight's verifyMigrations goes red (#490). A throwaway project is
# written at run time with the same plugin and dialect the app uses: a schema
# is frozen as 1.db, then the .sq changes shape with no 1.sqm (red), and with
# the matching migration (control). Needs normal Gradle resolution, as any
# build of this repo does.
set -uo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../../.." && pwd)"
gradlew="$repo/gradlew"
# Versions the fixture must share with the build come from the catalogue, never a copy here (#1299).
catalog="$repo/gradle/libs.versions.toml"
catalog_version() { # <key>: the value of a [versions] key, or nothing
  sed -n "s/^$1 = \"\([^\"]*\)\"\$/\1/p" "$catalog" | head -1
}
kotlin_version="$(catalog_version kotlin)"
sqldelight_version="$(catalog_version sqldelight)"
if [ -z "$kotlin_version" ] || [ -z "$sqldelight_version" ]; then
  echo "FAIL fixture: no kotlin or sqldelight version in $catalog"
  exit 1
fi
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
proj="$tmp/project"
mkdir -p "$proj/src/main/sqldelight/x/databases"
cat > "$proj/settings.gradle.kts" <<'KTS'
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
rootProject.name = "migrations-fixture"
KTS
cat > "$proj/build.gradle.kts" <<KTS
plugins {
    kotlin("jvm") version "$kotlin_version"
    id("app.cash.sqldelight") version "$sqldelight_version"
}
repositories {
    google()
    mavenCentral()
}
sqldelight {
    databases {
        create("Db") {
            packageName.set("x")
            // No dialect(...): the app (core/database/build.gradle.kts) leaves
            // it unset too, so both get the plugin's default SQLite dialect.
            verifyMigrations.set(true)
            schemaOutputDirectory.set(file("src/main/sqldelight/x/databases"))
        }
    }
}
KTS
v1() { printf 'CREATE TABLE Foo (\n    id TEXT NOT NULL PRIMARY KEY\n);\n' > "$proj/src/main/sqldelight/x/Foo.sq"; }
v2() { printf 'CREATE TABLE Foo (\n    id TEXT NOT NULL PRIMARY KEY,\n    note TEXT\n);\n' > "$proj/src/main/sqldelight/x/Foo.sq"; }
fail=0

v1
"$gradlew" -p "$proj" generateMainDbSchema --max-workers=2 -q >"$tmp/gen.log" 2>&1 \
  || { echo "FAIL fixture: could not generate 1.db"; tail -20 "$tmp/gen.log"; exit 1; }

# verify <name> <want exit>
# A red result must be the migration check speaking (SQLDelight's diagnostic),
# not any Gradle failure, or a transient daemon error would count as proof.
verify() {
  "$gradlew" -p "$proj" verifyMainDbMigration --max-workers=2 -q >"$tmp/verify.log" 2>&1; got=$?
  if [ "$2" -ne 0 ] && [ "$got" -ne 0 ] && ! grep -q "fresh database looks different from migration database" "$tmp/verify.log"; then
    echo "FAIL $1: exit $got without the verifyMigrations diagnostic"; tail -20 "$tmp/verify.log"; fail=1
  elif { [ "$2" -eq 0 ] && [ "$got" -ne 0 ]; } || { [ "$2" -ne 0 ] && [ "$got" -eq 0 ]; }; then
    echo "FAIL $1: exit $got, wanted $2"; tail -20 "$tmp/verify.log"; fail=1
  else
    echo "ok   $1 (exit $got)"
  fi
}

verify "unchanged schema passes" 0
v2
verify "schema change without a .sqm fails" 1
echo "ALTER TABLE Foo ADD COLUMN note TEXT;" > "$proj/src/main/sqldelight/x/1.sqm"
verify "schema change with its .sqm passes" 0
exit $fail
