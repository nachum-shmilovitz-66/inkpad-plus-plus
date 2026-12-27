package app.inkpad.search

import app.inkpad.app.OpenDocument
import app.inkpad.app.Workbench
import app.inkpad.core.TextEncoding
import app.inkpad.core.TextFile
import app.inkpad.core.TooLargeException
import app.inkpad.core.UnrepresentableException
import app.inkpad.engine.ScintillaView
import app.inkpad.engine.Uchardet
import app.inkpad.files.SaveException
import app.inkpad.generated.Sci
import java.io.IOException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

/**
 * One Find in Files / Replace in Files run. An open document is searched in its editor (unsaved edits
 * included) and saved after a replace; other files are read, searched in an editor of the job's own and
 * written back in their own encoding. Start it on the main thread.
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
    private val isCancelled: () -> Boolean = { false },
) {
    sealed interface Outcome {
        /** The expression takes too long for these files: they were not searched to their end, and nothing in them is replaced. */
        val givenUp: List<String> get() = emptyList()

        data class Found(val block: SearchResultsBlock, override val givenUp: List<String> = emptyList()) : Outcome

        /**
         * [failed] could not be written and are as before; [damaged] were partly written; [unsaved] are
         * open and hold the replacements but are not saved.
         */
        data class Replaced(
            val count: Int, val failed: List<String>, val damaged: List<String>, val unsaved: List<String>,
            override val givenUp: List<String> = emptyList(),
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

    private class Loaded(val utf8: ByteArray, val encoding: TextEncoding)

    suspend fun run(progress: (done: Int, total: Int, hits: Int) -> Unit = { _, _, _ -> }): Outcome {
        val scratch = ScintillaView(bench.context)
        try {
            scratch.ask(Sci.SCI_SETCODEPAGE, Sci.SC_CP_UTF8.toLong())
            scratch.ask(Sci.SCI_SETUNDOCOLLECTION, 0)
            for ((index, file) in files.withIndex()) {
                if (isCancelled()) break
                progress(index, files.size, hits)
                if (!process(file, scratch)) return Outcome.InvalidRegex
                yield()   // the screen and Cancel stay live
            }
        } finally {
            scratch.release()
        }
        return outcome()
    }

    private fun outcome(): Outcome {
        if (replacement != null) return Outcome.Replaced(replaced, failed, damaged, unsaved, givenUp)   // a cancelled run reports what it did
        val header = SearchResultsFormat.searchHeader(texts, text, hits, results.size, files.size, false, options)
        return Outcome.Found(SearchResultsBlock(header, results, hits), givenUp)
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
        if (open == null || !open.view.takesInput) {
            loaded = load(file) ?: return true   // unreadable or too large: skipped, as in upstream
            open = openDocument(id)              // it may have been opened meanwhile
        }
        if (open != null && !open.view.takesInput) {
            if (replacement != null) failed += path   // still being read or written
            open = null
            if (replacement != null) return true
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

        if (engine.isReadOnly || (open == null && !file.entry.isWritable)) return true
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
            if (!save(open)) unsaved += path
        } else {
            val encoding = loaded?.encoding ?: return true
            if (!write(id, path, editor.utf8(), encoding)) return true
        }
        replaced += count
        hits += count
        return true
    }

    private suspend fun load(file: FoundFile): Loaded? {
        if ((file.entry.size ?: 0) > TextFile.MAXIMUM_OPEN_SIZE) return null
        return withContext(bench.io) {
            try {
                val decoded = TextFile.decode(tree.read(file.entry.id), Uchardet)
                Loaded(decoded.utf8, decoded.encoding)
            } catch (_: IOException) {
                null
            } catch (_: TooLargeException) {
                null
            } catch (_: OutOfMemoryError) {
                null
            }
        }
    }

    /** Writes in the file's own encoding (BOM included). Once started it is not cancelled. */
    private suspend fun write(id: String, path: String, utf8: ByteArray, encoding: TextEncoding): Boolean {
        val result = withContext(bench.io + NonCancellable) {
            try {
                tree.write(id, TextFile.encode(utf8, encoding))
                null
            } catch (e: SaveException) {
                if (e.restored) failed else damaged
            } catch (_: IOException) {
                failed
            } catch (_: UnrepresentableException) {
                failed
            } catch (_: OutOfMemoryError) {
                failed
            }
        }
        result?.add(path)
        return result == null
    }
}
