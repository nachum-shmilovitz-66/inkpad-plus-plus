package app.inkpad.update

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale

/** An installed app or an APK file, as Android reads it. [signers] are SHA-256 digests of its signing certificates. */
data class PackageFacts(val packageName: String, val versionName: String, val versionCode: Long, val signers: Set<String>)

/** Why a downloaded file is not handed to Android. */
enum class ApkProblem { WRONG_SIZE, WRONG_DIGEST, UNREADABLE, WRONG_PACKAGE, OTHER_SIGNER, NOT_NEWER, WRONG_VERSION }

/** Every check between a download and Android's own install question. */
object ApkCheck {
    /** Null when everything fits. [read] is only called once the bytes are the ones that were announced. */
    @Throws(IOException::class)
    fun problem(file: File, release: Release, installed: PackageFacts, read: (File) -> PackageFacts?): ApkProblem? {
        if (file.length() != release.size) return ApkProblem.WRONG_SIZE
        if (sha256(file) != release.sha256) return ApkProblem.WRONG_DIGEST
        val apk = read(file) ?: return ApkProblem.UNREADABLE
        return when {
            apk.packageName != installed.packageName -> ApkProblem.WRONG_PACKAGE
            apk.signers.isEmpty() -> ApkProblem.UNREADABLE
            apk.signers != installed.signers -> ApkProblem.OTHER_SIGNER
            apk.versionCode <= installed.versionCode -> ApkProblem.NOT_NEWER
            apk.versionName != release.version -> ApkProblem.WRONG_VERSION
            else -> null
        }
    }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return hex(digest.digest())
    }

    fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(Locale.ROOT, it) }
}
