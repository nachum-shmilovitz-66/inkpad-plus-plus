package app.inkpad.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val PAGE = "https://github.com/nachum-shmilovitz-66/inkpad-plus-plus/releases"

class UpdatesTest {
    private val now = 1_800_000_000_000L
    private val hour = 3600_000L
    private val digest = "a".repeat(64)
    private val from = "$PAGE/download/v1.2.3/latest.json"
    private fun apk(name: String = "Inkpad++-1.2.3.apk", size: Any = 5, sha256: String = digest) =
        """{"name": "$name", "size": $size, "sha256": "$sha256"}"""
    private fun about(files: String = apk(), version: String = "1.2.3", notes: String = "[]") =
        """{"version": "$version", "notes": $notes, "files": [$files], "x": 1}"""
    private fun result(body: String, status: Int = 200, from: String? = this.from, vararg headers: Pair<String, String>) =
        Updates.result(status, body, now, from) { headers.toMap()[it] }

    private fun failure(result: CheckResult) = (result as CheckResult.Failed).failure

    @Test
    fun theAddressIsMadeFromTheVersion() {
        assertEquals("$PAGE/download/v1.2.3/Inkpad%2B%2B-1.2.3.apk", Updates.address("1.2.3"))
        assertEquals("$PAGE/latest/download/latest.json", Updates.LATEST)
    }

    @Test
    fun findsTheAppsOwnFileAmongOthers() {
        val pkg = """{"name": "Inkpad++-1.2.3.pkg", "size": 9, "sha256": "x", "url": "https://evil.example"}"""
        val found = result(about("$pkg, ${apk()}", notes = """["One", "Get https://x.example", "Two"]"""))
        assertEquals(CheckResult.Found(Release("1.2.3", Updates.address("1.2.3"), 5, digest, listOf("One", "Two"))), found)
    }

    @Test
    fun aReleaseWithoutAnApkIsNoAnswer() {
        assertEquals(CheckFailure.NO_FILE, failure(result(about("""{"name": "Inkpad++-1.2.3.pkg", "size": 9, "sha256": "$digest"}"""))))
        assertEquals(CheckFailure.NO_FILE, failure(result(about(apk("Inkpad++-1.2.2.apk")))))
        assertEquals("no latest.json in the release", CheckFailure.NO_FILE, failure(result("Not Found", 404)))
        assertEquals("not even a release", CheckFailure.OTHER, failure(result("Not Found", 404, from = null)))
    }

    @Test
    fun whatIsNotClearIsRefused() {
        val bad = listOf(
            "", "<html>", "[]", """{"files": []}""", about(version = "1.2"), about(version = "../1.2.3"), about(version = "1.2.4"),
            about(apk(size = 0)), about(apk(size = -1)), about(apk(size = Updates.MAX_APK + 1)),
            about(apk(sha256 = "")), about(apk(sha256 = "A".repeat(64))),
        )
        for (body in bad) assertEquals(body, CheckFailure.OTHER, failure(result(body)))
        assertEquals("the file of another release", CheckFailure.OTHER, failure(result(about(), from = "$PAGE/download/v1.2.4/latest.json")))
        assertEquals("no redirect named a release", CheckFailure.OTHER, failure(result(about(), from = null)))
        assertEquals(CheckFailure.OTHER, failure(result("", 500)))
        assertEquals(CheckFailure.OTHER, failure(result("", 403)))
    }

    @Test
    fun theLimitsTimeComesFromTheAnswer() {
        fun until(status: Int, vararg headers: Pair<String, String>) = Updates.limitedUntil(status, now) { headers.toMap()[it] }
        assertEquals(now + 60_000, until(429, "retry-after" to "60"))
        assertEquals(now + 60_000, until(403, "retry-after" to "60"))
        assertEquals(now + 1_200_000, until(403, "x-ratelimit-remaining" to "0", "x-ratelimit-reset" to "${now / 1000 + 1200}"))
        assertEquals("no time given", now + hour, until(429))
        for (odd in listOf("999999999999", "-5", "0")) assertEquals(odd, now + hour, until(429, "retry-after" to odd))
        assertEquals("a wrong clock", now + hour, until(403, "x-ratelimit-remaining" to "0", "x-ratelimit-reset" to "5"))
        assertNull(until(403))
        assertNull(until(404, "x-ratelimit-remaining" to "0"))
        assertEquals(CheckResult.Failed(CheckFailure.LIMITED, now + 60_000), result("", 429, headers = arrayOf("retry-after" to "60")))
        assertFalse(Updates.limitHolds(now + 3 * hour, now))
    }

    @Test
    fun onlyTheExpectedSteps() {
        val storage = "https://release-assets.githubusercontent.com/x?y=1"
        assertTrue(Updates.isNextStep(Updates.LATEST, from))
        assertTrue(Updates.isNextStep(from, storage))
        assertFalse("not at once", Updates.isNextStep(Updates.LATEST, storage))
        assertFalse("no second release", Updates.isNextStep(from, "$PAGE/download/v1.2.4/latest.json"))
        assertFalse("no third step", Updates.isNextStep(storage, storage))
        for (other in listOf(
            "$PAGE/download/v1.2.3/other.json", "$PAGE/download/v1.2.3/../x/latest.json",
            "https://github.com/someone/else/releases/download/v1.2.3/latest.json",
            from.replace("https", "http"), "/relative", "",
        )) assertFalse(other, Updates.isNextStep(Updates.LATEST, other))
    }

    @Test
    fun downloadsComeOnlyFromGitHubsStorage() {
        assertTrue(Updates.isDownload("https://objects.githubusercontent.com/a"))
        assertTrue(Updates.isDownload("https://release-assets.githubusercontent.com:443/a"))
        for (other in listOf(
            "http://objects.githubusercontent.com/a", "https://objects.githubusercontent.com.evil.example/a",
            "https://evil.example/objects.githubusercontent.com",
            "https://objects.githubusercontent.com@evil.example/", "https://a@objects.githubusercontent.com/",
            "https://objects.githubusercontent.com:8443/a",
            "https://raw.githubusercontent.com/a", "file:///a", "https://", " ", "",
        )) assertFalse(other, Updates.isDownload(other))
    }

    @Test
    fun notesAreShortPlainLines() {
        val lines = listOf(" A\tb ", "", "see www.x.example", "Inkpad.apk", "SHA256: 1", "x".repeat(300), "2", "3", "4", "5")
        val notes = Updates.notes(lines)
        assertEquals(listOf("A b", "x".repeat(159) + "…", "2", "3", "4"), notes)
    }

    @Test
    fun looksOnceADayAndAnHourAfterAFailure() {
        assertTrue(Updates.dailyDue(now, 0, 0))
        assertFalse(Updates.dailyDue(now, now - 23 * hour, 0))
        assertTrue(Updates.dailyDue(now, now - 24 * hour, now - hour))
        assertFalse(Updates.dailyDue(now, 0, now - hour + 1))
        assertTrue("the clock was set back", Updates.dailyDue(now, now + hour, now + hour))
    }

    @Test
    fun onlyAnAnswerChangesWhatIsKnown() {
        val found = CheckResult.Found(Release("1.2.3", "", 5, digest, listOf("One")))
        val known = UpdateMemory().after(found, "1.2.2", now)
        assertEquals(UpdateMemory("1.2.3", listOf("One"), lastChecked = now), known)
        assertEquals("a failed check hides nothing", known, known.after(CheckResult.Failed(CheckFailure.OFFLINE), "1.2.2", now + 1))
        assertEquals(now + hour, known.after(CheckResult.Failed(CheckFailure.LIMITED, now + hour), "1.2.2", now).limitedUntil)
        assertNull("the newest is running", UpdateMemory().after(found, "1.2.3", now).known)
        assertNull("an older release is no update", UpdateMemory().after(found, "1.10.0", now).known)
        assertNull("installed meanwhile", known.started("1.2.3").known)
        assertEquals("1.2.3", known.notice)
        assertNull("Later", known.copy(later = "1.2.3").notice)
        assertEquals("a newer one is news again", "1.2.4", known.copy(later = "1.2.3", known = "1.2.4").notice)
    }
}
