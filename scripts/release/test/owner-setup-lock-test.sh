#!/usr/bin/env bash
# owner-setup.sh's two changes that the release-scripts suite does not carry (#1649, #1654): the label match is
# case-insensitive, and one wizard run at a time holds the lock in this clone's git directory. The script runs in a
# copy inside a throwaway git repository with a stub gh on PATH, so nothing reaches GitHub.
#   bash scripts/release/test/owner-setup-lock-test.sh
set -uo pipefail
SCRIPTS="$(cd "$(dirname "$0")/.." && pwd)"
failures=0
expect_eq() { if [ "$2" = "$3" ]; then printf '  ok   %s\n' "$1"; else printf '  FAIL %s: expected %s, got %s\n' "$1" "$3" "$2"; failures=$((failures + 1)); fi; }

T="$(mktemp -d)"
trap 'rm -rf "$T"' EXIT
REPO_T="$T/repo"
mkdir -p "$REPO_T/scripts/release" "$T/bin"
git -C "$REPO_T" init -q
cp "$SCRIPTS/owner-setup.sh" "$REPO_T/scripts/release/owner-setup.sh"
cat >"$T/bin/gh" <<'STUB'
#!/bin/sh
case "$*" in
  "auth status"*) exit 0 ;;
  "repo view"*) echo "owner/repo" ;;
  "label list"*) printf 'No-Landing\nbug\n' ;;
  *) ;;
esac
exit 0
STUB
chmod +x "$T/bin/gh"
run_wizard() { (cd "$REPO_T" && PATH="$T/bin:$PATH" timeout 20 bash scripts/release/owner-setup.sh "$@" </dev/null 2>&1); }
LOCK="$REPO_T/.git/owner-setup.done.lock"

# #1649: the label check reads the list the way GitHub names labels.
{
  echo 'REPO=owner/repo'
  sed -n '/^check_labels()/p' "$SCRIPTS/owner-setup.sh"
  echo 'check_labels; echo "present=$?"'
} >"$T/labels.sh"
expect_eq "a no-landing label created with other case counts as present" "$(PATH="$T/bin:$PATH" bash "$T/labels.sh")" "present=0"

# #1654: a run that finds the lock held stops before any step, and leaves the lock as it found it.
mkdir "$LOCK"
out="$(run_wizard)"; rc=$?
expect_eq "a wizard run with the lock held is refused" "$rc" "1"
expect_eq "and says another run is active" "$(grep -c 'another owner-setup run is active' <<<"$out")" "1"
expect_eq "and leaves the lock in place" "$([ -d "$LOCK" ] && echo held)" "held"
rmdir "$LOCK"

# A run that takes the lock releases it when it exits, however it exits (here: at the first prompt, on closed input).
run_wizard >/dev/null
expect_eq "a wizard run releases the lock on exit" "$([ -d "$LOCK" ] && echo held || echo free)" "free"

# --list reads only: it neither needs the lock nor takes it.
mkdir "$LOCK"
run_wizard --list >/dev/null; rc=$?
expect_eq "--list runs while a wizard run holds the lock" "$rc" "0"
rmdir "$LOCK"
run_wizard --list >/dev/null
expect_eq "--list leaves no lock behind" "$([ -d "$LOCK" ] && echo held || echo free)" "free"

echo
if [ "$failures" -eq 0 ]; then echo "all passed"; else echo "$failures failed"; exit 1; fi
