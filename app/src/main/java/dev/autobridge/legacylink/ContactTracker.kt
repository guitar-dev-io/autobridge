package dev.autobridge.legacylink

/** One finger in a frame: [x]/[y] are fractions of the device's width and height. */
data class Contact(val id: Int, val x: Float, val y: Float, val down: Boolean = true)

enum class TouchAction { DOWN, POINTER_DOWN, MOVE, POINTER_UP, UP, CANCEL }

/** One step Android's MotionEvent rules allow: every pointer currently on the glass, and what changed. */
data class TouchStep(val action: TouchAction, val actionIndex: Int, val pointers: List<Contact>)

/**
 * Turns frames of contacts (what a digitizer report or the simulator says is on the glass) into the
 * down/move/up sequence a view hierarchy expects. A contact missing from a frame, or marked not
 * down, is lifted.
 */
class ContactTracker {
    private val active = LinkedHashMap<Int, Contact>()

    fun update(frame: List<Contact>): List<TouchStep> {
        val down = frame.filter { it.down }.take(MAX_POINTERS).associateBy { it.id }
        val steps = mutableListOf<TouchStep>()

        for (id in active.keys.toList()) {
            if (id in down) continue
            // The lift position, when the report carries one.
            frame.firstOrNull { it.id == id }?.let { active[id] = it.copy(down = true) }
            val pointers = active.values.toList()
            val index = active.keys.indexOf(id)
            steps += TouchStep(if (pointers.size == 1) TouchAction.UP else TouchAction.POINTER_UP, index, pointers)
            active.remove(id)
        }

        var moved = false
        for ((id, contact) in down) {
            val before = active[id] ?: continue
            if (before != contact) {
                active[id] = contact
                moved = true
            }
        }
        if (moved) steps += TouchStep(TouchAction.MOVE, 0, active.values.toList())

        for ((id, contact) in down) {
            if (id in active) continue
            active[id] = contact
            val pointers = active.values.toList()
            steps += TouchStep(
                if (pointers.size == 1) TouchAction.DOWN else TouchAction.POINTER_DOWN,
                pointers.lastIndex, pointers,
            )
        }
        return steps
    }

    /** Ends a gesture whose device went away, so no view is left thinking a finger is down. */
    fun cancel(): List<TouchStep> {
        if (active.isEmpty()) return emptyList()
        val step = TouchStep(TouchAction.CANCEL, 0, active.values.toList())
        active.clear()
        return listOf(step)
    }

    companion object {
        const val MAX_POINTERS = 10
    }
}
