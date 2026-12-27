package app.inkpad.app

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Composable
import app.inkpad.commands.CommandRegistry
import app.inkpad.engine.EditorNotification
import app.inkpad.engine.ScintillaView
import app.inkpad.core.StyleTheme
import app.inkpad.files.UpstreamData
import app.inkpad.generated.LanguageInfo
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope

/** An open document as the features see it: one tab. A clone in the other view shares its original's text. */
interface OpenDocument {
    val view: ScintillaView

    /** The file's name, or "new 1". */
    val name: String

    /** Null until the document is saved for the first time. */
    val uri: Uri?
    val language: LanguageInfo
    val isModified: Boolean

    /** Edit › Read-Only: the user's own lock. */
    var isReadOnly: Boolean
    val isClone: Boolean
}

/**
 * The editor window as the features see it: the open documents, and what they may ask of it.
 * Main thread only.
 */
interface Workbench {
    val context: Context
    val scope: CoroutineScope

    /** Where files are read and long searches run. */
    val io: CoroutineDispatcher
    val data: UpstreamData

    /** The theme the editors are painted with. */
    val theme: StyleTheme get() = data.theme
    val values: KeyValueStore

    /** The app's private folder for its own files (session, macros, user themes ...). */
    val folder: File
    val commands: CommandRegistry

    /** The active tab of the view with the focus; there always is one. Compose reads it as state. */
    val active: OpenDocument

    /** Every tab of both views, and one per document (without clones). */
    val allDocuments: List<OpenDocument>
    val openDocuments: List<OpenDocument>

    /** Shows the document's tab and gives it the focus. */
    fun focus(document: OpenDocument)

    /** Opens the file in a tab, or shows the tab that has it; [then] gets null when it could not be opened (the user was told). */
    fun open(uri: Uri, then: (OpenDocument?) -> Unit = {})

    fun showMessage(title: String, text: String)

    /** Asks with one button per answer, the safest last; dismissing answers with the last one. */
    fun ask(title: String, text: String, buttons: List<String>, answer: (Int) -> Unit)

    /** "Nothing found" and the like: a short vibration. */
    fun beep()

    /** A short line in place of the status bar's texts, gone after some seconds. */
    fun showStatus(text: String)
}

/**
 * A part of the app: it registers its commands, hears of what happens in the editors, and draws its
 * own dialogs and panels in the places the window gives it.
 */
interface Feature {
    fun register(commands: CommandRegistry) {}

    /** A notification of any open document's editor, on the main thread. The text must not be changed during SCN_MODIFIED. */
    fun onNotification(document: OpenDocument, notification: EditorNotification) {}

    /** Another tab or view became the active one, or the active document's file, language or name changed. */
    fun onActiveDocument() {}

    /** Whether [onBack] would close something now. Compose reads it as state. */
    val takesBack: Boolean get() = false

    /** Back was pressed: true when the feature closed something of its own. */
    fun onBack(): Boolean = false

    /** The theme or the editors' look changed. */
    fun onLook() {}

    /** The window closes: engines and other things of the feature's own go. */
    fun release() {}

    /** Dialogs and full-screen pages. */
    @Composable
    fun Overlays() {}

    /** Under the editor, above the status bar; the editor stays usable. */
    @Composable
    fun BottomDock() {}
}
