package app.inkpad.feedback

import app.inkpad.app.MemoryValues
import app.inkpad.help.HttpRequest
import app.inkpad.help.HttpResponse
import app.inkpad.help.ScriptedHttp
import app.inkpad.help.answer
import app.inkpad.help.temporaryFolder
import java.io.File
import java.net.UnknownHostException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val MINUTE = 60_000L

/** Reports that wait, and when they are tried: the rules of the service's "Sending later". */
class FeedbackOutboxTest {
    private val folder = File(temporaryFolder(), "outbox")
    private var time = 1_800_000_000_000L
    private var isOnline = true
    private val outbox = FeedbackOutbox(folder, { time }, { 1.0 })
    private val http = ScriptedHttp()
    private val values = MemoryValues()
    private val log = mutableListOf<String>()
    private val retrier = FeedbackRetrier(outbox, FeedbackService(http), { isOnline }, values, { log += it }, { time }, { it.first })

    @After
    fun delete() {
        folder.parentFile!!.deleteRecursively()
    }

    private fun id(number: Int) = "%032x".format(number)
    private fun keep(number: Int = 1, offline: Boolean = false, asked: Boolean = false, zip: Int = 3) =
        outbox.keep(FeedbackReport(id(number), "S", "B", "a.zip", ByteArray(zip), "Pat"), "Hello", FeedbackAnswer.Later(offline, asked))

    private fun item(number: Int = 1) = outbox.items().single { it.id == id(number) }
    private val sent = answer(200, """{"ok": true}""")
    private val down = answer(503)
    private val offline: (HttpRequest) -> HttpResponse = { throw UnknownHostException("x") }

    // region Keeping

    @Test
    fun aKeptReportIsPrivateAndSurvivesARestart() {
        keep()
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(folder.toPath())))
        val again = FeedbackOutbox(folder, { time }, { 1.0 })
        assertEquals(outbox.items(), again.items())
        assertArrayEquals(outbox.request(id(1)), again.request(id(1)))
    }

    @Test
    fun theSameRequestGoesOnEveryTryWithTheWrittenLineOnce() {
        keep()
        val first = outbox.request(id(1))!!
        outbox.record(FeedbackAnswer.Later(false), id(1))
        assertArrayEquals(first, outbox.request(id(1)))
        assertEquals(id(1), fields(first)["id"])
        assertEquals(1, Regex("Written: ").findAll(fields(first).getValue("body")).count())
    }

    @Test
    fun theWaitsGrowAndTenServerTriesStop() {
        keep()
        assertEquals(time + MINUTE, item().nextTry)
        val waits = (2..9).map { outbox.record(FeedbackAnswer.Later(false), id(1))!!.nextTry - time }
        assertEquals(listOf(5L, 30, 180, 360, 360, 360, 360, 360).map { it * MINUTE }, waits)
        assertEquals(StopReason.TOO_MANY_TRIES, outbox.record(FeedbackAnswer.Later(false), id(1))!!.stopped)
        assertTrue(outbox.waiting.isEmpty())
    }

    @Test
    fun triesWithoutAConnectionDontCount() {
        keep(offline = true)
        repeat(20) { outbox.record(FeedbackAnswer.Later(offline = true), id(1)) }
        assertEquals(0, item().tries)
        assertTrue(item().isWaiting)
    }

    @Test
    fun sentIsDeletedAndRefusedStopsWithTheReason() {
        keep(1)
        keep(2)
        assertNull(outbox.record(FeedbackAnswer.Sent, id(1)))
        outbox.record(FeedbackAnswer.Refused("unknown app"), id(2))
        assertEquals("unknown app", outbox.items().single().reason)
        assertEquals(2, folder.list()!!.size)
    }

    @Test
    fun fiveReportsAndThirtyMegabytesAreTheMost() {
        assertFalse(outbox.canKeep(FeedbackOutbox.MAX_BYTES + 1))
        for (number in 1..5) {
            assertTrue(outbox.canKeep(100))
            keep(number)
        }
        assertFalse(outbox.canKeep(100))
    }

    @Test
    fun aReportPastFourteenDaysStopsAndIsForgottenOnceShown() {
        keep()
        time += FeedbackOutbox.MAX_AGE
        assertTrue(item().isWaiting)
        time++
        assertEquals(StopReason.EXPIRED, item().stopped)
        outbox.forgetExpired()
        assertEquals(0, folder.list()!!.size)
    }

    @Test
    fun strangeFilesAreIgnoredAndTidied() {
        keep()
        for (name in listOf("x.json", "${id(2)}.json", "${id(3)}.request", "${id(4)}.json.tmp")) File(folder, name).writeText("{}")
        assertEquals(1, outbox.items().size)
        assertNull(outbox.request("../${id(1)}"))
        outbox.remove("../outbox/${id(1)}")
        outbox.tidy()
        assertEquals(setOf("${id(1)}.json", "${id(1)}.request"), folder.list()!!.toSet())
    }

    @Test
    fun thePreviewIsTheFirstWords() {
        assertEquals("a b", FeedbackOutbox.preview("a\n\nb\n"))
        assertEquals(61, FeedbackOutbox.preview("x".repeat(90)).length)
    }

    // endregion

    // region Trying

    @Test
    fun nothingIsPlannedWhileNothingWaits() {
        assertNull(retrier.atStart())
        assertNull(retrier.networkBack())
        assertNull(retrier.atWake(back = false))
        keep()
        outbox.record(FeedbackAnswer.Refused("no"), id(1))
        assertNull("a stopped one doesn't wait", retrier.next())
        assertEquals(0, http.requests.size)
    }

    @Test
    fun aStartTriesEveryWaitingReport() {
        keep(1)
        keep(2)
        http.script += listOf(sent, down)
        assertEquals(5 * MINUTE, retrier.atStart())
        assertEquals(listOf(id(2)), outbox.items().map { it.id })
        assertEquals(1, log.size)
        assertFalse("no id in the log", id(2) in log.single())
    }

    @Test
    fun openingTheAppOftenDoesNotUseUpTheTries() {
        keep()
        http.script += down
        retrier.atStart()
        time += MINUTE
        retrier.atStart()
        assertEquals(1, http.requests.size)
        time += 4 * MINUTE
        http.script += down
        retrier.atStart()
        assertEquals(2, http.requests.size)
    }

    @Test
    fun aWaitTheServiceAskedForIsKept() {
        keep(asked = true)
        assertEquals(MINUTE, retrier.atStart())
        assertEquals(0, http.requests.size)
        time += MINUTE
        http.script += sent
        assertNull(retrier.atWake(back = false))
    }

    @Test
    fun aWakeTriesOnlyWhatIsDue() {
        keep(1)
        time += MINUTE / 2
        keep(2)
        time += MINUTE / 2
        http.script += sent
        assertEquals(MINUTE / 2, retrier.atWake(back = false))
        assertEquals(listOf(id(2)), outbox.items().map { it.id })
    }

    @Test
    fun theNetworkBringsOneEarlyTryInTenMinutes() {
        keep(offline = true)
        isOnline = false
        assertNull(retrier.networkBack())
        assertEquals("the job itself waits for the network", 0L, retrier.next())
        isOnline = true
        assertEquals(5_000L, retrier.networkBack())
        http.script += offline
        retrier.atWake(back = true)
        assertNull("not again so soon", retrier.networkBack())
        time += 10 * MINUTE
        assertEquals(5_000L, retrier.networkBack())
        http.script += sent
        assertNull(retrier.atWake(back = true))
        assertEquals(2, http.requests.size)
        assertArrayEquals("the same report", http.requests[0].body, http.requests[1].body)
    }

    @Test
    fun theNetworkIsNoReasonAfterAServersAnswer() {
        keep(offline = false)
        assertNull(retrier.networkBack())
    }

    @Test
    fun withoutANetworkNothingIsTriedAndOneFailureEndsTheRound() {
        keep(1)
        keep(2)
        isOnline = false
        time += MINUTE
        retrier.atStart()
        retrier.atWake(back = false)
        assertEquals(0, http.requests.size)
        isOnline = true
        http.script += offline
        retrier.atWake(back = false)
        assertEquals(1, http.requests.size)
    }

    @Test
    fun theUsersSendGoesFirst() {
        keep()
        time += MINUTE
        retrier.atWake(back = false, hurry = { true })
        assertEquals(0, http.requests.size)
    }

    @Test
    fun sendNowTriesAStoppedOneToo() {
        keep()
        outbox.record(FeedbackAnswer.Refused("no"), id(1))
        http.script += sent
        assertEquals(FeedbackAnswer.Sent, retrier.sendNow(id(1)))
        assertNull(retrier.sendNow(id(1)))
        assertTrue(outbox.items().isEmpty())
    }

    @Test
    fun aDeletedReportStaysDeletedWhenItsTryEnds() {
        keep()
        http.script += { request ->
            outbox.remove(id(1))
            down(request)
        }
        retrier.sendNow(id(1))
        assertEquals(0, folder.list()!!.size)
    }

    // endregion
}
