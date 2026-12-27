package app.inkpad.panels

import app.inkpad.TestWorkbench
import app.inkpad.onMain
import org.junit.Assert.fail

/**
 * The panels with a window of their own. Their work runs in coroutines on the main thread, so the
 * test stays on its own thread and waits between the steps.
 */
class PanelsFixture(var narrow: Boolean = true) {
    val bench: TestWorkbench = onMain { TestWorkbench() }
    var picked: android.net.Uri = android.net.Uri.parse("content://app.inkpad.test/tree/top")
    val copied = mutableListOf<String>()

    fun feature(files: WorkspaceFiles = SafWorkspaceFiles(bench.context.contentResolver)): PanelsFeature = onMain {
        PanelsFeature(
            bench, pickFolder = { it(picked) }, files = files, parseDelayMillis = 100, isNarrow = { narrow }, copy = { copied += it },
        ).also {
            it.register(bench.commands)
            bench.feature = it
        }
    }

    fun close(feature: PanelsFeature) = onMain {
        feature.release()
        bench.close()
    }
}

/** Waits for something that happens in the main thread's coroutines. */
fun await(what: () -> String, condition: () -> Boolean) {
    repeat(400) {
        if (onMain(condition)) return
        Thread.sleep(25)
    }
    fail("Timed out: ${onMain(what)}")
}
