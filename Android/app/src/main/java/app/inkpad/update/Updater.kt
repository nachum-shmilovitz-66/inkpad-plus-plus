package app.inkpad.update

import app.inkpad.help.AnswerTooLong
import app.inkpad.help.Http
import app.inkpad.help.HttpRequest
import app.inkpad.help.HttpResponse
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/** The downloaded file failed a check and was deleted. */
class ApkRejected(val problem: ApkProblem) : IOException(problem.name)

/** GitHub's limit stopped the download. */
class LimitReached(val until: Long) : IOException("GitHub's limit")

/** The device has no room for the download. */
class NoRoom : IOException("no room")

/** Reads which release is the newest, and downloads and checks its APK. Blocks: never on the main thread. */
class Updater(
    private val http: Http,
    /** The app's private cache folder for downloads; other apps may read a file of it only when it is shared with them. */
    private val folder: File,
    private val installed: () -> PackageFacts,
    private val read: (File) -> PackageFacts?,
    private val now: () -> Long = System::currentTimeMillis,
    private val room: (File) -> Long = File::getUsableSpace,
) {
    fun check(): CheckResult = try {
        var from = Updates.LATEST
        var release: String? = null
        var answer = get(from, CHECK_TIME, MAX_ANSWER)
        // Two steps: to the newest release, and from it to GitHub's storage. A third is refused by isNextStep.
        while (answer.status in 300..399) {
            val link = answer.header("location").orEmpty()
            if (!Updates.isNextStep(from, link)) return CheckResult.Failed(CheckFailure.OTHER, detail = "redirect to an unexpected address")
            if (release == null) release = link
            from = link
            answer = get(from, CHECK_TIME, MAX_ANSWER)
        }
        Updates.result(answer.status, String(answer.body, Charsets.UTF_8), now(), release, answer::header)
    } catch (_: AnswerTooLong) {
        CheckResult.Failed(CheckFailure.OTHER, detail = "answer too long")
    } catch (e: IOException) {
        CheckResult.Failed(CheckFailure.OFFLINE, detail = e.javaClass.simpleName)
    }

    /**
     * The file is returned only after every check in [ApkCheck]; otherwise nothing of it stays. [onProgress] hears how much arrived,
     * and stops the download by throwing.
     */
    @Throws(IOException::class)
    fun download(release: Release, onProgress: (Float) -> Unit): File {
        clear()
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("no folder for the download")
        if (room(folder) < release.size) throw NoRoom()
        // A name of its own, so that a cancelled download that is still ending can't delete the next one's file.
        val file = File(folder, "${System.nanoTime()}.apk")
        var fits = false
        try {
            file.outputStream().use { output ->
                var done = 0L
                val sink = { bytes: ByteArray, count: Int ->
                    output.write(bytes, 0, count)
                    done += count
                    onProgress((done.toFloat() / release.size).coerceAtMost(1f))
                }
                var answer = get(release.url, DOWNLOAD_TIME, release.size, sink)
                if (answer.status in 300..399) {
                    val link = answer.header("location").orEmpty()
                    if (!Updates.isDownload(link)) throw IOException("redirect to an unexpected address")
                    answer = get(link, DOWNLOAD_TIME, release.size, sink)
                }
                Updates.limitedUntil(answer.status, now(), answer::header)?.let { throw LimitReached(it) }
                if (answer.status != 200) throw IOException("HTTP ${answer.status}")
            }
            ApkCheck.problem(file, release, installed(), read)?.let { throw ApkRejected(it) }
            fits = true
            return file
        } finally {
            if (!fits) file.delete() // Cancel too
        }
    }

    /** Deletes earlier downloads: an installed update leaves its file behind. */
    fun clear() {
        folder.listFiles().orEmpty().forEach { it.delete() }
    }

    private fun get(url: String, time: Long, most: Long, sink: ((ByteArray, Int) -> Unit)? = null): HttpResponse =
        http.send(HttpRequest(url, headers = mapOf("Accept" to "application/octet-stream"), deadlineMillis = time, maxResponse = most, sink = sink))

    private companion object {
        const val CHECK_TIME = 30_000L
        const val DOWNLOAD_TIME = 15 * 60_000L
        const val MAX_ANSWER = 256 * 1024L
    }
}
