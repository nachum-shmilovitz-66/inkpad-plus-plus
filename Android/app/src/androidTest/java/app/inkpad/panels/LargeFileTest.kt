package app.inkpad.panels

import android.app.Instrumentation
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import app.inkpad.instrumentation
import app.inkpad.onMain
import org.junit.Assert.assertTrue
import org.junit.Test

/** How long the main thread is held while the functions of a large file are read: typing waits for that long. */
class LargeFileTest {
    private fun measure(name: String, language: String, text: String, expected: Int) {
        val fixture = PanelsFixture()
        val panels = fixture.feature()
        val handler = Handler(Looper.getMainLooper())
        var last = 0L
        var longest = 0L
        var beating = true
        val beat = object : Runnable {
            override fun run() {
                val now = System.nanoTime()
                if (last != 0L) longest = maxOf(longest, now - last)
                last = now
                if (beating) handler.postDelayed(this, 2)
            }
        }
        try {
            onMain { fixture.bench.add(name, text, language) }
            onMain { beat.run() }
            val start = System.nanoTime()
            onMain { panels.show(Panel.FUNCTION_LIST) }
            var waited = 0
            while (onMain { panels.isParsing }) {
                Thread.sleep(50)
                check(++waited < 1200) { "parsing did not end" }
            }
            val total = (System.nanoTime() - start) / 1_000_000
            beating = false
            val found = onMain { panels.functionList.rows.size - 1 }
            val line = "\n$name: ${text.length / 1024} KiB, $found rows, read in $total ms, main thread held at most ${longest / 1_000_000} ms"
            instrumentation.sendStatus(0, Bundle().apply { putString(Instrumentation.REPORT_KEY_STREAMRESULT, line) })
            assertTrue(line, found >= expected)
        } finally {
            beating = false
            fixture.close(panels)
        }
    }

    @Test fun cWithManyFunctions() = measure(
        "large.c", "c", (1..6000).joinToString("") { "/* number $it */\nint function_$it(int value) {\n    return value + $it;\n}\n\n" }, 6000,
    )

    @Test fun pythonWithClasses() = measure(
        "large.py", "python",
        (1..600).joinToString("") { c -> "class C$c:\n" + (1..10).joinToString("") { "    def m$it(self):\n        return $it\n\n" } }, 600,
    )

    @Test fun cppWithClasses() = measure(
        "large.cpp", "cpp",
        (1..300).joinToString("") { c -> "class C$c {\npublic:\n" + (1..5).joinToString("") { "    void m$it() { }\n" } + "};\n\n" }, 300,
    )
}
