package app.inkpad.core

import org.w3c.dom.Document
import org.w3c.dom.Element
import org.xml.sax.SAXException
import java.io.IOException

/** Scintilla colours are 0xBBGGRR; upstream XML stores "RRGGBB". */
fun scintillaColour(fromHex: String): Int? {
    if (fromHex.length != 6 || fromHex.any { Character.digit(it, 16) < 0 }) return null
    val rgb = fromHex.toInt(16)
    return ((rgb shr 16) and 0xFF) or (rgb and 0xFF00) or ((rgb and 0xFF) shl 16)
}

/**
 * One `<WordsStyle>` / `<WidgetStyle>` from an upstream styler/theme file.
 * Absent attributes are null: they inherit from the default style, as in upstream.
 */
data class StyleEntry(
    val name: String,
    /** One of the engine's 256 styles, or [NO_STYLE]: the engine would crash on any other number. */
    val styleID: Int,
    /** Scintilla BGR. */
    val foreground: Int?,
    /** Scintilla BGR. */
    val background: Int?,
    val fontName: String?,
    /** Bit 1 = bold, 2 = italic, 4 = underline. */
    val fontStyle: Int?,
    /** Windows points. */
    val fontSize: Int?,
    val keywordClass: String?,
    /** Element text: extra keywords appended to `keywordClass`. */
    val userWords: String,
) {
    val isBold: Boolean get() = (fontStyle ?: 0) and 1 != 0
    val isItalic: Boolean get() = (fontStyle ?: 0) and 2 != 0
    val isUnderline: Boolean get() = (fontStyle ?: 0) and 4 != 0

    companion object {
        /** Its number is no style's, as "Caret colour" (2069) in upstream's themes: only its colours count, looked up by name. */
        const val NO_STYLE = -1
        private val STYLES = 0..255

        /** Windows points; larger ones would ask for letters taller than any screen. */
        private val FONT_SIZES = 1..200

        fun from(element: Element): StyleEntry {
            fun attr(name: String) = element.attribute(name)?.ifEmpty { null }
            return StyleEntry(
                name = attr("name").orEmpty(),
                styleID = attr("styleID")?.let { it.toIntOrNull()?.takeIf(STYLES::contains) ?: NO_STYLE } ?: 0,
                foreground = attr("fgColor")?.let(::scintillaColour),
                background = attr("bgColor")?.let(::scintillaColour),
                fontName = attr("fontName"),
                fontStyle = attr("fontStyle")?.toIntOrNull()?.takeIf { it >= 0 },
                fontSize = attr("fontSize")?.toIntOrNull()?.takeIf(FONT_SIZES::contains),
                keywordClass = attr("keywordClass"),
                userWords = element.textContent.orEmpty().trim(),
            )
        }
    }
}

/** A parsed stylers.model.xml or themes/ file (same schema), imported as-is. */
class StyleTheme(xml: ByteArray?) {
    var globalStyles: List<StyleEntry> = emptyList()
        private set
    private val styles = LinkedHashMap<String, List<StyleEntry>>()
    private val extensions = LinkedHashMap<String, List<String>>()
    private val descriptions = LinkedHashMap<String, String>()

    val lexerStyles: Map<String, List<StyleEntry>> get() = styles

    /** The Style Configurator's "User ext." per language (LexerType ext=…), checked before langs.model.xml's extensions. */
    val userExtensions: Map<String, List<String>> get() = extensions

    /** LexerType desc=… (the Style Configurator's language list). */
    val lexerDescriptions: Map<String, String> get() = descriptions

    /** Read and parsed: a refused or broken file gives an empty theme, which is never remembered. */
    var isLoaded = false
        private set

    init {
        val document = try {
            xml?.let(SafeXml::parse)
        } catch (_: SafeXmlException) {
            null
        } catch (_: SAXException) {
            null
        } catch (_: IOException) {
            null
        }
        if (document != null) read(document)
    }

    /** A theme being edited in the Style Configurator, read from its live XML. */
    constructor(document: Document) : this(null as ByteArray?) {
        read(document)
    }

    private fun read(document: Document) {
        globalStyles = document.upstreamElements("GlobalStyles", "WidgetStyle").map(StyleEntry::from)
        for (lexer in document.upstreamElements("LexerStyles", "LexerType")) {
            val name = lexer.attribute("name") ?: continue
            styles[name] = lexer.children("WordsStyle").map(StyleEntry::from).filter { it.styleID != StyleEntry.NO_STYLE }
            descriptions[name] = lexer.attribute("desc") ?: name
            val ext = lexer.attribute("ext").orEmpty().split(' ').filter { it.isNotEmpty() }.map { it.lowercase() }
            if (ext.isNotEmpty()) extensions[name] = ext
        }
        isLoaded = true
    }

    fun global(name: String): StyleEntry? = globalStyles.firstOrNull { it.name == name }
}
