package app.inkpad.help

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Timer
import java.util.concurrent.CancellationException
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.schedule

/** One request. A redirect is never followed: it comes back as the answer, and the caller decides. */
class HttpRequest(
    val url: String,
    val body: ByteArray? = null,
    val headers: Map<String, String> = emptyMap(),
    /** The longest wait for a connection, and for the next bytes. */
    val connectMillis: Int = 15_000,
    val readMillis: Int = 30_000,
    /** The longest the whole exchange may take. */
    val deadlineMillis: Long,
    /** The most bytes of the answer that are read; a longer answer is an error. */
    val maxResponse: Long,
    /** Gets the body of a 200 piece by piece, instead of [HttpResponse.body]. */
    val sink: ((ByteArray, Int) -> Unit)? = null,
)

/** [header] ignores upper and lower case. */
class HttpResponse(val status: Int, private val headers: Map<String, String> = emptyMap(), val body: ByteArray = ByteArray(0)) {
    fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
}

/** More came than was asked for: something answered, but not what should. */
class AnswerTooLong : IOException("answer too long")

/** Injected, so that tests never reach a real server. Blocks: never on the main thread. */
fun interface Http {
    @Throws(IOException::class)
    fun send(request: HttpRequest): HttpResponse
}

/** [Http] over the system's connections, HTTPS only. [open] is replaced only to test the limits against a local socket. */
class UrlHttp(
    private val open: (String) -> HttpURLConnection = { URL(it).openConnection() as? HttpsURLConnection ?: throw IOException("not https") },
) : Http {
    override fun send(request: HttpRequest): HttpResponse {
        val connection = open(request.url)
        val end = System.nanoTime() + request.deadlineMillis * 1_000_000
        val timer = Timer("http-deadline", true)
        try {
            timer.schedule(request.deadlineMillis) { connection.disconnect() }
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = request.connectMillis
            connection.readTimeout = request.readMillis
            connection.setRequestProperty("User-Agent", "Inkpad")
            request.headers.forEach(connection::setRequestProperty)
            if (request.body != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(request.body.size)
                connection.outputStream.use { it.write(request.body) }
            }
            val status = connection.responseCode
            val headers = connection.headerFields.orEmpty().entries.mapNotNull { (name, values) -> name?.let { it to values.last() } }.toMap()
            if (status != 200) return HttpResponse(status, headers)
            val body = ByteArrayOutputStream()
            connection.inputStream.use { copy(it, request.maxResponse, end, request.sink ?: { bytes, count -> body.write(bytes, 0, count) }) }
            return HttpResponse(status, headers, body.toByteArray())
        } catch (e: IOException) {
            throw if (System.nanoTime() - end > 0) SocketTimeoutException("took too long") else e
        } catch (e: CancellationException) {
            throw e // the sink's: the person pressed Cancel
        } catch (e: IllegalStateException) {
            // Disconnecting from the timer can surface as an unchecked exception inside the connection.
            throw IOException("request failed", e)
        } catch (e: NullPointerException) {
            throw IOException("request failed", e)
        } finally {
            timer.cancel()
            connection.disconnect()
        }
    }

    private fun copy(input: InputStream, max: Long, end: Long, sink: (ByteArray, Int) -> Unit) {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return
            total += count
            if (total > max) throw AnswerTooLong()
            // Disconnecting does not wake every blocked read, and a server can send a byte now and then for ever.
            if (System.nanoTime() - end > 0) throw SocketTimeoutException("took too long")
            sink(buffer, count)
        }
    }
}
