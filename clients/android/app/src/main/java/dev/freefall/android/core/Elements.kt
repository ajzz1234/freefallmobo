package dev.freefall.android.core

import org.json.JSONObject

/**
 * One accessibility node of the bound app, rect in frame pixels. Roles are
 * the protocol's normalized names: button, field, link, tab, menuitem, cell,
 * row, checkbox, radio, combobox, slider, text, image, group, window.
 */
data class AxNode(
    val role: String,
    val title: String? = null,
    val label: String? = null,
    val placeholder: String? = null,
    val id: String? = null,
    val value: String? = null,
    val enabled: Boolean = true,
    /** Password or other protected text: never listed, nor anything under it. */
    val secure: Boolean = false,
    /** The package the node belongs to. */
    val owner: String? = null,
    /** x, y, w, h in frame pixels. */
    val rect: IntArray = IntArray(4),
    /** A dialog or pane: its title and text become the `dialog` of every element under it. */
    val dialog: Boolean = false,
    val children: List<AxNode> = emptyList(),
    /** Opaque handle for acting on the node (the Android layer's own key). */
    val handle: Any? = null,
)

data class AxElement(
    val n: Int?,
    val role: String,
    val title: String? = null,
    val label: String? = null,
    val placeholder: String? = null,
    val id: String? = null,
    val value: String? = null,
    val enabled: Boolean? = null,
    val dialog: String? = null,
    val x: Int,
    val y: Int,
    val w: Int,
    val h: Int,
    val handle: Any? = null,
) {
    fun toJson(): JSONObject {
        val o = JSONObject()
        n?.let { o.put("n", it) }
        o.put("role", role)
        title?.let { o.put("title", it) }
        label?.let { o.put("label", it) }
        placeholder?.let { o.put("placeholder", it) }
        id?.let { o.put("id", it) }
        value?.let { o.put("value", it) }
        enabled?.let { o.put("enabled", it) }
        dialog?.let { o.put("dialog", it) }
        o.put("x", x).put("y", y).put("w", w).put("h", h)
        return o
    }

    /** Same element after a re-read: role, names and frame within 1 px. */
    fun sameAs(o: AxElement) =
        role == o.role && title == o.title && label == o.label && placeholder == o.placeholder && id == o.id &&
            kotlin.math.abs(x - o.x) <= 1 && kotlin.math.abs(y - o.y) <= 1 &&
            kotlin.math.abs(w - o.w) <= 1 && kotlin.math.abs(h - o.h) <= 1

    /** Same role and the same names, wherever it is now. Never for an element without a name. */
    fun namedLike(o: AxElement) =
        role == o.role && title == o.title && label == o.label && placeholder == o.placeholder && id == o.id &&
            dialog == o.dialog && listOf(title, label, placeholder).any { !it.isNullOrBlank() }

    /** Equal for the "unchanged" table check (handles ignored). */
    fun wireEquals(o: AxElement) = toJson().toString() == o.toJson().toString()
}

object Elements {
    const val MAX_ELEMENTS = 150
    const val DIALOG_LIMIT = 200
    private const val DIALOG_NODES = 80
    private val CONTROLS = setOf(
        "button", "field", "link", "tab", "menuitem", "cell", "row", "checkbox", "radio", "combobox", "slider",
        "document", "terminal",
    )
    private val CONTENT = setOf("text", "image")

    fun dialogText(d: AxNode, owner: String?): String {
        val parts = mutableListOf<String>()
        (d.title?.takeIf { it.isNotBlank() } ?: d.label)?.let { parts += it }
        val stack = ArrayDeque(d.children.reversed())
        var seen = 0
        while (stack.isNotEmpty() && seen < DIALOG_NODES) {
            val n = stack.removeLast()
            seen++
            if (n.secure || (owner != null && n.owner != owner)) continue
            if (n.role == "text") (n.title ?: n.value)?.let { parts += it }
            n.children.reversed().forEach { stack.addLast(it) }
        }
        val out = LinkedHashSet<String>()
        for (p in parts) {
            val t = p.split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")
            if (t.isNotEmpty()) out += t
        }
        val text = out.joinToString(" ")
        return if (text.codePointCount(0, text.length) > DIALOG_LIMIT) {
            text.substring(0, text.offsetByCodePoints(0, DIALOG_LIMIT))
        } else text
    }

    /**
     * The numbered element table: enabled controls, then disabled ones, then
     * text and images, each in reading order; at most 150 (`truncated` when
     * more). Nodes of other packages (when `owner` is set), secure fields and
     * their subtrees, and nodes whose centre is outside the frame are dropped.
     */
    fun table(roots: List<AxNode>, owner: String?, frameW: Int, frameH: Int): Pair<List<AxElement>, Boolean> {
        data class Found(val group: Int, val node: AxNode, val dialog: String?)
        val found = mutableListOf<Found>()
        fun walk(n: AxNode, dialog: String?) {
            if (n.secure || (owner != null && n.owner != owner)) return
            val cx = n.rect[0] + n.rect[2] / 2
            val cy = n.rect[1] + n.rect[3] / 2
            val inside = cx >= 0 && cy >= 0 && cx < frameW && cy < frameH && n.rect[2] > 0 && n.rect[3] > 0
            val group = when (n.role) {
                in CONTROLS -> if (n.enabled) 0 else 1
                in CONTENT -> 2
                else -> null
            }
            if (group != null && inside) found += Found(group, n, dialog)
            val own = if (n.dialog) dialogText(n, owner).ifEmpty { null } else null
            val inner = own ?: dialog
            n.children.forEach { walk(it, inner) }
        }
        roots.forEach { walk(it, null) }
        val sorted = found.sortedWith(compareBy({ it.group }, { it.node.rect[1] }, { it.node.rect[0] }))
        val truncated = sorted.size > MAX_ELEMENTS
        val table = sorted.take(MAX_ELEMENTS).mapIndexed { i, f ->
            val n = f.node
            AxElement(
                n = i + 1, role = n.role, title = n.title, label = n.label, placeholder = n.placeholder, id = n.id,
                value = n.value, enabled = if (n.enabled) null else false, dialog = f.dialog,
                x = n.rect[0], y = n.rect[1], w = n.rect[2], h = n.rect[3], handle = n.handle,
            )
        }
        return table to truncated
    }
}
