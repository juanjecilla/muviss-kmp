#!/usr/bin/env bash
# Stops a release step for a version that was retired (#1607, #1610).
#
#   refuse-retired.sh X.Y.Z "what stands now that the step is refused"
#
# Exit 0 only when the release marker says the version is not retired. A retired version, a marker that cannot be read
# and an answer that is not `false` all exit 1 (fail closed), with one error that ends in the second argument, so the run
# says which refs moved and which did not. A version with no release issue (a hotfix) is not retired.
#
# It asks the release_promote.rb beside it, not the one in the working directory: ship-release.yml works in a checkout of
# the release branch, whose copy may be older than the `retired` command.
# Needs GH_TOKEN (issues: read) and GH_REPO.
set -euo pipefail

VERSION="${1:-}"
STANDS="${2:-}"
[[ "$VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] && [ -n "$STANDS" ] \
  || { echo "usage: refuse-retired.sh X.Y.Z \"what stands\"" >&2; exit 2; }

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
RETIRED="$(ruby "$HERE/../../fastlane/release_promote.rb" retired "$VERSION")" || RETIRED=unreadable
case "$RETIRED" in
  false) echo "$VERSION is not retired."; exit 0 ;;
  true) MSG="$VERSION was retired: its changes ship in a newer release. $STANDS" ;;
  *) MSG="Whether $VERSION was retired could not be read, so the step is refused. $STANDS Run it again once the release issue's marker can be read." ;;
esac
echo "::error::$MSG"
if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
  printf '### Refused: %s\n\n%s\n' "$VERSION" "$MSG" >> "$GITHUB_STEP_SUMMARY"
fi
exit 1
