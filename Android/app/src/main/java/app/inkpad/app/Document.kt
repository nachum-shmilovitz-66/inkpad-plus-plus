package app.inkpad.app

import android.content.Context
import android.net.Uri
import android.view.View
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.inkpad.R
import app.inkpad.core.FileFormat
import app.inkpad.core.FileSnapshot
import app.inkpad.core.LanguageCatalog
import app.inkpad.core.LineEnding
import app.inkpad.core.SessionState
import app.inkpad.core.TextEncoding
import app.inkpad.core.TextFile
import app.inkpad.core.UnrepresentableException
import app.inkpad.engine.EditorNotification
import app.inkpad.engine.EditorStyler
import app.inkpad.engine.MarkIndicator
import app.inkpad.engine.ScintillaView
import app.inkpad.generated.LanguageInfo
import app.inkpad.generated.Sci
import java.util.UUID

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

/**
 * One tab: an editor and the state of its file. It reads and writes nothing itself; [EditorWindow]
 * does that off the main thread and hands over the results. Compose reads its properties as state.
 *
 * With [original] it is a clone in the other view: a second editor on the same text. Edits, undo and
 * saving are shared; the caret and scrolling are each view's own. The original owns the file.
 */
class Document(
    private val context: Context,
    val untitledNumber: Int,
    private val catalog: LanguageCatalog,
    private val look: EditorLook,
    original: Document? = null,
) : OpenDocument {
    override val view = ScintillaView(context)

    override var uri: Uri? by mutableStateOf(null)
        private set
    private var fileName: String? by mutableStateOf(null)
    override val name: String get() = fileName ?: context.getString(R.string.untitled, untitledNumber)
    override var language: LanguageInfo by mutableStateOf(catalog.plainText)
        private set
    override var isModified: Boolean by mutableStateOf(false)
        private set
    override var isClone: Boolean by mutableStateOf(false)
        private set
    private var locked by mutableStateOf(false)
    /** The text of a Parquet file: read-only for as long as it is one. */
    var isTable: Boolean by mutableStateOf(false)
        private set
    override var isReadOnly: Boolean
        get() = locked || isTable
        set(value) {
            view.finishComposing()
            view.send(Sci.SCI_SETREADONLY, if (value || isTable) 1 else 0)
            locked = value
            twin?.locked = value
        }

    var status by mutableStateOf(StatusTexts())
        private set
    var canUndo by mutableStateOf(false)
        private set
    var canRedo by mutableStateOf(false)
        private set

    /** The other view's editor on the same text. */
    var twin: Document? = null
        private set

    /** The one of the two that owns saving and the file. */
    val owner: Document get() = if (isClone) twin ?: this else this

    var format = FileFormat(look.newEncoding)
        private set
    var lineEnding: LineEnding
        get() = LineEnding.entries.first { it.eolMode == view.send(Sci.SCI_GETEOLMODE, 0) }
        private set(value) {
            view.send(Sci.SCI_SETEOLMODE, value.eolMode)
        }

    /** The file as last read or written, and the SHA-256 of what it held. */
    var disk: FileSnapshot? = null
    var digest: ByteArray? = null

    /** The user knows that the file is gone. */
    var isGone = false

    /** The text is in no file as it is now, though the editor thinks so: unsaved until written. */
    private var needsSaving = false

    /** Names the kept text (UnsavedStore) in this run, and in the run it came from. */
    val unsavedId: String = UUID.randomUUID().toString()
    var restoredFrom: String? = null
        private set

    /** Counts the edits, to tell whether the text changed since it was kept or handed to a save. */
    var edits = 0L
        private set
    var keptEdits = -1L
    var isClosed = false
        private set

    /** The first line to show once the editor has a size. */
    private var pendingLine: Long? = null
    private val onLayout = View.OnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
        val line = pendingLine
        if (line != null && bottom > top) {
            pendingLine = null
            view.send(Sci.SCI_SETFIRSTVISIBLELINE, line)
        }
    }

    init {
        view.addOnLayoutChangeListener(onLayout)
        look.configure(view)
        if (original == null) {
            lineEnding = look.newLineEnding
            language = catalog.language(look.newLanguage) ?: catalog.plainText
        } else {
            view.send(Sci.SCI_SETDOCPOINTER, 0, original.view.send(Sci.SCI_GETDOCPOINTER))
            isClone = true
            twin = original
            original.twin = this
            locked = original.locked
            isTable = original.isTable
            lineEnding = original.lineEnding
            language = original.language
        }
        applyLook()
        if (original == null) startClean() else adoptState(original)
    }

    /** An empty, untouched "new N": opening a file takes its place, as in upstream. */
    val isPristine: Boolean get() = uri == null && twin == null && !isModified && view.length == 0L && !locked

    // region Text and file

    /** The file's text replaces the document's. */
    fun show(loaded: TextFile.Loaded, uri: Uri, name: String, disk: FileSnapshot?, digest: ByteArray?) {
        view.finishComposing()
        view.send(Sci.SCI_SETREADONLY, 0)
        view.setUtf8(loaded.utf8)
        isTable = loaded.isTable
        lineEnding = loaded.lineEnding ?: look.newLineEnding
        this.uri = uri
        fileName = name
        format = FileFormat(loaded.encoding)
        this.disk = disk
        this.digest = digest
        needsSaving = false
        view.send(Sci.SCI_SETSCROLLWIDTH, 1)
        languageFrom(loaded.utf8)
        startClean()
        restoreViewport(0, 0)
        if (isReadOnly) view.send(Sci.SCI_SETREADONLY, 1)
        twin?.adoptState(this)
    }

    /** Reads the file again, keeping the caret, the scroll position and the language the user chose. */
    fun reload(loaded: TextFile.Loaded, disk: FileSnapshot?, digest: ByteArray?) {
        val (caret, line, chosen) = Triple(caret, firstVisibleLine, language)
        show(loaded, checkNotNull(uri), name, disk, digest)
        chooseLanguage(chosen)
        restoreViewport(caret, line)
    }

    /**
     * The text was written to [target]. [edits] is the count when it was handed over: what was typed
     * meanwhile is not in the file.
     */
    fun saved(target: Uri, name: String, encoding: TextEncoding, edits: Long, disk: FileSnapshot?, digest: ByteArray?) {
        val renamed = target != uri || name != fileName
        if (isTable) endTable()   // an ordinary text file from now on
        uri = target
        fileName = name
        this.disk = disk
        this.digest = digest
        isGone = false
        needsSaving = edits != this.edits
        if (!needsSaving) view.send(Sci.SCI_SETSAVEPOINT)
        if (format.encoding == encoding) format.markSaved()
        if (renamed) languageFrom(view.utf8(0, minOf(view.length, FIRST_LINES)))
        refresh()
        twin?.adoptState(this)
    }

    /**
     * Puts back text that was not saved when the app ended: the document is modified, and Undo goes back
     * to the file's text. A change made to the file meanwhile is asked about, as if the app had been open.
     */
    fun restoreUnsaved(text: ByteArray, kept: UnsavedDocument) {
        restoredFrom = kept.id
        if (isTable) keepWithoutFile()   // the file became a Parquet file meanwhile: the text stays apart from it
        val encoding = FileFormat.named(kept.encoding) ?: TextEncoding.Utf8
        val isFromFile = uri != null && !needsSaving
        if (isFromFile && encoding == format.encoding && text.contentEquals(view.utf8())) return
        view.send(Sci.SCI_SETREADONLY, 0)
        view.send(Sci.SCI_BEGINUNDOACTION)
        view.setUtf8(text)
        view.send(Sci.SCI_ENDUNDOACTION)
        if (isFromFile) {
            try {
                format.convert(text, encoding)
            } catch (_: UnrepresentableException) {
                // Saving will ask.
            }
        } else {
            format = FileFormat(encoding)
        }
        LineEnding.entries.firstOrNull { it.eolMode == kept.lineEnding }?.let { lineEnding = it }
        catalog.language(kept.language)?.let(::chooseLanguage)
        restoreViewport(kept.caretPosition, kept.firstVisibleLine)
        if (kept.disk != null && disk != null && kept.disk != disk) {
            disk = kept.disk
            digest = null
        }
        if (locked) view.send(Sci.SCI_SETREADONLY, 1)
        refresh()
        twin?.adoptState(this)
    }

    /** The document of a file that can't be read now (deleted, or its provider is away): unsaved until written. */
    fun adoptUnreadable(uri: Uri, name: String) {
        this.uri = uri
        fileName = name
        needsSaving = true
        isGone = true
        refresh()
    }

    /** The user kept a file that is gone: saving writes it back. */
    fun keepWithoutFile() {
        if (isTable) {
            // A text of its own, without the address: saving must not make a Parquet file of it.
            uri = null
            fileName = fileName?.substringBeforeLast('.')?.ifEmpty { null }
            disk = null
            digest = null
            endTable()
        }
        needsSaving = true
        refresh()
        twin?.adoptState(this)
    }

    private fun endTable() {
        isTable = false
        isReadOnly = false
    }

    /** Text that belongs to no file (recovered, for example): unsaved. */
    fun showUnsaved(text: ByteArray) {
        view.setUtf8(text)
        needsSaving = true
        restoreViewport(0, 0)
        refresh()
    }

    /** upstream's Encoding › Convert to ...; throws, changing nothing, when the text has characters that [target] lacks. */
    fun convertEncoding(target: TextEncoding) {
        if (isTable) return
        view.finishComposing()
        owner.format.convert(view.utf8(), target)
        owner.refresh()
        owner.twin?.adoptState(owner)
    }

    /**
     * upstream's EOL Conversion: every line ending rewritten as one step to undo, and what Enter types
     * from now on. The caret keeps its line and column.
     */
    fun convertLineEndings(target: LineEnding) {
        if (isTable) return
        view.finishComposing()
        val old = view.utf8()
        val new = LineEnding.convert(old, target)
        if (!new.contentEquals(old)) {
            val line = view.send(Sci.SCI_LINEFROMPOSITION, caret)
            val column = view.send(Sci.SCI_GETCOLUMN, caret)
            val first = firstVisibleLine
            view.send(Sci.SCI_BEGINUNDOACTION)
            view.send(Sci.SCI_SETTARGETRANGE, 0, old.size.toLong())
            try {
                view.replaceTarget(new)
            } catch (e: OutOfMemoryError) {
                view.send(Sci.SCI_ENDUNDOACTION)
                // The old text went first: it comes back.
                if (view.length != old.size.toLong()) view.send(Sci.SCI_UNDO)
                throw e
            }
            view.send(Sci.SCI_ENDUNDOACTION)
            restoreViewport(view.send(Sci.SCI_FINDCOLUMN, line, column), first)
        }
        lineEnding = target
        twin?.lineEnding = target
        refresh()
        twin?.refresh()
    }

    // endregion
    // region Language and look

    fun chooseLanguage(info: LanguageInfo) {
        if (info.name == language.name) return
        language = info
        applyLook()
        refresh()
        twin?.chooseLanguage(info)
    }

    /** After the theme, a preference or the language changed. */
    fun applyLook() {
        look.apply(language, view)
        EditorStyler.updateLineNumberWidth(view)
    }

    private fun languageFrom(text: ByteArray) {
        language = if (isTable) catalog.plainText else catalog.language(fileName, text, look.theme.userExtensions)
        applyLook()
        twin?.chooseLanguage(language)
    }

    // endregion
    // region Position

    val caret: Long get() = view.send(Sci.SCI_GETCURRENTPOS)
    val firstVisibleLine: Long get() = pendingLine ?: view.send(Sci.SCI_GETFIRSTVISIBLELINE)

    fun restoreViewport(caret: Long, firstVisibleLine: Long) {
        view.send(Sci.SCI_SETEMPTYSELECTION, caret.coerceIn(0, view.length))
        val line = firstVisibleLine.coerceIn(0, maxOf(view.send(Sci.SCI_GETLINECOUNT) - 1, 0))
        view.send(Sci.SCI_SETFIRSTVISIBLELINE, line)
        // Without a size the editor can't tell which lines it shows.
        pendingLine = if (view.height == 0) line else null
    }

    var bookmarks: List<Long>
        get() = buildList {
            var line = view.send(Sci.SCI_MARKERNEXT, 0, BOOKMARK_MASK)
            while (line >= 0) {
                add(line)
                line = view.send(Sci.SCI_MARKERNEXT, line + 1, BOOKMARK_MASK)
            }
        }
        set(lines) {
            view.send(Sci.SCI_MARKERDELETEALL, MarkIndicator.BOOKMARK)
            lines.forEach { view.send(Sci.SCI_MARKERADD, it, MarkIndicator.BOOKMARK.toLong()) }
        }

    /** The document's entry in the session; null for one without a file. */
    val sessionEntry: SessionState.Document?
        get() = uri?.let { SessionState.Document(it.toString(), caret, firstVisibleLine, bookmarks, language.name) }

    // endregion

    /** The editor told of a change: brings what the screen shows up to date. */
    fun onNotification(n: EditorNotification) {
        when (n.code) {
            Sci.SCN_MODIFIED -> if (n.modificationType and (Sci.SC_MOD_INSERTTEXT or Sci.SC_MOD_DELETETEXT) != 0) edits++
            Sci.SCN_SAVEPOINTLEFT, Sci.SCN_SAVEPOINTREACHED -> refresh()
            Sci.SCN_ZOOM -> EditorStyler.updateLineNumberWidth(view)
            Sci.SCN_UPDATEUI -> {
                EditorStyler.updateBraceMatch(view)
                EditorStyler.updateLineNumberWidth(view)
                refresh()
            }
        }
    }

    fun refresh() {
        if (isClosed) return
        val caret = caret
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
        canUndo = !isReadOnly && view.send(Sci.SCI_CANUNDO) != 0L
        canRedo = !isReadOnly && view.send(Sci.SCI_CANREDO) != 0L
        isModified = view.send(Sci.SCI_GETMODIFY) != 0L || format.isEncodingChanged || needsSaving
    }

    /** Ends the tab; a twin left open keeps the text and becomes its owner. */
    fun close() {
        if (isClosed) return
        twin?.let {
            it.twin = null
            it.isClone = false
            it.refresh()
        }
        twin = null
        isClosed = true
        view.removeOnLayoutChangeListener(onLayout)
        view.onNotification = null
        view.onShortcut = null
        view.release()
    }

    /** The original's file, encoding and language, after a save, a reload or a conversion. */
    private fun adoptState(other: Document) {
        uri = other.uri
        fileName = other.fileName
        isTable = other.isTable
        locked = other.locked
        format = other.format
        disk = other.disk
        digest = other.digest
        needsSaving = other.needsSaving
        lineEnding = other.lineEnding
        if (language.name != other.language.name) {
            language = other.language
            applyLook()
        }
        refresh()
    }

    private fun startClean() {
        view.send(Sci.SCI_EMPTYUNDOBUFFER)
        view.send(Sci.SCI_SETSAVEPOINT)
        refresh()
    }

    private companion object {
        const val BOOKMARK_MASK = 1L shl MarkIndicator.BOOKMARK

        /** In bytes: what a language is recognized by is at the start of a file. */
        const val FIRST_LINES = 4096L
    }
}
