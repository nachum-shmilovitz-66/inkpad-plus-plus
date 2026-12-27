package app.inkpad.edit

import app.inkpad.app.MemoryValues
import app.inkpad.edit.ColumnEditorSettings.Format
import app.inkpad.edit.ColumnEditorSettings.Leading
import app.inkpad.edit.ColumnEditorSettings.Mode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CaseConversionTest {
    @Test fun conversions() {
        assertEquals("STRAßE É", CaseConversion.UPPER.apply("straße é"))
        assertEquals("abc é", CaseConversion.LOWER.apply("ABC É"))
        assertEquals("AbC 1", CaseConversion.INVERT.apply("aBc 1"))
        assertEquals("Hello World-Wide Don't 3d O'neil", CaseConversion.PROPER.apply("hello wORLD-wide don't 3d o'neil"))
        assertEquals("IPHONE X", CaseConversion.PROPER_BLEND.apply("iPHONE x"))
        assertEquals(
            "Hello. How are you? I am fine. Pi is 3.14 ok",
            CaseConversion.SENTENCE.apply("hELLO. how are you? i am fine. pi is 3.14 ok"),
        )
        assertEquals("HELLO wORLD. TEST", CaseConversion.SENTENCE_BLEND.apply("hELLO wORLD. tEST"))
        assertEquals("One\n\nTwo\nthree", CaseConversion.SENTENCE.apply("one\n\ntwo\nthree"))
        assertEquals("abcdefghij", CaseConversion.RANDOM.apply("abcdefghij").lowercase())
    }

    @Test fun bytesThatAreNotUtf8StayAsTheyAre() {
        val mixed = byteArrayOf('a'.code.toByte(), 0xFF.toByte(), 0xC3.toByte(), 'b'.code.toByte(), 0, 0xF0.toByte(), 0x9F.toByte())
        val upper = byteArrayOf('A'.code.toByte(), 0xFF.toByte(), 0xC3.toByte(), 'B'.code.toByte(), 0, 0xF0.toByte(), 0x9F.toByte())
        assertArrayEquals(upper, CaseConversion.UPPER.apply(mixed))
        assertEquals("😀 Ω", CaseConversion.UPPER.apply("😀 ω"))
    }
}

class ColumnEditorLogicTest {
    private fun numbers(initial: Long, increase: Long, repeat: Long = 0, format: Format = Format.DEC, leading: Leading = Leading.NONE) =
        ColumnEditorSettings(initial = initial, increase = increase, repeatCount = repeat, format = format, leading = leading)

    @Test fun sequences() {
        assertEquals(listOf(1L, 3, 5, 7, 9), ColumnEditor.numbers(5, 1, 2, 0))
        assertEquals(listOf(0L, 0, 1, 1, 2), ColumnEditor.numbers(5, 0, 1, 2))
        assertEquals(listOf(7L, 7, 7), ColumnEditor.numbers(3, 7, 0, 1))
    }

    @Test fun paddingAndFormats() {
        assertEquals(listOf("08", "09", "10"), ColumnEditor.numberStrings(3, numbers(8, 1, leading = Leading.ZEROS)))
        assertEquals(listOf(" 8", " 9", "10"), ColumnEditor.numberStrings(3, numbers(8, 1, leading = Leading.SPACES)))
        assertEquals(listOf("8 ", "9 ", "10"), ColumnEditor.numberStrings(3, numbers(8, 1)))
        assertEquals(listOf("9", "a", "b"), ColumnEditor.numberStrings(3, numbers(9, 1, format = Format.HEX)))
        assertEquals(listOf("A", "B"), ColumnEditor.numberStrings(2, numbers(10, 1, format = Format.HEX_UPPERCASE)))
        assertEquals(listOf("01", "10", "11"), ColumnEditor.numberStrings(3, numbers(1, 1, format = Format.BIN, leading = Leading.ZEROS)))
        assertEquals(listOf("7 ", "10"), ColumnEditor.numberStrings(2, numbers(7, 1, format = Format.OCT)))
    }

    @Test fun parsing() {
        assertEquals(255L, ColumnEditor.parse("ff", 16))
        assertEquals(0L, ColumnEditor.parse(" ", 10))
        assertNull(ColumnEditor.parse("9", 8))
        assertNull(ColumnEditor.parse("-1", 10))
    }

    @Test fun theFormChecksRewritesAndRemembers() {
        val values = MemoryValues()
        val form = ColumnEditorForm(values)
        form.initial = "abc"
        assertEquals("abc", form.invalid)
        assertFalse(form.canApply)
        assertNull(form.confirm())
        form.initial = "10"
        form.increase = "2"
        form.setFormat(Format.HEX_UPPERCASE)
        assertEquals("A", form.initial)
        form.setFormat(Format.BIN)
        assertEquals("1010", form.initial)
        assertEquals("10", form.increase)
        assertEquals(10L, form.confirm()!!.initial)
        assertEquals(Format.BIN, ColumnEditorSettings.load(values).format)
        form.change(form.settings.copy(mode = Mode.TEXT))
        assertFalse(form.canApply)
        form.change(form.settings.copy(text = "#"))
        assertTrue(form.canApply)
    }

    @Test fun settingsAreStoredWithTheMacsNames() {
        val values = MemoryValues()
        ColumnEditorSettings(format = Format.HEX_UPPERCASE).save(values)
        assertEquals(
            """{"mode":"number","text":"","initial":0,"increase":0,"repeatCount":0,"format":"hexUppercase","leading":"none"}""",
            values["ColumnEditor"],
        )
        values["ColumnEditor"] = "nonsense"
        assertEquals(ColumnEditorSettings(), ColumnEditorSettings.load(values))
    }
}

class ClipboardTextsTest {
    private val saved = NamedDocument("a.txt", "/storage/emulated/0/Documents")
    private val untitled = NamedDocument("new 1", null)

    @Test fun texts() {
        val all = listOf(untitled, saved)
        assertEquals("/storage/emulated/0/Documents/a.txt", ClipboardTexts.text(ClipboardTexts.PATH, saved, all))
        assertEquals("new 1", ClipboardTexts.text(ClipboardTexts.PATH, untitled, all))
        assertEquals("a.txt", ClipboardTexts.text(ClipboardTexts.NAME, saved, all))
        assertEquals("/storage/emulated/0/Documents", ClipboardTexts.text(ClipboardTexts.FOLDER, saved, all))
        assertNull(ClipboardTexts.text(ClipboardTexts.FOLDER, untitled, all))
        assertEquals("new 1\na.txt\n", ClipboardTexts.text(ClipboardTexts.ALL_NAMES, saved, all))
        assertEquals("new 1\n/storage/emulated/0/Documents/a.txt\n", ClipboardTexts.text(ClipboardTexts.ALL_PATHS, saved, all))
    }

    @Test fun theFolderComesFromTheAddressWhenItIsAPath() {
        val storage = "com.android.externalstorage.documents"
        fun folder(vararg segments: String) = ClipboardTexts.folder("content", storage, segments.toList())
        assertEquals("/storage/emulated/0/Documents/notes", folder("document", "primary:Documents/notes/a.txt"))
        assertEquals("/storage/emulated/0", folder("tree", "primary:", "document", "primary:a.txt"))
        assertEquals("/storage/1234-ABCD/x", folder("document", "1234-ABCD:x/a.txt"))
        assertEquals("/storage/emulated/0/Documents", folder("document", "home:a.txt"))
        assertNull(folder("document", "nocolon"))
        assertNull(ClipboardTexts.folder("content", "com.example.cloud", listOf("document", "abc:1")))
        assertEquals("/data/x", ClipboardTexts.folder("file", null, listOf("data", "x", "a.txt")))
    }
}
