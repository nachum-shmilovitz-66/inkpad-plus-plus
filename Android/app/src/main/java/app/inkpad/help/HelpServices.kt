package app.inkpad.help

import android.content.Context
import app.inkpad.BuildConfig
import app.inkpad.app.KeyValueStore
import app.inkpad.app.StoredValues
import app.inkpad.feedback.AppLog
import app.inkpad.feedback.Feedback
import app.inkpad.feedback.FeedbackDesk
import app.inkpad.feedback.FeedbackLater
import app.inkpad.feedback.FeedbackOutbox
import app.inkpad.feedback.FeedbackRetrier
import app.inkpad.feedback.FeedbackService
import app.inkpad.feedback.FeedbackSource
import app.inkpad.feedback.JobPlanner
import app.inkpad.feedback.WakePlanner
import app.inkpad.feedback.system
import app.inkpad.update.UpdateCenter
import app.inkpad.update.Updater
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** What Help needs for longer than one window: the update, and the reports that wait. One per process ([of]); tests make their own. */
class HelpServices(
    context: Context,
    /** The running version. */
    val version: String = BuildConfig.VERSION_NAME,
    val values: KeyValueStore = StoredValues(context),
    http: Http = UrlHttp(),
    val phone: Phone = AndroidPhone(context),
    planner: WakePlanner = JobPlanner(context),
    online: () -> Boolean = { JobPlanner.isOnline(context) },
    outboxFolder: File = File(context.noBackupFilesDir, "feedback-outbox"),
    io: CoroutineDispatcher = Dispatchers.IO,
    looksByItself: Boolean = !BuildConfig.DEBUG,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) {
    val logDirectory: File = AppLog.directory(context)
    val later: FeedbackLater
    val updates = UpdateCenter(
        version, values, Updater(http, AndroidPhone.updatesFolder(context), phone::installed, phone::archive), phone, scope, io, looksByItself,
    )

    init {
        val service = FeedbackService(http)
        val outbox = FeedbackOutbox(outboxFolder)
        val source = FeedbackSource(version, Feedback.system(), AndroidPhone.machine(context))
        val desk = FeedbackDesk(service, outbox, AndroidPhone.feedbackFolder(context), logDirectory, source)
        later = FeedbackLater(desk, outbox, FeedbackRetrier(outbox, service, online, values), planner)
    }

    companion object {
        @Volatile
        private var instance: HelpServices? = null

        /** Starts the app log too: whatever runs first, the window or the background job. */
        fun of(context: Context): HelpServices = instance ?: synchronized(this) {
            instance ?: context.applicationContext.let { app ->
                AppLog.start(app)
                HelpServices(app).also { instance = it }
            }
        }
    }
}
