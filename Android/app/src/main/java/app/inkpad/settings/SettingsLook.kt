package app.inkpad.settings

import app.inkpad.app.EditorLook
import app.inkpad.core.LineEnding
import app.inkpad.core.StyleTheme
import app.inkpad.core.TextEncoding
import app.inkpad.engine.ScintillaView
import app.inkpad.generated.LanguageInfo

/** The window's documents as the Settings and the chosen theme want them. */
class SettingsLook(private val settings: SettingsFeature) : EditorLook {
    private val preferences: Preferences get() = settings.preferences.current

    override fun configure(view: ScintillaView) = settings.configure(view)
    override fun apply(language: LanguageInfo, view: ScintillaView) = settings.style(language, view)
    override val theme: StyleTheme get() = settings.themes.current
    override val newEncoding: TextEncoding get() = preferences.newDocEncoding.encoding
    override val newLineEnding: LineEnding get() = preferences.newDocLineEnding.lineEnding
    override val newLanguage: String get() = preferences.newDocLanguage
    override val maximumRecentFiles: Int get() = preferences.maxRecentFiles
    override val noticesFileChanges: Boolean get() = preferences.fileStatusDetection
    override val updatesSilently: Boolean get() = preferences.fileStatusUpdateSilently
}
