package app.inkpad.update

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.inkpad.app.KeyValueStore
import app.inkpad.app.bool
import app.inkpad.feedback.AppLog
import app.inkpad.help.Phone
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** What is going on right now. [Idle] shows what is known. */
sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class CheckFailed(val failure: CheckFailure, val until: Long = 0) : UpdateState

    /** Android's "install unknown apps" switch is off for this app. */
    data object NeedsPermission : UpdateState
    data class Downloading(val version: String, val percent: Int) : UpdateState

    /** Downloaded and checked. [blocked]: Android's installer couldn't be opened. */
    data class Ready(val version: String, val apk: File, val blocked: Boolean = false) : UpdateState
    data class DownloadFailed(val reason: DownloadFailure, val until: Long = 0) : UpdateState
}

enum class DownloadFailure {
    CONNECTION,

    /** GitHub asks to wait. */
    LIMITED,

    /** The device has no room for the file. */
    NO_ROOM,

    /** The file isn't the announced one, or not from the maker of the installed app. It was deleted. */
    REJECTED,
}

/**
 * The update's one state, for the gear, the first screen and Settings, so that a download goes on when the page changes.
 * Main thread only.
 */
class UpdateCenter(
    /** The running version. */
    val version: String,
    private val values: KeyValueStore,
    private val updater: Updater,
    private val phone: Phone,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    /** False in a debug build: it looks only when asked to. */
    private val looksByItself: Boolean,
    private val now: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = AppLog::write,
) {
    var memory by mutableStateOf(read().started(version))
        private set
    var state by mutableStateOf<UpdateState>(UpdateState.Idle)
        private set
    var lookOnOpen by mutableStateOf(values.bool(LOOK_KEY, true))
        private set

    private var latest: Release? = null
    private var lastTry = -Updates.HOUR
    private var job: Job? = null

    /** Whether the installer already opened by itself for this download. */
    private var offered = false

    /** Tells a cancelled download's late progress from the current one's. */
    private var download = 0

    /** A real start of the app, not a turned phone or a return to it. */
    fun opened() {
        // Not while one is waited for: the person may just have come back from allowing installs, and the download then starts.
        if (!isBusy && memory.waitingSince == 0L) scope.launch { withContext(io) { updater.clear() } }
        if (looksByItself && lookOnOpen) look(byHand = false)
    }

    /** The app is in front again. Goes on after Android's install switch, also if Android ended the app meanwhile; else looks once a day. */
    fun resumed() {
        val time = now()
        when {
            memory.waitingSince != 0L && time - memory.waitingSince !in 0..LONGEST_WAIT -> save(memory.copy(waitingSince = 0))
            memory.waitingSince != 0L -> if (phone.canInstall()) return start()
        }
        if (looksByItself && lookOnOpen && Updates.dailyDue(time, memory.lastChecked, lastTry)) look(byHand = false)
    }

    /** Asks GitHub. An automatic look leaves a known update on the screen, whatever the answer. */
    fun look(byHand: Boolean) {
        if (isBusy) return
        val time = now()
        if (Updates.limitHolds(memory.limitedUntil, time)) {
            if (byHand) state = UpdateState.CheckFailed(CheckFailure.LIMITED, memory.limitedUntil)
            return
        }
        lastTry = time
        val shown = byHand || (memory.known == null && state == UpdateState.Idle)
        if (shown) state = UpdateState.Checking
        scope.launch {
            val result = ask()
            if (!shown) return@launch
            state = if (result is CheckResult.Failed) UpdateState.CheckFailed(result.failure, result.until) else UpdateState.Idle
        }
    }

    /** Downloads the known version and checks it. Asks for Android's permission to install first. */
    fun start() {
        val known = memory.known
        if (known == null || isBusy) return
        if (!phone.canInstall()) {
            state = UpdateState.NeedsPermission
            return
        }
        if (memory.waitingSince != 0L) save(memory.copy(waitingSince = 0))
        offered = false
        val own = ++download
        state = UpdateState.Downloading(known, 0)
        job = scope.launch {
            // After a restart only the version is known, not its file.
            val release = latest ?: when (val result = ask()) {
                is CheckResult.Found -> result.release
                is CheckResult.Failed -> {
                    if (own == download) state = UpdateState.CheckFailed(result.failure, result.until)
                    return@launch
                }
            }
            if (own != download) return@launch
            // The release was taken back meanwhile.
            val next = if (memory.known == null) UpdateState.Idle else fetch(release, own)
            if (own == download) state = next
        }
    }

    private suspend fun fetch(release: Release, own: Int): UpdateState = try {
        val apk = withContext(io) {
            var shown = 0
            updater.download(release) { part ->
                ensureActive() // Cancel
                val percent = (part * 100).toInt()
                if (percent != shown) {
                    shown = percent
                    scope.launch {
                        if (own == download && state is UpdateState.Downloading) state = UpdateState.Downloading(release.version, percent)
                    }
                }
            }
        }
        log("Updates: ${release.version} is ready")
        UpdateState.Ready(release.version, apk)
    } catch (e: IOException) {
        log("Updates: download failed (${e.javaClass.simpleName} ${(e as? ApkRejected)?.problem ?: ""})")
        latest = null // the next try asks again
        when (e) {
            is ApkRejected -> UpdateState.DownloadFailed(DownloadFailure.REJECTED)
            is LimitReached -> {
                save(memory.copy(limitedUntil = e.until))
                UpdateState.DownloadFailed(DownloadFailure.LIMITED, e.until)
            }
            is NoRoom -> UpdateState.DownloadFailed(DownloadFailure.NO_ROOM)
            else -> UpdateState.DownloadFailed(DownloadFailure.CONNECTION)
        }
    }

    fun cancel() {
        if (state !is UpdateState.Downloading) return
        download++
        job?.cancel()
        state = UpdateState.Idle
    }

    /** Opens Android's switch; [resumed] goes on. The wait is stored, because Android may end the app when the switch changes. */
    fun askPermission() {
        if (phone.canInstall()) return start()
        save(memory.copy(waitingSince = now()))
        phone.openInstallPermission()
    }

    fun install() {
        val ready = state as? UpdateState.Ready ?: return
        offered = true
        if (ready.apk.exists()) {
            state = ready.copy(blocked = !phone.install(ready.apk))
        } else { // Android may empty the cache
            state = UpdateState.Idle
            start()
        }
    }

    /** The installer opens by itself once per download, when the card is on the screen. */
    fun offer() {
        if (!offered) install()
    }

    fun openPage() = phone.openPage(Updates.PAGE)

    fun later() = save(memory.copy(later = memory.known))

    fun setLooksOnOpen(value: Boolean) {
        lookOnOpen = value
        values[LOOK_KEY] = value.toString()
    }

    private suspend fun ask(): CheckResult {
        val result = withContext(io) { updater.check() }
        if (result is CheckResult.Found) latest = result.release
        save(memory.after(result, version, now()))
        log(
            "Updates: " + when (result) {
                is CheckResult.Found -> "newest is ${result.release.version}"
                is CheckResult.Failed -> "check failed (${result.failure} ${result.detail})"
            },
        )
        return result
    }

    private val isBusy: Boolean
        get() = when (state) {
            UpdateState.Checking, is UpdateState.Downloading, is UpdateState.Ready -> true
            else -> false
        }

    private fun read(): UpdateMemory = try {
        values[MEMORY_KEY]?.let { Json.decodeFromString<UpdateMemory>(it) }
    } catch (_: SerializationException) {
        null
    } ?: UpdateMemory()

    private fun save(changed: UpdateMemory) {
        memory = changed
        values[MEMORY_KEY] = Json.encodeToString(changed)
    }

    companion object {
        /** The Mac's name for the setting. */
        const val LOOK_KEY = "checkForUpdatesAutomatically"
        private const val MEMORY_KEY = "UpdateMemory"
        private const val LONGEST_WAIT = 10 * 60_000L
    }
}
