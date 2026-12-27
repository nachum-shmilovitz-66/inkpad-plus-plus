package app.inkpad.search

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.inkpad.R
import app.inkpad.app.OpenDocument
import app.inkpad.app.Workbench
import app.inkpad.app.bool
import app.inkpad.app.int
import app.inkpad.app.list
import app.inkpad.app.setList
import app.inkpad.engine.MarkIndicator
import app.inkpad.engine.ScintillaView
import app.inkpad.files.Patience
import app.inkpad.files.StalledException
import app.inkpad.generated.Sci
import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

/**
 * upstream's Find / Replace dialog, without its controls: Find, Replace, Find in Files and Mark with the
 * options, search modes, status messages, histories and macro steps of the other platforms (the shared
 * FindReplaceCore). The settings it reads from [Workbench.values] carry the desktop's preference names.
 * Main thread only.
 */
class FindReplaceModel(
    private val bench: Workbench,
    private val texts: ResultsTexts,
    /** Where Find All's results go: the Search results panel. */
    private val results: (SearchResultsBlock) -> Unit,
    /** The folder a remembered address names; null when it names none. */
    private val treeFor: (String) -> FileTree?,
    private val folderName: (String) -> String,
    private val save: suspend (OpenDocument) -> Boolean,
    private val clipboard: SearchClipboard,
) {
    enum class Tab { FIND, REPLACE, FIND_IN_FILES, MARK }

    var tab by mutableStateOf(Tab.FIND)
    var isShown by mutableStateOf(false)

    /** Whether the options and further commands are open; closed keeps the editor visible above the keyboard. */
    var isExpanded by mutableStateOf(false)

    /** Goes up when the Find what field should take the focus. */
    var focusRequests by mutableIntStateOf(0)

    var findText by mutableStateOf("")
    var replaceText by mutableStateOf("")
    var filters by mutableStateOf("")

    /** Find in Files' folder, as the address of its tree; empty when none is chosen. */
    var directory by mutableStateOf(bench.values[DIRECTORY_KEY].orEmpty())

    var options by mutableStateOf(savedOptions())
        private set
    var findHistory by mutableStateOf(FindHistory(bench.values.list(FIND_HISTORY_KEY)))
        private set
    var replaceHistory by mutableStateOf(FindHistory(bench.values.list(REPLACE_HISTORY_KEY)))
        private set
    var filterHistory by mutableStateOf(FindHistory(bench.values.list(FILTER_HISTORY_KEY)))
        private set
    var directoryHistory by mutableStateOf(FindHistory(bench.values.list(DIRECTORY_HISTORY_KEY)))
        private set
    var status by mutableStateOf<SearchStatus?>(null)
        private set
    var hint by mutableStateOf<Phrase?>(null)
        private set

    /** Whether In selection can be ticked: the active editor has a usable selection. */
    var isInSelectionUsable by mutableStateOf(true)
        private set

    /** A Find in Files run is going on. */
    var isRunning by mutableStateOf(false)
        private set
    private var cancelled = Job()

    /** Runs a search of the panel, after a macro being recorded has taken it down. */
    var record: (step: SearchMacroStep, run: () -> Unit) -> Unit = { _, run -> run() }

    private fun savedOptions(): SearchOptions {
        val saved = bench.values[OPTIONS_KEY] ?: return SearchOptions()
        return try {
            json.decodeFromString<SearchOptions>(saved).copy(inSelection = false)
        } catch (_: IllegalArgumentException) {
            SearchOptions()
        }
    }

    fun change(change: (SearchOptions) -> SearchOptions) {
        options = change(options)
        bench.values[OPTIONS_KEY] = json.encodeToString(options)
    }

    private val editor: ScintillaView? get() = bench.active.view.takeIf { !it.isReleased }

    // region Opening

    /** Search › Find… / Replace… / Find in Files… / Mark…: Find what takes the selection or the word at the caret. */
    fun show(tab: Tab) {
        seedFromSelection()
        this.tab = tab
        isExpanded = tab == Tab.FIND_IN_FILES || tab == Tab.MARK
        updateSelectionDependentControls(autoCheck = true)
        present()
    }

    private fun present() {
        isShown = true
        focusRequests++
    }

    fun close() {
        isShown = false
        bench.active.view.requestFocus()
    }

    private fun seedFromSelection() {
        if (!bench.values.bool("fillFindWithSelection", true)) return
        val editor = editor ?: return
        val text = seedText(editor, bench.values.int("fillFindMaxCharacters", SEED_LENGTH_LIMIT), bench.values.bool("selectWordUnderCaret", true))
        if (text != null) findText = text
    }

    // endregion
    // region Commands

    /** The dialog's fields as they are now, for [operation]. */
    fun step(operation: SearchMacroStep.Operation) = SearchMacroStep(operation, findText, replaceText, options, directory, filters)

    /** A button of the panel: the operation is recorded for macros, then run. */
    fun run(operation: SearchMacroStep.Operation) {
        val step = step(operation)
        record(step) { execute(step) }
    }

    /**
     * Playback of a recorded operation with the fields it was recorded with; [done] runs when it has finished, with
     * false when it was cancelled or given up. Finding nothing is no failure, as in upstream.
     */
    fun perform(step: SearchMacroStep, done: (Boolean) -> Unit = {}) = execute(step, done)

    private fun execute(step: SearchMacroStep, done: (Boolean) -> Unit = {}) {
        isGivenUp = false
        val work: () -> Unit = when (step.operation) {
            SearchMacroStep.Operation.FIND_NEXT -> ({ findNext(step = step) })
            SearchMacroStep.Operation.FIND_PREVIOUS -> ({ findNext(reversed = true, step = step) })
            SearchMacroStep.Operation.REPLACE -> ({ replace(step) })
            SearchMacroStep.Operation.REPLACE_ALL -> ({ replaceAll(step) })
            SearchMacroStep.Operation.COUNT -> ({ count(step) })
            SearchMacroStep.Operation.MARK_ALL -> ({ markAll(step) })
            SearchMacroStep.Operation.CLEAR_MARKS -> ({ clearMarks(step) })
            SearchMacroStep.Operation.FIND_ALL_IN_CURRENT -> ({ findAll(false, step) })
            SearchMacroStep.Operation.FIND_ALL_IN_OPENED -> ({ findAll(true, step) })
            SearchMacroStep.Operation.REPLACE_ALL_IN_OPENED -> return replaceAllInOpened(step, done)
            SearchMacroStep.Operation.FIND_IN_FILES -> return findInFiles(false, step, done)
            SearchMacroStep.Operation.REPLACE_IN_FILES -> return findInFiles(true, step, done)
        }
        done(bench.commands.inMemory { work().let { !isGivenUp } })
    }

    /** Return in a field, or the keyboard's Search key: the tab's main command; Shift searches backward. */
    fun enterPressed(reversed: Boolean = false) = run(
        when (tab) {
            Tab.FIND_IN_FILES -> SearchMacroStep.Operation.FIND_IN_FILES
            Tab.MARK -> SearchMacroStep.Operation.MARK_ALL
            else -> if (reversed) SearchMacroStep.Operation.FIND_PREVIOUS else SearchMacroStep.Operation.FIND_NEXT
        },
    )

    fun findNext(reversed: Boolean = false, step: SearchMacroStep = step(SearchMacroStep.Operation.FIND_NEXT)) {
        val editor = editor ?: return
        val text = step.findText
        if (text.isEmpty()) return show(Tab.FIND)
        var opts = step.options
        if (reversed) {
            if (opts.mode == SearchMode.REGEX) return report(SearchMessages.regexBackward)
            opts = opts.copy(backward = !opts.backward)
        }
        val outcome = SearchEngine(editor).findNext(text, opts)
        remember(text)
        when (outcome) {
            is SearchEngine.Outcome.Found -> report(
                if (!outcome.wrapped) null else if (opts.effectiveBackward) SearchMessages.topReached else SearchMessages.endReached,
            )
            SearchEngine.Outcome.NotFound -> report(SearchMessages.cantFind(text, findScope(opts)), SearchMessages.hint(opts))
            SearchEngine.Outcome.InvalidRegex -> reportInvalidRegex()
            SearchEngine.Outcome.TooComplex -> reportGivenUp()
        }
    }

    private fun replace(step: SearchMacroStep) {
        val editor = editor ?: return
        val text = step.findText
        if (text.isEmpty()) return
        remember(text, step.replaceText)
        val opts = step.options
        val outcome = SearchEngine(editor).replace(text, step.replaceText, opts, bench.values.bool("replaceStopsWithoutFindingNext", false))
        when (outcome) {
            SearchEngine.ReplaceOutcome.ReplacedOnly -> report(SearchMessages.replacedOnly)
            SearchEngine.ReplaceOutcome.ReadOnly -> report(SearchMessages.replaceReadOnly)
            SearchEngine.ReplaceOutcome.InvalidRegex -> reportInvalidRegex()
            SearchEngine.ReplaceOutcome.TooComplex -> reportGivenUp()
            SearchEngine.ReplaceOutcome.NotFound -> report(SearchMessages.replaceNotFound(findScope(opts)), SearchMessages.hint(opts))
            is SearchEngine.ReplaceOutcome.FoundOnly -> report(null)
            is SearchEngine.ReplaceOutcome.Replaced -> when (val next = outcome.next) {
                is SearchEngine.Outcome.Found -> report(
                    if (!next.wrapped) SearchMessages.replacedNextFound
                    else if (opts.effectiveBackward) SearchMessages.replaceTopReached else SearchMessages.replaceEndReached,
                )
                SearchEngine.Outcome.NotFound -> report(SearchMessages.replacedNoMore)
                SearchEngine.Outcome.InvalidRegex -> reportInvalidRegex()
                SearchEngine.Outcome.TooComplex -> reportGivenUp()
            }
        }
    }

    private fun replaceAll(step: SearchMacroStep) {
        val editor = editor ?: return
        if (step.findText.isEmpty()) return
        remember(step.findText, step.replaceText)
        when (val outcome = SearchEngine(editor).replaceAll(step.findText, step.replaceText, step.options)) {
            SearchEngine.AllOutcome.ReadOnly -> report(SearchMessages.replaceAllReadOnly)
            SearchEngine.AllOutcome.InvalidRegex -> reportInvalidRegex()
            SearchEngine.AllOutcome.TooComplex -> reportReplaceGivenUp()
            is SearchEngine.AllOutcome.Done -> report(SearchMessages.replacedAll(outcome.count, outcome.scope))
        }
        updateSelectionDependentControls(autoCheck = false)
    }

    private fun count(step: SearchMacroStep) {
        val editor = editor ?: return
        if (step.findText.isEmpty()) return
        remember(step.findText)
        when (val outcome = SearchEngine(editor).count(step.findText, step.options)) {
            SearchEngine.AllOutcome.InvalidRegex -> reportInvalidRegex()
            SearchEngine.AllOutcome.TooComplex -> reportGivenUp()
            SearchEngine.AllOutcome.ReadOnly -> {}
            is SearchEngine.AllOutcome.Done -> report(
                SearchMessages.count(outcome.count, outcome.scope), if (outcome.count == 0) SearchMessages.hint(step.options) else null,
            )
        }
    }

    /** Find All in Current Document / in All Opened Documents: the hits go to the Search results panel. */
    private fun findAll(inOpenedDocuments: Boolean, step: SearchMacroStep) {
        val text = step.findText
        if (text.isEmpty()) return
        val documents = (if (inOpenedDocuments) bench.openDocuments else listOf(bench.active))
            .filter { !it.view.isReleased }
        if (documents.isEmpty()) return
        remember(text)
        val opts = if (inOpenedDocuments) step.options.copy(inSelection = false) else step.options
        val files = ArrayList<SearchResultsFile>()
        var total = 0
        for (document in documents) {
            val address = document.uri?.toString()
            when (val outcome = SearchEngine(document.view).findAll(text, opts, document.name, address, texts)) {
                SearchEngine.FindAllOutcome.InvalidRegex -> return reportInvalidRegex()
                SearchEngine.FindAllOutcome.TooComplex -> return reportGivenUp()
                is SearchEngine.FindAllOutcome.Found -> if (outcome.hits.isNotEmpty()) {
                    val count = outcome.hits.sumOf { it.ranges.size }
                    files += SearchResultsFile(document.name, address, texts.fileHeader(document.name, count), outcome.hits)
                    total += count
                }
            }
        }
        val limited = !inOpenedDocuments && isLimitedToSelection(documents[0].view, opts)
        val header = SearchResultsFormat.searchHeader(texts, text, total, files.size, documents.size, limited, opts)
        report(null)
        results(SearchResultsBlock(header, files, total))
        if (total > 0 && !bench.values.bool("findDialogStaysOpen", false)) close()
    }

    private fun isLimitedToSelection(editor: ScintillaView, opts: SearchOptions): Boolean =
        opts.inSelection && SearchEngine(editor).hasUsableSelection && !(editor.selectionStart == 0L && editor.selectionEnd == editor.length)

    private fun replaceAllInOpened(step: SearchMacroStep, done: (Boolean) -> Unit) {
        if (step.findText.isEmpty()) return done(true)
        val ask = bench.values.bool("confirmReplaceInAllOpened", true)
        confirmed(ask, Phrase.of(R.string.search_confirm_opened), R.string.search_replace_all, { done(false) }) {
            remember(step.findText, step.replaceText)
            done(bench.commands.inMemory { replaceInEach(step) })
        }
    }

    /** False when the search was given up in one of the documents. */
    private fun replaceInEach(step: SearchMacroStep): Boolean {
        val opts = step.options.copy(inSelection = false, wrapAround = true)
        var total = 0
        val givenUp = ArrayList<String>()
        for (document in bench.openDocuments) {
            val view = document.view
            if (view.isReleased) continue
            when (val outcome = SearchEngine(view).replaceAll(step.findText, step.replaceText, opts)) {
                SearchEngine.AllOutcome.InvalidRegex -> {
                    reportInvalidRegex()
                    return true
                }
                SearchEngine.AllOutcome.TooComplex -> givenUp += document.name
                is SearchEngine.AllOutcome.Done -> total += outcome.count
                SearchEngine.AllOutcome.ReadOnly -> {}
            }
        }
        if (total == 0 && givenUp.isNotEmpty()) {
            reportReplaceGivenUp()
        } else {
            report(SearchMessages.replacedInOpenedFiles(total))
            showProblems(R.string.search_not_replaced to givenUp)
        }
        return givenUp.isEmpty()
    }

    /** Asks first when [ask]; [no] runs when the user says no. The safest answer is last. */
    private fun confirmed(ask: Boolean, question: Phrase, yes: Int, no: () -> Unit, action: () -> Unit) {
        if (!ask) return action()
        val context = bench.context
        bench.ask(
            context.getString(R.string.search_are_you_sure), context.resolve(question),
            listOf(context.getString(yes), context.getString(R.string.cancel)),
        ) { if (it == 0) action() else no() }
    }

    private fun markAll(step: SearchMacroStep) {
        val editor = editor ?: return
        if (step.findText.isEmpty()) return
        remember(step.findText)
        val opts = step.options
        when (val outcome = Marker(editor).markAll(step.findText, opts, opts.bookmarkLine, opts.purge)) {
            SearchEngine.AllOutcome.InvalidRegex -> reportInvalidRegex()
            SearchEngine.AllOutcome.TooComplex -> reportGivenUp()
            SearchEngine.AllOutcome.ReadOnly -> {}
            is SearchEngine.AllOutcome.Done -> report(
                SearchMessages.marked(outcome.count, outcome.scope), if (outcome.count == 0) SearchMessages.hint(opts) else null,
            )
        }
    }

    private fun clearMarks(step: SearchMacroStep) {
        val editor = editor ?: return
        Marker(editor).clearMarks(step.options.inSelection && SearchEngine(editor).hasUsableSelection, step.options.bookmarkLine)
        report(null)
    }

    fun copyMarkedText() {
        val editor = editor ?: return
        Marker(editor).markedText(listOf(MarkIndicator.FIND_MARK))?.let(clipboard::copy)
    }

    /** Use Selection for Find: the selection becomes Find what. */
    fun useSelectionForFind() {
        findText = editor?.let { seedText(it) } ?: return bench.beep()
    }

    /** Select and Find Next / Previous: the selection or word, in Normal mode with the dialog's case, word and wrap options. */
    fun selectAndFindNext(reversed: Boolean) {
        val editor = editor ?: return
        val text = seedText(editor) ?: return bench.beep()
        findText = text
        val opts = options.copy(mode = SearchMode.NORMAL, backward = reversed)
        val outcome = SearchEngine(editor).findNext(text, opts)
        remember(text)
        if (outcome == SearchEngine.Outcome.TooComplex) return reportGivenUp()
        report(
            if (outcome !is SearchEngine.Outcome.Found) SearchMessages.cantFind(text, findScope(opts))
            else if (!outcome.wrapped) null else if (reversed) SearchMessages.topReached else SearchMessages.endReached,
        )
    }

    // endregion
    // region Find in Files

    fun cancelFindInFiles() = cancelled.cancel()

    /** Find All / Replace in Files: every file under the folder that matches Filters. */
    private fun findInFiles(replacing: Boolean, step: SearchMacroStep, done: (Boolean) -> Unit) {
        if (isRunning) return done(false)
        val folder = step.directory
        val tree = folder.takeIf { it.isNotEmpty() }?.let(treeFor)
        if (tree == null) {
            report(SearchStatus(SearchStatusKind.WARNING, Phrase.of(R.string.search_choose_folder_first)))
            bench.beep()
            present()
            isExpanded = true
            return done(false)
        }
        val filter = FileFilter(step.filters)
        if (step.filters == filters) filters = filter.text
        val name = folderName(folder)
        val question = Phrase.of(R.string.search_confirm_files, name, filter.text)
        confirmed(replacing, question, R.string.search_replace, { done(false) }) { start(tree, name, filter, replacing, step, done) }
    }

    private fun start(tree: FileTree, name: String, filter: FileFilter, replacing: Boolean, step: SearchMacroStep, done: (Boolean) -> Unit) {
        if (isRunning) return done(false)
        remember(step.findText, step.replaceText.takeIf { replacing })
        filterHistory = filterHistory.adding(filter.text)
        directoryHistory = directoryHistory.adding(step.directory)
        bench.values.setList(FILTER_HISTORY_KEY, filterHistory.saved)
        bench.values.setList(DIRECTORY_HISTORY_KEY, directoryHistory.saved)
        bench.values[DIRECTORY_KEY] = step.directory
        val opts = step.options
        val cancel = Job()
        cancelled = cancel
        isRunning = true
        report(SearchStatus(SearchStatusKind.MESSAGE, Phrase.of(R.string.search_reading, name)))
        bench.scope.launch {
            var isDone = false
            try {
                val files = waitUnless(cancel, bench.scope) {
                    Patience().run(bench.io) { patience ->
                        FileCollector.files(tree, filter, opts.inAllSubfolders, opts.inHiddenFolders) {
                            patience.step()
                            !cancel.isActive
                        }
                    }
                }?.getOrThrow()
                if (files == null) return@launch report(null)
                val job = FindInFilesJob(
                    bench, tree, name, files, step.findText, step.replaceText.takeIf { replacing }, opts, texts, save, cancel,
                )
                val running = if (replacing) R.string.search_replacing else R.string.search_searching
                val outcome = job.run { index, total, hits ->
                    status = SearchStatus(SearchStatusKind.MESSAGE, Phrase.of(running, index, total, hits))
                }
                isDone = bench.commands.inMemory { finish(outcome).let { cancel.isActive && isComplete(outcome) } }
            } catch (_: StalledException) {
                report(SearchStatus(SearchStatusKind.NOT_FOUND, Phrase.of(R.string.search_folder_silent)))
            } catch (_: IOException) {
                report(SearchStatus(SearchStatusKind.NOT_FOUND, Phrase.of(R.string.search_folder_unreadable)))
            } finally {
                isRunning = false
                done(isDone)
            }
        }
    }

    private fun isComplete(outcome: FindInFilesJob.Outcome): Boolean = when (outcome) {
        FindInFilesJob.Outcome.InvalidRegex -> true
        is FindInFilesJob.Outcome.Found -> outcome.left.isEmpty
        is FindInFilesJob.Outcome.Replaced -> outcome.left.isEmpty
    }

    private fun finish(outcome: FindInFilesJob.Outcome) {
        when (outcome) {
            FindInFilesJob.Outcome.InvalidRegex -> reportInvalidRegex()
            is FindInFilesJob.Outcome.Found -> {
                report(null)
                results(outcome.block)
                if (outcome.block.hitCount > 0 && !bench.values.bool("findDialogStaysOpen", false)) close()
                showProblems(
                    R.string.search_not_searched to outcome.left.givenUp,
                    R.string.search_silent to outcome.left.silent,
                    isStopped = outcome.left.isStopped,
                )
            }
            is FindInFilesJob.Outcome.Replaced -> {
                report(SearchMessages.replacedInFiles(outcome.count))
                showProblems(
                    R.string.search_not_written to outcome.failed,
                    R.string.search_partly_written to outcome.damaged,
                    R.string.search_not_saved to outcome.unsaved,
                    R.string.search_not_replaced to outcome.left.givenUp,
                    R.string.search_write_silent to outcome.left.silent,
                    isStopped = outcome.left.isStopped,
                )
            }
        }
    }

    /** The files that could not be worked on, under what happened to them. */
    private fun showProblems(vararg problems: Pair<Int, List<String>>, isStopped: Boolean = false) {
        val context = bench.context
        val texts = problems.filter { it.second.isNotEmpty() }.map { (text, paths) -> context.getString(text, paths.joinToString("\n")) } +
            listOfNotNull(if (isStopped) context.getString(R.string.search_stopped_silent) else null)
        val text = texts.joinToString("\n\n")
        if (text.isNotEmpty()) bench.showMessage(context.getString(R.string.search_replace_problems), text)
    }

    // endregion
    // region State

    private fun findScope(opts: SearchOptions): SearchScope = when {
        opts.wrapAround -> SearchScope.ENTIRE_FILE
        opts.effectiveBackward -> SearchScope.START_TO_CARET
        else -> SearchScope.CARET_TO_END
    }

    private fun report(newStatus: SearchStatus?, newHint: Phrase? = null) {
        status = newStatus
        hint = newHint
        if (newStatus?.kind == SearchStatusKind.NOT_FOUND) bench.beep()
    }

    /** The current operation's search was given up: a macro stops there. */
    private var isGivenUp = false

    private fun reportGivenUp() {
        isGivenUp = true
        report(SearchMessages.tooComplex, Phrase.of(R.string.search_too_complex_hint))
    }

    private fun reportReplaceGivenUp() {
        isGivenUp = true
        report(SearchMessages.replaceAllTooComplex, Phrase.of(R.string.search_too_complex_hint))
    }

    private fun reportInvalidRegex() = report(SearchMessages.invalidRegex, Phrase.of(R.string.search_invalid_regex_hint))

    private fun remember(find: String, replace: String? = null) {
        findHistory = findHistory.adding(find)
        bench.values.setList(FIND_HISTORY_KEY, findHistory.saved)
        if (replace != null) {
            replaceHistory = replaceHistory.adding(replace)
            bench.values.setList(REPLACE_HISTORY_KEY, replaceHistory.saved)
        }
    }

    /** In selection is possible only with a selection; a long one ticks it when the panel opens. */
    fun updateSelectionDependentControls(autoCheck: Boolean) {
        val editor = editor ?: return
        val usable = SearchEngine(editor).hasUsableSelection
        isInSelectionUsable = usable
        if (!usable) {
            if (options.inSelection) change { it.copy(inSelection = false) }
        } else if (autoCheck) {
            val threshold = bench.values.int("inSelectionThreshold", SEED_LENGTH_LIMIT)
            if (threshold > 0 && editor.selectionEnd - editor.selectionStart >= threshold) change { it.copy(inSelection = true) }
        }
    }

    // endregion

    companion object {
        const val SEED_LENGTH_LIMIT = 1024

        private const val OPTIONS_KEY = "FindOptions"
        private const val FIND_HISTORY_KEY = "FindHistory"
        private const val REPLACE_HISTORY_KEY = "ReplaceHistory"
        private const val FILTER_HISTORY_KEY = "FindInFilesFilterHistory"
        private const val DIRECTORY_HISTORY_KEY = "FindInFilesDirectoryHistory"
        private const val DIRECTORY_KEY = "FindInFilesDirectory"

        private val json = Json { ignoreUnknownKeys = true }

        /** upstream's setSearchTextWithSettings: 1 to 1024 characters of selection, or the word at the caret, then selected. */
        fun seedText(editor: ScintillaView, maxCharacters: Int = SEED_LENGTH_LIMIT, selectWord: Boolean = true): String? {
            var start = editor.selectionStart
            var end = editor.selectionEnd
            if (start == end) {
                if (!selectWord) return null
                start = editor.ask(Sci.SCI_WORDSTARTPOSITION, start, 1)
                end = editor.ask(Sci.SCI_WORDENDPOSITION, end, 1)
                if (end <= start) return null
                editor.ask(Sci.SCI_SETSEL, start, end)
            }
            val limit = maxOf(maxCharacters, 1)
            // Nothing longer is used, and a huge selection is not copied out to find that out.
            if (end - start > limit * 4L) return null
            val text = editor.text(start, end)
            return text.takeIf { it.codePointCount(0, it.length) in 1..limit }
        }
    }
}
