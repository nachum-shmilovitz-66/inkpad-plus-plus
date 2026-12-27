package app.inkpad.help

import android.app.job.JobScheduler
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import androidx.core.content.FileProvider
import app.inkpad.feedback.FeedbackMail
import app.inkpad.feedback.JobPlanner
import app.inkpad.instrumentation
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the app asks of Android, and what it opens to other apps. */
class AndroidPhoneTest {
    private val context = instrumentation.targetContext
    private val authority = context.packageName + ".help.files"

    private fun info(flags: Int) = context.packageManager.getPackageInfo(context.packageName, flags)

    @Test
    fun onlyThreePermissions() {
        val asked = info(PackageManager.GET_PERMISSIONS).requestedPermissions!!.toSet()
        // AndroidX adds one of the app's own, which it gives to nobody.
        val expected = setOf("INTERNET", "ACCESS_NETWORK_STATE", "REQUEST_INSTALL_PACKAGES").map { "android.permission.$it" }
        assertEquals(expected.toSet(), asked.filterNot { it.startsWith(context.packageName) }.toSet())
    }

    @Test
    fun onlyTheWindowIsOpenToOtherApps() {
        val all = info(PackageManager.GET_ACTIVITIES or PackageManager.GET_SERVICES or PackageManager.GET_PROVIDERS)
        val open = (all.activities.orEmpty().toList() + all.services.orEmpty() + all.providers.orEmpty())
            .filter { it.exported && it.name.startsWith("app.inkpad.") }.map { it.name }
        assertEquals(listOf("app.inkpad.ui.MainActivity"), open)
        val job = all.services!!.single { it.name == "app.inkpad.feedback.FeedbackJob" }
        assertEquals("android.permission.BIND_JOB_SERVICE", job.permission)
        val provider = all.providers!!.single { it.authority == authority }
        assertTrue(!provider.exported && provider.grantUriPermissions)
    }

    @Test
    fun theProviderHandsOutOnlyTheTwoFolders() {
        for (folder in listOf(AndroidPhone.feedbackFolder(context), AndroidPhone.updatesFolder(context))) {
            val uri = FileProvider.getUriForFile(context, authority, File(folder, "a.zip"))
            assertEquals("content", uri.scheme)
        }
        val others = listOf(
            File(context.filesDir, "logs/inkpad-app.log"), File(context.noBackupFilesDir, "feedback-outbox/a"), File(context.cacheDir, "other/a"),
            File(context.cacheDir, "feedback/../a"), context.getDatabasePath("a"),
        )
        for (file in others) assertThrows(IllegalArgumentException::class.java) { FileProvider.getUriForFile(context, authority, file) }
        for (road in listOf("feedback/..%2F..%2Ffiles%2Flogs%2Finkpad-app.log", "files/logs/inkpad-app.log")) {
            assertThrows(Exception::class.java) { context.contentResolver.openInputStream(Uri.parse("content://$authority/$road"))!!.close() }
        }
        val zip = FileProvider.getUriForFile(context, authority, File(AndroidPhone.feedbackFolder(context), "a.zip"))
        val other = context.checkUriPermission(zip, 1, Process.SHELL_UID, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        assertEquals("no other app may read without a grant", PackageManager.PERMISSION_DENIED, other)
    }

    @Test
    fun theInstallerStartsAfresh() {
        val uri = Uri.parse("content://$authority/updates/1.apk")
        val intent = AndroidPhone.installIntent(uri)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK, intent.flags)
        assertEquals("application/vnd.android.package-archive", intent.type)
        assertEquals(uri, intent.data)
    }

    @Test
    fun theEmailCarriesTheZip() {
        val uri = Uri.parse("content://$authority/feedback/a.zip")
        val intent = AndroidPhone.mailIntent(FeedbackMail(File("a.zip"), "S", "B"), uri)
        assertArrayEquals(arrayOf("shmilovitz.feedback@gmail.com"), intent.getStringArrayExtra(Intent.EXTRA_EMAIL))
        assertEquals(uri, intent.clipData!!.getItemAt(0).uri)
        assertEquals("S" to "B", intent.getStringExtra(Intent.EXTRA_SUBJECT) to intent.getStringExtra(Intent.EXTRA_TEXT))
        assertEquals("only reading", 0, intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    }

    @Test
    fun readsAnApkAsTheInstalledAppIsRead() {
        val phone = AndroidPhone(context)
        assertEquals(phone.installed(), phone.archive(File(context.packageCodePath)))
        assertEquals(1, phone.installed().signers.size)
        val broken = File(context.cacheDir, "broken.apk").apply { writeText("no") }
        assertNull(phone.archive(broken))
        broken.delete()
    }

    @Test
    fun aWakeIsPlannedForANetworkAndTakenBack() {
        val jobs = context.getSystemService(JobScheduler::class.java)
        val planner = JobPlanner(context)
        planner.plan(3600_000L)
        val job = jobs.getPendingJob(JobPlanner.JOB)!!
        assertEquals(3600_000L, job.minLatencyMillis)
        assertNotNull(job.requiredNetwork)
        assertFalse(job.isPersisted)
        planner.plan(null)
        assertNull(jobs.getPendingJob(JobPlanner.JOB))
    }
}
