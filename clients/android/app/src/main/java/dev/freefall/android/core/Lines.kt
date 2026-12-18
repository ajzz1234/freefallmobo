package dev.freefall.android.core

import java.math.BigDecimal
import java.math.RoundingMode

/**
 * The command lines the brain sends in `computer.commands`: the same grammar
 * as the Python, Swift and Rust parsers (clients/core/src/lines.rs).
 *
 * ```
 * move X Y            click X Y [left|right|middle] [xN]    double X Y
 * drag X1 Y1 X2 Y2    scroll X Y DX DY                       type "text"
 * press KEY[+KEY]     hold KEY | release KEY                 wait MS
 * press #N            type #N "text"                         focus #N
 * open "App, folder or address"                              copy X Y W H
 * inspect/say/done/note/task/point ...   (no input: acknowledged as noop)
 * ```
 *
 * Drawing lines (box, circle, arrow, ...) are parsed by [Draw]; this parser
 * reports them as [Line.DrawLine] so the session hands them to the overlay.
 */
sealed class Line {
    data class Move(val x: Long, val y: Long) : Line()
    data class Click(val x: Long, val y: Long, val button: Button, val count: Int) : Line()
    data class Double(val x: Long, val y: Long) : Line()
    data class Drag(val x1: Long, val y1: Long, val x2: Long, val y2: Long) : Line()
    data class Scroll(val x: Long, val y: Long, val dx: Long, val dy: Long) : Line()
    data class Type(val text: String) : Line()
    data class Press(val keys: List<String>) : Line()
    data class Hold(val key: String) : Line()
    data class Release(val key: String) : Line()
    data class Wait(val ms: Long) : Line()
    data class PressElement(val n: Int) : Line()
    data class TypeElement(val n: Int, val text: String) : Line()
    data class FocusElement(val n: Int) : Line()
    data class Open(val target: String) : Line()
    data class Copy(val x: Long, val y: Long, val w: Long, val h: Long) : Line()
    data class DrawLine(val verb: String) : Line()
    data class NoInput(val verb: String) : Line()

    val isElement: Boolean get() = this is PressElement || this is TypeElement || this is FocusElement

    /** The frame-pixel point a pointer line acts on (first point for drag). */
    val point: Pair<Long, Long>?
        get() = when (this) {
            is Move -> x to y
            is Click -> x to y
            is Double -> x to y
            is Scroll -> x to y
            is Drag -> x1 to y1
            else -> null
        }

    val postsInput: Boolean get() = !(this is NoInput || this is Wait || this is DrawLine || this is Copy)
}

enum class Button { LEFT, RIGHT, MIDDLE }

class LineError(message: String) : Exception(message)

object Lines {
    const val MAX_TYPE_CHARS = 2_000
    const val MAX_WAIT_MS = 10_000L
    const val MAX_OPEN_CHARS = 2_048

    /** Drawing verbs (protocol `x-draw`), acknowledged by the overlay. */
    val DRAW_VERBS = setOf(
        "box", "highlight", "circle", "ellipse", "line", "arrow", "stroke", "step", "label",
        "card", "text", "pen", "marker", "erase", "clear", "answer",
    )

    private fun tokens(rest: String): List<String> =
        rest.split(Regex("[\\s,]+")).filter { it.isNotEmpty() }

    /** A whole or decimal number in the i32 range, rounded half to even. No exponents. */
    private fun int(tok: String?): Long {
        val t = tok ?: throw LineError("missing number")
        val unsigned = t.removePrefix("-")
        val dot = unsigned.indexOf('.')
        val whole = if (dot >= 0) unsigned.substring(0, dot) else unsigned
        val part = if (dot >= 0) unsigned.substring(dot + 1) else "0"
        if (listOf(whole, part).any { s -> s.isEmpty() || !s.all { it in '0'..'9' } }) throw LineError("not a number")
        val v = try {
            BigDecimal(t)
        } catch (e: NumberFormatException) {
            throw LineError("not a number")
        }
        if (v < BigDecimal(Int.MIN_VALUE) || v > BigDecimal(Int.MAX_VALUE)) throw LineError("number out of range")
        return v.setScale(0, RoundingMode.HALF_EVEN).toLong()
    }

    private fun isWord(c: Char) = c.isLetterOrDigit() || c == '_'

    private fun isQuoted(s: String) =
        s.length >= 2 && (s[0] == '"' || s[0] == '\'') && s.first() == s.last()

    /**
     * The text of a line: quoted (`"` or `'`, with `\\ \" \' \n \t` escapes) or
     * as written. An unknown escape stays as it is, so the client types exactly
     * the text the brain checked.
     */
    fun unquote(raw: String): String {
        val s = raw.trim()
        if (s.isEmpty() || (s[0] != '"' && s[0] != '\'')) return s
        val quote = s[0]
        var escaped = false
        var closed = false
        for (c in s.substring(1)) {
            val end = !escaped && c == quote
            escaped = !escaped && c == '\\'
            if (end) {
                closed = true
                break
            }
        }
        if (!closed) throw LineError("unterminated string")
        if (!isQuoted(s)) return s
        val out = StringBuilder()
        val body = s.substring(1, s.length - 1)
        var i = 0
        while (i < body.length) {
            val c = body[i]
            if (c != '\\') {
                out.append(c); i++; continue
            }
            if (i + 1 >= body.length) {
                out.append('\\'); i++; continue
            }
            when (val n = body[i + 1]) {
                'n' -> out.append('\n')
                't' -> out.append('\t')
                '"', '\'', '\\' -> out.append(n)
                else -> out.append('\\').append(n)
            }
            i += 2
        }
        return out.toString()
    }

    private fun typed(text: String): String {
        val n = text.codePointCount(0, text.length)
        if (n == 0) throw LineError("type needs text")
        if (n > MAX_TYPE_CHARS) throw LineError("text too long")
        return text
    }

    /** `cmd+shift+t`, `ctrl + t`, `cmd++` (cmd and "+"). */
    fun combo(rest: String): List<String> {
        if (!rest.contains('+')) {
            return listOf(tokens(rest).firstOrNull()?.lowercase() ?: throw LineError("missing key"))
        }
        val text = rest.split(Regex("\\s+")).joinToString("").lowercase()
        val keys = text.split('+').toMutableList()
        if (text.endsWith("++")) {
            repeat(2) { keys.removeAt(keys.size - 1) }
            keys.add("+")
        }
        if (keys.any { it.isEmpty() }) throw LineError("empty key in combo")
        return keys
    }

    private fun canonical(verb: String) = when (verb) {
        "doubleclick", "double_click", "dblclick" -> "double"
        "rightclick", "right_click" -> "click"
        "mouse_move", "hover" -> "move"
        "key", "hotkey", "keypress" -> "press"
        "sleep" -> "wait"
        "finish" -> "done"
        "write" -> "type"
        else -> verb
    }

    fun parse(input: String): Line {
        val line = input.trim()
        var end = 0
        while (end < line.length && (line[end] in 'a'..'z' || line[end] in 'A'..'Z' || line[end] == '_')) end++
        val word = line.substring(0, end)
        val restRaw = line.substring(end)
        if (restRaw.isNotEmpty() && isWord(restRaw[0])) {
            throw LineError("unknown verb ${line.split(Regex("\\s+")).firstOrNull().orEmpty()}")
        }
        val lower = word.lowercase()
        val right = lower == "rightclick" || lower == "right_click"
        val verb = canonical(lower)
        val rest = restRaw.trim()
        if (verb == "focus" || (verb in setOf("press", "click", "type") && rest.startsWith("#"))) {
            return element(verb, right, rest)
        }
        val quoted = rest.removePrefix(":")
        val toks = tokens(rest).iterator()
        fun next(): String? = if (toks.hasNext()) toks.next() else null
        return when (verb) {
            "move" -> Line.Move(int(next()), int(next()))
            "click" -> {
                val x = int(next())
                val y = int(next())
                var button = if (right) Button.RIGHT else Button.LEFT
                var count = 1
                while (toks.hasNext()) {
                    when (val t = toks.next().lowercase()) {
                        "left" -> button = Button.LEFT
                        "right" -> button = Button.RIGHT
                        "middle" -> button = Button.MIDDLE
                        "x1" -> count = 1
                        "x2" -> count = 2
                        "x3" -> count = 3
                        else -> throw LineError("unknown click option $t")
                    }
                }
                Line.Click(x, y, button, count)
            }
            "double" -> Line.Double(int(next()), int(next()))
            "drag" -> Line.Drag(int(next()), int(next()), int(next()), int(next()))
            "scroll" -> Line.Scroll(int(next()), int(next()), int(next()), int(next()))
            "type" -> Line.Type(typed(unquote(quoted)))
            "press" -> Line.Press(combo(rest))
            "hold", "release" -> {
                var key = next()?.lowercase() ?: throw LineError("missing key")
                if (key == "mouse") {
                    val button = next()?.lowercase() ?: "left"
                    if (button !in setOf("left", "right", "middle")) throw LineError("unknown mouse button \"$button\"")
                    key = "mouse_$button"
                }
                if (verb == "hold") Line.Hold(key) else Line.Release(key)
            }
            "wait" -> {
                val ms = int(next())
                if (ms !in 0..MAX_WAIT_MS) throw LineError("wait out of range")
                Line.Wait(ms)
            }
            "open" -> {
                val target = unquote(quoted)
                if (target.isBlank() || target.length > MAX_OPEN_CHARS || target.any { it.isISOControl() }) {
                    throw LineError("open needs an app, folder or address")
                }
                Line.Open(target)
            }
            "copy" -> Line.Copy(int(next()), int(next()), int(next()), int(next()))
            "inspect", "say", "done", "note", "task", "point" -> Line.NoInput(verb)
            in DRAW_VERBS -> Line.DrawLine(verb)
            "" -> throw LineError("empty line")
            else -> throw LineError("unknown verb $verb")
        }
    }

    /** `press #N`, `click #N`, `type #N "text"`, `focus #N`. */
    private fun element(verb: String, right: Boolean, rest: String): Line {
        if (!rest.startsWith("#")) throw LineError("missing #N")
        val digits = rest.substring(1)
        var end = 0
        while (end < digits.length && digits[end].isDigit()) end++
        val nText = digits.substring(0, end)
        val tail = digits.substring(end)
        val n = nText.toIntOrNull()
        if (n == null || n !in 1..100_000 || (tail.isNotEmpty() && isWord(tail[0]))) throw LineError("bad element id")
        val t = tail.trim()
        if (verb == "type") {
            if (!isQuoted(t)) throw LineError("type #N needs quoted text")
            return Line.TypeElement(n, typed(unquote(t)))
        }
        if (right || t.isNotEmpty()) throw LineError("$verb #N takes no options")
        return if (verb == "focus") Line.FocusElement(n) else Line.PressElement(n)
    }
}
