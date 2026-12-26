package app.inkpad.engine

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface

/**
 * What Scintilla's Android surface (PlatAndroid.cpp) draws with. Coordinates are the editor's own
 * units; the canvas is already scaled to the screen. Colours are ARGB; a transparent one is skipped.
 * The names and signatures are looked up from C++ (Bridge.cpp).
 */
internal object NativeCanvas {
    private val fill = Paint()
    private val shape = Paint(Paint.ANTI_ALIAS_FLAG)
    private val images = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val pixels = Paint()
    private val outline = Path()
    private val rect = RectF()

    /** Screen pixels in one of the editor's units; the view sets it before it draws. */
    var pixelsPerUnit = 1f

    /** The nearest whole pixel, so that neighbouring backgrounds meet exactly at any screen density. */
    private fun snap(value: Float): Float = Math.round(value * pixelsPerUnit) / pixelsPerUnit

    @JvmStatic
    fun newFont(face: String, size: Float, weight: Int, italic: Boolean): Paint =
        Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG).apply {
            val family = Typeface.create(EditorFonts.family(face), Typeface.NORMAL)
            typeface = Typeface.create(family, weight.coerceIn(1, 1000), italic)
            textSize = size.coerceIn(1f, 500f)
            // Scintilla places every character by itself: "fi" must stay two of them.
            fontFeatureSettings = "'liga' 0, 'clig' 0"
        }

    /** [ascent, descent, average width], all positive. */
    @JvmStatic
    fun metrics(font: Paint, values: FloatArray) {
        val m = font.fontMetrics
        values[0] = -m.ascent
        values[1] = m.descent
        values[2] = font.measureText("n")
    }

    @JvmStatic
    fun measure(font: Paint, text: CharArray, count: Int, widths: FloatArray) {
        font.getTextWidths(text, 0, count, widths)
    }

    @JvmStatic
    fun text(canvas: Canvas, font: Paint, text: CharArray, count: Int, x: Float, baseline: Float, colour: Int) {
        font.color = colour
        canvas.drawText(text, 0, count, x, baseline, font)
    }

    @JvmStatic
    fun fillRect(canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float, colour: Int) {
        if (colour ushr 24 == 0) return
        fill.color = colour
        canvas.drawRect(snap(left), snap(top), snap(right), snap(bottom), fill)
    }

    @JvmStatic
    fun path(canvas: Canvas, points: FloatArray, count: Int, closed: Boolean, fillColour: Int, strokeColour: Int, width: Float) {
        outline.rewind()
        outline.moveTo(points[0], points[1])
        for (i in 2 until count - 1 step 2) outline.lineTo(points[i], points[i + 1])
        if (closed) outline.close()
        paint(fillColour, strokeColour, width) { canvas.drawPath(outline, it) }
    }

    @JvmStatic
    fun ellipse(canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float, fillColour: Int, strokeColour: Int, width: Float) {
        paint(fillColour, strokeColour, width) { canvas.drawOval(left, top, right, bottom, it) }
    }

    @JvmStatic
    fun roundRect(
        canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float, radius: Float, fillColour: Int, strokeColour: Int, width: Float,
    ) {
        val inset = width / 2
        rect.set(left + inset, top + inset, right - inset, bottom - inset)
        paint(fillColour, strokeColour, width) { canvas.drawRoundRect(rect, radius, radius, it) }
    }

    private inline fun paint(fillColour: Int, strokeColour: Int, width: Float, draw: (Paint) -> Unit) {
        if (fillColour ushr 24 != 0) {
            shape.style = Paint.Style.FILL
            shape.color = fillColour
            draw(shape)
        }
        if (strokeColour ushr 24 != 0 && width > 0) {
            shape.style = Paint.Style.STROKE
            shape.strokeWidth = width
            shape.color = strokeColour
            draw(shape)
        }
    }

    @JvmStatic
    fun gradient(canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float, colours: IntArray, places: FloatArray, vertical: Boolean) {
        fill.shader = LinearGradient(left, top, if (vertical) left else right, if (vertical) bottom else top, colours, places, Shader.TileMode.CLAMP)
        fill.color = OPAQUE
        canvas.drawRect(left, top, right, bottom, fill)
        fill.shader = null
    }

    @JvmStatic
    fun newImage(colours: IntArray, width: Int, height: Int): Bitmap = Bitmap.createBitmap(colours, width, height, Bitmap.Config.ARGB_8888)

    @JvmStatic
    fun image(canvas: Canvas, image: Bitmap, left: Float, top: Float, right: Float, bottom: Float) {
        rect.set(left, top, right, bottom)
        canvas.drawBitmap(image, null, rect, images)
    }

    /** A small off-screen picture (Scintilla's dotted patterns). */
    @JvmStatic
    fun newPixmap(width: Int, height: Int): Bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)

    @JvmStatic
    fun canvasFor(pixmap: Bitmap): Canvas = Canvas(pixmap)

    @JvmStatic
    fun pattern(canvas: Canvas, pixmap: Bitmap, left: Float, top: Float, right: Float, bottom: Float) {
        fill.shader = BitmapShader(pixmap, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        fill.color = OPAQUE
        canvas.drawRect(left, top, right, bottom, fill)
        fill.shader = null
    }

    /** Draws the part of the pixmap from (x, y) that fills the rectangle. */
    @JvmStatic
    fun copy(canvas: Canvas, pixmap: Bitmap, left: Float, top: Float, right: Float, bottom: Float, x: Float, y: Float) {
        val shader = BitmapShader(pixmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        shader.setLocalMatrix(Matrix().apply { setTranslate(left - x, top - y) })
        pixels.shader = shader
        canvas.drawRect(left, top, minOf(right, left - x + pixmap.width), minOf(bottom, top - y + pixmap.height), pixels)
        pixels.shader = null
    }

    @JvmStatic
    fun clip(canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float) {
        canvas.save()
        canvas.clipRect(snap(left), snap(top), snap(right), snap(bottom))
    }

    /** As [clip], with the rectangle's corner as the new origin: a window inside the editor. */
    @JvmStatic
    fun window(canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float) {
        clip(canvas, left, top, right, bottom)
        canvas.translate(left, top)
    }

    @JvmStatic
    fun restore(canvas: Canvas) {
        canvas.restore()
    }

    private const val OPAQUE = 0xFF000000.toInt()
}
