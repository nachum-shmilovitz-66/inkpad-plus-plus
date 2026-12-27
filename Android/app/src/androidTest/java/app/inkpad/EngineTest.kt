package app.inkpad

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Picture
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.inputmethod.EditorInfo
import app.inkpad.core.CodePageCoding
import app.inkpad.core.SafeXml
import app.inkpad.core.SafeXmlException
import app.inkpad.core.StyleTheme
import app.inkpad.core.TextEncoding
import app.inkpad.core.TextFile
import app.inkpad.engine.Engine
import app.inkpad.engine.Uchardet
import app.inkpad.generated.Sci
import app.inkpad.generated.codePageTable
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.xml.sax.SAXException

/** The native engine on a device: text, lexers, search, drawing and the input method. */
class EngineTest {
    private fun EditorHost.find(pattern: String, flags: Int): String? {
        view.send(Sci.SCI_SETTARGETRANGE, 0, view.length)
        view.send(Sci.SCI_SETSEARCHFLAGS, flags)
        val at = view.send(Sci.SCI_SEARCHINTARGET, pattern.toByteArray().size.toLong(), pattern)
        return if (at < 0) null else view.text(at, view.send(Sci.SCI_GETTARGETEND))
    }

    @Test fun textIsKeptByteForByte() = editorTest {
        val bytes = ByteArray(256) { it.toByte() } + "שלום 😀\u0000end".toByteArray()
        view.setUtf8(bytes)
        assertArrayEquals(bytes, view.utf8())
    }

    @Test fun regularExpressionsAreBoosts() = editorTest {
        text = "abc שלום 123 foo-bar"
        assertEquals("Hebrew letters are word characters", "שלום", find("(?<= )\\w+(?= 1)", Sci.SCFIND_REGEXP))
        assertEquals("foo-bar", find("(?<first>fo+)-(\\w+)", Sci.SCFIND_REGEXP))
        assertEquals("ABC".lowercase(), find("ABC", 0))
        assertEquals(null, find("ABC", Sci.SCFIND_MATCHCASE))
    }

    @Test fun aSearchThatGetsNowhereGivesUp() = editorTest {
        text = "int x;" + " ".repeat(20_000) + "abc def"
        fun search(pattern: String): Long {
            view.send(Sci.SCI_SETTARGETRANGE, 0, view.length)
            view.send(Sci.SCI_SETSEARCHFLAGS, Sci.SCFIND_REGEXP)
            return view.send(Sci.SCI_SEARCHINTARGET, pattern.toByteArray().size.toLong(), pattern)
        }
        val start = System.nanoTime()
        assertEquals(-3L, search("(\\s*\\s*\\s*)*;;"))
        val millis = (System.nanoTime() - start) / 1_000_000
        assertTrue("$millis ms", millis in 900..3000)
        assertEquals("the next one has its own time", 20_006L, search("([a-z]+) ([a-z]+)$"))
        view.send(Sci.SCI_REPLACETARGETRE, 5L, "\\2 \\1")
        assertEquals("def abc", text.takeLast(7))
        assertEquals(-1L, search("nothing"))
    }

    /** A theme file from anywhere: its numbers go straight to the engine. */
    @Test fun aThemeCannotCrashTheEngine() = editorTest {
        text = "int x;"
        val styles = listOf(-1, 256, 20_000_000, Int.MIN_VALUE).joinToString("") {
            "<WordsStyle name=\"a\" styleID=\"$it\" fgColor=\"010203\" fontSize=\"9\" />"
        }
        val theme = StyleTheme(
            """<NotepadPlus><LexerStyles><LexerType name="cpp">$styles<WordsStyle name="b" styleID="11" fgColor="030201" fontSize="2000000000" />
</LexerType></LexerStyles><GlobalStyles>${styles.replace("WordsStyle", "WidgetStyle")}</GlobalStyles></NotepadPlus>""".toByteArray(),
        )
        styler.apply(data.catalog.language("cpp")!!, theme, view)
        assertEquals(0x010203L, view.send(Sci.SCI_STYLEGETFORE, 11L))
        picture()
    }

    @Test fun everyLanguageHasItsLexer() = editorTest {
        for (language in data.catalog.languages.values) {
            val name = styler.lexerName(language.info) ?: continue
            assertTrue("${language.info.name}: $name", view.setLexer(name))
        }
    }

    @Test fun cppIsColoured() = editorTest {
        text = "int main() { return 42; } // done\n"
        style("cpp")
        assertEquals(Sci.SCE_C_WORD2, styleAt(0))
        assertEquals(Sci.SCE_C_WORD, styleAt(text.indexOf("return").toLong()))
        assertEquals(Sci.SCE_C_NUMBER, styleAt(text.indexOf("42").toLong()))
        assertEquals(Sci.SCE_C_COMMENTLINE, styleAt(text.indexOf("//").toLong()))
    }

    @Test fun foldingHidesABlock() = editorTest {
        text = "void f()\n{\n\ta();\n\tb();\n}\n"
        style("cpp")
        view.send(Sci.SCI_TOGGLEFOLD, 1)
        assertEquals(0L, view.send(Sci.SCI_GETLINEVISIBLE, 2L))
        assertEquals(1L, view.send(Sci.SCI_GETLINEVISIBLE, 1L))
    }

    @Test fun widthsFollowTheText() = editorTest {
        val one = view.send(Sci.SCI_TEXTWIDTH, Sci.STYLE_DEFAULT.toLong(), "0")
        assertTrue("$one", one in 5..20)
        val forty = view.send(Sci.SCI_TEXTWIDTH, Sci.STYLE_DEFAULT.toLong(), "0".repeat(40))
        assertTrue("monospaced: $one, $forty", forty in (one - 1) * 40..(one + 1) * 40)
        assertEquals(
            "every i as wide as a W", view.send(Sci.SCI_TEXTWIDTH, Sci.STYLE_DEFAULT.toLong(), "WWWW"),
            view.send(Sci.SCI_TEXTWIDTH, Sci.STYLE_DEFAULT.toLong(), "iiii"),
        )
    }

    @Test fun drawsTextOnTheThemesBackground() = editorTest {
        val empty = picture()
        text = "Hello, world\n".repeat(5)
        val written = picture()
        val background = written.getPixel(written.width - 40, written.height / 2)
        assertEquals("opaque", 0xFF, background ushr 24)
        var changed = 0
        for (y in 0 until written.height step 2) for (x in 0 until written.width step 2) {
            if (written.getPixel(x, y) != empty.getPixel(x, y)) changed++
        }
        assertTrue("$changed", changed > 200)
    }

    @Test fun noGapsBetweenTheLinesBackgrounds() = editorTest {
        text = "\tint a;\n".repeat(60)
        style("cpp")
        for (extra in 0..3) {
            // At most of these heights the lines end between two pixels.
            view.send(Sci.SCI_SETEXTRADESCENT, extra)
            // Drawn by the graphics processor, as on the screen, over a colour the editor never uses.
            val recording = Picture()
            val canvas = recording.beginRecording(view.width, view.height)
            canvas.drawColor(Color.MAGENTA)
            view.draw(canvas)
            recording.endRecording()
            val picture = Bitmap.createBitmap(recording, view.width, view.height, Bitmap.Config.HARDWARE).copy(Bitmap.Config.ARGB_8888, false)
            // A column right of the text: only backgrounds, which are light in the default theme.
            val x = view.width - 60
            for (y in 0 until view.height) assertTrue("height +$extra at $x, $y", Color.green(picture.getPixel(x, y)) >= 245)
        }
    }

    @Test fun aLineWithHebrewStartsAtTheLeft() = editorTest {
        val left = view.send(Sci.SCI_POINTXFROMPOSITION, 0, 0L).toInt()
        val slashes = view.send(Sci.SCI_TEXTWIDTH, Sci.STYLE_DEFAULT.toLong(), "//").toInt()
        fun start(line: String): List<Int> {
            text = line
            val picture = picture()
            // Beside the caret, and the slashes only.
            val columns = ((left + 3) * density).toInt() until ((left + slashes) * density).toInt()
            return columns.map { picture.getPixel(it, (12 * density).toInt()) }
        }
        val alone = start("//")
        assertTrue(alone.toSet().size > 1)
        assertEquals(alone, start("// שלום"))
        assertEquals(alone, start("// שלום, hello"))
    }

    @Test fun drawsEveryKindOfMark() = editorTest {
        text = "\tif (a) {\r\n\t\tb();\r\n\t}\r\n"
        style("cpp")
        view.send(Sci.SCI_SETVIEWWS, Sci.SCWS_VISIBLEALWAYS)
        view.send(Sci.SCI_SETVIEWEOL, 1)
        view.send(Sci.SCI_MARKERADD, 1, 20)
        view.send(Sci.SCI_CALLTIPSHOW, 4, "a call tip")
        view.send(Sci.SCI_SETINDICATORCURRENT, 31)
        view.send(Sci.SCI_INDICATORFILLRANGE, 0, 6)
        for (style in 0..Sci.INDIC_POINT_TOP) {
            view.send(Sci.SCI_INDICSETSTYLE, 31, style)
            picture()
        }
        view.send(Sci.SCI_AUTOCSHOW, 0, "alpha beta gamma")
        val shown = picture()
        assertEquals(1L, view.send(Sci.SCI_AUTOCACTIVE))
        view.send(Sci.SCI_AUTOCCANCEL)
        assertTrue(!shown.sameAs(picture()))
        assertEquals("no error", 0L, view.send(Sci.SCI_GETSTATUS))
    }

    @Test fun scrollsAndKeepsTheCaretVisible() = editorTest {
        text = (1..500).joinToString("\n") { "line $it" }
        view.select(view.length, view.length)
        picture()
        assertTrue(view.send(Sci.SCI_GETFIRSTVISIBLELINE) > 400)
    }

    // region Input method

    private fun EditorHost.connection() = view.onCreateInputConnection(EditorInfo())

    @Test fun composingIsReplacedAndUndoneAsOne() = editorTest {
        text = "ab"
        view.select(1, 1)
        val keyboard = connection()
        keyboard.setComposingText("k", 1)
        keyboard.setComposingText("か", 1)
        assertEquals("aかb", text)
        keyboard.setComposingText("かん", 1)
        keyboard.commitText("漢", 1)
        assertEquals("a漢b", text)
        view.send(Sci.SCI_UNDO)
        assertEquals("ab", text)
    }

    @Test fun composingOverASelectionReplacesIt() = editorTest {
        text = "one two"
        view.select(0, 3)
        connection().setComposingText("x", 1)
        assertEquals("x two", text)
    }

    @Test fun finishedCompositionStays() = editorTest {
        val keyboard = connection()
        keyboard.setComposingText("word", 1)
        keyboard.finishComposingText()
        keyboard.commitText(" ", 1)
        assertEquals("word ", text)
    }

    @Test fun aComposingRegionIsReplaced() = editorTest {
        text = "😀 teh end"
        view.select(view.length, view.length)
        val keyboard = connection()
        keyboard.setComposingRegion(3, 6)
        keyboard.commitText("the", 1)
        assertEquals("😀 the end", text)
    }

    @Test fun theKeyboardSeesTheTextAroundTheCaret() = editorTest {
        text = "אב😀cd"
        view.select(view.position(4), view.position(4))
        val keyboard = connection()
        assertEquals("אב😀", keyboard.getTextBeforeCursor(100, 0).toString())
        assertEquals("cd", keyboard.getTextAfterCursor(100, 0).toString())
        assertEquals("😀", keyboard.getTextBeforeCursor(2, 0).toString())
        val extracted = keyboard.getExtractedText(null, 0)
        assertEquals(text, extracted.text.toString())
        assertEquals(4, extracted.selectionStart + extracted.startOffset)
    }

    @Test fun positionsConvertBothWaysAcrossLines() = editorTest {
        text = "aé\n😀b\r\nש"
        for (units in 0..text.length) {
            if (units == 4) continue   // the middle of a surrogate pair is no position
            assertEquals(units, view.units(view.position(units)))
        }
        assertEquals(view.length, view.position(1000))
        assertEquals(0L, view.position(-5))
    }

    @Test fun deletingAroundTheCaret() = editorTest {
        text = "ab😀cd"
        view.select(view.position(4), view.position(4))
        val keyboard = connection()
        keyboard.deleteSurroundingText(0, 1)
        assertEquals("ab😀d", text)
        keyboard.deleteSurroundingText(1, 0)
        assertEquals("Backspace takes the whole character", "abd", text)
        keyboard.deleteSurroundingText(10, 10)
        assertEquals("", text)
    }

    @Test fun returnAndPastedLinesTakeTheDocumentsLineEnding() = editorTest {
        view.send(Sci.SCI_SETEOLMODE, Sci.SC_EOL_CRLF)
        val keyboard = connection()
        keyboard.commitText("a", 1)
        keyboard.commitText("\n", 1)
        keyboard.commitText("b\nc", 1)
        assertEquals("a\r\nb\r\nc", text)
    }

    @Test fun typingInSeveralCarets() = editorTest {
        text = "1\n2\n"
        view.send(Sci.SCI_SETSELECTION, 0, 0)
        view.send(Sci.SCI_ADDSELECTION, 2, 2)
        connection().commitText("x", 1)
        assertEquals("x1\nx2\n", text)
    }

    @Test fun nothingIsTypedWhileInputIsOff() = editorTest {
        text = "a"
        view.takesInput = false
        connection().commitText("x", 1)
        view.onKeyDown(KeyEvent.KEYCODE_FORWARD_DEL, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_FORWARD_DEL))
        assertEquals("a", text)
    }

    @Test fun hardwareKeys() = editorTest {
        text = "one two"
        fun key(code: Int, meta: Int = 0) = view.onKeyDown(code, KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, 0, meta))
        key(KeyEvent.KEYCODE_MOVE_END)
        key(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON)
        assertEquals("two", view.text(view.selectionStart, view.selectionEnd))
        key(KeyEvent.KEYCODE_X)
        assertEquals("one x", text)
        key(KeyEvent.KEYCODE_Z, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON)
        assertEquals("one two", text)
        view.select(0, 4)
        key(KeyEvent.KEYCODE_CUT)
        assertEquals("two", text)
    }

    /** Google's keyboard takes Ctrl+Z from a hardware keyboard, and only moves the caret. */
    @Test fun controlKeysReachTheEditorBeforeTheKeyboard() = editorTest {
        val ctrl = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        fun early(code: Int, meta: Int = 0, action: Int = KeyEvent.ACTION_DOWN) =
            view.dispatchKeyEventPreIme(KeyEvent(0, 0, action, code, 0, meta))
        text = "hello"
        view.select(5, 5)
        view.commit("X")
        view.send(Sci.SCI_SETSAVEPOINT)
        assertTrue(early(KeyEvent.KEYCODE_Z, ctrl))
        assertEquals("hello", text)
        assertFalse(early(KeyEvent.KEYCODE_Z, ctrl, KeyEvent.ACTION_UP))
        assertEquals("hello", text)
        // The app's own keys, plain letters and AltGr go on to the others.
        assertFalse(early(KeyEvent.KEYCODE_S, ctrl))
        assertFalse(early(KeyEvent.KEYCODE_A))
        assertFalse(early(KeyEvent.KEYCODE_Z, ctrl or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON))
        view.takesInput = false
        assertFalse(early(KeyEvent.KEYCODE_Y, ctrl))
        view.takesInput = true
        assertEquals("hello", text)
    }

    @Test fun aReleasedEditorAnswersNothing() = onMain {
        val host = EditorHost()
        val keyboard = host.view.onCreateInputConnection(EditorInfo())
        host.view.release()
        host.view.release()
        assertEquals(0L, host.view.length)
        assertEquals(false, keyboard.commitText("x", 1))
        assertEquals("", keyboard.getTextBeforeCursor(5, 0).toString())
        host.picture()
        Unit
    }

    @Test fun aTextThatDoesNotFitLeavesAnEmptyDocument() = editorTest {
        text = "old"
        assertThrows(OutOfMemoryError::class.java) { view.setUtf8("new".toByteArray(), room = Long.MAX_VALUE) }
        assertEquals("", text)
        assertEquals("a new document, not the old one emptied", 0L, view.send(Sci.SCI_CANUNDO))
        assertEquals(Sci.SC_LINECHARACTERINDEX_UTF16, view.send(Sci.SCI_GETLINECHARACTERINDEX, 0))
        text = "שלום"
        assertTrue(view.onCreateInputConnection(EditorInfo()).commitText("x", 1))
        assertEquals("xשלום", text)
        picture()
    }

    @Test fun aReplacementThatDoesNotFitIsToldAndCanBeUndone() = editorTest {
        text = "one two"
        view.send(Sci.SCI_SETTARGETRANGE, 4, 7)
        view.send(Sci.SCI_SETTARGETSTARTVIRTUALSPACE, 1L shl 62)   // blanks the engine has to insert first
        assertThrows(OutOfMemoryError::class.java) { view.replaceTarget("2".toByteArray()) }
        view.send(Sci.SCI_UNDO)
        assertEquals("one two", text)
        view.send(Sci.SCI_SETTARGETRANGE, 4, 7)
        assertEquals(1L, view.replaceTarget("2".toByteArray()))
        assertEquals("one 2", text)
    }

    /** upstream refused every edit after one that ran out of memory. */
    @Test fun typingGoesOnAfterAnEditThatDidNotFit() = editorTest {
        text = "abc"
        view.send(Sci.SCI_SETSTATUS, Sci.SC_STATUS_OK)
        view.send(Sci.SCI_APPENDTEXT, 1L shl 62, "x")
        assertNotEquals(Sci.SC_STATUS_OK, view.send(Sci.SCI_GETSTATUS, 0))
        assertEquals("abc", text)
        view.send(Sci.SCI_APPENDTEXT, 1, "d")
        view.send(Sci.SCI_DELETERANGE, 0, 1)
        assertEquals("bcd", text)
        view.send(Sci.SCI_UNDO)
        view.send(Sci.SCI_UNDO)
        assertEquals("abc", text)
    }

    /** The gesture detector has a handler of its own, which still runs after the editor is gone. */
    @Test fun aLongPressAfterTheEditorWasReleased() {
        val view = onMain {
            val host = EditorHost()
            val now = SystemClock.uptimeMillis()
            fun touch(action: Int, at: Long) = MotionEvent.obtain(now, at, action, 200f, 200f, 0).let { host.view.dispatchTouchEvent(it) }
            touch(MotionEvent.ACTION_DOWN, now)
            host.view.apply { release() }
        }
        Thread.sleep(ViewConfiguration.getLongPressTimeout() + 300L)
        onMain { assertTrue(view.isReleased) }
    }

    @Test fun noCallNeedsAnEditor() = onMain {
        val bytes = "x".toByteArray()
        val state = FloatArray(7) { 5f }
        with(Engine) {
            assertEquals(0L, send(0, Sci.SCI_GETLENGTH, 0, 0))
            assertEquals(0L, sendBytes(0, Sci.SCI_ADDTEXT, 1, bytes))
            assertEquals(0L, sendKeyed(0, Sci.SCI_SETPROPERTY, bytes, bytes, 0))
            appendText(0, bytes)
            assertNull(textRange(0, 0, 1))
            assertEquals(0, readBytes(0, Sci.SCI_GETSELTEXT, 0).size)
            assertFalse(setLexer(0, "cpp".toByteArray()))
            defineMarkerImage(0, 1, 1, 1, ByteArray(4))
            resize(0, 1f, 1f)
            draw(0, Canvas())
            scrollTo(0, 1f, 1f)
            scrollState(0, state)
            touch(0, Engine.TOUCH_DOWN, 1f, 1f, 1, 0)
            assertFalse(key(0, 1, 0))
            insertText(0, bytes)
            pasteText(0, bytes)
            compose(0, bytes)
            commit(0, bytes)
            finishComposing(0)
            markForReplacement(0, 0, 1)
            assertEquals(0, composingLength(0))
            setFocus(0, true)
            tick(0, 0)
            assertFalse(idle(0))
            destroy(0)
        }
        assertEquals("left as it was", 35f, state.sum())
    }

    @Test fun textIsInsertedInsideTheDocumentOnly() = editorTest {
        text = "one\ntwo"
        for (position in listOf(8L, 1L shl 40, -2L)) view.send(Sci.SCI_INSERTTEXT, position, "x\n")
        assertEquals("one\ntwo", text)
        assertEquals(2L, view.send(Sci.SCI_GETLINECOUNT))
        view.send(Sci.SCI_INSERTTEXT, 7, "!")
        view.send(Sci.SCI_INSERTTEXT, -1, ">")
        assertEquals(">one\ntwo!", text)
    }

    // endregion
    // region Encodings and XML, which the device's own libraries do

    @Test fun everyCodePageIsKnownToTheDevice() {
        val missing = codePageTable.filterNot { CodePageCoding.isAvailable(it.codePage) }.map { it.codePage }
        assertEquals("OEM 720 is missing on every platform", emptyList<Int>(), missing - 720)
    }

    @Test fun hebrewInWindows1255IsDetected() {
        val text = "שלום לכולם, זהו קובץ בעברית שנשמר בקידוד ישן. ".repeat(20)
        val bytes = CodePageCoding.encode(text, 1255)!!
        val loaded = TextFile.decode(bytes, Uchardet)
        assertEquals(TextEncoding.CodePage(1255), loaded.encoding)
        assertEquals(text, String(loaded.utf8, Charsets.UTF_8))
        assertArrayEquals(bytes, TextFile.encode(loaded.utf8, loaded.encoding))
    }

    @Test fun xmlWithADoctypeIsRefused() {
        val xml = "<?xml version=\"1.0\"?><!DOCTYPE a [<!ENTITY b \"c\">]><a>&b;</a>"
        assertThrows(SafeXmlException::class.java) { SafeXml.parse(xml.toByteArray()) }
        assertNotNull(SafeXml.parse("<a b=\"1\"/>".toByteArray()))
    }

    @Test fun deeplyNestedXmlIsRefused() {
        fun nested(depth: Int) = ("<a>".repeat(depth) + "</a>".repeat(depth)).toByteArray()
        assertNotNull(SafeXml.parse(nested(100)))
        for (depth in listOf(101, 5_000, 200_000)) assertThrows(SAXException::class.java) { SafeXml.parse(nested(depth)) }
    }

    @Test fun theShippedThemeAndLanguagesLoad() = editorTest {
        assertTrue(data.theme.isLoaded)
        assertTrue("${data.catalog.languages.size}", data.catalog.languages.size > 80)
        assertNotEquals(0, view.send(Sci.SCI_STYLEGETSIZE, Sci.STYLE_DEFAULT))
    }

    // endregion
}
