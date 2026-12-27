package app.inkpad.core

/** View › Synchronize Scrolling: what the other view shows when this one scrolls. */
data class ScrollSync(
    val vertical: Boolean = false,
    val horizontal: Boolean = false,
    /** The other view's first visible line minus the main view's, when vertical sync was turned on. */
    val lineOffset: Long = 0,
    /** The same for the horizontal scroll position. */
    val xOffset: Long = 0,
) {
    data class Target(val line: Long, val x: Long)

    val isOn: Boolean get() = vertical || horizontal

    /** Where the other view goes when view [from] (0 = main) is at [line] and [x]. */
    fun target(from: Int, line: Long, x: Long): Target {
        val sign = if (from == 0) 1 else -1
        return Target(maxOf(line + sign * lineOffset, 0), maxOf(x + sign * xOffset, 0))
    }
}
