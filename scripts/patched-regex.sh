#!/bin/sh
# Writes copies of upstream's Boost regex engine with a time limit for each search (scripts/deps/regex-patches and
# scripts/deps/RegexDeadline.h), for the Mac, iOS and Linux engine builds (#21); vendor/ stays pristine.
# build-deps-android.sh has the same steps of its own.
#
# Usage: scripts/patched-regex.sh <vendor/upstream/boostregex> <output folder>
# The copies are only written when something changed, and then all of them: the build scripts compile what is newer than
# its object file, and look at the .cxx files alone, not at the headers they include.
set -eu
ROOT=$(cd "$(dirname "$0")/.." && pwd)
FROM=$1
OUT=$2
NEW=$OUT.new
rm -rf "$NEW"
mkdir -p "$NEW"
for name in BoostRegExSearch.cxx UTF8DocumentIterator.cxx UTF8DocumentIterator.h AnsiDocumentIterator.h; do
  cp "$FROM/$name" "$NEW/$name"
done
for patch in "$ROOT"/scripts/deps/regex-patches/*.sh; do sh "$patch" "$NEW"; done
cp "$ROOT/scripts/deps/RegexDeadline.h" "$NEW/"
if diff -r "$NEW" "$OUT" >/dev/null 2>&1; then
  rm -rf "$NEW"
else
  rm -rf "$OUT"
  mv "$NEW" "$OUT"
  touch "$OUT"/*
fi
