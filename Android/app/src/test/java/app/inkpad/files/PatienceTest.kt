package app.inkpad.files

import java.io.IOException
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PatienceTest {
    @Test fun workThatStandsStillIsLeftBehindAndEndsWhenItGoesOn() {
        val answer = CountDownLatch(1)
        val ended = CountDownLatch(1)
        val patience = Patience(100)
        assertThrows(StalledException::class.java) {
            runBlocking {
                patience.run(Dispatchers.IO) {
                    answer.await()
                    try {
                        it.step()
                    } finally {
                        ended.countDown()
                    }
                }
            }
        }
        assertTrue(patience.isOver)
        answer.countDown()
        ended.await()
        assertThrows(StalledException::class.java) { patience.step() }
    }

    @Test fun worksOfOneNameFollowEachOther() = runBlocking {
        val first = CountDownLatch(1)
        assertThrows(StalledException::class.java) { runBlocking { Patience(100).run(Dispatchers.IO, "a") { first.await() } } }
        // The one left behind still holds the name; others go on.
        assertThrows(StalledException::class.java) { runBlocking { Patience(100).run(Dispatchers.IO, "a") { } } }
        assertEquals("b", Patience(100).run(Dispatchers.IO, "b") { "b" })
        first.countDown()
        assertEquals("a", Patience(2000).run(Dispatchers.IO, "a") { "a" })
        assertThrows(IOException::class.java) { runBlocking { Patience().run(Dispatchers.IO, "a") { throw IOException("no") } } }
        assertEquals("a failure frees the name too", "a", Patience(2000).run(Dispatchers.IO, "a") { "a" })
    }

    @Test fun slowWorkThatGoesOnIsWaitedFor() = runBlocking {
        val result = Patience(400).run(Dispatchers.IO) { patience ->
            repeat(8) {
                Thread.sleep(100)
                patience.step()
            }
            "done"
        }
        assertEquals("done", result)
    }

    @Test fun aFailureIsHandedOn() {
        assertThrows(IOException::class.java) { runBlocking { Patience().run(Dispatchers.IO) { throw IOException("no") } } }
    }

    @Test fun namesFromOtherAppsFitTheFileSystem() {
        assertEquals("a_b.txt", safeName("a/b.txt"))
        assertEquals("text", safeName("..."))
        assertEquals("ab", safeName("a\u0000\nb"))
        val long = safeName("名".repeat(120) + ".txt")
        assertTrue(long.toByteArray().size <= 180 && long.startsWith("名名") && long.endsWith("名.txt"))
        assertEquals("a pair of surrogates stays one", 180 / 4, safeName("😀".repeat(80)).codePointCount(0, safeName("😀".repeat(80)).length))
    }
}
