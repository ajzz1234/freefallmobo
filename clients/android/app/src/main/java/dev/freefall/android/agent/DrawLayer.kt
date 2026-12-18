package dev.freefall.android.agent

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.View
import dev.freefall.android.core.Draw
import dev.freefall.android.core.DrawOp
import dev.freefall.android.core.Mapping
import dev.freefall.android.core.Pt
import org.json.JSONObject
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * The model's drawings and the companion dot, on a full-screen overlay that
 * never takes a touch (app/Sources/FreefallClient/UI and Companion.swift).
 * At most 24 drawings (the oldest not kept fade first) and 8 kept.
 */
class DrawLayer(context: Context) : View(context) {
    private val density = resources.displayMetrics.density

    private sealed class Shape {
        data class Box(val r: RectF) : Shape()
        data class Oval(val r: RectF) : Shape()
        data class Line(val a: Pt, val b: Pt, val arrow: Boolean, val curved: Boolean) : Shape()
        data class Stroke(val pts: List<Pt>) : Shape()
        data class Ink(val path: Path, val length: Float, val speed: Float, val marker: Boolean) : Shape()
        data class Badge(val at: Pt, val n: Int) : Shape()
        data class Tag(val at: Pt, val card: Boolean) : Shape()
        data class Plain(val at: Pt) : Shape()
    }

    private class Item(
        val id: String?,
        val shape: DrawLayer.Shape,
        val color: Int,
        val width: Float,
        val text: String?,
        val keep: Boolean,
        val born: Long,
        val ttl: Long,
    )

    private val items = mutableListOf<Item>()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 15 * density; color = Color.WHITE }

    // Companion dot: where the agent looks or acts.
    private var dot: Pt? = null
    private var dotFrom: Pt? = null
    private var dotStart = 0L
    private var dotLabel: String? = null
    private var dotUntil = 0L
    private var target: Pt? = null
    /** Where the agent touched: an expanding ring for about half a second. */
    private val ripples = mutableListOf<Pair<Pt, Long>>()

    /** The user paused drawing (draw_paused). */
    @Volatile var paused = false

    init {
        setWillNotDraw(false)
    }

    private fun tick() = postInvalidateOnAnimation()

    /** Show one draw line. Returns null when shown, else the error code. Main thread. */
    fun show(op: DrawOp, m: Mapping, secure: List<RectF>): String? {
        if (paused) return "draw_paused"
        val now = SystemClock.uptimeMillis()
        val color = Draw.color(op.color)
        val width = (op.width ?: if (op.kind == "marker") 14f else 3.5f).coerceIn(1f, 24f) * density
        fun p(i: Int) = m.toScreen(op.numbers[i], op.numbers[i + 1])
        fun len(i: Int, vertical: Boolean) = m.lengthToScreen(op.numbers[i], vertical)
        val el = op.elementRect?.let { r ->
            val a = m.toScreen(r[0].toLong(), r[1].toLong())
            val b = m.toScreen((r[0] + r[2]).toLong(), (r[1] + r[3]).toLong())
            RectF(a.x, a.y, b.x, b.y)
        }
        fun need(n: Int) {
            if (op.numbers.size < n) throw IllegalArgumentException("bad_command: ${op.verb} needs $n numbers")
        }
        when (op.kind) {
            "clear" -> {
                items.clear(); invalidate(); return null
            }
            "erase" -> {
                if (op.id != null) items.removeAll { it.id == op.id } else if (op.numbers.size >= 4) {
                    val a = p(0)
                    val r = RectF(a.x, a.y, a.x + len(2, false), a.y + len(3, true))
                    items.removeAll { bounds(it)?.let { b -> RectF.intersects(b, r) } ?: false }
                }
                invalidate(); return null
            }
        }
        val shape: Shape = when (op.kind) {
            "box" -> el?.let { Shape.Box(pad(it, 6f)) } ?: run {
                need(4); val a = p(0); Shape.Box(RectF(a.x, a.y, a.x + len(2, false), a.y + len(3, true)))
            }
            "ellipse" -> el?.let { Shape.Oval(pad(it, 8f)) } ?: run {
                need(4); val a = p(0); Shape.Oval(RectF(a.x, a.y, a.x + len(2, false), a.y + len(3, true)))
            }
            "circle" -> el?.let {
                val r = max(it.width(), it.height()) / 2 + 8 * density
                Shape.Oval(RectF(it.centerX() - r, it.centerY() - r, it.centerX() + r, it.centerY() + r))
            } ?: run {
                need(3); val c = p(0); val r = len(2, false)
                Shape.Oval(RectF(c.x - r, c.y - r, c.x + r, c.y + r))
            }
            "line" -> { need(4); Shape.Line(p(0), p(2), arrow = false, curved = false) }
            "arrow" -> if (el != null) {
                val tip = Pt(el.centerX(), el.bottom + 4 * density)
                val tail = Pt(tip.x - 70 * density, min(height.toFloat() - 10, tip.y + 90 * density))
                Shape.Line(tail, tip, arrow = true, curved = !op.straight)
            } else { need(4); Shape.Line(p(0), p(2), arrow = true, curved = !op.straight) }
            "stroke" -> {
                need(4)
                Shape.Stroke((0 until op.numbers.size / 2).map { p(it * 2) })
            }
            "pen", "marker" -> {
                need(4)
                val path = Path()
                var cur = p(0)
                path.moveTo(cur.x, cur.y)
                var i = 2
                while (i + 1 < op.numbers.size) {
                    cur = Pt(cur.x + m.lengthToScreen(op.numbers[i], false), cur.y + m.lengthToScreen(op.numbers[i + 1], true))
                    path.lineTo(cur.x, cur.y)
                    i += 2
                }
                val length = PathMeasure(path, false).length
                Shape.Ink(path, length, (op.speed ?: 700f) * density, op.kind == "marker")
            }
            "step" -> {
                val at = el?.let { Pt(it.left, it.top) } ?: run { need(2); p(0) }
                Shape.Badge(at, (op.step ?: 1).coerceIn(1, 99))
            }
            "label", "card", "answer" -> {
                val at = el?.let { Pt(it.left, it.bottom + 6 * density) } ?: if (op.numbers.size >= 2) p(0)
                else Pt(width / 2f, height * 0.12f)
                Shape.Tag(at, card = op.kind != "label")
            }
            "text" -> { need(2); Shape.Plain(p(0)) }
            else -> return "bad_command: ${op.verb} is not drawn on Android"
        }
        val item = Item(op.id, shape, color, width, op.text?.replace("\\n", "\n"), op.keep, now,
            ttl = if (op.kind == "answer") 30_000 else 8_000)
        bounds(item)?.let { b -> if (secure.any { RectF.intersects(it, b) }) return "draw_secure_field" }
        if (op.id != null) items.removeAll { it.id == op.id }
        if (op.keep && items.count { it.keep } >= MAX_KEPT) return "draw_limit"
        while (items.size >= MAX_ITEMS) {
            val old = items.firstOrNull { !it.keep } ?: return "draw_limit"
            items.remove(old)
        }
        items += item
        tick()
        return null
    }

    /** ink.draw from the brain (Live and Guide): circle, rect, arrow, line, text, clear. */
    fun ink(d: JSONObject, m: Mapping?) {
        if (paused) return
        val shape = d.optString("shape")
        if (shape == "clear") {
            items.clear(); invalidate(); return
        }
        val mm = m ?: return
        val p = d.optJSONObject("params") ?: return
        fun pt(xk: String, yk: String) = mm.toScreen(Math.round(p.optDouble(xk)), Math.round(p.optDouble(yk)))
        val s: Shape = when (shape) {
            "circle" -> {
                val c = pt("x", "y"); val r = mm.lengthToScreen(Math.round(p.optDouble("r", 30.0)), false)
                Shape.Oval(RectF(c.x - r, c.y - r, c.x + r, c.y + r))
            }
            "rect" -> {
                val a = pt("x", "y")
                Shape.Box(RectF(a.x, a.y, a.x + mm.lengthToScreen(Math.round(p.optDouble("w")), false),
                    a.y + mm.lengthToScreen(Math.round(p.optDouble("h")), true)))
            }
            "arrow", "line" -> Shape.Line(pt("x1", "y1"), pt("x2", "y2"), arrow = shape == "arrow", curved = false)
            "text" -> Shape.Plain(pt("x", "y"))
            else -> return
        }
        val color = d.optString("color").takeIf { it.isNotEmpty() }?.let { Draw.color(it) } ?: Draw.DEFAULT_COLOR
        val ttl = d.optLong("ttl_ms", 4000).coerceIn(300, 60_000)
        while (items.size >= MAX_ITEMS) items.removeAt(0)
        items += Item(null, s, color, 3.5f * density, p.optString("text").ifEmpty { null }, false,
            SystemClock.uptimeMillis(), ttl)
        tick()
    }

    fun clear(): List<String> {
        val ids = items.mapNotNull { it.id }
        items.clear()
        invalidate()
        return ids
    }

    val count: Int get() = items.size

    /** The companion dot flies to `at` (screen px) and shows `label` a moment. */
    fun point(at: Pt, label: String?, holdMs: Long = 2500) {
        dotFrom = dot ?: Pt(at.x, at.y + 120 * density)
        dot = at
        dotStart = SystemClock.uptimeMillis()
        dotLabel = label
        dotUntil = dotStart + holdMs
        tick()
    }

    fun ripple(at: Pt) {
        ripples += at to SystemClock.uptimeMillis()
        while (ripples.size > 6) ripples.removeAt(0)
        tick()
    }

    fun target(at: Pt?) {
        target = at
        tick()
    }

    private fun pad(r: RectF, dp: Float) = RectF(r.left - dp * density, r.top - dp * density, r.right + dp * density, r.bottom + dp * density)

    private fun bounds(i: Item): RectF? = when (val s = i.shape) {
        is Shape.Box -> s.r
        is Shape.Oval -> s.r
        is Shape.Line -> RectF(min(s.a.x, s.b.x), min(s.a.y, s.b.y), max(s.a.x, s.b.x), max(s.a.y, s.b.y))
        is Shape.Stroke -> RectF(s.pts.minOf { it.x }, s.pts.minOf { it.y }, s.pts.maxOf { it.x }, s.pts.maxOf { it.y })
        is Shape.Ink -> RectF().also { s.path.computeBounds(it, true) }
        is Shape.Badge -> RectF(s.at.x - 16 * density, s.at.y - 16 * density, s.at.x + 16 * density, s.at.y + 16 * density)
        is Shape.Tag, is Shape.Plain -> null
    }

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        var animating = false
        items.removeAll { !it.keep && now - it.born > it.ttl }
        for (i in items) {
            val age = now - i.born
            val fade = if (i.keep) 1f else ((i.ttl - age) / 800f).coerceIn(0f, 1f)
            val appear = (age / 180f).coerceIn(0f, 1f)
            if (!i.keep || appear < 1f) animating = true
            drawItem(canvas, i, fade * appear, age)
        }
        drawDot(canvas, now)?.let { if (it) animating = true }
        ripples.removeAll { now - it.second > 560 }
        for ((at, born) in ripples) {
            val t = ((now - born) / 460f).coerceIn(0f, 1f)
            val e = 1 - (1 - t) * (1 - t)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3 * density
            paint.color = alpha(COMPANION_HALO, 1 - t)
            canvas.drawCircle(at.x, at.y, (10 + 20 * e) * density, paint)
            animating = true
        }
        target?.let { t ->
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2.5f * density
            paint.color = 0xCCFFFFFF.toInt()
            val r = 18 * density + 4 * density * sin(now / 160.0).toFloat()
            canvas.drawCircle(t.x, t.y, r, paint)
            animating = true
        }
        if (animating) postInvalidateOnAnimation()
    }

    private fun alpha(c: Int, a: Float) = Color.argb((Color.alpha(c) * a).toInt(), Color.red(c), Color.green(c), Color.blue(c))

    private fun drawItem(c: Canvas, i: Item, a: Float, age: Long) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = i.width
        paint.color = alpha(i.color, a)
        when (val s = i.shape) {
            is Shape.Box -> c.drawRoundRect(s.r, 8 * density, 8 * density, paint)
            is Shape.Oval -> c.drawOval(s.r, paint)
            is Shape.Line -> {
                val path = Path().apply { moveTo(s.a.x, s.a.y) }
                if (s.curved) {
                    val mx = (s.a.x + s.b.x) / 2; val my = (s.a.y + s.b.y) / 2
                    val dx = s.b.x - s.a.x; val dy = s.b.y - s.a.y
                    path.quadTo(mx - dy * 0.18f, my + dx * 0.18f, s.b.x, s.b.y)
                } else path.lineTo(s.b.x, s.b.y)
                c.drawPath(path, paint)
                if (s.arrow) {
                    val ang = if (s.curved) {
                        val mx = (s.a.x + s.b.x) / 2 - (s.b.y - s.a.y) * 0.18f
                        val my = (s.a.y + s.b.y) / 2 + (s.b.x - s.a.x) * 0.18f
                        atan2(s.b.y - my, s.b.x - mx)
                    } else atan2(s.b.y - s.a.y, s.b.x - s.a.x)
                    val l = 14 * density
                    val head = Path().apply {
                        moveTo(s.b.x - l * cos(ang - 0.45f), s.b.y - l * sin(ang - 0.45f))
                        lineTo(s.b.x, s.b.y)
                        lineTo(s.b.x - l * cos(ang + 0.45f), s.b.y - l * sin(ang + 0.45f))
                    }
                    c.drawPath(head, paint)
                }
                i.text?.let { label(c, it, Pt(s.a.x, s.a.y + 8 * density), i.color, a, card = false) }
            }
            is Shape.Stroke -> {
                val path = Path().apply {
                    moveTo(s.pts[0].x, s.pts[0].y)
                    for (k in 1 until s.pts.size) {
                        val prev = s.pts[k - 1]; val cur = s.pts[k]
                        quadTo(prev.x, prev.y, (prev.x + cur.x) / 2, (prev.y + cur.y) / 2)
                    }
                    lineTo(s.pts.last().x, s.pts.last().y)
                }
                c.drawPath(path, paint)
            }
            is Shape.Ink -> {
                if (s.marker) paint.color = alpha(i.color, a * 0.45f)
                val shown = min(s.length, s.speed * age / 1000f)
                if (shown < s.length) postInvalidateOnAnimation()
                val part = Path()
                PathMeasure(s.path, false).getSegment(0f, shown, part, true)
                c.drawPath(part, paint)
            }
            is Shape.Badge -> {
                paint.style = Paint.Style.FILL
                c.drawCircle(s.at.x, s.at.y, 14 * density, paint)
                textPaint.color = alpha(Color.WHITE, a)
                textPaint.textAlign = Paint.Align.CENTER
                textPaint.isFakeBoldText = true
                c.drawText(s.n.toString(), s.at.x, s.at.y + 5 * density, textPaint)
                textPaint.textAlign = Paint.Align.LEFT
                textPaint.isFakeBoldText = false
                i.text?.let { label(c, it, Pt(s.at.x + 20 * density, s.at.y - 12 * density), i.color, a, card = false) }
            }
            is Shape.Tag -> i.text?.let { label(c, it, s.at, i.color, a, card = s.card) }
            is Shape.Plain -> i.text?.let {
                textPaint.color = alpha(Color.WHITE, a)
                textPaint.setShadowLayer(4 * density, 0f, 0f, alpha(Color.BLACK, a))
                c.drawText(it, s.at.x, s.at.y, textPaint)
                textPaint.clearShadowLayer()
            }
        }
        if (i.shape is Shape.Box || i.shape is Shape.Oval) {
            i.text?.let { t ->
                val b = bounds(i)!!
                label(c, t, Pt(b.left, b.bottom + 6 * density), i.color, a, card = false)
            }
        }
    }

    /** A tag or glass card with simple markdown (headings, lists, code). */
    private fun label(c: Canvas, raw: String, at: Pt, color: Int, a: Float, card: Boolean) {
        val text = raw.lines().joinToString("\n") { l ->
            val t = l.trimStart()
            when {
                t.startsWith("#") -> t.trimStart('#').trim()
                t.startsWith("- ") || t.startsWith("* ") -> "•  " + t.substring(2)
                else -> l.replace("`", "")
            }
        }.replace("**", "")
        val maxW = (if (card) width * 0.78f else width * 0.6f).toInt().coerceAtLeast(120)
        textPaint.color = alpha(Color.WHITE, a)
        val layout = StaticLayout.Builder.obtain(text, 0, text.length, textPaint, maxW)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL).build()
        var lw = 0f
        for (k in 0 until layout.lineCount) lw = max(lw, layout.getLineWidth(k))
        val padX = 10 * density; val padY = 7 * density
        val w = lw + padX * 2; val h = layout.height + padY * 2
        val x = at.x.coerceIn(4 * density, max(4 * density, width - w - 4 * density))
        val y = at.y.coerceIn(4 * density, max(4 * density, height - h - 4 * density))
        paint.style = Paint.Style.FILL
        paint.color = if (card) alpha(0xE6202024.toInt(), a) else alpha(color, a * 0.92f)
        c.drawRoundRect(RectF(x, y, x + w, y + h), 10 * density, 10 * density, paint)
        if (card) {
            paint.style = Paint.Style.STROKE; paint.strokeWidth = 1.5f * density; paint.color = alpha(color, a)
            c.drawRoundRect(RectF(x, y, x + w, y + h), 10 * density, 10 * density, paint)
        }
        c.save()
        c.translate(x + padX, y + padY)
        layout.draw(c)
        c.restore()
    }

    /** Returns true while the dot moves or shows. */
    private fun drawDot(c: Canvas, now: Long): Boolean? {
        val to = dot ?: return null
        if (now > dotUntil + 600) {
            dot = null; dotFrom = null
            return false
        }
        val t = ((now - dotStart) / 420f).coerceIn(0f, 1f)
        val e = 1 - (1 - t) * (1 - t) * (1 - t)
        val from = dotFrom ?: to
        val x = from.x + (to.x - from.x) * e
        val y = from.y + (to.y - from.y) * e
        val a = if (now > dotUntil) (1 - (now - dotUntil) / 600f).coerceIn(0f, 1f) else 1f
        paint.style = Paint.Style.FILL
        paint.color = alpha(COMPANION_HALO, a * 0.45f)
        c.drawCircle(x, y, 22 * density, paint)
        paint.color = alpha(COMPANION, a)
        c.drawCircle(x, y, 9 * density, paint)
        paint.style = Paint.Style.STROKE; paint.strokeWidth = 2 * density; paint.color = alpha(Color.WHITE, a)
        c.drawCircle(x, y, 9 * density, paint)
        dotLabel?.let { if (t >= 1f) label(c, it, Pt(x + 16 * density, y + 12 * density), COMPANION, a, false) }
        return true
    }

    companion object {
        const val MAX_ITEMS = 24
        const val MAX_KEPT = 8
        /** The companion dot: the app's purple, with a pink halo. */
        const val COMPANION = 0xFF7F67BE.toInt()
        const val COMPANION_HALO = 0xFFF7B6F2.toInt()
    }
}
