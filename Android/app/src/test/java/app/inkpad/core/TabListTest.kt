package app.inkpad.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TabListTest {
    private fun list(vararg names: String, active: Int = names.lastIndex) = TabList(names.toList(), active)

    @Test fun openingActivatesTheNewTab() {
        val tabs = TabList<String>().append("a").append("b")
        assertEquals("b", tabs.active)
        assertEquals(listOf("a", "b"), tabs.items)
    }

    @Test fun closingTheActiveTabShowsTheOneToItsRight() {
        assertEquals("c", list("a", "b", "c", active = 1).remove(1).active)
        assertEquals("the last one falls back to its left", "b", list("a", "b", "c").remove(2).active)
        assertNull(list("a").remove(0).active)
    }

    @Test fun closingAnotherTabKeepsTheActiveDocument() {
        assertEquals("c", list("a", "b", "c").remove(0).active)
        assertEquals("a", list("a", "b", "c", active = 0).remove(2).active)
        assertEquals("no such tab", list("a"), list("a").remove(3))
    }

    @Test fun nextAndPreviousWrapAround() {
        assertEquals("a", list("a", "b").selectNext().active)
        assertEquals("b", list("a", "b", active = 0).selectPrevious().active)
        assertNull(TabList<String>().selectNext().active)
    }

    @Test fun selectingOutsideTheListDoesNothing() {
        assertEquals("a", list("a", "b", active = 0).select(7).select(-1).active)
    }

    @Test fun movingKeepsTheActiveDocument() {
        val names = arrayOf("a", "b", "c", "d")
        for (active in names.indices) for (from in names.indices) for (to in names.indices) {
            val moved = list(*names, active = active).move(from, to)
            assertEquals("$from to $to", names[active], moved.active)
            assertEquals(names[from], moved.items[to])
        }
        assertEquals(listOf("b", "a"), list("a", "b").move(0, 9).items)
        assertEquals(listOf("a", "b"), list("a", "b").move(5, 0).items)
    }
}
