package app.inkpad.update

import app.inkpad.help.AnswerTooLong
import app.inkpad.help.HttpResponse
import app.inkpad.help.ScriptedHttp
import app.inkpad.help.answer
import app.inkpad.help.file
import app.inkpad.help.redirect
import app.inkpad.help.temporaryFolder
import java.io.File
import java.io.IOException
import java.net.UnknownHostException
import java.util.concurrent.CancellationException
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

internal const val STORAGE = "https://release-assets.githubusercontent.com/one"
internal val APK = ByteArray(5000) { it.toByte() }
internal val INSTALLED = PackageFacts("app.inkpad.inkpad", "1.2.2", 10202, setOf("key"))
internal val NEXT = INSTALLED.copy(versionName = "1.2.3", versionCode = 10203)
internal val APK_DIGEST: String = File.createTempFile("inkpad", ".apk").let { file ->
    file.writeBytes(APK)
    ApkCheck.sha256(file).also { file.delete() }
}
internal val RELEASE = Release("1.2.3", Updates.address("1.2.3"), APK.size.toLong(), APK_DIGEST)

internal fun aboutUrl(version: String = "1.2.3") = "${Updates.PAGE}/download/v$version/latest.json"
internal fun about(version: String = "1.2.3") =
    """{"version": "$version", "notes": ["Better"], "files": [{"name": "Inkpad++-$version.apk", "size": ${APK.size}, "sha256": "$APK_DIGEST"}]}"""

class UpdaterTest {
    private val folder = temporaryFolder()
    private var archive: PackageFacts? = NEXT
    private var room = Long.MAX_VALUE
    private val http = ScriptedHttp()
    private val updater = Updater(http, folder, { INSTALLED }, { archive }, { 1000L }, { room })

    @After
    fun delete() {
        folder.deleteRecursively()
    }

    private fun left() = folder.list()!!.toList()

    // region Check

    @Test
    fun followsTheTwoStepsAndFindsTheRelease() {
        http.script += listOf(redirect(aboutUrl()), redirect(STORAGE), answer(200, about()))
        assertEquals(CheckResult.Found(RELEASE.copy(notes = listOf("Better"))), updater.check())
        assertEquals(listOf(Updates.LATEST, aboutUrl(), STORAGE), http.urls)
        assertTrue("limits", http.requests.all { it.deadlineMillis <= 30_000 && it.maxResponse <= 256 * 1024 && it.body == null })
    }

    @Test
    fun anUnexpectedRedirectIsNotFollowed() {
        val roads = listOf(
            listOf("https://evil.example/latest.json"), listOf(STORAGE), listOf(aboutUrl(), "https://evil.example/x"),
            listOf(aboutUrl(), STORAGE, STORAGE),
            listOf(aboutUrl(), STORAGE.replace("https", "http")),
        )
        for (road in roads) {
            http.requests.clear()
            http.script += road.map(::redirect)
            assertEquals(CheckFailure.OTHER, (updater.check() as CheckResult.Failed).failure)
            assertEquals("the last address is never asked", road.size, http.requests.size)
            assertTrue(road.last() !in http.urls.drop(road.size))
        }
    }

    @Test
    fun aReleaseForTheMacOnly() {
        http.script += listOf(redirect(aboutUrl()), answer(404))
        assertEquals(CheckFailure.NO_FILE, (updater.check() as CheckResult.Failed).failure)
    }

    @Test
    fun failuresAreToldApart() {
        http.script += { throw UnknownHostException("no") }
        assertEquals(CheckFailure.OFFLINE, (updater.check() as CheckResult.Failed).failure)
        http.script += { throw AnswerTooLong() }
        assertEquals(CheckFailure.OTHER, (updater.check() as CheckResult.Failed).failure)
        http.script += answer(429, "", "Retry-After" to "60")
        assertEquals(CheckResult.Failed(CheckFailure.LIMITED, 61_000), updater.check())
    }

    // endregion

    // region Download

    private fun refuses(problem: ApkProblem, bytes: ByteArray = APK) {
        http.script += file(bytes)
        assertEquals(problem, assertThrows(ApkRejected::class.java) { updater.download(RELEASE) {} }.problem)
        assertEquals("nothing of it stays", emptyList<String>(), left())
    }

    @Test
    fun aGoodFileIsHandedOver() {
        File(folder, "old.apk").writeText("an earlier download")
        val progress = mutableListOf<Float>()
        http.script += listOf(redirect(STORAGE), file(APK))
        val apk = updater.download(RELEASE) { progress += it }
        assertArrayEquals(APK, apk.readBytes())
        assertEquals("earlier downloads are deleted", listOf(apk.name), left())
        assertEquals(1f, progress.last())
        assertEquals(progress.sorted(), progress)
        assertEquals(listOf(RELEASE.url, STORAGE), http.urls)
        assertTrue(http.requests.all { it.maxResponse == RELEASE.size && it.deadlineMillis <= 15 * 60_000 })
    }

    @Test
    fun aWrongFileIsDeleted() {
        refuses(ApkProblem.WRONG_SIZE, APK.copyOf(4999))
        refuses(ApkProblem.WRONG_DIGEST, APK.copyOf().also { it[7]++ })
        val wrong = mapOf(
            null to ApkProblem.UNREADABLE,
            NEXT.copy(packageName = "other.app") to ApkProblem.WRONG_PACKAGE,
            NEXT.copy(signers = emptySet()) to ApkProblem.UNREADABLE,
            NEXT.copy(signers = setOf("other")) to ApkProblem.OTHER_SIGNER,
            NEXT.copy(signers = setOf("key", "other")) to ApkProblem.OTHER_SIGNER,
            NEXT.copy(versionCode = INSTALLED.versionCode) to ApkProblem.NOT_NEWER,
            NEXT.copy(versionCode = 1) to ApkProblem.NOT_NEWER,
            NEXT.copy(versionName = "1.2.4") to ApkProblem.WRONG_VERSION,
        )
        for ((facts, problem) in wrong) {
            archive = facts
            refuses(problem)
        }
    }

    @Test
    fun aDownloadLeadsOnlyToGitHubsStorage() {
        for (road in listOf(listOf("https://evil.example/a.apk"), listOf(STORAGE, STORAGE), listOf(""))) {
            http.requests.clear()
            http.script += road.map(::redirect)
            assertThrows(IOException::class.java) { updater.download(RELEASE) {} }
            assertEquals(road.size, http.requests.size)
            assertEquals(emptyList<String>(), left())
        }
    }

    @Test
    fun aBrokenDownloadLeavesNothing() {
        http.script += { request ->
            request.sink!!(APK, 100)
            throw IOException("gone")
        }
        assertThrows(IOException::class.java) { updater.download(RELEASE) {} }
        http.script += { request ->
            request.sink!!(APK, 100)
            HttpResponse(200)
        }
        assertThrows(CancellationException::class.java) { updater.download(RELEASE) { throw CancellationException("cancel") } }
        http.script += answer(404)
        assertThrows(IOException::class.java) { updater.download(RELEASE) {} }
        http.script += answer(429, "", "retry-after" to "60")
        assertEquals(61_000, assertThrows(LimitReached::class.java) { updater.download(RELEASE) {} }.until)
        assertEquals(emptyList<String>(), left())
    }

    @Test
    fun withoutRoomNothingIsAsked() {
        room = APK.size - 1L
        assertThrows(NoRoom::class.java) { updater.download(RELEASE) {} }
        assertEquals(0, http.requests.size)
    }

    // endregion
}
