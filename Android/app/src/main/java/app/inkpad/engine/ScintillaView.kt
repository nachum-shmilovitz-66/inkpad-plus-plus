package app.inkpad.engine

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.text.Html
import android.os.SystemClock
import android.text.InputType
import android.view.ActionMode
import android.view.GestureDetector
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.OverScroller
import app.inkpad.R
import app.inkpad.generated.Sci
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** One of the engine's notifications (SCN_*); the fields each code fills are Scintilla's. */
data class EditorNotification(
    val code: Int,
    val position: Long,
    val character: Int,
    val modifiers: Int,
    val modificationType: Int,
    val length: Long,
    val linesAdded: Long,
    val line: Long,
    val margin: Int,
    val updated: Int,
    /** SCN_MACRORECORD: the recorded message, and its text when it carries one ([wParam] is then its number, [lParam] nothing). */
    val message: Int,
    val wParam: Long = 0,
    val lParam: Long = 0,
    val text: ByteArray? = null,
)

/**
 * The editor: Scintilla in an Android view, behind the message API the Mac, iOS and Linux views have
 * ([send]). Scintilla draws into this view's canvas and handles the text; the view brings it touches,
 * keys, the soft keyboard ([EditorInputConnection]), the clipboard, timers and smooth scrolling.
 *
 * Its units are density-independent pixels. Main thread only. [release] frees the engine.
 */
@SuppressLint("ViewConstructor")
class ScintillaView(context: Context) : View(context) {
    /** Receives every notification. It may send messages, but not change the text during SCN_MODIFIED. */
    var onNotification: ((EditorNotification) -> Unit)? = null

    /** The app's own shortcuts, asked before the editor's keys and the input method; true when it was one. */
    var onShortcut: ((KeyEvent) -> Boolean)? = null

    private var editor = Engine.create(this)
    val isReleased: Boolean get() = editor == 0L

    private var density = resources.displayMetrics.density
    private val handler = Handler(Looper.getMainLooper())
    private val clipboard = context.getSystemService(ClipboardManager::class.java)
    private val keyboard = context.getSystemService(InputMethodManager::class.java)
    private var connection: EditorInputConnection? = null

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        // Android tints a focused view grey when a hardware keyboard is used; here the caret shows the focus.
        defaultFocusHighlightEnabled = false
        indexLines()
        send(Sci.SCI_SETLAYOUTCACHE, Sci.SC_CACHE_PAGE.toLong())
        contentDescription = context.getString(R.string.editor)
    }

    /** Line starts in UTF-16 units: the keyboard's positions stay quick in a large document. Belongs to the document. */
    private fun indexLines() = send(Sci.SCI_ALLOCATELINECHARACTERINDEX, Sci.SC_LINECHARACTERINDEX_UTF16.toLong())

    /** False while the document is being read or written: touches, keys and the keyboard do nothing. */
    var takesInput = true

    /** Frees the engine; the view shows nothing and takes no input afterwards. */
    fun release() {
        if (isReleased) return
        selectionMenu?.finish()
        val old = editor
        // Finalising still calls back for its timers, so the engine goes before the handler is cleared.
        Engine.destroy(old)
        editor = 0
        handler.removeCallbacksAndMessages(null)
        invalidate()
    }

    // region Messages

    fun send(message: Int, wParam: Long = 0, lParam: Long = 0): Long = when {
        isReleased -> 0
        message == Sci.SCI_CUT || message == Sci.SCI_LINECUT -> cut(message)
        else -> Engine.send(editor, message, wParam, lParam)
    }

    fun send(message: Int, wParam: Int, lParam: Int = 0): Int = send(message, wParam.toLong(), lParam.toLong()).toInt()

    /** A message whose lParam is a string. */
    fun send(message: Int, wParam: Long, text: String): Long = if (isReleased) 0 else Engine.sendBytes(editor, message, wParam, text.toByteArray())

    /** A message whose lParam is bytes; the engine sees them followed by a NUL. */
    fun send(message: Int, wParam: Long, bytes: ByteArray): Long = if (isReleased) 0 else Engine.sendBytes(editor, message, wParam, bytes)

    /** SCI_SEARCHINTARGET between the target's ends; -1 when not found, -2 for an invalid regex, -3 when the search took too long. */
    fun searchInTarget(pattern: ByteArray): Long = if (isReleased) -1 else send(Sci.SCI_SEARCHINTARGET, pattern.size.toLong(), pattern)

    /**
     * SCI_REPLACETARGET, or SCI_REPLACETARGETRE with Boost's format string; the length that was inserted. Throws OutOfMemoryError when
     * the engine had no memory for it: the target's old text may be gone by then, and Undo brings it back.
     */
    fun replaceTarget(text: ByteArray, regex: Boolean = false): Long = orOutOfMemory {
        send(if (regex) Sci.SCI_REPLACETARGETRE else Sci.SCI_REPLACETARGET, text.size.toLong(), text)
    }

    /** The engine only notes that it ran out of memory (bad_alloc, or the failure of an impossible size) and goes on. */
    private inline fun <T> orOutOfMemory(work: () -> T): T {
        send(Sci.SCI_SETSTATUS, Sci.SC_STATUS_OK)
        val result = work()
        val status = send(Sci.SCI_GETSTATUS, 0)
        if (status == Sci.SC_STATUS_BADALLOC || status == Sci.SC_STATUS_FAILURE) throw OutOfMemoryError("editor")
        return result
    }

    /** The bytes of a message that fills a buffer and answers its length (SCI_GETSELTEXT, SCI_GETTAG, SCI_STYLEGETFONT ...). */
    fun bytes(message: Int, wParam: Long = 0): ByteArray = if (isReleased) ByteArray(0) else Engine.readBytes(editor, message, wParam)

    /** A message whose wParam and lParam are strings (SCI_SETPROPERTY). */
    fun send(message: Int, key: String, value: String): Long =
        if (isReleased) 0 else Engine.sendKeyed(editor, message, key.toByteArray(), value.toByteArray(), 0)

    /** A message whose wParam is a string (SCI_SETREPRESENTATIONAPPEARANCE). */
    fun send(message: Int, key: String, value: Long): Long =
        if (isReleased) 0 else Engine.sendKeyed(editor, message, key.toByteArray(), null, value)

    /** Selects a Lexilla lexer, or none; false when there is no such lexer. */
    fun setLexer(name: String?): Boolean = !isReleased && Engine.setLexer(editor, name?.toByteArray())

    /** SCI_MARKERDEFINERGBAIMAGE with an image drawn at twice its size. */
    fun defineMarkerImage(marker: Int, size: Int, rgba: ByteArray) {
        if (!isReleased) Engine.defineMarkerImage(editor, marker, size, size, rgba)
    }

    /**
     * Replaces the whole document with UTF-8 bytes. Byte-exact: NULs and invalid sequences survive.
     *
     * Throws OutOfMemoryError when the text doesn't fit. The view then shows a new, empty document that can be used: the old text and
     * its undo steps are gone, and what belongs to a document (language, line ending, tabs, read-only) is at the engine's defaults.
     * It must not be saved over the file. Another view of the old document, as a clone or the map, still has that one, in part.
     */
    fun setUtf8(text: ByteArray) = setUtf8(text, room = text.size + 1000L)

    /** [room] is the memory asked for first; tests ask for an impossible one. */
    internal fun setUtf8(text: ByteArray, room: Long) {
        if (isReleased) return
        try {
            orOutOfMemory {
                send(Sci.SCI_CLEARALL)
                send(Sci.SCI_ALLOCATE, room)
                Engine.appendText(editor, text)
            }
            if (length != text.size.toLong()) throw OutOfMemoryError("editor")
        } catch (e: OutOfMemoryError) {
            send(Sci.SCI_SETDOCPOINTER)
            indexLines()
            throw e
        }
    }

    /** The whole document as Scintilla holds it. */
    fun utf8(): ByteArray = utf8(0, length)

    /** The bytes between two positions. */
    fun utf8(start: Long, end: Long): ByteArray = if (isReleased) ByteArray(0) else Engine.textRange(editor, start, end) ?: error("no text")

    /** The text between two positions, as a string. */
    fun text(start: Long, end: Long): String = String(utf8(start, end), Charsets.UTF_8)

    val length: Long get() = send(Sci.SCI_GETLENGTH)
    val selectionStart: Long get() = send(Sci.SCI_GETSELECTIONSTART)
    val selectionEnd: Long get() = send(Sci.SCI_GETSELECTIONEND)

    // endregion
    // region Drawing

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Another display, or the system's display size setting: the same text at another scale.
        density = resources.displayMetrics.density
        if (!isReleased) Engine.resize(editor, width / density, height / density)
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        if (isReleased) return
        Engine.resize(editor, width / density, height / density)
        // The keyboard came up: keep the caret above it.
        if (isFocused && height < oldHeight) send(Sci.SCI_SCROLLCARET)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (isReleased) return
        readScroll()
        val saved = canvas.save()
        canvas.clipRect(0, 0, width, height)
        canvas.scale(density, density)
        canvas.save()
        // A whole number of pixels, as every background's edges are.
        canvas.translate(0f, -(scroll[PART_OF_TOP_LINE] * density).roundToInt() / density)
        NativeCanvas.pixelsPerUnit = density
        Engine.draw(editor, canvas)
        canvas.restore()
        drawHandles(canvas)
        drawScrollBars(canvas)
        canvas.restoreToCount(saved)
    }

    private val bar = Paint(Paint.ANTI_ALIAS_FLAG)
    private val barRect = RectF()
    private var scrolledAt = 0L

    /** Thin bars that fade a moment after scrolling stops. */
    private fun drawScrollBars(canvas: Canvas) {
        val age = SystemClock.uptimeMillis() - scrolledAt
        if (scrolledAt == 0L || age > BAR_SHOWN + BAR_FADE) return
        val alpha = if (age < BAR_SHOWN) 1f else 1f - (age - BAR_SHOWN) / BAR_FADE.toFloat()
        bar.color = 0xFF808080.toInt()
        bar.alpha = (alpha * 150).roundToInt()
        val (viewWidth, viewHeight) = scroll[WIDTH] to scroll[HEIGHT]
        if (scroll[MAX_Y] > 0) {
            val thumb = max(32f, viewHeight * viewHeight / (viewHeight + scroll[MAX_Y]))
            val top = (viewHeight - thumb) * scroll[Y] / scroll[MAX_Y]
            barRect.set(viewWidth - 6, top + 2, viewWidth - 2, top + thumb - 2)
            canvas.drawRoundRect(barRect, 2f, 2f, bar)
        }
        if (scroll[MAX_X] > 0) {
            val thumb = max(32f, viewWidth * viewWidth / (viewWidth + scroll[MAX_X]))
            val left = (viewWidth - thumb) * scroll[X] / scroll[MAX_X]
            barRect.set(left + 2, viewHeight - 6, left + thumb - 2, viewHeight - 2)
            canvas.drawRoundRect(barRect, 2f, 2f, bar)
        }
        postInvalidateDelayed(if (age < BAR_SHOWN) BAR_SHOWN - age else 16)
    }

    // endregion
    // region Scrolling

    private val scroll = FloatArray(7)
    private val scroller = OverScroller(context)
    private var wheelRemainder = 0f

    private fun readScroll() {
        if (!isReleased) Engine.scrollState(editor, scroll)
    }

    private fun scrollBy(dx: Float, dy: Float) {
        if (isReleased) return
        readScroll()
        Engine.scrollTo(editor, scroll[X] + dx, scroll[Y] + dy)
        scrolledAt = SystemClock.uptimeMillis()
        selectionMenu?.invalidateContentRect()
        invalidate()
    }

    override fun computeScroll() {
        if (isReleased || !scroller.computeScrollOffset()) return
        Engine.scrollTo(editor, scroller.currX / density, scroller.currY / density)
        scrolledAt = SystemClock.uptimeMillis()
        selectionMenu?.invalidateContentRect()
        postInvalidateOnAnimation()
    }

    // endregion
    // region Touch and mouse

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            scroller.forceFinished(true)
            return true
        }

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            click(e)
            // Folding a block or marking a line in the margins is no reason to type.
            if (e.x / density >= marginWidth) showKeyboard()
            return true
        }

        // The detector's own handler can call this and the next one after release().
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (isReleased) return false
            selectWord(e)
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (isReleased) return
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            selectWord(e)
            extending = true
        }

        override fun onScroll(first: MotionEvent?, e: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (extending) return false
            // Locked to the axis the finger moves along, so reading down does not drift sideways.
            val vertical = abs(distanceY) >= abs(distanceX)
            scrollBy(if (vertical) 0f else distanceX / density, if (vertical) distanceY / density else 0f)
            return true
        }

        override fun onFling(first: MotionEvent?, e: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            if (extending) return false
            readScroll()
            val vertical = abs(velocityY) >= abs(velocityX)
            scroller.fling(
                (scroll[X] * density).roundToInt(), (scroll[Y] * density).roundToInt(),
                if (vertical) 0 else -velocityX.roundToInt(), if (vertical) -velocityY.roundToInt() else 0,
                0, (scroll[MAX_X] * density).roundToInt(), 0, (scroll[MAX_Y].coerceAtMost(MAXIMUM_FLING / density) * density).roundToInt(),
            )
            postInvalidateOnAnimation()
            return true
        }
    })

    /** After a long press the selection follows the finger until it is lifted. */
    private var extending = false
    private var handle: Handle? = null
    private var mouseDown = false

    private fun click(e: MotionEvent) {
        Engine.finishComposing(editor)
        val modifiers = modifiers(e.metaState)
        Engine.touch(editor, Engine.TOUCH_DOWN, e.x / density, e.y / density, e.eventTime, modifiers)
        Engine.touch(editor, Engine.TOUCH_UP, e.x / density, e.y / density, e.eventTime, modifiers)
        selectionMenu?.finish()
        showsHandles = false
        reportSelection()
    }

    private fun positionAt(x: Float, y: Float): Long =
        send(Sci.SCI_POSITIONFROMPOINT, (x / density).toLong(), (y / density + scroll[PART_OF_TOP_LINE]).toLong())

    private fun selectWord(e: MotionEvent) {
        requestFocus()
        readScroll()
        Engine.finishComposing(editor)
        val at = positionAt(e.x, e.y)
        val inside = at in selectionStart until selectionEnd
        if (!inside) {
            val start = send(Sci.SCI_WORDSTARTPOSITION, at, 1)
            val end = send(Sci.SCI_WORDENDPOSITION, at, 1)
            select(start, end)
        }
        showsHandles = true
        showSelectionMenu()
        reportSelection()
    }

    @SuppressLint("ClickableViewAccessibility")   // a tap places the caret; performClick has no place to give
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (isReleased || !takesInput) return false
        readScroll()
        if (event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE) return onMouse(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                extending = false
                handle = handleAt(event.x / density, event.y / density)
                if (handle != null) {
                    scroller.forceFinished(true)
                    return true
                }
            }
            MotionEvent.ACTION_MOVE -> {
                handle?.let { dragHandle(it, event.x, event.y); return true }
                if (extending) {
                    extendSelection(event.x, event.y)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val wasSelecting = handle != null || extending
                val wasHandle = handle != null
                handle = null
                extending = false
                if (wasSelecting) showSelectionMenu()
                if (wasHandle) return true
            }
        }
        return gestures.onTouchEvent(event)
    }

    private fun extendSelection(x: Float, y: Float) {
        scrollAtEdges(y)
        select(send(Sci.SCI_GETANCHOR), positionAt(x, y))
        reportSelection()
    }

    /** Dragging near the top or bottom edge scrolls a line at a time. */
    private fun scrollAtEdges(y: Float) {
        val edge = EDGE * density
        when {
            y < edge -> scrollBy(0f, -EDGE / 2)
            y > height - edge -> scrollBy(0f, EDGE / 2)
        }
        readScroll()
    }

    /** A mouse or a trackpad works as on the desktop: Scintilla gets the button, the drag and the modifiers. */
    private fun onMouse(event: MotionEvent): Boolean {
        val (x, y) = event.x / density to event.y / density
        val modifiers = modifiers(event.metaState)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                scroller.forceFinished(true)
                requestFocus()
                showsHandles = false
                if (event.isButtonPressed(MotionEvent.BUTTON_SECONDARY)) {
                    val at = positionAt(event.x, event.y)
                    if (at !in selectionStart..selectionEnd) select(at, at)
                    showSelectionMenu()
                } else {
                    selectionMenu?.finish()
                    Engine.finishComposing(editor)
                    mouseDown = true
                    Engine.touch(editor, Engine.TOUCH_DOWN, x, y, event.eventTime, modifiers)
                }
            }
            MotionEvent.ACTION_MOVE -> if (mouseDown) Engine.touch(editor, Engine.TOUCH_MOVE, x, y, event.eventTime, modifiers)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (mouseDown) {
                mouseDown = false
                Engine.touch(editor, Engine.TOUCH_UP, x, y, event.eventTime, modifiers)
            }
        }
        reportSelection()
        return true
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (!isReleased && event.isFromSource(InputDevice.SOURCE_CLASS_POINTER) && event.actionMasked == MotionEvent.ACTION_SCROLL) {
            val step = ViewConfiguration.get(context).scaledVerticalScrollFactor / density
            val vertical = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            val horizontal = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
            if (event.metaState and KeyEvent.META_CTRL_ON != 0) {
                wheelRemainder += vertical
                while (abs(wheelRemainder) >= 1) {
                    send(if (wheelRemainder > 0) Sci.SCI_ZOOMIN else Sci.SCI_ZOOMOUT)
                    wheelRemainder -= if (wheelRemainder > 0) 1 else -1
                }
            } else if (event.metaState and KeyEvent.META_SHIFT_ON != 0) {
                scrollBy(-vertical * step, 0f)
            } else {
                scrollBy(horizontal * step, -vertical * step)
            }
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    override fun onResolvePointerIcon(event: MotionEvent, pointerIndex: Int): PointerIcon =
        PointerIcon.getSystemIcon(context, if (event.x / density < marginWidth) PointerIcon.TYPE_ARROW else PointerIcon.TYPE_TEXT)

    private val marginWidth: Int get() = (0 until send(Sci.SCI_GETMARGINS, 0)).sumOf { send(Sci.SCI_GETMARGINWIDTHN, it) }

    // endregion
    // region Selection handles and menu

    private enum class Handle { START, END }

    private var showsHandles = false
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG)

    /** Where a handle's round grip is, in the view's units; null when its end of the selection is not on screen. */
    private fun grip(which: Handle): Pair<Float, Float>? {
        if (!showsHandles || selectionStart == selectionEnd) return null
        val position = if (which == Handle.START) selectionStart else selectionEnd
        val line = send(Sci.SCI_LINEFROMPOSITION, position)
        val x = send(Sci.SCI_POINTXFROMPOSITION, 0, position).toFloat()
        val y = send(Sci.SCI_POINTYFROMPOSITION, 0, position) + send(Sci.SCI_TEXTHEIGHT, line) - scroll[PART_OF_TOP_LINE]
        if (x < marginWidth - 1 || x > scroll[WIDTH] || y < 0 || y > scroll[HEIGHT] + GRIP) return null
        return (if (which == Handle.START) x - GRIP else x + GRIP) to y + GRIP
    }

    private fun drawHandles(canvas: Canvas) {
        for (which in Handle.entries) {
            val (x, y) = grip(which) ?: continue
            handlePaint.color = HANDLE_COLOUR
            canvas.drawCircle(x, y, GRIP, handlePaint)
            // The square corner that points at the text.
            if (which == Handle.START) canvas.drawRect(x, y - GRIP, x + GRIP, y, handlePaint)
            else canvas.drawRect(x - GRIP, y - GRIP, x, y, handlePaint)
        }
    }

    private fun handleAt(x: Float, y: Float): Handle? = Handle.entries
        .mapNotNull { which -> grip(which)?.let { (gx, gy) -> which to (x - gx) * (x - gx) + (y - gy) * (y - gy) } }
        .filter { it.second < GRIP_TOUCH * GRIP_TOUCH }
        .minByOrNull { it.second }?.first

    private fun dragHandle(which: Handle, x: Float, y: Float) {
        selectionMenu?.hide(ActionMode.DEFAULT_HIDE_DURATION.toLong())
        scrollAtEdges(y)
        // The finger is on the grip, a line below the text it stands for.
        val target = positionAt(x, y - (GRIP * 2) * density)
        // The two ends never meet, so the handles stay.
        if (which == Handle.START) {
            val last = send(Sci.SCI_POSITIONBEFORE, selectionEnd)
            select(selectionEnd, target.coerceAtMost(last))
        } else {
            val first = send(Sci.SCI_POSITIONAFTER, selectionStart)
            select(selectionStart, target.coerceAtLeast(first))
        }
        reportSelection()
    }

    private var selectionMenu: ActionMode? = null

    private fun showSelectionMenu() {
        val shown = selectionMenu
        if (shown != null) {
            shown.hide(0)   // back at once, after a handle was dragged
            shown.invalidate()
            shown.invalidateContentRect()
            return
        }
        selectionMenu = startActionMode(object : ActionMode.Callback2() {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.add(Menu.NONE, android.R.id.cut, 0, android.R.string.cut)
                menu.add(Menu.NONE, android.R.id.copy, 1, android.R.string.copy)
                menu.add(Menu.NONE, android.R.id.paste, 2, android.R.string.paste)
                menu.add(Menu.NONE, android.R.id.selectAll, 3, android.R.string.selectAll)
                return true
            }

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
                val selected = selectionStart != selectionEnd
                val writable = send(Sci.SCI_GETREADONLY) == 0L
                menu.findItem(android.R.id.cut).isVisible = selected && writable
                menu.findItem(android.R.id.copy).isVisible = selected
                menu.findItem(android.R.id.paste).isVisible = send(Sci.SCI_CANPASTE) != 0L
                menu.findItem(android.R.id.selectAll).isVisible = length > 0 && selectionEnd - selectionStart < length
                return true
            }

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                if (!performCommand(item.itemId)) return false
                if (item.itemId == android.R.id.selectAll) {
                    showsHandles = true
                    mode.invalidate()
                    mode.invalidateContentRect()
                } else {
                    mode.finish()
                }
                return true
            }

            override fun onDestroyActionMode(mode: ActionMode) {
                selectionMenu = null
            }

            override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
                val (left, top) = pointOf(selectionStart)
                val (right, last) = pointOf(selectionEnd)
                val bottom = last + send(Sci.SCI_TEXTHEIGHT, 0, 0) + GRIP * 2
                val sameLine = top == last
                outRect.set(
                    ((if (sameLine) left else 0f) * density).roundToInt().coerceIn(0, width),
                    (top * density).roundToInt().coerceIn(0, height),
                    ((if (sameLine) right else scroll[WIDTH]) * density).roundToInt().coerceIn(0, width),
                    (bottom * density).roundToInt().coerceIn(0, height),
                )
            }
        }, ActionMode.TYPE_FLOATING)
    }

    private fun pointOf(position: Long): Pair<Float, Float> =
        send(Sci.SCI_POINTXFROMPOSITION, 0, position).toFloat() to send(Sci.SCI_POINTYFROMPOSITION, 0, position) - scroll[PART_OF_TOP_LINE]

    /** Android's own commands (android.R.id.copy …), from the floating menu, a keyboard or an accessibility service. */
    fun performCommand(id: Int): Boolean {
        val message = when (id) {
            android.R.id.cut -> Sci.SCI_CUT
            android.R.id.copy -> Sci.SCI_COPY
            android.R.id.paste, android.R.id.pasteAsPlainText -> Sci.SCI_PASTE
            android.R.id.selectAll -> Sci.SCI_SELECTALL
            android.R.id.undo -> Sci.SCI_UNDO
            android.R.id.redo -> Sci.SCI_REDO
            else -> return false
        }
        finishComposing()
        send(message)
        reportSelection()
        return true
    }

    // endregion
    // region Keys

    private var deadKey = 0

    private fun command(key: Int, modifiers: Int): Boolean {
        finishComposing()
        // Scintilla's own keys for Cut and Cut Line delete without asking the clipboard.
        val cutting = when {
            key == Sci.SCK_DELETE && modifiers == Sci.SCMOD_SHIFT || key == 'X'.code && modifiers == Sci.SCMOD_CTRL -> Sci.SCI_CUT
            key == 'L'.code && modifiers == Sci.SCMOD_CTRL -> Sci.SCI_LINECUT
            else -> null
        }
        if (cutting != null) send(cutting)
        val handled = cutting != null || Engine.key(editor, key, modifiers)
        if (handled) showsHandles = false
        reportSelection()
        return handled
    }

    /**
     * Ctrl keys come here before the input method: some keyboards take Ctrl+Z from a hardware keyboard
     * for an undo of their own, which knows nothing of the document's history.
     */
    override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
        if (!isReleased && takesInput && event.action == KeyEvent.ACTION_DOWN && onShortcut?.invoke(event) == true) return true
        val (shift, ctrl, alt) = Triple(event.isShiftPressed, event.isCtrlPressed, event.isAltPressed)
        if (!isReleased && takesInput && event.action == KeyEvent.ACTION_DOWN && ctrl && !alt) {
            val key = KeyMap.command(keyCode, ctrl, alt)
            if (key != null && command(key, KeyMap.modifiers(shift, ctrl, alt))) return true
        }
        return super.onKeyPreIme(keyCode, event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (isReleased || !takesInput) return super.onKeyDown(keyCode, event)
        when (keyCode) {   // keyboards with keys of their own for these
            KeyEvent.KEYCODE_CUT -> return performCommand(android.R.id.cut)
            KeyEvent.KEYCODE_COPY -> return performCommand(android.R.id.copy)
            KeyEvent.KEYCODE_PASTE -> return performCommand(android.R.id.paste)
        }
        val (shift, ctrl, alt) = Triple(event.isShiftPressed, event.isCtrlPressed, event.isAltPressed)
        KeyMap.command(keyCode, ctrl, alt)?.let { key ->
            return command(key, KeyMap.modifiers(shift, ctrl, alt)) || super.onKeyDown(keyCode, event)
        }
        if (event.isSystem || (ctrl && !alt) || event.isMetaPressed) return super.onKeyDown(keyCode, event)
        var character = event.unicodeChar
        if (character == 0) return super.onKeyDown(keyCode, event)
        if (character and KeyCharacterMap.COMBINING_ACCENT != 0) {
            deadKey = character and KeyCharacterMap.COMBINING_ACCENT_MASK
            return true
        }
        if (deadKey != 0) {
            character = KeyCharacterMap.getDeadChar(deadKey, character).takeIf { it != 0 } ?: character
            deadKey = 0
        }
        if (Character.isISOControl(character)) return super.onKeyDown(keyCode, event)
        commit(String(Character.toChars(character)))
        reportSelection()
        return true
    }

    private fun modifiers(metaState: Int): Int = KeyMap.modifiers(
        metaState and KeyEvent.META_SHIFT_ON != 0, metaState and KeyEvent.META_CTRL_ON != 0, metaState and KeyEvent.META_ALT_ON != 0,
    )

    // endregion
    // region Soft keyboard and input methods

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        // Code: no autocorrection, suggestions or capitals, and Enter types a line end.
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_FLAG_NO_ENTER_ACTION or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_ACTION_NONE
        outAttrs.initialSelStart = units(selectionStart)
        outAttrs.initialSelEnd = units(selectionEnd)
        return EditorInputConnection(this).also { connection = it }
    }

    fun showKeyboard() {
        requestFocus()
        if (send(Sci.SCI_GETREADONLY) == 0L) keyboard.showSoftInput(this, 0)
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        updateFocus()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        updateFocus()
    }

    /** The caret blinks only where typing goes; in the background nothing wakes the processor. */
    private fun updateFocus() {
        if (!isReleased) Engine.setFocus(editor, isFocused && hasWindowFocus())
    }

    /** Tells the keyboard where the selection and the composed text are. */
    internal fun reportSelection() {
        if (isReleased || connection == null || connection?.isBatching == true) return
        val end = selectionEnd
        val composing = Engine.composingLength(editor)
        keyboard.updateSelection(
            this, units(selectionStart), units(end),
            if (composing > 0) units(end - composing) else -1, if (composing > 0) units(end) else -1,
        )
    }

    internal fun compose(text: String) = Engine.compose(editor, text.toByteArray())

    /** Text typed for good. Line ends and tabs are commands: the document's line ending, indenting a selection. */
    internal fun commit(text: String) {
        val single = when (text) {
            "\n", "\r", "\r\n" -> Sci.SCK_RETURN
            "\t" -> Sci.SCK_TAB
            else -> 0
        }
        when {
            single != 0 -> {
                finishComposing()
                Engine.key(editor, single, 0)
            }
            // A keyboard's clipboard or dictation: several lines take the document's line ending.
            text.any { it == '\n' || it == '\r' } -> {
                Engine.commit(editor, ByteArray(0))
                Engine.pasteText(editor, text.toByteArray())
            }
            else -> Engine.commit(editor, text.toByteArray())
        }
        showsHandles = false
    }

    internal fun finishComposing() {
        if (!isReleased) Engine.finishComposing(editor)
    }

    internal fun markForReplacement(start: Long, end: Long) = Engine.markForReplacement(editor, start, end)

    /** Selects from [anchor] to [caret] and shows the caret. */
    fun select(anchor: Long, caret: Long) {
        send(Sci.SCI_SETSEL, anchor, caret)
    }

    internal fun deleteAround(before: Int, after: Int) = deleteAround(before, after) { from, by -> movedBy(from, by) }

    internal fun deleteAroundInCharacters(before: Int, after: Int) = deleteAround(before, after) { from, by -> movedByCharacters(from, by) }

    private inline fun deleteAround(before: Int, after: Int, move: (Long, Int) -> Long) {
        // Backspace, also at several carets, as the key would do it.
        if (before == 1 && after == 0 && selectionStart == selectionEnd && Engine.composingLength(editor) == 0) {
            Engine.key(editor, Sci.SCK_BACK, 0)
            return
        }
        if (after == 0 && selectionStart == selectionEnd && Engine.composingLength(editor) == 0 && send(Sci.SCI_GETSELECTIONS) == 1L) {
            // A keyboard's "delete word": as the keys would do it, so that a macro records it.
            val start = move(selectionStart, -before)
            if (send(Sci.SCI_COUNTCHARACTERS, start, selectionEnd) in 1..LONGEST_WORD) {
                while (selectionStart > start) send(Sci.SCI_CHARLEFTEXTEND)
                Engine.key(editor, Sci.SCK_BACK, 0)
                return
            }
        }
        // Around the selection and the composed text, which both stay.
        val end = selectionEnd
        val start = selectionStart - Engine.composingLength(editor)
        val composed = Engine.composingLength(editor) > 0
        if (composed) finishComposing()
        send(Sci.SCI_BEGINUNDOACTION)
        val last = move(end, after)
        if (last > end) send(Sci.SCI_DELETERANGE, end, last - end)
        val first = move(start, -before)
        if (first < start) send(Sci.SCI_DELETERANGE, first, start - first)
        send(Sci.SCI_ENDUNDOACTION)
    }

    /** A position as UTF-16 units from the start of the document. */
    internal fun units(position: Long): Int {
        val line = send(Sci.SCI_LINEFROMPOSITION, position)
        val lineStart = send(Sci.SCI_POSITIONFROMLINE, line)
        return (send(Sci.SCI_INDEXPOSITIONFROMLINE, line, Sci.SC_LINECHARACTERINDEX_UTF16.toLong()) +
            send(Sci.SCI_COUNTCODEUNITS, lineStart, position)).toInt()
    }

    /** The position after so many UTF-16 units; the document's ends for anything beyond them. */
    internal fun position(units: Int): Long {
        if (units <= 0) return 0
        val line = send(Sci.SCI_LINEFROMINDEXPOSITION, units.toLong(), Sci.SC_LINECHARACTERINDEX_UTF16.toLong())
        val rest = units - send(Sci.SCI_INDEXPOSITIONFROMLINE, line, Sci.SC_LINECHARACTERINDEX_UTF16.toLong())
        return movedBy(send(Sci.SCI_POSITIONFROMLINE, line), rest.toInt())
    }

    /** The position so many UTF-16 units away, kept inside the document. */
    internal fun movedBy(from: Long, units: Int): Long = kept(from, units, send(Sci.SCI_POSITIONRELATIVECODEUNITS, from, units.toLong()))

    private fun movedByCharacters(from: Long, characters: Int): Long =
        kept(from, characters, send(Sci.SCI_POSITIONRELATIVE, from, characters.toLong()))

    /** Scintilla answers 0 when the move leaves the document. */
    private fun kept(from: Long, by: Int, position: Long): Long = when {
        by == 0 -> from
        position == 0L && by > 0 -> length
        else -> position
    }

    // endregion
    // region Accessibility

    override fun getAccessibilityClassName(): CharSequence = "android.widget.EditText"

    /** A screen reader hears the lines on the screen. */
    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (isReleased) return
        val first = send(Sci.SCI_DOCLINEFROMVISIBLE, send(Sci.SCI_GETFIRSTVISIBLELINE))
        val last = send(Sci.SCI_DOCLINEFROMVISIBLE, send(Sci.SCI_GETFIRSTVISIBLELINE) + send(Sci.SCI_LINESONSCREEN))
        val start = send(Sci.SCI_POSITIONFROMLINE, first)
        info.text = text(start, send(Sci.SCI_GETLINEENDPOSITION, last).coerceAtMost(start + ACCESSIBLE_TEXT))
        info.isEditable = send(Sci.SCI_GETREADONLY) == 0L
        info.isMultiLine = true
        info.isScrollable = true
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
    }

    override fun performAccessibilityAction(action: Int, arguments: android.os.Bundle?): Boolean {
        if (isReleased) return false
        when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> scrollBy(0f, height / density * 0.9f)
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> scrollBy(0f, -height / density * 0.9f)
            AccessibilityNodeInfo.ACTION_CLICK -> showKeyboard()
            else -> return super.performAccessibilityAction(action, arguments)
        }
        return true
    }

    // endregion
    // region Called by the engine (Bridge.cpp looks these up by name)

    private val timers = arrayOfNulls<Runnable>(TIMERS)
    private val idleWork = object : Runnable {
        override fun run() {
            if (!isReleased && Engine.idle(editor)) handler.postDelayed(this, IDLE_DELAY)
        }
    }

    @Suppress("unused")
    private fun fromEngineInvalidate() = postInvalidateOnAnimation()

    @Suppress("unused")
    private fun fromEngineNotify(
        code: Int, position: Long, character: Int, modifiers: Int, modificationType: Int, length: Long, linesAdded: Long, line: Long,
        margin: Int, updated: Int, message: Int, wParam: Long, lParam: Long, text: ByteArray?,
    ) {
        onNotification?.invoke(
            EditorNotification(code, position, character, modifiers, modificationType, length, linesAdded, line, margin, updated, message, wParam, lParam, text),
        )
    }

    @Suppress("unused")
    private fun fromEngineStartTimer(reason: Int, millis: Int) {
        fromEngineCancelTimer(reason)
        val timer = object : Runnable {
            override fun run() {
                if (isReleased || timers[reason] !== this) return
                handler.postDelayed(this, millis.toLong())
                Engine.tick(editor, reason)
            }
        }
        timers[reason] = timer
        handler.postDelayed(timer, millis.toLong())
    }

    private fun fromEngineCancelTimer(reason: Int) {
        timers[reason]?.let(handler::removeCallbacks)
        timers[reason] = null
    }

    @Suppress("unused")
    private fun fromEngineSetIdle(on: Boolean) {
        handler.removeCallbacks(idleWork)
        if (on) handler.postDelayed(idleWork, IDLE_DELAY)
    }

    @Suppress("unused")
    private fun fromEngineSetClipboard(text: ByteArray) {
        if (!isCutting) copy(text)
    }

    private fun copy(text: ByteArray): Boolean = try {
        clipboard.setPrimaryClip(ClipData.newPlainText(null, String(text, Charsets.UTF_8)))
        true
    } catch (_: RuntimeException) {
        // Too large for the system's clipboard (about 1 MB): say so instead of failing silently.
        onClipboardRefused?.invoke()
        false
    }

    /** The clipboard already has the text that the engine is cutting. */
    private var isCutting = false

    /** The engine deletes the text whatever the clipboard says, so it goes there first, and stays when it was refused. */
    private fun cut(message: Int): Long {
        val text = when {
            send(Sci.SCI_GETREADONLY) != 0L -> ByteArray(0)
            message == Sci.SCI_CUT -> bytes(Sci.SCI_GETSELTEXT)
            else -> {
                val first = send(Sci.SCI_LINEFROMPOSITION, selectionStart)
                val next = send(Sci.SCI_LINEFROMPOSITION, selectionEnd) + 1
                utf8(send(Sci.SCI_POSITIONFROMLINE, first), if (next < send(Sci.SCI_GETLINECOUNT)) send(Sci.SCI_POSITIONFROMLINE, next) else length)
            }
        }
        if (text.isNotEmpty() && !copy(text)) return 0
        isCutting = true
        try {
            return Engine.send(editor, message, 0, 0)
        } finally {
            isCutting = false
        }
    }

    /** The system refused what was copied or cut; it is too large. */
    var onClipboardRefused: (() -> Unit)? = null

    @Suppress("unused")
    private fun fromEngineClipboardText(): ByteArray? = clipboard.primaryClip?.plainText()?.toByteArray()

    /** Asks for the kind only: reading the text itself makes Android 12 and later announce a paste. */
    @Suppress("unused")
    private fun fromEngineHasClipboardText(): Boolean {
        val description = clipboard.primaryClipDescription ?: return false
        return description.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) || description.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML)
    }

    @Suppress("unused")
    private fun fromEngineFocus() {
        requestFocus()
    }

    // endregion

    private companion object {
        const val LONGEST_WORD = 256
        // Places in the scroll state (Jni.cpp, ScrollState).
        const val X = 0
        const val Y = 1
        const val MAX_X = 2
        const val MAX_Y = 3
        const val WIDTH = 4
        const val HEIGHT = 5
        const val PART_OF_TOP_LINE = 6

        const val TIMERS = 8
        const val IDLE_DELAY = 10L
        const val BAR_SHOWN = 900L
        const val BAR_FADE = 300L
        const val MAXIMUM_FLING = 1_000_000_000f
        const val EDGE = 28f
        const val GRIP = 9f
        const val GRIP_TOUCH = 26f
        const val HANDLE_COLOUR = 0xFF0A7AFF.toInt()
        const val ACCESSIBLE_TEXT = 20_000L
    }
}

/**
 * The text a clip carries itself; null when it has none. Never what its address leads to (coerceToText would read that):
 * the app behind the address could keep the main thread waiting, or send text without end.
 */
internal fun ClipData.plainText(): String? = if (itemCount > 0) getItemAt(0).let { plainText(it.text, it.htmlText) } else null

internal fun plainText(text: CharSequence?, html: String?): String? =
    text?.toString() ?: html?.let { Html.fromHtml(it, Html.FROM_HTML_MODE_LEGACY).toString() }
