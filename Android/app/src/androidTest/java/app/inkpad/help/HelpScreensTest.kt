package app.inkpad.help

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import app.inkpad.BuildConfig
import app.inkpad.feedback.BitmapPicture
import app.inkpad.onMain
import app.inkpad.update.ApkCheck
import java.io.IOException
import java.security.MessageDigest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class HelpScreensTest {
    @get:Rule
    val rule = createComposeRule()
    private lateinit var host: HelpHost

    @After
    fun close() = host.close()

    private fun start(picture: Boolean = false) {
        val shot = if (picture) BitmapPicture(Bitmap.createBitmap(90, 160, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }) else null
        host = HelpHost(rule, picture = shot)
    }

    private fun text(text: String): SemanticsNodeInteraction = rule.onNodeWithText(text)
    private fun awaitText(text: String) = rule.waitUntil(10_000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    private fun missing(text: String) = rule.onNodeWithText(text).assertDoesNotExist()

    // region Feedback

    @Test
    fun feedbackIsSentAndThePageCloses() {
        start()
        host.server = { HttpResponse(200, body = """{"ok": true}""".toByteArray()) }
        host.run("sendFeedback:")
        text("Send").performScrollTo().assertIsNotEnabled()
        text("Your message").performScrollTo().performTextInput("It broke")
        text("Just an idea").performScrollTo().performClick()
        text("Send").performScrollTo().assertIsEnabled().performClick()
        rule.waitUntil(20_000) { host.help.page == null }
        val body = String(host.requests.single().body!!)
        assertTrue("\"impact\":\"idea\"" in body && "\"app\":\"Inkpad++\"" in body)
        assertEquals("", host.help.feedback.message)
    }

    @Test
    fun withoutAConnectionTheReportWaitsInTheList() {
        start()
        host.server = { throw java.net.UnknownHostException("x") }
        host.run("sendFeedback:")
        text("Your message").performTextInput("It broke")
        text("Send").performScrollTo().performClick()
        awaitText("Saved. It will be sent when you’re online.")
        assertTrue(host.plans.last()!! > 0)
        text("Send by Email Instead").performScrollTo().performClick()
        assertEquals(1, host.phone.mails.size)
        text("Waiting to be sent").performScrollTo().assertIsDisplayed()
        text("It broke").performScrollTo().assertIsDisplayed()
        text("Delete").performScrollTo().performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Waiting to be sent").fetchSemanticsNodes().isEmpty() }
        rule.waitUntil(10_000) { host.plans.last() == null }
    }

    @Test
    fun theScreenshotIsOffAndShownBeforeItGoes() {
        start(picture = true)
        host.run("sendFeedback:")
        text("Include a screenshot of Inkpad++").performScrollTo().assertIsOff()
        rule.onNodeWithContentDescription("The screenshot that is sent").assertDoesNotExist()
        text("Include a screenshot of Inkpad++").performClick()
        rule.onNodeWithContentDescription("The screenshot that is sent").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun typedTextSurvivesBackAndTheLogCanBeRead() {
        start()
        host.run("sendFeedback:")
        text("Your message").performTextInput("Half a rep")
        text("View").performScrollTo().performClick()
        text("Inkpad++’s log").assertIsDisplayed()
        assertTrue(onMain { host.help.onBack() })
        assertTrue(onMain { host.help.onBack() })
        assertTrue("nothing is open any more", !onMain { host.help.onBack() })
        host.run("sendFeedback:")
        text("Half a rep").performScrollTo().assertIsDisplayed()
    }

    // endregion

    // region Help and About

    @Test
    fun helpIsSearched() {
        start()
        host.run("showHelp:")
        text("Send Feedback…").assertIsDisplayed()
        text("Search help").performTextInput("green DOT")
        missing("Tabs")
        text("Updates").performClick()
        text("Send Feedback…").assertDoesNotExist()
        rule.onNodeWithContentDescription("Back").performClick()
        text("Updates").assertIsDisplayed()
        rule.onNodeWithContentDescription("Clear the search").performClick()
        text("Tabs").assertIsDisplayed()
        text("Search help").performTextInput("zebra")
        text("Nothing found for “zebra”. Try another word, or ask with Send Feedback.").assertIsDisplayed()
    }

    @Test
    fun aboutNamesTheVersionTheMakerAndTheLicences() {
        start()
        host.run("orderFrontStandardAboutPanel:")
        text("Version ${BuildConfig.VERSION_NAME}").assertIsDisplayed()
        text("By Shmilovitz").assertIsDisplayed()
        text("Source code").performScrollTo().performClick()
        assertEquals(listOf("https://github.com/nachum-shmilovitz-66/inkpad-plus-plus"), host.phone.pages)
        text("Licences").performScrollTo().performClick()
        val list = rule.onNode(hasScrollAction())
        list.performScrollToNode(hasText("GNU GENERAL PUBLIC LICENSE", substring = true))
        list.performScrollToNode(hasText("Scintilla", substring = true))
    }

    // endregion

    // region Updates

    private fun apk() = ByteArray(3000) { 5 }.also { bytes ->
        val digest = ApkCheck.hex(MessageDigest.getInstance("SHA-256").digest(bytes))
        val next = RecordingPhone.NEXT
        host.release(next, """{"name": "Inkpad++-$next.apk", "size": ${bytes.size}, "sha256": "$digest"}""", bytes)
    }

    @Test
    fun fromTheCardToTheInstaller() {
        start()
        apk()
        onMain { host.help.opened() }
        awaitText("Version 99.0.1 is available")
        assertTrue(host.help.updateKnown)
        text("You have ${BuildConfig.VERSION_NAME}").assertIsDisplayed()
        text("Update").performClick()
        awaitText("Version 99.0.1 is ready")
        text("Android will ask you to install it.").assertIsDisplayed()
        rule.waitUntil(5_000) { host.phone.installs == 1 }
        text("Install").performClick()
        assertEquals(2, host.phone.installs)
    }

    @Test
    fun laterHidesTheCardAndTheDotStays() {
        start()
        apk()
        onMain { host.help.opened() }
        awaitText("Version 99.0.1 is available")
        text("Later").performClick()
        missing("Version 99.0.1 is available")
        assertTrue(host.help.updateKnown)
        host.run("checkForUpdates:")
        text("Faster").assertIsDisplayed()
        text("Download and install").assertIsDisplayed()
    }

    @Test
    fun asksForThePermissionFirst() {
        start()
        apk()
        host.phone.allowed = false
        onMain { host.help.updates.look(byHand = true) }
        awaitText("Version 99.0.1 is available")
        text("Update").performClick()
        text("Open Android’s settings").assertIsDisplayed().performClick()
        host.phone.allowed = true
        onMain { host.help.resumed() }
        awaitText("Version 99.0.1 is ready")
    }

    @Test
    fun aMacOnlyReleaseIsNotUpToDate() {
        start()
        host.release("99.0.2", """{"name": "Inkpad++-99.0.2.pkg", "size": 5, "sha256": "x"}""")
        host.run("checkForUpdates:")
        awaitText("Couldn’t check for updates")
        text("The newest release has no file for Android yet. Try again later.").assertIsDisplayed()
        assertTrue(!host.help.updateKnown)
        host.server = { throw IOException("x") }
        text("Try again").performClick()
        awaitText("Check the connection and try again.")
        host.release(BuildConfig.VERSION_NAME, """{"name": "Inkpad++-${BuildConfig.VERSION_NAME}.apk", "size": 5, "sha256": "${"a".repeat(64)}"}""")
        text("Try again").performClick()
        awaitText("You have the newest version, ${BuildConfig.VERSION_NAME}")
        text("Check now").assertIsDisplayed()
        text("Look for updates when the app opens").performClick()
        assertEquals("false", host.values["checkForUpdatesAutomatically"])
    }

    @Test
    fun aFileThatFailsTheChecksIsNotInstalled() {
        start()
        val next = RecordingPhone.NEXT
        host.release(next, """{"name": "Inkpad++-$next.apk", "size": 3, "sha256": "${"a".repeat(64)}"}""", ByteArray(3))
        host.run("checkForUpdates:")
        awaitText("Download and install")
        text("Download and install").performClick()
        awaitText("Couldn’t download the update")
        text("The file didn’t pass the safety checks, so it was deleted.").assertIsDisplayed()
        text("Open the release page").performClick()
        assertEquals(1, host.phone.pages.size)
        assertEquals(0, host.phone.installs)
        assertEquals(0, AndroidPhone.updatesFolder(host.bench.context).list().orEmpty().size)
    }

    // endregion

    // region What changed

    @Test
    fun whatChangedIsShownOnceBeforeTheNewsOfAnUpdate() {
        host = HelpHost(rule, version = "1.1.11")
        apk()
        onMain {
            host.values["LastVersion"] = "1.1.10"
            host.help.opened()
        }
        awaitText("What changed since 1.1.10")
        text("Inkpad++ is now on Android, for phones and tablets.").assertIsDisplayed()
        rule.waitUntil(10_000) { host.help.updateKnown }
        missing("Update")
        assertEquals("seen, so not again", "1.1.11", host.values["LastVersion"])
        text("OK").performClick()
        missing("What changed since 1.1.10")
        text("Version 99.0.1 is available").assertIsDisplayed()
        onMain { host.help.opened() }
        rule.waitForIdle()
        missing("What changed since 1.1.10")
    }

    // endregion
}
