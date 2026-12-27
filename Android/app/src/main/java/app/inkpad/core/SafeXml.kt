package app.inkpad.core

import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.ParserConfigurationException

/** Why [SafeXml] refused a file without parsing it. */
sealed class SafeXmlException : Exception() {
    /** At least `size` bytes, more than any real theme. */
    class TooLarge(val size: Int) : SafeXmlException()

    /** The file declares a DTD or entities, which Inkpad++ data files never do. */
    class DeclaresEntities : SafeXmlException()
}

/**
 * Loads XML that may come from anywhere (themes downloaded from the internet, a user
 * stylers.xml). upstream's data files never declare a DTD or entities, so any that do are refused
 * before the parser sees them: no local file pulled in by an external entity, no entity expansion
 * bomb. Malformed XML throws [SAXException].
 */
object SafeXml {
    /** upstream's largest data file (langs.model.xml) is well under 1 MB. */
    const val MAXIMUM_SIZE = 5 * 1024 * 1024

    /** upstream's files have a handful of levels. Whoever walks through a document recursively needs a limit. */
    const val MAXIMUM_DEPTH = 100

    /** Reads at most one byte more than allowed; the caller closes the stream. */
    fun parse(stream: InputStream): Document {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (out.size() <= MAXIMUM_SIZE) {
            val count = stream.read(buffer, 0, minOf(buffer.size, MAXIMUM_SIZE + 1 - out.size()))
            if (count < 0) break
            out.write(buffer, 0, count)
        }
        return parse(out.toByteArray())
    }

    fun parse(data: ByteArray): Document {
        if (data.size > MAXIMUM_SIZE) throw SafeXmlException.TooLarge(data.size)
        check(data)
        val factory = DocumentBuilderFactory.newInstance()
        // Extra protection where the parser has it; Android's throws for what it does not know.
        attempt { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        attempt { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
        attempt { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        attempt { factory.isXIncludeAware = false }
        attempt { factory.isExpandEntityReferences = false }
        val builder = factory.newDocumentBuilder()
        builder.setEntityResolver { _, _ -> InputSource(StringReader("")) }
        // The default handler prints parse errors; this one only throws the fatal ones.
        builder.setErrorHandler(DefaultHandler())
        val document = try {
            builder.parse(ByteArrayInputStream(data))
        } catch (_: StackOverflowError) {   // Android's parser calls itself for every level
            throw SAXException()
        }
        if (isTooDeep(document)) throw SAXException()
        return document
    }

    /** Goes through the elements one after the other, not recursively. */
    private fun isTooDeep(document: Document): Boolean {
        var depth = 0
        var node: Node = document
        while (depth <= MAXIMUM_DEPTH) {
            val child = node.firstChild
            if (child != null) {
                node = child
                depth++
                continue
            }
            while (node.nextSibling == null) {
                node = node.parentNode ?: return false
                depth--
            }
            node = node.nextSibling
        }
        return true
    }

    /**
     * Refuses `<!DOCTYPE` and `<!ENTITY` in any case and in UTF-16 too, and any declared encoding
     * (EBCDIC, say) that could hide them from this check.
     */
    fun check(data: ByteArray) {
        val bytes = ByteArray(data.size)
        var count = 0
        for (byte in data) if (byte != 0.toByte()) bytes[count++] = byte
        val text = String(bytes, 0, count, Charsets.ISO_8859_1)
        if (text.contains("<!DOCTYPE", ignoreCase = true) || text.contains("<!ENTITY", ignoreCase = true)) {
            throw SafeXmlException.DeclaresEntities()
        }
        val declared = declaredEncoding.find(text.take(200))?.groupValues?.get(1)
        if (declared != null && !plainEncoding.matches(declared)) throw SAXException()
    }

    private val declaredEncoding = Regex("""<\?xml[^>]*?encoding\s*=\s*["']([^"']*)""")
    private val plainEncoding = Regex("""(?i)utf-?8|utf-?16(le|be)?|us-ascii|windows-125\d|iso-8859-\d{1,2}""")

    private fun attempt(configure: () -> Unit) {
        try {
            configure()
        } catch (_: ParserConfigurationException) {
        } catch (_: UnsupportedOperationException) {
        }
    }
}

/** The child elements called `name`, in document order. */
internal fun Element.children(name: String): List<Element> =
    (0 until childNodes.length).map(childNodes::item).filterIsInstance<Element>().filter { it.tagName == name }

/** The attribute's value, or null when the element does not have it. */
internal fun Element.attribute(name: String): String? = getAttributeNode(name)?.value

/** The elements at `/NotepadPlus/section/name`, upstream's data file layout. */
internal fun Document.upstreamElements(section: String, name: String): List<Element> {
    val root = documentElement?.takeIf { it.tagName == "NotepadPlus" } ?: return emptyList()
    return root.children(section).flatMap { it.children(name) }
}
