package app.inkpad.app

import app.inkpad.core.LineEnding
import app.inkpad.core.StyleTheme
import app.inkpad.core.TextEncoding
import app.inkpad.engine.EditorStyler
import app.inkpad.engine.ScintillaView
import app.inkpad.files.UpstreamData
import app.inkpad.generated.LanguageInfo

/** What the settings decide about documents: their colours and editor options, and how new ones start. */
interface EditorLook {
    /** Once for every new editor. */
    fun configure(view: ScintillaView)

    fun apply(language: LanguageInfo, view: ScintillaView)

    /** The chosen theme, with the extensions the user gave to languages in the Style Configurator. */
    val theme: StyleTheme
    val newEncoding: TextEncoding get() = TextEncoding.Utf8
    val newLineEnding: LineEnding get() = LineEnding.LF
    val newLanguage: String get() = "normal"
    val detectsEncoding: Boolean get() = true
    val maximumRecentFiles: Int get() = 10
    val remembersSession: Boolean get() = true
    val noticesFileChanges: Boolean get() = true
    val updatesSilently: Boolean get() = false
}

class DefaultLook(private val data: UpstreamData) : EditorLook {
    private val styler = EditorStyler(data.catalog)
    override fun configure(view: ScintillaView) = styler.configure(view)
    override fun apply(language: LanguageInfo, view: ScintillaView) = styler.apply(language, theme, view)
    override val theme get() = data.theme
}
