package app.inkpad.feedback

import app.inkpad.app.KeyValueStore
import app.inkpad.help.Http
import app.inkpad.help.HttpRequest
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.roundToInt
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Send Feedback, as on the other platforms: the message, the app and system info, the newest app logs, a screenshot and the attached
 * files go into one zip, which is posted to the user's shared feedback service. The report's own words are English everywhere: the
 * developer reads them.
 */
object Feedback {
    const val ADDRESS = "shmilovitz.feedback@gmail.com"

    /** The name the feedback service files the report under. */
    const val APP = "Inkpad++"

    /** The newest logs go along, up to this much before compression. */
    const val MAX_LOG_BYTES = 50L * 1024 * 1024

    /** An email keeps the message short; the whole message is in the zip. */
    const val MAX_BODY_MESSAGE = 1500
    const val MAX_LINE = 100
    private const val MORE = "(the whole message is in the attached zip)"

    /** The setting the contact is remembered under, filled in next time. */
    const val CONTACT_KEY = "FeedbackContact"
    private val STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT)
    private val WRITTEN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm xxx", Locale.ROOT)

    fun subject(version: String) = "$APP feedback ($version, Android)"

    /** One line of at most [max] characters: control characters become spaces, then trimmed. */
    fun oneLine(text: String?, max: Int = MAX_LINE): String {
        val line = text.orEmpty().replace("\r\n", " ").map { if (it.isISOControl()) ' ' else it }.joinToString("").trim()
        return cut(line, max).trimEnd()
    }

    /** At most [max] characters, never half of an emoji. */
    fun cut(text: String, max: Int): String {
        if (text.length <= max) return text
        return text.take(if (text[max - 1].isHighSurrogate()) max - 1 else max)
    }

    /** What is kept and sent of the contact typed: null once the field is empty. */
    fun rememberedContact(typed: String): String? = oneLine(typed).ifEmpty { null }

    fun savedContact(values: KeyValueStore): String = values[CONTACT_KEY].orEmpty()

    /** Remembers the contact typed for a send; an empty field forgets it. */
    fun saveContact(typed: String, values: KeyValueStore) {
        values[CONTACT_KEY] = rememberedContact(typed)
    }

    /** The app and system, plus one line of app state; never a file's name. The machine's name tells reports apart. */
    fun info(version: String, openTabs: Int, system: String, machine: String): String = listOf(
        "Application: $APP $version (Android, phone and tablet app)", system, "Open tabs: $openTabs", "Machine: ${oneLine(machine)}",
    ).joinToString("\n")

    /** The report's text: the message, a line naming the zip, and the app info. */
    fun body(message: String, info: String, zipName: String): String {
        val text = message.trim()
        val short = if (text.length > MAX_BODY_MESSAGE) "${cut(text, MAX_BODY_MESSAGE)}… $MORE" else text
        return listOf(short, "Attached: $zipName", "—\n$info").filter { it.isNotEmpty() }.joinToString("\n\n")
    }

    /** The line that a report which goes out later gets in its info block. */
    fun written(time: Long, zone: ZoneId = ZoneId.systemDefault()): String = "Written: " + WRITTEN.format(Instant.ofEpochMilli(time).atZone(zone))

    /**
     * message.txt, info.txt, the newest logs (when given a folder), screenshot.png (when given) and attachments/<name>.
     * Two in the same second get -2, -3, ...
     */
    @Throws(IOException::class)
    fun writeZip(
        folder: File, now: Long, message: String, info: String, logDirectory: File?, screenshot: ByteArray?,
        attachments: List<FeedbackAttachment> = emptyList(),
    ): File {
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("no folder for the report")
        val stamp = STAMP.format(Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()))
        val names = sequenceOf("$APP-feedback-$stamp.zip") + generateSequence(2) { it + 1 }.map { "$APP-feedback-$stamp-$it.zip" }
        val zip = names.map { File(folder, it) }.first { !it.exists() }
        try {
            ZipOutputStream(zip.outputStream().buffered()).use { out ->
                fun add(name: String, write: () -> Unit) {
                    out.putNextEntry(ZipEntry(name))
                    write()
                    out.closeEntry()
                }
                add("message.txt") { out.write(message.toByteArray()) }
                add("info.txt") { out.write(info.toByteArray()) }
                logDirectory?.let { newestLogs(it, MAX_LOG_BYTES) }.orEmpty().forEach { log ->
                    add("logs/${log.name}") { log.inputStream().use { it.copyTo(out) } }
                }
                if (screenshot != null) add("screenshot.png") { out.write(screenshot) }
                for (attachment in attachments) {
                    // Already a bare file name; never let one leave the folder.
                    val name = FeedbackAttachments.fileName(attachment.name)
                    if (name.isNotEmpty()) add("attachments/$name") { out.write(attachment.data) }
                }
            }
        } catch (e: IOException) {
            zip.delete()
            throw e
        }
        return zip
    }

    /** The folder's logs, newest first, until the next would pass [limit] (the newest always goes). */
    fun newestLogs(directory: File, limit: Long): List<File> {
        var taken = 0L
        return LogFolder.logs(directory).reversed().withIndex().takeWhile { (index, log) ->
            val size = log.length()
            (index == 0 || taken + size <= limit).also { if (it) taken += size }
        }.map { it.value }
    }

    /** Whole KB under 1 MB (at least 1 KB), one decimal in MB. */
    fun sizeText(bytes: Long): String {
        val megabyte = 1024.0 * 1024
        return if (bytes < megabyte) "${maxOf(1, (bytes / 1024.0).roundToInt())} KB" else "%.1f MB".format(Locale.ROOT, bytes / megabyte)
    }
}

/** "How bad is it?": the sender's own optional answer. Not a priority: users know how much a problem hurts them, not how it ranks. */
enum class FeedbackImpact(val sent: String) {
    BLOCKED("blocked"), ANNOYING("annoying"), IDEA("idea");

    companion object {
        /** The choice after a tap on [tapped]: that one, or none when it was already chosen. */
        fun choice(tapped: FeedbackImpact, current: FeedbackImpact?): FeedbackImpact? = tapped.takeIf { it != current }
    }
}

/** What the service said to one try. */
sealed interface FeedbackAnswer {
    data object Sent : FeedbackAnswer

    /** Final (too large, unknown app): never tried again. */
    data class Refused(val reason: String) : FeedbackAnswer

    /** Tried again later. [offline]: no server was reached. [asked]: the service itself asked for a later try. */
    data class Later(val offline: Boolean, val asked: Boolean = false) : FeedbackAnswer
}

/**
 * The user's shared feedback service on Cloudflare (its rules: the Beacon repository, docs/cloud.md). It keeps what apps post to it
 * in the developer's private store and deletes reports after 12 months, so the people who send need no account.
 */
class FeedbackService(private val http: Http) {
    /**
     * Posts a request and reads the answer. The service answers directly: a redirect is never followed (it would carry the report to
     * another address) and counts as a failure to try again.
     */
    fun send(request: ByteArray): FeedbackAnswer = try {
        val answer = http.send(
            HttpRequest(
                URL, request, mapOf("Content-Type" to "application/json"), connectMillis = 20_000, readMillis = 60_000,
                deadlineMillis = 5 * 60_000, maxResponse = 64 * 1024,
            ),
        )
        if (answer.status == 200) answer(answer.body) else FeedbackAnswer.Later(offline = false)
    } catch (e: IOException) {
        FeedbackAnswer.Later(isOffline(e))
    }

    companion object {
        const val URL = "https://app-feedback.yuval-portfolio.workers.dev/feedback"

        /** Not a secret (it ships in every app): it only turns away random posts to the public address. */
        const val KEY = "shmilovitz-feedback-v1"

        /** The biggest zip the service takes; a bigger report can only go by email. */
        const val MAX_ZIP_BYTES = 12L * 1024 * 1024
        private val ID = Regex("[0-9a-f]{32}")

        fun isId(text: String) = ID.matches(text)

        /** A report's own number, the same on every try, so that the service keeps it once. Never logged. */
        fun newId(): String = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(Locale.ROOT, it) }

        /** The contact and the impact go only when there is one. */
        fun request(report: FeedbackReport): ByteArray = buildJsonObject {
            put("key", KEY)
            put("app", Feedback.APP)
            put("subject", report.subject)
            put("body", report.body)
            put("zipName", report.zipName)
            put("zipBase64", Base64.getEncoder().encodeToString(report.zip))
            put("id", report.id)
            Feedback.rememberedContact(report.contact)?.let { put("contact", it) }
            report.impact?.let { put("impact", it.sent) }
        }.toString().toByteArray()

        /**
         * Sent only for "ok": true; final only for "ok": false without "retry"; anything else (a hotel's sign-in page) is tried again.
         */
        fun answer(body: ByteArray): FeedbackAnswer {
            val json = try {
                Json.parseToJsonElement(String(body, Charsets.UTF_8)) as? JsonObject
            } catch (_: SerializationException) {
                null
            }
            val ok = json?.flag("ok") ?: return FeedbackAnswer.Later(offline = false)
            if (ok) return FeedbackAnswer.Sent
            if (json.flag("retry") == true) return FeedbackAnswer.Later(offline = false, asked = true)
            val reason = Feedback.oneLine((json["message"] as? JsonPrimitive)?.takeIf { it.isString }?.content)
            return FeedbackAnswer.Refused(reason.ifEmpty { "refused" })
        }

        /** A JSON true or false; null for anything else, such as 1 or "true". */
        private fun JsonObject.flag(name: String): Boolean? =
            (this[name] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toBooleanStrictOrNull()

        /** Errors that mean no server was reached. */
        fun isOffline(error: IOException): Boolean = when (error) {
            is UnknownHostException, is ConnectException, is NoRouteToHostException, is SocketTimeoutException, is SocketException -> true
            else -> false
        }
    }
}

/** Everything that is sent of one report. */
class FeedbackReport(
    val id: String,
    val subject: String,
    val body: String,
    val zipName: String,
    val zip: ByteArray,
    val contact: String = "",
    val impact: FeedbackImpact? = null,
) {
    /** The same report as it goes out later: its info block says when it was written. */
    fun writtenAt(time: Long) = FeedbackReport(id, subject, body + "\n" + Feedback.written(time), zipName, zip, contact, impact)
}
