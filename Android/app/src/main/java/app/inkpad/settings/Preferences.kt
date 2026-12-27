package app.inkpad.settings

import app.inkpad.app.KeyValueStore
import app.inkpad.app.bool
import app.inkpad.app.int
import app.inkpad.core.LanguageCatalog
import app.inkpad.core.LineEnding
import app.inkpad.core.TextEncoding
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** A value of a setting with the name it is stored under, the Mac app's. */
interface Stored {
    val stored: String
}

enum class NewDocEncoding(override val stored: String, val encoding: TextEncoding) : Stored {
    ANSI("ansi", TextEncoding.Ansi),
    UTF8("utf8", TextEncoding.Utf8),
    UTF8_BOM("utf8BOM", TextEncoding.Utf8Bom),
    UTF16_BE("utf16BE", TextEncoding.Utf16BE),
    UTF16_LE("utf16LE", TextEncoding.Utf16LE),
}

enum class NewDocLineEnding(override val stored: String, val lineEnding: LineEnding) : Stored {
    CRLF("crlf", LineEnding.CRLF),
    LF("lf", LineEnding.LF),
    CR("cr", LineEnding.CR),
}

enum class CurrentLineIndicator(override val stored: String) : Stored { NONE("0"), HIGHLIGHT("1"), FRAME("2") }

enum class LineWrap(override val stored: String) : Stored { DEFAULT("default"), ALIGNED("aligned"), INDENT("indent") }

enum class FoldMarkStyle(override val stored: String) : Stored { SIMPLE("simple"), ARROW("arrow"), CIRCLE("circle"), BOX("box"), NONE("none") }

/** The app's own colours; the editor's come from its theme. */
enum class AppTheme(override val stored: String) : Stored { SYSTEM("system"), LIGHT("light"), DARK("dark") }

@Serializable
data class TabSetting(val size: Int = 4, val useSpaces: Boolean = false, val backspaceUnindent: Boolean = false)

/**
 * upstream's Preferences that make sense on a phone or tablet, as on the Mac and iOS. Each one is stored
 * under the Mac's property name, so other parts of the app read the same setting from the same place.
 */
data class Preferences(
    val appTheme: AppTheme = AppTheme.SYSTEM,

    val newDocLineEnding: NewDocLineEnding = NewDocLineEnding.LF,
    val newDocEncoding: NewDocEncoding = NewDocEncoding.UTF8,
    val newDocLanguage: String = "normal",

    val currentLineIndicator: CurrentLineIndicator = CurrentLineIndicator.HIGHLIGHT,
    val currentLineFrameWidth: Int = 1,
    /** 0–3 line widths, 4 Block, 5 Block After. */
    val caretWidth: Int = 1,
    /** Milliseconds; 0 = no blink. */
    val caretBlinkRate: Int = 600,
    val lineWrap: LineWrap = LineWrap.ALIGNED,
    val virtualSpace: Boolean = false,
    val scrollBeyondLastLine: Boolean = true,
    val multiEditing: Boolean = true,
    /** EOL shown as rounded boxes (upstream's default) or plain text. */
    val eolRounded: Boolean = true,
    /** MAC-80: extra units between lines, split above and below. */
    val lineSpacing: Int = 2,

    /** MAC-80: triangles, as on the Mac (upstream's default is the box tree). */
    val foldMarkStyle: FoldMarkStyle = FoldMarkStyle.ARROW,
    val showLineNumbers: Boolean = true,
    val lineNumberDynamicWidth: Boolean = true,
    val showBookmarkMargin: Boolean = true,
    val edgeColumns: List<Int> = emptyList(),
    val edgeBackgroundMode: Boolean = false,
    val paddingLeft: Int = 0,
    val paddingRight: Int = 0,

    val defaultTabs: TabSetting = TabSetting(),
    /** Per-language overrides, by langs.model.xml name; absent = langs.model.xml's, else the default. */
    val languageTabs: Map<String, TabSetting> = emptyMap(),
    val sqlBackslashEscapes: Boolean = true,

    val inSelectionThreshold: Int = 1024,
    val fillFindWithSelection: Boolean = true,
    val fillFindMaxCharacters: Int = 1024,
    val selectWordUnderCaret: Boolean = true,
    val findDialogStaysOpen: Boolean = false,
    val confirmReplaceInAllOpened: Boolean = true,
    val replaceStopsWithoutFindingNext: Boolean = false,

    val fileStatusDetection: Boolean = true,
    val fileStatusUpdateSilently: Boolean = false,

    val maxRecentFiles: Int = 10,
    /** MAC-12: upstream sizes are Windows points; scaled by 4/3 they look the size they do there. */
    val scaleWindowsFontSizes: Boolean = true,
) {
    /** The tab setting a language gets: the user's override, else langs.model.xml's, else the default. */
    fun tabs(language: String, catalog: LanguageCatalog): TabSetting {
        languageTabs[language]?.let { return it }
        val definition = catalog.languages[language]
        val encoded = definition?.tabSettings
        if (encoded != null && encoded and 0x7F != 0) {
            return TabSetting(encoded and 0x7F, encoded and 0x80 != 0, definition.backspaceUnindent)
        }
        return defaultTabs
    }

    companion object {
        val LINE_SPACINGS = listOf(0, 1, 2, 3, 4, 6)
        val FRAME_WIDTHS = 1..6
        val CARET_WIDTHS = 0..5
        val BLINK_RATES = 0..2500
        val PADDINGS = 0..30
        val TAB_SIZES = 1..127
        val IN_SELECTION_THRESHOLDS = 0..1024
        val FILL_FIND_LENGTHS = 1..16383
        val RECENT_FILES = 0..30
        val EDGE_COLUMNS = 1..8192

        /** Column markers: the decimal numbers typed. */
        fun parseColumns(text: String): List<Int> =
            text.split(Regex("[^0-9]+")).mapNotNull(String::toIntOrNull).filter { it in EDGE_COLUMNS }
    }
}

/** The settings as stored. A change is announced, so that open editors follow at once, as upstream applies its settings live. */
class PreferenceStore(private val values: KeyValueStore) {
    private val listeners = mutableListOf<() -> Unit>()

    var current: Preferences = load()
        private set

    fun addListener(listener: () -> Unit) {
        listeners += listener
    }

    fun update(change: (Preferences) -> Preferences) {
        val next = change(current)
        if (next == current) return
        save(current, next)
        current = load()
        listeners.forEach { it() }
    }

    /** Back to the defaults. The editor theme and the Style Configurator's choices stay. */
    fun reset() {
        KEYS.forEach { values[it] = null }
        current = load()
        listeners.forEach { it() }
    }

    private inline fun <reified T> choice(key: String, default: T): T where T : Enum<T>, T : Stored =
        values[key].let { name -> enumValues<T>().firstOrNull { it.stored == name } } ?: default

    private fun number(key: String, default: Int, range: IntRange) = values.int(key, default).coerceIn(range)

    private inline fun <reified T> json(key: String, default: T): T = values[key]?.let {
        try {
            Json.decodeFromString<T>(it)
        } catch (_: IllegalArgumentException) {
            null
        }
    } ?: default

    private fun load(): Preferences {
        val d = Preferences()
        return Preferences(
            appTheme = choice("AppTheme", d.appTheme),
            newDocLineEnding = choice("newDocLineEnding", d.newDocLineEnding),
            newDocEncoding = choice("newDocEncoding", d.newDocEncoding),
            newDocLanguage = values["newDocLanguage"] ?: d.newDocLanguage,
            currentLineIndicator = choice("currentLineIndicator", d.currentLineIndicator),
            currentLineFrameWidth = number("currentLineFrameWidth", d.currentLineFrameWidth, Preferences.FRAME_WIDTHS),
            caretWidth = number("caretWidth", d.caretWidth, Preferences.CARET_WIDTHS),
            caretBlinkRate = number("caretBlinkRate", d.caretBlinkRate, Preferences.BLINK_RATES),
            lineWrap = choice("lineWrap", d.lineWrap),
            virtualSpace = values.bool("virtualSpace", d.virtualSpace),
            scrollBeyondLastLine = values.bool("scrollBeyondLastLine", d.scrollBeyondLastLine),
            multiEditing = values.bool("multiEditing", d.multiEditing),
            eolRounded = values.bool("eolRounded", d.eolRounded),
            lineSpacing = number("lineSpacing", d.lineSpacing, 0..12),
            foldMarkStyle = choice("foldMarkStyle", d.foldMarkStyle),
            showLineNumbers = values.bool("showLineNumbers", d.showLineNumbers),
            lineNumberDynamicWidth = values.bool("lineNumberDynamicWidth", d.lineNumberDynamicWidth),
            showBookmarkMargin = values.bool("showBookmarkMargin", d.showBookmarkMargin),
            edgeColumns = json("edgeColumns", d.edgeColumns).filter { it in Preferences.EDGE_COLUMNS },
            edgeBackgroundMode = values.bool("edgeBackgroundMode", d.edgeBackgroundMode),
            paddingLeft = number("paddingLeft", d.paddingLeft, Preferences.PADDINGS),
            paddingRight = number("paddingRight", d.paddingRight, Preferences.PADDINGS),
            defaultTabs = json("defaultTabs", d.defaultTabs),
            languageTabs = json("languageTabs", d.languageTabs),
            sqlBackslashEscapes = values.bool("sqlBackslashEscapes", d.sqlBackslashEscapes),
            inSelectionThreshold = number("inSelectionThreshold", d.inSelectionThreshold, Preferences.IN_SELECTION_THRESHOLDS),
            fillFindWithSelection = values.bool("fillFindWithSelection", d.fillFindWithSelection),
            fillFindMaxCharacters = number("fillFindMaxCharacters", d.fillFindMaxCharacters, Preferences.FILL_FIND_LENGTHS),
            selectWordUnderCaret = values.bool("selectWordUnderCaret", d.selectWordUnderCaret),
            findDialogStaysOpen = values.bool("findDialogStaysOpen", d.findDialogStaysOpen),
            confirmReplaceInAllOpened = values.bool("confirmReplaceInAllOpened", d.confirmReplaceInAllOpened),
            replaceStopsWithoutFindingNext = values.bool("replaceStopsWithoutFindingNext", d.replaceStopsWithoutFindingNext),
            fileStatusDetection = values.bool("FileStatusAutoDetection", d.fileStatusDetection),
            fileStatusUpdateSilently = values.bool("FileStatusUpdateSilently", d.fileStatusUpdateSilently),
            maxRecentFiles = number("maxRecentFiles", d.maxRecentFiles, Preferences.RECENT_FILES),
            scaleWindowsFontSizes = values.bool("scaleWindowsFontSizes", d.scaleWindowsFontSizes),
        )
    }

    private fun encode(p: Preferences): List<String> = listOf(
        p.appTheme.stored, p.newDocLineEnding.stored, p.newDocEncoding.stored, p.newDocLanguage, p.currentLineIndicator.stored,
        p.currentLineFrameWidth.toString(), p.caretWidth.toString(), p.caretBlinkRate.toString(), p.lineWrap.stored, p.virtualSpace.toString(),
        p.scrollBeyondLastLine.toString(), p.multiEditing.toString(), p.eolRounded.toString(), p.lineSpacing.toString(),
        p.foldMarkStyle.stored, p.showLineNumbers.toString(), p.lineNumberDynamicWidth.toString(), p.showBookmarkMargin.toString(),
        Json.encodeToString(p.edgeColumns), p.edgeBackgroundMode.toString(), p.paddingLeft.toString(), p.paddingRight.toString(),
        Json.encodeToString(p.defaultTabs), Json.encodeToString(p.languageTabs), p.sqlBackslashEscapes.toString(),
        p.inSelectionThreshold.toString(), p.fillFindWithSelection.toString(), p.fillFindMaxCharacters.toString(),
        p.selectWordUnderCaret.toString(), p.findDialogStaysOpen.toString(), p.confirmReplaceInAllOpened.toString(),
        p.replaceStopsWithoutFindingNext.toString(), p.fileStatusDetection.toString(), p.fileStatusUpdateSilently.toString(),
        p.maxRecentFiles.toString(), p.scaleWindowsFontSizes.toString(),
    )

    /** Only what changed: a setting nobody touched follows the app's default. */
    private fun save(old: Preferences, new: Preferences) {
        val before = encode(old)
        encode(new).forEachIndexed { index, value -> if (value != before[index]) values[KEYS[index]] = value }
    }

    companion object {
        /** In [encode]'s order. */
        val KEYS = listOf(
            "AppTheme", "newDocLineEnding", "newDocEncoding", "newDocLanguage", "currentLineIndicator", "currentLineFrameWidth",
            "caretWidth", "caretBlinkRate", "lineWrap", "virtualSpace", "scrollBeyondLastLine", "multiEditing", "eolRounded", "lineSpacing",
            "foldMarkStyle", "showLineNumbers", "lineNumberDynamicWidth", "showBookmarkMargin", "edgeColumns", "edgeBackgroundMode",
            "paddingLeft", "paddingRight", "defaultTabs", "languageTabs", "sqlBackslashEscapes", "inSelectionThreshold",
            "fillFindWithSelection", "fillFindMaxCharacters", "selectWordUnderCaret", "findDialogStaysOpen", "confirmReplaceInAllOpened",
            "replaceStopsWithoutFindingNext", "FileStatusAutoDetection", "FileStatusUpdateSilently", "maxRecentFiles", "scaleWindowsFontSizes",
        )
    }
}
