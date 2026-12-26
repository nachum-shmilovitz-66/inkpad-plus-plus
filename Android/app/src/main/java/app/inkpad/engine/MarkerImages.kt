package app.inkpad.engine

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/** A fold mark's shape: BBEdit-like small triangles, and a corner on the line that closes a block. */
enum class FoldMark { OPEN, CLOSED, END }

/**
 * The bookmark ball and the fold marks, drawn as in Linux's EditorStyler+Images.swift: RGBA bytes,
 * not premultiplied, top row first, as SCI_MARKERDEFINERGBAIMAGE expects. Edges are smoothed by
 * 4 x 4 supersampling.
 */
object MarkerImages {
    /** Drawn at twice their size, which is what ScintillaView.defineMarkerImage tells the engine. */
    const val SCALE = 2
    const val BOOKMARK_POINTS = 14
    const val FOLD_POINTS = 12
    private const val SAMPLES = 4

    /** The fraction of the pixel at (x, y) for which [inside] holds. */
    private inline fun coverage(x: Int, y: Int, inside: (Double, Double) -> Boolean): Double {
        var hits = 0
        for (sy in 0 until SAMPLES) for (sx in 0 until SAMPLES) {
            if (inside(x + (sx + 0.5) / SAMPLES, y + (sy + 0.5) / SAMPLES)) hits++
        }
        return hits.toDouble() / (SAMPLES * SAMPLES)
    }

    private fun put(pixels: ByteArray, at: Int, red: Double, green: Double, blue: Double, alpha: Double) {
        pixels[at] = (red * 255).roundToInt().toByte()
        pixels[at + 1] = (green * 255).roundToInt().toByte()
        pixels[at + 2] = (blue * 255).roundToInt().toByte()
        pixels[at + 3] = (alpha.coerceIn(0.0, 1.0) * 255).roundToInt().toByte()
    }

    /** A blue ball with a light upper left, ringed in dark blue. */
    fun bookmark(): ByteArray {
        val size = BOOKMARK_POINTS * SCALE
        val pixels = ByteArray(size * size * 4)
        val radius = (BOOKMARK_POINTS - 3.0) * SCALE / 2
        val centre = 1.5 * SCALE + radius
        val light = centre - radius * 0.36
        val ringHalf = SCALE * 0.75 / 2
        for (y in 0 until size) for (x in 0 until size) {
            val fill = coverage(x, y) { px, py -> hypot(px - centre, py - centre) <= radius }
            val ring = coverage(x, y) { px, py -> abs(hypot(px - centre, py - centre) - radius) <= ringHalf }
            if (fill == 0.0 && ring == 0.0) continue
            val t = min(1.0, hypot(x + 0.5 - light, y + 0.5 - light) / radius)
            val alpha = min(1.0, fill + ring * (1 - fill))
            val w = ring / maxOf(alpha, ring)
            fun mix(from: Double, to: Double, edge: Double): Double = (from + (to - from) * t).let { it + (edge - it) * w }
            put(pixels, (y * size + x) * 4, mix(0.53, 0.19, 0.12), mix(0.60, 0.33, 0.22), mix(0.89, 0.80, 0.62), alpha)
        }
        return pixels
    }

    /** A fold mark in a Scintilla colour (BGR). */
    fun fold(shape: FoldMark, colour: Int): ByteArray {
        val size = FOLD_POINTS * SCALE
        val pixels = ByteArray(size * size * 4)
        val m = FOLD_POINTS / 2.0
        val inside: (Double, Double) -> Boolean = when (shape) {
            FoldMark.OPEN -> { x, y -> y in m - 2.25..m + 2.25 && abs(x - m) <= 4 * (m + 2.25 - y) / 4.5 }
            FoldMark.CLOSED -> { x, y -> x in m - 2.25..m + 2.25 && abs(y - m) <= 4 * (m + 2.25 - x) / 4.5 }
            FoldMark.END -> { x, y ->
                (x in m - 3..m - 1 && y in m - 2.25..m + 2.25) || (x in m - 3..m + 3.25 && y in m + 0.25..m + 2.25)
            }
        }
        for (y in 0 until size) for (x in 0 until size) {
            val alpha = coverage(x, y) { px, py -> inside(px / SCALE, py / SCALE) }
            if (alpha > 0) {
                put(
                    pixels, (y * size + x) * 4,
                    (colour and 0xFF) / 255.0, ((colour shr 8) and 0xFF) / 255.0, ((colour shr 16) and 0xFF) / 255.0, alpha,
                )
            }
        }
        return pixels
    }
}
