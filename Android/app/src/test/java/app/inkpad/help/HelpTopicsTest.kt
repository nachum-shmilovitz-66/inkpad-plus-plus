package app.inkpad.help

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HelpTopicsTest {
    private val topics = HelpTopics.parse(TestAssets.text("help/en.json"))
    private fun found(query: String) = HelpTopics.search(topics, query).map { it.id }

    @Test
    fun theFileHasEveryTopicOnce() {
        val needed = listOf(
            "files", "tabs", "saving", "encodings", "search", "regex", "find-in-files", "marks", "languages", "themes", "editing", "column", "macros",
            "shortcuts", "panels", "split", "feedback", "updates",
        )
        assertEquals(needed, topics.map { it.id })
        for (topic in topics) assertTrue(topic.id, topic.title.isNotBlank() && topic.body.isNotEmpty() && topic.body.none { it.isBlank() })
    }

    @Test
    fun theTextsNeverNameTheOriginal() {
        val name = "note" + "pad"
        val texts = listOf("assets/help/en.json", "assets/help/changes-en.json", "res/values/strings_help.xml").map(TestAssets::source)
        for (text in texts) assertFalse(text.contains(name, ignoreCase = true))
    }

    @Test
    fun searchNeedsEveryWordInAnyCaseAndAccent() {
        assertEquals("regex", found("REGULAR expréssions").first())
        assertTrue("updates" in found("green dot"))
        assertEquals(emptyList<String>(), found("green zebra"))
        assertEquals(topics.size, found("  ").size)
    }

    @Test
    fun aMatchInTheTitleComesFirst() {
        val list = listOf(HelpTopic("a", "Other", listOf("About tabs")), HelpTopic("b", "Tabs", listOf("Text")))
        assertEquals(listOf("b", "a"), HelpTopics.search(list, "tab").map { it.id })
    }

    @Test
    fun aBrokenFileGivesNoTopics() = assertEquals(emptyList<HelpTopic>(), HelpTopics.parse("[{\"id\": 1"))

    @Test
    fun everyStringOfThisPartHasThePrefix() {
        val names = Regex("<string name=\"([^\"]+)\"").findAll(TestAssets.source("res/values/strings_help.xml")).map { it.groupValues[1] }.toList()
        assertTrue(names.size > 50)
        assertEquals(emptyList<String>(), names.filter { !it.startsWith("help_") })
    }
}
