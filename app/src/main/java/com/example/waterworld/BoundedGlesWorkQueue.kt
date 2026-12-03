package com.example.waterworld

/** Cursor for GL work that admits exactly one queued item each time the renderer advances it. */
internal class BoundedGlesWorkQueue<T>(private val items: List<T>) {
    private var cursor = 0

    val completedCount: Int get() = cursor
    val hasNext: Boolean get() = cursor < items.size

    fun takeOne(): T? {
        if (!hasNext) return null
        return items[cursor++]
    }

    fun peekNext(): T? = items.getOrNull(cursor)
}
