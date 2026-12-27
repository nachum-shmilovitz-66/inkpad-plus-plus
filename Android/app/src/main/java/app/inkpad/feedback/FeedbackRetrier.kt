package app.inkpad.feedback

import app.inkpad.app.KeyValueStore
import app.inkpad.app.long
import kotlin.random.Random

/**
 * Sends kept reports by themselves, one at a time, without loading the device: while nothing waits, nothing is scheduled. While
 * something waits: a try at app start, then at each report's next step; when the network is back after a try that found none, one
 * after a random 5 to 60 seconds, at most once in 10 minutes. Every function that tries or changes something answers how long to
 * wait for the next wake (which comes only while there is a network), or null when nothing may stay scheduled.
 * Not thread-safe: [FeedbackLater] holds one lock.
 */
class FeedbackRetrier(
    val outbox: FeedbackOutbox,
    private val service: FeedbackService,
    private val online: () -> Boolean,
    private val values: KeyValueStore,
    private val log: (String) -> Unit = AppLog::write,
    private val now: () -> Long = System::currentTimeMillis,
    private val random: (LongRange) -> Long = { it.random(Random) },
) {
    /** What to schedule, without a try. */
    fun next(): Long? {
        val waiting = outbox.waiting
        if (waiting.isEmpty()) {
            values[NETWORK_TRY] = null
            return null
        }
        val step = waiting.minOf { it.nextTry } - now()
        // The job waits for a network by itself, so while there is none it may be due at once.
        val back = if (!online() && waiting.any { it.offline }) quietLeft() else step
        return minOf(step, back).coerceIn(0, LONGEST) // the phone's clock may have been changed
    }

    /** The app was opened: every waiting report is tried, but not the ones the service asked to hold back. */
    fun atStart(hurry: () -> Boolean = { false }): Long? {
        outbox.tidy()
        val last = values.long(START_TRY, 0)
        // Opening the app often must not use up a report's ten tries.
        if (outbox.waiting.isEmpty() || now() - last in 0 until START_QUIET || !online()) return next()
        values[START_TRY] = now().toString()
        run(outbox.waiting.filter { !it.asked || it.nextTry <= now() }, hurry)
        return next()
    }

    /**
     * The system woke the job. When that is because the network is back after a try that found none: how long to wait before
     * [atWake], since not every phone should try in the same second. Null otherwise.
     */
    fun networkBack(): Long? {
        if (!online() || quietLeft() > 0 || outbox.waiting.none { it.offline }) return null
        values[NETWORK_TRY] = now().toString()
        return random(NETWORK_WAIT)
    }

    /** Tries the reports whose step is due; with the network [back], also the ones that only lacked it. */
    fun atWake(back: Boolean, hurry: () -> Boolean = { false }): Long? {
        val items = outbox.waiting.filter { it.nextTry <= now() || (back && !it.asked) }
        if (online() && items.isNotEmpty()) run(items, hurry)
        return next()
    }

    /** The user asked for this one now, whatever stopped it before; null when it is gone. */
    fun sendNow(id: String): FeedbackAnswer? = attempt(id)

    private fun run(items: List<KeptReport>, hurry: () -> Boolean) {
        var sent = 0
        var failed = 0
        for (item in items) {
            if (hurry()) break // the user's own Send waits
            val answer = attempt(item.id) ?: continue
            if (answer == FeedbackAnswer.Sent) sent++ else failed++
            if (answer is FeedbackAnswer.Later && answer.offline) break // no connection: the rest wait too
        }
        log("Feedback tried later: $sent sent, $failed not (${outbox.items().size} kept)")
    }

    private fun attempt(id: String): FeedbackAnswer? {
        val answer = service.send(outbox.request(id) ?: return null)
        outbox.record(answer, id)
        return answer
    }

    private fun quietLeft(): Long {
        val since = now() - values.long(NETWORK_TRY, 0)
        return if (since in 0 until NETWORK_QUIET) NETWORK_QUIET - since else 0
    }

    companion object {
        const val NETWORK_QUIET = 10 * 60_000L
        const val START_QUIET = 5 * 60_000L
        val NETWORK_WAIT = 5_000L..60_000L
        private const val LONGEST = 8 * 3600_000L
        private const val NETWORK_TRY = "FeedbackNetworkTry"
        private const val START_TRY = "FeedbackStartTry"
    }
}
