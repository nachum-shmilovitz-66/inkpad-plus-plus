package app.inkpad.search

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Runs [work] in [scope] and waits for its result; once [cancelled] ends, only [grace] milliseconds more. Null when it was
 * left behind: another app that doesn't answer must not hold up Cancel.
 */
internal suspend fun <T> waitUnless(cancelled: Job, scope: CoroutineScope, grace: Long = 1, work: suspend () -> T): Result<T>? {
    val waiting = scope.async { runCatching { work() } }
    try {
        select {
            waiting.onJoin {}
            cancelled.onJoin {}
        }
        return withTimeoutOrNull(grace) { waiting.await() }
    } finally {
        waiting.cancel()
    }
}
