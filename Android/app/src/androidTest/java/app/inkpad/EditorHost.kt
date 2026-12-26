package app.inkpad

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.test.platform.app.InstrumentationRegistry
import app.inkpad.engine.EditorStyler
import app.inkpad.engine.ScintillaView
import app.inkpad.files.UpstreamData
import app.inkpad.generated.Sci
import java.util.concurrent.FutureTask

val instrumentation get() = InstrumentationRegistry.getInstrumentation()

/** Runs on the main thread, where the engine lives, and hands back the result or the failure. */
fun <T> onMain(work: () -> T): T {
    val task = FutureTask(work)
    instrumentation.runOnMainSync(task)
    return try {
        task.get()
    } catch (e: java.util.concurrent.ExecutionException) {
        throw e.cause ?: e
    }
}

/** An editor of a phone's size that no window holds. */
class EditorHost {
    val data = UpstreamData(instrumentation.targetContext.assets)
    val view = ScintillaView(instrumentation.targetContext)
    val styler = EditorStyler(data.catalog)
    val density = view.resources.displayMetrics.density

    init {
        styler.configure(view)
        resize(360, 640)
        style("normal")
    }

    fun resize(width: Int, height: Int) {
        fun exactly(units: Int) = View.MeasureSpec.makeMeasureSpec((units * density).toInt(), View.MeasureSpec.EXACTLY)
        view.measure(exactly(width), exactly(height))
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
    }

    fun style(language: String) = styler.apply(data.catalog.language(language)!!, data.theme, view)

    var text: String
        get() = String(view.utf8(), Charsets.UTF_8)
        set(value) {
            view.setUtf8(value.toByteArray())
            view.send(Sci.SCI_EMPTYUNDOBUFFER)
        }

    fun styleAt(position: Long): Int = view.send(Sci.SCI_GETSTYLEAT, position).toInt()

    fun picture(): Bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
}

fun editorTest(work: EditorHost.() -> Unit) = onMain {
    val host = EditorHost()
    try {
        host.work()
    } finally {
        host.view.release()
    }
}
