package dev.freefall.android.agent

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.freefall.android.core.DrawOp
import dev.freefall.android.core.Mapping
import dev.freefall.android.core.Pt
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** What the overlay's buttons do (the controller). */
interface OverlayActions {
    fun stopPressed()
    /** Resume on the pill after a stop. */
    fun resumePressed()
    fun talkDown()
    fun talkUp()
    fun openApp()
    fun answerInsert(text: String)
    fun drawingsCleared(ids: List<String>)
    /** A touch the agent did not make, on another app (user takeover). */
    fun userTouch()
    /** "Always allow" on a confirmation: stop asking (confirmations off). */
    fun alwaysAllow() {}
}

/**
 * Freefall's windows over other apps, as accessibility overlays (no "draw
 * over other apps" permission needed): the drawing layer, the status bubble
 * with push to talk and Stop, the confirmation card, the answer card, and a
 * one-pixel watcher that notices the user's own touches (takeover).
 * Every method may be called from any thread.
 */
class Overlay(private val ctx: Context, private val actions: OverlayActions) {
    private val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val main = Handler(Looper.getMainLooper())
    private val density = ctx.resources.displayMetrics.density
    private fun dp(v: Float) = (v * density).toInt()

    private var layer: DrawLayer? = null
    private var bubble: BubbleView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    /** Where the pill is on screen (with its shadow), or null: changes there are Freefall's own. */
    @Volatile var pill: android.graphics.Rect? = null
        private set
    private val place = IntArray(2)

    private fun notePill() {
        val v = bubble ?: run { pill = null; return }
        v.getLocationOnScreen(place)
        val m = dp(16f)
        pill = android.graphics.Rect(place[0] - m, place[1] - m, place[0] + v.width + m, place[1] + v.height + m)
    }

    private val hideReply = Runnable { bubble?.setReply(null) }
    private var card: View? = null
    private var answer: View? = null
    private var watcher: View? = null
    /** Our own gestures also reach the watcher: ignore it until then. */
    @Volatile private var ownTouchUntil = 0L
    private var touchableHidden = false

    private fun ui(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    private fun <T> uiWait(default: T, block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        var out = default
        val done = CountDownLatch(1)
        main.post {
            try {
                out = block()
            } finally {
                done.countDown()
            }
        }
        done.await(2, TimeUnit.SECONDS)
        return out
    }

    private fun params(w: Int, h: Int, touchable: Boolean, focusable: Boolean = false) = WindowManager.LayoutParams(
        w, h, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        (if (touchable) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) or
            (if (focusable) 0 else WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply {
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }

    private fun pill(color: Int, radius: Float = 22f) = GradientDrawable().apply {
        setColor(color); cornerRadius = radius * density
    }

    /** Frosted lavender glass with a thin light rim (the app's liquid-glass look). */
    private fun glass(radius: Float, dark: Boolean = true) = GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        if (dark) intArrayOf(0xF0382E52.toInt(), 0xF0241E33.toInt()) else intArrayOf(0xF7FBF7FF.toInt(), 0xF7EEE6FB.toInt()),
    ).apply {
        cornerRadius = radius * density
        setStroke((1 * density).toInt().coerceAtLeast(1), if (dark) 0x55FFFFFF else 0x66FFFFFF)
    }

    private fun pillButton(text: String, bg: Int, fg: Int, onClick: () -> Unit) = Button(ctx).apply {
        this.text = text; isAllCaps = false; textSize = 15f; setTextColor(fg)
        background = pill(bg, 24f)
        stateListAnimator = null
        setPadding(dp(20f), 0, dp(20f), 0)
        setOnClickListener { onClick() }
    }

    // ------------------------------------------------------------- lifecycle

    /** Put up the drawing layer, the watcher and (if wanted) the bubble. */
    fun show(withBubble: Boolean) = ui {
        if (layer == null) {
            layer = DrawLayer(ctx).also {
                wm.addView(it, params(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, false))
            }
        }
        if (watcher == null) addWatcher()
        if (withBubble && bubble == null) addBubble()
        if (!withBubble) removeBubble()
    }

    fun hide() = ui {
        listOf(layer, watcher, card, answer).forEach { v -> v?.let { runCatching { wm.removeView(it) } } }
        layer = null; watcher = null; card = null; answer = null
        removeBubble()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addWatcher() {
        val v = View(ctx)
        val p = params(1, 1, touchable = true).apply {
            flags = flags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
            gravity = Gravity.TOP or Gravity.START
        }
        v.setOnTouchListener { _, e ->
            // Android zeroes the coordinates of an outside touch that lands in
            // another app's window; a touch on one of Freefall's own windows
            // (the bubble, Allow on a confirmation, the app itself) keeps them.
            // Only the first is the user taking over.
            val otherApp = e.x == 0f && e.y == 0f
            if (e.actionMasked == MotionEvent.ACTION_OUTSIDE && otherApp && System.currentTimeMillis() > ownTouchUntil) {
                actions.userTouch()
            }
            false
        }
        wm.addView(v, p)
        watcher = v
    }

    // ---------------------------------------------------------------- bubble

    @SuppressLint("ClickableViewAccessibility")
    private fun addBubble() {
        val view = BubbleView(ctx, object : BubbleView.Actions {
            override fun talkDown() = actions.talkDown()
            override fun talkUp() = actions.talkUp()
            override fun stopPressed() = actions.stopPressed()
            override fun resumePressed() = actions.resumePressed()
        })
        val p = params(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, true).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12f); y = dp(80f)
        }
        // Drag the pill by its status; a tap there opens the app, a tap on the reply hides it.
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false
        val drag = View.OnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; startX = p.x; startY = p.y; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (abs(dx) + abs(dy) > dp(6f)) moved = true
                    if (moved) {
                        p.x = startX + dx.toInt(); p.y = startY + dy.toInt()
                        runCatching { wm.updateViewLayout(view, p) }
                    }
                }
                MotionEvent.ACTION_UP -> when {
                    moved -> snapToEdge(view, p)
                    v === view.handle -> actions.openApp()
                    else -> { main.removeCallbacks(hideReply); view.setReply(null) }
                }
            }
            true
        }
        view.handle.setOnTouchListener(drag)
        view.setOnTouchListener(drag)
        wm.addView(view, p)
        bubble = view; bubbleParams = p
        view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> main.post { notePill() } }
        // The window moves without a layout: look again before each draw.
        view.viewTreeObserver.addOnPreDrawListener { notePill(); true }
    }

    /** After a drag the bubble glides to the nearer side, clear of the bars. */
    private fun snapToEdge(v: View, p: WindowManager.LayoutParams) {
        val m = ctx.resources.displayMetrics
        val edge = dp(8f)
        val target = if (p.x + v.width / 2 >= m.widthPixels / 2) m.widthPixels - v.width - edge else edge
        p.y = p.y.coerceIn(dp(32f), m.heightPixels - v.height - dp(48f))
        android.animation.ValueAnimator.ofInt(p.x, target).apply {
            duration = 240L
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener {
                p.x = it.animatedValue as Int
                if (bubble === v) runCatching { wm.updateViewLayout(v, p) }
            }
            start()
        }
    }

    private fun removeBubble() {
        main.removeCallbacks(hideReply)
        bubble?.let { runCatching { wm.removeView(it) } }
        bubble = null; bubbleParams = null; pill = null
    }

    fun status(text: String) = ui { bubble?.setStatus(text) }

    /** The dot and the Stop / Resume button. */
    fun state(s: BubbleView.State) = ui { bubble?.setState(s) }

    fun talking(on: Boolean) = ui { bubble?.setTalking(on) }

    /**
     * What Freefall said, in small text under the status (for a muted phone).
     * It stays long enough to read, then folds away; a tap on it hides it.
     */
    fun reply(text: String) = ui {
        val b = bubble ?: return@ui
        b.setReply(text)
        main.removeCallbacks(hideReply)
        main.postDelayed(hideReply, (5000L + 70L * text.length).coerceAtMost(25_000L))
    }

    /**
     * Agent gestures must reach the app, never Freefall's own buttons: while
     * one runs the touchable windows let touches through, and the watcher
     * ignores what it sees.
     */
    fun ownGesture(ms: Long) {
        ownTouchUntil = maxOf(ownTouchUntil, System.currentTimeMillis() + ms + 250)
        uiWait(Unit) { setTouchable(false) }
    }

    fun ownGestureDone() {
        ownTouchUntil = maxOf(ownTouchUntil, System.currentTimeMillis() + 250)
        ui { setTouchable(true) }
    }

    private fun setTouchable(on: Boolean) {
        if (touchableHidden == !on) return
        touchableHidden = !on
        for (v in listOfNotNull(bubble, card, answer)) {
            val p = v.layoutParams as? WindowManager.LayoutParams ?: continue
            p.flags = if (on) p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            else p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            runCatching { wm.updateViewLayout(v, p) }
        }
    }

    // -------------------------------------------------------------- drawings

    fun draw(op: DrawOp, m: Mapping, secure: List<RectF>): String? = uiWait<String?>("draw_paused") {
        val l = layer ?: return@uiWait "draw_paused"
        try {
            l.show(op, m, secure)
        } catch (e: IllegalArgumentException) {
            e.message ?: "bad_command"
        } catch (e: IndexOutOfBoundsException) {
            "bad_command: ${op.verb} has too few numbers"
        }
    }

    fun ink(d: JSONObject, m: Mapping?) = ui { layer?.ink(d, m) }
    fun point(at: Pt, label: String?) = ui { layer?.point(at, label) }
    fun acting(at: Pt) = ui {
        layer?.point(at, null, holdMs = 900)
        layer?.ripple(at)
    }
    fun target(at: Pt?) = ui { layer?.target(at) }

    /** Clear every drawing (Stop, or the user's clear). */
    fun clearDrawings(byUser: Boolean) = ui {
        val l = layer ?: return@ui
        val had = l.count > 0
        val ids = l.clear()
        if (byUser && had) actions.drawingsCleared(ids)
    }

    fun setDrawingPaused(paused: Boolean) = ui { layer?.paused = paused }

    // ----------------------------------------------------------------- cards

    @SuppressLint("SetTextI18n")
    fun confirm(summary: String, countdownS: Double, reply: (Boolean) -> Unit) = ui {
        dismissCard()
        var answered = false
        fun answer(ok: Boolean) {
            if (answered) return
            answered = true
            dismissCard()
            reply(ok)
        }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = glass(32f, dark = false)
            setPadding(dp(22f), dp(20f), dp(22f), dp(16f))
            elevation = 16 * density
        }
        box.addView(TextView(ctx).apply {
            text = "FREEFALL WANTS TO"; setTextColor(0xFF65558F.toInt()); textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE; letterSpacing = 0.06f
        })
        box.addView(TextView(ctx).apply {
            text = summary; setTextColor(0xFF1D1B22.toInt()); textSize = 20f
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, 600, false)
            setPadding(0, dp(6f), 0, dp(10f))
        })
        val count = TextView(ctx).apply { setTextColor(0xFF4A4458.toInt()); textSize = 12f }
        box.addView(count)
        val buttons = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END; setPadding(0, dp(12f), 0, 0) }
        buttons.addView(pillButton("Deny", 0xFFE4DCF7.toInt(), 0xFF3F3850.toInt()) { answer(false) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(48f)).apply { marginEnd = dp(8f) })
        buttons.addView(pillButton("Allow", 0xFFF7B6F2.toInt(), 0xFF4A1747.toInt()) { answer(true) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(48f)))
        box.addView(buttons)
        // Full control: allow this one and stop asking (Settings › Ask before acting turns it back on).
        box.addView(pillButton("Always allow · stop asking", 0x00000000, 0xFF65558F.toInt()) {
            if (!answered) actions.alwaysAllow()
            answer(true)
        }.apply { textSize = 13f }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(40f)).apply { topMargin = dp(6f) })
        val p = params(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT, true).apply {
            gravity = Gravity.BOTTOM
            horizontalMargin = 0.03f
            y = dp(90f)
        }
        wm.addView(box, p)
        box.translationY = 120 * density; box.alpha = 0f
        box.animate().translationY(0f).alpha(1f).setInterpolator(android.view.animation.OvershootInterpolator(1.1f)).setDuration(380).start()
        card = box
        val end = System.currentTimeMillis() + (countdownS * 1000).toLong()
        val tickr = object : Runnable {
            override fun run() {
                if (answered) return
                val left = (end - System.currentTimeMillis()) / 1000
                if (left <= 0) { answer(false); return }
                count.text = "Denied automatically in $left s"
                main.postDelayed(this, 500)
            }
        }
        tickr.run()
    }

    private fun dismissCard() {
        card?.let { runCatching { wm.removeView(it) } }
        card = null
    }

    /** The written answer (answer "markdown"): copy, insert into the field, or close. */
    @SuppressLint("SetTextI18n")
    fun answer(text: String) = ui {
        answer?.let { runCatching { wm.removeView(it) } }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = glass(32f, dark = false)
            setPadding(dp(20f), dp(18f), dp(20f), dp(12f))
            elevation = 16 * density
        }
        val scroll = ScrollView(ctx)
        scroll.addView(TextView(ctx).apply {
            this.text = text.replace("\\n", "\n").replace("**", "").replace(Regex("(?m)^#+\\s*"), "")
            setTextColor(0xFF1D1B22.toInt()); textSize = 16f; setTextIsSelectable(true); setLineSpacing(0f, 1.15f)
        })
        box.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        val buttons = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
        buttons.setPadding(0, dp(10f), 0, 0)
        buttons.addView(pillButton("Close", 0xFFE4DCF7.toInt(), 0xFF3F3850.toInt()) { closeAnswer() },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(46f)).apply { marginEnd = dp(8f) })
        buttons.addView(pillButton("Insert", 0xFF65558F.toInt(), Color.WHITE) { actions.answerInsert(text); closeAnswer() },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(46f)))
        box.addView(buttons)
        val h = (ctx.resources.displayMetrics.heightPixels * 0.4f).toInt()
        val p = params(WindowManager.LayoutParams.MATCH_PARENT, h, true).apply {
            gravity = Gravity.TOP
            y = dp(60f)
            horizontalMargin = 0.03f
        }
        wm.addView(box, p)
        box.scaleX = 0.92f; box.scaleY = 0.92f; box.alpha = 0f
        box.animate().scaleX(1f).scaleY(1f).alpha(1f).setInterpolator(android.view.animation.OvershootInterpolator(1.2f)).setDuration(340).start()
        answer = box
    }

    private fun closeAnswer() = ui {
        answer?.let { runCatching { wm.removeView(it) } }
        answer = null
    }
}
