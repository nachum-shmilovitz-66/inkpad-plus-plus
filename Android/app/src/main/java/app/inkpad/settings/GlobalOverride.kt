package app.inkpad.settings

import app.inkpad.app.KeyValueStore
import app.inkpad.core.StyleEntry
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** upstream's Global override (config.xml globalOverride): forces the "Global override" style's colours and font onto every style. */
@Serializable
data class GlobalOverride(
    val foreground: Boolean = false,
    val background: Boolean = false,
    val font: Boolean = false,
    val fontSize: Boolean = false,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
) {
    val isActive: Boolean get() = foreground || background || font || fontSize || bold || italic || underline

    /** In the order of the Style Configurator's check boxes. */
    val flags: List<Boolean> get() = listOf(foreground, background, font, fontSize, bold, italic, underline)

    fun with(index: Int, on: Boolean): GlobalOverride = when (index) {
        0 -> copy(foreground = on)
        1 -> copy(background = on)
        2 -> copy(font = on)
        3 -> copy(fontSize = on)
        4 -> copy(bold = on)
        5 -> copy(italic = on)
        else -> copy(underline = on)
    }

    fun save(values: KeyValueStore) {
        values[KEY] = if (isActive) Json.encodeToString(this) else null
    }

    /**
     * ScintillaEditView::setStyle's override rules. A forced colour the override style lacks is
     * dropped instead, so the style inherits the Default Style's (which keeps its own).
     */
    fun apply(style: StyleEntry, styleID: Int, override: StyleEntry?): StyleEntry {
        if (!isActive || override == null) return style
        var s = style
        val isDefault = styleID == 32
        if (foreground) s = s.copy(foreground = override.foreground ?: s.foreground.takeIf { isDefault })
        if (background) s = s.copy(background = override.background ?: s.background.takeIf { isDefault })
        if (font && !override.fontName.isNullOrEmpty()) s = s.copy(fontName = override.fontName)
        if (fontSize && override.fontSize != null && override.fontSize > 0) s = s.copy(fontSize = override.fontSize)
        val forced = override.fontStyle
        if (forced != null && (bold || italic || underline)) {
            var bits = s.fontStyle ?: 0
            for ((enabled, bit) in listOf(bold to 1, italic to 2, underline to 4)) {
                if (enabled) bits = if (forced and bit != 0) bits or bit else bits and bit.inv()
            }
            s = s.copy(fontStyle = bits)
        }
        return s
    }

    companion object {
        private const val KEY = "GlobalOverride"

        fun load(values: KeyValueStore): GlobalOverride = values[KEY]?.let {
            try {
                Json.decodeFromString<GlobalOverride>(it)
            } catch (_: IllegalArgumentException) {
                null
            }
        } ?: GlobalOverride()
    }
}
