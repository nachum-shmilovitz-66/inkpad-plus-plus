package app.inkpad.update

import app.inkpad.app.MemoryValues
import app.inkpad.help.FakePhone
import app.inkpad.help.HttpResponse
import app.inkpad.help.ScriptedHttp
import app.inkpad.help.answer
import app.inkpad.help.file
import app.inkpad.help.redirect
import app.inkpad.help.temporaryFolder
import java.net.UnknownHostException
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every state of the update, over a scripted server. Everything runs at once, on the test's own thread. */
class UpdateCenterTest {
    private val folder = temporaryFolder()
    private val values = MemoryValues()
    private val http = ScriptedHttp()
    private val phone = FakePhone(INSTALLED, NEXT)
    private var time = 1_800_000_000_000L
    private val hour = 3600_000L

    private fun center(
        version: String = "1.2.2", looks: Boolean = true, main: CoroutineDispatcher = Dispatchers.Unconfined,
        io: CoroutineDispatcher = Dispatchers.Unconfined,
    ) = UpdateCenter(
        version, values, Updater(http, folder, phone::installed, phone::archive, { time }, { Long.MAX_VALUE }), phone, CoroutineScope(main), io,
        looks, { time }, {},
    )

    @After
    fun delete() {
        folder.deleteRecursively()
    }

    private fun willFind(version: String = "1.2.3") {
        http.script += listOf(redirect(aboutUrl(version)), redirect(STORAGE), answer(200, about(version)))
    }

    private fun willLoad() {
        http.script += listOf(redirect(STORAGE), file(APK))
    }

    private fun offline() {
        http.script += { throw UnknownHostException("no") }
    }

    /** A center that knows of 1.2.3. */
    private fun known(): UpdateCenter {
        willFind()
        return center().also { it.opened() }
    }

    @Test
    fun aStartFindsANewerVersion() {
        val center = known()
        assertEquals("1.2.3", center.memory.known)
        assertEquals("1.2.3", center.memory.notice)
        assertEquals(listOf("Better"), center.memory.notes)
        assertEquals(UpdateState.Idle, center.state)
        assertEquals("nothing is downloaded by itself", 3, http.requests.size)
    }

    @Test
    fun theNewestVersionIsRunning() {
        willFind("1.2.2")
        val center = center()
        center.look(byHand = true)
        assertNull(center.memory.known)
        assertEquals(time, center.memory.lastChecked)
        assertEquals(UpdateState.Idle, center.state)
    }

    @Test
    fun aFailedCheckIsNeverUpToDate() {
        http.script += listOf(redirect(aboutUrl()), answer(404))
        val center = center()
        center.look(byHand = true)
        assertEquals(UpdateState.CheckFailed(CheckFailure.NO_FILE), center.state)
        assertEquals(0L, center.memory.lastChecked)
        assertNull(center.memory.known)
        offline()
        center.look(byHand = true)
        assertEquals(UpdateState.CheckFailed(CheckFailure.OFFLINE), center.state)
    }

    @Test
    fun aFailedCheckKeepsWhatIsKnown() {
        val center = known()
        time += 25 * hour
        offline()
        center.resumed()
        assertEquals("1.2.3", center.memory.notice)
        assertEquals(UpdateState.Idle, center.state)
    }

    @Test
    fun aDebugBuildAndTheSwitchStopOnlyTheAutomaticLook() {
        center(looks = false).run {
            opened()
            resumed()
        }
        val off = center()
        off.setLooksOnOpen(false)
        off.opened()
        off.resumed()
        assertEquals(0, http.requests.size)
        assertFalse("remembered", center().lookOnOpen)
        willFind()
        off.look(byHand = true)
        assertEquals("1.2.3", off.memory.known)
    }

    @Test
    fun looksAgainOnceADay() {
        val center = known()
        center.resumed()
        time += 23 * hour
        center.resumed()
        assertEquals(3, http.requests.size)
        time += hour
        willFind()
        center.resumed()
        assertEquals(6, http.requests.size)
    }

    @Test
    fun theLimitIsKept() {
        http.script += answer(429, "", "retry-after" to "600")
        center().opened()
        val center = center() // the app was started again
        center.opened()
        assertEquals("not asked again", 1, http.requests.size)
        center.look(byHand = true)
        assertEquals(UpdateState.CheckFailed(CheckFailure.LIMITED, time + 600_000), center.state)
        time += 600_000
        willFind()
        center.look(byHand = true)
        assertEquals("1.2.3", center.memory.known)
    }

    @Test
    fun laterHidesTheCardButNotTheUpdate() {
        val center = known()
        center.later()
        assertNull(center.memory.notice)
        assertEquals("1.2.3", center.memory.known)
        val again = center()
        assertNull(again.memory.notice)
        willFind("1.2.4")
        again.look(byHand = true)
        assertEquals("1.2.4", again.memory.notice)
    }

    @Test
    fun anInstalledUpdateIsNoNews() {
        known()
        assertNull(center("1.2.3").memory.known)
        assertEquals("1.2.3", center("1.2.2").memory.known)
    }

    @Test
    fun downloadsAndOpensTheInstallerOnce() {
        val center = known()
        willLoad()
        center.start()
        val ready = center.state as UpdateState.Ready
        assertEquals("1.2.3", ready.version)
        assertTrue("only while the card is on the screen", phone.installedFiles.isEmpty())
        center.offer()
        center.offer()
        assertEquals(listOf(ready.apk), phone.installedFiles)
        center.install() // the person's own tap
        assertEquals(2, phone.installedFiles.size)
    }

    @Test
    fun withoutAnInstallerItSaysSo() {
        val center = known()
        willLoad()
        center.start()
        phone.opens = false
        center.offer()
        assertTrue((center.state as UpdateState.Ready).blocked)
        phone.opens = true
        center.install()
        assertFalse((center.state as UpdateState.Ready).blocked)
        center.openPage()
        assertEquals(listOf(Updates.PAGE), phone.pages)
    }

    @Test
    fun aFileThatAndroidClearedIsLoadedAgain() {
        val center = known()
        willLoad()
        center.start()
        (center.state as UpdateState.Ready).apk.delete()
        willLoad()
        center.install()
        assertTrue((center.state as UpdateState.Ready).apk.exists())
    }

    @Test
    fun asksForAndroidsPermissionFirstAndGoesOn() {
        val center = known()
        phone.allowed = false
        center.start()
        assertEquals(UpdateState.NeedsPermission, center.state)
        assertEquals(0, phone.permissionPages)
        center.askPermission()
        assertEquals(1, phone.permissionPages)
        center.resumed()
        assertEquals("still not allowed", UpdateState.NeedsPermission, center.state)
        phone.allowed = true
        willLoad()
        center.resumed()
        assertTrue(center.state is UpdateState.Ready)
        assertEquals(0L, center.memory.waitingSince)
    }

    @Test
    fun goesOnAfterAndroidEndedTheApp() {
        val first = known()
        phone.allowed = false
        first.start()
        first.askPermission()
        phone.allowed = true
        val again = center(looks = false)
        willFind()
        willLoad()
        again.opened()
        again.resumed()
        assertTrue(again.state is UpdateState.Ready)
    }

    @Test
    fun aLateReturnFromThePermissionStartsNothing() {
        val center = known()
        phone.allowed = false
        center.start()
        center.askPermission()
        phone.allowed = true
        time += 11 * 60_000
        center.resumed()
        assertEquals(UpdateState.NeedsPermission, center.state)
        assertEquals(0L, center.memory.waitingSince)
    }

    @Test
    fun aFailedDownloadSaysWhyAndTheNextTryAsksAgain() {
        val center = known()
        http.script += listOf(redirect(STORAGE), file(APK.copyOf(10)))
        center.start()
        assertEquals(UpdateState.DownloadFailed(DownloadFailure.REJECTED), center.state)
        willFind()
        offline()
        center.start()
        assertEquals(UpdateState.DownloadFailed(DownloadFailure.CONNECTION), center.state)
        willFind()
        http.script += answer(429, "", "retry-after" to "60")
        center.start()
        assertEquals(UpdateState.DownloadFailed(DownloadFailure.LIMITED, time + 60_000), center.state)
        willFind()
        willLoad()
        center.start()
        assertTrue(center.state is UpdateState.Ready)
    }

    @Test
    fun aReleaseThatWasTakenBackIsNotDownloaded() {
        known()
        val again = center()
        willFind("1.2.2")
        again.start()
        assertEquals(UpdateState.Idle, again.state)
        assertNull(again.memory.known)
    }

    /** With a main thread of its own, so that progress and Cancel come in between, as in the app. */
    @Test
    fun showsProgressAndStopsOnCancel() {
        known()
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { main ->
            val center = center(main = main, io = Dispatchers.IO)
            val shown = mutableListOf<UpdateState>()
            val stopped = CountDownLatch(1)
            willFind()
            http.script += redirect(STORAGE)
            http.script += { request ->
                request.sink!!(APK, 1250)
                runBlocking(main) {
                    shown += center.state
                    center.cancel()
                }
                try {
                    request.sink.invoke(APK, 1250)
                } catch (e: CancellationException) {
                    stopped.countDown()
                    throw e
                }
                HttpResponse(200)
            }
            runBlocking(main) { center.start() }
            assertTrue("the download went on", stopped.await(5, TimeUnit.SECONDS))
            for (i in 1..100) if (folder.list()!!.isNotEmpty()) Thread.sleep(50)
            assertEquals("nothing of it stays", 0, folder.list()!!.size)
            assertEquals(listOf(UpdateState.Downloading("1.2.3", 25)), shown)
            assertEquals(UpdateState.Idle, runBlocking(main) { center.state })
        }
    }

    @Test
    fun damagedMemoryIsForgotten() {
        values["UpdateMemory"] = "{\"known\": 5"
        assertEquals(UpdateMemory(), center().memory)
    }
}
