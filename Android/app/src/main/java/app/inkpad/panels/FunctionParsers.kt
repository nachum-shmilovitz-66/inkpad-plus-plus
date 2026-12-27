package app.inkpad.panels

import android.content.res.AssetManager
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** The parsers that ship in the app (assets/upstream/functionList), read once; off the main thread. */
class FunctionParsers(private val assets: AssetManager) {
    private val cache = ConcurrentHashMap<String, List<FunctionParserDefinition>>()

    /** The parser for a langs.model.xml language, or null when it has none. */
    fun forLanguage(language: String): FunctionParserDefinition? = cache.getOrPut(FunctionParserDefinition.fileName(language)) {
        val data = try {
            assets.open("upstream/${FunctionParserDefinition.fileName(language)}").use { it.readBytes() }
        } catch (_: IOException) {
            null
        }
        listOfNotNull(data?.let(FunctionParserDefinition::parse))
    }.firstOrNull()
}
