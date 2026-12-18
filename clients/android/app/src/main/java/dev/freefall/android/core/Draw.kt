package dev.freefall.android.core

/**
 * Draw lines in the brain's canonical form (src/freefall/draw.py
 * `format_line`): `verb [K] (#N | numbers) ["text"] [@id] [color=..]
 * [icon=..] [width=N] [speed=N] [straight] [keep]`. Coordinates stay in frame
 * pixels; the overlay maps them to the screen. `point X Y "label"` (Guide)
 * is parsed here too: the companion flies there.
 */
data class DrawOp(
    val verb: String,
    val id: String? = null,
    val numbers: List<Long> = emptyList(),
    val element: Int? = null,
    /** The element's rect in frame pixels, when the line names `#N`. */
    val elementRect: IntArray? = null,
    val step: Int? = null,
    val text: String? = null,
    val color: String? = null,
    val width: Float? = null,
    val speed: Float? = null,
    val straight: Boolean = false,
    val keep: Boolean = false,
    val icon: String? = null,
) {
    val kind: String get() = if (verb == "highlight") "box" else verb
}

object Draw {
    private val TOKEN = Regex("\"(?:[^\"\\\\]|\\\\.)*\"|'(?:[^'\\\\]|\\\\.)*'|[^\\s,\"']+")
    val COLORS = mapOf(
        "red" to 0xFFFF3B30.toInt(), "orange" to 0xFFFF9500.toInt(), "yellow" to 0xFFFFCC00.toInt(),
        "green" to 0xFF34C759.toInt(), "mint" to 0xFF00C7BE.toInt(), "teal" to 0xFF30B0C7.toInt(),
        "cyan" to 0xFF32ADE6.toInt(), "blue" to 0xFF007AFF.toInt(), "indigo" to 0xFF5856D6.toInt(),
        "purple" to 0xFFAF52DE.toInt(), "pink" to 0xFFFF2D55.toInt(), "brown" to 0xFFA2845E.toInt(),
        "gray" to 0xFF8E8E93.toInt(), "white" to 0xFFFFFFFF.toInt(), "black" to 0xFF000000.toInt(),
    )
    /** The default drawing colour (the Mac overlay's orange). */
    const val DEFAULT_COLOR = 0xFFFF8A00.toInt()

    fun color(name: String?): Int {
        if (name == null) return DEFAULT_COLOR
        COLORS[name.lowercase()]?.let { return it }
        val hex = name.removePrefix("#")
        return when (hex.length) {
            6 -> (0xFF000000L or hex.toLong(16)).toInt()
            8 -> {
                val v = hex.toLong(16)
                val rgb = v shr 8
                val a = v and 0xFF
                ((a shl 24) or rgb).toInt()
            }
            else -> DEFAULT_COLOR
        }
    }

    fun parse(line: String, elementRect: IntArray? = null): DrawOp {
        val trimmed = line.trim()
        val verb = trimmed.takeWhile { !it.isWhitespace() }.lowercase()
        val toks = TOKEN.findAll(trimmed.substring(verb.length)).map { it.value }.toList()
        var id: String? = null
        var color: String? = null
        var width: Float? = null
        var speed: Float? = null
        var icon: String? = null
        var straight = false
        var keep = false
        var element: Int? = null
        var text: String? = null
        var step: Int? = null
        val numbers = mutableListOf<Long>()
        var i = 0
        if (verb == "step" && toks.isNotEmpty()) {
            step = toks[0].toIntOrNull() ?: throw LineError("bad_command: step needs K")
            i = 1
        }
        while (i < toks.size) {
            val t = toks[i++]
            when {
                t.startsWith("\"") || t.startsWith("'") -> text = Lines.unquote(t)
                t.startsWith("#") && t.length > 1 && t.substring(1).all { it.isDigit() } && element == null &&
                    numbers.isEmpty() -> element = t.substring(1).toInt()
                t.startsWith("@") -> id = t.substring(1)
                t.startsWith("id=") -> id = t.substring(3)
                t.startsWith("color=") -> color = t.substring(6)
                t.startsWith("icon=") -> icon = t.substring(5)
                t.startsWith("width=") -> width = t.substring(6).toFloatOrNull()
                t.startsWith("speed=") -> speed = when (val s = t.substring(6)) {
                    "slow" -> 300f; "normal" -> 700f; "fast" -> 1600f; else -> s.toFloatOrNull()
                }
                t == "straight" -> straight = true
                t == "keep" -> keep = true
                t.lowercase() in COLORS -> color = t.lowercase()
                t.matches(Regex("-?\\d+(\\.\\d+)?")) -> numbers += Math.round(t.toDouble())
                else -> {}
            }
        }
        return DrawOp(
            verb = verb, id = id, numbers = numbers, element = element, elementRect = elementRect, step = step,
            text = text, color = color, width = width, speed = speed, straight = straight, keep = keep, icon = icon,
        )
    }
}
