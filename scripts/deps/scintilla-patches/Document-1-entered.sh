#!/bin/sh
# A document counts the changes it is in the middle of and refuses another one meanwhile. When memory ran out in one, upstream never
# counts back, and every later edit is ignored without a word. $1: a copy of Document.cxx; the counters now go back in a destructor.
perl -0pi -e '
sub expect { my ($what, $n, $expected) = @_; $n ||= 0; die "Document: $what: expected $expected, got $n\n" unless $n == $expected }
expect("place", s|(\nusing namespace Scintilla::Internal;\r?\n)|$1\nnamespace {\n/// Counts what goes on while it lives, also when that ends in an exception.\nclass Entered {\n\tint &count;\npublic:\n\texplicit Entered(int &count_) noexcept : count(count_) { count++; }\n\t~Entered() { count--; }\n\tEntered(const Entered &) = delete;\n\tEntered &operator=(const Entered &) = delete;\n};\n}\n|g, 1);
expect("modification in", s~\benteredModification\+\+;~const Entered entered(enteredModification);~g, 5);
expect("modification out", s~[\t ]*\benteredModification--;\r?\n~~g, 6);
expect("styling in", s~\benteredStyling\+\+;~const Entered entered(enteredStyling);~g, 2);
expect("styling out", s~[\t ]*\benteredStyling--;\r?\n~~g, 2);
' "$1"
