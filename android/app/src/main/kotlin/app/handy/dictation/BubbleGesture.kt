package app.handy.dictation

import app.handy.core.Activation

/** What a finger on the bubble means. Pure state machine: the view feeds it events and does what it says. */
class BubbleGesture(private val slop: Float, private val cancelDistance: Float) {
    enum class Action { NONE, START_HOLD, STOP, TOGGLE, CANCEL, DRAG_START, DRAG, DROP, HINT_HOLD }

    private enum class Mode { IDLE, DOWN, HOLDING, DRAGGING, DEAD }

    private var mode = Mode.IDLE
    private var startX = 0f
    private var startY = 0f

    val isDragging: Boolean get() = mode == Mode.DRAGGING

    fun down(x: Float, y: Float) {
        mode = Mode.DOWN
        startX = x
        startY = y
    }

    /** The finger rested long enough to count as a hold. */
    fun held(activation: Activation, recording: Boolean): Action {
        if (mode != Mode.DOWN || recording || activation == Activation.TOGGLE) return Action.NONE
        mode = Mode.HOLDING
        return Action.START_HOLD
    }

    fun move(x: Float, y: Float): Action {
        val distance = kotlin.math.hypot(x - startX, y - startY)
        return when (mode) {
            Mode.DOWN -> if (distance > slop) {
                mode = Mode.DRAGGING
                Action.DRAG_START
            } else Action.NONE
            Mode.DRAGGING -> Action.DRAG
            // Sliding away while holding throws the recording away.
            Mode.HOLDING -> if (distance > cancelDistance) {
                mode = Mode.DEAD
                Action.CANCEL
            } else Action.NONE
            else -> Action.NONE
        }
    }

    fun up(activation: Activation): Action {
        val was = mode
        mode = Mode.IDLE
        return when (was) {
            Mode.DOWN -> if (activation == Activation.PUSH_TO_TALK) Action.HINT_HOLD else Action.TOGGLE
            Mode.HOLDING -> Action.STOP
            Mode.DRAGGING -> Action.DROP
            else -> Action.NONE
        }
    }

    /** The system took the touch away. */
    fun interrupted(): Action = when (mode) {
        Mode.HOLDING -> Action.STOP
        Mode.DRAGGING -> Action.DROP
        else -> Action.NONE
    }.also { mode = Mode.IDLE }
}
