package app.inkpad.feedback

import app.inkpad.app.writeAtomically
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import kotlin.random.Random
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Why a kept report is no longer tried. */
@Serializable
enum class StopReason {
    @SerialName("refused") REFUSED,
    @SerialName("tries") TOO_MANY_TRIES,
    @SerialName("expired") EXPIRED,
}

/** A report that couldn't be sent. */
@Serializable
data class KeptReport(
    val id: String,
    /** When Send was pressed. */
    val written: Long,
    /** The message's first words, for the list. */
    val preview: String,
    /** The request's size, counted against the 30 MB. */
    val bytes: Long,
    /** Tries that reached a server (the user's own Send included). */
    val tries: Int = 0,
    /** Index into [FeedbackOutbox.DELAYS] for the next wait. */
    val step: Int = 0,
    val nextTry: Long,
    /** The last try found no connection: the network coming back may bring an early one. */
    val offline: Boolean = false,
    /** The service itself asked to wait: not even opening the app brings an early try. */
    val asked: Boolean = false,
    val stopped: StopReason? = null,
    /** The service's own words, for [StopReason.REFUSED]. */
    val reason: String = "",
) {
    val isWaiting: Boolean get() = stopped == null
}

/** What an email needs of a kept report. */
class EmailParts(val subject: String, val body: String, val zipName: String, val zip: ByteArray)

/**
 * Reports that couldn't be sent, kept in the app's private folder until they go out: `<id>.request` (the finished request, zip
 * included) and `<id>.json` (what the list shows and the retry state). At most 5 reports, 14 days and 30 MB in all; one that got too
 * old isn't tried any more and is deleted once the feedback page has shown it.
 */
class FeedbackOutbox(
    val folder: File,
    private val now: () -> Long = System::currentTimeMillis,
    /** The ±20 % spread on each wait. */
    private val spread: () -> Double = { Random.nextDouble(0.8, 1.2) },
) {
    /** Every kept report, oldest first; reports past 14 days are marked as too old. */
    @Synchronized
    fun items(): List<KeptReport> = folder.list().orEmpty().filter { it.endsWith(INFO) }.mapNotNull { load(it.removeSuffix(INFO)) }
        .sortedWith(compareBy({ it.written }, { it.id }))

    /** The reports still being tried. */
    val waiting: List<KeptReport> get() = items().filter { it.isWaiting }

    /** Whether a report of this size fits. Nothing older is ever dropped for it. */
    fun canKeep(bytes: Long): Boolean = items().let { all -> all.size < MAX_ITEMS && all.sumOf { it.bytes } + bytes <= MAX_BYTES }

    /** The finished request, the same on every try. */
    @Synchronized
    fun request(id: String): ByteArray? = try {
        if (load(id) == null) null else requestFile(id).readBytes()
    } catch (_: IOException) {
        null
    }

    fun emailParts(id: String): EmailParts? = try {
        val fields = Json.parseToJsonElement(String(request(id) ?: return null, Charsets.UTF_8)) as JsonObject
        fun field(name: String) = fields.getValue(name).jsonPrimitive.content
        EmailParts(
            field("subject"), field("body"), FeedbackAttachments.fileName(field("zipName")).ifEmpty { "feedback.zip" },
            Base64.getDecoder().decode(field("zipBase64")),
        )
    } catch (_: IllegalArgumentException) { // not JSON, or not Base64
        null
    } catch (_: NoSuchElementException) {
        null
    }

    /** Keeps a report whose Send got [answer]. Throws when it can't be written; the caller checks [canKeep] first. */
    @Synchronized
    @Throws(IOException::class)
    fun keep(report: FeedbackReport, message: String, answer: FeedbackAnswer.Later): KeptReport {
        require(FeedbackService.isId(report.id))
        prepareFolder()
        val time = now()
        val request = FeedbackService.request(report.writtenAt(time))
        val item = KeptReport(
            report.id, time, preview(message), request.size.toLong(), tries = if (answer.offline) 0 else 1, nextTry = time + wait(0),
            offline = answer.offline, asked = answer.asked,
        )
        try {
            requestFile(report.id).writeAtomically(request)
            save(item)
        } catch (e: IOException) {
            remove(report.id)
            throw e
        }
        return item
    }

    /**
     * Records the answer to a later try: a sent report is deleted, a refused one stops with the reason, any other waits for the next
     * step (after 10 tries that reached a server it stops). Does nothing for a report that was deleted while it was tried.
     */
    @Synchronized
    fun record(answer: FeedbackAnswer, id: String): KeptReport? {
        val item = load(id) ?: return null
        val changed = when (answer) {
            FeedbackAnswer.Sent -> {
                remove(id)
                return null
            }
            is FeedbackAnswer.Refused -> item.copy(stopped = StopReason.REFUSED, reason = answer.reason)
            is FeedbackAnswer.Later -> {
                val tries = item.tries + if (answer.offline) 0 else 1
                if (tries >= MAX_SERVER_TRIES) {
                    item.copy(tries = tries, stopped = StopReason.TOO_MANY_TRIES)
                } else {
                    val step = item.step + 1
                    item.copy(tries = tries, step = step, nextTry = now() + wait(step), offline = answer.offline, asked = answer.asked)
                }
            }
        }
        try {
            save(changed)
        } catch (_: IOException) {
            // The next start tries it again.
        }
        return changed
    }

    @Synchronized
    fun remove(id: String) {
        if (!FeedbackService.isId(id)) return
        File(folder, id + INFO).delete()
        requestFile(id).delete()
    }

    /** Deletes the reports that got too old, once the feedback page has shown them. */
    @Synchronized
    fun forgetExpired() = items().filter { it.stopped == StopReason.EXPIRED }.forEach { remove(it.id) }

    /** Deletes what is left of interrupted writes. */
    @Synchronized
    fun tidy() {
        val known = items().flatMap { listOf(it.id + INFO, it.id + REQUEST) }.toSet()
        folder.listFiles().orEmpty().filter { it.name !in known }.forEach { it.delete() }
    }

    private fun wait(step: Int) = (DELAYS[minOf(step, DELAYS.size - 1)] * spread()).toLong()

    private fun requestFile(id: String) = File(folder, id + REQUEST)

    private fun load(id: String): KeptReport? {
        if (!FeedbackService.isId(id) || !requestFile(id).isFile) return null
        val item = try {
            Json.decodeFromString<KeptReport>(File(folder, id + INFO).readText())
        } catch (_: IOException) {
            return null
        } catch (_: SerializationException) {
            return null
        }
        if (item.id != id) return null
        // A clock that was set back does not make a report old.
        if (!item.isWaiting || now() - item.written <= MAX_AGE) return item
        return item.copy(stopped = StopReason.EXPIRED).also {
            try {
                save(it)
            } catch (_: IOException) {
                // Found too old again next time.
            }
        }
    }

    @Throws(IOException::class)
    private fun save(item: KeptReport) = File(folder, item.id + INFO).writeAtomically(Json.encodeToString(item).toByteArray())

    /** Only this app may look inside, whatever the files' own rights are. */
    @Throws(IOException::class)
    private fun prepareFolder() {
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("no folder")
        Files.setPosixFilePermissions(folder.toPath(), PosixFilePermissions.fromString("rwx------"))
    }

    companion object {
        const val MAX_ITEMS = 5
        const val MAX_AGE = 14L * 24 * 3600 * 1000
        const val MAX_BYTES = 30L * 1024 * 1024
        const val MAX_SERVER_TRIES = 10
        private const val MINUTE = 60_000L

        /** The waits after each failed try: 1, 5 and 30 minutes, 3 hours, then every 6 hours. */
        val DELAYS = listOf(MINUTE, 5 * MINUTE, 30 * MINUTE, 180 * MINUTE, 360 * MINUTE)
        private const val INFO = ".json"
        private const val REQUEST = ".request"

        fun preview(message: String): String {
            val flat = message.lineSequence().filter { it.isNotEmpty() }.joinToString(" ").trim()
            return if (flat.length > 60) Feedback.cut(flat, 60) + "…" else flat
        }
    }
}
