package app.inkpad.search

import app.inkpad.app.OpenDocument
import app.inkpad.app.Workbench
import app.inkpad.core.TextEncoding
import app.inkpad.core.TextFile
import app.inkpad.core.TooLargeException
import app.inkpad.core.UnrepresentableException
import app.inkpad.engine.ScintillaView
import app.inkpad.engine.Uchardet
import app.inkpad.files.Patience
import app.inkpad.files.SaveException
import app.inkpad.files.StalledException
import app.inkpad.files.documentKey
import app.inkpad.parquet.BytesSource
import app.inkpad.parquet.ParquetException
import app.inkpad.parquet.ParquetTable
import app.inkpad.generated.Sci
import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.yield

/**
 * One Find in Files / Replace in Files run. An open document is searched in its editor (unsaved edits
 * included) and saved after a replace; other files are read, searched in an editor of the job's own and
 * written back in their own encoding. Start it on the main thread. A file whose provider doesn't answer is left behind.
 */
class FindInFilesJob(
    private val bench: Workbench,
    private val tree: FileTree,
    private val folderName: String,
    private val files: List<FoundFile>,
    private val text: String,
    /** Null to find, else what the matches are replaced with. */
    private val replacement: String?,
    options: SearchOptions,
    private val texts: ResultsTexts,
    /** Saves an open document; false when it could not. */
    private val save: suspend (OpenDocument) -> Boolean,
    /** Its end is the user's Cancel. */
    private val cancelled: Job = Job(),
    /** How long the first silent file is waited for, and the ones after it, in milliseconds. */
    private val patience: Pair<Long, Long> = Patience.LIMIT to Patience.SHORT,
) {
    /** The files the run could not do. */
    data class LeftOut(
        /** The expression takes too long for these: they were not searched to their end, and nothing in them is replaced. */
        val givenUp: List<String>,
        /** The provider didn't answer. One that was being written may be only partly written. */
        val silent: List<String>,
        /** Too many silent ones in a row: the files after them were not tried. */
        val isStopped: Boolean,
    ) {
        val isEmpty: Boolean get() = givenUp.isEmpty() && silent.isEmpty()
    }

    sealed interface Outcome {
        data class Found(val block: SearchResultsBlock, val left: LeftOut) : Outcome

        /**
         * [failed] could not be written and are as before; [damaged] were partly written; [unsaved] are
         * open and hold the replacements but are not saved.
         */
        data class Replaced(
            val count: Int, val failed: List<String>, val damaged: List<String>, val unsaved: List<String>, val left: LeftOut,
        ) : Outcome
        data object InvalidRegex : Outcome
    }

    // Every file is searched whole.
    private val options = options.copy(inSelection = false, wrapAround = true)
    private val results = ArrayList<SearchResultsFile>()
    private var hits = 0
    private var replaced = 0
    private val failed = ArrayList<String>()
    private val damaged = ArrayList<String>()
    private val unsaved = ArrayList<String>()
    private val givenUp = ArrayList<String>()
    private val silent = ArrayList<String>()
    private var silentInARow = 0
    private var isStopped = false

    private class Loaded(val utf8: ByteArray, val encoding: TextEncoding, val isTable: Boolean)

    suspend fun run(progress: (done: Int, total: Int, hits: Int) -> Unit = { _, _, _ -> }): Outcome {
        val scratch = ScintillaView(bench.context)
        try {
            scratch.ask(Sci.SCI_SETCODEPAGE, Sci.SC_CP_UTF8.toLong())
            scratch.ask(Sci.SCI_SETUNDOCOLLECTION, 0)
            for ((index, file) in files.withIndex()) {
                isStopped = silentInARow == MOST_SILENT
                if (!cancelled.isActive || isStopped) break
                progress(index, files.size, hits)
                val before = silent.size
                try {
                    if (!process(file, scratch)) return Outcome.InvalidRegex
                } catch (_: OutOfMemoryError) {
                    if (replacement != null) failed += "$folderName/${file.path}"   // to be searched it is too large, as other files are
                }
                silentInARow = if (silent.size == before) 0 else silentInARow + 1
                yield()   // the screen and Cancel stay live
            }
        } finally {
            scratch.release()
        }
        return outcome()
    }

    private fun outcome(): Outcome {
        val left = LeftOut(givenUp, silent, isStopped)
        if (replacement != null) return Outcome.Replaced(replaced, failed, damaged, unsaved, left)   // a cancelled run reports what it did
        val header = SearchResultsFormat.searchHeader(texts, text, hits, results.size, files.size, false, options)
        return Outcome.Found(SearchResultsBlock(header, results, hits), left)
    }

    private fun openDocument(id: String): OpenDocument? =
        bench.openDocuments.firstOrNull { document -> document.uri?.let { tree.isSame(it, id) } == true }

    /** Unsaved changes in a document that may be this file under another app's address: the file is left alone. */
    private fun mayBeOpenElsewhere(name: String): Boolean = bench.openDocuments.any { document ->
        val uri = document.uri
        uri != null && document.isModified && document.name == name && !tree.canIdentify(uri)
    }

    /** False for an invalid regular expression. */
    private suspend fun process(file: FoundFile, scratch: ScintillaView): Boolean {
        val id = file.entry.id
        val path = "$folderName/${file.path}"
        var open = openDocument(id)
        var loaded: Loaded? = null
        if (open == null) {
            loaded = load(file, path) ?: return true   // unreadable or too large: skipped, as in upstream
            open = openDocument(id)                    // it may have been opened meanwhile
            if (!cancelled.isActive) return true
        }
        val editor = open?.view ?: scratch.also { it.setUtf8(loaded?.utf8 ?: return true) }
        val engine = SearchEngine(editor)

        if (replacement == null) {
            val address = (open?.uri ?: tree.uri(id)).toString()
            when (val outcome = engine.findAll(text, options, path, address, texts)) {
                SearchEngine.FindAllOutcome.InvalidRegex -> return false
                SearchEngine.FindAllOutcome.TooComplex -> givenUp += path
                is SearchEngine.FindAllOutcome.Found -> if (outcome.hits.isNotEmpty()) {
                    val count = outcome.hits.sumOf { it.ranges.size }
                    results += SearchResultsFile(path, address, texts.fileHeader(path, count), outcome.hits)
                    hits += count
                }
            }
            return true
        }

        // Found in the table's text, but never written into a Parquet file.
        if (engine.isReadOnly || loaded?.isTable == true || (open == null && !file.entry.isWritable)) return true
        if (open == null && mayBeOpenElsewhere(file.entry.name)) {
            failed += path
            return true
        }
        val count = when (val outcome = engine.replaceAll(text, replacement, options)) {
            SearchEngine.AllOutcome.InvalidRegex -> return false
            SearchEngine.AllOutcome.TooComplex -> {
                givenUp += path   // half replaced in the job's own editor, as before in an open one: neither is written
                return true
            }
            SearchEngine.AllOutcome.ReadOnly -> 0
            is SearchEngine.AllOutcome.Done -> outcome.count
        }
        if (count == 0) return true
        if (open != null) {
            if (waitUnless(cancelled, bench.scope, GRACE) { save(open) }?.getOrThrow() != true) unsaved += path
        } else {
            val encoding = loaded?.encoding ?: return true
            if (!write(id, path, editor.utf8(), encoding)) return true
        }
        replaced += count
        hits += count
        return true
    }

    /** Runs [work] on another app's file; null when it was cancelled or gave no answer, which [silent] then lists. */
    private suspend fun <T> ask(path: String, grace: Long, name: String? = null, work: (Patience) -> T): Result<T>? {
        val limit = if (silentInARow == 0) patience.first else patience.second
        val result = waitUnless(cancelled, bench.scope, grace) { Patience(limit).run(bench.io, name, work) }
        if (result?.exceptionOrNull() is StalledException) {
            silent += path
            return null
        }
        return result
    }

    private suspend fun load(file: FoundFile, path: String): Loaded? {
        if ((file.entry.size ?: 0) > TextFile.MAXIMUM_OPEN_SIZE) return null
        val result = ask(path, grace = 1) { patience ->
            val bytes = tree.read(file.entry.id, patience)
            patience.step()
            val table = ParquetTable.text(BytesSource(bytes), file.entry.name, step = patience::step)?.toByteArray()
            (table?.let(TextFile::table) ?: TextFile.decode(bytes, Uchardet)).let { Loaded(it.utf8, it.encoding, it.isTable) }
        } ?: return null
        return when (val problem = result.exceptionOrNull()) {
            null -> result.getOrNull()
            is IOException, is TooLargeException, is ParquetException, is OutOfMemoryError -> null
            else -> throw problem
        }
    }

    /** Writes in the file's own encoding (BOM included). Once started it goes on to its end, also when nobody waits for it any more. */
    private suspend fun write(id: String, path: String, utf8: ByteArray, encoding: TextEncoding): Boolean {
        val before = silent.size
        // The name a save by the window has: never two writes of one file at a time.
        val result = ask(path, GRACE, "write ${tree.uri(id).documentKey}") { tree.write(id, TextFile.encode(utf8, encoding), it) }
        if (result == null) {
            if (silent.size == before) silent += path   // cancelled: nobody knows how it ends
            return false
        }
        when (val problem = result.exceptionOrNull()) {
            null -> return true
            is SaveException -> if (problem.restored) failed += path else damaged += path
            is IOException, is UnrepresentableException, is OutOfMemoryError -> failed += path
            else -> throw problem
        }
        return false
    }

    private companion object {
        const val MOST_SILENT = 3

        /** What a write that has begun gets after Cancel, in milliseconds. */
        const val GRACE = 1_000L
    }
}
