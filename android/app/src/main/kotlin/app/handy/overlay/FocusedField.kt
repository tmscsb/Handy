package app.handy.overlay

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Finds the text field that has focus. Browsers and web views hide it: Android then reports only
 * the view around the page, and the real field is somewhere inside.
 */
class FocusedField(private val service: AccessibilityService) {
    @Volatile private var last: AccessibilityNodeInfo? = null

    fun onEvent(event: AccessibilityEvent) {
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED) last = event.source
    }

    /** The field, or whatever else has focus. */
    fun find(): AccessibilityNodeInfo? {
        val focus = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return null
        if (focus.isEditable) return focus
        val known = last?.takeIf { it.packageName == focus.packageName && it.refresh() && isField(it) }
        return known ?: search(focus) ?: focus
    }

    private fun isField(node: AccessibilityNodeInfo) = node.isFocused && node.isEditable

    private fun search(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque(listOf(root))
        var seen = 0
        while (queue.isNotEmpty() && seen++ < MAX_NODES) {
            val node = queue.removeFirst()
            if (isField(node)) return node
            for (i in 0 until node.childCount) node.getChild(i)?.let(queue::addLast)
        }
        return null
    }

    private companion object {
        const val MAX_NODES = 600
    }
}
