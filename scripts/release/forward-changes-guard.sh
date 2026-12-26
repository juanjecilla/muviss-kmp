#!/bin/bash
# PR guard (ADR 0030, .github/workflows/pr-guards.yml, #1807): a forward PR that changes no file fails.
# forward-fix.sh opens a forward only when the cherry-pick has something to commit. An empty forward is
# the output of an older copy of the script (main and release/1.9.0 still carry one that commits
# `--allow-empty`), and merging it would hold a version's promotion for nothing.
#
# A forward is a same-repository PR from a forward/ branch. A fork's branch, or any other head, is not
# judged here.
#
# Inputs (env): HEAD_REF, HEAD_REPO (owner/name, may be empty), REPO (owner/name), CHANGED_FILES (the
# PR's changed_files count).
set -euo pipefail

: "${HEAD_REF:?}" "${HEAD_REPO-}" "${REPO:?}" "${CHANGED_FILES:?}"

if [[ "$HEAD_REF" != forward/* || "$HEAD_REPO" != "$REPO" ]]; then
  echo "ok: not a forward PR ('$HEAD_REF' from '$HEAD_REPO')"
  exit 0
fi

if [ "$CHANGED_FILES" -eq 0 ]; then
  cat <<'MSG'
::error::This forward PR changes no file, so there is nothing to forward. forward-fix.sh opens a forward only when the cherry-pick has something to commit; an empty one comes from an older copy of the script. Close it, and check the release branch that opened it.
MSG
  exit 1
fi

echo "ok: forward PR changes $CHANGED_FILES file(s)"
