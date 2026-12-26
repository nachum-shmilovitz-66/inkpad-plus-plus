package app.inkpad.engine

import android.view.KeyEvent
import app.inkpad.generated.Sci
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineLogicTest {
    @Test fun codeFontsAndUnknownFontsAreMonospaced() {
        for (name in listOf("Menlo", "Courier New", "Consolas", "DejaVu Sans Mono", "", "No Such Font")) {
            assertEquals(name, "monospace", EditorFonts.family(name))
        }
    }

    @Test fun textFontsKeepTheirKind() {
        assertEquals("sans-serif", EditorFonts.family("Verdana"))
        assertEquals("sans-serif", EditorFonts.family(" ARIAL "))
        assertEquals("serif", EditorFonts.family("Times New Roman"))
        assertEquals("casual", EditorFonts.family("Comic Sans MS"))
    }

    @Test fun themeSizesAreScaledFromWindowsPoints() {
        assertEquals(13, EditorStyler.viewSize(10))
        assertEquals(16, EditorStyler.viewSize(12))
    }

    @Test fun editingKeysAreCommands() {
        assertEquals(Sci.SCK_BACK, KeyMap.command(KeyEvent.KEYCODE_DEL, ctrl = false, alt = false))
        assertEquals(Sci.SCK_DELETE, KeyMap.command(KeyEvent.KEYCODE_FORWARD_DEL, ctrl = false, alt = false))
        assertEquals(Sci.SCK_RETURN, KeyMap.command(KeyEvent.KEYCODE_NUMPAD_ENTER, ctrl = false, alt = false))
        assertEquals(Sci.SCK_LEFT, KeyMap.command(KeyEvent.KEYCODE_DPAD_LEFT, ctrl = true, alt = false))
    }

    @Test fun lettersAreCommandsOnlyWithControlAlone() {
        assertEquals('Z'.code, KeyMap.command(KeyEvent.KEYCODE_Z, ctrl = true, alt = false))
        assertNull(KeyMap.command(KeyEvent.KEYCODE_Z, ctrl = false, alt = false))
        assertNull("AltGr types a character", KeyMap.command(KeyEvent.KEYCODE_E, ctrl = true, alt = true))
    }

    @Test fun modifiersAreScintillas() {
        assertEquals(0, KeyMap.modifiers(shift = false, ctrl = false, alt = false))
        assertEquals(Sci.SCMOD_SHIFT or Sci.SCMOD_CTRL or Sci.SCMOD_ALT, KeyMap.modifiers(shift = true, ctrl = true, alt = true))
    }

    private fun ByteArray.pixel(size: Int, x: Int, y: Int): List<Int> = (0..3).map { this[(y * size + x) * 4 + it].toInt() and 0xFF }

    @Test fun bookmarkIsABlueBallOnNothing() {
        val image = MarkerImages.bookmark()
        assertEquals(28 * 28 * 4, image.size)
        assertEquals("corner", 0, image.pixel(28, 0, 0)[3])
        val (red, _, blue, alpha) = image.pixel(28, 14, 14)
        assertEquals(255, alpha)
        assertTrue("blue $blue, red $red", blue > red)
    }

    @Test fun foldMarksPointDownRightAndCloseABlock() {
        // A Scintilla colour is BGR: this one is pure red.
        val open = MarkerImages.fold(FoldMark.OPEN, 0x0000FF)
        assertEquals(listOf(255, 0, 0, 255), open.pixel(24, 12, 10))
        assertEquals("wide at the top", 255, open.pixel(24, 6, 8)[3])
        assertEquals("narrow at the bottom", 0, open.pixel(24, 6, 15)[3])
        val closed = MarkerImages.fold(FoldMark.CLOSED, 0)
        assertEquals("tall at the left", 255, closed.pixel(24, 8, 6)[3])
        assertEquals("narrow at the right", 0, closed.pixel(24, 15, 6)[3])
        val end = MarkerImages.fold(FoldMark.END, 0)
        assertEquals(255, end.pixel(24, 7, 9)[3])
        assertEquals(255, end.pixel(24, 16, 14)[3])
        assertEquals(0, end.pixel(24, 16, 9)[3])
    }
}
