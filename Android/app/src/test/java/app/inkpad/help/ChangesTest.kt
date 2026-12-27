package app.inkpad.help

import app.inkpad.BuildConfig
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class ChangesTest {
    private val all = listOf("1.10.0", "1.9.1", "1.9.0", "1.8.0").map { VersionChanges(it, listOf("In $it")) }

    private fun decide(last: String?, current: String = "1.10.0", updated: Boolean = true, entries: List<VersionChanges> = all) =
        Changes.decide(last, updated, current, entries)

    @Test
    fun versionsAreComparedByNumber() {
        assertTrue(Versions.isNewer("1.10.0", "1.9.9"))
        assertTrue(Versions.isNewer("2.0.0", "1.99.99"))
        assertFalse(Versions.isNewer("1.9.0", "1.9.0"))
        assertFalse(Versions.isNewer("1.9.0", "1.10.0"))
        for (bad in listOf("", "1.9", "v1.9.9", "1.9.9-beta", "1.9.99999999999", " 9.9.9")) assertFalse(bad, Versions.isNewer(bad, "1.0.0"))
    }

    @Test
    fun anUpdateShowsEveryVersionInBetweenNewestFirst() {
        assertEquals(ChangesPlan(all.take(1), "1.9.1", false), decide("1.9.1"))
        assertEquals(ChangesPlan(all.take(3), "1.8.0", false), decide("1.8.0"))
    }

    @Test
    fun theSameVersionAnOlderOneAndAFirstInstallShowNothing() {
        assertEquals(ChangesPlan(emptyList(), null, rememberNow = false), decide("1.10.0"))
        assertEquals(ChangesPlan(emptyList(), null, rememberNow = true), decide("1.11.0"))
        assertEquals(ChangesPlan(emptyList(), null, rememberNow = true), decide(null, updated = false))
    }

    @Test
    fun withAnUnknownEarlierVersionOnlyTheRunningOneIsShown() {
        assertEquals(ChangesPlan(all.take(1), null, false), decide(null))
        assertEquals(ChangesPlan(all.take(1), null, false), decide("rubbish"))
    }

    @Test
    fun versionsWithoutLinesAndLaterOnesAreLeftOut() {
        val entries = listOf(VersionChanges("1.11.0", listOf("Later")), VersionChanges("1.10.0", emptyList()), VersionChanges("1.9.1", listOf("One")))
        assertEquals(listOf("1.9.1"), decide("1.9.0", entries = entries).changes.map { it.version })
        assertEquals(ChangesPlan(emptyList(), null, rememberNow = true), decide("1.9.1", entries = entries))
        assertEquals(emptyList<VersionChanges>(), Changes.parse("{"))
    }

    @Test
    fun theFileIsShortAndInOrder() {
        val entries = Changes.parse(TestAssets.text("help/changes-en.json"))
        assertTrue(entries.isNotEmpty())
        for (entry in entries) {
            assertTrue(entry.version, Versions.isVersion(entry.version) && entry.lines.size in 1..Changes.MAX_LINES)
            assertTrue(entry.version, entry.lines.all { it.length in 1..120 })
        }
        entries.zipWithNext { newer, older -> assertTrue(newer.version, Versions.isNewer(newer.version, older.version)) }
    }

    @Test
    fun theFirstEntryIsTheVersionThatIsBuilt() {
        // Until Android's first version there is nothing to compare.
        assumeTrue(!Versions.isNewer("1.1.11", BuildConfig.VERSION_NAME))
        assertEquals(BuildConfig.VERSION_NAME, Changes.parse(TestAssets.text("help/changes-en.json")).first().version)
    }
}

/** The app's own files, read from the repository. */
object TestAssets {
    private val main = File(checkNotNull(System.getProperty("inkpad.repository")), "Android/app/src/main")
    fun text(name: String) = File(main, "assets/$name").readText()
    fun source(name: String) = File(main, name).readText()
}
