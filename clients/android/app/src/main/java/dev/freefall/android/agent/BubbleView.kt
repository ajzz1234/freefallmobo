package dev.freefall.android.agent

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.freefall.android.R

/**
 * The floating pill over other apps: a frosted glass capsule with a state dot,
 * the status, push to talk and Stop (Resume after a stop), and below them the
 * latest reply in small text, so a muted phone still shows what Freefall said.
 *
 * Android gives an accessibility overlay no way to blur the apps behind it
 * (window background blur is only for an app's own windows), so the glass is
 * a translucent tint with a light top sheen and a bright rim, readable over
 * any screen.
 */
@SuppressLint("ViewConstructor")
class BubbleView(ctx: Context, private val actions: Actions) : LinearLayout(ctx) {
    interface Actions {
        fun talkDown()
        fun talkUp()
        fun stopPressed()
        fun resumePressed()
    }

    enum class State { IDLE, WORKING, LISTENING, STOPPED }

    private val density = ctx.resources.displayMetrics.density
    private fun dp(v: Float) = (v * density).toInt()
    val dark = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private val ink = if (dark) Color.WHITE else 0xFF1D1B22.toInt()
    private val softInk = if (dark) 0xD9FFFFFF.toInt() else 0xFF433C52.toInt()
    private val accent = 0xFFF7B6F2.toInt()

    private val dot = View(ctx)
    /** The status line; dragging it moves the pill, a tap opens the app. */
    val handle: TextView
    private val reply: TextView
    private val micIcon = ImageView(ctx)
    private val mic: FrameLayout
    private val stopIcon = ImageView(ctx)
    private val stop: FrameLayout
    var state = State.IDLE
        private set
    private var talking = false

    init {
        orientation = VERTICAL
        background = glass(26f)
        setPadding(dp(14f), dp(7f), dp(7f), dp(7f))
        elevation = 10 * density
        clipToOutline = false

        val row = LinearLayout(ctx).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        dot.background = circle(stateColor(State.IDLE))
        row.addView(dot, LayoutParams(dp(9f), dp(9f)).apply { marginEnd = dp(9f) })
        handle = TextView(ctx).apply {
            text = "Freefall"; setTextColor(ink); textSize = 13.5f; isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END; maxWidth = dp(170f)
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, 500, false)
            setShadowLayer(if (dark) 4f else 0f, 0f, 1f, 0x66000000)
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(handle, LayoutParams(LayoutParams.WRAP_CONTENT, dp(38f)))

        mic = iconButton(micIcon, R.drawable.ic_ff_mic, "Talk: tap, or hold")
        setMicLook(false)
        mic.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().scaleX(1.12f).scaleY(1.12f).setDuration(140).start()
                    actions.talkDown()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(200).start()
                    if (e.actionMasked == MotionEvent.ACTION_UP) v.performClick()
                    actions.talkUp()
                }
            }
            true
        }
        row.addView(mic, LayoutParams(dp(38f), dp(38f)).apply { marginStart = dp(10f) })

        stop = iconButton(stopIcon, R.drawable.ic_ff_stop, "Stop")
        setStopLook()
        stop.setOnClickListener {
            it.animate().scaleX(0.9f).scaleY(0.9f).setDuration(90).withEndAction {
                it.animate().scaleX(1f).scaleY(1f).setDuration(160).start()
            }.start()
            if (state == State.STOPPED) actions.resumePressed() else actions.stopPressed()
        }
        row.addView(stop, LayoutParams(dp(38f), dp(38f)).apply { marginStart = dp(6f) })
        addView(row)

        reply = TextView(ctx).apply {
            setTextColor(softInk); textSize = 12.5f; maxLines = 4; ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(272f); setLineSpacing(0f, 1.12f); visibility = GONE
            setPadding(dp(2f), dp(1f), dp(8f), dp(5f))
            setShadowLayer(if (dark) 3f else 0f, 0f, 1f, 0x55000000)
        }
        addView(reply, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }

    // ---------------------------------------------------------------- state

    fun setStatus(text: String) {
        handle.text = text
    }

    fun setState(s: State) {
        if (s == state) return
        state = s
        dot.background = circle(stateColor(s))
        dot.animate().cancel()
        dot.alpha = 1f
        if (s == State.WORKING || s == State.LISTENING) pulse()
        setStopLook()
    }

    fun setTalking(on: Boolean) {
        if (on == talking) return
        talking = on
        setMicLook(on)
        if (on) setState(State.LISTENING)
    }

    /** Show the latest reply in small text; null or blank hides it. */
    fun setReply(text: String?) {
        val t = text?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
        reply.text = t
        reply.visibility = if (t.isEmpty()) GONE else VISIBLE
    }

    val replyShown: Boolean get() = reply.visibility == VISIBLE

    private fun pulse() {
        dot.animate().alpha(0.35f).setDuration(520).withEndAction {
            dot.animate().alpha(1f).setDuration(520).withEndAction {
                if (state == State.WORKING || state == State.LISTENING) pulse()
            }.start()
        }.start()
    }

    private fun stateColor(s: State) = when (s) {
        State.IDLE -> 0xFF8BE3B5.toInt()
        State.WORKING -> accent
        State.LISTENING -> 0xFFFF6B7A.toInt()
        State.STOPPED -> 0xFFB9B2C6.toInt()
    }

    private fun setMicLook(on: Boolean) {
        mic.background = if (on) circle(accent) else glassCircle()
        micIcon.setColorFilter(if (on) 0xFF4A1747.toInt() else ink)
    }

    private fun setStopLook() {
        if (state == State.STOPPED) {
            stopIcon.setImageResource(R.drawable.ic_ff_play)
            stop.background = circle(accent)
            stopIcon.setColorFilter(0xFF4A1747.toInt())
            stop.contentDescription = "Resume"
        } else {
            stopIcon.setImageResource(R.drawable.ic_ff_stop)
            stop.background = circle(0xD9D93B4A.toInt(), rim = 0x55FFFFFF)
            stopIcon.setColorFilter(Color.WHITE)
            stop.contentDescription = "Stop"
        }
    }

    // --------------------------------------------------------------- pieces

    private fun iconButton(icon: ImageView, res: Int, description: String) = FrameLayout(context).apply {
        contentDescription = description
        isClickable = true
        icon.setImageResource(res)
        icon.scaleType = ImageView.ScaleType.FIT_CENTER
        addView(icon, FrameLayout.LayoutParams(dp(20f), dp(20f), Gravity.CENTER))
    }

    private fun circle(color: Int, rim: Int = 0) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
        if (rim != 0) setStroke(dp(1f).coerceAtLeast(1), rim)
    }

    /** A small glass disc: a faint fill with a bright rim. */
    private fun glassCircle(): Drawable = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        if (dark) intArrayOf(0x40FFFFFF, 0x14FFFFFF) else intArrayOf(0x8CFFFFFF.toInt(), 0x3365558F),
    ).apply {
        shape = GradientDrawable.OVAL
        setStroke(dp(1f).coerceAtLeast(1), if (dark) 0x59FFFFFF else 0x80FFFFFF.toInt())
    }

    /**
     * The frosted capsule: a translucent tint (darker or lighter with the
     * system theme), a sheen over its top third, and a thin bright rim.
     */
    private fun glass(radius: Float): Drawable {
        val r = radius * density
        val tint = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            if (dark) intArrayOf(0xDB3A3152.toInt(), 0xE01E1A2B.toInt()) else intArrayOf(0xE3FFFFFF.toInt(), 0xDBEDE5FA.toInt()),
        ).apply { cornerRadius = r }
        val sheen = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(if (dark) 0x2EFFFFFF else 0x66FFFFFF, 0x00FFFFFF, 0x00FFFFFF),
        ).apply { cornerRadius = r }
        val rim = GradientDrawable().apply {
            cornerRadius = r
            setColor(Color.TRANSPARENT)
            setStroke(dp(1f).coerceAtLeast(1), if (dark) 0x5CFFFFFF else 0xB3FFFFFF.toInt())
        }
        return LayerDrawable(arrayOf(tint, sheen, rim))
    }
}
