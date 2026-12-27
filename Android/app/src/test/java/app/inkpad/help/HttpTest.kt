package app.inkpad.help

import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.CancellationException
import kotlin.concurrent.thread
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The limits, against a socket of this computer. */
class HttpTest {
    /** Answers every connection with [write], and hands back what the client sent. */
    private fun serve(write: (java.io.OutputStream) -> Unit, use: (Http, String) -> Unit): List<String> {
        val received = mutableListOf<String>()
        ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { server ->
            thread(isDaemon = true) {
                try {
                    while (true) server.accept().use { socket ->
                        val input = socket.getInputStream()
                        val head = StringBuilder()
                        while (!head.endsWith("\r\n\r\n")) head.append(input.read().also { if (it < 0) return@use }.toChar())
                        val length = Regex("(?i)content-length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
                        received += head.toString() + String(input.readNBytes(length))
                        write(socket.getOutputStream())
                    }
                } catch (_: IOException) {
                    // The test is over, or the client went away.
                }
            }
            use(UrlHttp { URL(it).openConnection() as HttpURLConnection }, "http://127.0.0.1:${server.localPort}/a")
        }
        return received
    }

    private fun java.io.OutputStream.say(text: String) = write(text.toByteArray()).also { flush() }

    private fun request(url: String, deadline: Long = 10_000, most: Long = 100, sink: ((ByteArray, Int) -> Unit)? = null, body: ByteArray? = null) =
        HttpRequest(url, body, mapOf("Accept" to "text/plain"), deadlineMillis = deadline, maxResponse = most, sink = sink)

    @Test
    fun postsTheBodyAndReadsTheAnswer() {
        val received = serve({ it.say("HTTP/1.1 200 OK\r\nX-Limit: 7\r\nContent-Length: 5\r\n\r\nhello") }) { http, url ->
            val answer = http.send(request(url, body = "abc".toByteArray()))
            assertEquals(200, answer.status)
            assertEquals("7", answer.header("x-limit"))
            assertArrayEquals("hello".toByteArray(), answer.body)
        }
        assertTrue(received.single().startsWith("POST /a") && received.single().endsWith("abc"))
        assertTrue("no Origin, and nothing about the device", "Origin" !in received.single() && "User-Agent: Inkpad\r\n" in received.single())
    }

    @Test
    fun aRedirectIsTheAnswerAndIsNotFollowed() {
        val received = serve({ it.say("HTTP/1.1 302 Found\r\nLocation: /b\r\nContent-Length: 0\r\n\r\n") }) { http, url ->
            val answer = http.send(request(url))
            assertEquals(302, answer.status)
            assertEquals("/b", answer.header("location"))
        }
        assertEquals(1, received.size)
    }

    @Test
    fun aLongerAnswerIsAnError() {
        val chunks = mutableListOf<Int>()
        serve({ it.say("HTTP/1.1 200 OK\r\n\r\n" + "x".repeat(5000)) }) { http, url ->
            assertThrows(AnswerTooLong::class.java) { http.send(request(url)) }
            assertThrows(AnswerTooLong::class.java) { http.send(request(url, sink = { _, count -> chunks += count })) }
        }
        assertTrue(chunks.sum() <= 100)
    }

    @Test
    fun aServerThatDripsBytesIsStopped() {
        serve({ out ->
            out.say("HTTP/1.1 200 OK\r\n\r\n")
            repeat(100) {
                out.say("x")
                Thread.sleep(50)
            }
        }) { http, url ->
            val start = System.nanoTime()
            assertThrows(SocketTimeoutException::class.java) { http.send(request(url, deadline = 400)) }
            assertTrue((System.nanoTime() - start) / 1_000_000 < 3000)
        }
    }

    @Test
    fun aCancelledSinkStaysACancellation() {
        serve({ it.say("HTTP/1.1 200 OK\r\n\r\nxxx") }) { http, url ->
            assertThrows(CancellationException::class.java) { http.send(request(url, sink = { _, _ -> throw CancellationException("cancel") })) }
        }
    }

    @Test
    fun onlyHttps() {
        assertThrows(IOException::class.java) { UrlHttp().send(request("http://127.0.0.1:1/")) }
    }
}
