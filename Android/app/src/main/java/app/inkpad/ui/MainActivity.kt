package app.inkpad.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalConfiguration
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.inkpad.R
import app.inkpad.app.EditorWindow
import app.inkpad.app.StoredValues
import app.inkpad.app.WindowHost
import app.inkpad.generated.Sci
import java.io.File
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity(), WindowHost {
    lateinit var app: InkpadApp
        private set
    val editor: EditorWindow get() = app.window

    /** Files are opened after the last ones came back, in their order. */
    private lateinit var restoring: Job

    // Any type: the picker would grey out source files, whose types Android does not know.
    private val opener = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments(), ::openAll)

    // No type of text: the picker would add ".txt" to "main.kt".
    private val creator = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        lifecycleScope.launch {
            restoring.join()
            editor.onPlaceChosen(uri)
        }
    }

    /** Who asked for a folder or file; forgotten when Android ended the app in the meantime. */
    private var onPicked: ((Uri) -> Unit)? = null
    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree(), ::picked)
    private val filePicker = registerForActivityResult(ActivityResultContracts.OpenDocument(), ::picked)

    private fun picked(uri: Uri?) {
        val picked = onPicked
        onPicked = null
        if (uri != null) picked?.invoke(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        app = InkpadApp(this, lifecycleScope, File(filesDir, "state"), StoredValues(this), this)
        editor.savingAs = savedInstanceState?.getString(SAVING_AS)
        editor.onShortcut = app::onKey
        setContent {
            // First, so that a page or menu on top gets Back before the docked panels.
            // Asked again when the width changes: the panels at the side of a wide window don't take Back.
            LocalConfiguration.current.let { BackHandler(enabled = app.takesBack) { app.onBack() } }
            val isDark = app.isDark()
            // The clock and battery above the bar, which turn light or dark with it.
            LaunchedEffect(isDark) {
                val style = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { isDark }
                enableEdgeToEdge(style, style)
            }
            app.Content()
        }
        // A window made again for the same run of the app is no new start.
        if (savedInstanceState == null || !wasOpened) app.help.opened()
        wasOpened = true
        restoring = lifecycleScope.launch { editor.restoreLastRun() }
        // After a restart by the system the intent is an old one: its file is one of the last run's.
        if (savedInstanceState == null) openFrom(intent)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    editor.checkDisk()
                    repeat(DISK_CHECK_EVERY) {
                        delay(KEEP_EVERY)
                        editor.keepUnsaved(ifDue = true)
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openFrom(intent)
    }

    override fun onResume() {
        super.onResume()
        app.help.resumed()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(SAVING_AS, editor.savingAs)
    }

    override fun onStop() {
        editor.onLeave()
        super.onStop()
    }

    override fun onDestroy() {
        editor.release()
        super.onDestroy()
    }

    /** Opens what another app sent: files it lends, or a piece of text. */
    private fun openFrom(intent: Intent) {
        // Started again from the list of recent apps, Android hands out the old intent: that was opened long ago.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val files = when (intent.action) {
            Intent.ACTION_VIEW, Intent.ACTION_EDIT -> listOfNotNull(intent.data)
            Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> return
        }
        // Only what the other app lends through its provider: a file: address or Inkpad's own provider would name Inkpad's own files.
        val lent = files.filter { it.scheme == "content" && it.authority.orEmpty().substringAfterLast('@').let { !it.startsWith("$packageName.") } }
            .distinct().take(MOST_FILES)
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        when {
            lent.isNotEmpty() -> openAll(lent)
            intent.action == Intent.ACTION_SEND && !text.isNullOrEmpty() -> lifecycleScope.launch {
                restoring.join()
                editor.newDocument().view.send(Sci.SCI_REPLACESEL, 0L, text)
            }
        }
    }

    private fun openAll(uris: List<Uri>) {
        lifecycleScope.launch {
            restoring.join()
            uris.forEach { editor.openFile(it) }
        }
    }

    // region What the window asks for

    override fun pickFiles() = launch { opener.launch(arrayOf("*/*")) }

    override fun pickPlace(name: String) = launch { creator.launch(name) }

    override fun pickFolder(onPicked: (Uri) -> Unit) = launch {
        this.onPicked = onPicked
        folderPicker.launch(null)
    }

    override fun pickFile(onPicked: (Uri) -> Unit) = launch {
        this.onPicked = onPicked
        filePicker.launch(arrayOf("*/*"))
    }

    override fun share(file: File) = launch {
        val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, uri)
        send.clipData = ClipData.newRawUri(null, uri)
        startActivity(Intent.createChooser(send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
    }

    private fun launch(start: () -> Unit) {
        try {
            start()
        } catch (_: ActivityNotFoundException) {
            editor.onPlaceChosen(null)
            editor.showMessage(getString(R.string.app_name), getString(R.string.error_no_picker))
        }
    }

    // endregion

    /** The app's shortcuts when the editor hasn't the focus; the focused view gets its keys first. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean = app.onKey(event) || super.onKeyDown(keyCode, event)

    override fun onKeyShortcut(keyCode: Int, event: KeyEvent): Boolean = app.onKey(event) || super.onKeyShortcut(keyCode, event)

    private companion object {
        var wasOpened = false

        /** Shared to the app in one go. */
        const val MOST_FILES = 50
        const val SAVING_AS = "savingAs"
        const val KEEP_EVERY = 2_000L

        /** In rounds of [KEEP_EVERY]. */
        const val DISK_CHECK_EVERY = 3
    }
}
