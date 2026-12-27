package app.inkpad.settings

import app.inkpad.app.writeAtomically
import app.inkpad.core.SafeXml
import app.inkpad.core.StyleTheme
import app.inkpad.core.attribute
import app.inkpad.core.children
import app.inkpad.core.scintillaColour
import app.inkpad.core.upstreamElements
import java.io.File
import java.io.IOException
import org.w3c.dom.Comment
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.w3c.dom.ProcessingInstruction
import org.w3c.dom.Text

/** A style: a global WidgetStyle ([language] null) or a lexer's WordsStyle. */
data class StyleRef(val language: String?, val name: String)

/**
 * A theme file open in the Style Configurator. Like upstream's writeStyles, edits patch the XML in
 * place (attributes the file never had are not added, everything else is kept) and saving writes the
 * whole document back.
 *
 * [data] goes through [SafeXml], which throws for what it refuses or cannot parse.
 */
class StyleDocument(data: ByteArray) {
    val document: Document = SafeXml.parse(data)

    var isDirty = false
        private set

    val theme: StyleTheme get() = StyleTheme(document)

    /** "Global Styles" comes first in the dialog; then the lexers by description, "Search result" last. */
    val languages: List<Pair<String, String>>
        get() = lexers().mapNotNull { e -> e.attribute("name")?.let { it to (e.attribute("desc") ?: it) } }
            .sortedWith(compareBy<Pair<String, String>> { it.first == "searchResult" }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.second })

    fun styleNames(language: String?): List<String> = styles(language).mapNotNull { it.attribute("name") }

    private fun lexers() = document.upstreamElements("LexerStyles", "LexerType")

    private fun lexer(language: String): Element? = lexers().firstOrNull { it.attribute("name") == language }

    private fun styles(language: String?): List<Element> =
        if (language == null) document.upstreamElements("GlobalStyles", "WidgetStyle") else lexer(language)?.children("WordsStyle").orEmpty()

    private fun element(ref: StyleRef): Element? = styles(ref.language).firstOrNull { it.attribute("name") == ref.name }

    fun attribute(ref: StyleRef, name: String): String? = element(ref)?.attribute(name)

    fun has(ref: StyleRef, name: String): Boolean = attribute(ref, name) != null

    /** Scintilla BGR, null when the file has no such colour (the control is off). */
    fun foreground(ref: StyleRef): Int? = attribute(ref, "fgColor")?.let(::scintillaColour)
    fun background(ref: StyleRef): Int? = attribute(ref, "bgColor")?.let(::scintillaColour)
    fun fontStyle(ref: StyleRef): Int = attribute(ref, "fontStyle")?.toIntOrNull()?.coerceAtLeast(0) ?: 0

    fun userKeywords(ref: StyleRef): String = element(ref)?.textContent.orEmpty().trim()

    fun userExtensions(language: String): String = lexer(language)?.attribute("ext").orEmpty()

    /** Colours are only changed where the file has them, as upstream's disabled swatches. */
    fun setForeground(ref: StyleRef, colour: Int) = setIfPresent(ref, "fgColor", hex(colour))
    fun setBackground(ref: StyleRef, colour: Int) = setIfPresent(ref, "bgColor", hex(colour))

    /** Only where the style has a fontName attribute; empty means "inherit". */
    fun setFontName(ref: StyleRef, name: String) = setIfPresent(ref, "fontName", xmlText(name))

    /** Windows points; 0 or null writes "" (inherit). */
    fun setFontSize(ref: StyleRef, size: Int?) {
        if (has(ref, "fontName") || has(ref, "fontSize")) set(element(ref), "fontSize", size?.takeIf { it > 0 }?.toString().orEmpty())
    }

    /** Bold = 1, italic = 2, underline = 4; the first change of a style without fontStyle starts from 0. */
    fun setFontStyle(ref: StyleRef, bit: Int, on: Boolean) {
        if (!has(ref, "fontName") && !has(ref, "fontStyle")) return
        val value = if (on) fontStyle(ref) or bit else fontStyle(ref) and bit.inv()
        set(element(ref), "fontStyle", value.toString())
    }

    fun setUserKeywords(ref: StyleRef, words: String) {
        val element = element(ref) ?: return
        if (element.attribute("keywordClass") == null) return
        element.textContent = xmlText(words)
        isDirty = true
    }

    fun setUserExtensions(language: String, extensions: String) = set(lexer(language), "ext", xmlText(extensions))

    private fun setIfPresent(ref: StyleRef, name: String, value: String) {
        if (has(ref, name)) set(element(ref), name, value)
    }

    private fun set(element: Element?, name: String, value: String) {
        element ?: return
        element.setAttribute(name, value)
        isDirty = true
    }

    /** The whole document as UTF-8 XML. */
    fun xml(): ByteArray = buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\" ?>\n")
        var node = document.firstChild
        while (node != null) {
            write(node, this)
            if (node.nextSibling != null) append('\n')
            node = node.nextSibling
        }
        append('\n')
    }.toByteArray()

    @Throws(IOException::class)
    fun save(file: File) {
        file.writeAtomically(xml())
        isDirty = false
    }

    // Written by hand: Android's and the JVM's transformers differ in what they keep and how.
    private fun write(node: Node, out: StringBuilder) {
        when (node) {
            is Element -> {
                out.append('<').append(node.tagName)
                for (i in 0 until node.attributes.length) {
                    val attribute = node.attributes.item(i)
                    out.append(' ').append(attribute.nodeName).append("=\"")
                    escape(attribute.nodeValue, out, inAttribute = true)
                    out.append('"')
                }
                var child = node.firstChild
                if (child == null) {
                    out.append(" />")
                    return
                }
                out.append('>')
                while (child != null) {
                    write(child, out)
                    child = child.nextSibling
                }
                out.append("</").append(node.tagName).append('>')
            }
            // CDATA sections are Text too: written as escaped text, they read back the same.
            is Text -> escape(node.data, out, inAttribute = false)
            is Comment -> out.append("<!--").append(node.data).append("-->")
            is ProcessingInstruction -> if (node.target != "xml") out.append("<?").append(node.target).append(' ').append(node.data).append("?>")
        }
    }

    private fun escape(text: String, out: StringBuilder, inAttribute: Boolean) {
        for (c in text) {
            when {
                c == '&' -> out.append("&amp;")
                c == '<' -> out.append("&lt;")
                c == '>' -> out.append("&gt;")
                c == '"' && inAttribute -> out.append("&quot;")
                c == '\r' || (inAttribute && (c == '\n' || c == '\t')) -> out.append("&#").append(c.code).append(';')
                else -> out.append(c)
            }
        }
    }

    companion object {
        /** Scintilla BGR → upstream's "RRGGBB". */
        fun hex(bgr: Int): String = "%06X".format(((bgr and 0xFF) shl 16) or (bgr and 0xFF00) or ((bgr shr 16) and 0xFF))

        /** Without what XML cannot hold: a pasted control character would leave a file nothing can read. */
        fun xmlText(text: String): String = buildString {
            var i = 0
            while (i < text.length) {
                val c = text.codePointAt(i)
                if (c == 9 || c == 10 || c == 13 || c in 0x20..0xD7FF || c in 0xE000..0xFFFD || c >= 0x10000) appendCodePoint(c)
                i += Character.charCount(c)
            }
        }
    }
}
