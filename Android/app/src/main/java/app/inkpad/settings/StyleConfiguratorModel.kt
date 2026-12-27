package app.inkpad.settings

import app.inkpad.app.KeyValueStore
import app.inkpad.core.LanguageCatalog
import app.inkpad.core.SafeXmlException
import app.inkpad.core.keywordClassIndex
import java.io.IOException
import org.xml.sax.SAXException

/** What the Style Configurator shows for the selected style: a control is live only where the file has the attribute. */
data class StyleControls(
    /** Null: the style has no such colour, and the control is off. */
    val foreground: Int? = null,
    val background: Int? = null,
    val fontEnabled: Boolean = false,
    val fontName: String = "",
    val fontSize: String = "",
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    /** Extensions: shown for a language's styles. */
    val showsExtensions: Boolean = false,
    val defaultExtensions: String = "",
    val userExtensions: String = "",
    /** Keywords: shown for a style with a keyword class. */
    val showsKeywords: Boolean = false,
    val defaultKeywords: String = "",
    val userKeywords: String = "",
    /** Global override: shown for Global Styles › Global override. */
    val showsOverride: Boolean = false,
    val override: GlobalOverride = GlobalOverride(),
)

/**
 * upstream's Style Configurator without its screen (the Mac's and iOS's StyleConfiguratorCore): the theme
 * being edited, its languages and styles, the selected style's attributes, and the edits, which patch
 * the theme XML in place and preview live everywhere. Save & Close writes it; Cancel puts everything back.
 */
class StyleConfiguratorModel(private val themes: ThemeManager, private val values: KeyValueStore, private val catalog: LanguageCatalog) {
    /** Something the screen shows changed. */
    var onChange: () -> Unit = {}

    var isOpen = false
        private set
    var themeName = ""
        private set
    var language: String? = null
        private set
    var languages: List<Pair<String, String>> = emptyList()
        private set
    var styles: List<String> = emptyList()
        private set
    var styleName: String? = null
        private set
    var controls = StyleControls()
        private set

    private var editing: StyleDocument? = null
    private var overrideAtOpen = GlobalOverride()

    val isDirty: Boolean get() = editing?.isDirty == true
    val themeNames: List<String> get() = themes.available.map { it.name }

    /** False when the selected theme's file cannot be read. */
    fun open(): Boolean {
        if (isOpen) return true
        overrideAtOpen = GlobalOverride.load(values)
        if (!load(themes.selectedName) && !load(ThemeManager.DEFAULT_NAME)) return false
        isOpen = true
        onChange()
        return true
    }

    private fun load(name: String): Boolean {
        val document = themes.data(name)?.let {
            try {
                StyleDocument(it)
            } catch (_: SafeXmlException) {
                null
            } catch (_: SAXException) {
                null
            } catch (_: IOException) {
                null
            }
        } ?: return false
        editing = document
        themeName = name
        languages = document.languages
        selectLanguage(null)
        return true
    }

    fun selectLanguage(name: String?) {
        language = name
        styles = editing?.styleNames(name).orEmpty()
        selectStyle(styles.firstOrNull())
    }

    fun selectStyle(name: String?) {
        styleName = name
        refresh()
    }

    private val ref: StyleRef? get() = styleName?.let { StyleRef(language, it) }

    private fun refresh() {
        controls = read()
        onChange()
    }

    private fun read(): StyleControls {
        val document = editing ?: return StyleControls()
        val ref = ref ?: return StyleControls()
        val style = document.fontStyle(ref)
        val keywordClass = document.attribute(ref, "keywordClass")
        val language = language
        val index = keywordClass?.let(::keywordClassIndex)
        return StyleControls(
            foreground = document.foreground(ref),
            background = document.background(ref),
            fontEnabled = document.has(ref, "fontName"),
            fontName = document.attribute(ref, "fontName").orEmpty(),
            fontSize = document.attribute(ref, "fontSize").orEmpty(),
            bold = style and 1 != 0,
            italic = style and 2 != 0,
            underline = style and 4 != 0,
            showsExtensions = language != null,
            defaultExtensions = language?.let { catalog.languages[it]?.extensions?.joinToString(" ") }.orEmpty(),
            userExtensions = language?.let(document::userExtensions).orEmpty(),
            showsKeywords = keywordClass != null,
            defaultKeywords = index?.let { i -> language?.let { catalog.languages[it]?.keywords?.get(i) } }.orEmpty().trim(),
            userKeywords = if (index != null) document.userKeywords(ref) else "",
            showsOverride = language == null && ref.name == "Global override",
            override = GlobalOverride.load(values),
        )
    }

    // Each change previews at once.
    private fun changed() {
        val document = editing ?: return
        controls = read()
        themes.preview(document.theme)
        onChange()
    }

    private fun edit(change: StyleDocument.(StyleRef) -> Unit) {
        val document = editing ?: return
        document.change(ref ?: return)
        changed()
    }

    fun setForeground(bgr: Int) = edit { setForeground(it, bgr) }
    fun setBackground(bgr: Int) = edit { setBackground(it, bgr) }
    fun setFontName(name: String) = edit { setFontName(it, name) }
    fun setFontSize(text: String) = edit { setFontSize(it, text.toIntOrNull()) }
    fun setFontStyle(bit: Int, on: Boolean) = edit { setFontStyle(it, bit, on) }
    fun setUserKeywords(words: String) = edit { setUserKeywords(it, words) }

    fun setUserExtensions(text: String) {
        editing?.setUserExtensions(language ?: return, text)
        changed()
    }

    fun setOverride(index: Int, on: Boolean) {
        GlobalOverride.load(values).with(index, on).save(values)
        changed()
    }

    /** Whether leaving the theme that is being edited needs the question to save it. */
    fun needsSaveQuestion(name: String): Boolean = name != themeName && isDirty

    /** False when the edits had to be saved and could not be, or the other theme cannot be read; nothing changed then. */
    fun switchTheme(name: String, saveCurrent: Boolean): Boolean {
        if (name == themeName) return true
        if (saveCurrent && !save()) return false
        if (!load(name)) return false
        changed()
        return true
    }

    private fun save(): Boolean {
        val document = editing ?: return true
        // An untouched theme is not copied: a bundled one keeps following the app's updates.
        if (!document.isDirty) return true
        return try {
            document.save(themes.savePath(themeName))
            themes.reload()
            true
        } catch (_: IOException) {
            false
        }
    }

    /** False when the theme could not be written: the Configurator stays open with the edits. */
    fun saveAndClose(): Boolean {
        if (!save()) return false
        close()
        themes.preview(null)
        themes.select(themeName)
        themes.reload()
        return true
    }

    fun cancel() {
        if (!isOpen) return
        overrideAtOpen.save(values)
        close()
        themes.preview(null)
    }

    private fun close() {
        isOpen = false
        editing = null
        onChange()
    }

    companion object {
        val FONT_SIZES = listOf("", "5", "6", "7", "8", "9", "10", "11", "12", "14", "16", "18", "20", "22", "24", "26", "28")

        /** The generic families Android has; a theme may name any font, and it stays in the list. */
        val FONT_NAMES = listOf("", "monospace", "sans-serif", "serif", "casual")
    }
}
