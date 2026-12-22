#!/bin/bash
# Replaces the site's Lineup with develop's (ADR 0040), before the Pages build. deploy-pages.yml checks develop out
# beside main and calls this; the rest of the site stays main's, so nothing unreleased is published.
#
# Only data crosses: plain .json files that parse. Anything else, a symlink included, fails the deploy, because the
# Pages upload would follow it. develop's files were validated on their PR (pr-guards.yml), so main's older
# validator does not judge them again.
#
# Usage: scripts/lineup/overlay.sh SOURCE_DIR TARGET_DIR
set -euo pipefail

source_dir="${1:?SOURCE_DIR}"
target_dir="${2:?TARGET_DIR}"

if [ ! -f "$source_dir/v1.json" ] || [ -L "$source_dir" ]; then
  echo "::error::no Lineup at $source_dir; not deploying a site without one" >&2
  exit 1
fi
odd="$(find "$source_dir" ! -type d ! \( -type f -name '*.json' \))"
if [ -n "$odd" ]; then
  echo "::error::the Lineup directory may hold .json files only, found: $odd" >&2
  exit 1
fi
while IFS= read -r file; do
  jq -e 'type == "object"' "$file" > /dev/null || { echo "::error::$file is not a JSON object" >&2; exit 1; }
done < <(find "$source_dir" -type f)

rm -rf "$target_dir"
mkdir -p "$target_dir"
cp -R "$source_dir/." "$target_dir/"
echo "Lineup overlaid from $source_dir"
