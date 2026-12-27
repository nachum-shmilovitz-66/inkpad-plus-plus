package app.inkpad

import android.graphics.Picture
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.inkpad.generated.Sci
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Scrolling with a finger, and what one frame of it costs. */
@RunWith(AndroidJUnit4::class)
class ScrollTest {
    private val lines = buildString { repeat(20_000) { append("2026-12-27 10:00:00 INFO request ").append(it).append(" finished, status 200\n") } }

    @Test fun aQuickSwipeGoesOnByItself() = editorTest {
        text = lines
        // The times are the finger's, however slow this machine is.
        val start = SystemClock.uptimeMillis()
        fun touch(action: Int, at: Long, y: Float) = MotionEvent.obtain(start, start + at, action, 300f, y, 0).let {
            view.dispatchTouchEvent(it)
            it.recycle()
        }
        touch(MotionEvent.ACTION_DOWN, 0, 1500f)
        for (step in 1..10) touch(MotionEvent.ACTION_MOVE, step * 10L, 1500f - step * 100)
        touch(MotionEvent.ACTION_UP, 105, 500f)
        val released = view.send(Sci.SCI_GETFIRSTVISIBLELINE)
        assertTrue("followed the finger, to $released", released in 10..40)
        val end = SystemClock.uptimeMillis() + 3000
        while (SystemClock.uptimeMillis() < end) {
            view.computeScroll()
            Thread.sleep(10)
        }
        val stopped = view.send(Sci.SCI_GETFIRSTVISIBLELINE)
        assertTrue("went on from $released to $stopped", stopped > released + 50)
    }

    @Test fun aFrameIsCheap() = editorTest {
        for ((language, text) in listOf("normal" to lines, "cpp" to "static int value = compute(\"text\", 42); // some ordinary code\n".repeat(5_000))) {
            style(language)
            this.text = text
            var line = 0L
            fun frames(count: Int): Double {
                val before = Debug.threadCpuTimeNanos()
                repeat(count) {
                    line += 2
                    view.send(Sci.SCI_SETFIRSTVISIBLELINE, line)
                    val picture = Picture()
                    view.draw(picture.beginRecording(view.width, view.height))
                    picture.endRecording()
                }
                return (Debug.threadCpuTimeNanos() - before) / 1e6 / count
            }
            frames(20)
            val cost = frames(100)
            Log.i("SearchPerf", "a frame of $language: $cost ms of processor time")
            assertTrue("$language: $cost ms", cost < 16)
        }
    }
}
