package app.inkpad.settings

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.ContextWrapper
import android.database.Cursor
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.os.ParcelFileDescriptor
import app.inkpad.R
import app.inkpad.TestWorkbench
import app.inkpad.app.Workbench
import app.inkpad.commands.ActionEntry
import app.inkpad.commands.CommandEntry
import app.inkpad.commands.Shortcut
import app.inkpad.commands.SubmenuEntry
import app.inkpad.commands.commandId
import app.inkpad.feedback.imageAt
import app.inkpad.generated.Sci
import app.inkpad.onMain
import app.inkpad.workbenchTest
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsFeatureTest {
    private fun TestWorkbench.settings(pick: ((Uri?) -> Unit) -> Unit = { it(null) }): SettingsFeature {
        val feature = SettingsFeature(this, pick)
        feature.register(commands)
        documents.forEach {
            feature.configure(it.view)
            feature.style(it.language, it.view)
        }
        return feature
    }

    private val TestWorkbench.view get() = active.view

    @Test
    fun theCommandsAndTheViewMenu() = workbenchTest {
        val feature = settings()
        assertEquals(Shortcut.ctrl("+"), commands.shortcut(commandId("zoomInText:")))
        assertEquals(Shortcut.ctrl("-"), commands.shortcut(commandId("zoomOutText:")))
        commands.perform(commandId("zoomInText:"))
        commands.perform(commandId("zoomInText:", 1))
        assertEquals(2, view.send(Sci.SCI_GETZOOM, 0))
        commands.perform(commandId("zoomOutText:"))
        commands.perform(commandId("restoreTextZoom:"))
        assertEquals(0, view.send(Sci.SCI_GETZOOM, 0))

        commands.perform(commandId("toggleShowAllCharacters:"))
        assertEquals(1, view.send(Sci.SCI_GETVIEWEOL, 0))
        assertEquals(Sci.SCWS_VISIBLEALWAYS, view.send(Sci.SCI_GETVIEWWS, 0))
        commands.perform(commandId("toggleWordWrap:"))
        assertEquals(Sci.SC_WRAP_WORD, view.send(Sci.SCI_GETWRAPMODE, 0))
        val checked = feature.viewMenu().filterIsInstance<CommandEntry>().filter { it.isOn == true }.map { it.id }
        assertEquals(listOf(commandId("toggleShowAllCharacters:"), commandId("toggleWordWrap:")), checked)
        // A new theme or setting leaves what was chosen for the view.
        feature.preferences.update { it.copy(caretWidth = 3) }
        assertEquals(Sci.SC_WRAP_WORD, view.send(Sci.SCI_GETWRAPMODE, 0))
        assertEquals(1, view.send(Sci.SCI_GETVIEWEOL, 0))

        commands.perform(commandId("showPreferences:"))
        assertEquals(SettingsCategory.GENERAL, feature.page)
        assertTrue(feature.onBack())
        assertNull(feature.page)
        assertFalse(feature.onBack())
    }

    @Test
    fun aThemeOrSettingRepaintsEveryDocument() = workbenchTest {
        add("second", "int x;", "cpp")
        val feature = settings()
        var heard = 0
        feature.addAppearanceListener { heard++ }
        val light = documents.map { it.view.send(Sci.SCI_STYLEGETBACK, Sci.STYLE_DEFAULT) }
        val menu = (feature.settingsMenu().first() as SubmenuEntry).entries().filterIsInstance<ActionEntry>()
        assertEquals(listOf(ThemeManager.PREFERRED_NAME), menu.filter { it.isOn == true }.map { it.title })
        menu.first { it.title == "Monokai" }.run()
        val dark = documents.map { it.view.send(Sci.SCI_STYLEGETBACK, Sci.STYLE_DEFAULT) }
        assertNotEquals(light, dark)
        assertEquals(1, dark.toSet().size)
        feature.preferences.update { it.copy(showBookmarkMargin = false) }
        documents.forEach { assertEquals(0, it.view.send(Sci.SCI_GETMARGINWIDTHN, 1)) }
        assertEquals(2, heard)
    }

    @Test
    fun theLanguageMenuChoosesForTheActiveDocument() = workbenchTest {
        val feature = settings()
        var chosen: String? = null
        val items = feature.languageMenu(active.language) { chosen = it.name }
        assertTrue((items.first() as ActionEntry).isOn == true)
        val letter = items.filterIsInstance<SubmenuEntry>().first { it.title == "P" }
        letter.entries().filterIsInstance<ActionEntry>().first { it.title == "Python" }.run()
        assertEquals("python", chosen)
    }

    private fun TestWorkbench.file(name: String, text: String): Uri =
        Uri.fromFile(File(folder, "picked").apply { mkdirs() }.resolve(name).apply { writeText(text) })

    @Test
    fun aPickedThemeIsImportedAndChosenAndADeletedOneIsGone() {
        lateinit var bench: TestWorkbench
        lateinit var feature: SettingsFeature
        onMain {
            bench = TestWorkbench()
            feature = bench.settings()
        }
        try {
            val original = bench.data.themeData("Monokai")!!
            runBlocking { feature.importTheme(bench.file("Mine.xml", String(original))) }
            onMain {
                assertEquals("Mine", feature.themes.selectedName)
                assertTrue(feature.canDeleteTheme)
                assertEquals(1, bench.statuses.size)
                feature.deleteTheme()
                assertEquals("dismissing keeps it", "Mine", feature.themes.selectedName)
                bench.answer = { _, _ -> 0 }
                feature.deleteTheme()
                assertEquals(ThemeManager.DEFAULT_NAME, feature.themes.selectedName)
            }
            runBlocking { feature.importTheme(bench.file("notes.xml", "just text")) }
            runBlocking { feature.importTheme(Uri.fromFile(File(bench.folder, "not there.xml"))) }
            onMain {
                assertEquals(2, bench.messages.size)
                assertFalse(feature.themes.available.any { it.name == "notes" })
            }
        } finally {
            onMain { bench.close() }
        }
    }

    /** Another app whose code fails while a theme or a picture is read from it. */
    private class FailingProvider : ContentProvider() {
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = throw SQLiteException("no such table")
        override fun onCreate() = true
        override fun getType(uri: Uri): String = "image/png"
        override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
    }

    @Test
    fun anotherAppsFaultIsAnUnreadableFile() {
        val failing = ContentResolver.wrap(FailingProvider())
        val uri = Uri.parse("content://app.inkpad.test/theme.xml")
        assertNull("a pasted picture", imageAt(uri, failing))
        val bench = onMain { TestWorkbench() }
        try {
            val context = object : ContextWrapper(bench.context) {
                override fun getContentResolver() = failing
            }
            val feature = onMain { SettingsFeature(object : Workbench by bench { override val context = context }) }
            runBlocking { feature.importTheme(uri) }
            onMain {
                assertEquals(listOf(bench.context.getString(R.string.settings_import_unreadable)), bench.messages.map { it.second })
            }
        } finally {
            onMain { bench.close() }
        }
    }

    @Test
    fun resetAsksFirst() = workbenchTest {
        val feature = settings()
        feature.preferences.update { it.copy(caretWidth = 3) }
        feature.resetPreferences()
        assertEquals(3, feature.preferences.current.caretWidth)
        answer = { _, _ -> 0 }
        feature.resetPreferences()
        assertEquals(1, feature.preferences.current.caretWidth)
    }

    @Test
    fun theStyleConfiguratorPreviewsAndBackAsksBeforeDropping() = workbenchTest {
        val feature = settings()
        val default = view.send(Sci.SCI_STYLEGETFORE, Sci.STYLE_DEFAULT)
        commands.perform(commandId("showStyleConfigurator:"))
        assertTrue(feature.configurator.isOpen)
        val themes = (feature.settingsMenu().first() as SubmenuEntry).entries().filterIsInstance<ActionEntry>()
        assertTrue("the theme is the Configurator's while it is open", themes.none { it.isEnabled })
        feature.configurator.selectStyle("Default Style")
        feature.configurator.setForeground(0x0000FF)
        assertEquals(0x0000FF, view.send(Sci.SCI_STYLEGETFORE, Sci.STYLE_DEFAULT))
        assertTrue(feature.onBack())
        assertTrue("dismissing keeps editing", feature.configurator.isOpen)
        answer = { _, _ -> 0 }
        assertTrue(feature.onBack())
        assertFalse(feature.configurator.isOpen)
        assertEquals(default, view.send(Sci.SCI_STYLEGETFORE, Sci.STYLE_DEFAULT))

        feature.openStyleConfigurator()
        feature.configurator.selectStyle("Default Style")
        feature.configurator.setForeground(0x00FF00)
        answer = { _, _ -> 0 }
        feature.switchStyleTheme("Monokai")
        assertEquals("Monokai", feature.configurator.themeName)
        assertTrue(File(folder, "themes/${ThemeManager.PREFERRED_NAME}.xml").isFile)
        feature.saveStyles()
        assertEquals("Monokai", feature.themes.selectedName)
        assertTrue(messages.isEmpty())
    }
}
