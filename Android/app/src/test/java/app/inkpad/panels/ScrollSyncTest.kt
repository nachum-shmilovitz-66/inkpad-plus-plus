package app.inkpad.panels

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrollSyncTest {
    @Test
    fun theOtherViewKeepsItsOffset() {
        val sync = ScrollSync(vertical = true, lineOffset = 5, xOffset = 30)
        assertEquals(ScrollSync.Target(45, 40), sync.target(0, 40, 10))
        assertEquals("from the other view the offset goes the other way", ScrollSync.Target(35, 0), sync.target(1, 40, 10))
        assertEquals(ScrollSync.Target(0, 0), sync.target(1, 2, 3))
    }

    @Test
    fun onWhenEitherIs() {
        assertFalse(ScrollSync().isOn)
        assertTrue(ScrollSync(vertical = true).isOn)
        assertTrue(ScrollSync(horizontal = true).isOn)
    }
}
