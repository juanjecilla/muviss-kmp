#!/bin/bash
# Start a release or hotfix branch (ADR 0025). Pushing the branch is the whole
# trigger: .github/workflows/release-rc.yml then builds a signed AAB, tags it
# vX.Y.Z-rcN and uploads it to Play's internal track, and does so again on
# every later push to the branch. A hotfix candidate is built and tagged the same
# way but not uploaded: its merge into main sends it to production (ADR 0030).
#
#   release/X.Y.Z  is cut from origin/develop — by hand for 1.0.0, then by the
#                  Monday release train (.github/workflows/release-train.yml).
#   hotfix/X.Y.Z   is cut from origin/main (--hotfix).
#
# Either one reaches production by a PR into main; merging it tags vX.Y.Z and
# promotes the last RC (release.yml).
#
# The branch starts with one commit: Play release notes for every listing
# locale, generated from the conventional commits since the last release
# (scripts/release/release-notes.sh), plus this version's changelog section in
# docs/changelog/X.Y.Z.md. Nobody has to edit the notes; a person may, and the
# train then keeps their text. CHANGELOG.md is frozen history and is never
# touched here: one file per version means no two release branches edit the
# same lines, so they merge into main in any order (#711).
#
# --slot DATE (the train passes its scheduled date) records the slot as a Muviss-Release-Slot trailer on the
# first commit, so a retry after a failed issue creation finds that the branch is the slot's cut (#1250).
#
# Usage:  scripts/release/start-release.sh 1.2.0 [--hotfix] [--dry-run] [--stagger-checked] [--slot YYYY-MM-DD]
set -euo pipefail
cd "$(dirname "$0")/../.." || exit 1

die() { printf '\033[31merror\033[0m  %s\n' "$*" >&2; exit 1; }
note() { printf '\033[33m·\033[0m %s\n' "$*"; }
ok() { printf '\033[32m✓\033[0m %s\n' "$*"; }

VERSION="${1:-}"
shift || true
KIND=release
DRY_RUN=
STAGGER_CHECKED=
SLOT=
while [ "$#" -gt 0 ]; do
  case "$1" in
    --hotfix) KIND=hotfix ;;
    --dry-run) DRY_RUN=1 ;;
    # The train has applied ADR 0030's stagger rule (release_stages.rb plan),
    # so another open release is allowed as long as it is past internal.
    --stagger-checked) STAGGER_CHECKED=1 ;;
    --slot)
      [ "$#" -ge 2 ] || die "--slot needs a date (YYYY-MM-DD)"
      SLOT="$2"
      shift
      ;;
    *) die "unknown option '$1'" ;;
  esac
  shift
done

[ -n "$VERSION" ] || die "usage: $0 <X.Y.Z> [--hotfix] [--dry-run] [--stagger-checked] [--slot YYYY-MM-DD]"
if [ -n "$SLOT" ]; then
  # An impossible date ("2026-13-01") matches the shape and is refused by Date.iso8601, as the rest of the release scripts do.
  ruby -rdate -e 'Date.iso8601(ARGV[0])' "$SLOT" 2>/dev/null \
    || die "--slot must be a real date (YYYY-MM-DD); got '$SLOT'"
fi
# Plain X.Y.Z: the tags derived from it (vX.Y.Z-rcN, vX.Y.Z) must keep
# matching app/androidApp/build.gradle.kts's versionName pattern.
[[ "$VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] \
  || die "version must be X.Y.Z (no leading v, no suffix); got '$VERSION'"

BRANCH="$KIND/$VERSION"
if [ "$KIND" = hotfix ]; then BASE=main; else BASE=develop; fi

[ -z "$(git status --porcelain)" ] || die "working tree is dirty; commit or stash first"

git fetch --quiet --tags origin
git rev-parse -q --verify "origin/$BASE" >/dev/null || die "origin/$BASE does not exist"

git ls-remote --exit-code --heads origin "$BRANCH" >/dev/null 2>&1 \
  && die "$BRANCH already exists on origin"
git rev-parse -q --verify "refs/heads/$BRANCH" >/dev/null \
  && die "$BRANCH already exists locally"
git rev-parse -q --verify "refs/tags/v$VERSION" >/dev/null \
  && die "tag v$VERSION already exists"

# A version still in internal blocks the next cut (ADR 0030): two RCs on the
# internal track would replace each other, and "promote the latest" would pick
# whichever pushed last. Versions past internal (beta, production) are fine. The
# train checks the stage itself and passes --stagger-checked; a hand cut without
# it refuses while any release branch is open, the conservative reading.
# Hotfixes are exempt — they exist to jump that queue.
if [ "$KIND" = release ] && [ -z "$STAGGER_CHECKED" ]; then
  open="$(git ls-remote --heads origin 'release/*' | awk '{print $2}' | sed 's#refs/heads/##')"
  [ -z "$open" ] || die "a release is already open: $open — run it through the train (it checks the stage), or pass --stagger-checked once you have checked that none is still in internal"
fi

# The Play Console rejects a versionName it has already seen, after the build.
PREV="$(git tag -l 'v[0-9]*' | grep -v -- '-' | sort -V | tail -1 || true)"
if [ -n "$PREV" ]; then
  OLDEST="$(printf '%s\n%s\n' "${PREV#v}" "$VERSION" | sort -V | head -1)"
  [ "$OLDEST" != "$VERSION" ] || die "$VERSION is not newer than the last release $PREV"
  note "last release: $PREV"
else
  note "no release tag yet — this is the first"
fi

if [ -d fastlane/metadata/android ]; then
  scripts/store/check-listing.sh >/dev/null || die "the Play listing is over a field limit (run scripts/store/check-listing.sh)"
fi

note "branch:  $BRANCH from origin/$BASE @ $(git rev-parse --short "origin/$BASE")"
if [ -n "$DRY_RUN" ]; then
  ok "dry run — nothing was created or pushed"
  exit 0
fi

git switch --quiet -c "$BRANCH" "origin/$BASE"

# The release notes: final, user-facing, for every listing locale. They never
# hold a release; release-rc.yml rewrites them as fixes land on the branch.
if [ -d fastlane/metadata/android ]; then
  scripts/release/release-notes.sh "$VERSION" --write >/dev/null
  git add fastlane/release-notes
  ok "wrote release notes in fastlane/release-notes/v$VERSION/"
fi

# docs/changelog/X.Y.Z.md gets this version's section from the same commits,
# never by hand (EPIC 38, #71): every feat and fix, uncapped and with its scope, since a
# changelog is for people reading the repo rather than a 500-character store
# field. Written when the branch is cut, so a fix that lands on the release
# branch afterwards is in the RC but not here; the GitHub Release's compare
# link is the exhaustive list. Only a `!` in the header (`feat(x)!:`) marks a
# breaking change; one in the subject is the subject's.
found="$(scripts/release/previous-release.sh HEAD "$VERSION")" || die "could not find the release before $VERSION"
read -r _ FROM <<<"$found" || true
range="${FROM:+$FROM..}HEAD"
changelog_items() { # <type>
  git log --no-merges --format='%s' "$range" \
    | grep -E "^$1(\([^)]*\))?!?: " \
    | sed -E "s/^$1\(([^)]*)\)!: (.*)$/- **\1**: \2 (breaking)/; s/^$1\(([^)]*)\): (.*)$/- **\1**: \2/; s/^$1!: (.*)$/- \1 (breaking)/; s/^$1: (.*)$/- \1/" || true
}
features="$(changelog_items feat)"
fixes="$(changelog_items fix)"
section="$(
  echo "## $VERSION — $(date -u +%Y-%m-%d)"
  [ -n "$features" ] && printf '\n### Features\n\n%s\n' "$features"
  [ -n "$fixes" ] && printf '\n### Fixes\n\n%s\n' "$fixes"
  [ -n "$features$fixes" ] || printf '\nMaintenance only: no user-facing changes.\n'
)"
mkdir -p docs/changelog
printf '%s\n' "$section" >"docs/changelog/$VERSION.md"
git add "docs/changelog/$VERSION.md"
if [ -n "$SLOT" ]; then
  git commit --quiet -m "chore(release): start $VERSION" \
    -m "Writes the Play release notes for every listing locale and docs/changelog/$VERSION.md (ADR 0025, #711)." \
    -m "Muviss-Release-Slot: $SLOT"
else
  git commit --quiet -m "chore(release): start $VERSION" \
    -m "Writes the Play release notes for every listing locale and docs/changelog/$VERSION.md (ADR 0025, #711)."
fi
ok "wrote docs/changelog/$VERSION.md"

git push --quiet -u origin "$BRANCH"
ok "pushed $BRANCH — release-rc.yml is building rc1"
printf '\n  Watch it:  gh run watch\n'
if [ "$KIND" = hotfix ]; then
  # The Sunday step skips a hotfix (it has no release issue), so nothing ships until a person merges it (#1494).
  printf '  Next:      rc1 is a GitHub pre-release, not uploaded to Play. To ship it, open a PR from %s into main, merge it by hand\n' "$BRANCH"
  printf '             and approve the production environment (docs/RELEASING.md, hotfixes go straight to production)\n\n'
else
  printf '  Next:      the Sunday step promotes %s (docs/RELEASING.md, staged releases)\n\n' "$BRANCH"
fi
