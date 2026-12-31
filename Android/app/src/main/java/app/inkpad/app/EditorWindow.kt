package app.inkpad.app

import android.content.Context
import android.net.Uri
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.inkpad.R
import app.inkpad.commands.CommandRegistry
import app.inkpad.core.ExternalChange
import app.inkpad.core.FileLook
import app.inkpad.core.FileSnapshot
import app.inkpad.core.LineEnding
import app.inkpad.core.RecentFile
import app.inkpad.core.RecentFiles
import app.inkpad.core.StyleTheme
import app.inkpad.core.SessionState
import app.inkpad.core.TabList
import app.inkpad.core.TextEncoding
import app.inkpad.core.TextFile
import app.inkpad.core.TooLargeException
import app.inkpad.core.UnrepresentableException
import app.inkpad.engine.EditorNotification
import app.inkpad.engine.Uchardet
import app.inkpad.files.DocumentFiles
import app.inkpad.files.Patience
import app.inkpad.files.StalledException
import app.inkpad.files.safeName
import app.inkpad.files.SaveException
import app.inkpad.files.UpstreamData
import app.inkpad.files.documentKey
import app.inkpad.files.folderLabel
import app.inkpad.parquet.ParquetException
import app.inkpad.generated.Sci
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import kotlin.coroutines.resume
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Something the user has to answer or read; the last button is the safe one, which dismissing chooses. */
class Question(val title: String, val text: String, val buttons: List<String>, val answer: (Int) -> Unit)

/** What the window asks of Android: the file picker and the like. */
interface WindowHost {
    fun pickFiles()

    /** Asks for the place of a new file; [EditorWindow.onPlaceChosen] gets the answer. */
    fun pickPlace(name: String)
    fun share(file: File)

    /** Asks for a folder or a file of any kind; nothing happens when none is picked. */
    fun pickFolder(onPicked: (Uri) -> Unit)
    fun pickFile(onPicked: (Uri) -> Unit)
}

/** One of upstream's two views: tabs over their documents. */
class DocumentPane {
    var tabs by mutableStateOf(TabList<Document>())
}

/**
 * The editor window: the documents in its one or two views, opening, saving and closing them, and what
 * survives the end of the app. Main thread only; files are read and written on [io], one at a time.
 */
class EditorWindow(
    override val context: Context,
    override val scope: CoroutineScope,
    override val folder: File,
    override val values: KeyValueStore,
    override val io: CoroutineDispatcher = Dispatchers.IO,
    override val data: UpstreamData = UpstreamData(context.assets),
    private val files: DocumentFiles = DocumentFiles.of(context),
    makeLook: (EditorWindow) -> EditorLook = { DefaultLook(it.data) },
) : Workbench {
    override val commands = CommandRegistry(context)
    var host: WindowHost? = null
    val look: EditorLook = makeLook(this)

    /** The parts of the app; each hears of what happens in the editors. */
    var features: List<Feature> = emptyList()

    val panes = listOf(DocumentPane(), DocumentPane())
    var activeView by mutableIntStateOf(0)
        private set
    val recent = RecentFiles(values) { look.maximumRecentFiles }
    val questions = mutableStateListOf<Question>()

    /** Files are being read or written. */
    val isBusy: Boolean get() = working > 0
    private var working by mutableIntStateOf(0)

    /** In place of the status bar's texts for some seconds. */
    var statusLine: String? by mutableStateOf(null)
        private set
    private var statusJob: Job? = null

    private val fileWork = Mutex()
    private var nextNumber = 1
    private var isRestoring = false

    /** The last run's texts could not be put in a safe place: nothing may take theirs in this run. */
    private var keepsNothing = false
    private var isAskingAboutDisk = false

    private val sessionFile = File(folder, "session.json")
    private val unsaved = UnsavedStore(File(folder, "Unsaved"))
    private var kept: List<UnsavedDocument>? = null
    private var keptAt = 0L
    private var keepAfter = 0L
    private var isKeeping = false
    private var revision = 0L

    /** Exists while the last files are being reopened, so that a start which ended there is recognized. */
    private val restoringMarker = File(folder, "restoring")

    init {
        add(newOne(), 0)
    }

    // region Workbench

    override val theme: StyleTheme get() = look.theme
    override val active: Document get() = checkNotNull(panes[activeView].tabs.active)
    override val allDocuments: List<Document> get() = panes[0].tabs.items + panes[1].tabs.items
    override val openDocuments: List<Document> get() = allDocuments.filter { !it.isClone }

    override fun focus(document: OpenDocument) {
        val (view, index) = locate(document) ?: return
        select(view, index)
    }

    override fun open(uri: Uri, then: (OpenDocument?) -> Unit) {
        scope.launch { then(openFile(uri)) }
    }

    override fun showMessage(title: String, text: String) = ask(title, text, listOf(context.getString(R.string.ok))) {}

    override fun ask(title: String, text: String, buttons: List<String>, answer: (Int) -> Unit) {
        questions += Question(title, text, buttons, answer)
    }

    fun answer(question: Question, choice: Int) {
        if (questions.remove(question)) question.answer(choice)
    }

    override fun beep() {
        val kind = if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.REJECT else HapticFeedbackConstants.LONG_PRESS
        active.view.performHapticFeedback(kind)
    }

    override fun showStatus(text: String) {
        statusLine = text
        statusJob?.cancel()
        statusJob = scope.launch {
            delay(STATUS_TIME)
            statusLine = null
        }
    }

    private suspend fun choose(title: String, text: String, buttons: List<String>): Int =
        suspendCancellableCoroutine { waiting -> ask(title, text, buttons) { if (waiting.isActive) waiting.resume(it) } }

    // endregion
    // region Tabs and views

    val isSplit: Boolean get() = !panes[1].tabs.isEmpty

    fun locate(document: OpenDocument): Pair<Int, Int>? {
        for ((view, pane) in panes.withIndex()) {
            val index = pane.tabs.items.indexOf(document)
            if (index >= 0) return view to index
        }
        return null
    }

    private fun newOne() = Document(context, nextNumber++, data.catalog, look)

    /** For a file, which takes no "new N" number. */
    private fun forFile() = Document(context, 0, data.catalog, look)

    private fun add(document: Document, view: Int) {
        document.view.onNotification = { onNotification(document, it) }
        document.view.onClipboardRefused = {
            showMessage(context.getString(R.string.app_name), context.getString(R.string.error_clipboard))
        }
        document.view.onShortcut = { onShortcut?.invoke(it) == true }
        panes[view].tabs = panes[view].tabs.append(document)
    }

    /** The app's shortcuts, for the editors' keys. */
    var onShortcut: ((KeyEvent) -> Boolean)? = null

    fun newDocument(): Document {
        val document = newOne()
        add(document, activeView)
        activeChanged()
        return document
    }

    fun select(view: Int, index: Int) {
        val pane = panes[view]
        if (index !in pane.tabs.items.indices) return
        if (view == activeView && index == pane.tabs.activeIndex) return
        pane.tabs = pane.tabs.select(index)
        activeView = view
        activeChanged()
        checkDisk()
    }

    fun selectNext() = panes[activeView].let {
        it.tabs = it.tabs.selectNext()
        activeChanged()
    }

    fun selectPrevious() = panes[activeView].let {
        it.tabs = it.tabs.selectPrevious()
        activeChanged()
    }

    fun moveTab(view: Int, from: Int, to: Int) {
        panes[view].tabs = panes[view].tabs.move(from, to)
        saveSession()
    }

    /** Another tab, view or file is the active one now. */
    private fun activeChanged() {
        if (isRestoring || isReleased) return
        active.refresh()
        features.forEach(Feature::onActiveDocument)
        saveSession()
    }

    /** An empty main view takes the other view's documents: the main view is never the empty one. */
    private fun normalize() {
        if (panes[0].tabs.isEmpty && !panes[1].tabs.isEmpty) {
            panes[0].tabs = panes[1].tabs
            panes[1].tabs = TabList()
        }
        if (panes[1].tabs.isEmpty) activeView = 0
    }

    /** View › Move to Other View. A document the other view already shows only closes here, and is focused there. */
    fun moveToOtherView() {
        val document = active
        document.twin?.let { twin ->
            remove(document)
            focus(twin)
            return
        }
        // The last tab of the only view: there is no other view to leave it alone in.
        if (panes[activeView].tabs.size == 1 && !isSplit) return
        val from = panes[activeView]
        from.tabs = from.tabs.remove(checkNotNull(from.tabs.activeIndex))
        activeView = 1 - activeView
        panes[activeView].tabs = panes[activeView].tabs.append(document)
        normalize()
        activeChanged()
    }

    /** View › Clone to Other View: the document in the other view too, on the same text. */
    fun cloneToOtherView() {
        val document = active
        document.twin?.let { return focus(it) }
        clone(document, 1 - activeView).restoreViewport(document.caret, document.firstVisibleLine)
        activeView = 1 - activeView
        activeChanged()
    }

    private fun clone(document: Document, view: Int): Document =
        Document(context, document.untitledNumber, data.catalog, look, original = document).also { add(it, view) }

    fun switchToOtherView() {
        if (!isSplit) return beep()
        activeView = 1 - activeView
        active.view.requestFocus()
        activeChanged()
    }

    private fun onNotification(document: Document, n: EditorNotification) {
        document.onNotification(n)
        // A tap in the other view's editor moves the focus there.
        if (n.code == Sci.SCN_FOCUSIN) {
            val view = locate(document)?.first
            if (view != null && view != activeView && panes[view].tabs.active === document) {
                activeView = view
                activeChanged()
            }
        }
        features.forEach { it.onNotification(document, n) }
    }

    // endregion
    // region Opening

    private suspend fun <T> withFiles(work: suspend () -> T): T {
        working++
        try {
            return fileWork.withLock { work() }
        } finally {
            working--
        }
    }

    private fun shown(uri: Uri): Document? = uri.documentKey.let { key -> allDocuments.firstOrNull { it.uri?.documentKey == key } }

    /** Opens the file in a tab of its own, or shows the tab that has it. */
    suspend fun openFile(uri: Uri): Document? = shown(uri)?.also(::focus) ?: when (val loaded = loadAside(uri)) {
        is Loading.Failed -> {
            showMessage(context.getString(R.string.error_open_title), loaded.message)
            null
        }
        is Loading.Done -> fileWork.withLock {
            // Asked for twice while it was read.
            shown(uri)?.also(::focus) ?: run {
                val reused = active.takeIf { it.isPristine }
                val document = reused ?: forFile()
                try {
                    document.show(loaded.text, uri, loaded.name, loaded.disk, loaded.digest)
                } catch (_: OutOfMemoryError) {
                    if (reused == null) document.close() else discard(reused)
                    showMessage(context.getString(R.string.error_open_title), context.getString(R.string.error_no_memory, loaded.name))
                    return null
                }
                if (reused == null) add(document, activeView)
                recent.record(RecentFile(uri.toString(), loaded.name, uri.folderLabel))
                activeChanged()
                document
            }
        }
    }

    private sealed interface Loading {
        class Done(val name: String, val text: TextFile.Loaded, val disk: FileSnapshot?, val digest: ByteArray) : Loading
        class Failed(val message: String) : Loading
    }

    /** The files asked for in this run: the access to them stays, also while they are in no list yet. */
    private val opened: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Not one at a time with the other work on files: a provider that never answers must not keep the user from saving. */
    private suspend fun loadAside(uri: Uri): Loading {
        working++
        opened += uri.toString()
        try {
            return load(uri)
        } finally {
            working--
        }
    }

    private suspend fun load(uri: Uri, patience: Patience = Patience()): Loading {
        var name = ""
        fun failed(text: Int, vararg more: Any) = Loading.Failed(context.getString(text, name, *more))
        val detector = Uchardet.takeIf { look.detectsEncoding }
        return try {
            patience.run(io) {
                files.keepAccess(uri)
                name = files.name(uri)
                // Looked at first: a change between the look and the reading shows up as one.
                val disk = (files.look(uri) as? FileLook.Found)?.snapshot
                val contents = files.contents(uri, name, it)
                Loading.Done(name, contents.decode(detector), disk, digest(contents.bytes))
            }
        } catch (e: ParquetException) {
            when (e) {
                is ParquetException.Damaged -> failed(R.string.error_parquet_damaged, e.what)
                is ParquetException.Unsupported -> failed(R.string.error_parquet_unsupported, e.what)
                is ParquetException.TooLarge -> failed(R.string.error_parquet_too_large, e.what)
                is ParquetException.Encrypted -> failed(R.string.error_parquet_encrypted)
                is ParquetException.Slow -> failed(R.string.error_parquet_slow)
            }
        } catch (_: TooLargeException) {
            failed(R.string.error_too_large, (TextFile.MAXIMUM_OPEN_SIZE shr 20).toInt())
        } catch (_: OutOfMemoryError) {
            failed(R.string.error_no_memory)
        } catch (e: IOException) {
            failed(if (e is FileNotFoundException || e.cause is SecurityException) R.string.error_open_missing else R.string.error_open_failed)
        }
    }

    // endregion
    // region Saving

    /** The place the user picks for a document, while the picker is open. */
    private var choosing: CompletableDeferred<Uri?>? = null

    /** The document being saved to a new place, to find it again after Android ended the app behind the picker. */
    var savingAs: String? = null

    /** Saves to the document's file, or asks for a place when it has none. False when it was not saved. */
    suspend fun save(document: Document): Boolean {
        val owner = document.owner
        // A table's text never goes into its Parquet file.
        return owner.uri?.takeIf { !owner.isTable }?.let { write(owner, it) } ?: saveAs(owner)
    }

    suspend fun saveAs(document: Document): Boolean {
        val owner = document.owner
        val host = host ?: return false
        choosing?.complete(null)
        val place = CompletableDeferred<Uri?>()
        choosing = place
        savingAs = listOfNotNull(owner.unsavedId, owner.uri).joinToString("\n")
        host.pickPlace(suggestedName(owner))
        val target = place.await() ?: return false
        if (owner.isClosed) return false
        if (owner.isTable && owner.uri?.documentKey == target.documentKey) {
            showMessage(context.getString(R.string.error_save_title), context.getString(R.string.error_save_table, owner.name))
            return false
        }
        // Two documents of one file would overwrite each other.
        if (shown(target).let { it != null && it.owner !== owner }) {
            showMessage(context.getString(R.string.error_save_title), context.getString(R.string.error_save_open, nameOf(target)))
            return false
        }
        return write(owner, target)
    }

    /** The picker's answer; null when it was cancelled. */
    fun onPlaceChosen(uri: Uri?) {
        val waiting = choosing
        val id = savingAs
        choosing = null
        savingAs = null
        if (waiting != null) {
            waiting.complete(uri)
        } else if (uri != null && id != null) {
            // Android ended the app while the picker was open: the document came back with its kept text.
            scope.launch {
                fileWork.withLock { }
                val name = id.substringBefore('\n')
                val address = id.substringAfter('\n', "")
                val document = openDocuments.firstOrNull { it.unsavedId == name || it.restoredFrom == name }
                    ?: openDocuments.firstOrNull { address.isNotEmpty() && it.uri?.toString() == address }
                if (document != null) {
                    write(document, uri)
                } else {
                    showMessage(context.getString(R.string.error_save_title), context.getString(R.string.error_save_failed, nameOf(uri)))
                }
            }
        }
    }

    /** "new 1" gets its language's extension: Android's picker adds none. */
    fun suggestedName(document: Document): String {
        if (document.isTable) return TextFile.tableName(document.name)
        if (document.uri != null) return document.name
        val extension = data.catalog.languages[document.language.name]?.extensions?.firstOrNull() ?: "txt"
        return "${document.name}.$extension"
    }

    private suspend fun write(document: Document, target: Uri): Boolean {
        while (true) {
            val problem = withFiles { writeOnce(document, target) } ?: return true
            if (problem.offersUtf8) {
                val answers = listOf(context.getString(R.string.save_as_utf8), context.getString(R.string.cancel))
                if (choose(context.getString(R.string.error_save_title), problem.message, answers) != 0) return false
                document.convertEncoding(TextEncoding.Utf8)
            } else {
                showMessage(context.getString(R.string.error_save_title), problem.message)
                return false
            }
        }
    }

    private class Problem(val message: String, val offersUtf8: Boolean = false)

    private class OverParquetException : Exception()

    /** Null when the text is in the file. A save that has begun is finished, also when the window closes meanwhile. */
    private suspend fun writeOnce(document: Document, target: Uri): Problem? = withContext(NonCancellable) {
        // Also from the picker's answer after a restart: the last place that can keep the Parquet file whole.
        if (document.isTable && document.uri?.documentKey == target.documentKey) {
            return@withContext Problem(context.getString(R.string.error_save_table, document.name))
        }
        if (document.isClosed) return@withContext null
        document.view.finishComposing()
        val encoding = document.format.encoding
        val edits = document.edits
        val isOwn = document.uri == target
        val isTable = document.isTable
        var name = document.name
        try {
            val text = document.view.utf8()
            // One at a time in the whole app, not only in this window.
            val digest = Patience().run(io, "write ${target.documentKey}") {
                // Encoded in full before the file is touched: a text that does not fit leaves it as it was.
                val bytes = TextFile.encode(text, encoding)
                if (!isOwn) {
                    files.keepAccess(target)
                    name = files.name(target)
                }
                // The same file can have another address in another app's picker.
                if (isTable && files.looksLikeParquet(target)) throw OverParquetException()
                it.step()
                files.write(target, bytes, it)
                digest(bytes)
            }
            // The text is in the file, also when its provider stops answering now.
            val disk = (lookAt(target) as? FileLook.Found)?.snapshot
            // The text is in the file; its editor is gone with the window.
            if (document.isClosed) return@withContext null
            document.saved(target, name, encoding, edits, disk, digest)
        } catch (_: OverParquetException) {
            return@withContext Problem(context.getString(R.string.error_save_table, name))
        } catch (_: UnrepresentableException) {
            return@withContext Problem(context.getString(R.string.error_unrepresentable, encoding.statusName), offersUtf8 = true)
        } catch (_: OutOfMemoryError) {
            return@withContext Problem(context.getString(R.string.error_save_failed, name))
        } catch (_: StalledException) {
            return@withContext Problem(context.getString(R.string.error_save_stalled, name))
        } catch (e: SaveException) {
            // A file that never could be read, such as a new one, has nothing to lose.
            return@withContext Problem(context.getString(if (!e.restored && isOwn) R.string.error_save_damaged else R.string.error_save_failed, name))
        }
        recent.record(RecentFile(target.toString(), name, target.folderLabel))
        if (document === active.owner) activeChanged() else saveSession()
        null
    }

    /** Size and time of the file, for as long as its provider answers. */
    private suspend fun lookAt(uri: Uri): FileLook = try {
        Patience(Patience.SHORT).run(io, "look ${uri.documentKey}") { files.look(uri) }
    } catch (_: StalledException) {
        FileLook.Unknown
    }

    suspend fun saveAll() {
        for (document in openDocuments) if (document.isModified && !save(document)) return
    }

    /** File › Reload from Disk. */
    suspend fun reload(document: Document, asks: Boolean = true) {
        val owner = document.owner
        val uri = owner.uri ?: return beep()
        if (asks && owner.isModified && !confirmsReload(owner)) return
        while (true) {
            val edits = owner.edits
            val digest = owner.digest
            val loaded = when (val loaded = loadAside(uri)) {
                is Loading.Failed -> return showMessage(context.getString(R.string.error_open_title), loaded.message)
                is Loading.Done -> loaded
            }
            val isDone = fileWork.withLock {
                if (owner.isClosed || owner.uri != uri) return
                // The same edits and no save in between: what was read is still what the user asked for.
                try {
                    (owner.edits == edits && owner.digest === digest).also { if (it) owner.reload(loaded.text, loaded.disk, loaded.digest) }
                } catch (_: OutOfMemoryError) {
                    // Without its text it must not stay: it would be saved over the file.
                    discard(owner)
                    return showMessage(context.getString(R.string.error_open_title), context.getString(R.string.error_no_memory, loaded.name))
                }
            }
            // Something was typed while the file was read: that is the user's to give up.
            if (isDone || owner.isModified && !confirmsReload(owner)) return
        }
    }

    private suspend fun confirmsReload(document: Document): Boolean {
        val answers = listOf(context.getString(R.string.reload), context.getString(R.string.cancel))
        return choose(context.getString(R.string.reload_title, document.name), context.getString(R.string.reload_text), answers) == 0
    }

    fun convert(document: Document, encoding: TextEncoding) {
        if (document.isTable) return beep()
        try {
            document.convertEncoding(encoding)
        } catch (_: UnrepresentableException) {
            showMessage(
                context.getString(R.string.error_convert_title, encoding.statusName), context.getString(R.string.error_convert_text, encoding.statusName),
            )
        } catch (_: OutOfMemoryError) {
            showMessage(context.getString(R.string.error_convert_title, encoding.statusName), context.getString(R.string.error_memory_edit))
        }
    }

    fun convert(document: Document, lineEnding: LineEnding) {
        if (document.isReadOnly) return beep()
        try {
            document.convertLineEndings(lineEnding)
        } catch (_: OutOfMemoryError) {
            showMessage(context.getString(R.string.error_convert_title, lineEnding.statusName), context.getString(R.string.error_memory_edit))
        }
    }

    /** File › Recent Files; a file that is gone leaves the list. */
    fun openRecent(file: RecentFile) {
        val uri = Uri.parse(file.uri)
        scope.launch { if (openFile(uri) == null && lookAt(uri) == FileLook.Gone) recent.remove(file.uri) }
    }

    /** Hands the text to another app, as a copy named like the document. */
    fun share(document: Document) {
        val name = suggestedName(document)
        val encoding = document.owner.format.encoding
        scope.launch {
            try {
                val text = document.view.utf8()
                val copy = withContext(io) {
                    val shared = File(context.cacheDir, SHARE_FOLDER)
                    shared.deleteRecursively()
                    // A new address each time: an app may still hold the permission for an earlier one.
                    unusedFile(File(shared, UUID.randomUUID().toString()), name).apply { writeAtomically(TextFile.encode(text, encoding)) }
                }
                host?.share(copy)
            } catch (_: IOException) {
                showMessage(context.getString(R.string.error_share_title, name), context.getString(R.string.error_share_text))
            } catch (_: OutOfMemoryError) {
                showMessage(context.getString(R.string.error_share_title, name), context.getString(R.string.error_memory_edit))
            } catch (_: UnrepresentableException) {
                showMessage(context.getString(R.string.error_share_title, name), context.getString(R.string.error_unrepresentable_share, encoding.statusName))
            }
        }
    }

    // endregion
    // region Closing

    /** Closes the tab once its changes are saved or given up; false when the user keeps it. */
    suspend fun close(document: Document, asks: Boolean = true): Boolean {
        if (locate(document) == null) return true
        // A twin in the other view keeps the document: closing one of the two asks nothing.
        // Again after saving, as more may have been typed while the file was written.
        while (asks && document.twin == null && document.isModified && locate(document) != null) {
            focus(document)
            val answers = listOf(R.string.save, R.string.dont_save, R.string.cancel).map(context::getString)
            when (choose(context.getString(R.string.unsaved_title), context.getString(R.string.unsaved_text, document.name), answers)) {
                0 -> if (!save(document)) return false
                1 -> break
                else -> return false
            }
        }
        remove(document)
        return true
    }

    /** Closes them in turn, stopping at the first one the user keeps. */
    suspend fun close(documents: List<Document>) {
        for (document in documents) if (!close(document)) return
    }

    private fun remove(document: Document) {
        val (view, index) = locate(document) ?: return
        val hadFocus = document.view.isFocused
        panes[view].tabs = panes[view].tabs.remove(index)
        if (panes[view].tabs.isEmpty) activeView = 1 - view
        normalize()
        if (allDocuments.isEmpty()) add(newOne(), 0)
        document.close()
        if (hadFocus) active.view.requestFocus()
        activeChanged()
    }

    /** Closes a document that lost its text for want of memory, in both views. */
    private fun discard(document: Document) {
        val twin = document.twin
        remove(document)
        twin?.let(::remove)
    }

    // endregion
    // region Changes by other programs

    /** Looks at the active document's file; called when it is shown and now and then while it is. */
    fun checkDisk() {
        if (isAskingAboutDisk || isRestoring || isBusy || !look.noticesFileChanges) return
        val document = active.owner
        val uri = document.uri ?: return
        isAskingAboutDisk = true
        scope.launch {
            try {
                askAboutDisk(document, uri)
            } finally {
                isAskingAboutDisk = false
            }
        }
    }

    private suspend fun askAboutDisk(document: Document, uri: Uri) {
        val before = document.disk
        val known = document.digest
        val (found, now) = try {
            Patience().run(io, "look ${uri.documentKey}") {
                val found = files.look(uri)
                // A new time alone is no change: some providers set it later, on their own.
                found to if (found is FileLook.Found && before != null && found.snapshot != before) digestOf(uri, document.name, it) else null
            }
        } catch (_: StalledException) {
            return
        }
        // It was saved, moved or closed meanwhile.
        if (document.isClosed || document.uri != uri || document.disk != before || isBusy) return
        val changed = now != null && !(known != null && now.contentEquals(known))
        val change = ExternalChange.of(found, changed, document.isModified, look.updatesSilently)
        // The new state is the one to compare with from now on, so that one change is told once.
        if (found is FileLook.Found) {
            document.isGone = false
            if (now != null || before == null) document.disk = found.snapshot
            if (now != null) document.digest = now
        }
        val name = document.name
        when (change) {
            ExternalChange.NONE -> Unit
            ExternalChange.RELOAD_SILENTLY -> reload(document, asks = false)
            ExternalChange.ASK_TO_RELOAD, ExternalChange.ASK_TO_RELOAD_OVER_EDITS -> {
                val loses = change == ExternalChange.ASK_TO_RELOAD_OVER_EDITS
                val answers = listOf(context.getString(R.string.reload), context.getString(if (loses) R.string.keep_my_changes else R.string.dont_reload))
                val text = context.getString(if (loses) R.string.changed_text_edits else R.string.changed_text)
                if (choose(context.getString(R.string.changed_title, name), text, answers) == 0) reload(document, asks = false) else if (!document.isTable) document.keepWithoutFile()
            }
            ExternalChange.ASK_TO_KEEP -> {
                if (document.isGone) return
                document.isGone = true
                val answers = listOf(context.getString(R.string.close), context.getString(R.string.keep))
                if (choose(context.getString(R.string.gone_title, name), context.getString(R.string.gone_text), answers) == 0) {
                    close(document, asks = false)
                } else {
                    document.keepWithoutFile()
                }
            }
        }
    }

    private fun digestOf(uri: Uri, name: String, patience: Patience): ByteArray? = try {
        digest(files.contents(uri, name, patience).bytes)
    } catch (_: TooLargeException) {
        ByteArray(0)
    } catch (_: ParquetException) {
        ByteArray(0)
    } catch (_: IOException) {
        null
    }

    // endregion
    // region Between launches

    /** Reopens what the last run left. When the app ended while doing that it asks first, so that one bad file can't keep it from starting. */
    suspend fun restoreLastRun() {
        val (state, texts) = withContext(io) {
            // The app they were shared with has read them by now.
            val yesterday = System.currentTimeMillis() - 24 * 3_600_000
            File(context.cacheDir, SHARE_FOLDER).listFiles().orEmpty().filter { it.lastModified() < yesterday }.forEach(File::deleteRecursively)
            readSession() to unsaved.load()
        }
        val session = state?.takeIf { look.remembersSession && !it.isEmpty }
        if (session == null && texts.isEmpty()) return finishRestoring()
        isRestoring = true
        try {
            if (restoringMarker.exists()) {
                val text = context.getString(if (texts.isEmpty()) R.string.restore_text else R.string.restore_text_unsaved)
                val answers = listOf(context.getString(R.string.open), context.getString(R.string.dont_open))
                if (choose(context.getString(R.string.restore_title), text, answers) != 0) {
                    // The texts stay as files of their own; only once all are there may new ones take their place.
                    try {
                        withContext(io) { recover(texts) }
                    } catch (_: IOException) {
                        keepsNothing = true
                        showMessage(context.getString(R.string.restore_title), context.getString(R.string.error_recover))
                        return
                    }
                    restoringMarker.delete()
                    return
                }
            }
            withContext(io) { mark() }
            withFiles { reopen(session, texts) }
        } catch (_: IOException) {
            // A text that could neither be shown nor put aside: the next start tries again.
            keepsNothing = true
            showMessage(context.getString(R.string.restore_title), context.getString(R.string.error_recover))
        } finally {
            isRestoring = false
        }
        activeChanged()
        releaseUnusedAccess(session)
        scope.launch {
            delay(SETTLE_TIME)
            finishRestoring()
        }
    }

    /** The reopened files have been on screen for a moment, or the app leaves the screen in order. */
    fun finishRestoring() {
        if (!isRestoring && !keepsNothing) restoringMarker.delete()
    }

    private fun mark() {
        folder.mkdirs()
        restoringMarker.createNewFile()
    }

    private fun readSession(): SessionState? = try {
        SessionState.decoded(sessionFile.readText())
    } catch (_: IOException) {
        null
    }

    private suspend fun reopen(state: SessionState?, texts: List<UnsavedDocument>) {
        val untouched = allDocuments.filter { it.isPristine }
        val actives = arrayOfNulls<Document>(2)
        var focused = state?.activeView ?: 0
        val missing = mutableListOf<String>()
        // Files of a provider that didn't answer once are not waited for again and again.
        val silent = mutableSetOf<String?>()
        for ((view, list, activeIndex) in listOf(
            Triple(0, state?.documents.orEmpty(), state?.activeIndex), Triple(1, state?.subDocuments.orEmpty(), state?.subActiveIndex),
        )) {
            for ((index, entry) in list.withIndex()) {
                val uri = Uri.parse(entry.path)
                val document = panes[0].tabs.items.firstOrNull { view == 1 && it.twin == null && it.uri == uri }?.let { clone(it, 1) }
                    ?: reopen(uri, view, silent)
                if (document == null) {
                    // Not worth a message when its unsaved text comes back below.
                    if (texts.none { it.uri == entry.path }) missing += recent.files.firstOrNull { it.uri == entry.path }?.name ?: nameOf(uri)
                    continue
                }
                entry.language?.let(data.catalog::language)?.let(document::chooseLanguage)
                if (!document.isClone) document.bookmarks = entry.bookmarks
                document.restoreViewport(entry.caretPosition, entry.firstVisibleLine)
                if (index == activeIndex) actives[view] = document
            }
        }
        val putAside = mutableListOf<String>()
        for (entry in texts.sortedWith(compareBy({ it.view }, { it.position }))) {
            val text = try {
                withContext(io) { unsaved.text(entry) }
            } catch (_: IOException) {
                null
            } catch (_: OutOfMemoryError) {
                null
            }
            if (text == null) {
                withContext(io) { recover(listOf(entry)) }
                putAside += recoveredName(entry)
                continue
            }
            val view = if (entry.view == 1) 1 else 0
            val uri = entry.uri?.let(Uri::parse)
            val target = uri?.let { address -> openDocuments.firstOrNull { it.uri == address && it.restoredFrom == null } } ?: run {
                val document = Document(context, entry.untitledNumber.coerceAtLeast(1), data.catalog, look)
                nextNumber = maxOf(nextNumber, document.untitledNumber + 1)
                // The file is gone or can't be read now: its text is still the user's.
                if (uri != null) document.adoptUnreadable(uri, entry.name ?: nameOf(uri))
                add(document, view)
                // Among the tabs that came back; the start's own "new 1" is still in front of them.
                val place = entry.position + panes[view].tabs.items.count { it in untouched }
                panes[view].tabs = panes[view].tabs.move(panes[view].tabs.items.lastIndex, place)
                document
            }
            try {
                target.restoreUnsaved(text, entry)
            } catch (_: OutOfMemoryError) {
                withContext(io) { recover(listOf(entry)) }
                putAside += recoveredName(entry)
                discard(target)
                continue
            }
            if (entry.isActive) {
                actives[view] = target
                if (entry.hasFocus) focused = view
            }
        }
        // The "new 1" every start begins with, now that there is something to show.
        for (document in untouched) {
            if (allDocuments.size == 1 || !document.isPristine) continue
            val (view, index) = locate(document) ?: continue
            panes[view].tabs = panes[view].tabs.remove(index)
            document.close()
        }
        normalize()
        for (document in actives) {
            val (view, index) = document?.let(::locate) ?: continue
            panes[view].tabs = panes[view].tabs.select(index)
        }
        activeView = if (focused == 1 && isSplit) 1 else 0
        if (missing.isNotEmpty()) showStatus(context.resources.getQuantityString(R.plurals.not_reopened, missing.size, missing.size, missing.first()))
        if (putAside.isNotEmpty()) {
            showMessage(context.getString(R.string.recovered_text), context.getString(R.string.put_aside, putAside.joinToString("”, “")))
        }
    }

    private suspend fun nameOf(uri: Uri): String = try {
        Patience(Patience.SHORT).run(io) { files.name(uri) }
    } catch (_: StalledException) {
        uri.lastPathSegment.orEmpty()
    }

    private suspend fun reopen(uri: Uri, view: Int, silent: MutableSet<String?>): Document? {
        if (uri.authority in silent) return null
        val patience = Patience(Patience.SHORT)
        val loaded = load(uri, patience) as? Loading.Done
        if (loaded == null) {
            if (patience.isOver) silent += uri.authority
            return null
        }
        val document = forFile()
        try {
            document.show(loaded.text, uri, loaded.name, loaded.disk, loaded.digest)
        } catch (_: OutOfMemoryError) {
            document.close()
            return null
        }
        add(document, view)
        return document
    }

    private fun entries(pane: DocumentPane): Pair<List<SessionState.Document>, Int> {
        val entries = pane.tabs.items.mapNotNull { document -> document.sessionEntry?.let { document to it } }
        return entries.map { it.second } to entries.indexOfFirst { it.first === pane.tabs.active }.coerceAtLeast(0)
    }

    fun saveSession() {
        if (isRestoring || isReleased || keepsNothing) return
        val (main, mainActive) = entries(panes[0])
        val (other, otherActive) = entries(panes[1])
        val state = SessionState(
            documents = main, activeIndex = mainActive, subDocuments = other, subActiveIndex = otherActive,
            activeView = if (other.isEmpty()) 0 else activeView,
        )
        val number = ++revision
        scope.launch(io) { writeSession(number, state) }
        keepUnsaved()
    }

    private val sessionLock = Any()
    private var sessionRevision = 0L

    private fun writeSession(number: Long, state: SessionState) = synchronized(sessionLock) {
        if (number < sessionRevision) return@synchronized
        sessionRevision = number
        try {
            sessionFile.writeAtomically(state.encoded().toByteArray())
        } catch (_: IOException) {
            // The next change writes it again.
        }
    }

    /**
     * Brings the kept texts up to date. [ifDue]: the timer's call, which leaves some time between two
     * writes of a large text, so that typing in it stays smooth. [now]: the app leaves the screen and may
     * be ended at any moment, so it waits for the disk.
     */
    fun keepUnsaved(ifDue: Boolean = false, now: Boolean = false) {
        if (isRestoring || isReleased || keepsNothing) return
        val started = System.nanoTime()
        if (ifDue && started < keepAfter) return
        val documents = mutableMapOf<String, Document>()
        val list = panes.flatMapIndexed { view, pane ->
            // A clone's original stands for both: they share the text.
            pane.tabs.items.withIndex().filter { !it.value.isClone && it.value.isModified }.map { (position, document) ->
                documents[document.unsavedId] = document
                UnsavedDocument(
                    id = document.unsavedId, uri = document.uri?.toString(), name = document.uri?.let { document.name },
                    untitledNumber = document.untitledNumber, encoding = document.format.encoding.statusName, lineEnding = document.lineEnding.eolMode,
                    language = document.language.name, caretPosition = document.caret, firstVisibleLine = document.firstVisibleLine, view = view,
                    position = position, isActive = pane.tabs.activeIndex == position, hasFocus = view == activeView, disk = document.disk,
                )
            }
        }
        val stale = documents.filterValues { it.keptEdits != it.edits }
        if (stale.isEmpty() && list == kept) return
        // One copy of the texts at a time: the timer calls again.
        if (isKeeping && !now) return
        val edits = stale.mapValues { it.value.edits }
        val texts = try {
            stale.mapValues { it.value.view.utf8() }
        } catch (_: OutOfMemoryError) {
            keepAfter = System.nanoTime() + RETRY_TIME
            return
        }
        keepAfter = started + (System.nanoTime() - started) * 40 + 1_000_000_000
        val number = ++revision
        fun done(saved: Boolean?) {
            if (saved == null) return // a later state is on disk
            if (!saved) {
                keepAfter = System.nanoTime() + RETRY_TIME
                return
            }
            stale.forEach { (id, document) -> document.keptEdits = edits.getValue(id) }
            if (number > keptAt) {
                keptAt = number
                kept = list
            }
        }
        if (now) return done(unsaved.save(number, list, texts))
        isKeeping = true
        scope.launch {
            try {
                done(withContext(io) { unsaved.save(number, list, texts) })
            } finally {
                isKeeping = false
            }
        }
    }

    /** The app leaves the screen: Android may end it without another word. */
    fun onLeave() {
        if (isRestoring) return
        openDocuments.forEach { it.view.finishComposing() }
        saveSession()
        keepUnsaved(now = true)
        finishRestoring()
    }

    /** Work that must not be cut off, such as a save, may end after this. */
    private var isReleased = false

    fun release() {
        isReleased = true
        features.forEach(Feature::release)
        allDocuments.forEach(Document::close)
        questions.clear()
    }

    /** [session]'s files count as used: one that can't be read now, with its provider offline, may be back tomorrow. */
    private fun releaseUnusedAccess(session: SessionState?) {
        scope.launch {
            fileWork.withLock {
                val last = (session?.documents.orEmpty() + session?.subDocuments.orEmpty()).map { it.path }
                val used = (allDocuments.mapNotNull { it.uri?.toString() } + recent.files.map { it.uri } + last).toSet()
                withContext(io) { files.releaseAccess { it in used || it in opened } }
            }
        }
    }

    // endregion
    // region Recovered texts

    /** Texts that belong to no tab: kept back when the last files were not reopened, or left by a save that was cut off. */
    private val recovered = File(folder, "Recovered")

    private fun recover(texts: List<UnsavedDocument>) = texts.forEach { unsaved.move(it, unusedFile(recovered, recoveredName(it))) }

    private fun recoveredName(document: UnsavedDocument) =
        document.name ?: "${context.getString(R.string.untitled, document.untitledNumber)}.txt"

    fun recoveredTexts(): List<File> = recovered.listFiles().orEmpty().filter { it.isFile && !it.isHidden }.sortedBy { it.name } + files.leftoverCopies()

    /** Opens a recovered text as an unsaved document; its file goes once the text is kept with the others. */
    suspend fun openRecovered(file: File) {
        val text = try {
            withContext(io) { TextFile.decode(file.readBytes(), Uchardet) }
        } catch (_: IOException) {
            return showMessage(context.getString(R.string.error_open_title), context.getString(R.string.error_open_failed, file.name))
        } catch (_: TooLargeException) {
            return showMessage(context.getString(R.string.error_open_title), context.getString(R.string.error_open_failed, file.name))
        } catch (_: OutOfMemoryError) {
            return showMessage(context.getString(R.string.error_open_title), context.getString(R.string.error_no_memory, file.name))
        }
        val document = newDocument()
        try {
            document.showUnsaved(text.utf8)
        } catch (_: OutOfMemoryError) {
            discard(document)
            return showMessage(context.getString(R.string.error_open_title), context.getString(R.string.error_no_memory, file.name))
        }
        keepUnsaved(now = true)
        if (document.keptEdits == document.edits) withContext(io) { file.delete() }
        // A copy of a cut-off save has a folder of its own; one with more in it stays.
        if (file.parentFile != recovered) withContext(io) { file.parentFile?.delete() }
    }

    // endregion

    companion object {
        /** In the cache folder: the only place shared documents are lent from. */
        const val SHARE_FOLDER = "share"
        private const val STATUS_TIME = 4_000L
        private const val SETTLE_TIME = 3_000L

        /** After a failed write of the kept texts, in nanoseconds. */
        private const val RETRY_TIME = 30_000_000_000L

        private fun digest(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

        /** [name] in [folder], or "name (2)", "name (3)" ... when there is such a file; never outside the folder. */
        fun unusedFile(folder: File, name: String): File {
            val safe = safeName(name)
            val stem = safe.substringBeforeLast('.')
            val extension = safe.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
            return generateSequence(1) { it + 1 }.map { File(folder, if (it == 1) safe else "$stem ($it)$extension") }.first { !it.exists() }
        }
    }
}
