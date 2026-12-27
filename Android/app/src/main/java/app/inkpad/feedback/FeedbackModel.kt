package app.inkpad.feedback

import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.inkpad.app.KeyValueStore
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A picture of the window, taken before the page covered it. */
interface WindowPicture {
    val preview: Bitmap?
    fun png(): ByteArray
}

/** A file the user picked, as its app hands it over. [size] is null when unknown. */
class PickedFile(val name: String, val size: Long?, val open: () -> InputStream)

/** Where a send is, for the page's status area. */
sealed interface FeedbackStatus {
    data object Idle : FeedbackStatus

    /** Step 1 of 2: writing the zip. */
    data object Packing : FeedbackStatus

    /** Step 2 of 2: posting this many bytes. */
    data class Uploading(val bytes: Long) : FeedbackStatus
    class Done(val outcome: FeedbackOutcome) : FeedbackStatus
}

/** The page's state. It outlives the page, so that a report that is being written isn't lost by a tap on Back. Main thread only. */
class FeedbackModel(
    private val later: FeedbackLater,
    private val values: KeyValueStore,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val openTabs: () -> Int,
    /** The report was sent, and the page may close. */
    private val onSent: () -> Unit,
) {
    var message by mutableStateOf("")
        private set
    var contact by mutableStateOf(Feedback.savedContact(values))
        private set

    /** Never remembered. */
    var impact by mutableStateOf<FeedbackImpact?>(null)
        private set
    var includesLogs by mutableStateOf(true)
        private set

    /** Off until the user ticks it: the picture can show their text. */
    var includesScreenshot by mutableStateOf(false)
        private set
    var picture by mutableStateOf<WindowPicture?>(null)
        private set
    var attachments by mutableStateOf(FeedbackAttachments())
        private set

    /** Why the last file was left out; the next one that fits clears it. */
    var refusal by mutableStateOf<AttachmentRefusal?>(null)
        private set
    var status by mutableStateOf<FeedbackStatus>(FeedbackStatus.Idle)
        private set
    var seconds by mutableIntStateOf(0)
        private set

    /** The kept reports, for the "Waiting to be sent" list. */
    var waiting by mutableStateOf<List<KeptReport>>(emptyList())
        private set

    /** The kept report that is tried now by hand. */
    var trying by mutableStateOf<String?>(null)
        private set

    val isSending: Boolean get() = status == FeedbackStatus.Packing || status is FeedbackStatus.Uploading
    val canSend: Boolean get() = !isSending && message.isNotBlank()

    fun opened(picture: WindowPicture?) {
        later.onChange = { scope.launch { reload() } }
        scope.launch { reload() }
        if (isSending) return
        status = FeedbackStatus.Idle
        refusal = null
        this.picture = picture
        includesScreenshot = false
    }

    fun closed() {
        later.onChange = {}
        if (!isSending) picture = null // some megabytes
        scope.launch { withContext(io) { later.forgetExpired() } }
    }

    // region The form. Every change hides the last answer: its email button would send the earlier report.

    private fun change(edit: () -> Unit) {
        if (isSending) return
        status = FeedbackStatus.Idle
        edit()
    }

    fun write(text: String) = change { message = text }
    fun writeContact(text: String) = change { contact = text }
    fun tap(tapped: FeedbackImpact) = change { impact = FeedbackImpact.choice(tapped, impact) }
    fun includeLogs(value: Boolean) = change { includesLogs = value }
    fun includeScreenshot(value: Boolean) = change { includesScreenshot = value }
    fun remove(attachment: FeedbackAttachment) = change { attachments = attachments.minus(attachment) }

    /** The type and size are checked before a file is read, so a huge one never loads. */
    fun attach(files: List<PickedFile>) {
        scope.launch {
            for (file in files) {
                val refused = attachments.refusal(file.name, file.size ?: 0)
                if (refused != null) {
                    refusal = refused
                    continue
                }
                val room = FeedbackAttachments.MAX_BYTES - attachments.totalBytes
                val data = withContext(io) { read(file, room) }
                add(file.name, data ?: continue) { attachments.plus(file.name, it) }
            }
        }
    }

    /** One byte more than there is room for tells that it is too big, whatever size its app gave. */
    private fun read(file: PickedFile, room: Long): ByteArray? = try {
        file.open().use { it.readAtMost(room + 1) }
    } catch (_: IOException) {
        null
    } catch (_: RuntimeException) { // the other app's own fault can be any of them
        null
    }.also { if (it == null) scope.launch { refusal = AttachmentRefusal.Unreadable(file.name) } }

    fun paste(png: ByteArray) = add(attachments.nextPasted(), png, attachments::plusPasted)

    private fun add(name: String, data: ByteArray, plus: (ByteArray) -> FeedbackAttachments) = change {
        refusal = attachments.refusal(name, data.size.toLong())
        if (refusal == null) attachments = plus(data)
    }

    // endregion

    fun send() {
        if (!canSend) return
        // Remembered for next time; an empty field forgets it.
        Feedback.saveContact(contact, values)
        status = FeedbackStatus.Packing
        seconds = 0
        val shot = picture.takeIf { includesScreenshot }
        val written = FeedbackDraft(message, includesLogs, null, attachments.items, contact, impact, openTabs())
        val clock = scope.launch {
            while (true) {
                delay(1000)
                seconds++
            }
        }
        scope.launch {
            val outcome = withContext(io) {
                later.deliver(written.with(shot?.png())) { bytes -> scope.launch { if (isSending) status = FeedbackStatus.Uploading(bytes) } }
            }
            clock.cancel()
            status = FeedbackStatus.Done(outcome)
            // A kept report is safe in the list; the same text sent again would arrive twice.
            if (outcome == FeedbackOutcome.Sent || outcome is FeedbackOutcome.Kept) clear()
            reload()
            if (outcome == FeedbackOutcome.Sent) {
                delay(SENT_SHOWN)
                if ((status as? FeedbackStatus.Done)?.outcome == FeedbackOutcome.Sent) onSent()
            }
        }
    }

    private fun clear() {
        message = ""
        impact = null
        attachments = FeedbackAttachments()
        includesScreenshot = false
        refusal = null
    }

    // region Waiting to be sent

    private suspend fun reload() {
        waiting = withContext(io) { later.kept() }
    }

    fun sendNow(id: String) {
        if (trying != null) return
        trying = id
        scope.launch {
            withContext(io) { later.sendNow(id) }
            trying = null
            reload()
        }
    }

    fun delete(id: String) {
        scope.launch {
            withContext(io) { later.delete(id) }
            reload()
        }
    }

    /** A kept report as an email; null when it can't be read. */
    suspend fun mailOf(id: String): FeedbackMail? = withContext(io) { later.mailOf(id) }

    // endregion

    companion object {
        /** How long "Sent" stays before the page closes. */
        const val SENT_SHOWN = 1600L
    }
}

/** At most [limit] bytes; readNBytes needs a newer Android. */
private fun InputStream.readAtMost(limit: Long): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(64 * 1024)
    while (out.size() < limit) {
        val count = read(buffer, 0, minOf(buffer.size.toLong(), limit - out.size()).toInt())
        if (count < 0) break
        out.write(buffer, 0, count)
    }
    return out.toByteArray()
}
