package app.inkpad.files

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Another app's provider gave no sign of life for too long. */
class StalledException : IOException("no answer")

/**
 * How long work on another app's file may stand still. A provider can't be made to answer, so the work is
 * left behind, and [step] ends it if it ever goes on: it must not write into a file that was saved again.
 */
class Patience(private val limitMillis: Long = LIMIT) {
    private var last = System.nanoTime()

    @get:Synchronized
    var isOver = false
        private set

    /** Something was read or written. */
    @Synchronized
    fun step() {
        if (isOver) throw StalledException()
        last = System.nanoTime()
    }

    @Synchronized
    private fun endIfStalled(limit: Long = limitMillis): Boolean {
        if ((System.nanoTime() - last) / 1_000_000 >= limit) isOver = true
        return isOver
    }

    /**
     * Runs blocking [work] on [io], and stops waiting for it when it stands still. Works with the same [name] are never under
     * way together, in the whole app: one that was left behind keeps its name until its provider answers, because a save that
     * hangs while it opens the file would empty it after a later save, and looks at a silent provider would take thread after thread.
     */
    suspend fun <T> run(io: CoroutineDispatcher, name: String? = null, work: (Patience) -> T): T {
        while (name != null && !underWay.add(name)) {
            if (endIfStalled(minOf(limitMillis, TURN))) throw StalledException()
            delay(20)
        }
        step()
        // In no scope of the window's: a save that has begun is finished, also when the window closes.
        val result = CoroutineScope(io).async { runCatching { work(this@Patience) }.also { if (name != null) underWay -= name } }
        while (true) {
            withTimeoutOrNull(minOf(limitMillis, 500)) { result.await() }?.let { return it.getOrThrow() }
            if (endIfStalled() && !result.isCompleted) throw StalledException()
        }
    }

    companion object {
        const val LIMIT = 60_000L

        /** While the last files are reopened, which holds up everything else. */
        const val SHORT = 15_000L

        /** How long work waits for another one of its name. */
        private const val TURN = 5_000L
        private val underWay: MutableSet<String> = ConcurrentHashMap.newKeySet()
    }
}
