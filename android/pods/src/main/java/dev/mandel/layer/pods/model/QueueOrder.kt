package dev.mandel.layer.pods.model

/** Pure list moves behind the manual Up Next queue (optimistic state, Undo and drag-to-reorder). */
object QueueOrder {

    /** [list] with the item at [from] moved to [to]; unchanged when either is out of range. */
    fun <T> move(list: List<T>, from: Int, to: Int): List<T> {
        if (from == to || from !in list.indices || to !in list.indices) return list
        return list.toMutableList().apply { add(to, removeAt(from)) }
    }

    /** [current] in the order of [orderedIds]. Unknown ids are ignored; items the caller didn't know about keep their order at the end. */
    fun <T> reorder(current: List<T>, orderedIds: List<String>, id: (T) -> String): List<T> {
        val byId = current.associateBy(id)
        return (orderedIds.mapNotNull(byId::get) + current).distinctBy(id)
    }

    /**
     * Puts [removed] items back at the indices they had before they were all taken out together.
     * Items queued again in the meantime stay where they are; indices past the end append.
     */
    fun <T> restoreAt(current: List<T>, removed: List<IndexedValue<T>>, id: (T) -> String): List<T> {
        val out = current.toMutableList()
        val present = current.mapTo(HashSet(), id)
        for ((index, item) in removed.sortedBy { it.index }) {
            if (present.add(id(item))) out.add(index.coerceIn(0, out.size), item)
        }
        return out
    }

    /**
     * Where a row dragged [offset] px from its slot at [from] would land: it takes a neighbour's
     * place once its leading edge passes that neighbour's midpoint. [heights] are the rows' heights in px.
     */
    fun dragTarget(heights: List<Int>, from: Int, offset: Float): Int {
        if (from !in heights.indices) return from
        var target = from
        var edge = 0f
        if (offset > 0) {
            while (target < heights.lastIndex && offset > edge + heights[target + 1] / 2f) edge += heights[++target]
        } else {
            while (target > 0 && -offset > edge + heights[target - 1] / 2f) edge += heights[--target]
        }
        return target
    }

    /** How far the row at [from] sits from its slot at [to], in px: the heights of the rows it passed. */
    fun slotOffset(heights: List<Int>, from: Int, to: Int): Int = when {
        to > from -> (from + 1..to).sumOf { heights.getOrElse(it) { 0 } }
        else -> -(to until from).sumOf { heights.getOrElse(it) { 0 } }
    }
}
