#!/bin/zsh
# iOS counterpart of scripts/build-deps.sh (MAC-100): builds the editor engine the iOS app links
# against, from the read-only upstream tree in vendor/, for the device and the Simulator:
#   build/ios-deps/<sdk>/libscintilla.a   Scintilla's portable core (src/), upstream's Boost regex engine
#                                         (SCI_OWNREGEX) and the Core Text drawing half of the Cocoa
#                                         backend (PlatCocoa.mm up to its AppKit windows, see below)
#   build/ios-deps/<sdk>/liblexilla.a     every Lexilla lexer, upstream's three extra ones, MAC-65 patches
#   build/ios-deps/<sdk>/libuchardet.a    upstream's charset detector (encoding detection)
#   build/ios-deps/<sdk>/BoostRegexLocale.o  force-loaded: Unicode letters for Boost's \w (see build-deps.sh)
#   build/ios-deps/include/               headers for the app's UIKit backend (iOS/Engine) and Swift
# <sdk> is iphoneos (arm64 devices) or iphonesimulator (arm64 Simulator).
#
# Scintilla has no iOS backend. Its Cocoa one draws with Core Graphics and Core Text, which iOS has,
# but hosts the editor in AppKit views and windows, which it does not. So the drawing half
# (SurfaceImpl, fonts, line layout) is compiled from a generated copy of PlatCocoa.mm cut before its
# "Window" section, against a header shim that maps the few NS geometry names it uses to Core
# Graphics; the UIKit half (Window, ListBox, Menu, Platform, ScintillaIOS, ScintillaView) is
# Inkpad's own code in iOS/Engine. vendor/ stays pristine.
#
# Usage: scripts/build-deps-ios.sh [--clean] [iphoneos|iphonesimulator ...]   (default: both)
set -euo pipefail

ROOT=${0:A:h:h}
NPP=$ROOT/vendor/upstream
OUT=$ROOT/build/ios-deps
OBJ=$ROOT/build/ios-obj
GEN=$ROOT/build/ios-gen
MIN_IOS=17.0

if [[ ${1:-} == --clean ]]; then rm -rf "$OUT" "$OBJ" "$GEN"; shift; fi
sdks=("$@")
(( ${#sdks} )) || sdks=(iphoneos iphonesimulator)

"$ROOT/scripts/fetch-vendor.sh" >/dev/null

SCI=$NPP/scintilla
LEX=$NPP/lexilla
UCD=$NPP/PowerEditor/src/uchardet
COCOA=$SCI/cocoa

# Same hardening as the Mac build (MAC-64).
HARDEN=(-fstack-protector-strong -D_LIBCPP_HARDENING_MODE=_LIBCPP_HARDENING_MODE_FAST -ftrivial-auto-var-init=zero)

echo "== generated sources ($GEN)"
mkdir -p "$GEN" "$OUT/include"
# PlatCocoa.h without AppKit: Cocoa.h becomes the shim, and the NSMenu subclass it declares goes (the
# UIKit backend has no context menu class of that kind).
perl -0pe 's/#include <Cocoa\/Cocoa.h>/#include "IOSCocoaShim.h"/; s/\@interface ScintillaContextMenu.*?\@end\r?\n//s' \
  "$COCOA/PlatCocoa.h" > "$GEN/PlatCocoa.h"
grep -q IOSCocoaShim "$GEN/PlatCocoa.h" && ! grep -q ScintillaContextMenu "$GEN/PlatCocoa.h" \
  || { echo "PlatCocoa.h did not convert" >&2; exit 1; }
perl -pe 's/#include <Cocoa\/Cocoa.h>/#include "IOSCocoaShim.h"/' "$COCOA/QuartzTextLayout.h" > "$GEN/QuartzTextLayout.h"
cp "$COCOA"/{QuartzTextStyle.h,QuartzTextStyleAttribute.h,DictionaryForCF.h} "$GEN/"
# The drawing half of PlatCocoa.mm: everything before the Window section. The AppKit view headers it
# imports are replaced by the two headers it needs from them, Scintilla.h and DBCS.h. iPhones draw at
# 3 device pixels per point, while upstream's assertion allows only 1 and 2.
perl -ne 'last if /^\/\/-+ Window -+/;
  s/#import "ScintillaView\.h"/#import "Scintilla.h"/; s/#import "ScintillaCocoa\.h"/#include "DBCS.h"/;
  s/#import <Foundation\/NSGeometry.h>/#import "IOSCocoaShim.h"/;
  s/assert\(devicePixels == 1 \|\| devicePixels == 2\);/assert(devicePixels >= 1 \&\& devicePixels <= 3);/; print' \
  "$COCOA/PlatCocoa.mm" > "$GEN/PlatIOSSurface.mm"
grep -q "Surface::Allocate" "$GEN/PlatIOSSurface.mm" && ! grep -q "Window::" "$GEN/PlatIOSSurface.mm" \
  || { echo "PlatCocoa.mm did not split at its Window section" >&2; exit 1; }
grep -q "devicePixels <= 3" "$GEN/PlatIOSSurface.mm" || { echo "PlatCocoa.mm pixel assertion not patched" >&2; exit 1; }

cp "$SCI"/include/{ILoader.h,ILexer.h,Sci_Position.h,ScintillaTypes.h,ScintillaMessages.h,ScintillaStructures.h,ScintillaCall.h,BoostRegexSearch.h} "$OUT/include/"
cp "$SCI/include/Scintilla.h" "$OUT/include/Scintilla.h"
# upstream appended an unguarded C++ block to Scintilla.h; Swift imports it as C (see build-deps.sh).
if ! grep -q "Inkpad++: C++-only" "$OUT/include/Scintilla.h"; then
  perl -0pi -e 's/(#include <vector>\r?\n.*?SearchResultMarkingLine \*_markings;\r?\n\};\r?\n)/\/* Inkpad++: C++-only *\/\n#ifdef __cplusplus\n$1#endif\n/s' "$OUT/include/Scintilla.h"
  grep -q "Inkpad++: C++-only" "$OUT/include/Scintilla.h" || { echo "failed to guard the C++ block in Scintilla.h" >&2; exit 1; }
fi
cp "$LEX/include/Lexilla.h" "$LEX/include/SciLexer.h" "$UCD/uchardet.h" "$OUT/include/"

# LexUser.cxx includes <windows.h>; the only thing it needs from the MSVC world is _itoa.
mkdir -p "$OBJ/shim"
cat > "$OBJ/shim/windows.h" <<'EOF'
#pragma once
static inline char *_itoa(int value, char *buf, int radix) {
	char tmp[33]; int i = 0; unsigned v = (radix == 10 && value < 0) ? -(unsigned)value : (unsigned)value;
	do { int d = v % radix; tmp[i++] = (char)(d < 10 ? '0' + d : 'a' + d - 10); v /= radix; } while (v);
	char *p = buf; if (radix == 10 && value < 0) *p++ = '-';
	while (i) *p++ = tmp[--i];
	*p = 0; return buf;
}
EOF

# MAC-65: lexers with fuzzing-found bugs compile from patched copies, as on the Mac.
PATCHED=$GEN/lexilla-patched
rm -rf "$PATCHED"; mkdir -p "$PATCHED"
patched_names=()
for patch in "$ROOT"/scripts/deps/lexer-patches/*.sh(N); do
  name=${${patch:t}%%-*}
  [[ -f $PATCHED/$name.cxx ]] || { cp "$LEX/lexers/$name.cxx" "$PATCHED/$name.cxx"; patched_names+=$name; }
  sh "$patch" "$PATCHED/$name.cxx"
done
lex_srcs=()
for src in "$LEX"/lexers/*.cxx(N); do
  (( ${patched_names[(Ie)${src:t:r}]} )) || lex_srcs+=$src
done
lex_srcs+=("$PATCHED"/*.cxx(N) "$LEX"/lexlib/*.cxx(N) "$LEX/src/Lexilla.cxx")

# compile <obj-dir> <flags...> -- <sources...>: parallel, only what changed; prints nothing.
# Objects are named <parent-dir>_<file>.o so equal names in different folders stay apart.
compile() {
  local dir=$1; shift
  local -a flags=() pairs=()
  while [[ $1 != -- ]]; do flags+=$1; shift; done; shift
  mkdir -p "$dir"
  local src o
  for src in "$@"; do
    o=$dir/${src:h:t}_${src:t:r}.o
    [[ -f $o && ! $src -nt $o ]] || pairs+=("$src" "$o")
  done
  (( ${#pairs} )) || return 0
  export IOS_FLAGS="${flags[*]}"
  print -rN -- $pairs | xargs -0 -n2 -P"${BUILD_JOBS:-$(sysctl -n hw.ncpu)}" sh -c 'xcrun clang++ $IOS_FLAGS -c "$1" -o "$2"' _
}
objects() {  # objects <obj-dir> <sources...>
  local dir=$1; shift
  local src
  for src in "$@"; do print -r -- "$dir/${src:h:t}_${src:t:r}.o"; done
}

# Copies of the regex engine with a time limit for each search (#21).
REGEX=$GEN/boostregex-patched
"$ROOT/scripts/patched-regex.sh" "$NPP/boostregex" "$REGEX"

for sdk in $sdks; do
  case $sdk in
    iphoneos) target=arm64-apple-ios$MIN_IOS ;;
    iphonesimulator) target=arm64-apple-ios$MIN_IOS-simulator ;;
    *) echo "unknown SDK $sdk" >&2; exit 2 ;;
  esac
  sysroot=$(xcrun --sdk $sdk --show-sdk-path)
  base=(-target $target -isysroot $sysroot -std=c++17 -O2 -fPIC -DNDEBUG $HARDEN -Wno-deprecated-declarations)
  mkdir -p "$OUT/$sdk"

  echo "== $sdk: libscintilla.a (core, Boost regex, Core Text surface)"
  sci_srcs=("$SCI"/src/*.cxx "$REGEX"/{BoostRegExSearch,UTF8DocumentIterator}.cxx)
  compile "$OBJ/$sdk/scintilla" $base -DSCI_LEXER -DSCI_OWNREGEX -DBOOST_REGEX_STANDALONE \
    -I"$SCI/include" -I"$SCI/src" -I"$REGEX" -I"$NPP/boostregex" -- $sci_srcs
  # The surface is Objective-C++ with ARC, like the rest of the Cocoa backend.
  compile "$OBJ/$sdk/surface" $base -x objective-c++ -fobjc-arc -I"$GEN" -I"$ROOT/iOS/Engine" \
    -I"$SCI/include" -I"$SCI/src" -- "$GEN/PlatIOSSurface.mm"
  compile "$OBJ/$sdk/locale" $base -DSCI_OWNREGEX -DBOOST_REGEX_STANDALONE -I"$SCI/include" -I"$SCI/src" \
    -I"$NPP/boostregex" -- "$ROOT/scripts/deps/BoostRegexLocale.cxx"
  sci_objs=(${(f)"$(objects "$OBJ/$sdk/scintilla" $sci_srcs)"} ${(f)"$(objects "$OBJ/$sdk/surface" "$GEN/PlatIOSSurface.mm")"})
  rm -f "$OUT/$sdk/libscintilla.a"
  xcrun libtool -static -o "$OUT/$sdk/libscintilla.a" $sci_objs
  symbols=$(nm -C "$OUT/$sdk/libscintilla.a" 2>/dev/null)
  [[ $symbols == *BoostRegexSearch* ]] || { echo "libscintilla.a lacks upstream's Boost regex engine" >&2; exit 1; }
  [[ $symbols == *RegexDeadline* ]] || { echo "libscintilla.a lacks the time limit for regex searches" >&2; exit 1; }
  cp "$OBJ/$sdk/locale/deps_BoostRegexLocale.o" "$OUT/$sdk/BoostRegexLocale.o"

  echo "== $sdk: liblexilla.a"
  compile "$OBJ/$sdk/lexilla" $base -I"$LEX/include" -I"$LEX/lexlib" -I"$SCI/include" -I"$OBJ/shim" -- $lex_srcs
  rm -f "$OUT/$sdk/liblexilla.a"
  xcrun libtool -static -o "$OUT/$sdk/liblexilla.a" ${(f)"$(objects "$OBJ/$sdk/lexilla" $lex_srcs)"}

  echo "== $sdk: libuchardet.a"
  ucd_srcs=("$UCD"/*.cpp(N))
  compile "$OBJ/$sdk/uchardet" $base -- $ucd_srcs
  rm -f "$OUT/$sdk/libuchardet.a"
  xcrun libtool -static -o "$OUT/$sdk/libuchardet.a" ${(f)"$(objects "$OBJ/$sdk/uchardet" $ucd_srcs)"}
done

echo "== done: $OUT"
ls -1 "$OUT"/*
