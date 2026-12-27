#!/usr/bin/env bash
# Linux counterpart of scripts/build-deps.sh (MAC-91): builds the editor engine the Linux app links
# against, from the read-only upstream tree in vendor/, into build/linux-deps/<arch>/:
#   libscintilla.a   Scintilla's GTK3 backend + src/, with upstream's Boost regex engine (SCI_OWNREGEX)
#   liblexilla.a     every Lexilla lexer, upstream's three extra ones and the MAC-65 patched copies
#   libuchardet.a    upstream's copy of Mozilla's charset detector (encoding detection)
#   include/         Scintilla.h (C++ block guarded, as on the Mac), ScintillaWidget.h, Sci_Position.h,
#                    Lexilla.h, SciLexer.h, BoostRegexSearch.h, uchardet.h
#
# Runs on Linux (the Docker image in Linux/Dockerfile) with g++, make,
# pkg-config and libgtk-3-dev. The vendor tree must already be fetched (scripts/fetch-vendor.sh on
# the host; it is mounted into the container).
#
# Usage: scripts/build-deps-linux.sh [--clean]
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
NPP=$ROOT/vendor/upstream
ARCH=$(uname -m)
OUT=$ROOT/build/linux-deps/$ARCH
OBJ=$ROOT/build/linux-obj/$ARCH
JOBS=$(nproc)
CXX=${CXX:-clang++}   # the swift image ships clang (with libstdc++), not GCC
CC=${CC:-clang}

[[ ${1:-} == --clean ]] && rm -rf "$OUT" "$OBJ"
mkdir -p "$OUT/include" "$OBJ"/{scintilla,boostregex,lexilla,uchardet,shim}

[[ -f $NPP/scintilla/gtk/ScintillaGTK.cxx ]] || { echo "vendor/upstream is missing: run scripts/fetch-vendor.sh on the host" >&2; exit 1; }

# Same hardening as the Mac build (MAC-64); libstdc++ spells the bounds checks _GLIBCXX_ASSERTIONS.
HARDEN=(-fstack-protector-strong -D_GLIBCXX_ASSERTIONS -D_FORTIFY_SOURCE=2 -ftrivial-auto-var-init=zero)
GTK_CFLAGS=$(pkg-config --cflags gtk+-3.0)

# compile <obj-dir> <flags-var-name> <sources...>: parallel, only what changed. Prints the objects.
# It runs in a process substitution, whose failure bash does not see: callers check with need_objs.
compile() {
  local dir=$1 flagsvar=$2; shift 2
  local -a pairs=()
  local src o
  for src in "$@"; do
    o=$dir/$(basename "$(dirname "$src")")_$(basename "${src%.*}").o
    echo "$o"
    [[ -f $o && ! $src -nt $o ]] || pairs+=("$src" "$o")
  done
  ((${#pairs[@]})) || return 0
  export COMPILE_FLAGS=${!flagsvar} CXX CC
  printf '%s\0' "${pairs[@]}" | xargs -0 -n2 -P"$JOBS" sh -c '
    case "$1" in *.c) $CC $COMPILE_FLAGS -c "$1" -o "$2" ;; *) $CXX $COMPILE_FLAGS -c "$1" -o "$2" ;; esac' _ >&2
}

need_objs() {
  local o
  for o in "$@"; do [[ -f $o ]] || { echo "compile failed: $o" >&2; exit 1; }; done
}

echo "== libscintilla.a (GTK3, Boost regex)"
SCI=$NPP/scintilla
# Copies of the regex engine with a time limit for each search (#21).
REGEX=$OBJ/boostregex-patched
sh "$ROOT/scripts/patched-regex.sh" "$NPP/boostregex" "$REGEX"
SCIFLAGS="-include stdint.h -std=c++17 -O2 -fPIC -DNDEBUG ${HARDEN[*]} -DGTK -DSCI_LEXER -DSCI_OWNREGEX -DBOOST_REGEX_STANDALONE \
  -I$SCI/include -I$SCI/src -I$REGEX -I$NPP/boostregex $GTK_CFLAGS -Wno-deprecated-declarations"
# scintilla-marshal.c is C; the same flags minus the C++ ones.
mapfile -t sci_objs < <(compile "$OBJ/scintilla" SCIFLAGS \
  "$SCI"/src/*.cxx "$SCI"/gtk/{PlatGTK,ScintillaGTK,ScintillaGTKAccessible}.cxx \
  "$REGEX"/{BoostRegExSearch,UTF8DocumentIterator}.cxx)
MARSHAL=$OBJ/scintilla/gtk_scintilla-marshal.o
[[ -f $MARSHAL && ! $SCI/gtk/scintilla-marshal.c -nt $MARSHAL ]] || \
  $CC -include stdint.h -O2 -fPIC -DNDEBUG -DGTK $GTK_CFLAGS -I"$SCI/include" -c "$SCI/gtk/scintilla-marshal.c" -o "$MARSHAL"
need_objs "${sci_objs[@]}"
rm -f "$OUT/libscintilla.a"
ar rcs "$OUT/libscintilla.a" "${sci_objs[@]}" "$MARSHAL"
# Without SCI_OWNREGEX, Document.cxx would define its own CreateRegexSearch: check Boost's is the one.
# (nm's output is captured first: grep -q exiting early would fail the pipe under pipefail.)
symbols=$(nm -C "$OUT/libscintilla.a" 2>/dev/null)
[[ $symbols == *BoostRegexSearch* ]] || { echo "libscintilla.a lacks upstream's Boost regex engine" >&2; exit 1; }
[[ $symbols == *RegexDeadline* ]] || { echo "libscintilla.a lacks the time limit for regex searches" >&2; exit 1; }
# BoostRegexLocale.o is referenced by nothing (it only runs a static initializer), so it stays out of
# the archive: the app links it as an object of its own and the linker keeps it.
mapfile -t locale_obj < <(compile "$OBJ/scintilla" SCIFLAGS "$ROOT/scripts/deps/BoostRegexLocale.cxx")
need_objs "${locale_obj[@]}"
cp "${locale_obj[0]}" "$OUT/BoostRegexLocale.o"

cp "$SCI"/include/{ScintillaWidget.h,Sci_Position.h,ScintillaTypes.h,ScintillaMessages.h,BoostRegexSearch.h} "$OUT/include/" 2>/dev/null || true
cp "$SCI/include/Scintilla.h" "$OUT/include/Scintilla.h"
# upstream appended an unguarded C++ block to Scintilla.h; Swift imports it as C (see build-deps.sh).
if ! grep -q "Inkpad++: C++-only" "$OUT/include/Scintilla.h"; then
  perl -0pi -e 's/(#include <vector>\r?\n.*?SearchResultMarkingLine \*_markings;\r?\n\};\r?\n)/\/* Inkpad++: C++-only *\/\n#ifdef __cplusplus\n$1#endif\n/s' "$OUT/include/Scintilla.h"
  grep -q "Inkpad++: C++-only" "$OUT/include/Scintilla.h" || { echo "failed to guard the C++ block in Scintilla.h" >&2; exit 1; }
fi

echo "== liblexilla.a"
# On Linux the shim also brings strlen/strcmp, which LexUser.cxx gets through <windows.h> on Windows.
cat > "$OBJ/shim/windows.h" <<'EOF'
#pragma once
#include <string.h>
static inline char *_itoa(int value, char *buf, int radix) {
	char tmp[33]; int i = 0; unsigned v = (radix == 10 && value < 0) ? -(unsigned)value : (unsigned)value;
	do { int d = v % radix; tmp[i++] = (char)(d < 10 ? '0' + d : 'a' + d - 10); v /= radix; } while (v);
	char *p = buf; if (radix == 10 && value < 0) *p++ = '-';
	while (i) *p++ = tmp[--i];
	*p = 0; return buf;
}
EOF
LEX=$NPP/lexilla
LEXFLAGS="-include stdint.h -std=c++17 -O2 -fPIC -DNDEBUG ${HARDEN[*]} -I$LEX/include -I$LEX/lexlib -I$SCI/include -I$OBJ/shim -Wno-deprecated-declarations"
# MAC-65: the fuzzing-found lexer bugs are compiled from patched copies, as on the Mac.
PATCHED=$OBJ/lexilla-patched
rm -rf "$PATCHED"; mkdir -p "$PATCHED"
declare -A patched=()
for patch in "$ROOT"/scripts/deps/lexer-patches/*.sh; do
  [[ -e $patch ]] || continue
  name=$(basename "$patch"); name=${name%%-*}
  [[ -f $PATCHED/$name.cxx ]] || { cp "$LEX/lexers/$name.cxx" "$PATCHED/$name.cxx"; patched[$name]=1; }
  sh "$patch" "$PATCHED/$name.cxx"
done
lex_srcs=()
for src in "$LEX"/lexers/*.cxx; do
  name=$(basename "${src%.cxx}")
  [[ -n ${patched[$name]:-} ]] || lex_srcs+=("$src")
done
lex_srcs+=("$PATCHED"/*.cxx "$LEX"/lexlib/*.cxx "$LEX/src/Lexilla.cxx")
mapfile -t lex_objs < <(compile "$OBJ/lexilla" LEXFLAGS "${lex_srcs[@]}")
need_objs "${lex_objs[@]}"
rm -f "$OUT/liblexilla.a"
ar rcs "$OUT/liblexilla.a" "${lex_objs[@]}"
cp "$LEX/include/Lexilla.h" "$LEX/include/SciLexer.h" "$OUT/include/"

echo "== libuchardet.a"
UCD=$NPP/PowerEditor/src/uchardet
UCDFLAGS="-include stdint.h -std=c++17 -O2 -fPIC -DNDEBUG ${HARDEN[*]}"
mapfile -t ucd_objs < <(compile "$OBJ/uchardet" UCDFLAGS "$UCD"/*.cpp)
need_objs "${ucd_objs[@]}"
rm -f "$OUT/libuchardet.a"
ar rcs "$OUT/libuchardet.a" "${ucd_objs[@]}"
cp "$UCD/uchardet.h" "$OUT/include/"

echo "== done: $OUT"
ls -1 "$OUT" "$OUT/include"
