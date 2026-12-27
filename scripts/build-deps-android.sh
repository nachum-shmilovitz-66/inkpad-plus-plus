#!/bin/zsh
# Android counterpart of scripts/build-deps.sh (MAC-107): builds the editor engine the Android app
# links against, from the read-only upstream tree in vendor/, with the NDK:
#   build/android-deps/<abi>/libscintilla.a   Scintilla's portable core (src/) and upstream's Boost
#                                             regex engine (SCI_OWNREGEX), with the Unicode letters
#                                             facet of scripts/deps/BoostRegexLocale.cxx and the time
#                                             limit of scripts/deps/RegexDeadline.h
#   build/android-deps/<abi>/liblexilla.a     every Lexilla lexer, upstream's three extra ones, MAC-65 patches
#   build/android-deps/<abi>/libuchardet.a    upstream's charset detector (encoding detection)
#   build/android-deps/<abi>/inputs.sha256    what these were built from; the release script compares it
#   build/android-deps/include/               Scintilla.h, SciLexer.h ..., for the JNI layer
# The platform half (drawing on a Canvas, input, windows) is Inkpad's own: Android/app/src/main/cpp,
# built by Gradle. vendor/ stays pristine.
#
# Usage: scripts/build-deps-android.sh [--clean] [arm64-v8a|x86_64 ...]   (default: both)
#        scripts/build-deps-android.sh --inputs   prints the hash of what an engine is built from now
# JOBS=n limits the parallel compiler processes.
set -euo pipefail

ROOT=${0:A:h:h}

# This script (with the compiler's version and flags) and scripts/deps: the patches and vendor.lock, to which
# fetch-vendor.sh holds the upstream sources. The names count too, so a new patch or a removed one is seen.
inputs=$(cd "$ROOT" && find scripts/build-deps-android.sh scripts/deps -type f ! -name .DS_Store | LC_ALL=C sort |
  tr '\n' '\0' | xargs -0 shasum -a 256 | shasum -a 256 | cut -d' ' -f1)
if [[ ${1:-} == --inputs ]]; then echo "$inputs"; exit 0; fi

NPP=$ROOT/vendor/upstream
OUT=$ROOT/build/android-deps
OBJ=$ROOT/build/android-obj
API=28
NDK_VERSION=27.1.12297006   # as in Android/app/build.gradle.kts
SDK=${ANDROID_HOME:-$HOME/Library/Android/sdk}
BIN=$SDK/ndk/$NDK_VERSION/toolchains/llvm/prebuilt/darwin-x86_64/bin
[[ -x $BIN/clang++ ]] || { echo "NDK $NDK_VERSION is missing: install it with Android Studio's SDK Manager" >&2; exit 1; }

if [[ ${1:-} == --clean ]]; then rm -rf "$OUT" "$OBJ"; shift; fi
abis=("$@")
(( ${#abis} )) || abis=(arm64-v8a x86_64)

"$ROOT/scripts/fetch-vendor.sh" >/dev/null

SCI=$NPP/scintilla
LEX=$NPP/lexilla
UCD=$NPP/PowerEditor/src/uchardet

# Same hardening as the Mac build (MAC-64).
HARDEN=(-fstack-protector-strong -D_LIBCPP_HARDENING_MODE=_LIBCPP_HARDENING_MODE_FAST -ftrivial-auto-var-init=zero -D_FORTIFY_SOURCE=2)

mkdir -p "$OUT/include" "$OBJ/shim"
cp "$SCI"/include/{Scintilla.h,Sci_Position.h,ILexer.h,ILoader.h,ScintillaTypes.h,ScintillaMessages.h,ScintillaStructures.h,BoostRegexSearch.h} "$OUT/include/"
cp "$LEX/include/Lexilla.h" "$LEX/include/SciLexer.h" "$UCD/uchardet.h" "$OUT/include/"

# LexUser.cxx includes <windows.h>; the only thing it needs from the MSVC world is _itoa.
cat > "$OBJ/shim/windows.h" <<'SHIM'
#pragma once
static inline char *_itoa(int value, char *buf, int radix) {
	char tmp[33]; int i = 0; unsigned v = (radix == 10 && value < 0) ? -(unsigned)value : (unsigned)value;
	do { int d = v % radix; tmp[i++] = (char)(d < 10 ? '0' + d : 'a' + d - 10); v /= radix; } while (v);
	char *p = buf; if (radix == 10 && value < 0) *p++ = '-';
	while (i) *p++ = tmp[--i];
	*p = 0; return buf;
}
SHIM

# MAC-65: lexers with fuzzing-found bugs compile from patched copies, as on the Mac. A copy is only
# replaced when its content changes, so an unchanged one does not compile again.
PATCHED=$OBJ/lexilla-patched
mkdir -p "$PATCHED" "$OBJ/patching"
rm -f "$OBJ"/patching/*(N)
patched_names=()
for patch in "$ROOT"/scripts/deps/lexer-patches/*.sh(N); do
  name=${${patch:t}%%-*}
  [[ -f $OBJ/patching/$name.cxx ]] || { cp "$LEX/lexers/$name.cxx" "$OBJ/patching/$name.cxx"; patched_names+=$name; }
  sh "$patch" "$OBJ/patching/$name.cxx"
done
for copy in "$OBJ"/patching/*.cxx(N); do
  cmp -s "$copy" "$PATCHED/${copy:t}" || cp "$copy" "$PATCHED/${copy:t}"
done

# The regex engine's copies with the time limit, in one folder: they include each other by name.
REGEX=$OBJ/boostregex-patched
rm -rf "$OBJ/patching-regex"; mkdir -p "$REGEX" "$OBJ/patching-regex"
cp "$NPP"/boostregex/{BoostRegExSearch.cxx,UTF8DocumentIterator.cxx,UTF8DocumentIterator.h,AnsiDocumentIterator.h} "$OBJ/patching-regex/"
for patch in "$ROOT"/scripts/deps/regex-patches/*.sh; do sh "$patch" "$OBJ/patching-regex"; done
for copy in "$OBJ"/patching-regex/*; do
  cmp -s "$copy" "$REGEX/${copy:t}" || cp "$copy" "$REGEX/${copy:t}"
done

# The editor core's copies: scripts/deps/scintilla-patches, named after the file they change.
CORE=$OBJ/scintilla-patched
rm -rf "$OBJ/patching-core"; mkdir -p "$CORE" "$OBJ/patching-core"
core_names=()
for patch in "$ROOT"/scripts/deps/scintilla-patches/*.sh; do
  name=${${patch:t}%%-*}
  [[ -f $OBJ/patching-core/$name.cxx ]] || { cp "$SCI/src/$name.cxx" "$OBJ/patching-core/$name.cxx"; core_names+=$name; }
  sh "$patch" "$OBJ/patching-core/$name.cxx"
done
for copy in "$OBJ"/patching-core/*.cxx; do
  cmp -s "$copy" "$CORE/${copy:t}" || cp "$copy" "$CORE/${copy:t}"
done

lex_srcs=()
for src in "$LEX"/lexers/*.cxx(N); do
  (( ${patched_names[(Ie)${src:t:r}]} )) || lex_srcs+=$src
done
for name in $patched_names; do lex_srcs+=$PATCHED/$name.cxx; done
lex_srcs+=("$LEX"/lexlib/*.cxx(N) "$LEX/src/Lexilla.cxx")

# compile <obj-dir> <flags...> -- <sources...>: parallel, only what changed.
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
  export CXX_COMMAND="$BIN/clang++ ${flags[*]}"
  print -rN -- $pairs | xargs -0 -n2 -P"${JOBS:-$(sysctl -n hw.ncpu)}" sh -c '$CXX_COMMAND -c "$1" -o "$2"' _
}
archive() {  # archive <library> <obj-dir> <sources...>
  local library=$1 dir=$2; shift 2
  local -a objs=()
  local src
  for src in "$@"; do objs+=$dir/${src:h:t}_${src:t:r}.o; done
  rm -f "$library"
  "$BIN/llvm-ar" rcs "$library" $objs
}

for abi in $abis; do
  case $abi in
    arm64-v8a) target=aarch64-linux-android$API ;;
    x86_64) target=x86_64-linux-android$API ;;
    *) echo "unknown ABI $abi" >&2; exit 2 ;;
  esac
  # stdint.h first: upstream relies on the implicit includes of other compilers, as on Linux.
  base=(-target $target -std=c++17 -O2 -fPIC -fvisibility=hidden -DNDEBUG $HARDEN -include stdint.h -Wno-deprecated-declarations)
  mkdir -p "$OUT/$abi" "$OBJ/$abi"
  rm -f "$OUT/$abi/inputs.sha256"   # until the build is complete
  # Object files know their source only, not the headers and flags: other inputs compile everything again.
  if [[ $(cat "$OBJ/$abi/inputs.sha256" 2>/dev/null) != "$inputs" ]]; then
    rm -rf "$OBJ/$abi"; mkdir -p "$OBJ/$abi"
    echo "$inputs" > "$OBJ/$abi/inputs.sha256"
  fi

  echo "== $abi: libscintilla.a (core, Boost regex)"
  sci_srcs=()
  for src in "$SCI"/src/*.cxx; do
    (( ${core_names[(Ie)${src:t:r}]} )) || sci_srcs+=$src
  done
  for name in $core_names; do sci_srcs+=$CORE/$name.cxx; done
  sci_srcs+=("$REGEX"/{BoostRegExSearch,UTF8DocumentIterator}.cxx "$ROOT/scripts/deps/BoostRegexLocale.cxx")
  compile "$OBJ/$abi/scintilla" $base -DSCI_LEXER -DSCI_OWNREGEX -DBOOST_REGEX_STANDALONE \
    -I"$SCI/include" -I"$SCI/src" -I"$ROOT/scripts/deps" -I"$NPP/boostregex" -- $sci_srcs
  archive "$OUT/$abi/libscintilla.a" "$OBJ/$abi/scintilla" $sci_srcs

  echo "== $abi: liblexilla.a"
  compile "$OBJ/$abi/lexilla" $base -I"$LEX/include" -I"$LEX/lexlib" -I"$SCI/include" -I"$OBJ/shim" -- $lex_srcs
  archive "$OUT/$abi/liblexilla.a" "$OBJ/$abi/lexilla" $lex_srcs

  echo "== $abi: libuchardet.a"
  ucd_srcs=("$UCD"/*.cpp(N))
  compile "$OBJ/$abi/uchardet" $base -- $ucd_srcs
  archive "$OUT/$abi/libuchardet.a" "$OBJ/$abi/uchardet" $ucd_srcs

  symbols=$("$BIN/llvm-nm" -C "$OUT/$abi/libscintilla.a" 2>/dev/null)
  [[ $symbols == *BoostRegexSearch* ]] || { echo "libscintilla.a lacks upstream's Boost regex engine" >&2; exit 1; }
  [[ $symbols == *RegexDeadline* ]] || { echo "libscintilla.a lacks the time limit for regex searches" >&2; exit 1; }
  echo "$inputs" > "$OUT/$abi/inputs.sha256"
done

echo "== done: $OUT"
