package app.inkpad.feedback

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import app.inkpad.help.HelpServices
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/** Wakes the app after so many milliseconds, once there is a network; null: nothing stays scheduled. */
fun interface WakePlanner {
    fun plan(delay: Long?)
}

/**
 * Sending, for the page and for the background job: one report goes at a time, and at most one wake is planned, none while no
 * report waits. Nothing here may run on the main thread but [start].
 */
class FeedbackLater(
    private val desk: FeedbackDesk,
    private val outbox: FeedbackOutbox,
    private val retrier: FeedbackRetrier,
    private val planner: WakePlanner,
    private val log: (String) -> Unit = AppLog::write,
) {
    /** After the kept reports changed, on any thread: the page's list follows. */
    @Volatile
    var onChange: () -> Unit = {}
    private val lock = ReentrantLock()

    /** The app was opened: old zips go, and what waits is sent. */
    fun start() {
        thread(name = "feedback-later") {
            lock.withLock {   // never while a report is written
                desk.tidy()
                planner.plan(retrier.atStart(lock::hasQueuedThreads))
            }
            onChange()
        }
    }

    fun deliver(draft: FeedbackDraft, uploading: (Long) -> Unit): FeedbackOutcome {
        val parts = listOf(
            "logs: ${yesNo(draft.includeLogs)}", "screenshot: ${yesNo(draft.screenshot != null)}", "attachments: ${draft.attachments.size}",
            "contact: ${yesNo(Feedback.rememberedContact(draft.contact) != null)}", "impact: ${draft.impact?.sent ?: "none"}",
        )
        log("Feedback: sending (${parts.joinToString()})")
        val outcome = lock.withLock {
            desk.deliver(draft, uploading = uploading).also { if (it is FeedbackOutcome.Kept) planner.plan(retrier.next()) }
        }
        log(
            when (outcome) {
                FeedbackOutcome.Sent -> "Feedback sent"
                is FeedbackOutcome.Kept -> "Feedback kept for later (${outbox.items().size} kept)"
                else -> "Feedback not sent (${outcome.javaClass.simpleName})"
            },
        )
        return outcome
    }

    fun kept(): List<KeptReport> = outbox.items()

    /** Reports that got too old have been shown, so they are deleted. */
    fun forgetExpired() = outbox.forgetExpired()

    fun sendNow(id: String) {
        val answer = lock.withLock { retrier.sendNow(id).also { planner.plan(retrier.next()) } }
        log("Feedback tried by hand: ${if (answer == FeedbackAnswer.Sent) "sent" else "not sent"}")
        onChange()
    }

    fun delete(id: String) {
        outbox.remove(id) // at once, also while it is being tried
        onChange()
        log("Feedback deleted by hand")
        lock.withLock { planner.plan(retrier.next()) }
    }

    fun mailOf(id: String): FeedbackMail? = desk.mailOf(id)

    /** The job's turn. [finished] comes before the next one is planned: planning stops a job that still runs. */
    @Throws(InterruptedException::class)
    fun wake(pause: (Long) -> Unit = Thread::sleep, finished: () -> Unit) {
        // Not while holding the lock: the user may press Send meanwhile.
        val wait = lock.withLock { retrier.networkBack() }
        if (wait != null) pause(wait)
        lock.withLock {
            val next = retrier.atWake(back = wait != null, lock::hasQueuedThreads)
            finished()
            planner.plan(next)
        }
        onChange()
    }

    private fun yesNo(value: Boolean) = if (value) "yes" else "no"
}

/** The wake as a job of the system. After a restart of the phone it is gone until the app is opened. */
class JobPlanner(private val context: Context) : WakePlanner {
    override fun plan(delay: Long?) {
        val jobs = context.getSystemService(JobScheduler::class.java)
        if (delay == null) {
            jobs.cancel(JOB)
            return
        }
        jobs.schedule(
            JobInfo.Builder(JOB, ComponentName(context, FeedbackJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setMinimumLatency(delay).build(),
        )
    }

    companion object {
        const val JOB = 7301

        fun isOnline(context: Context): Boolean {
            val network = context.getSystemService(ConnectivityManager::class.java)
            return network.getNetworkCapabilities(network.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        }
    }
}

/** Started by the system when it is time and there is a network. */
class FeedbackJob : JobService() {
    private var working: Thread? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val later = HelpServices.of(this).later
        working = thread(name = "feedback-job") {
            try {
                later.wake { jobFinished(params, false) }
            } catch (_: InterruptedException) {
                // Stopped while it waited: the network is gone again, or the open app took over.
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        working?.interrupt()
        return true
    }
}
