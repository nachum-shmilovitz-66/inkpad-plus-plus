#!/usr/bin/env bash
# Builds the Linux version of Inkpad++ (MAC-90) on Linux: the engine (scripts/build-deps-linux.sh),
# then the Swift package in Linux/, then lays the upstream data files next to the binary, where
# UpstreamData finds them (Bundle.main's resource folder is the executable's folder on Linux).
#
# Usage: scripts/build-linux.sh [debug|release] [--test]
# In Docker from the Mac:  docker run --rm -v "$PWD":/src inkpad-linux scripts/build-linux.sh
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
CONFIG=${1:-debug}
ARCH=$(uname -m)
DEPS=$ROOT/build/linux-deps/$ARCH
SCRATCH=$ROOT/build/linux-swift/$ARCH

"$ROOT/scripts/build-deps-linux.sh"

FLAGS=(-c "$CONFIG" --package-path "$ROOT/Linux" --scratch-path "$SCRATCH"
  -Xcc -I"$DEPS/include" -Xcc -DGTK -Xlinker -L"$DEPS" -Xlinker "$DEPS/BoostRegexLocale.o")
# A release build carries the Swift runtime inside (MAC-97): the packages need no Swift installed.
[[ $CONFIG == release ]] && FLAGS+=(--static-swift-stdlib)

if [[ ${2:-} == --test ]]; then
  # The tests run headless: GTK is never initialised by the logic they cover.
  swift build "${FLAGS[@]}" --build-tests
  BIN=$(swift build "${FLAGS[@]}" --show-bin-path)
else
  swift build "${FLAGS[@]}" --product inkpad
  BIN=$(swift build "${FLAGS[@]}" --show-bin-path)
fi

# Upstream's data files, reused verbatim (as the Mac build phase does), plus Inkpad's own themes.
NPP=$ROOT/vendor/upstream/PowerEditor
DEST=$BIN/upstream
mkdir -p "$DEST/themes"
cp "$NPP/src/langs.model.xml" "$NPP/src/stylers.model.xml" "$DEST/"
cp "$NPP"/installer/themes/*.xml "$DEST/themes/"
cp "$ROOT"/Themes/*.xml "$DEST/themes/"
rm -rf "$DEST/functionList"; cp -R "$NPP/installer/functionList" "$DEST/functionList"
# The version, as the Mac build has it (project.yml's MARKETING_VERSION), read by AppVersion.
sed -n 's/^ *MARKETING_VERSION: *"\{0,1\}\([0-9][0-9.]*\)"\{0,1\}.*/\1/p' "$ROOT/project.yml" | head -1 > "$BIN/version.txt"

if [[ ${2:-} == --test ]]; then
  # The window tests (MAC-92) need an X display: without one, run them on a virtual one.
  if [[ -z ${DISPLAY:-} ]] && command -v xvfb-run >/dev/null; then
    xvfb-run -a swift test "${FLAGS[@]}" --skip-build
  else
    swift test "${FLAGS[@]}" --skip-build
  fi
fi
echo "== built: $BIN/inkpad"
