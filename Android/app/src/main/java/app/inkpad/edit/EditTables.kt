package app.inkpad.edit

import androidx.annotation.StringRes
import app.inkpad.R
import app.inkpad.commands.Shortcut
import app.inkpad.engine.ScintillaView

/**
 * The Edit menu's command tables and what each tag does, by the tags of the Mac's menu items, so that recorded macros
 * ("lineOperation:" tag 33) play the same everywhere. The keys are Linux's.
 */
object EditTables {
    class Entry(val tag: Int, @StringRes val title: Int, val shortcut: Shortcut? = null)

    private val enter = "\r"

    /** Line Operations, with null for a divider. */
    val lineOperations: List<Entry?> = listOf(
        Entry(1, R.string.edit_line_duplicate, Shortcut.ctrl("d")),
        Entry(2, R.string.edit_line_remove_duplicates),
        Entry(3, R.string.edit_line_remove_consecutive),
        Entry(4, R.string.edit_line_split, Shortcut.ctrl("i")),
        Entry(5, R.string.edit_line_join, Shortcut.ctrl("j")),
        Entry(6, R.string.edit_line_move_up, Shortcut.ctrl(Shortcut.UP, shift = true)),
        Entry(7, R.string.edit_line_move_down, Shortcut.ctrl(Shortcut.DOWN, shift = true)),
        Entry(8, R.string.edit_line_remove_empty),
        Entry(9, R.string.edit_line_remove_blank),
        Entry(10, R.string.edit_line_blank_above, Shortcut.ctrl(enter, alt = true)),
        Entry(11, R.string.edit_line_blank_below, Shortcut.ctrl(enter, shift = true, alt = true)),
        null,
        Entry(20, R.string.edit_line_reverse),
        Entry(21, R.string.edit_line_randomize),
        null,
        Entry(30, R.string.edit_sort_lex_ascending),
        Entry(31, R.string.edit_sort_case_ascending),
        Entry(32, R.string.edit_sort_locale_ascending),
        Entry(33, R.string.edit_sort_integers_ascending),
        Entry(34, R.string.edit_sort_comma_ascending),
        Entry(35, R.string.edit_sort_dot_ascending),
        Entry(36, R.string.edit_sort_length_ascending),
        null,
        Entry(40, R.string.edit_sort_lex_descending),
        Entry(41, R.string.edit_sort_case_descending),
        Entry(42, R.string.edit_sort_locale_descending),
        Entry(43, R.string.edit_sort_integers_descending),
        Entry(44, R.string.edit_sort_comma_descending),
        Entry(45, R.string.edit_sort_dot_descending),
        Entry(46, R.string.edit_sort_length_descending),
    )

    val blankOperations = listOf(
        Entry(1, R.string.edit_blank_trim_trailing),
        Entry(2, R.string.edit_blank_trim_leading),
        Entry(3, R.string.edit_blank_trim_both),
        Entry(4, R.string.edit_blank_eol_to_space),
        Entry(5, R.string.edit_blank_trim_eol),
        Entry(6, R.string.edit_blank_tab_to_space),
        Entry(7, R.string.edit_blank_space_to_tab_all),
        Entry(8, R.string.edit_blank_space_to_tab_leading),
    )

    val comments = listOf(
        Entry(0, R.string.edit_comment_toggle, Shortcut.ctrl("q")),
        Entry(1, R.string.edit_comment_line, Shortcut.ctrl("k")),
        Entry(2, R.string.edit_uncomment_line, Shortcut.ctrl("k", shift = true)),
        Entry(3, R.string.edit_comment_block, Shortcut.ctrl("q", shift = true)),
        Entry(4, R.string.edit_uncomment_block),
    )

    val cases = listOf(
        Entry(0, R.string.edit_case_upper, Shortcut.ctrl("u", shift = true)),
        Entry(1, R.string.edit_case_lower, Shortcut.ctrl("u")),
        Entry(2, R.string.edit_case_proper, Shortcut.alt("u")),
        Entry(3, R.string.edit_case_proper_blend, Shortcut.alt("u", shift = true)),
        Entry(4, R.string.edit_case_sentence, Shortcut.ctrl("u", alt = true)),
        Entry(5, R.string.edit_case_sentence_blend, Shortcut.ctrl("u", shift = true, alt = true)),
        Entry(6, R.string.edit_case_invert),
        Entry(7, R.string.edit_case_random),
    )

    val copy: List<Entry?> = listOf(
        Entry(ClipboardTexts.PATH, R.string.edit_copy_path),
        Entry(ClipboardTexts.NAME, R.string.edit_copy_name),
        Entry(ClipboardTexts.FOLDER, R.string.edit_copy_folder),
        null,
        Entry(ClipboardTexts.ALL_NAMES, R.string.edit_copy_all_names),
        Entry(ClipboardTexts.ALL_PATHS, R.string.edit_copy_all_paths),
    )

    val readOnly = listOf(
        Entry(0, R.string.edit_read_only_current),
        Entry(1, R.string.edit_read_only_all),
        Entry(2, R.string.edit_read_only_clear),
    )

    /** A sort that cannot read its lines throws [SortException], changing nothing. */
    fun lineOperation(tag: Int, editor: ScintillaView) {
        val ops = LineOperations(editor)
        when (tag) {
            1 -> ops.duplicateLine()
            2 -> ops.removeDuplicateLines()
            3 -> ops.removeConsecutiveDuplicateLines()
            4 -> ops.splitLines()
            5 -> ops.joinLines()
            6 -> ops.moveLines(up = true)
            7 -> ops.moveLines(up = false)
            8 -> ops.removeEmptyLines(includingBlank = false)
            9 -> ops.removeEmptyLines(includingBlank = true)
            10 -> ops.insertBlankLine(above = true)
            11 -> ops.insertBlankLine(above = false)
            20 -> ops.sortLines(SortKind.REVERSE)
            21 -> ops.sortLines(SortKind.RANDOMIZE)
            in 30..36, in 40..46 -> ops.sortLines(SortKind.entries[(tag - 30) % 10], descending = tag >= 40)
        }
    }

    fun blankOperation(tag: Int, editor: ScintillaView) {
        val ops = LineOperations(editor)
        when (tag) {
            1 -> ops.trim(Trim.TRAILING)
            2 -> ops.trim(Trim.LEADING)
            3 -> ops.trim(Trim.BOTH)
            4 -> ops.eolToSpace()
            5 -> ops.trimAndEolToSpace()
            6 -> ops.convertTabs(TabConversion.TAB_TO_SPACE)
            7 -> ops.convertTabs(TabConversion.SPACE_TO_TAB_ALL)
            8 -> ops.convertTabs(TabConversion.SPACE_TO_TAB_LEADING)
        }
    }

    fun comment(tag: Int, editor: ScintillaView, tokens: CommentTokens, language: String) {
        val commands = EditCommands(editor)
        when (tag) {
            0 -> commands.lineComment(CommentMode.TOGGLE, tokens, language)
            1 -> commands.lineComment(CommentMode.COMMENT, tokens, language)
            2 -> commands.lineComment(CommentMode.UNCOMMENT, tokens, language)
            3 -> commands.blockComment(tokens, language)
            4 -> commands.blockUncomment(tokens, language)
        }
    }
}
