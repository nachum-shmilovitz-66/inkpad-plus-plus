package app.inkpad.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.key
import androidx.compose.ui.platform.LocalConfiguration
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.inkpad.R
import app.inkpad.app.EditorWindow
import app.inkpad.app.StoredValues
import app.inkpad.app.WindowHost
import java.io.File
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity(), WindowHost {
    lateinit var editor: EditorWindow
        private set
    lateinit var app: InkpadApp
        private set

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

    private var onFolder: ((Uri) -> Unit)? = null

    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val picked = onFolder
        onFolder = null
        if (uri != null) picked?.invoke(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        editor = EditorWindow(this, lifecycleScope, File(filesDir, "state"), StoredValues(this))
        editor.host = this
        editor.savingAs = savedInstanceState?.getString(SAVING_AS)
        app = InkpadApp(editor)
        editor.onShortcut = app::onKey
        setContent {
            // First, so that a page or menu on top gets Back before the docked panels.
            key(LocalConfiguration.current) { BackHandler(enabled = app.takesBack) { app.onBack() } }
            app.Content()
        }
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

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(SAVING_AS, editor.savingAs)
    }

    override fun onStop() {
        editor.onLeave()
        super.onStop()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // The clock and battery above the bar turn light or dark with it.
        enableEdgeToEdge()
    }

    override fun onDestroy() {
        editor.release()
        super.onDestroy()
    }

    private fun openFrom(intent: Intent) {
        val uri: Uri = intent.data ?: return
        // Only what another app lends through its provider; a file: address could name Inkpad's own files.
        if (intent.action !in listOf(Intent.ACTION_VIEW, Intent.ACTION_EDIT) || uri.scheme != "content") return
        openAll(listOf(uri))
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
        onFolder = onPicked
        folderPicker.launch(null)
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
        const val SAVING_AS = "savingAs"
        const val KEEP_EVERY = 2_000L

        /** In rounds of [KEEP_EVERY]. */
        const val DISK_CHECK_EVERY = 3
    }
}
