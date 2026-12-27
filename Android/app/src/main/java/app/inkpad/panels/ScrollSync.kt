package app.inkpad.panels

/**
 * Synchronize Vertical / Horizontal Scrolling: the offset between the two views is taken when the
 * option is turned on, and kept as the focused view scrolls (upstream's _syncInfo).
 */
data class ScrollSync(
    val vertical: Boolean = false,
    val horizontal: Boolean = false,
    /** Other view's first visible line minus the main view's, when vertical sync was turned on. */
    val lineOffset: Int = 0,
    /** The same for the horizontal scroll position, in pixels. */
    val xOffset: Int = 0,
) {
    data class Target(val line: Int, val x: Int)

    val isOn: Boolean get() = vertical || horizontal

    /** Where the other view goes when view [from] (0 = main) is at [line] / [x]. */
    fun target(from: Int, line: Int, x: Int): Target {
        val sign = if (from == 0) 1 else -1
        return Target(maxOf(line + sign * lineOffset, 0), maxOf(x + sign * xOffset, 0))
    }
}
