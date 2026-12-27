package app.inkpad.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.xml.sax.SAXException

/** Theme and other XML from anywhere is read without DTDs, entities or unbounded size. */
class SafeXmlTest {
    private val theme = """<?xml version="1.0" encoding="UTF-8"?>
<NotepadPlus><GlobalStyles><WidgetStyle name="Default Style" styleID="32" /></GlobalStyles></NotepadPlus>"""

    private fun assertRefused(data: ByteArray) {
        assertThrows(SafeXmlException.DeclaresEntities::class.java) { SafeXml.parse(data) }
    }

    @Test
    fun anOrdinaryThemeLoads() {
        assertEquals(1, SafeXml.parse(theme.toByteArray()).getElementsByTagName("WidgetStyle").length)
        assertEquals(1, SafeXml.parse(theme.byteInputStream()).getElementsByTagName("WidgetStyle").length)
    }

    @Test
    fun externalEntitiesAreRefused() {
        val xxe = """<?xml version="1.0"?>
<!DOCTYPE x [<!ENTITY e SYSTEM "file:///etc/hosts">]>
<NotepadPlus><GlobalStyles><WidgetStyle name="&e;" /></GlobalStyles></NotepadPlus>"""
        assertRefused(xxe.toByteArray())
    }

    @Test(timeout = 1000)
    fun entityBombsAreRefusedAtOnce() {
        val bomb = StringBuilder("<?xml version=\"1.0\"?>\n<!DOCTYPE lolz [\n<!ENTITY lol \"lol\">\n")
        for (level in 1..9) {
            bomb.append("<!ENTITY lol$level \"").append("&lol${if (level == 1) "" else "${level - 1}"};".repeat(10)).append("\">\n")
        }
        bomb.append("]>\n<NotepadPlus>&lol9;</NotepadPlus>")
        assertRefused(bomb.toString().toByteArray())
    }

    @Test
    fun declarationsAreFoundInAnyCaseAndInUtf16() {
        assertRefused("<!doctype x><a/>".toByteArray())
        assertRefused("<a/><!Entity x \"y\">".toByteArray())
        val utf16 = "<?xml version=\"1.0\" encoding=\"UTF-16\"?><!DOCTYPE x [<!ENTITY e SYSTEM \"file:///etc/hosts\">]><a>&e;</a>"
        assertRefused(utf16.toByteArray(Charsets.UTF_16LE))
        assertRefused(utf16.toByteArray(Charsets.UTF_16))
    }

    @Test
    fun anEncodingThatCouldHideDeclarationsIsRefused() {
        assertThrows(SAXException::class.java) { SafeXml.parse("<?xml version=\"1.0\" encoding=\"cp037\"?><a/>".toByteArray()) }
    }

    @Test
    fun malformedXmlThrows() {
        assertThrows(SAXException::class.java) { SafeXml.parse("<a><b></a>".toByteArray()) }
    }

    @Test
    fun deeplyNestedXmlIsRefused() {
        fun nested(depth: Int) = ("<a>".repeat(depth) + "</a>".repeat(depth)).toByteArray()
        assertEquals("a", SafeXml.parse(nested(100)).documentElement.tagName)
        for (depth in listOf(101, 200_000)) assertThrows(SAXException::class.java) { SafeXml.parse(nested(depth)) }
        val deepLater = "<a><b/><c>x</c>${"<d>".repeat(100)}${"</d>".repeat(100)}</a>"
        assertThrows(SAXException::class.java) { SafeXml.parse(deepLater.toByteArray()) }
        SafeXml.parse("<a>${"<b><c/></b>".repeat(1000)}</a>".toByteArray())
    }

    @Test
    fun oversizedFilesAreNotParsed() {
        val big = ByteArray(SafeXml.MAXIMUM_SIZE + 10)
        val fromBytes = assertThrows(SafeXmlException.TooLarge::class.java) { SafeXml.parse(big) }
        assertEquals(SafeXml.MAXIMUM_SIZE + 10, fromBytes.size)
        val fromStream = assertThrows(SafeXmlException.TooLarge::class.java) { SafeXml.parse(big.inputStream()) }
        assertEquals(SafeXml.MAXIMUM_SIZE + 1, fromStream.size)
    }

    @Test
    fun everyDataFileStillLoads() {
        for (file in listOf(TestData.langs, TestData.stylers) + TestData.themes()) SafeXml.parse(file.readBytes())
    }
}
