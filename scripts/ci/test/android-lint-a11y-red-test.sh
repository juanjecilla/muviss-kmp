#!/usr/bin/env bash
# Proves Android Lint with ContentDescription = error goes red (#490). A
# throwaway Android project is written at run time: an ImageView with no label
# (red), then the same layout labelled (control). Uses the Android SDK the repo
# builds with (ANDROID_HOME, or sdk.dir in local.properties) and the same AGP
# version as the app. The lint block is the app's own (#1299), spliced in from
# app/androidApp/build.gradle.kts with the app's lint-baseline.xml beside it, so
# a weakened lint setting or baseline changes what this fixture sees. Slow
# (about a minute per run).
set -uo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../../.." && pwd)"
gradlew="$repo/gradlew"
app_build="$repo/app/androidApp/build.gradle.kts"
baseline="$repo/app/androidApp/lint-baseline.xml"
# Versions the fixture must share with the build come from the catalogue, never a copy here (#1299).
catalog="$repo/gradle/libs.versions.toml"
catalog_version() { # <key>: the value of a [versions] key, or nothing
  sed -n "s/^$1 = \"\([^\"]*\)\"\$/\1/p" "$catalog" | head -1
}
agp_version="$(catalog_version agp)"
[ -n "$agp_version" ] || { echo "FAIL fixture: no agp version in $catalog"; exit 1; }
[ -f "$baseline" ] || { echo "FAIL fixture: no lint baseline at $baseline"; exit 1; }
# The app's `error += setOf(...)` names, quoted and comma-joined for the Kotlin below.
lint_errors="$(sed -n '/^        error +=/,/^            )/p' "$app_build" | grep -o '"[A-Za-z]*"' | paste -sd, -)"
case ",$lint_errors," in *',"ContentDescription",'*) ;; *) echo "FAIL fixture: no ContentDescription in the app's lint error set"; exit 1 ;; esac
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
[ -n "$sdk" ] || sdk="$(sed -n 's/^sdk\.dir=//p' "$repo/local.properties" 2>/dev/null)"
[ -n "$sdk" ] || { echo "FAIL: no Android SDK (set ANDROID_HOME or sdk.dir in local.properties)"; exit 1; }
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
proj="$tmp/project"
mkdir -p "$proj/src/main/res/layout"
cat > "$proj/settings.gradle.kts" <<'KTS'
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "lint-fixture"
KTS
# The app's whole `lint { }` block goes in verbatim (abortOnError, warningsAsErrors, checkDependencies, the
# error set, the reports), and its baseline sits beside the fixture so `baseline = file("lint-baseline.xml")`
# resolves to the same file the app loads. Only the module shell (namespace, SDK, minSdk) is the fixture's own.
cp "$baseline" "$proj/lint-baseline.xml"
lint_block="$(sed -n '/^    lint {$/,/^    }$/p' "$app_build")"
[ -n "$lint_block" ] || { echo "FAIL fixture: no lint block in $app_build"; exit 1; }
cat > "$proj/build.gradle.kts" <<KTS
plugins {
    id("com.android.application") version "$agp_version"
}
android {
    namespace = "fixture.lint"
    compileSdk = 37
    defaultConfig { applicationId = "fixture.lint"; minSdk = 26 }
$lint_block
}
KTS
printf '<manifest xmlns:android="http://schemas.android.com/apk/res/android" />\n' > "$proj/src/main/AndroidManifest.xml"
echo "sdk.dir=$sdk" > "$proj/local.properties"
echo "android.useAndroidX=true" > "$proj/gradle.properties"

# layout <extra attribute or empty>
layout() {
  cat > "$proj/src/main/res/layout/activity_main.xml" <<XML
<?xml version="1.0" encoding="utf-8"?>
<LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
    android:layout_width="match_parent"
    android:layout_height="match_parent"
    android:orientation="vertical">
    <ImageView
        android:layout_width="48dp"
        android:layout_height="48dp"
        $1
        android:src="@android:drawable/ic_menu_info_details" />
</LinearLayout>
XML
}
fail=0

# expect <name> <want exit> <layout attribute>
expect() {
  layout "$3"
  "$gradlew" -p "$proj" lintDebug --max-workers=2 -q >"$tmp/lint.log" 2>&1; got=$?
  # A red result must be the ContentDescription rule speaking; otherwise the fixture is broken.
  if [ "$2" -ne 0 ] && [ "$got" -ne 0 ] && ! grep -q "ContentDescription" "$tmp/lint.log"; then got=0; fi
  if { [ "$2" -eq 0 ] && [ "$got" -ne 0 ]; } || { [ "$2" -ne 0 ] && [ "$got" -eq 0 ]; }; then
    echo "FAIL $1: exit $got, wanted $2"; tail -20 "$tmp/lint.log"; fail=1
  else
    echo "ok   $1 (exit $got)"
  fi
}

expect "an unlabelled ImageView fails lint" 1 ""
expect "a labelled ImageView passes lint"    0 'android:contentDescription="Info"'

# The baseline is read, not just present (#1307). The app's baseline does not list this finding, so the red case
# above proves nothing about it. Remove the baseline and lint writes one that lists the finding; with that baseline
# the same unlabelled ImageView must pass. A baseline that is ignored fails the last case, and one that masks every
# issue would have passed the red case.
rm -f "$proj/lint-baseline.xml"
layout ""
"$gradlew" -p "$proj" lintDebug --max-workers=2 -q >"$tmp/lint-write.log" 2>&1
if [ -f "$proj/lint-baseline.xml" ] && grep -q 'id="ContentDescription"' "$proj/lint-baseline.xml"; then
  echo "ok   lint wrote a baseline that lists the unlabelled ImageView"
  expect "an unlabelled ImageView passes when a baseline lists it" 0 ""
else
  echo "FAIL fixture: lint did not write a baseline listing the ContentDescription finding"
  tail -20 "$tmp/lint-write.log"; fail=1
fi
exit $fail
