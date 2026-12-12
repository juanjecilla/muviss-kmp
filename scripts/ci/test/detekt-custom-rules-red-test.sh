#!/usr/bin/env bash
# Proves the :detekt-rules custom rules go red through the shipped config (#490).
# Builds the rules jar from this repo, then runs detekt over throwaway sources
# with config/detekt/detekt.yml itself (so a rule that is wired off there fails
# here). Each rule gets a red case and a control. Needs normal Gradle resolution.
# The stock rules the config relies on (UnusedPrivateMember, FunctionNaming and
# LongParameterList, whose Composable exemptions are config) get the same treatment (#1301).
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
    // Mirrors the root build (build.gradle.kts): the stock defaults are built upon, so a stock rule the
    // config leaves on is active here too (#1301).
    buildUponDefaultConfig = true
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
  mkdir -p "$(dirname "$file")"
  printf '%s\n' "$5" > "$file"
  "$gradlew" -p "$proj" detekt --max-workers=2 >"$tmp/detekt.log" 2>&1; got=$?
  # A red result must name the rule; anything else is a broken fixture (forced to FAIL).
  if [ "$want" -ne 0 ] && [ "$got" -ne 0 ] && ! grep -q "\[$rule\]" "$tmp/detekt.log"; then got=0; fi
  if { [ "$want" -eq 0 ] && [ "$got" -ne 0 ]; } || { [ "$want" -ne 0 ] && [ "$got" -eq 0 ]; }; then
    echo "FAIL $name: exit $got, wanted $want"; grep -E '\.kt:[0-9]+' "$tmp/detekt.log" | head -5; tail -20 "$tmp/detekt.log"; fail=1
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
copy_red='package fixture.commonMain

annotation class Composable

@Composable
private fun Text(text: String) = text

fun screen() = Text("Retry")'
copy_ok='package fixture.commonMain

annotation class Composable

@Composable
private fun Text(text: String) = text
private fun retry(n: Int): String = "Retry $n"

fun screen() = Text(retry(1))'

expect "ForbiddenViewModelScopeLaunch: bare viewModelScope.launch fails" 1 ForbiddenViewModelScopeLaunch fixture/Fixture.kt "$vm_red"
expect "ForbiddenViewModelScopeLaunch: launchReporting passes"           0 ForbiddenViewModelScopeLaunch fixture/Fixture.kt "$vm_ok"
expect "HardcodedUiCopy: a literal in Text() in commonMain fails"        1 HardcodedUiCopy fixture/commonMain/Copy.kt "$copy_red"
expect "HardcodedUiCopy: a resource-backed Text() passes"                0 HardcodedUiCopy fixture/commonMain/Copy.kt "$copy_ok"

# Stock rules the config relies on. Each red case names its rule; each control is the same code made to pass.
unused_red='package fixture

private fun unusedHelper(x: Int) = x + 1

fun go() = 0'
unused_ok='package fixture

private fun usedHelper(x: Int) = x + 1

fun go() = usedHelper(1)'
naming_red='package fixture

fun BadName(x: Int) = x + 1'
naming_ok='package fixture

annotation class Composable

@Composable
fun Screen(x: Int) = x'
params_red='package fixture

fun tooMany(a: Int, b: Int, c: Int, d: Int, e: Int, f: Int, g: Int) = a + b + c + d + e + f + g'
params_ok='package fixture

annotation class Composable

@Composable
fun tooMany(a: Int, b: Int, c: Int, d: Int, e: Int, f: Int, g: Int) = a + b + c + d + e + f + g'

expect "UnusedPrivateMember: an unused private function fails"        1 UnusedPrivateMember fixture/Fixture.kt "$unused_red"
expect "UnusedPrivateMember: a used private function passes"          0 UnusedPrivateMember fixture/Fixture.kt "$unused_ok"
expect "FunctionNaming: a PascalCase non-composable function fails"    1 FunctionNaming fixture/Fixture.kt "$naming_red"
expect "FunctionNaming: a PascalCase @Composable function passes"      0 FunctionNaming fixture/Fixture.kt "$naming_ok"
expect "LongParameterList: seven parameters on a plain function fail"  1 LongParameterList fixture/Fixture.kt "$params_red"
expect "LongParameterList: the same seven on a @Composable pass"       0 LongParameterList fixture/Fixture.kt "$params_ok"
exit $fail
