package dev.freefall.android.core

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** A point in screen pixels. */
data class Pt(val x: Float, val y: Float) {
    override fun toString() = "${x.roundToInt()} ${y.roundToInt()}"
}

/**
 * Frame pixels to screen pixels. The client captures the whole screen and
 * scales it down; `left`/`top` stay 0 on a phone but keep the type honest.
 */
data class Mapping(val frameW: Int, val frameH: Int, val screenW: Int, val screenH: Int) {
    fun toScreen(x: Long, y: Long): Pt =
        Pt(x.toFloat() * screenW / frameW, y.toFloat() * screenH / frameH)

    fun toFrame(p: Pt): Pair<Int, Int> =
        (p.x * frameW / screenW).roundToInt() to (p.y * frameH / screenH).roundToInt()

    fun lengthToScreen(v: Long, vertical: Boolean): Float =
        if (vertical) v.toFloat() * screenH / frameH else v.toFloat() * screenW / frameW

    fun inFrame(x: Long, y: Long) = x in 0 until frameW && y in 0 until frameH
}

/** One step the accessibility service performs. Times in milliseconds. */
sealed class Touch {
    data class Tap(val at: Pt, val count: Int) : Touch()
    data class LongPress(val at: Pt, val ms: Long) : Touch()
    /** One finger along `path`, then held still `holdMs` so no fling follows. */
    data class Swipe(val path: List<Pt>, val ms: Long, val holdMs: Long, val pressMs: Long = 0) : Touch()
    /** hold mouse: a finger goes down and stays (a continued gesture). */
    data class Down(val at: Pt) : Touch()
    /** move while held: the held finger slides to `to`. */
    data class MoveHeld(val to: Pt) : Touch()
    /** release mouse: the held finger lifts. */
    object Up : Touch() {
        override fun toString() = "Up"
    }
    data class Key(val action: KeyAction) : Touch()
    data class TypeText(val text: String) : Touch()
    data class Pause(val ms: Long) : Touch()

    fun describe(): String = when (this) {
        is Tap -> if (count == 1) "tap $at" else "tap $at x$count"
        is LongPress -> "long press $at"
        is Swipe -> "swipe ${path.first()} -> ${path.last()}"
        is Down -> "finger down $at"
        is MoveHeld -> "finger move $to"
        Up -> "finger up"
        is Key -> "key $action"
        is TypeText -> "type ${text.length} characters"
        is Pause -> "wait $ms"
    }
}

object TouchPlanner {
    const val LONG_PRESS_MS = 650L
    /** Swipe speed that a list follows without much fling, in px per ms. */
    private const val SWIPE_SPEED = 1.6f
    private const val SETTLE_MS = 120L
    /** Sideways swipes: px per ms, well past a pager's fling threshold. */
    private const val FLICK_SPEED = 3.0f
    /** Pause between the swipes of one long sideways scroll, so each turns its own page. */
    private const val PAGE_TURN_MS = 350L
    /** Keep swipes off the edges where system gestures start. */
    const val EDGE_FRACTION = 0.06f

    /**
     * The touches for one parsed line on a frame with `m`. `held` is where a
     * held finger is (hold mouse), else null. Element, open, copy and
     * no-input lines are handled elsewhere.
     */
    fun plan(line: Line, m: Mapping, held: Pt?): List<Touch> {
        fun at(x: Long, y: Long): Pt {
            if (!m.inFrame(x, y)) throw LineError("bad_command: point $x $y is outside the screenshot")
            return m.toScreen(x, y)
        }
        return when (line) {
            is Line.Move -> if (held != null) listOf(Touch.MoveHeld(at(line.x, line.y))) else {
                at(line.x, line.y)
                emptyList() // no pointer on a touch screen: only where the next hold starts
            }
            is Line.Click -> when (line.button) {
                Button.RIGHT -> listOf(Touch.LongPress(at(line.x, line.y), LONG_PRESS_MS))
                else -> listOf(Touch.Tap(at(line.x, line.y), line.count.coerceIn(1, 3)))
            }
            is Line.Double -> listOf(Touch.Tap(at(line.x, line.y), 2))
            is Line.Drag -> {
                val a = at(line.x1, line.y1)
                val b = at(line.x2, line.y2)
                val dist = hypot(b.x - a.x, b.y - a.y)
                listOf(Touch.Swipe(listOf(a, b), max(350L, (dist / 1.0f).toLong()).coerceAtMost(2500L), 150L, pressMs = 250L))
            }
            is Line.Scroll -> scroll(line, m)
            is Line.Type -> listOf(Touch.TypeText(line.text))
            is Line.Press -> listOf(Touch.Key(Keys.action(line.keys)))
            else -> throw LineError("bad_command: not a touch line")
        }
    }

    /**
     * scroll X Y DX DY: DY > 0 shows content further down, so the finger moves
     * up by about DY frame pixels. Long scrolls are split into swipes that
     * stay inside the screen and off its edges.
     */
    fun scroll(line: Line.Scroll, m: Mapping): List<Touch> {
        if (!m.inFrame(line.x, line.y)) throw LineError("bad_command: point ${line.x} ${line.y} is outside the screenshot")
        if (line.dx == 0L && line.dy == 0L) return emptyList()
        val start = m.toScreen(line.x, line.y)
        val minX = m.screenW * EDGE_FRACTION
        val maxX = m.screenW * (1 - EDGE_FRACTION)
        val minY = m.screenH * (EDGE_FRACTION + 0.04f)
        val maxY = m.screenH * (1 - EDGE_FRACTION - 0.04f)
        val totalX = -m.lengthToScreen(line.dx, vertical = false)
        val totalY = -m.lengthToScreen(line.dy, vertical = true)
        // The longest single swipe: most of the room between the edges.
        val vertical = abs(totalY) >= abs(totalX)
        val room = 0.7f * if (vertical) (maxY - minY) else (maxX - minX)
        val n = ceil(max(abs(totalX), abs(totalY)) / room).toInt().coerceIn(1, 8)
        val stepX = (totalX / n).coerceIn(-0.7f * (maxX - minX), 0.7f * (maxX - minX))
        val stepY = (totalY / n).coerceIn(-0.7f * (maxY - minY), 0.7f * (maxY - minY))
        // Every swipe starts at the requested point, moved just enough that
        // its whole length stays inside the screen and off the edges.
        val x0 = start.x.coerceIn(if (stepX < 0) minX - stepX else minX, if (stepX < 0) maxX else maxX - stepX)
        val y0 = start.y.coerceIn(if (stepY < 0) minY - stepY else minY, if (stepY < 0) maxY else maxY - stepY)
        val a = Pt(x0, y0)
        val b = Pt(x0 + stepX, y0 + stepY)
        // Vertical: slow, and a short hold before lifting, so a list stops where
        // asked instead of flinging on. Sideways: a quick flick that lifts while
        // moving, because pagers (photos, home screens, tabs, carousels) turn a
        // page on speed or on more than half a width and snap back otherwise.
        val ms = if (vertical) (hypot(stepX, stepY) / SWIPE_SPEED).toLong().coerceIn(150L, 1500L)
        else (hypot(stepX, stepY) / FLICK_SPEED).toLong().coerceIn(120L, 400L)
        val hold = if (vertical) SETTLE_MS else 0L
        val out = mutableListOf<Touch>()
        repeat(n) { i ->
            out += Touch.Swipe(listOf(a, b), ms, hold)
            if (i < n - 1) out += Touch.Pause(if (vertical) 60 else PAGE_TURN_MS)
        }
        return out
    }
}
