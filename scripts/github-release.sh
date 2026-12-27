#!/bin/zsh
# MAC-68: publishes GitHub release v<version> at HEAD with every platform's files, then deletes every
# other release, so GitHub keeps only the newest one (the user's rule, 2026-10-18 — like dist/ keeping
# only the newest .pkg). Older releases' git tags stay. deploy patch runs it once all files are built:
#   scripts/github-release.sh 1.1.11 [notes.md]
# It takes from dist/: Inkpad++-<v>.pkg (scripts/make-pkg.sh), Inkpad++-<v>.apk (scripts/release-android.sh)
# and the four Linux packages (scripts/build-linux-packages.sh), and adds latest.json, which the installed
# Android apps read to learn about a version: a release without it or without the .apk stops their updates.
# Everything goes into a draft first, so nobody ever sees a release with half of its files.
# MAC-75: only an Inkpad++ installer is published — the repository is public, "upstream" is Don Ho's
# trademark, and Check for Updates installs only Inkpad++-<version>.pkg titled Inkpad++. A personal
# build (MAC-66/67) is never released; make-pkg.sh builds the public package next to it.
# The release notes are notes.md, when given, and the commits since the previous release; the app shows them in its offer.
set -euo pipefail
VERSION=${1:?usage: github-release.sh <version> [notes.md]}
INTRODUCTION=${2:+${2:A}}
TAG=v$VERSION
NAME=Inkpad++
cd "${0:A:h}/.."
FILES=("$NAME-$VERSION".{pkg,apk} inkpad_${VERSION}_{amd64,arm64}.deb "$NAME-$VERSION"-{x86_64,aarch64}.AppImage)
for file in $FILES; do [[ -f dist/$file ]] || { echo "dist/$file is missing: build it first" >&2; exit 1; }; done
PKG=dist/$NAME-$VERSION.pkg
FILE=${PKG:t}

WORK=$(mktemp -d "${TMPDIR:-/tmp}/inkpad-release.XXXXXX")
trap 'rm -rf "$WORK"' EXIT
xar -x -f "$PKG" -C "$WORK" Distribution
grep -q '<title>Inkpad++</title>' "$WORK/Distribution" \
  || { echo "refusing to publish $FILE: its installer is not titled Inkpad++" >&2; exit 1; }
grep -q "<pkg-ref id=\"app.inkpad.Inkpad\" version=\"$VERSION\"" "$WORK/Distribution" \
  || { echo "refusing to publish $FILE: it is not version $VERSION" >&2; exit 1; }
pkgutil --check-signature "$PKG" | grep -q 'Developer ID Installer: .*(96Y4LX7FVB)' \
  || { echo "refusing to publish $FILE: not signed with the team's Developer ID Installer" >&2; exit 1; }
xcrun stapler validate -q "$PKG" || { echo "refusing to publish $FILE: it is not notarized" >&2; exit 1; }
APKSIGNER=$(ls -d "${ANDROID_HOME:-$HOME/Library/Android/sdk}"/build-tools/*/apksigner | tail -1)
SIGNER=$(JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}" "$APKSIGNER" verify --print-certs "dist/$NAME-$VERSION.apk")
[[ $SIGNER == *0ac2aac245e59459f85cf926aff875f2e903647e53a2c35326cd70a964fc4009* ]] \
  || { echo "refusing to publish the .apk: not signed with Inkpad's release key" >&2; exit 1; }

mkdir "$WORK/files"
for file in $FILES; do cp -c "dist/$file" "$WORK/files/"; done
python3 scripts/release-files.py "$VERSION" "$WORK/files"

COMMIT=$(git rev-parse HEAD)
git merge-base --is-ancestor "$COMMIT" "origin/$(git rev-parse --abbrev-ref HEAD)" 2>/dev/null \
  || { echo "HEAD $COMMIT is not pushed; push before releasing" >&2; exit 1; }
if gh release view "$TAG" >/dev/null 2>&1; then
  echo "release $TAG exists already; its files must not change: bump the version, or delete an unfinished draft" >&2
  exit 1
fi

# Notes: the commits since the previous release (its tag), without the release commits.
PREVIOUS=$(gh release list --exclude-drafts --limit 1 --json tagName -q '.[0].tagName')
NOTES=$WORK/notes.md
[[ -z $PREVIOUS ]] || git fetch -q origin "refs/tags/$PREVIOUS:refs/tags/$PREVIOUS" 2>/dev/null || true
{
  if [[ -n $INTRODUCTION ]]; then cat "$INTRODUCTION"; else print -r -- "$NAME $VERSION for macOS (Apple silicon), Linux and Android."; fi
  if [[ -n $PREVIOUS ]] && git rev-parse -q --verify "refs/tags/$PREVIOUS" >/dev/null; then
    print -r -- ""
    print -r -- "Changes since ${PREVIOUS#v}:"
    git log --no-merges --format='- %s' "refs/tags/$PREVIOUS..$COMMIT" | grep -v '^- Release [0-9]' || true
  fi
  print -r -- ""
  print -r -- "Commit $COMMIT."
} > "$NOTES"
gh release create "$TAG" "$WORK"/files/* --draft --target "$COMMIT" --title "$NAME $VERSION" --notes-file "$NOTES"
COUNT=$(gh release view "$TAG" --json assets -q '.assets | length')
if [[ $COUNT != $((${#FILES} + 1)) ]]; then
  echo "the draft $TAG has $COUNT files instead of $((${#FILES} + 1)): not published" >&2
  exit 1
fi
gh release edit "$TAG" --draft=false --latest

for old in $(gh release list --limit 1000 --json tagName -q '.[].tagName'); do
  [[ $old == $TAG ]] || { gh release delete "$old" --yes; echo "== removed older release: $old"; }
done
echo "== released: $TAG (${FILES[*]} latest.json)"
