package app.inkpad.core

import app.inkpad.app.MemoryValues
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionTest {
    @Test fun comesBackAsItWas() {
        val state = SessionState(
            documents = listOf(SessionState.Document("content://a", 5, 2, listOf(1, 4), "cpp"), SessionState.Document("content://b")),
            activeIndex = 1, subDocuments = listOf(SessionState.Document("content://a")), activeView = 1,
        )
        assertEquals(state, SessionState.decoded(state.encoded()))
    }

    @Test fun aDamagedOrNewerFileIsNoSession() {
        for (text in listOf("", "{", "[]", "null", """{"version":2,"documents":[]}""", """{"documents":[{"caretPosition":1}]}""")) {
            assertNull(text, SessionState.decoded(text))
        }
    }

    @Test fun readsWhatAnotherVersionAdded() {
        val state = SessionState.decoded("""{"version":1,"documents":[{"path":"x","isMonitoring":true}],"more":1}""")!!
        assertEquals(listOf(SessionState.Document("x")), state.documents)
    }

    @Test fun recentFilesKeepTheLatestFirstAndOnce() {
        val values = MemoryValues()
        val recent = RecentFiles(values) { 3 }
        fun record(name: String) = recent.record(RecentFile("content://$name", name))
        listOf("a", "b", "c", "a", "d").forEach(::record)
        assertEquals(listOf("d", "a", "c"), recent.files.map { it.name })
        assertEquals("kept", recent.files, RecentFiles(values) { 3 }.files)
        recent.remove("content://a")
        assertEquals(listOf("d", "c"), recent.files.map { it.name })
        recent.clear()
        assertTrue(RecentFiles(values) { 3 }.files.isEmpty())
    }

    @Test fun recentFilesSurviveADamagedSettingAndAShorterLimit() {
        val values = MemoryValues().apply { set(RecentFiles.KEY, "{broken") }
        assertTrue(RecentFiles(values) { 10 }.files.isEmpty())
        var capacity = 100
        val recent = RecentFiles(values) { capacity }
        repeat(40) { recent.record(RecentFile("$it", "$it")) }
        assertEquals(RecentFiles.MAXIMUM, recent.files.size)
        capacity = 0
        recent.trim()
        assertTrue(recent.files.isEmpty())
    }

    @Test fun whatToDoAboutAFileChangedElsewhere() {
        val found = FileLook.Found(FileSnapshot(1, 1))
        fun change(look: FileLook, changed: Boolean = true, modified: Boolean = false, silently: Boolean = false) =
            ExternalChange.of(look, changed, modified, silently)
        assertEquals(ExternalChange.NONE, change(found, changed = false))
        assertEquals(ExternalChange.NONE, change(FileLook.Unknown))
        assertEquals(ExternalChange.ASK_TO_RELOAD, change(found))
        assertEquals(ExternalChange.RELOAD_SILENTLY, change(found, silently = true))
        assertEquals("edits are never lost silently", ExternalChange.ASK_TO_RELOAD_OVER_EDITS, change(found, modified = true, silently = true))
        assertEquals(ExternalChange.ASK_TO_KEEP, change(FileLook.Gone, silently = true))
    }

    @Test fun encodingsAreKeptByName() {
        for (encoding in FileFormat.menuOrder + TextEncoding.CodePage(1255)) assertEquals(encoding, FileFormat.named(encoding.statusName))
        assertNull(FileFormat.named("no such"))
    }
}
