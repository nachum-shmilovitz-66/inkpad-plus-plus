package app.inkpad

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every text of the app is a resource, is used, and says something. */
class TextsTest {
    private val main = File("src/main")
    private val sources = main.resolve("java").walkTopDown().filter { it.extension == "kt" }.associateWith { it.readText() }
    private val resources = main.resolve("res").walkTopDown().filter { it.extension == "xml" }.toList() + main.resolve("AndroidManifest.xml")

    /** name to text, of every values file. */
    private val texts: List<Pair<String, String>> = main.resolve("res/values").listFiles { file -> file.name.startsWith("strings") }!!.flatMap { file ->
        val children = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement.childNodes
        (0 until children.length).map(children::item).filter { it.nodeName == "string" || it.nodeName == "plurals" }
            .map { it.attributes.getNamedItem("name").nodeValue to it.textContent.trim() }
    }

    @Test fun namesAreUniqueAndTextsAreNotEmpty() {
        assertEquals(emptyList<String>(), texts.groupingBy { it.first }.eachCount().filter { it.value > 1 }.keys.toList())
        assertEquals(emptyList<String>(), texts.filter { it.second.isEmpty() }.map { it.first })
    }

    @Test fun everyTextIsUsed() {
        val used = Regex("""R\.(?:string|plurals)\.(\w+)""").let { name -> sources.values.flatMap { name.findAll(it) }.map { it.groupValues[1] } } +
            Regex("""@string/(\w+)""").let { name -> resources.flatMap { name.findAll(it.readText()) }.map { it.groupValues[1] } }
        assertEquals(emptyList<String>(), texts.map { it.first } - used.toSet())
    }

    @Test fun noTextIsWrittenInTheCode() {
        val literal = Regex("""\b(?:Text|SettingsCard|Page|SwitchRow|CheckRow|FilledAction|OutlinedAction)\(\s*"[^"$]*[A-Za-z]{2}|contentDescription\s*=\s*"[^"$]*[A-Za-z]{2}""")
        val found = sources.flatMap { (file, text) -> literal.findAll(text).map { "${file.name}: ${it.value}" } }
        assertEquals(emptyList<String>(), found)
    }

    @Test fun theEditorsOriginIsNotNamed() {
        val name = "notepad" + "++"
        val found = (sources.keys + resources + main.resolve("assets").walkTopDown().filter { it.extension == "json" })
            .filter { name in it.readText().lowercase() }
        assertTrue("named in $found", found.isEmpty())
    }
}
