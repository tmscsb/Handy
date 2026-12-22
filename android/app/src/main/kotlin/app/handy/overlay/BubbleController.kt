package app.handy.overlay

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.SystemClock
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.TextView
import app.handy.HandyApp
import app.handy.MainActivity
import app.handy.R
import app.handy.core.BubbleMode
import app.handy.core.ThemeMode
import app.handy.dictation.BubbleGesture
import app.handy.dictation.BubbleGesture.Action
import app.handy.dictation.DictationState
import app.handy.dictation.Notice
import app.handy.ui.text
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** Places the bubble on screen, decides when it is visible and turns touches into dictation. */
class BubbleController(
    private val service: AccessibilityService,
    private val app: HandyApp,
    private val inserter: TextInserter,
    private val scope: CoroutineScope,
) {
    private val windows = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val dictation = app.dictation
    private val density = service.resources.displayMetrics.density
    private val view = BubbleView(service)
    private val gesture = BubbleGesture(
        slop = ViewConfiguration.get(service).scaledTouchSlop.toFloat(),
        cancelDistance = 110 * density,
    )

    private val params = overlayParams(view.restSize, view.restSize).apply { gravity = Gravity.TOP or Gravity.RIGHT }
    private var attached = false
    private var notice: Notice? = null
    private var noticeJob: Job? = null
    private var holdJob: Job? = null

    private var editing = false
    private var keyboardTop: Int? = null

    private var grabX = 0f
    private var grabY = 0f
    private var snooze: TextView? = null

    fun attach() {
        view.onWidth = { width ->
            if (params.width != width) {
                params.width = width
                apply()
            }
        }
        view.onTouch = ::touched
        view.onCancel = dictation::cancel
        view.onStop = {
            if (notice != null) dismissNotice() else dictation.toggle(inserter.target())
        }
        view.visibility = View.GONE
        view.onRight = app.settings.value.bubbleOnRight
        windows.addView(view, params)
        attached = true
        reposition()

        scope.launch {
            combine(dictation.state, app.engine.loading) { state, loading -> state to loading }.collect { (state, loading) ->
                if (state != DictationState.Idle) notice = null
                render(state, loading)
            }
        }
        scope.launch {
            var was: DictationState = DictationState.Idle
            dictation.state.collect { state ->
                when {
                    state is DictationState.Recording -> buzz(HapticFeedbackConstants.LONG_PRESS)
                    was is DictationState.Recording && state == DictationState.Working ->
                        buzz(HapticFeedbackConstants.CONFIRM)
                }
                was = state
            }
        }
        scope.launch { dictation.level.collect(view::level) }
        scope.launch { dictation.notices.collect(::showNotice) }
        scope.launch {
            app.settings.flow.collect {
                view.palette = Palette.of(isDark(it.theme))
                refresh()
            }
        }
        scope.launch { app.snoozedUntil.collect { refresh() } }
    }

    fun detach() {
        attached = false
        dictation.cancel()
        hideSnooze()
        windows.removeView(view)
    }

    fun fieldChanged(editing: Boolean, keyboardTop: Int?) {
        if (this.editing == editing && this.keyboardTop == keyboardTop) return
        this.editing = editing
        this.keyboardTop = keyboardTop
        refresh()
        if (!gesture.isDragging) reposition()
    }

    private fun isDark(mode: ThemeMode) = when (mode) {
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
        ThemeMode.SYSTEM -> service.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    }

    /** Dictating or saying something keeps it up even when the field is gone. */
    private fun refresh() {
        val wanted = app.settings.value.onboardingCompleted && System.currentTimeMillis() >= app.snoozedUntil.value &&
            when (app.settings.value.bubbleMode) {
                BubbleMode.TEXT_FIELD -> editing
                BubbleMode.KEYBOARD -> editing && keyboardTop != null
                BubbleMode.ALWAYS -> true
                BubbleMode.NEVER -> false
            }
        val visible = wanted || dictation.state.value != DictationState.Idle || notice != null || gesture.isDragging
        view.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun render(state: DictationState, loading: Boolean) {
        val current = notice
        view.show(
            when {
                state is DictationState.Recording -> BubbleView.Face.Recording(state.held)
                state == DictationState.Working -> BubbleView.Face.Working(
                    service.getString(if (loading) R.string.bubble_loading else R.string.bubble_transcribing),
                )
                current != null -> BubbleView.Face.Message(service.getString(current.text), current.isError)
                else -> BubbleView.Face.Rest
            },
        )
        refresh()
    }

    private fun showNotice(next: Notice) {
        notice = next
        render(dictation.state.value, false)
        noticeJob?.cancel()
        noticeJob = scope.launch {
            delay(if (next.isError) 5_000 else 3_000)
            dismissNotice(open = false)
        }
    }

    private fun dismissNotice(open: Boolean = true) {
        val was = notice ?: return
        noticeJob?.cancel()
        notice = null
        render(dictation.state.value, false)
        // These can only be fixed in the app.
        if (open && (was == Notice.MIC_PERMISSION || was == Notice.MODEL_MISSING)) {
            service.startActivity(Intent(service, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private fun buzz(kind: Int) {
        if (app.settings.value.haptics) view.performHapticFeedback(kind)
    }

    // ---- touch -----------------------------------------------------------------------------

    private fun touched(event: MotionEvent) {
        val activation = app.settings.value.activation
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                view.wake()
                grabX = event.rawX
                grabY = event.rawY
                gesture.down(event.rawX, event.rawY)
                holdJob?.cancel()
                holdJob = scope.launch {
                    delay(HOLD_MS)
                    if (notice == null) act(gesture.held(activation, dictation.state.value != DictationState.Idle), event)
                }
            }
            MotionEvent.ACTION_MOVE -> act(gesture.move(event.rawX, event.rawY), event)
            MotionEvent.ACTION_UP -> {
                holdJob?.cancel()
                val action = gesture.up(activation)
                if (notice != null && (action == Action.TOGGLE || action == Action.HINT_HOLD)) dismissNotice() else act(action, event)
                view.rest()
            }
            MotionEvent.ACTION_CANCEL -> {
                holdJob?.cancel()
                act(gesture.interrupted(), event)
                view.rest()
            }
        }
    }

    private fun act(action: Action, event: MotionEvent) {
        when (action) {
            Action.NONE -> Unit
            Action.START_HOLD -> dictation.start(held = true, inserter.target())
            Action.STOP -> dictation.stop()
            Action.TOGGLE -> dictation.toggle(inserter.target())
            Action.CANCEL -> dictation.cancel()
            // In push-to-talk mode a tap still ends a recording that is somehow running.
            Action.HINT_HOLD -> if (dictation.state.value is DictationState.Recording) dictation.stop() else dictation.notify(Notice.HOLD_TO_TALK)
            Action.DRAG_START -> {
                holdJob?.cancel()
                if (dictation.state.value == DictationState.Idle) showSnooze()
                drag(event)
            }
            Action.DRAG -> drag(event)
            Action.DROP -> drop(event)
        }
    }

    // ---- position --------------------------------------------------------------------------

    private fun screen(): Rect = windows.maximumWindowMetrics.bounds

    /** Room the bubble may use, clear of the system bars and the keyboard. */
    private fun verticalRange(screen: Rect): IntRange {
        val bars = windows.maximumWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
        )
        // The row on top of the keyboard is where chat apps keep their Send button.
        val keyboard = keyboardTop?.minus(COMPOSER_DP.px) ?: Int.MAX_VALUE
        val bottom = minOf(screen.bottom - bars.bottom, keyboard) - view.restSize - MARGIN_DP.px
        val top = bars.top + MARGIN_DP.px
        return top..maxOf(top, bottom)
    }

    fun reposition() {
        val screen = screen()
        val settings = app.settings.value
        view.onRight = settings.bubbleOnRight
        params.gravity = Gravity.TOP or if (settings.bubbleOnRight) Gravity.RIGHT else Gravity.LEFT
        params.x = MARGIN_DP.px
        params.y = (settings.bubbleHeight * screen.height()).toInt().coerceIn(verticalRange(screen))
        view.palette = Palette.of(isDark(settings.theme))
        apply()
    }

    private fun drag(event: MotionEvent) {
        val screen = screen()
        val half = view.restSize / 2
        val center = event.rawX.toInt()
        params.x = (if (view.onRight) screen.width() - center - half else center - half).coerceIn(0, screen.width() - view.restSize)
        params.y = (event.rawY.toInt() - half).coerceIn(0, screen.height() - view.restSize)
        apply()
        snooze?.isActivated = overSnooze(event)
        snooze?.alpha = if (overSnooze(event)) 1f else 0.85f
    }

    private fun drop(event: MotionEvent) {
        val snoozing = snooze != null && overSnooze(event)
        hideSnooze()
        if (snoozing) {
            app.snoozedUntil.value = System.currentTimeMillis() + SNOOZE_MS
            reposition()
            dictation.notify(Notice.SNOOZED)
            return
        }
        val screen = screen()
        app.settings.update {
            it.copy(bubbleOnRight = event.rawX > screen.width() / 2, bubbleHeight = params.y.toFloat() / screen.height())
        }
        reposition()
    }

    private fun apply() {
        if (attached) windows.updateViewLayout(view, params)
    }

    // ---- "hide for an hour" ----------------------------------------------------------------

    private fun overSnooze(event: MotionEvent): Boolean {
        val screen = screen()
        return event.rawY > screen.height() - 150 * density && kotlin.math.abs(event.rawX - screen.width() / 2) < 110 * density
    }

    private fun showSnooze() {
        if (snooze != null) return
        val palette = view.palette
        val label = TextView(service).apply {
            setText(R.string.bubble_snooze)
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(palette.background.toInt())
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 26 * density
                setColor(palette.text.toInt())
            }
        }
        windows.addView(label, overlayParams((190 * density).toInt(), (52 * density).toInt()).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = (64 * density).toInt()
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        })
        snooze = label
    }

    private fun hideSnooze() {
        snooze?.let(windows::removeView)
        snooze = null
    }

    private fun overlayParams(width: Int, height: Int) = WindowManager.LayoutParams(
        width, height, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
        PixelFormat.TRANSLUCENT,
    ).apply {
        title = "Handy"
        fitInsetsTypes = 0
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
    }

    private val Int.px: Int get() = (this * density).toInt()

    private companion object {
        const val HOLD_MS = 300L
        const val COMPOSER_DP = 60
        const val MARGIN_DP = 6
        const val SNOOZE_MS = 60 * 60 * 1000L
    }
}
