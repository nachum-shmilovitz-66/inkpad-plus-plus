package app.inkpad.core

/**
 * Which documents a view shows, which one is active, and what happens to the selection when tabs are
 * added, closed or reordered. Immutable: a change gives a new list, so the screen follows it as state.
 */
data class TabList<T>(val items: List<T> = emptyList(), /** Null only while the list is empty. */ val activeIndex: Int? = null) {
    val size: Int get() = items.size
    val isEmpty: Boolean get() = items.isEmpty()
    val active: T? get() = activeIndex?.let(items::getOrNull)

    /** Appends and activates, as opening a file in upstream does. */
    fun append(item: T) = TabList(items + item, items.size)

    /**
     * Closing the active tab activates the one to its right, or to its left at the end; closing
     * another one keeps the active document active.
     */
    fun remove(index: Int): TabList<T> {
        if (index !in items.indices) return this
        val left = items.filterIndexed { i, _ -> i != index }
        val current = activeIndex ?: return TabList(left, null)
        return TabList(
            left,
            when {
                left.isEmpty() -> null
                index < current -> current - 1
                index == current -> minOf(current, left.lastIndex)
                else -> current
            },
        )
    }

    fun select(index: Int) = if (index in items.indices) copy(activeIndex = index) else this

    /** Ctrl+Tab wraps around, like upstream's next and previous tab. */
    fun selectNext() = step(1)
    fun selectPrevious() = step(-1)

    private fun step(by: Int) = activeIndex?.let { copy(activeIndex = Math.floorMod(it + by, items.size)) } ?: this

    /** Dragging a tab: the active document stays the active one. */
    fun move(from: Int, to: Int): TabList<T> {
        if (from !in items.indices) return this
        val target = to.coerceIn(items.indices)
        if (from == target) return this
        val moved = items.toMutableList().apply { add(target, removeAt(from)) }
        return TabList(
            moved,
            activeIndex?.let { current ->
                when {
                    current == from -> target
                    from < current && target >= current -> current - 1
                    from > current && target <= current -> current + 1
                    else -> current
                }
            },
        )
    }
}
