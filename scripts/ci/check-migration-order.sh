#!/bin/bash
# CI check (#727, #1281): a migration this change adds must sort after the newest migration on its base.
#
# supabase/migrations is applied in filename order. A migration that a change adds with a
# timestamp before one already on the base is applied out of order on any database that has the
# newer one, and a held migration (#283) rots that way with every migration merged before its
# release. So each added file must start with a 14-digit timestamp, and it must be strictly
# after the base's newest. A migration that is only renamed or changed is not an addition, and
# files already on the base are not judged.
#
# Two ways to name the base:
#   check-migration-order.sh [base-ref]          a pull request: the base is the PR's target
#                                                 (default origin/develop). The check runs on the PR,
#                                                 so a stale green PR can still land after a newer
#                                                 migration does; the push check below catches that.
#   check-migration-order.sh --push <before-sha>  a push to develop, main, release/* or hotfix/*:
#                                                 the base is the branch's tip before the push, so
#                                                 every commit in the push is judged against what
#                                                 the branch had. Comparing a push with its own tip
#                                                 adds nothing and passes vacuously, which is why
#                                                 this mode exists (#1281). A new branch (all-zero
#                                                 before) is judged against origin/develop, the
#                                                 branch it is cut from.
#
# A base that cannot be read fails the check: it never passes an empty comparison.
# The fix is to rename the file to a timestamp after the one it is told about, and to commit.
set -euo pipefail

DIR="supabase/migrations"
NEW_BRANCH_BASE="origin/develop"

if [ "${1:-}" = "--push" ]; then
  before="${2:-}"
  if [ -z "$before" ]; then
    echo "::error::usage: check-migration-order.sh --push <before-sha>"
    exit 1
  fi
  if [[ "$before" =~ ^0+$ ]]; then
    echo "::notice::New branch: judging its migrations against $NEW_BRANCH_BASE"
    BASE="$NEW_BRANCH_BASE"
  else
    BASE="$before"
  fi
else
  BASE="${1:-origin/develop}"
fi

# The change is HEAD unless MIGRATION_HEAD names another commit: the promotion (fastlane/release_merge.rb,
# migration_order) judges a release branch's head against main without checking it out (#1395).
HEAD_REF="${MIGRATION_HEAD:-HEAD}"

# A base that cannot be read fails the check: an empty listing would pass every file.
git rev-parse --verify -q "$BASE^{commit}" >/dev/null \
  || { echo "::error::$BASE is not a commit in this checkout; fetch it (fetch-depth: 0)"; exit 1; }
git rev-parse --verify -q "$HEAD_REF^{commit}" >/dev/null \
  || { echo "::error::$HEAD_REF is not a commit in this checkout; fetch it (fetch-depth: 0)"; exit 1; }
base_files="$(git ls-tree --name-only "$BASE" -- "$DIR/")"
newest_name="$(sed -E 's#.*/##' <<<"$base_files" | grep -E '^[0-9]{14}_.*\.sql$' | sort | tail -1 || true)"
newest_ts="${newest_name%%_*}"

# The three-dot diff lists what this change added since the merge base. The base may have taken the
# same file since then (committed independently on both sides), and that file is not this change's
# addition: it is already on the base, so it is not judged. For a push the base is an ancestor of
# the pushed tip, so the diff is exactly the commits the push added.
diff_files="$(git diff --name-only --diff-filter=A "$BASE...$HEAD_REF" -- "$DIR/")"
kept=""
while IFS= read -r path; do
  [ -n "$path" ] || continue
  grep -qxF -- "$path" <<<"$base_files" && continue
  kept+="$path"$'\n'
done <<<"$diff_files"
added="$(sed -E 's#.*/##' <<<"$kept")"
if [ -z "$added" ]; then
  echo "ok: this change adds no migration"
  exit 0
fi

failed=0
while IFS= read -r name; do
  [ -n "$name" ] || continue
  if ! [[ "$name" =~ ^[0-9]{14}_.*\.sql$ ]]; then
    echo "::error::$DIR/$name does not start with a 14-digit timestamp, so its place in the order is unknown"
    failed=1
    continue
  fi
  ts="${name%%_*}"
  if [ -z "$newest_name" ]; then
    echo "ok: $name (no migration on $BASE yet)"
  elif [[ "$ts" > "$newest_ts" ]]; then
    echo "ok: $name sorts after $newest_name on $BASE"
  else
    echo "::error::$DIR/$name sorts before, or with, $newest_name, the newest migration on $BASE. Rename it to a timestamp after $newest_ts (#727): a database that has $newest_name would apply it out of order."
    failed=1
  fi
done <<<"$added"

exit "$failed"
