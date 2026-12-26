package app.inkpad.engine

import android.graphics.Canvas
import app.inkpad.core.CharsetDetector

/** The native editor engine (app/src/main/cpp/Jni.cpp). Main thread only, except [detectCharset]. */
internal object Engine {
    init {
        System.loadLibrary("inkpad")
    }

    const val TOUCH_DOWN = 0
    const val TOUCH_MOVE = 1
    const val TOUCH_UP = 2

    @JvmStatic external fun create(view: ScintillaView): Long
    @JvmStatic external fun destroy(editor: Long)
    @JvmStatic external fun send(editor: Long, message: Int, wParam: Long, lParam: Long): Long
    @JvmStatic external fun sendBytes(editor: Long, message: Int, wParam: Long, lParam: ByteArray): Long
    @JvmStatic external fun sendKeyed(editor: Long, message: Int, wParam: ByteArray, lParam: ByteArray?, number: Long): Long
    @JvmStatic external fun appendText(editor: Long, text: ByteArray)
    @JvmStatic external fun textRange(editor: Long, start: Long, end: Long): ByteArray?
    @JvmStatic external fun readBytes(editor: Long, message: Int, wParam: Long): ByteArray
    @JvmStatic external fun setLexer(editor: Long, name: ByteArray?): Boolean
    @JvmStatic external fun defineMarkerImage(editor: Long, marker: Int, width: Int, height: Int, rgba: ByteArray)
    @JvmStatic external fun resize(editor: Long, width: Float, height: Float)
    @JvmStatic external fun draw(editor: Long, canvas: Canvas)
    @JvmStatic external fun scrollTo(editor: Long, x: Float, y: Float)
    @JvmStatic external fun scrollState(editor: Long, state: FloatArray)
    @JvmStatic external fun touch(editor: Long, what: Int, x: Float, y: Float, millis: Long, modifiers: Int)
    @JvmStatic external fun key(editor: Long, key: Int, modifiers: Int): Boolean
    @JvmStatic external fun insertText(editor: Long, text: ByteArray)
    @JvmStatic external fun pasteText(editor: Long, text: ByteArray)
    @JvmStatic external fun compose(editor: Long, text: ByteArray)
    @JvmStatic external fun commit(editor: Long, text: ByteArray)
    @JvmStatic external fun finishComposing(editor: Long)
    @JvmStatic external fun markForReplacement(editor: Long, start: Long, end: Long)
    @JvmStatic external fun composingLength(editor: Long): Int
    @JvmStatic external fun setFocus(editor: Long, on: Boolean)
    @JvmStatic external fun tick(editor: Long, reason: Int)
    @JvmStatic external fun idle(editor: Long): Boolean
    @JvmStatic external fun detectCharset(sample: ByteArray): String?
}

/** upstream's charset detector (uchardet). It keeps no state between calls, so any thread may use it. */
object Uchardet : CharsetDetector {
    override fun charsetName(sample: ByteArray): String? = Engine.detectCharset(sample)
}
