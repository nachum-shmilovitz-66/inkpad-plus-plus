package app.inkpad.feedback

import android.content.Context
import android.os.Build
import app.inkpad.BuildConfig
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The app's own log file, which Send Feedback can attach: `inkpad-app.log` in a private folder, one line per entry. A file that would
 * pass 10 MB is renamed with a time stamp and a new one starts; all the logs together stay under 100 MB. It records what helps a
 * report (start, update checks, Send Feedback) and never a file's name, path or address, a text or a secret.
 * Writing must never stop the app: every IO error is swallowed.
 */
class LogWriter(
    val directory: File,
    private val maxFileBytes: Long = MAX_FILE_BYTES,
    private val retentionBytes: Long = LogFolder.RETENTION_BYTES,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    val file = File(directory, FILE_NAME)
    private var pruned = false

    @Synchronized
    fun write(message: String, now: Long = System.currentTimeMillis()) {
        try {
            val line = line(message, now, zone).toByteArray()
            directory.mkdirs()
            if (file.length() > 0 && file.length() + line.size > maxFileBytes) {
                file.renameTo(File(directory, "inkpad-app-${ROLLED.format(Instant.ofEpochMilli(now).atZone(zone))}.log"))
                pruned = false
            }
            file.appendBytes(line)
            if (!pruned) { // at the first entry and after each new file: the folder stays under the limit
                LogFolder.prune(directory, retentionBytes, keep = file)
                pruned = true
            }
        } catch (_: IOException) {
            // Not worth telling anybody.
        }
    }

    /** A crash by its class and Inkpad's own stack frames: the message could quote a file's name or text. */
    fun writeCrash(error: Throwable) {
        val causes = generateSequence(error) { it.cause.takeIf { cause -> cause !== it } }.take(5).joinToString(" caused by ") { cause ->
            val frames = cause.stackTrace.filter { it.className.startsWith("app.inkpad.") }.take(12)
                .joinToString("") { " at ${it.className}.${it.methodName}:${it.lineNumber}" }
            cause.javaClass.name + frames
        }
        write("Crash: $causes")
    }

    companion object {
        const val FILE_NAME = "inkpad-app.log"
        const val MAX_FILE_BYTES = 10L * 1024 * 1024
        private val STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss xxx", Locale.ROOT)
        private val ROLLED = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS", Locale.ROOT)

        // Nobody should log these; this is the net under it.
        private val EMAIL = Regex("""[\p{L}\p{N}._%+\-]+@[\p{L}\p{N}\-]+(\.[\p{L}\p{N}\-]+)+""")
        private val ADDRESS = Regex("""(?i)\b[a-z][a-z0-9+.\-]*:/\S*""")
        private val PATH = Regex("""(?<![\w<])/[\w.\-]+/\S*""")

        fun line(message: String, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
            val flat = message.lineSequence().filter { it.isNotBlank() }.joinToString(" ").map { if (it.isISOControl()) ' ' else it }.joinToString("")
            val clean = PATH.replace(ADDRESS.replace(EMAIL.replace(flat, "<email>"), "<address>"), "<path>")
            return "${STAMP.format(Instant.ofEpochMilli(now).atZone(zone))}  $clean\n"
        }
    }
}

/** The log folder's retention: all the logs together stay under 100 MB; the oldest go first. */
object LogFolder {
    const val RETENTION_BYTES = 100L * 1024 * 1024

    /** The folder's *.log files, oldest first. */
    fun logs(directory: File): List<File> = directory.listFiles().orEmpty()
        .filter { it.extension.equals("log", ignoreCase = true) && it.isFile }
        .map { it to it.lastModified() }
        .sortedWith(compareBy({ it.second }, { it.first.name })).map { it.first }

    /** Deletes the oldest logs until the rest total at most [limit] bytes; [keep], the log being written, stays. */
    fun prune(directory: File, limit: Long = RETENTION_BYTES, keep: File? = null) {
        val all = logs(directory).map { it to it.length() }
        var total = all.sumOf { it.second }
        for ((log, size) in all) {
            if (total <= limit) return
            if (log.absoluteFile != keep?.absoluteFile && log.delete()) total -= size
        }
    }
}

/** The app-wide log. [start] may be called any number of times, from the window and from the background job. */
object AppLog {
    @Volatile
    private var log: LogWriter? = null

    @Synchronized
    fun start(context: Context) {
        if (log != null) return
        val started = LogWriter(directory(context))
        log = started
        started.write("Inkpad++ ${BuildConfig.VERSION_NAME} started, ${Feedback.system()}")
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            started.writeCrash(error)
            previous?.uncaughtException(thread, error)
        }
    }

    /** Never a file's name, path or address, a text, a contact or a secret. */
    fun write(message: String) {
        log?.write(message)
    }

    fun directory(context: Context) = File(context.applicationContext.filesDir, "logs")
}

/** Android's version and the processor, as the log and a report name them. */
fun Feedback.system(): String = "Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT} (${Build.SUPPORTED_ABIS.firstOrNull().orEmpty()})"
