package app.inkpad.ui

import android.content.ActivityNotFoundException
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import app.inkpad.R
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity(), EditorActions {
    lateinit var editor: EditorController
        private set

    /** What waits for the answer to "Save changes?", and for the save itself. */
    private var pending: (() -> Unit)? by mutableStateOf(null)
    private var asksToSave by mutableStateOf(false)

    // Any type: the picker would grey out source files, whose types Android does not know.
    private val opener = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) lifecycleScope.launch { editor.open(uri) }
    }

    // No type of text: the picker would add ".txt" to "main.kt".
    private val creator = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri == null) pending = null else lifecycleScope.launch { finishSaving(editor.saveAs(uri)) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        editor = EditorController(this)
        setContent {
            InkpadTheme {
                BackHandler(enabled = editor.isModified) { if (!hideKeyboard()) ifSaved(::finish) }
                EditorScreen(editor, this)
                if (asksToSave) {
                    UnsavedDialog(
                        editor.name,
                        onSave = {
                            asksToSave = false
                            save()
                        },
                        onDiscard = {
                            asksToSave = false
                            proceed()
                        },
                        onCancel = {
                            asksToSave = false
                            pending = null
                        },
                    )
                }
            }
        }
        // After a restart by the system the intent is an old one: the document was already opened.
        if (savedInstanceState == null) openFrom(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openFrom(intent)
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
        ifSaved { lifecycleScope.launch { editor.open(uri) } }
    }

    // region Commands

    override fun new() = ifSaved(editor::newDocument)

    override fun open() = ifSaved { pick { opener.launch(arrayOf("*/*")) } }

    override fun save() {
        if (editor.uri == null) saveAs() else lifecycleScope.launch { finishSaving(editor.save()) }
    }

    override fun saveAs() = pick { creator.launch(editor.name) }

    /** Ctrl+N, O, S and Shift+S on a hardware keyboard; the editor takes the other keys. */
    override fun onKeyShortcut(keyCode: Int, event: KeyEvent): Boolean {
        if (!event.isCtrlPressed || event.isAltPressed || editor.isBusy) return super.onKeyShortcut(keyCode, event)
        when (keyCode) {
            KeyEvent.KEYCODE_N -> new()
            KeyEvent.KEYCODE_O -> open()
            KeyEvent.KEYCODE_S -> if (event.isShiftPressed) saveAs() else save()
            else -> return super.onKeyShortcut(keyCode, event)
        }
        return true
    }

    // endregion

    /** Back closes the keyboard first. Android does that itself, but not when our handler came after the keyboard. */
    private fun hideKeyboard(): Boolean {
        val shown = ViewCompat.getRootWindowInsets(window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        if (shown) WindowCompat.getInsetsController(window, window.decorView).hide(WindowInsetsCompat.Type.ime())
        return shown
    }

    private fun ifSaved(next: () -> Unit) {
        if (!editor.isModified) return next()
        pending = next
        asksToSave = true
    }

    private fun proceed() {
        val next = pending
        pending = null
        next?.invoke()
    }

    /** Goes on with what the save was for; a failed one keeps the text, so nothing follows it. */
    private fun finishSaving(saved: Boolean) {
        if (saved) proceed() else pending = null
    }

    private fun pick(launch: () -> Unit) {
        try {
            launch()
        } catch (_: ActivityNotFoundException) {
            pending = null
            editor.message = Message(getString(R.string.app_name), getString(R.string.error_no_picker))
        }
    }
}
