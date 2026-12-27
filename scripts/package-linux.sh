#!/usr/bin/env bash
# Packages the Linux version of Inkpad++ (MAC-97) for this machine's architecture:
#   dist/inkpad_<version>_<arch>.deb        (Debian / Ubuntu; amd64 or arm64)
#   dist/Inkpad++-<version>-<arch>.AppImage (any distribution with GTK 3; x86_64 or aarch64)
# It runs the full test suite first (a debug build: XCTest does not link with a static Swift
# runtime), and a failure stops it; then it builds the release that goes into the packages. The Swift runtime is linked statically; GTK 3, libcurl and libxml2 come from
# the system (the .deb names them as dependencies).
#
# Usage: scripts/package-linux.sh [--skip-tests] [--no-appimage]
#   In Docker from the Mac: docker run --rm -v "$PWD":/src inkpad-linux scripts/package-linux.sh --no-appimage
#   The AppImage needs appimagetool on PATH (or $APPIMAGETOOL) and the runtime file in $APPIMAGE_RUNTIME
#   (appimagetool would download one, unchecked); scripts/build-linux-packages.sh provides both, checked.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
TESTS=--test
APPIMAGE=1
for arg in "$@"; do
  case $arg in
    --skip-tests) TESTS= ;;
    --no-appimage) APPIMAGE=0 ;;
    *) echo "unknown option: $arg" >&2; exit 2 ;;
  esac
done

[[ -n $TESTS ]] && "$ROOT/scripts/build-linux.sh" debug --test
"$ROOT/scripts/build-linux.sh" release
MACHINE=$(uname -m)
BIN=$ROOT/build/linux-swift/$MACHINE/out/Products/Release-linux-$MACHINE
[[ -x $BIN/inkpad ]] || BIN=$(dirname "$(find "$ROOT/build/linux-swift/$MACHINE" -path '*elease*' -name inkpad -type f -perm -u+x | head -1)")
VERSION=$(cat "$BIN/version.txt")
case $MACHINE in
  x86_64) DEB_ARCH=amd64 ;;
  aarch64|arm64) DEB_ARCH=arm64; MACHINE=aarch64 ;;
  *) echo "unsupported architecture: $MACHINE" >&2; exit 1 ;;
esac
DIST=$ROOT/dist
WORK=$ROOT/build/linux-package/$MACHINE
rm -rf "$WORK"
mkdir -p "$DIST" "$WORK"

# The installed tree, shared by both packages: the binary with its data next to it (where
# Bundle.main looks), a command on PATH, the desktop entry, the icons and the licence.
stage() {
  local root=$1
  install -d "$root/usr/lib/inkpad" "$root/usr/bin" "$root/usr/share/applications" "$root/usr/share/doc/inkpad"
  install -m 0755 "$BIN/inkpad" "$root/usr/lib/inkpad/inkpad"
  strip --strip-unneeded "$root/usr/lib/inkpad/inkpad"
  cp -R "$BIN/upstream" "$root/usr/lib/inkpad/upstream"
  install -m 0644 "$BIN/version.txt" "$root/usr/lib/inkpad/version.txt"
  find "$root/usr/lib/inkpad/upstream" -type d -exec chmod 0755 {} + -o -type f -exec chmod 0644 {} +
  ln -s ../lib/inkpad/inkpad "$root/usr/bin/inkpad"
  install -m 0644 "$ROOT/Linux/packaging/app.inkpad.Inkpad.desktop" "$root/usr/share/applications/app.inkpad.Inkpad.desktop"
  local icons=$ROOT/Inkpad/Resources/Assets.xcassets/AppIcon.appiconset
  for size in 16 32 128 256 512; do
    install -D -m 0644 "$icons/icon_${size}x${size}.png" "$root/usr/share/icons/hicolor/${size}x${size}/apps/app.inkpad.Inkpad.png"
  done
  install -D -m 0644 "$icons/icon_32x32@2x.png" "$root/usr/share/icons/hicolor/64x64/apps/app.inkpad.Inkpad.png"
  { cat "$ROOT/NOTICE"; echo; echo "The full licence: /usr/share/common-licenses/GPL-3"; } > "$root/usr/share/doc/inkpad/copyright"
  chmod 0644 "$root/usr/share/doc/inkpad/copyright"
}

# --- .deb ---
DEB_ROOT=$WORK/deb
stage "$DEB_ROOT"
# The libraries the binary needs, as dpkg-shlibdeps names their packages on this release.
mkdir -p "$WORK/shlibs/debian"
printf 'Source: inkpad\n\nPackage: inkpad\nArchitecture: any\n' > "$WORK/shlibs/debian/control"
DEPENDS=$(cd "$WORK/shlibs" && dpkg-shlibdeps -O -e "$DEB_ROOT/usr/lib/inkpad/inkpad" 2>/dev/null | sed -n 's/^shlibs:Depends=//p')
[[ -n $DEPENDS ]] || { echo "dpkg-shlibdeps found no dependencies" >&2; exit 1; }
SIZE=$(du -sk "$DEB_ROOT/usr" | cut -f1)
install -d "$DEB_ROOT/DEBIAN"
cat > "$DEB_ROOT/DEBIAN/control" <<CONTROL
Package: inkpad
Version: $VERSION
Architecture: $DEB_ARCH
Maintainer: Shmilovitz <shmilovitz.feedback@gmail.com>
Installed-Size: $SIZE
Depends: $DEPENDS
Section: editors
Priority: optional
Homepage: https://github.com/nachum-shmilovitz-66/inkpad-plus-plus
Description: Inkpad++ by Shmilovitz, a text and source code editor
 A fast editor for text and source code with tabs, syntax highlighting
 for about 90 languages, Perl-style regular-expression search and replace,
 Find in Files, macros, a function list, a document map, folders as a
 workspace and a split view.
CONTROL
DEB=$DIST/inkpad_${VERSION}_${DEB_ARCH}.deb
rm -f "$DIST"/inkpad_*_"$DEB_ARCH".deb
dpkg-deb --root-owner-group --build "$DEB_ROOT" "$DEB" >/dev/null
echo "== built: $DEB"

# --- AppImage ---
if [[ $APPIMAGE == 1 ]]; then
  APPDIR=$WORK/Inkpad++.AppDir
  stage "$APPDIR"
  cat > "$APPDIR/AppRun" <<'APPRUN'
#!/bin/sh
# Inkpad++'s AppImage: the binary finds its data next to itself, so it runs from the image as is.
HERE=$(dirname "$(readlink -f "$0")")
exec "$HERE/usr/lib/inkpad/inkpad" "$@"
APPRUN
  chmod 0755 "$APPDIR/AppRun"
  cp "$APPDIR/usr/share/applications/app.inkpad.Inkpad.desktop" "$APPDIR/app.inkpad.Inkpad.desktop"
  cp "$APPDIR/usr/share/icons/hicolor/256x256/apps/app.inkpad.Inkpad.png" "$APPDIR/app.inkpad.Inkpad.png"
  ln -s app.inkpad.Inkpad.png "$APPDIR/.DirIcon"
  TOOL=${APPIMAGETOOL:-appimagetool}
  command -v "$TOOL" >/dev/null || { echo "appimagetool not found: install it or pass --no-appimage" >&2; exit 1; }
  RUNTIME=${APPIMAGE_RUNTIME:-}
  [[ -s $RUNTIME ]] || { echo "set APPIMAGE_RUNTIME to the AppImage runtime file, or pass --no-appimage" >&2; exit 1; }
  IMAGE=$DIST/Inkpad++-$VERSION-$MACHINE.AppImage
  rm -f "$DIST"/Inkpad++-*-"$MACHINE".AppImage
  ARCH=$MACHINE "$TOOL" --no-appstream --runtime-file "$RUNTIME" "$APPDIR" "$IMAGE" >/dev/null
  echo "== built: $IMAGE"
fi
