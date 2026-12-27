package app.inkpad.update

import app.inkpad.help.Versions
import java.net.URI
import java.net.URISyntaxException
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** A published version and its APK. */
data class Release(val version: String, val url: String, val size: Long, val sha256: String, val notes: List<String> = emptyList())

enum class CheckFailure {
    /** Nothing answered. */
    OFFLINE,

    /** GitHub asks to wait. */
    LIMITED,

    /** The newest release has nothing for Android, for example one that was made for the Mac only. */
    NO_FILE,
    OTHER,
}

/** What a check found. Anything that isn't a clear answer is [Failed], never "the newest version". */
sealed interface CheckResult {
    data class Found(val release: Release) : CheckResult

    /** [until] is for [CheckFailure.LIMITED]; [detail] is for the log. */
    data class Failed(val failure: CheckFailure, val until: Long = 0, val detail: String = "") : CheckResult
}

/** What is kept between starts. Only an answer changes what is known, so a failed check neither shows nor hides the dot. */
@Serializable
data class UpdateMemory(
    /** The newer version, or null: decides the green dot and the cards. */
    val known: String? = null,
    val notes: List<String> = emptyList(),
    /** The version "Later" was tapped for. */
    val later: String? = null,
    /** When GitHub last answered, or 0. */
    val lastChecked: Long = 0,
    /** Nothing is asked before this time. */
    val limitedUntil: Long = 0,
    /** Since when Android's page for allowing installs is open, or 0: Android may end the app meanwhile. */
    val waitingSince: Long = 0,
) {
    /** The version for the card on the first screen. */
    val notice: String? get() = known.takeIf { it != later }

    /** At a start: once the known version is installed, it is no news. */
    fun started(current: String) = if (known != null && Versions.isNewer(known, current)) this else copy(known = null, notes = emptyList())

    fun after(result: CheckResult, current: String, now: Long): UpdateMemory = when (result) {
        is CheckResult.Found ->
            copy(known = result.release.version, notes = result.release.notes, lastChecked = now, limitedUntil = 0).started(current)
        is CheckResult.Failed -> if (result.failure == CheckFailure.LIMITED) copy(limitedUntil = result.until) else this
    }
}

/**
 * The rules of the update check, for a public repository on GitHub. Every release carries `latest.json`, made by
 * scripts/release-files.py: `{"version": "1.2.3", "notes": ["..."], "files": [{"name", "size", "sha256"}]}`. Its files may be of any
 * platform; the app takes only its own. A download has no hourly limit; asking api.github.com has one of 60 for the whole network.
 */
object Updates {
    private const val REPOSITORY = "https://github.com/nachum-shmilovitz-66/inkpad-plus-plus"
    const val PAGE = "$REPOSITORY/releases"
    private const val ABOUT = "latest.json"
    const val LATEST = "$PAGE/latest/download/$ABOUT"
    const val MAX_APK = 100L * 1024 * 1024
    const val HOUR = 3600_000L
    private const val DAY = 24 * HOUR
    private const val LONGEST_LIMIT = 2 * HOUR
    private const val MAX_NOTES = 5
    private const val MAX_NOTE = 160

    private val OWN_ABOUT = Regex(Regex.escape("$PAGE/download/v") + "(${Versions.PATTERN})" + Regex.escape("/$ABOUT"))
    private val DIGEST = Regex("[0-9a-f]{64}")
    private val DOWNLOAD_HOSTS = setOf("release-assets.githubusercontent.com", "objects.githubusercontent.com")
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private class About(val version: String, val notes: List<String> = emptyList(), val files: List<AboutFile> = emptyList())

    @Serializable
    private class AboutFile(val name: String, val size: Long = 0, val sha256: String = "")

    /** GitHub keeps the "+" in a file's name; in an address it is written as %2B. */
    fun fileName(version: String) = "Inkpad++-$version.apk"
    fun address(version: String) = "$PAGE/download/v$version/" + fileName(version).replace("+", "%2B")

    /** Reads the last answer on the way from [LATEST]; [from] is the release's own address of the file, once GitHub has named one. */
    fun result(status: Int, body: String, now: Long, from: String?, header: (String) -> String?): CheckResult {
        limitedUntil(status, now, header)?.let { return CheckResult.Failed(CheckFailure.LIMITED, it) }
        return when {
            status == 200 -> release(body, from)
            // A release was named, but it has no such file: made before Android's first version, or for another platform only.
            status == 404 && from != null -> CheckResult.Failed(CheckFailure.NO_FILE, detail = "the release has no $ABOUT")
            else -> CheckResult.Failed(CheckFailure.OTHER, detail = "HTTP $status")
        }
    }

    private fun release(body: String, from: String?): CheckResult {
        fun unusable(why: String) = CheckResult.Failed(CheckFailure.OTHER, detail = why)
        val about = try {
            json.decodeFromString<About>(body)
        } catch (_: SerializationException) {
            return unusable("not readable")
        }
        val version = about.version
        if (!Versions.isVersion(version)) return unusable("no version")
        if (from == null || OWN_ABOUT.matchEntire(from)?.groupValues?.get(1) != version) return unusable("another release's file")
        val apk = about.files.firstOrNull { it.name == fileName(version) } ?: return CheckResult.Failed(CheckFailure.NO_FILE, detail = "no APK")
        if (apk.size !in 1..MAX_APK || !DIGEST.matches(apk.sha256)) return unusable("no usable size or checksum")
        // The address is made here, so the answer can't lead to another place.
        return CheckResult.Found(Release(version, address(version), apk.size, apk.sha256, notes(about.notes)))
    }

    /** Until when GitHub asks to wait, or null when the answer isn't about its limit. */
    fun limitedUntil(status: Int, now: Long, header: (String) -> String?): Long? {
        val wait = header("retry-after")?.trim()?.toLongOrNull()
        val limited = status == 429 || (status == 403 && (wait != null || header("x-ratelimit-remaining")?.trim() == "0"))
        if (!limited) return null
        val until = when {
            wait != null -> if (wait in 0..LONGEST_LIMIT) now + wait * 1000 else 0
            else -> header("x-ratelimit-reset")?.trim()?.toLongOrNull()?.takeIf { it in 0..Long.MAX_VALUE / 1000 }?.times(1000) ?: 0
        }
        // The phone's clock may be wrong, and the time then impossible.
        return if (limitHolds(until, now)) until else now + HOUR
    }

    fun limitHolds(until: Long, now: Long) = until - now in 1..LONGEST_LIMIT

    /** The daily look while the app stays open; an hour after one that failed. A clock that was set back starts again. */
    fun dailyDue(now: Long, lastChecked: Long, lastTry: Long) = now - lastChecked !in 0 until DAY && now - lastTry !in 0 until HOUR

    /** Where the check may be led: from [LATEST] to the same file of one release, and from there to GitHub's file storage. */
    fun isNextStep(from: String, to: String) = if (from == LATEST) OWN_ABOUT.matches(to) else OWN_ABOUT.matches(from) && isDownload(to)

    /** A download may be redirected only to GitHub's file storage, over HTTPS. */
    fun isDownload(url: String): Boolean {
        val uri = try {
            URI(url)
        } catch (_: URISyntaxException) {
            return false
        }
        return uri.scheme == "https" && uri.host in DOWNLOAD_HOSTS && uri.userInfo == null && (uri.port == -1 || uri.port == 443)
    }

    /** Up to five plain lines: never links or lines about the files. */
    fun notes(lines: List<String>): List<String> = lines.asSequence()
        .map { line -> line.take(1000).map { if (it.isISOControl()) ' ' else it }.joinToString("").trim() }
        .filter { line -> line.isNotEmpty() && listOf("http://", "https://", "www.", ".apk", "sha256").none { line.contains(it, ignoreCase = true) } }
        .map { if (it.length > MAX_NOTE) it.take(MAX_NOTE - 1).trimEnd() + "…" else it }
        .take(MAX_NOTES).toList()
}
