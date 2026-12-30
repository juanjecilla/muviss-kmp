#!/bin/bash
# Writes an RC's release notes into the working tree, read from the RC's own tag
# (play-promote.yml, upload; #1531). The notes are written on the release branch
# and reach develop only through the back-merge, so a fresh candidate dispatched
# from develop has none in its checkout. The tag is authoritative: the version's
# directory is replaced by the tag's files, and no other version's notes are touched.
#
# Candidates already on Play never reach the lane's notes step (a noop or a
# promote stages nothing), so this writes the files and the lane decides.
#
#   candidate-notes.sh vX.Y.Z-rcN     writes fastlane/release-notes/vX.Y.Z/* from the tag
#
# The tag must be in the clone (fetch it first). Run from the repository root.
set -euo pipefail

tag="${1-}"
if [[ ! "$tag" =~ ^v[0-9]+\.[0-9]+\.[0-9]+-rc[0-9]+$ ]]; then
  echo "not a candidate tag: $tag" >&2
  exit 2
fi
if ! git rev-parse -q --verify "refs/tags/$tag^{commit}" >/dev/null; then
  echo "tag $tag is not in this clone; fetch it first" >&2
  exit 1
fi
version="${tag%-rc*}"
dir="fastlane/release-notes/$version"
files="$(git ls-tree -r --name-only "refs/tags/$tag" -- "$dir/")"
if [ -z "$files" ]; then
  echo "$tag has no release notes under $dir/" >&2
  exit 1
fi
# The version's directory is replaced as a whole, so a locale the checkout has and the tag does not (es-ES on a
# tag with only en-US) cannot survive and be published. The guard keeps the delete to exactly that directory.
case "$dir" in
  fastlane/release-notes/v[0-9]*.[0-9]*.[0-9]*) ;;
  *) echo "refusing to replace '$dir'" >&2; exit 2 ;;
esac
[ "$dir" != "fastlane/release-notes/" ] || { echo "refusing to replace the notes root" >&2; exit 2; }
rm -rf -- "$dir"
count=0
while read -r path; do
  mkdir -p "$(dirname "$path")"
  git show "refs/tags/$tag:$path" >"$path"
  count=$((count + 1))
done <<<"$files"
echo "wrote $count release-note file(s) from $tag"
