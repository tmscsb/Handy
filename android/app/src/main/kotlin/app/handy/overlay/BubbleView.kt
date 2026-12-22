package app.handy.overlay

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import app.handy.R
import kotlin.math.pow

/**
 * The floating bubble: Handy's hand at rest, desktop Handy's recording pill while dictating. The
 * pill grows out of the screen edge it sits on; [onWidth] tells the window how wide it must be.
 */
@SuppressLint("ViewConstructor")
class BubbleView(context: Context) : FrameLayout(context) {
    sealed interface Face {
        data object Rest : Face
        data class Recording(val held: Boolean) : Face
        data class Working(val label: String) : Face
        data class Message(val text: String, val isError: Boolean) : Face
    }

    var onWidth: (Int) -> Unit = {}
    var onTouch: (MotionEvent) -> Unit = {}
    var onCancel: () -> Unit = {}
    var onStop: () -> Unit = {}

    var onRight = true
        set(value) {
            if (field == value) return
            field = value
            arrange()
            place()
        }

    var palette = Palette.Light
        set(value) {
            if (field == value) return
            field = value
            recolor()
        }

    private val density = resources.displayMetrics.density
    private fun dp(value: Float) = (value * density).toInt()

    val restSize = dp(56f)
    private val inset = 4 * density
    private var shown = restSize.toFloat()
    private var animator: ValueAnimator? = null
    private var face: Face = Face.Rest
    private var startedAt = 0L

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    private val hand = icon(R.drawable.hand, 13f)
    private val wave = WaveView(context)
    private val dot = View(context)
    private val timer = label(12f).apply { fontFeatureSettings = "tnum" }
    private val cancel = button(R.drawable.ic_close, R.string.bubble_cancel) { onCancel() }
    private val stop = button(R.drawable.ic_check, R.string.bubble_done) { onStop() }
    private val recording = row()
    private val spinner = SpinnerView(context)
    private val workingLabel = label(13f)
    private val workingCancel = button(R.drawable.ic_close, R.string.bubble_cancel) { onCancel() }
    private val working = row()
    private val badge = label(12f).apply { gravity = Gravity.CENTER; text = "!" }
    private val message = label(13f)
    private val messageRow = row()

    private val tick = object : Runnable {
        override fun run() {
            val seconds = (SystemClock.elapsedRealtime() - startedAt) / 1000
            timer.text = resources.getString(R.string.bubble_time, seconds / 60, seconds % 60)
            postDelayed(this, 250)
        }
    }
    private val fade = Runnable { animate().alpha(REST_ALPHA).setDuration(400).start() }

    init {
        setWillNotDraw(false)
        // Otherwise a grey square shows behind it after a key press.
        defaultFocusHighlightEnabled = false
        val square = dp(44f)
        timer.gravity = Gravity.CENTER
        cancel.layoutParams = LinearLayout.LayoutParams(square, square)
        dot.layoutParams = LinearLayout.LayoutParams(dp(8f), dp(8f)).apply { marginStart = dp(12f); marginEnd = dp(12f) }
        wave.layoutParams = LinearLayout.LayoutParams(0, dp(24f), 1f)
        timer.layoutParams = LinearLayout.LayoutParams(dp(38f), LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(5f); marginEnd = dp(5f) }
        stop.layoutParams = LinearLayout.LayoutParams(square, square)
        spinner.layoutParams = LinearLayout.LayoutParams(dp(18f), dp(18f)).apply { marginStart = dp(12f); marginEnd = dp(12f) }
        workingLabel.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        workingCancel.layoutParams = LinearLayout.LayoutParams(square, square)
        arrange()
        messageRow.apply {
            addView(badge, LinearLayout.LayoutParams(dp(18f), dp(18f)).apply { marginStart = dp(16f); marginEnd = dp(8f) })
            addView(message, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(16f) })
        }
        addView(hand, LayoutParams(restSize, restSize))
        for (row in listOf(recording, working, messageRow)) addView(row, LayoutParams(0, restSize))
        workingLabel.accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        message.accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        contentDescription = resources.getString(R.string.bubble_dictate)
        isClickable = true
        recolor()
        show(Face.Rest, animate = false)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        onTouch(event)
        return true
    }

    /** TalkBack and switch access click instead of touching. */
    override fun performClick(): Boolean {
        super.performClick()
        onStop()
        return true
    }

    fun show(next: Face, animate: Boolean = true) {
        val was = face
        face = next
        hand.visibility = if (next == Face.Rest) VISIBLE else GONE
        recording.visibility = if (next is Face.Recording) VISIBLE else GONE
        working.visibility = if (next is Face.Working) VISIBLE else GONE
        messageRow.visibility = if (next is Face.Message) VISIBLE else GONE

        removeCallbacks(tick)
        removeCallbacks(fade)
        animate().cancel()
        alpha = 1f
        val target = when (next) {
            Face.Rest -> {
                postDelayed(fade, REST_AFTER_MS)
                restSize
            }
            is Face.Recording -> {
                cancel.visibility = if (next.held) GONE else VISIBLE
                dot.visibility = if (next.held) VISIBLE else GONE
                if (was !is Face.Recording) {
                    startedAt = SystemClock.elapsedRealtime()
                    wave.reset()
                }
                tick.run()
                dp(if (next.held) 204f else 216f)
            }
            is Face.Working -> {
                workingLabel.text = next.label
                dp(204f)
            }
            is Face.Message -> {
                message.text = next.text
                badge.background = oval(if (next.isError) palette.error else palette.pink)
                badge.setTextColor((if (next.isError) palette.background else 0xFF382731).toInt())
                val text = message.paint.measureText(next.text).toInt() + dp(76f)
                text.coerceAtMost(minOf(dp(320f), resources.displayMetrics.widthPixels - dp(24f)))
            }
        }
        spinner.running = next is Face.Working
        resize(target, animate)
    }

    fun level(value: Float) {
        if (face is Face.Recording) wave.push(value)
    }

    /** Full strength while the finger is on it. */
    fun wake() {
        removeCallbacks(fade)
        animate().cancel()
        alpha = 1f
    }

    fun rest() {
        if (face == Face.Rest) postDelayed(fade, REST_AFTER_MS)
    }

    private fun resize(target: Int, animate: Boolean) {
        for (row in listOf(recording, working, messageRow)) {
            if (row.visibility == VISIBLE) row.layoutParams = (row.layoutParams as LayoutParams).apply { width = target }
        }
        place()
        animator?.cancel()
        if (!animate || !ValueAnimator.areAnimatorsEnabled()) {
            shown = target.toFloat()
            onWidth(target)
            invalidate()
            return
        }
        // The window must hold the wider of the two while the pill moves between them.
        onWidth(maxOf(target, shown.toInt()))
        animator = ValueAnimator.ofFloat(shown, target.toFloat()).apply {
            duration = 320
            interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
            addUpdateListener {
                shown = it.animatedValue as Float
                invalidate()
                if (it.animatedFraction == 1f) onWidth(target)
            }
            start()
        }
        for (child in listOf(hand, recording, working, messageRow)) {
            if (child.visibility == VISIBLE) {
                child.alpha = 0f
                child.animate().alpha(1f).setDuration(200).start()
            }
        }
    }

    /**
     * The finger is over the edge where the hand was. That is where "done" belongs, and where
     * "cancel" must never be: a second tap would throw the dictation away.
     */
    private fun arrange() {
        for ((row, inwards) in listOf(recording to listOf(stop, timer, wave, dot, cancel), working to listOf(spinner, workingLabel, workingCancel))) {
            row.removeAllViews()
            for (child in if (onRight) inwards.reversed() else inwards) row.addView(child)
        }
    }

    private fun place() {
        val side = if (onRight) Gravity.RIGHT else Gravity.LEFT
        for (child in listOf(hand, recording, working, messageRow)) {
            child.layoutParams = (child.layoutParams as LayoutParams).apply { gravity = side or Gravity.CENTER_VERTICAL }
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val left = if (onRight) width - shown else 0f
        val radius = height / 2f - inset
        val box = floatArrayOf(left + inset, inset, left + shown - inset, height - inset)
        fill.setShadowLayer(3 * density, 0f, density, 0x33000000)
        canvas.drawRoundRect(box[0], box[1], box[2], box[3], radius, radius, fill)
        canvas.drawRoundRect(box[0], box[1], box[2], box[3], radius, radius, edge)
    }

    private fun recolor() {
        fill.color = palette.background.toInt()
        edge.color = palette.line.toInt()
        edge.strokeWidth = density
        hand.imageTintList = ColorStateList.valueOf(palette.text.toInt())
        for (view in listOf(timer, workingLabel, message)) view.setTextColor(palette.text.toInt())
        for (view in listOf(cancel, workingCancel)) view.imageTintList = ColorStateList.valueOf(palette.ink2.toInt())
        stop.imageTintList = ColorStateList.valueOf(0xFF382731.toInt())
        stop.background = RippleDrawable(ColorStateList.valueOf(0x33000000), GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(palette.pink.toInt())
            setSize(dp(32f), dp(32f))
        }.let { android.graphics.drawable.InsetDrawable(it, dp(6f)) }, null)
        dot.background = oval(palette.pink)
        wave.color = palette.pink.toInt()
        spinner.color = palette.pink.toInt()
        invalidate()
    }

    private fun oval(color: Long) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color.toInt())
    }

    private fun icon(drawable: Int, padding: Float) = ImageView(context).apply {
        setImageResource(drawable)
        setPadding(dp(padding), dp(padding), dp(padding), dp(padding))
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun button(drawable: Int, description: Int, onClick: () -> Unit) = icon(drawable, 13f).apply {
        contentDescription = resources.getString(description)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        setOnClickListener { onClick() }
    }

    private fun label(size: Float) = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, size)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
    }

    private fun row() = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(6f), 0, dp(6f), 0)
        // The clock always reads left to right.
        layoutDirection = LAYOUT_DIRECTION_LTR
    }

    private companion object {
        const val REST_ALPHA = 0.6f
        const val REST_AFTER_MS = 2_500L
    }
}

/** The last moments of loudness as bars, newest on the right. */
private class WaveView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val levels = FloatArray(BARS)
    private var smooth = 0f

    var color: Int
        get() = paint.color
        set(value) {
            paint.color = value
            invalidate()
        }

    fun reset() {
        levels.fill(0f)
        smooth = 0f
    }

    fun push(level: Float) {
        smooth = smooth * 0.4f + level * 0.6f
        levels.copyInto(levels, 0, 1)
        levels[BARS - 1] = smooth
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val step = width.toFloat() / BARS
        val bar = step * 0.55f
        for (i in 0 until BARS) {
            val size = (0.14f + levels[i].pow(0.8f) * 0.86f) * height
            val x = i * step + (step - bar) / 2
            canvas.drawRoundRect(x, (height - size) / 2, x + bar, (height + size) / 2, bar / 2, bar / 2, paint)
        }
    }

    private companion object {
        const val BARS = 14
    }
}

private class SpinnerView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 2 * resources.displayMetrics.density
    }

    var color: Int by paint::color

    var running = false
        set(value) {
            field = value
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        val pad = paint.strokeWidth
        val angle = (SystemClock.uptimeMillis() % 900) * 0.4f
        canvas.drawArc(pad, pad, width - pad, height - pad, angle, 260f, false, paint)
        if (running) postInvalidateOnAnimation()
    }
}
