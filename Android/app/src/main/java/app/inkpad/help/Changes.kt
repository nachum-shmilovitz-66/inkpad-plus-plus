package app.inkpad.help

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** Versions such as 1.10.2, compared by their numbers: 1.10 is newer than 1.9. */
object Versions {
    const val PATTERN = """\d{1,9}\.\d{1,9}\.\d{1,9}"""
    private val VERSION = Regex(PATTERN)

    fun isVersion(text: String) = VERSION.matches(text)

    /** False when either isn't a version. */
    fun isNewer(version: String, than: String): Boolean {
        if (!isVersion(version) || !isVersion(than)) return false
        val pairs = version.split('.').map(String::toInt) zip than.split('.').map(String::toInt)
        return pairs.firstOrNull { (a, b) -> a != b }?.let { (a, b) -> a > b } ?: false
    }
}

/** What changed in one version: at most five short lines of plain text. */
@Serializable
data class VersionChanges(val version: String, val lines: List<String>)

/**
 * What to do at a start: the versions to show ([changes], newest first; empty for no card), the version this person had ([since],
 * null when unknown), and whether to store the running version at once. With a card it is stored when the card is on the screen, so
 * that an app that ends early shows it again.
 */
data class ChangesPlan(val changes: List<VersionChanges>, val since: String?, val rememberNow: Boolean)

/** What changed since the version this person had: shown once, after an update, and nowhere else. */
object Changes {
    const val MAX_LINES = 5

    /** Empty when the text isn't what it should be. */
    fun parse(json: String): List<VersionChanges> = try {
        Json.decodeFromString(json)
    } catch (_: SerializationException) {
        emptyList()
    }

    /** [last] is null when none was stored; [updated] then tells an update from a first install. */
    fun decide(last: String?, updated: Boolean, current: String, all: List<VersionChanges>): ChangesPlan {
        val known = last?.takeIf(Versions::isVersion)
        val nothing = ChangesPlan(emptyList(), null, rememberNow = last != current)
        // The same version, an older one put back, or a first install.
        if (known != null && !Versions.isNewer(current, known) || known == null && !updated) return nothing
        val changes = all.filter { entry ->
            entry.lines.isNotEmpty() && !Versions.isNewer(entry.version, current) &&
                // Earlier version unknown: only what the running one brought is sure to be new.
                if (known != null) Versions.isNewer(entry.version, known) else entry.version == current
        }
        return if (changes.isEmpty()) nothing else ChangesPlan(changes, known, rememberNow = false)
    }
}
