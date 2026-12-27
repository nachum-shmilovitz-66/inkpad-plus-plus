package app.inkpad

import android.content.Context
import android.net.Uri
import app.inkpad.app.Feature
import app.inkpad.app.KeyValueStore
import app.inkpad.app.MemoryValues
import app.inkpad.app.OpenDocument
import app.inkpad.app.Workbench
import app.inkpad.commands.CommandRegistry
import app.inkpad.engine.EditorStyler
import app.inkpad.engine.ScintillaView
import app.inkpad.files.UpstreamData
import app.inkpad.generated.LanguageInfo
import app.inkpad.generated.Sci
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** A document that has no window around it, for testing a feature by itself. */
class TestDocument(host: EditorHost, override var name: String) : OpenDocument {
    override val view: ScintillaView = host.view
    override var uri: Uri? = null
    override var language: LanguageInfo = host.data.catalog.plainText
    override val isModified: Boolean get() = view.send(Sci.SCI_GETMODIFY) != 0L
    override var isReadOnly = false
        set(value) {
            field = value
            view.send(Sci.SCI_SETREADONLY, if (value) 1 else 0)
        }
    override val isClone = false
    var text: String
        get() = String(view.utf8(), Charsets.UTF_8)
        set(value) {
            view.setUtf8(value.toByteArray())
            view.send(Sci.SCI_EMPTYUNDOBUFFER)
            view.send(Sci.SCI_SETSAVEPOINT)
        }
}

/** The window of a feature under test: editors without a screen, and a record of what the feature asked for. */
class TestWorkbench : Workbench {
    override val context: Context = instrumentation.targetContext
    override val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    override val io: CoroutineDispatcher = Dispatchers.IO
    override val data = UpstreamData(context.assets)
    override val values: KeyValueStore = MemoryValues()
    override val folder = File(context.cacheDir, "test-${UUID.randomUUID()}").apply { mkdirs() }
    override val commands = CommandRegistry(context)

    val documents = mutableListOf<TestDocument>()
    override var active: OpenDocument = add("new 1")
    override val allDocuments: List<OpenDocument> get() = documents
    override val openDocuments: List<OpenDocument> get() = documents

    /** Hears the documents' notifications, as in the window. */
    var feature: Feature? = null

    val opened = mutableListOf<Uri>()
    val messages = mutableListOf<Pair<String, String>>()
    val statuses = mutableListOf<String>()
    var beeps = 0

    /** Answers [ask]; the last button by default. */
    var answer: (title: String, buttons: List<String>) -> Int = { _, buttons -> buttons.lastIndex }

    fun add(name: String, text: String = "", language: String = "normal"): TestDocument {
        val host = EditorHost()
        val document = TestDocument(host, name)
        document.language = host.data.catalog.language(language)!!
        host.style(language)
        document.text = text
        host.view.onNotification = { feature?.onNotification(document, it) }
        documents += document
        active = document
        return document
    }

    override fun focus(document: OpenDocument) {
        active = document
        feature?.onActiveDocument()
    }

    override fun open(uri: Uri, then: (OpenDocument?) -> Unit) {
        opened += uri
        then(documents.firstOrNull { it.uri == uri })
    }

    override fun showMessage(title: String, text: String) {
        messages += title to text
    }

    override fun ask(title: String, text: String, buttons: List<String>, answer: (Int) -> Unit) = answer(this.answer(title, buttons))

    override fun beep() {
        beeps++
    }

    override fun showStatus(text: String) {
        statuses += text
    }

    fun close() {
        scope.cancel()
        documents.forEach { it.view.release() }
        folder.deleteRecursively()
    }
}

/** Runs on the main thread with a window of its own. */
fun workbenchTest(work: TestWorkbench.() -> Unit) = onMain {
    val bench = TestWorkbench()
    try {
        bench.work()
    } finally {
        bench.close()
    }
}
