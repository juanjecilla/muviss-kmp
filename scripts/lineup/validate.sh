#!/bin/bash
# Checks the Discover Lineup files (EPIC 54, ADR 0040): the JSON Schema, and what a schema cannot say.
# With no file, checks every Lineup this repo ships or publishes. See validate.rb for the rules.
#
# Usage: scripts/lineup/validate.sh [--live] [FILE...]
#   --live  also asks TMDB whether each id still resolves and each query still returns enough titles.
#           Reads TMDB_READ_TOKEN or TMDB_API_KEY from the environment, else from local.properties.
#           The PR checks do not pass it; deploy-pages.yml runs the same check (live.rb) before publishing.
set -euo pipefail
exec ruby "$(cd "$(dirname "$0")" && pwd)/validate.rb" "$@"
