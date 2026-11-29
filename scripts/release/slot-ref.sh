#!/bin/bash
# Prints the commit that was the develop head at a train day's slot (23:00 UTC
# on that day), for the missed-cut check in release-train.yml (#1050).
#
# `git rev-list --before` alone is wrong here: it drops every commit dated after
# the slot but still walks their parents, so a back-merge made after the slot
# hands back the release commit it merged from main whenever that commit is
# dated before the slot and newer than develop's own head. Develop's history is
# its first-parent line (a back-merge is a merge whose first parent is develop
# and whose second is main), so walking first parents only gives the heads
# develop actually had, and the date filter then picks the one at the slot.
#
# Exit 0 with the commit on stdout; exit 1 when develop had no commit by then.
#
# Usage: scripts/release/slot-ref.sh YYYY-MM-DD [ref]
set -euo pipefail

DAY="${1:?usage: slot-ref.sh YYYY-MM-DD [ref]}"
REF="${2:-origin/develop}"

sha="$(git rev-list -1 --first-parent --before="${DAY}T23:00:00Z" "$REF")"
[ -n "$sha" ] || { echo "no commit on $REF before the $DAY slot" >&2; exit 1; }
echo "$sha"
