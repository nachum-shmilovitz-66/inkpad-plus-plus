#!/bin/sh
# Gives every regex search a time limit (see scripts/deps/RegexDeadline.h). $1: a folder with copies of upstream's
# BoostRegExSearch.cxx, UTF8DocumentIterator.{h,cxx} and AnsiDocumentIterator.h. Every change must apply exactly once.
set -e
cd "$1"
once='sub once { my ($what, $n) = @_; $n ||= 0; die "$ARGV: $what: expected 1 match, got $n\n" unless $n == 1 }'

perl -0pi -e "$once"'
once("include", s~#include "UTF8DocumentIterator\.h"~#include "RegexDeadline.h"\n$&~g);
once("search", s~_lastDirection = search\._direction;~$&\n\t\tconst RegexDeadline deadline(search._startPosition);~g);
once("catch", s~\tcatch\(regex_error& ex\)~\tcatch(const RegexTooSlow& ex)\n\t{\n\t\tg_exceptionMessage = ex.what();\n\t\treturn -3;\n\t}\n\n$&~g);
# The limits Boost itself has on the work and the memory of one search are no fault of the pattern: -3 too, where upstream
# says -2 (invalid).
once("limits", s~(regex_error& ex\)\s*\{.*?return )-2;~$1ex.code() == regex_constants::error_complexity || ex.code() == regex_constants::error_stack ? -3 : -2;~gs);
' BoostRegExSearch.cxx

perl -0pi -e "$once"'
once("include", s~#include "Position\.h"~$&\n#include "RegexDeadline.h"~g);
once("read", s~(operator \* \(\) const\s*\{)(\s*)(return m_character)~$1$2RegexDeadline::Step(m_pos);$2$3~g);
' UTF8DocumentIterator.h

perl -0pi -e "$once"'
once("forward", s~(operator \+\+ \(\)\s*\{)~$1\n\tRegexDeadline::Step(m_pos);~g);
once("back", s~(operator -- \(\)\s*\{)~$1\n\tRegexDeadline::Step(m_pos);~g);
' UTF8DocumentIterator.cxx

perl -0pi -e "$once"'
once("include", s~#include "Position\.h"~$&\n#include "RegexDeadline.h"~g);
once("read", s~(operator \* \(\) const\s*\{)~$1\n\t\tRegexDeadline::Step(m_pos);~g);
once("forward", s~(operator \+\+ \(\)\s*\{)~$1\n\t\tRegexDeadline::Step(m_pos);~g);
once("back", s~(operator -- \(\)\s*\{)~$1\n\t\tRegexDeadline::Step(m_pos);~g);
' AnsiDocumentIterator.h
