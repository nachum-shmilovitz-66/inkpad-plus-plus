package app.inkpad.core

import app.inkpad.generated.Sci

/**
 * What upstream's defineDocType and its set*Lexer helpers do for one language beyond creating
 * the lexer: which keyword lists go into which Scintilla keyword sets, the lexer properties, the
 * substyles, the embedded languages whose styles are painted too, and the styles filled to the
 * end of the line.
 */
data class LexerRecipe(
    /** Overrides LanguageInfo.lexer (PHP is lexed as HTML, not "phpscript"). */
    val lexer: String? = null,
    /** Keyword set index → words. Null means every keyword class 0…8 into the same set. */
    val keywordSets: Map<Int, Words>? = null,
    val properties: List<Pair<String, String>> = emptyList(),
    val substyles: List<Substyles> = emptyList(),
    /** Other stylers LexerTypes painted after the language's own (HTML's embedded languages). */
    val embeddedStyles: List<String> = emptyList(),
    val eolFilled: List<Int> = emptyList(),
    /** fold=1, fold.compact=0, fold.comment=1: what setLexer always sends (TCL sends nothing). */
    val commonFolding: Boolean = true,
) {
    /**
     * Where a keyword set's words come from: a keyword class (instre1 = 0 … type7 = 8,
     * substyle1 = 9 … substyle8 = 16) of a language (null = the document's own).
     */
    data class Words(val language: String?, val keywordClass: Int)

    /** One SCI_ALLOCATESUBSTYLES call: `count` substyles of `base`, whose identifiers are the words of consecutive classes. */
    data class Substyles(val base: Int, val count: Int, val language: String?, val firstClass: Int)

    /** All the properties to send, common ones first. */
    val allProperties: List<Pair<String, String>> get() = (if (commonFolding) common else emptyList()) + properties

    companion object {
        val common: List<Pair<String, String>> = listOf("fold" to "1", "fold.compact" to "0", "fold.comment" to "1")

        /** Indent guides look forward for these, both ways otherwise. */
        val lookForwardIndentGuides: Set<String> = setOf(
            "python", "coffeescript", "haskell", "c", "cpp", "objc", "cs", "java", "php", "javascript", "javascript.js",
            "makefile", "asn1", "gdscript",
        )

        /** Languages upstream shows without the fold margin. */
        val noFoldMargin: Set<String> = setOf("nfo", "batch", "normal", "makefile", "haskell", "smalltalk", "kix", "ada")

        fun recipe(language: String): LexerRecipe {
            special[language]?.let { return it }
            val sets = generic[language] ?: return LexerRecipe()
            return LexerRecipe(keywordSets = own(sets), properties = genericProperties[language].orEmpty())
        }

        private fun own(sets: Iterable<Int>): Map<Int, Words> = sets.associateWith { Words(null, it) }

        /** upstream's plain setLexer(…, LIST_n | …) calls: the keyword sets each one fills. */
        private val generic: Map<String, List<Int>> = mapOf(
            "css" to listOf(0, 1, 4, 6), "makefile" to emptyList(), "ini" to emptyList(), "props" to emptyList(),
            "sql" to listOf(0, 1, 4), "mssql" to (0..5).toList(), "vb" to listOf(0), "pascal" to listOf(0), "perl" to listOf(0),
            "batch" to listOf(0), "tex" to emptyList(), "nsis" to (0..3).toList(), "fortran" to (0..2).toList(),
            "fortran77" to (0..2).toList(), "lisp" to listOf(0, 1), "scheme" to listOf(0, 1), "asm" to (0..7).toList(),
            "diff" to emptyList(), "postscript" to (0..3).toList(), "ruby" to listOf(0), "smalltalk" to listOf(0),
            "vhdl" to (0..6).toList(), "kix" to (0..2).toList(), "autoit" to (0..6).toList(), "caml" to (0..2).toList(),
            "ada" to listOf(0), "verilog" to listOf(0, 1), "matlab" to listOf(0), "haskell" to listOf(0),
            "inno" to (0..5).toList(), "cmake" to (0..2).toList(), "yaml" to listOf(0), "cobol" to (0..2).toList(),
            "gui4cli" to (0..4).toList(), "d" to (0..6).toList(), "powershell" to (0..5).toList(), "r" to (0..2).toList(),
            "coffeescript" to (0..3).toList(), "baanc" to (0..8).toList(), "srec" to emptyList(), "ihex" to emptyList(),
            "tehex" to emptyList(), "asn1" to (0..3).toList(), "avs" to (0..5).toList(), "blitzbasic" to (0..3).toList(),
            "purebasic" to (0..3).toList(), "freebasic" to (0..3).toList(), "csound" to (0..2).toList(),
            "erlang" to (0..5).toList(), "escript" to (0..2).toList(), "forth" to (0..5).toList(), "latex" to emptyList(),
            "mmixal" to (0..2).toList(), "nim" to listOf(0), "nncrontab" to (0..2).toList(), "oscript" to (0..5).toList(),
            "rebol" to (0..6).toList(), "registry" to emptyList(), "rust" to (0..6).toList(), "spice" to (0..2).toList(),
            "txt2tags" to emptyList(), "visualprolog" to (0..3).toList(), "hollywood" to (0..3).toList(),
            "raku" to (0..6).toList(), "toml" to listOf(0), "sas" to (0..3).toList(), "errorlist" to emptyList(),
            "escseq" to emptyList(),
        )

        private val genericProperties: Map<String, List<Pair<String, String>>> = mapOf(
            "sql" to listOf("sql.backslash.escapes" to "1"),
            "pascal" to listOf("fold.preprocessor" to "1"),
            "asm" to listOf("fold.asm.syntax.based" to "1", "fold.asm.comment.multiline" to "1", "fold.asm.comment.explicit" to "1"),
            "autoit" to listOf("fold.preprocessor" to "1"),
            "verilog" to listOf("fold.preprocessor" to "1"),
            "baanc" to listOf(
                "lexer.baan.styling.within.preprocessor" to "1", "fold.preprocessor" to "1", "fold.baan.syntax.based" to "1",
                "fold.baan.keywords.based" to "1", "fold.baan.sections" to "1", "fold.baan.inner.level" to "1",
            ),
            "raku" to listOf("fold.raku.comment.multiline" to "1", "fold.raku.comment.pod" to "1"),
            "errorlist" to listOf("lexer.errorlist.value.separate" to "0", "lexer.errorlist.escape.sequences" to "1"),
            "escseq" to listOf("lexer.escseq.colour.text" to "1"),
        )

        /** setCppLexer: instre1, type1, cpp's type2 (Doxygen) and instre2; identifiers as substyles. */
        private fun cpp(doxygenFromCpp: Boolean = true, extra: List<Pair<String, String>> = emptyList()) = LexerRecipe(
            keywordSets = mapOf(
                0 to Words(null, 0), 1 to Words(null, 2), 2 to Words(if (doxygenFromCpp) "cpp" else null, 3), 3 to Words(null, 1),
            ),
            properties = listOf("fold.cpp.comment.explicit" to "0", "fold.preprocessor" to "1",
                "lexer.cpp.track.preprocessor" to "0") + extra,
            substyles = listOf(Substyles(Sci.SCE_C_IDENTIFIER, 8, null, 9)),
        )

        /**
         * setHTMLLexer + setEmbeddedJSLexer + setEmbeddedPhpLexer + setEmbeddedAspLexer, in that
         * order (the order fixes the substyle numbers the stylers expect: 192… for HTML, 200… JS,
         * 208… PHP, 216… VBScript).
         */
        private val html = LexerRecipe(
            lexer = "hypertext",
            keywordSets = mapOf(
                0 to Words("html", 0), 5 to Words("html", 1), 1 to Words("javascript", 0), 4 to Words("php", 0), 2 to Words("vb", 0),
            ),
            properties = listOf("asp.default.language" to "2", "fold.html" to "1", "fold.hypertext.comment" to "1"),
            substyles = listOf(
                Substyles(Sci.SCE_H_TAG, 4, "html", 9),
                Substyles(Sci.SCE_H_ATTRIBUTE, 4, "html", 13),
                Substyles(Sci.SCE_HJ_WORD, 8, "javascript", 9),
                Substyles(Sci.SCE_HPHP_WORD, 8, "php", 9),
                Substyles(Sci.SCE_HB_WORD, 8, "asp", 9),
            ),
            embeddedStyles = listOf("html", "javascript", "php", "asp"),
            eolFilled = listOf(
                Sci.SCE_HJ_DEFAULT, Sci.SCE_HJ_COMMENT, Sci.SCE_HJ_COMMENTDOC, Sci.SCE_HJ_TEMPLATELITERAL,
                Sci.SCE_HJA_TEMPLATELITERAL, Sci.SCE_HPHP_DEFAULT, Sci.SCE_HPHP_COMMENT, Sci.SCE_HBA_DEFAULT,
            ),
        )

        private val jsonSets = mapOf(0 to Words("json", 0), 1 to Words("json", 1))

        private val special: Map<String, LexerRecipe> = mapOf(
            "c" to cpp(), "cpp" to cpp(), "java" to cpp(), "cs" to cpp(), "actionscript" to cpp(), "swift" to cpp(),
            "rc" to cpp(doxygenFromCpp = false),
            "go" to cpp(extra = listOf("lexer.cpp.backquoted.strings" to "1")),
            "javascript.js" to cpp(extra = listOf("lexer.cpp.backquoted.strings" to "2")),
            "javascript" to cpp(extra = listOf("lexer.cpp.backquoted.strings" to "2")),
            // setTypeScriptLexer fills sets 0–2 only.
            "typescript" to cpp(extra = listOf("lexer.cpp.backquoted.strings" to "1")).let { it.copy(keywordSets = it.keywordSets!! - 3) },
            "objc" to LexerRecipe(
                keywordSets = mapOf(
                    0 to Words(null, 0), 1 to Words(null, 2), 2 to Words("cpp", 3), 3 to Words(null, 1), 4 to Words(null, 3),
                ),
                properties = listOf("fold.cpp.comment.explicit" to "0", "fold.preprocessor" to "1"),
            ),
            "tcl" to LexerRecipe(
                keywordSets = listOf(0, 2, 1, 3, 4, 5, 6, 7, 8).withIndex().associate { (set, cls) -> set to Words(null, cls) },
                commonFolding = false,
            ),
            "json" to LexerRecipe(keywordSets = jsonSets, properties = listOf("lexer.json.escape.sequence" to "1")),
            "json5" to LexerRecipe(
                keywordSets = jsonSets,
                properties = listOf("lexer.json.escape.sequence" to "1", "lexer.json.allow.comments" to "1"),
                embeddedStyles = listOf("json"),
            ),
            "xml" to LexerRecipe(
                keywordSets = mapOf(5 to Words("xml", 0)),
                properties = listOf("lexer.xml.allow.scripts" to "0", "fold.html" to "1", "fold.hypertext.comment" to "1"),
                substyles = listOf(Substyles(Sci.SCE_H_ATTRIBUTE, 8, "xml", 9)),
            ),
            "html" to html, "php" to html, "asp" to html, "jsp" to html,
            "bash" to LexerRecipe(
                keywordSets = mapOf(0 to Words(null, 0)),
                substyles = listOf(Substyles(Sci.SCE_SH_IDENTIFIER, 4, null, 9), Substyles(Sci.SCE_SH_SCALAR, 4, null, 13)),
            ),
            "python" to LexerRecipe(
                keywordSets = own(listOf(0, 1)),
                properties = listOf("fold.quotes.python" to "1", "lexer.python.decorator.attributes" to "1",
                    "lexer.python.identifier.attributes" to "1"),
                substyles = listOf(Substyles(Sci.SCE_P_IDENTIFIER, 8, null, 9)),
            ),
            "gdscript" to LexerRecipe(
                keywordSets = own(listOf(0, 1)),
                properties = listOf("lexer.gdscript.keywords2.no.sub.identifiers" to "1", "lexer.gdscript.whinge.level" to "1"),
                substyles = listOf(Substyles(Sci.SCE_GD_IDENTIFIER, 8, null, 9)),
            ),
            "lua" to LexerRecipe(keywordSets = own(0..7), substyles = listOf(Substyles(Sci.SCE_LUA_IDENTIFIER, 4, null, 9))),
            "ini" to LexerRecipe(keywordSets = emptyMap(), eolFilled = listOf(Sci.SCE_PROPS_SECTION)),
            "props" to LexerRecipe(keywordSets = emptyMap(), eolFilled = listOf(Sci.SCE_PROPS_SECTION)),
            "ruby" to LexerRecipe(keywordSets = own(listOf(0)), eolFilled = listOf(Sci.SCE_RB_POD)),
            "csound" to LexerRecipe(keywordSets = own(0..2), eolFilled = listOf(Sci.SCE_CSOUND_STRINGEOL)),
            "baanc" to LexerRecipe(
                keywordSets = own(0..8), properties = genericProperties["baanc"].orEmpty(),
                eolFilled = listOf(Sci.SCE_BAAN_STRINGEOL),
            ),
        )
    }
}
