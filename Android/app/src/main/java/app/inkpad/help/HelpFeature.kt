package app.inkpad.help

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import app.inkpad.R
import app.inkpad.app.Feature
import app.inkpad.app.Workbench
import app.inkpad.commands.CommandEntry
import app.inkpad.commands.CommandRegistry
import app.inkpad.commands.MenuDivider
import app.inkpad.commands.MenuEntry
import app.inkpad.commands.commandId
import app.inkpad.feedback.FeedbackMail
import app.inkpad.feedback.FeedbackModel
import app.inkpad.feedback.FeedbackPage
import app.inkpad.feedback.LogPage
import app.inkpad.feedback.WindowPicture
import app.inkpad.feedback.takePicture
import app.inkpad.update.UpdateNotice
import app.inkpad.update.UpdatesPage
import java.io.IOException

/** The full-screen pages of Help. */
enum class HelpPage { FEEDBACK, LOG, HELP, ABOUT, LICENCES, UPDATES }

/**
 * Help: Send Feedback, the help topics, About, updates, and what changed after an update.
 * The window calls [opened] once per start and [resumed] each time it is in front again, and shows [FirstScreenCards] above the editor.
 */
class HelpFeature(
    private val bench: Workbench,
    private val services: HelpServices = HelpServices.of(bench.context),
    /** Opens Settings, whose first card is Updates while a newer version is known; without one, a page with only that card opens. */
    private val openSettings: (() -> Unit)? = null,
    /** Hands over the window's picture for a report, or null when there is none. */
    private val picture: ((WindowPicture?) -> Unit) -> Unit = { done -> takePicture(bench.context.activity()?.window, done) },
) : Feature {
    val updates get() = services.updates
    val version: String get() = services.version

    /** A newer version is known: the green dot on the gear ([GearIcon]), and "Settings, update available" for screen readers. */
    val updateKnown: Boolean get() = updates.memory.known != null

    /** The last one is on the screen; Back returns to the one before. */
    private val pages = mutableStateListOf<HelpPage>()
    val page: HelpPage? get() = pages.lastOrNull()

    val feedback = FeedbackModel(
        services.later, services.values, bench.scope, bench.io, openTabs = { bench.openDocuments.size }, onSent = { close(HelpPage.FEEDBACK) },
    )

    private var plan by mutableStateOf<ChangesPlan?>(null)

    /** What the card on the first screen says after an update; null when it is not shown. */
    val changes: ChangesPlan? get() = plan

    override fun register(commands: CommandRegistry) {
        val help = R.string.help_menu
        commands.register("sendFeedback:", R.string.help_feedback_command, help, run = ::showFeedback)
        commands.register("showHelp:", R.string.help_command, help, run = { show(HelpPage.HELP) })
        commands.register("checkForUpdates:", R.string.help_updates_command, help, run = ::checkForUpdates)
        commands.register("orderFrontStandardAboutPanel:", R.string.help_about_command, help, run = { show(HelpPage.ABOUT) })
    }

    fun menu(): List<MenuEntry> = listOf(
        CommandEntry(commandId("sendFeedback:")), CommandEntry(commandId("showHelp:")), MenuDivider,
        CommandEntry(commandId("checkForUpdates:")), CommandEntry(commandId("orderFrontStandardAboutPanel:")),
    )

    // region The window's life

    /** The app was started: not after a turned phone, and not on a return to it. */
    fun opened() {
        services.updates.opened()
        services.later.start()
        planChanges()
    }

    fun resumed() = services.updates.resumed()

    private fun planChanges() {
        val info = bench.context.packageManager.getPackageInfo(bench.context.packageName, 0)
        val updated = info.lastUpdateTime > info.firstInstallTime
        val decided = Changes.decide(services.values[LAST_VERSION], updated, version, Changes.parse(asset("help/changes-en.json")))
        if (decided.rememberNow) rememberVersion()
        plan = decided.takeIf { it.changes.isNotEmpty() }
    }

    /** The card is on the screen. */
    internal fun rememberVersion() {
        services.values[LAST_VERSION] = version
    }

    fun closeChanges() {
        plan = null
    }

    // endregion

    // region Pages

    fun show(page: HelpPage) {
        if (pages.lastOrNull() != page) pages += page
    }

    /** Back, or a page's own arrow. */
    fun closePage() {
        if (pages.isNotEmpty() && pages.removeAt(pages.lastIndex) == HelpPage.FEEDBACK) feedback.closed()
    }

    private fun close(page: HelpPage) {
        if (this.page == page) closePage()
    }

    /** The window's picture is taken before the page covers it. */
    fun showFeedback() {
        if (HelpPage.FEEDBACK in pages) return
        if (pages.isNotEmpty()) { // over another page of Help there is nothing of the editor to see
            feedback.opened(null)
            show(HelpPage.FEEDBACK)
        } else {
            picture { taken ->
                feedback.opened(taken)
                show(HelpPage.FEEDBACK)
            }
        }
    }

    fun checkForUpdates() {
        showUpdates()
        if (!updateKnown) updates.look(byHand = true)
    }

    /** The card's Update button: the download goes on in the Updates card. */
    internal fun update() {
        showUpdates()
        updates.start()
    }

    private fun showUpdates() {
        if (openSettings != null && updateKnown) openSettings() else show(HelpPage.UPDATES)
    }

    override fun onBack(): Boolean = pages.isNotEmpty().also { if (it) closePage() }

    @Composable
    override fun Overlays() {
        when (page) {
            HelpPage.FEEDBACK -> FeedbackPage(feedback, ::closePage, showLog = { show(HelpPage.LOG) }, mail = ::mail)
            HelpPage.LOG -> LogPage(services.logDirectory, bench.io, ::closePage)
            HelpPage.HELP -> HelpTopicsPage(remember { HelpTopics.parse(asset("help/en.json")) }, ::closePage, ::showFeedback)
            HelpPage.ABOUT -> AboutPage(this, ::closePage)
            HelpPage.LICENCES -> LicencesPage(remember { asset("legal/NOTICE") }, remember { asset("legal/LICENSE") }, ::closePage)
            HelpPage.UPDATES -> UpdatesPage(updates, ::closePage)
            null -> Unit
        }
    }

    // endregion

    /** The Updates card for Settings: the first card while [updateKnown], otherwise at its usual place. */
    @Composable
    fun UpdatesCard() = app.inkpad.update.UpdatesCard(updates)

    /** On top of the first screen: what changed after an update, else the news of a newer version; usually nothing. */
    @Composable
    fun FirstScreenCards() {
        if (changes != null) ChangesCard() else UpdateNotice(updates, onUpdate = ::update)
    }

    @Composable
    fun ChangesCard() = ChangesCard(this)

    private fun mail(mail: FeedbackMail) {
        if (services.phone.mail(mail)) return
        bench.showMessage(bench.context.getString(R.string.help_mail_title), bench.context.getString(R.string.help_mail_no_app))
    }

    internal fun openLink(url: String) {
        if (!services.phone.openPage(url)) bench.showStatus(bench.context.getString(R.string.help_no_browser))
    }

    /** Empty when it is missing, which only a broken package can cause. */
    private fun asset(name: String): String = try {
        bench.context.assets.open(name).bufferedReader().use { it.readText() }
    } catch (_: IOException) {
        ""
    }

    companion object {
        private const val LAST_VERSION = "LastVersion"
    }
}

internal tailrec fun Context.activity(): Activity? = this as? Activity ?: (this as? ContextWrapper)?.baseContext?.activity()
