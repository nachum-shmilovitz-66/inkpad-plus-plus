package app.inkpad.feedback

import android.graphics.Bitmap
import app.inkpad.app.MemoryValues
import app.inkpad.help.ScriptedHttp
import app.inkpad.help.answer
import app.inkpad.help.temporaryFolder
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The page's behaviour. Everything runs at once, on the test's own thread. */
class FeedbackModelTest {
    private val folder = temporaryFolder()
    private val values = MemoryValues()
    private val http = ScriptedHttp()
    private val outbox = FeedbackOutbox(File(folder, "outbox"))
    private val service = FeedbackService(http)
    private val plans = mutableListOf<Long?>()
    private val log = mutableListOf<String>()
    private val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
    private var closed = 0
    private val later = FeedbackLater(
        FeedbackDesk(service, outbox, File(folder, "zips"), File(folder, "logs"), FeedbackSource("1.2.3", "Android 16", "Phone")), outbox,
        FeedbackRetrier(outbox, service, { true }, values, { log += it }), { plans += it }, { log += it },
    )
    private val model = FeedbackModel(later, values, scope, Dispatchers.Unconfined, { 2 }, { closed++ })

    private class Shot : WindowPicture {
        override val preview: Bitmap? = null
        override fun png() = byteArrayOf(7)
    }

    @After
    fun delete() {
        scope.cancel()
        folder.deleteRecursively()
    }

    private val outcome get() = (model.status as FeedbackStatus.Done).outcome
    private fun picked(name: String, size: Int, told: Long? = size.toLong()) = PickedFile(name, told) { ByteArray(size).inputStream() }

    /** What is in the zip that was posted last. */
    private fun names(): List<String> {
        val zip = Base64.getDecoder().decode(fields(http.requests.last().body!!)["zipBase64"])
        return ZipInputStream(zip.inputStream()).use { open -> generateSequence { open.nextEntry }.map { it.name }.toList() }
    }

    @Test
    fun sendWaitsForAMessage() {
        assertFalse(model.canSend)
        model.write("  \n")
        model.send()
        assertEquals(0, http.requests.size)
        model.write("Hello")
        assertTrue(model.canSend)
    }

    @Test
    fun aSentReportClearsTheFormAndClosesThePage() {
        http.script += answer(200, """{"ok": true}""")
        model.opened(Shot())
        model.write("Hello")
        model.writeContact("Pat")
        model.tap(FeedbackImpact.IDEA)
        model.send()
        assertEquals(FeedbackOutcome.Sent, outcome)
        val sent = fields(http.requests.single().body!!)
        assertEquals("Pat", sent["contact"])
        assertEquals("idea", sent["impact"])
        assertTrue("Open tabs: 2" in sent.getValue("body"))
        assertEquals("the screenshot is off until it is ticked", listOf("message.txt", "info.txt"), names())
        assertEquals("", model.message)
        assertNull(model.impact)
        assertEquals("the contact stays", "Pat", model.contact)
        for (i in 1..100) if (closed == 0) Thread.sleep(50)
        assertEquals(1, closed)
    }

    @Test
    fun theTickedScreenshotGoes() {
        http.script += answer(200, """{"ok": true}""")
        model.opened(Shot())
        model.includeScreenshot(true)
        model.write("Hello")
        model.send()
        assertTrue("screenshot.png" in names())
        model.opened(Shot())
        assertFalse("off again next time", model.includesScreenshot)
    }

    @Test
    fun aKeptReportIsListedAndCantBeSentTwice() {
        http.script += answer(503)
        model.opened(null)
        model.write("Hello")
        model.send()
        assertTrue(outcome is FeedbackOutcome.Kept)
        assertFalse(model.canSend)
        assertEquals(listOf("Hello"), model.waiting.map { it.preview })
        assertTrue("one wake is planned", plans.last()!! in 0..72_000)
        http.script += answer(200, """{"ok": true}""")
        model.sendNow(model.waiting.single().id)
        assertTrue(model.waiting.isEmpty())
        assertNull("nothing stays planned", plans.last())
        assertNull(model.trying)
    }

    @Test
    fun aKeptReportIsDeletedOrMailed() {
        http.script += answer(503)
        model.write("Hello")
        model.send()
        val id = model.waiting.single().id
        assertTrue(runBlocking { model.mailOf(id) }!!.zip.exists())
        model.delete(id)
        assertTrue(model.waiting.isEmpty())
        assertNull(plans.last())
    }

    @Test
    fun aRefusedReportStaysInTheForm() {
        http.script += answer(200, """{"ok": false, "message": "no"}""")
        model.write("Hello")
        model.attach(listOf(picked("a.txt", 5)))
        model.send()
        assertTrue(outcome is FeedbackOutcome.Refused)
        assertEquals("Hello", model.message)
        assertEquals(1, model.attachments.items.size)
        model.write("Hello!")
        assertEquals("a change hides the old answer", FeedbackStatus.Idle, model.status)
    }

    @Test
    fun filesAreCheckedBeforeTheyAreRead() {
        var opened = false
        val huge = PickedFile("a.txt", Long.MAX_VALUE / 2) { ByteArray(0).inputStream().also { opened = true } }
        model.attach(listOf(huge))
        assertEquals(AttachmentRefusal.TooBig("a.txt"), model.refusal)
        model.attach(listOf(PickedFile("a.apk", 1) { ByteArray(0).inputStream().also { opened = true } }))
        assertEquals(AttachmentRefusal.NotAllowed("a.apk"), model.refusal)
        assertFalse(opened)
        model.attach(listOf(picked("lies.txt", FeedbackAttachments.MAX_BYTES.toInt() + 5, told = null)))
        assertEquals(AttachmentRefusal.TooBig("lies.txt"), model.refusal)
        // The other app's own fault reaches this one as a RuntimeException.
        for (fault in listOf(IOException("x"), SecurityException("x"), IllegalStateException("x"))) {
            model.attach(listOf(PickedFile("gone.txt", 1) { throw fault }))
            assertEquals(AttachmentRefusal.Unreadable("gone.txt"), model.refusal)
        }
        assertTrue(model.attachments.items.isEmpty())
        model.attach(listOf(picked("a.txt", 5), picked("a.txt", 5)))
        assertEquals(listOf("a.txt", "a-2.txt"), model.attachments.items.map { it.name })
        assertNull(model.refusal)
        model.paste(byteArrayOf(1))
        assertEquals("pasted-1.png", model.attachments.items.last().name)
    }

    @Test
    fun startingTheAppDeletesOldZipsOnly() {
        http.script += answer(503)
        model.write("It broke")
        model.send()
        val zips = File(folder, "zips")
        val fresh = zips.listFiles()!!.single()
        val old = File(zips, "old.zip").apply { writeText("log and screenshot") }
        old.setLastModified(System.currentTimeMillis() - 25 * 3600_000L)
        // As old as a report can wait: the outbox isn't tidied.
        File(folder, "outbox").listFiles()!!.forEach { it.setLastModified(old.lastModified()) }
        http.script += answer(503)
        val done = CountDownLatch(1)
        later.onChange = { done.countDown() }
        later.start()
        assertTrue(done.await(10, TimeUnit.SECONDS))
        assertEquals(listOf(fresh), zips.listFiles()!!.toList())
        assertEquals(1, outbox.items().size)
    }

    @Test
    fun theLogSaysNothingPersonal() {
        http.script += answer(503)
        model.write("Private words")
        model.writeContact("Pat")
        model.attach(listOf(picked("secret.txt", 5)))
        model.send()
        assertTrue(log.isNotEmpty())
        for (line in log) for (word in listOf("Private", "Pat", "secret", model.waiting.single().id)) assertFalse(line, word in line)
    }

    @Test
    fun tooOldReportsAreForgottenOnceShown() {
        val old = FeedbackOutbox(File(folder, "outbox"), { System.currentTimeMillis() - FeedbackOutbox.MAX_AGE - 1000 })
        old.keep(FeedbackReport(ID, "S", "B", "a.zip", ByteArray(1)), "Old", FeedbackAnswer.Later(true))
        model.opened(null)
        assertEquals(StopReason.EXPIRED, model.waiting.single().stopped)
        model.closed()
        assertTrue(outbox.items().isEmpty())
    }
}
