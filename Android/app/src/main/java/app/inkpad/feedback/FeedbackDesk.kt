package app.inkpad.feedback

import java.io.File
import java.io.IOException

/** What the page asks to send. */
class FeedbackDraft(
    val message: String,
    val includeLogs: Boolean,
    val screenshot: ByteArray?,
    val attachments: List<FeedbackAttachment> = emptyList(),
    val contact: String = "",
    val impact: FeedbackImpact? = null,
    val openTabs: Int = 0,
) {
    fun with(screenshot: ByteArray?) = FeedbackDraft(message, includeLogs, screenshot, attachments, contact, impact, openTabs)
}

/** The app and device a report comes from. */
class FeedbackSource(val version: String, val system: String, val machine: String)

/** A zip that can be mailed. */
class FeedbackMail(val zip: File, val subject: String, val body: String)

/** How a Send ended; [mail] is there when email is offered instead. */
sealed interface FeedbackOutcome {
    val mail: FeedbackMail? get() = null

    data object Sent : FeedbackOutcome

    /** It couldn't be sent, so it goes by itself later. */
    class Kept(override val mail: FeedbackMail) : FeedbackOutcome

    /** The service turned it down; [reason] is its own words. */
    class Refused(val reason: String, override val mail: FeedbackMail) : FeedbackOutcome

    /** Bigger than the service takes. */
    class TooBig(override val mail: FeedbackMail) : FeedbackOutcome

    /** It couldn't be sent and couldn't be kept; [full]: no more can wait. */
    class NotKept(val full: Boolean, override val mail: FeedbackMail) : FeedbackOutcome

    /** The zip couldn't be written. */
    data object Failed : FeedbackOutcome
}

/** Prepares, sends and keeps reports. Works with files and the network: never on the main thread. */
class FeedbackDesk(
    private val service: FeedbackService,
    private val outbox: FeedbackOutbox,
    /** Where the zips are written; other apps may read a file of it only when it is shared with them. */
    private val folder: File,
    private val logDirectory: File,
    private val source: FeedbackSource,
    private val now: () -> Long = System::currentTimeMillis,
    private val maxZipBytes: Long = FeedbackService.MAX_ZIP_BYTES,
) {
    /**
     * Writes the zip and posts it. A report the service can't take now is kept to go later; a refused one, a too big one and one that
     * can't be kept offer email instead. Nothing opens by itself. [uploading] hears the size when the zip is ready.
     */
    fun deliver(draft: FeedbackDraft, id: String = FeedbackService.newId(), uploading: (Long) -> Unit = {}): FeedbackOutcome {
        tidy()
        val info = Feedback.info(source.version, draft.openTabs, source.system, source.machine)
        val zip: File
        val report: FeedbackReport
        try {
            val logs = logDirectory.takeIf { draft.includeLogs }
            zip = Feedback.writeZip(folder, now(), draft.message, info, logs, draft.screenshot, draft.attachments)
            val body = Feedback.body(draft.message, info, zip.name)
            // The size first: a huge zip is never read into memory.
            if (zip.length() > maxZipBytes) return FeedbackOutcome.TooBig(FeedbackMail(zip, Feedback.subject(source.version), body))
            report = FeedbackReport(id, Feedback.subject(source.version), body, zip.name, zip.readBytes(), draft.contact, draft.impact)
        } catch (_: IOException) {
            return FeedbackOutcome.Failed
        }
        val mail = FeedbackMail(zip, report.subject, report.body)
        val request = FeedbackService.request(report)
        uploading(request.size.toLong())
        return when (val answer = service.send(request)) {
            FeedbackAnswer.Sent -> {
                zip.delete() // logs and screenshots don't stay behind
                FeedbackOutcome.Sent
            }
            is FeedbackAnswer.Refused -> FeedbackOutcome.Refused(answer.reason, mail)
            is FeedbackAnswer.Later -> keep(report, request.size, draft.message, answer, mail)
        }
    }

    private fun keep(report: FeedbackReport, size: Int, message: String, answer: FeedbackAnswer.Later, mail: FeedbackMail): FeedbackOutcome {
        if (!outbox.canKeep(size + WRITTEN_LINE)) return FeedbackOutcome.NotKept(full = true, mail)
        return try {
            outbox.keep(report, message, answer)
            FeedbackOutcome.Kept(mail)
        } catch (_: IOException) {
            FeedbackOutcome.NotKept(full = false, mail)
        }
    }

    /** A kept report as an email. It stays kept: opening an email isn't sending it, so the user deletes it once it was sent. */
    fun mailOf(id: String): FeedbackMail? {
        val parts = outbox.emailParts(id) ?: return null
        return try {
            if (!folder.isDirectory && !folder.mkdirs()) throw IOException("no folder")
            val zip = File(folder, parts.zipName)
            zip.writeBytes(parts.zip)
            FeedbackMail(zip, parts.subject, parts.body)
        } catch (_: IOException) {
            null
        }
    }

    /** An email app may still read a zip after this app was closed, so they stay for a day. */
    fun tidy() {
        val old = now() - DAY
        folder.listFiles().orEmpty().filter { it.lastModified() < old }.forEach { it.delete() }
    }

    private companion object {
        const val DAY = 24 * 3600_000L

        /** What a report grows by when it is kept. */
        const val WRITTEN_LINE = 64L
    }
}
