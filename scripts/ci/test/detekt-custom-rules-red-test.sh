#!/usr/bin/env bash
# Proves the :detekt-rules custom rules go red through the shipped config (#490).
# Builds the rules jar from this repo, then runs detekt over throwaway sources
# with config/detekt/detekt.yml itself (so a rule that is wired off there fails
# here). Each rule gets a red case and a control. Needs normal Gradle resolution.
set -uo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
repo="$here/../../.."
gradlew="$repo/gradlew"
# Versions the fixture must share with the build come from the catalogue, never a copy here (#1299).
catalog="$repo/gradle/libs.versions.toml"
catalog_version() { # <key>: the value of a [versions] key, or nothing
  sed -n "s/^$1 = \"\([^\"]*\)\"\$/\1/p" "$catalog" | head -1
}
kotlin_version="$(catalog_version kotlin)"
detekt_version="$(catalog_version detekt)"
detekt_compose_version="$(catalog_version detektCompose)"
[ -n "$kotlin_version" ] && [ -n "$detekt_version" ] && [ -n "$detekt_compose_version" ] || { echo "FAIL fixture: no kotlin or detekt version in $catalog"; exit 1; }
fail=0
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT

"$gradlew" -p "$repo" :detekt-rules:jar --max-workers=2 -q >"$tmp/jar.log" 2>&1 \
  || { echo "FAIL fixture: could not build :detekt-rules:jar"; tail -20 "$tmp/jar.log"; exit 1; }
# Pick by basename: the checkout path may itself contain "sources" (or "build").
jar=""
for f in "$repo"/detekt-rules/build/libs/*.jar; do
  [ -f "$f" ] || continue
  case "$(basename "$f")" in *-sources.jar|*-javadoc.jar) continue ;; esac
  jar="$f"; break
done
[ -n "$jar" ] || { echo "FAIL fixture: no custom-rules jar in detekt-rules/build/libs"; exit 1; }

proj="$tmp/project"
mkdir -p "$proj/src/main/kotlin/commonMain"
cat > "$proj/settings.gradle.kts" <<'KTS'
pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}
rootProject.name = "detekt-fixture"
KTS
cat > "$proj/build.gradle.kts" <<KTS
plugins {
    kotlin("jvm") version "$kotlin_version"
    id("io.gitlab.arturbosch.detekt") version "$detekt_version"
}
repositories { mavenCentral() }
detekt {
    config.setFrom(file("$repo/config/detekt/detekt.yml"))
    buildUponDefaultConfig = false
    source.setFrom(files("src/main/kotlin"))
}
dependencies {
    detektPlugins("io.nlopez.compose.rules:detekt:$detekt_compose_version")
    detektPlugins(files("$jar"))
}
KTS

# expect <name> <want exit> <rule id that must be named on a red run> <file> <source>
expect() {
  local name="$1" want="$2" rule="$3" file="$proj/src/main/kotlin/$4"
  printf '%s\n' "$5" > "$file"
  "$gradlew" -p "$proj" detekt --max-workers=2 >"$tmp/detekt.log" 2>&1; got=$?
  # A red result must name the rule; anything else is a broken fixture (forced to FAIL).
  if [ "$want" -ne 0 ] && [ "$got" -ne 0 ] && ! grep -q "\[$rule\]" "$tmp/detekt.log"; then got=0; fi
  if { [ "$want" -eq 0 ] && [ "$got" -ne 0 ]; } || { [ "$want" -ne 0 ] && [ "$got" -eq 0 ]; }; then
    echo "FAIL $name: exit $got, wanted $want"; tail -20 "$tmp/detekt.log"; fail=1
  else
    echo "ok   $name (exit $got)"
  fi
}

vm_red='package fixture

private val viewModelScope = Any()
private fun Any.launch(block: () -> Unit) = block()

fun go() {
    viewModelScope.launch { }
}'
vm_ok='package fixture

private val viewModelScope = Any()
private fun Any.launchReporting(block: () -> Unit) = block()

fun go() {
    viewModelScope.launchReporting { }
}'
copy_red='package fixture

private fun Text(text: String) = text

fun screen() = Text("Retry")'
copy_ok='package fixture

private fun Text(text: String) = text
private fun retry(): String = "Retry"

fun screen() = Text(retry())'

init_red='package fixture

class FixtureViewModel {
    init {
        println()
    }

    private var job: Any? = null
}'
init_ok='package fixture

class FixtureViewModel {
    private var job: Any? = null

    init {
        println()
    }
}'

expect "ViewModelPropertyAfterInit: a property below init fails"         1 ViewModelPropertyAfterInit Fixture.kt "$init_red"
expect "ViewModelPropertyAfterInit: a property above init passes"        0 ViewModelPropertyAfterInit Fixture.kt "$init_ok"
expect "ForbiddenViewModelScopeLaunch: bare viewModelScope.launch fails" 1 ForbiddenViewModelScopeLaunch Fixture.kt "$vm_red"
expect "ForbiddenViewModelScopeLaunch: launchReporting passes"           0 ForbiddenViewModelScopeLaunch Fixture.kt "$vm_ok"
expect "HardcodedUiCopy: a literal in Text() in commonMain fails"        1 HardcodedUiCopy commonMain/Copy.kt "$copy_red"
expect "HardcodedUiCopy: a resource-backed Text() passes"                0 HardcodedUiCopy commonMain/Copy.kt "$copy_ok"
exit $fail
