package app.inkpad.panels

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FunctionListModelTest {
    private val model = FunctionListModel()

    /** A function every ten positions, one line each. */
    private fun show(vararg entries: FunctionEntry) = model.show(FunctionTree.from("code.c", entries.toList())) { it / 10 }

    private fun titles() = model.rows.map { it.title }

    private fun sample() = show(
        FunctionEntry("beta", "", 10), FunctionEntry("zeta", "K", 20), FunctionEntry("eta", "K", 30), FunctionEntry("Alpha", "", 40),
    )

    @Test
    fun rowsAreTheRootThenFunctionsAndClasses() {
        sample()
        assertEquals(listOf("code.c", "beta", "K", "zeta", "eta", "Alpha"), titles())
        assertEquals(listOf(0, 1, 1, 2, 2, 1), model.rows.map { it.level })
    }

    @Test
    fun noParserShowsNothing() {
        model.show(null)
        assertTrue(model.rows.isEmpty())
        assertNull(model.markedRow(3))
        assertFalse(model.hasNoMatch)
    }

    @Test
    fun filterAndSort() {
        sample()
        model.filter = "ET"
        assertEquals("flat, ignoring case", listOf("code.c", "beta", "zeta", "eta"), titles())
        model.filter = "zzz"
        assertTrue(model.hasNoMatch)
        model.filter = ""
        assertFalse(model.hasNoMatch)
        model.sortAlphabetically = true
        assertEquals(listOf("code.c", "Alpha", "beta", "K", "eta", "zeta"), titles())
    }

    @Test
    fun rootAndClassesFold() {
        sample()
        model.toggleFold(model.rows[2])
        assertEquals(listOf("code.c", "beta", "K", "Alpha"), titles())
        assertTrue(model.rows[2].isFolded)
        model.toggleFold(model.rows[0])
        assertEquals(listOf("code.c"), titles())
        model.toggleFold(model.rows[0])
        assertEquals("K stays folded", 4, model.rows.size)
        model.filter = "eta"
        assertEquals("a filtered list is flat", listOf("code.c", "beta", "zeta", "eta"), titles())
        model.filter = ""
        model.toggleFold(model.rows[1])
        assertEquals("a function does not fold", 4, model.rows.size)
    }

    @Test
    fun theCaretsFunctionIsMarked() {
        sample()
        assertEquals("above every function: the root", 0, model.markedRow(0))
        assertEquals(1, model.markedRow(1))
        assertEquals(4, model.markedRow(3))
        assertEquals(5, model.markedRow(99))
        model.toggleFold(model.rows[2])
        assertEquals("its class when that is folded", 2, model.markedRow(3))
        model.mark(4)
        assertEquals(3, model.marked)
        model.sortAlphabetically = true
        assertEquals("the mark follows the row", 1, model.marked)
    }
}
