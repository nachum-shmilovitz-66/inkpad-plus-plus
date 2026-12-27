package app.inkpad.help

import android.content.Context
import android.content.res.Configuration
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.unit.Density
import app.inkpad.BuildConfig
import app.inkpad.TestWorkbench
import app.inkpad.app.MemoryValues
import app.inkpad.commands.commandId
import app.inkpad.feedback.FeedbackMail
import app.inkpad.feedback.WindowPicture
import app.inkpad.onMain
import app.inkpad.ui.InkpadTheme
import app.inkpad.update.PackageFacts
import app.inkpad.update.Updates
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** A phone that records what was opened, and opens nothing. */
class RecordingPhone(context: Context) : Phone {
    var allowed = true
    val pages = mutableListOf<String>()
    val mails = mutableListOf<FeedbackMail>()
    var installs = 0
    private val own = AndroidPhone(context).installed()
    override fun installed() = own

    /** The next version, signed by the same maker. */
    override fun archive(file: File): PackageFacts = own.copy(versionName = NEXT, versionCode = own.versionCode + 1)
    override fun canInstall() = allowed
    override fun openInstallPermission() = true
    override fun install(apk: File) = true.also { installs++ }
    override fun openPage(url: String) = true.also { pages += url }
    override fun mail(mail: FeedbackMail) = true.also { mails += mail }

    companion object {
        const val NEXT = "99.0.1"
    }
}

/** Help in a window of its own, over a scripted server: nothing here reaches a network. */
class HelpHost(
    rule: ComposeContentTestRule, dark: Boolean = false, fontScale: Float = 1f, picture: WindowPicture? = null,
    version: String = BuildConfig.VERSION_NAME,
) {
    val bench = onMain { TestWorkbench() }
    val phone = RecordingPhone(bench.context)
    /** This version was opened before: what changed in it is not shown again, whichever version the test build has. */
    val values = MemoryValues().also { it["LastVersion"] = version }
    var server: (HttpRequest) -> HttpResponse = { throw IOException("nothing answers") }
    val requests = mutableListOf<HttpRequest>()
    val plans = mutableListOf<Long?>()
    val services = onMain {
        HelpServices(
            bench.context, version, values, { request -> requests.add(request).let { server(request) } }, phone, { plans += it }, online = { true },
            outboxFolder = File(bench.folder, "outbox"), looksByItself = true, scope = CoroutineScope(SupervisorJob() + Dispatchers.Main),
        )
    }
    val help = onMain { HelpFeature(bench, services, picture = { it(picture) }).also { it.register(bench.commands) } }

    init {
        rule.setContent {
            val night = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
            val look = Configuration(LocalConfiguration.current).apply { uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night }
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale), LocalConfiguration provides look) {
                InkpadTheme(dark) {
                    Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                        Column { help.FirstScreenCards() }
                        help.Overlays()
                    }
                }
            }
        }
    }

    /** GitHub's answers for a release of [version] with the [files] of latest.json. */
    fun release(version: String, files: String, apk: ByteArray = ByteArray(0)) {
        val about = "${Updates.PAGE}/download/v$version/latest.json"
        val storage = "https://release-assets.githubusercontent.com/"
        server = { request ->
            when (request.url) {
                Updates.LATEST -> HttpResponse(302, mapOf("Location" to about))
                about -> HttpResponse(302, mapOf("Location" to storage + "about"))
                storage + "about" -> HttpResponse(200, body = """{"version": "$version", "notes": ["Faster"], "files": [$files]}""".toByteArray())
                Updates.address(version) -> HttpResponse(302, mapOf("Location" to storage + "apk"))
                storage + "apk" -> HttpResponse(200).also { request.sink!!(apk, apk.size) }
                else -> error("not expected: ${request.url}")
            }
        }
    }

    fun run(command: String) = onMain { bench.commands.perform(commandId(command)) }

    fun close() = onMain { bench.close() }
}
