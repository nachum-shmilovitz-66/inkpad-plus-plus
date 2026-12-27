package app.inkpad.help

import java.text.Normalizer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

@Serializable
data class HelpTopic(val id: String, val title: String, val body: List<String>)

/** The help texts (assets/help/<language>.json) and their search. */
object HelpTopics {
    fun parse(json: String): List<HelpTopic> = try {
        Json.decodeFromString(json)
    } catch (_: SerializationException) {
        emptyList()
    }

    /** The topics with every word of [query], in any case and with or without accents; those with all of them in the title come first. */
    fun search(topics: List<HelpTopic>, query: String): List<HelpTopic> {
        val words = plain(query).split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return topics
        fun has(text: String) = plain(text).let { plain -> words.all { it in plain } }
        return topics.filter { has(it.title + " " + it.body.joinToString(" ")) }.sortedByDescending { has(it.title) }
    }

    private val MARKS = Regex("""\p{Mn}+""")

    private fun plain(text: String) = MARKS.replace(Normalizer.normalize(text, Normalizer.Form.NFD), "").lowercase().replace(Regex("""\s+"""), " ")
}
