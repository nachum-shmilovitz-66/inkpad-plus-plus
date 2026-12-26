package app.inkpad.core

import app.inkpad.generated.LanguageInfo
import app.inkpad.generated.languageTable
import org.w3c.dom.Document
import org.xml.sax.SAXException
import java.io.IOException
import java.io.InputStream

/** One `<Language>` entry from upstream's langs.model.xml. */
data class LanguageDefinition(
    val info: LanguageInfo,
    val extensions: List<String>,
    /** Keyword lists keyed by upstream keyword class index (instre1 = 0 … type7 = 8). */
    val keywords: Map<Int, String>,
    val commentLine: String?,
    val commentStart: String?,
    val commentEnd: String?,
    /** langs.model.xml tabSettings: low 7 bits the tab width, 0x80 "replace by spaces"; null = global. */
    val tabSettings: Int?,
    val backspaceUnindent: Boolean,
)

private val keywordClasses = listOf("instre1", "instre2", "type1", "type2", "type3", "type4", "type5", "type6", "type7")

/** upstream's keyword class names → index. */
fun keywordClassIndex(name: String): Int? {
    val index = keywordClasses.indexOf(name)
    if (index >= 0) return index
    if (name.length == 1 && name[0] in '0'..'8') return name[0] - '0'
    // substyle1…8 → 9…16: identifier lists for lexer substyles.
    if (!name.startsWith("substyle")) return null
    return name.removePrefix("substyle").toIntOrNull()?.takeIf { it in 1..8 }?.plus(8)
}

/** Languages from langs.model.xml merged with the built-in upstream language table. */
class LanguageCatalog(xml: ByteArray?) {
    constructor(xml: InputStream) : this(xml.readBytes())

    /** Empty when the data file is missing or refused. */
    val languages: Map<String, LanguageDefinition>
    private val byExtension = HashMap<String, String>()

    val plainText: LanguageInfo get() = languageTable[0]

    init {
        val infos = languageTable.associateBy { it.name }
        val definitions = LinkedHashMap<String, LanguageDefinition>()
        for (node in parse(xml)?.upstreamElements("Languages", "Language").orEmpty()) {
            val name = node.attribute("name") ?: continue
            val info = infos[name] ?: continue
            val extensions = node.attribute("ext").orEmpty().split(' ').filter { it.isNotEmpty() }.map { it.lowercase() }
            val keywords = HashMap<Int, String>()
            for (element in node.children("Keywords")) {
                val index = element.attribute("name")?.let(::keywordClassIndex) ?: continue
                keywords[index] = element.textContent.orEmpty()
            }
            definitions[name] = LanguageDefinition(
                info = info, extensions = extensions, keywords = keywords,
                commentLine = node.attribute("commentLine"),
                commentStart = node.attribute("commentStart"),
                commentEnd = node.attribute("commentEnd"),
                tabSettings = node.attribute("tabSettings")?.toIntOrNull()?.takeIf { it >= 0 },
                backspaceUnindent = node.attribute("backspaceUnindent") == "yes",
            )
            // First language to claim an extension wins, as in upstream's ordered lookup.
            for (extension in extensions) byExtension.putIfAbsent(extension, name)
        }
        languages = definitions
    }

    /** A language by its langs.model.xml name ("cpp", "python"…), as menus and sessions name it. */
    fun language(named: String): LanguageInfo? = languages[named]?.info ?: languageTable.firstOrNull { it.name == named }

    /**
     * Language for a file name (not a path), following upstream's getLangFromExt: special file
     * names first, then the Style Configurator's "User ext.", then langs.model.xml's extensions.
     */
    fun language(fileName: String?, userExtensions: Map<String, List<String>>): LanguageInfo {
        if (fileName == null) return plainText
        LanguageDetector.fileNames[fileName.lowercase()]?.let { languages[it] }?.let { return it.info }
        val extension = extensionOf(fileName)
        if (extension.isEmpty()) return plainText
        val user = userExtensions.entries.firstOrNull { extension in it.value }?.key?.let { languages[it] }
        return (user ?: byExtension[extension]?.let { languages[it] })?.info ?: plainText
    }

    /**
     * The extension or file name first; for a plain-text result, the first line ("#!/bin/bash",
     * "<?xml" …), as upstream's detectLanguageFromTextBeginning.
     */
    fun language(fileName: String?, content: ByteArray, userExtensions: Map<String, List<String>>): LanguageInfo {
        val byName = language(fileName, userExtensions)
        if (byName.name != plainText.name) return byName
        return LanguageDetector.fromTextBeginning(content)?.let(::language) ?: byName
    }

    /** As on the Mac: a leading dot starts a hidden file's name, not an extension. */
    private fun extensionOf(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0) return ""
        return fileName.substring(dot + 1).takeUnless { ' ' in it }.orEmpty().lowercase()
    }

    private fun parse(xml: ByteArray?): Document? = try {
        xml?.let(SafeXml::parse)
    } catch (_: SafeXmlException) {
        null
    } catch (_: SAXException) {
        null
    } catch (_: IOException) {
        null
    }
}
