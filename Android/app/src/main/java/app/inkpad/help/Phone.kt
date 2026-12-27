package app.inkpad.help

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import app.inkpad.feedback.Feedback
import app.inkpad.feedback.FeedbackMail
import app.inkpad.update.ApkCheck
import app.inkpad.update.PackageFacts
import java.io.File
import java.security.MessageDigest

/** What Android knows about packages, and the screens of other apps that Help opens. The openers answer false when nothing could open. */
interface Phone {
    fun installed(): PackageFacts

    /** Null when Android can't read the file as an APK. */
    fun archive(file: File): PackageFacts?

    /** Whether Android lets this app open the installer ("Install unknown apps"). */
    fun canInstall(): Boolean
    fun openInstallPermission(): Boolean

    /** Android shows its own question; nothing is installed without the person's yes. */
    fun install(apk: File): Boolean
    fun openPage(url: String): Boolean

    /** A new email with the zip attached; the person sends it. */
    fun mail(mail: FeedbackMail): Boolean
}

/** Hands out the two folders of res/xml/help_shared_files.xml. A class of its own, since the manifest may name each provider only once. */
class HelpFiles : FileProvider()

class AndroidPhone(private val context: Context) : Phone {
    private val packages: PackageManager = context.packageManager

    override fun installed(): PackageFacts = facts(packages.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES))

    @Suppress("DEPRECATION") // Android 9 leaves out signingInfo for a file, but gives the old field.
    override fun archive(file: File): PackageFacts? {
        val info = packages.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNING_CERTIFICATES) ?: return null
        if (info.signingInfo != null) return facts(info)
        return packages.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNATURES)?.let(::facts)
    }

    @Suppress("DEPRECATION")
    private fun facts(info: PackageInfo) = PackageFacts(
        info.packageName, info.versionName.orEmpty(), info.longVersionCode,
        (info.signingInfo?.apkContentsSigners ?: info.signatures).orEmpty()
            .map { ApkCheck.hex(MessageDigest.getInstance("SHA-256").digest(it.toByteArray())) }.toSet(),
    )

    override fun canInstall() = packages.canRequestPackageInstalls()

    override fun openInstallPermission() = open(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))

    override fun install(apk: File) = open(installIntent(shared(apk)))

    override fun openPage(url: String) = open(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))

    override fun mail(mail: FeedbackMail): Boolean {
        val intent = mailIntent(mail, shared(mail.zip))
        // Email apps only; without one, Android's own choice of apps that take a file.
        val byEmail = Intent(intent).apply { selector = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")) }
        return open(byEmail) || open(Intent.createChooser(intent, null))
    }

    private fun shared(file: File): Uri = FileProvider.getUriForFile(context, context.packageName + PROVIDER, file)

    private fun open(intent: Intent): Boolean = try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false // the found activity isn't open to other apps
    }

    companion object {
        private const val PROVIDER = ".help.files"

        /** The only two folders the provider hands files out of (res/xml/help_shared_files.xml). */
        fun feedbackFolder(context: Context) = File(context.cacheDir, "feedback")
        fun updatesFolder(context: Context) = File(context.cacheDir, "updates")

        /**
         * CLEAR_TASK closes an installer window that is still open: otherwise Android only brings it back with its last answer, such as
         * "App installed", and never asks.
         */
        fun installIntent(apk: Uri): Intent = Intent(Intent.ACTION_VIEW).setDataAndType(apk, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)

        fun mailIntent(mail: FeedbackMail, zip: Uri): Intent = Intent(Intent.ACTION_SEND).setType("application/zip")
            .putExtra(Intent.EXTRA_EMAIL, arrayOf(Feedback.ADDRESS)).putExtra(Intent.EXTRA_SUBJECT, mail.subject)
            .putExtra(Intent.EXTRA_TEXT, mail.body).putExtra(Intent.EXTRA_STREAM, zip)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply { clipData = ClipData.newRawUri(mail.zip.name, zip) }

        /** The device's own name, as its owner set it, or its model. */
        fun machine(context: Context): String = Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
            ?.takeIf { it.isNotBlank() } ?: "${Build.MANUFACTURER} ${Build.MODEL}"
    }
}
