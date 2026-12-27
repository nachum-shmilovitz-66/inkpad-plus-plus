package app.inkpad.feedback

import app.inkpad.app.MemoryValues
import app.inkpad.help.HttpResponse
import app.inkpad.help.ScriptedHttp
import app.inkpad.help.answer
import app.inkpad.help.temporaryFolder
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.ZoneOffset
import java.util.Base64
import java.util.zip.ZipFile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

internal const val ID = "0123456789abcdef0123456789abcdef"

internal fun fields(request: ByteArray): Map<String, String> =
    Json.parseToJsonElement(String(request)).jsonObject.mapValues { it.value.jsonPrimitive.content }

class FeedbackTest {
    private val folder = temporaryFolder()
    private val logs = File(folder, "logs").apply { mkdirs() }
    private val source = FeedbackSource("1.2.3", "Android 16, API 36 (arm64-v8a)", "Pat's\nphone")
    private val http = ScriptedHttp()
    private val outbox = FeedbackOutbox(File(folder, "outbox"))
    private var most = FeedbackService.MAX_ZIP_BYTES
    private val desk get() = FeedbackDesk(FeedbackService(http), outbox, File(folder, "zips"), logs, source, maxZipBytes = most)

    @After
    fun delete() {
        folder.deleteRecursively()
    }

    private fun draft(message: String = "It broke", logs: Boolean = false) = FeedbackDraft(message, logs, null)
    private fun report(contact: String = "", impact: FeedbackImpact? = null) =
        FeedbackReport(ID, "S", "B", "a.zip", byteArrayOf(1, 2), contact, impact)

    @Test
    fun subjectAndInfoNameTheApp() {
        assertEquals("Inkpad++ feedback (1.2.3, Android)", Feedback.subject("1.2.3"))
        val info = Feedback.info("1.2.3", 4, "Android 16", " Pat's\nphone ").lines()
        val expected = listOf("Application: Inkpad++ 1.2.3 (Android, phone and tablet app)", "Android 16", "Open tabs: 4", "Machine: Pat's phone")
        assertEquals(expected, info)
    }

    @Test
    fun oneLineIsShortAndNeverHalfAnEmoji() {
        assertEquals("a b c", Feedback.oneLine(" a\r\nb\tc\n"))
        assertEquals(100, Feedback.oneLine("x".repeat(300)).length)
        assertEquals("x".repeat(99), Feedback.oneLine("x".repeat(99) + "\uD83D\uDE00"))
        assertEquals("", Feedback.oneLine(null))
    }

    @Test
    fun theContactIsRememberedAndAnEmptyFieldForgetsIt() {
        val values = MemoryValues()
        assertEquals("", Feedback.savedContact(values))
        Feedback.saveContact("  Pat ", values)
        assertEquals("Pat", Feedback.savedContact(values))
        Feedback.saveContact(" \n", values)
        assertNull(values[Feedback.CONTACT_KEY])
    }

    @Test
    fun theRequestHasTheServicesFields() {
        val plain = fields(FeedbackService.request(report()))
        assertEquals(setOf("key", "app", "subject", "body", "zipName", "zipBase64", "id"), plain.keys)
        assertEquals("Inkpad++", plain["app"])
        assertEquals("shmilovitz-feedback-v1", plain["key"])
        assertArrayEquals(byteArrayOf(1, 2), Base64.getDecoder().decode(plain["zipBase64"]))
        val full = fields(FeedbackService.request(report(" Pat ", FeedbackImpact.IDEA)))
        assertEquals("Pat", full["contact"])
        assertEquals("idea", full["impact"])
        assertEquals(listOf("blocked", "annoying", "idea"), FeedbackImpact.entries.map { it.sent })
    }

    @Test
    fun aSecondTapClearsTheImpact() {
        assertEquals(FeedbackImpact.IDEA, FeedbackImpact.choice(FeedbackImpact.IDEA, FeedbackImpact.BLOCKED))
        assertNull(FeedbackImpact.choice(FeedbackImpact.IDEA, FeedbackImpact.IDEA))
    }

    @Test
    fun postsToTheServiceWithLimitsAndNoOrigin() {
        http.script += answer(200, """{"ok": true}""")
        assertEquals(FeedbackAnswer.Sent, FeedbackService(http).send(byteArrayOf(1)))
        val request = http.requests.single()
        assertEquals("https://app-feedback.yuval-portfolio.workers.dev/feedback", request.url)
        assertEquals(mapOf("Content-Type" to "application/json"), request.headers)
        assertTrue(request.deadlineMillis <= 5 * 60_000 && request.maxResponse <= 64 * 1024)
    }

    @Test
    fun theAnswerIsSentFinalOrLater() {
        fun of(body: String) = FeedbackService.answer(body.toByteArray())
        assertEquals(FeedbackAnswer.Sent, of("""{"ok": true, "x": []}"""))
        assertEquals(FeedbackAnswer.Refused("too large"), of("""{"ok": false, "message": "too\nlarge"}"""))
        assertEquals(FeedbackAnswer.Refused("refused"), of("""{"ok": false}"""))
        assertEquals(FeedbackAnswer.Later(offline = false, asked = true), of("""{"ok": false, "retry": true}"""))
        val unclear = listOf("", "<html>", "[]", "{}", """{"ok": 1}""", """{"ok": "true"}""")
        for (other in unclear) assertEquals(other, FeedbackAnswer.Later(false), of(other))
    }

    @Test
    fun failuresAndRedirectsAreTriedLater() {
        fun of(script: (app.inkpad.help.HttpRequest) -> HttpResponse) = FeedbackService(ScriptedHttp(script)).send(byteArrayOf(1))
        assertEquals(FeedbackAnswer.Later(offline = false), of(answer(302, """{"ok": true}""", "Location" to "https://evil.example")))
        assertEquals(FeedbackAnswer.Later(offline = false), of(answer(500)))
        assertEquals(FeedbackAnswer.Later(offline = true), of { throw UnknownHostException("x") })
        assertEquals(FeedbackAnswer.Later(offline = true), of { throw SocketTimeoutException("x") })
        assertEquals(FeedbackAnswer.Later(offline = false), of { throw IOException("x") })
    }

    @Test
    fun everyReportHasItsOwnId() {
        assertTrue(FeedbackService.isId(FeedbackService.newId()))
        assertNotEquals(FeedbackService.newId(), FeedbackService.newId())
        assertFalse(FeedbackService.isId("../$ID"))
    }

    @Test
    fun theBodyIsShortAndNamesTheZip() {
        assertEquals("Hi\n\nAttached: a.zip\n\n—\ninfo", Feedback.body(" Hi ", "info", "a.zip"))
        val long = Feedback.body("x".repeat(2000), "info", "a.zip")
        assertTrue(long.startsWith("x".repeat(1500) + "… (the whole message"))
        assertEquals("Written: 2027-01-15 08:00 +00:00", Feedback.written(1_800_000_000_000L, ZoneOffset.UTC))
    }

    private fun contents(zip: File) =
        ZipFile(zip).use { open -> open.entries().toList().associate { it.name to open.getInputStream(it).readBytes() } }

    @Test
    fun theZipHoldsWhatWasChosen() {
        File(logs, "inkpad-app.log").writeText("line")
        File(logs, "secret.txt").writeText("not a log")
        val attachments = listOf(FeedbackAttachment("a.txt", "A".toByteArray()), FeedbackAttachment("../../b.txt", "B".toByteArray()))
        val zip = Feedback.writeZip(folder, 0, "message", "info", logs, byteArrayOf(9), attachments)
        val inside = contents(zip)
        assertEquals(setOf("message.txt", "info.txt", "logs/inkpad-app.log", "screenshot.png", "attachments/a.txt", "attachments/b.txt"), inside.keys)
        assertEquals("message", String(inside.getValue("message.txt")))
        assertEquals("line", String(inside.getValue("logs/inkpad-app.log")))
        assertEquals(setOf("message.txt", "info.txt"), contents(Feedback.writeZip(folder, 0, "m", "i", null, null)).keys)
        assertTrue("two in one second", folder.list()!!.count { it.endsWith(".zip") } == 2)
    }

    @Test
    fun theNewestLogsGoUpToTheLimit() {
        for ((index, name) in listOf("a", "b", "c").withIndex()) {
            File(logs, "$name.log").apply { writeBytes(ByteArray(10)) }.setLastModified(1_000_000L * (index + 1))
        }
        assertEquals(listOf("c.log", "b.log"), Feedback.newestLogs(logs, 25).map { it.name })
        assertEquals("the newest always goes", listOf("c.log"), Feedback.newestLogs(logs, 1).map { it.name })
    }

    @Test
    fun aSentReportLeavesNothingBehind() {
        http.script += answer(200, """{"ok": true}""")
        var size = 0L
        assertEquals(FeedbackOutcome.Sent, desk.deliver(draft(), ID) { size = it })
        assertEquals(http.requests.single().body!!.size.toLong(), size)
        assertEquals(0, File(folder, "zips").list()!!.size)
        val sent = fields(http.requests.single().body!!)
        assertEquals(ID, sent["id"])
        assertTrue(sent.getValue("body").endsWith("Machine: Pat's phone"))
    }

    @Test
    fun aReportThatCantGoNowIsKept() {
        http.script += answer(503)
        val outcome = desk.deliver(draft(), ID) as FeedbackOutcome.Kept
        assertTrue(outcome.mail.zip.exists())
        assertEquals(listOf(ID), outbox.items().map { it.id })
        assertEquals("It broke", outbox.items().single().preview)
    }

    @Test
    fun aRefusedReportIsNotKept() {
        http.script += answer(200, """{"ok": false, "message": "unknown app"}""")
        val outcome = desk.deliver(draft()) as FeedbackOutcome.Refused
        assertEquals("unknown app", outcome.reason)
        assertTrue(outcome.mail.zip.exists() && outbox.items().isEmpty())
    }

    @Test
    fun aTooBigReportIsNeverPosted() {
        most = 10
        assertTrue(desk.deliver(draft()) is FeedbackOutcome.TooBig)
        assertEquals(0, http.requests.size)
    }

    @Test
    fun aFullOutboxSaysSo() {
        repeat(5) {
            http.script += answer(503)
            assertTrue(desk.deliver(draft()) is FeedbackOutcome.Kept)
        }
        http.script += answer(503)
        assertTrue((desk.deliver(draft()) as FeedbackOutcome.NotKept).full)
        assertEquals(5, outbox.items().size)
    }

    @Test
    fun aZipThatCantBeWrittenFails() {
        File(folder, "zips").writeText("in the way")
        assertEquals(FeedbackOutcome.Failed, desk.deliver(draft()))
        assertEquals(0, http.requests.size)
    }

    @Test
    fun aKeptReportCanGoByEmail() {
        http.script += answer(503)
        desk.deliver(draft(), ID)
        val mail = desk.mailOf(ID)!!
        assertEquals("message.txt", contents(mail.zip).keys.first())
        assertTrue("Written: " in mail.body)
        assertEquals("still kept", 1, outbox.items().size)
        assertNull(desk.mailOf("f".repeat(32)))
    }

    @Test
    fun sizesAreShort() {
        assertEquals(listOf("1 KB", "2 KB", "1.5 MB"), listOf(1L, 2048L, 1_572_864L).map(Feedback::sizeText))
    }

    @Test
    fun attachmentsAreImagesAndTextWithinTheLimit() {
        val none = FeedbackAttachments()
        for (good in listOf("a.PNG", "b.log", "c.tar.json")) assertNull(good, none.refusal(good, 5))
        for (bad in listOf("a.apk", "b.zip", "c", "d.html", "png")) assertEquals(AttachmentRefusal.NotAllowed(bad), none.refusal(bad, 5))
        assertEquals(AttachmentRefusal.TooBig("a.png"), none.refusal("a.png", FeedbackAttachments.MAX_BYTES + 1))
        val one = none.plus("a.txt", ByteArray(10))
        assertEquals(AttachmentRefusal.TooBig("b.txt"), one.refusal("b.txt", FeedbackAttachments.MAX_BYTES - 9))
        assertThrows(IllegalStateException::class.java) { none.plus("a.apk", ByteArray(1)) }
    }

    @Test
    fun attachmentNamesAreBareAndUnique() {
        val list = FeedbackAttachments().plus("/x/a.txt", ByteArray(1)).plus("C:\\y\\A.txt", ByteArray(1))
            .plusPasted(ByteArray(1)).plusPasted(ByteArray(1))
        assertEquals(listOf("a.txt", "A-2.txt", "pasted-1.png", "pasted-2.png"), list.items.map { it.name })
        assertEquals("a removed one's number isn't used again", "pasted-3.png", list.minus(list.items.last()).nextPasted())
        val long = FeedbackAttachments().plus("é".repeat(300) + ".txt", ByteArray(1)).items.single().name
        assertTrue(long.toByteArray().size <= 255 && long.endsWith(".txt"))
        assertEquals("", FeedbackAttachments.fileName("a/.."))
    }

    @Test
    fun aFileWithoutAnExtensionGetsItsTypes() {
        assertEquals("notes.txt", FeedbackAttachments.nameFor("notes", "text/plain"))
        assertEquals("file.png", FeedbackAttachments.nameFor(null, "image/png"))
        assertEquals("a.apk", FeedbackAttachments.nameFor("a.apk", "image/png"))
    }
}
