package app.inkpad.ui

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.inkpad.R
import app.inkpad.core.FileFormat
import app.inkpad.core.LineEnding
import app.inkpad.core.TextEncoding
import app.inkpad.core.TextFile
import app.inkpad.core.TooLargeException
import app.inkpad.core.UnrepresentableException
import app.inkpad.engine.EditorNotification
import app.inkpad.engine.EditorStyler
import app.inkpad.engine.ScintillaView
import app.inkpad.engine.Uchardet
import app.inkpad.files.DocumentFiles
import app.inkpad.files.SaveException
import app.inkpad.files.UpstreamData
import app.inkpad.generated.LanguageInfo
import app.inkpad.generated.Sci
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What the status bar shows, in its order. */
data class StatusTexts(
    val language: String = "",
    val length: Long = 0,
    val lines: Long = 1,
    val line: Long = 1,
    val column: Long = 1,
    val position: Long = 1,
    val lineEnding: String = "",
    val encoding: String = "",
    val overtype: Boolean = false,
)

/** Something the user has to read; [offersUtf8] adds the way out of an encoding that lacks characters. */
data class Message(val title: String, val text: String, val offersUtf8: Boolean = false)

/**
 * The one document of the first Android version: its text in the editor, its file, encoding, line
 * ending and language. File work runs on [io]; everything else is on the main thread.
 */
class EditorController(
    private val context: Context,
    private val data: UpstreamData = UpstreamData(context.assets),
    private val files: DocumentFiles = DocumentFiles(context.contentResolver, File(context.noBackupFilesDir, "saving")),
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    val view = ScintillaView(context)
    private val styler = EditorStyler(data.catalog)

    var uri: Uri? = null
        private set
    private var fileName: String? by mutableStateOf(null)
    private var number by mutableIntStateOf(1)
    private var format = FileFormat(TextEncoding.Utf8)
    private var lineEnding = LineEnding.LF
    private var language: LanguageInfo = data.catalog.plainText
    private var textModified = false

    var isModified by mutableStateOf(false)
        private set
    var status by mutableStateOf(StatusTexts())
        private set
    var message: Message? by mutableStateOf(null)

    /** A file is being read or written: commands wait, so that nothing is typed into the old text. */
    var isBusy by mutableStateOf(false)
        private set
    var canUndo by mutableStateOf(false)
        private set
    var canRedo by mutableStateOf(false)
        private set

    val name: String get() = fileName ?: context.getString(R.string.untitled, number)

    init {
        styler.configure(view)
        view.onNotification = ::onNotification
        view.onClipboardRefused = { message = Message(context.getString(R.string.app_name), context.getString(R.string.error_clipboard)) }
        show(ByteArray(0), null, null, TextEncoding.Utf8, null)
    }

    fun release() = view.release()

    // region Commands

    fun newDocument() {
        number++
        show(ByteArray(0), null, null, TextEncoding.Utf8, null)
    }

    /** Opens a file in place of the current text. Unsaved changes were asked about before. */
    suspend fun open(uri: Uri): Boolean = busy {
        var name = ""
        try {
            val loaded = withContext(io) {
                files.keepAccess(uri)
                name = files.name(uri)
                TextFile.decode(files.read(uri), Uchardet)
            }
            show(loaded.utf8, uri, name, loaded.encoding, loaded.lineEnding)
            true
        } catch (e: TooLargeException) {
            fail(R.string.error_open_title, R.string.error_too_large, name, (TextFile.MAXIMUM_OPEN_SIZE shr 20).toInt())
        } catch (_: OutOfMemoryError) {
            fail(R.string.error_open_title, R.string.error_no_memory, name)
        } catch (e: IOException) {
            val missing = e is FileNotFoundException || e.cause is SecurityException
            fail(R.string.error_open_title, if (missing) R.string.error_open_missing else R.string.error_open_failed, name)
        }
    }

    /** Saves to the document's own file; the caller asks for a place when it has none. */
    suspend fun save(): Boolean = uri?.let { write(it, fileName.orEmpty(), format.encoding) } ?: false

    /** Saves to another file, which becomes the document's own. */
    suspend fun saveAs(target: Uri): Boolean {
        val name = withContext(io) {
            files.keepAccess(target)
            files.name(target)
        }
        return write(target, name, format.encoding)
    }

    /** The answer to a text its encoding cannot hold. */
    fun convertToUtf8() {
        format.convert(view.utf8(), TextEncoding.Utf8)
        updateState()
    }

    fun undo() {
        view.finishComposing()
        view.send(Sci.SCI_UNDO)
    }

    fun redo() {
        view.finishComposing()
        view.send(Sci.SCI_REDO)
    }

    // endregion

    private suspend fun write(target: Uri, name: String, encoding: TextEncoding): Boolean = busy {
        view.finishComposing()
        val text = view.utf8()
        try {
            // Encoded in full before the file is touched: a text that does not fit leaves it as it was.
            withContext(io) { files.write(target, TextFile.encode(text, encoding)) }
        } catch (e: UnrepresentableException) {
            message = Message(
                context.getString(R.string.error_save_title), context.getString(R.string.error_unrepresentable, encoding.statusName), offersUtf8 = true,
            )
            return@busy false
        } catch (_: OutOfMemoryError) {
            return@busy fail(R.string.error_save_title, R.string.error_save_failed, name)
        } catch (e: SaveException) {
            // A file that never could be read, such as a new one, has nothing to lose.
            val damaged = !e.restored && target == uri
            return@busy fail(R.string.error_save_title, if (damaged) R.string.error_save_damaged else R.string.error_save_failed, name)
        }
        val renamed = target != uri || name != fileName
        uri = target
        fileName = name
        format.markSaved()
        view.send(Sci.SCI_SETSAVEPOINT)
        textModified = false
        if (renamed) chooseLanguage(text)
        updateState()
        true
    }

    private suspend fun <T> busy(work: suspend () -> T): T {
        isBusy = true
        view.takesInput = false
        try {
            return work()
        } finally {
            view.takesInput = true
            isBusy = false
        }
    }

    private fun fail(title: Int, text: Int, vararg arguments: Any): Boolean {
        message = Message(context.getString(title), context.getString(text, *arguments))
        return false
    }

    private fun show(utf8: ByteArray, uri: Uri?, name: String?, encoding: TextEncoding, eol: LineEnding?) {
        view.finishComposing()
        this.uri = uri
        fileName = name
        format = FileFormat(encoding)
        lineEnding = eol ?: LineEnding.LF
        view.setUtf8(utf8)
        view.send(Sci.SCI_SETEOLMODE, lineEnding.eolMode)
        view.send(Sci.SCI_EMPTYUNDOBUFFER)
        view.send(Sci.SCI_SETSAVEPOINT)
        view.send(Sci.SCI_SETSCROLLWIDTH, 1)
        view.send(Sci.SCI_GOTOPOS, 0L)
        textModified = false
        chooseLanguage(utf8)
        updateState()
    }

    private fun chooseLanguage(text: ByteArray) {
        language = data.catalog.language(fileName, text, data.theme.userExtensions)
        styler.apply(language, data.theme, view)
    }

    private fun onNotification(n: EditorNotification) {
        when (n.code) {
            Sci.SCN_SAVEPOINTLEFT, Sci.SCN_SAVEPOINTREACHED -> {
                textModified = n.code == Sci.SCN_SAVEPOINTLEFT
                updateState()
            }
            Sci.SCN_UPDATEUI -> {
                EditorStyler.updateBraceMatch(view)
                EditorStyler.updateLineNumberWidth(view)
                updateState()
            }
            Sci.SCN_ZOOM -> EditorStyler.updateLineNumberWidth(view)
        }
    }

    private fun updateState() {
        val caret = view.send(Sci.SCI_GETCURRENTPOS)
        status = StatusTexts(
            language = language.longName,
            length = view.length,
            lines = view.send(Sci.SCI_GETLINECOUNT),
            line = view.send(Sci.SCI_LINEFROMPOSITION, caret) + 1,
            column = view.send(Sci.SCI_GETCOLUMN, caret) + 1,
            position = caret + 1,
            lineEnding = lineEnding.statusName,
            encoding = format.encoding.statusName,
            overtype = view.send(Sci.SCI_GETOVERTYPE) != 0L,
        )
        canUndo = view.send(Sci.SCI_CANUNDO) != 0L
        canRedo = view.send(Sci.SCI_CANREDO) != 0L
        isModified = textModified || format.isEncodingChanged
    }
}
