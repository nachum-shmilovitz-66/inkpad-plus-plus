package app.inkpad.search

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WaitingTest {
    private val scope = CoroutineScope(Dispatchers.Default)

    @Test fun cancelLeavesWorkThatNeverEndsBehind() = runBlocking {
        val cancelled = Job()
        launch {
            delay(20)
            cancelled.cancel()
        }
        assertNull(waitUnless(cancelled, scope) { CompletableDeferred<Unit>().await() })
    }

    @Test fun workThatHasBegunGetsAMoment() = runBlocking {
        val cancelled = Job().apply { cancel() }
        assertEquals("done", waitUnless(cancelled, scope, grace = 5_000) { "done".also { delay(50) } }?.getOrThrow())
        assertTrue(waitUnless(Job(), scope) { throw IOException("no") }?.exceptionOrNull() is IOException)
    }

    @Test fun slowMatchesUseUpTheTimeAndOrdinaryOnesEarnIt() {
        var now = 0L
        fun seconds(value: Long) = value * 1_000_000_000
        val time = RegexTime { now }
        now = seconds(4)
        assertFalse(time.isOver(0, 0))
        now = seconds(20)
        assertTrue("0.5 s a match", time.isOver(1_000, 40))
        assertFalse("20 MB", time.isOver(20 shl 20, 1))
        now = seconds(50)
        assertFalse("a match in every second byte", time.isOver(1 shl 20, 1 shl 19))
    }
}
