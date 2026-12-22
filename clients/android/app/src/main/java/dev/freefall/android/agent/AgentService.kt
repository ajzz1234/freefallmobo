package dev.freefall.android.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.provider.Settings as SysSettings
import android.view.Display
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.content.FileProvider
import dev.freefall.android.FreefallApp
import dev.freefall.android.core.AxAction
import dev.freefall.android.core.AxElement
import dev.freefall.android.core.AxFocus
import dev.freefall.android.core.AxNode
import dev.freefall.android.core.Device
import dev.freefall.android.core.KeyAction
import dev.freefall.android.core.AppNames
import dev.freefall.android.core.LineError
import dev.freefall.android.core.Mapping
import dev.freefall.android.core.Mode
import dev.freefall.android.core.Pt
import dev.freefall.android.core.Touch
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.hypot
import kotlin.math.max

/**
 * Freefall's hands and eyes on Android: gestures (dispatchGesture), global
 * actions, text field actions and the accessibility tree, the counterpart of
 * the Mac's EventPoster, Executor and AX reader. Turned on by the user in
 * Settings > Accessibility; it does nothing on its own: only the session the
 * user started calls it.
 */
class AgentService : AccessibilityService(), Device {
    companion object {
        @Volatile var instance: AgentService? = null
            private set

        /** The macOS role the safety gate knows as a search field (Return searches, never sends). */
        const val SEARCH_ROLE = "AXSearchField"
        /** How often a wait looks again (an app coming to the front, a field opening). */
        private const val POLL_MS = 40L
        const val AX_FOCUS_FAILED = "ax_focus_failed"
        /** Browser address bars (Chrome and its forks, Samsung Internet, Firefox, Edge). */
        private val ADDRESS_BAR_IDS = setOf(
            "url_bar", "location_bar_edit_text", "mozac_browser_toolbar_edit_url_view", "url_edit_text",
            "search_box_text", "search_src_text", "omnibox_text", "addressbar_edit_text",
        )
        private val SEARCH_WORDS = setOf("search", "searchbox", "searchbar", "searchfield", "query", "omnibox", "find")
        /** Words in a resource id that make it a composer or a form, not a search box. */
        private val NOT_SEARCH = setOf(
            "message", "msg", "chat", "compose", "composer", "reply", "comment", "post", "send", "caption",
            "email", "mail", "password", "name", "address", "phone", "note", "notes", "body", "subject", "status",
        )

        fun enabled(ctx: Context): Boolean {
            val list = SysSettings.Secure.getString(ctx.contentResolver, SysSettings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            val me = "${ctx.packageName}/${AgentService::class.java.name}"
            val short = "${ctx.packageName}/.agent.AgentService"
            return list.split(':').any { it.equals(me, true) || it.equals(short, true) }
        }
    }

    /** Key events and window changes for the controller. */
    interface Listener {
        fun volumeDown()
        fun escapeKey()
        fun frontChanged(pkg: String?, name: String?)
    }

    @Volatile var listener: Listener? = null
    @Volatile var overlay: Overlay? = null
    @Volatile var filterVolume = true

    private val cancelled = AtomicBoolean(false)
    @Volatile private var cancelledAt = 0L
    private var heldStroke: GestureDescription.StrokeDescription? = null
    private var heldAt: Pt? = null
    private var lastFront: String? = null
    private val shots = Executors.newSingleThreadExecutor()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        FreefallApp.get().agentConnected(this)
        thread(name = "freefall-apps", isDaemon = true) { runCatching { launcherApps(true) } }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        overlay?.hide()
        overlay = null
        FreefallApp.get().agentDisconnected()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val t = event?.eventType ?: return
        if (t == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || t == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            val pkg = frontPackage()
            if (pkg != lastFront) {
                lastFront = pkg
                listener?.frontChanged(pkg, pkg?.let { appName(it) })
            }
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) return false
        when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN -> if (filterVolume) listener?.volumeDown()
            KeyEvent.KEYCODE_ESCAPE -> listener?.escapeKey()
        }
        return false // the key still does what it always does
    }

    // ------------------------------------------------------------ the screen

    /** Real size of the default display in pixels (gesture coordinates). */
    fun screenSize(): Pair<Int, Int> {
        val wm = getSystemService(WindowManager::class.java)
        val b = wm.maximumWindowMetrics.bounds
        return b.width() to b.height()
    }

    private fun appWindows(): List<AccessibilityWindowInfo> =
        try { windows } catch (_: Throwable) { emptyList() }.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }

    /** The package of the app in front (not the system bars or the shade). */
    fun frontPackage(): String? {
        val apps = appWindows()
        val w = apps.firstOrNull { it.isActive } ?: apps.firstOrNull { it.isFocused } ?: apps.firstOrNull()
        return w?.root?.packageName?.toString() ?: rootInActiveWindow?.packageName?.toString()
    }

    fun appName(pkg: String): String = try {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (_: Exception) {
        pkg
    }

    /** Screen rects of the bound app's windows (Private mode masks the rest). */
    fun windowRects(pkg: String): List<Rect> = appWindows().filter { it.root?.packageName == pkg }.map { w ->
        Rect().also { w.getBoundsInScreen(it) }
    }

    /** Screen rects of password fields on screen (masked in frames, never drawn over). */
    fun secureRects(): List<RectF> {
        val out = mutableListOf<RectF>()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 40 || out.size > 20) return
            if (n.isPassword) {
                val r = Rect(); n.getBoundsInScreen(r); out += RectF(r)
                return
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        for (w in try { windows } catch (_: Throwable) { emptyList() }) {
            if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION || w.type == AccessibilityWindowInfo.TYPE_SYSTEM) walk(w.root, 0)
        }
        return out
    }

    /** A screenshot through the accessibility service (when screen capture was not allowed). */
    fun screenshot(timeoutMs: Long = 1500): Bitmap? {
        val done = CountDownLatch(1)
        var out: Bitmap? = null
        takeScreenshot(Display.DEFAULT_DISPLAY, shots, object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                try {
                    val hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                    out = hw?.copy(Bitmap.Config.ARGB_8888, false)
                    hw?.recycle()
                } finally {
                    result.hardwareBuffer.close()
                    done.countDown()
                }
            }

            override fun onFailure(errorCode: Int) {
                done.countDown()
            }
        })
        done.await(timeoutMs, TimeUnit.MILLISECONDS)
        return out
    }

    // -------------------------------------------------------------- the tree

    override fun tree(pkg: String?, m: Mapping): List<AxNode> {
        val (sw, sh) = screenSize()
        val ws = appWindows()
        val chosen = if (pkg != null) ws.filter { it.root?.packageName == pkg } else
            listOfNotNull(ws.firstOrNull { it.isActive } ?: ws.firstOrNull { it.isFocused })
        val roots = chosen.mapNotNull { w ->
            val root = w.root ?: return@mapNotNull null
            val b = Rect().also { w.getBoundsInScreen(it) }
            // A window smaller than most of the screen is a dialog or a popup.
            val dialog = b.width() * b.height() < 0.8 * sw * sh
            convert(root, m, 0, insideControl = false, dialogRoot = dialog)
        }
        if (roots.isEmpty()) rootInActiveWindow?.let { r ->
            if (pkg == null || r.packageName == pkg) return listOfNotNull(convert(r, m, 0, false, false))
        }
        return roots
    }

    private fun roleOf(n: AccessibilityNodeInfo): String {
        val cls = n.className?.toString().orEmpty()
        val clickable = n.isClickable || n.isLongClickable
        return when {
            n.isEditable || cls.endsWith("EditText") || cls.endsWith("AutoCompleteTextView") ->
                if (searchField(n, cls)) SEARCH_ROLE else "field"
            cls.endsWith("CheckBox") || cls.endsWith("Switch") || cls.endsWith("SwitchCompat") ||
                cls.endsWith("ToggleButton") || cls.endsWith("SwitchMaterial") ||
                (n.isCheckable && !cls.endsWith("RadioButton")) -> "checkbox"
            cls.endsWith("RadioButton") -> "radio"
            cls.endsWith("Spinner") -> "combobox"
            cls.endsWith("SeekBar") || cls.endsWith("RatingBar") || cls.endsWith("Slider") -> "slider"
            cls.endsWith("WebView") -> "document"
            n.roleDescription()?.contains("tab", true) == true || cls.endsWith("TabView") -> "tab"
            n.roleDescription()?.contains("link", true) == true -> "link"
            clickable || cls.endsWith("Button") || cls.endsWith("ImageButton") -> "button"
            cls.endsWith("ImageView") -> if (n.contentDescription.isNullOrBlank()) "group" else "image"
            !n.text.isNullOrBlank() -> "text"
            !n.contentDescription.isNullOrBlank() && n.childCount == 0 -> "text"
            else -> "group"
        }
    }

    /**
     * A search box or a browser's address bar, from what the app's developer
     * set (the view's class and resource id), never from visible text: a field
     * merely labelled "Search messages" may still be a composer. Its Return
     * searches or loads a page, so the safety gate does not ask before it.
     */
    private fun searchField(n: AccessibilityNodeInfo, cls: String): Boolean {
        if (n.isPassword || n.isMultiLine) return false
        if (cls.contains("SearchView") || cls.endsWith("SearchAutoComplete")) return true
        val raw = n.viewIdResourceName?.substringAfter(":id/") ?: return false
        if (raw.lowercase() in ADDRESS_BAR_IDS) return true
        // url_bar, searchBox, search-input: split snake, kebab and camel case.
        val words = raw.replace(Regex("([a-z0-9])([A-Z])"), "$1_$2").lowercase().split('_', '-', '.')
        if (words.any { it in NOT_SEARCH }) return false
        return words.any { it in SEARCH_WORDS }
    }

    private fun AccessibilityNodeInfo.roleDescription(): String? =
        try { extras?.getCharSequence("AccessibilityNodeInfo.roleDescription")?.toString() } catch (_: Throwable) { null }

    private fun clean(s: CharSequence?, limit: Int = 120): String? =
        s?.toString()?.replace(Regex("\\s+"), " ")?.trim()?.take(limit)?.ifEmpty { null }

    /** Text inside a clickable container (its visible name), never from password fields. */
    private fun innerText(n: AccessibilityNodeInfo, depth: Int = 0, acc: StringBuilder = StringBuilder()): String {
        if (depth > 6 || acc.length > 100) return acc.toString()
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            if (!c.isVisibleToUser || c.isPassword) continue
            val t = clean(c.text) ?: clean(c.contentDescription)
            if (t != null) {
                if (acc.isNotEmpty()) acc.append(' ')
                acc.append(t)
            }
            innerText(c, depth + 1, acc)
        }
        return acc.toString().take(120)
    }

    private fun convert(n: AccessibilityNodeInfo, m: Mapping, depth: Int, insideControl: Boolean, dialogRoot: Boolean): AxNode? {
        if (depth > 60) return null
        if (!n.isVisibleToUser && depth > 0) return null
        var role = roleOf(n)
        val control = role != "text" && role != "image" && role != "group"
        // Text and images inside a button are its name, not elements of their own.
        if (insideControl && (role == "text" || role == "image")) role = "group"
        val r = Rect().also { n.getBoundsInScreen(it) }
        val (x0, y0) = m.toFrame(Pt(r.left.toFloat(), r.top.toFloat()))
        val (x1, y1) = m.toFrame(Pt(r.right.toFloat(), r.bottom.toFloat()))
        val text = if (n.isPassword) null else clean(n.text)
        val desc = clean(n.contentDescription)
        val showingHint = n.isShowingHintText
        val field = role == "field" || role == SEARCH_ROLE
        val title = when {
            field -> null
            text != null -> text
            desc != null -> desc
            control -> innerText(n).ifEmpty { null }
            else -> null
        }
        val label = if (field) desc else desc?.takeIf { it != title }
        val value = when {
            n.isPassword -> null
            field -> if (showingHint) null else text
            role == "checkbox" || role == "radio" -> if (n.isChecked) "1" else "0"
            role == "slider" -> n.rangeInfo?.current?.toString()
            else -> null
        }
        val kids = (0 until n.childCount).mapNotNull { i ->
            n.getChild(i)?.let { convert(it, m, depth + 1, insideControl || control, false) }
        }
        return AxNode(
            role = role,
            title = title,
            label = label,
            placeholder = clean(n.hintText) ?: if (showingHint) text else null,
            id = n.viewIdResourceName?.substringAfter(":id/")?.take(60),
            value = value,
            enabled = n.isEnabled,
            secure = n.isPassword,
            owner = n.packageName?.toString(),
            rect = intArrayOf(x0, y0, max(0, x1 - x0), max(0, y1 - y0)),
            dialog = dialogRoot || n.paneTitle != null && depth > 0,
            children = kids,
            handle = n,
        )
    }

    override fun focus(pkg: String?): AxFocus? {
        val f = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return null
        if (pkg != null && f.packageName != pkg) return null
        val role = roleOf(f)
        val title = clean(f.hintText) ?: clean(f.contentDescription) ?: f.viewIdResourceName?.substringAfter(":id/") ?: ""
        return AxFocus(role, title.take(80), if (f.isPassword) "secure" else null)
    }

    /**
     * For the log: the smallest visible node under a screen point in the top
     * window there (an app, the launcher or the system bars), with the
     * clickable thing it belongs to. Text and descriptions are cut short;
     * password fields are named only as such.
     */
    override fun hitAt(at: Pt): String? {
        val x = at.x.toInt()
        val y = at.y.toInt()
        val all = try { windows } catch (_: Throwable) { emptyList() }
        // windows are listed top first; overlays of our own are not what a tap hits.
        val w = all.firstOrNull { win ->
            win.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
                Rect().also { win.getBoundsInScreen(it) }.contains(x, y)
        } ?: return null
        val root = w.root ?: return "window of ${w.title ?: "unknown"} (no content)"
        var best: AccessibilityNodeInfo? = null
        var bestArea = Long.MAX_VALUE
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (depth > 40 || !n.isVisibleToUser) return
            val r = Rect().also { n.getBoundsInScreen(it) }
            if (!r.contains(x, y)) return
            val area = r.width().toLong() * r.height()
            if (area <= bestArea) { best = n; bestArea = area }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1) }
        }
        walk(root, 0)
        val hit = best ?: return "${root.packageName}: nothing there"
        var clicky: AccessibilityNodeInfo? = hit
        var hops = 0
        while (clicky != null && !clicky.isClickable && hops < 6) { clicky = clicky.parent; hops++ }
        fun describe(n: AccessibilityNodeInfo): String {
            val name = if (n.isPassword) "(password)" else
                (clean(n.text) ?: clean(n.contentDescription) ?: n.viewIdResourceName?.substringAfter(":id/"))?.take(40)
            val cls = n.className?.toString()?.substringAfterLast('.') ?: "View"
            return cls + (name?.let { " \"$it\"" } ?: "")
        }
        val tail = when {
            clicky == null -> " (nothing clickable)"
            clicky == hit -> " (clickable)"
            else -> " inside clickable ${describe(clicky)}"
        }
        return describe(hit) + tail + " in ${root.packageName}"
    }

    // ------------------------------------------------------- element actions

    override fun axAct(element: AxElement, action: AxAction, pkg: String?, axOnly: Boolean): String {
        val node = element.handle as? AccessibilityNodeInfo ?: throw LineError("stale_target")
        if (!node.refresh()) throw LineError("stale_target")
        if (pkg != null && node.packageName != pkg) throw LineError("off_target_element")
        when (action) {
            AxAction.Press -> {
                if (node.isEditable) {
                    // Pressing a text field puts the cursor in it.
                    if (node.isFocused || node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) ||
                        node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return "ax"
                    if (axOnly) throw LineError(AX_FOCUS_FAILED)
                }
                var n: AccessibilityNodeInfo? = node
                var hops = 0
                while (n != null && !n.isClickable && hops < 4) { n = n.parent; hops++ }
                if (n != null && n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return "ax"
                // The brain's fast path never taps: it checks the line again instead.
                if (axOnly) throw LineError(AX_FOCUS_FAILED)
                // No click action: tap its centre.
                val r = Rect().also { node.getBoundsInScreen(it) }
                return perform(Touch.Tap(Pt(r.exactCenterX(), r.exactCenterY()), 1), Mode.DRIVE, pkg)
            }
            AxAction.Focus -> {
                if (node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) ||
                    node.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)) return "ax"
                if (axOnly) throw LineError(AX_FOCUS_FAILED)
                throw LineError("bad_command: this element cannot take focus")
            }
            is AxAction.Insert -> {
                if (!node.isEditable) {
                    if (axOnly) throw LineError(AX_FOCUS_FAILED)
                    throw LineError("bad_command: element is not a text field")
                }
                if (!node.isFocused && !node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) &&
                    !node.performAction(AccessibilityNodeInfo.ACTION_CLICK) && axOnly) throw LineError(AX_FOCUS_FAILED)
                insert(node, action.text)
                return "ax"
            }
        }
    }

    // --------------------------------------------------------------- touches

    private fun requireFront(pkg: String?) {
        if (pkg == null) return
        val front = frontPackage()
        if (front != pkg) {
            throw LineError("off_target_window: ${appName(pkg)} is not on screen, and in Private mode Freefall acts only in it")
        }
    }

    override fun perform(touch: Touch, mode: Mode, pkg: String?): String {
        if (mode.postsNothing) return "dry-run"
        // A stop moments ago also stops the rest of the line it interrupted.
        if (System.currentTimeMillis() - cancelledAt < 600) throw LineError("bad_command: interrupted by the user")
        cancelled.set(false)
        return when (touch) {
            is Touch.Tap -> {
                requireFront(pkg)
                val g = GestureDescription.Builder()
                for (i in 0 until touch.count) g.addStroke(GestureDescription.StrokeDescription(point(touch.at), i * 140L, 45L))
                gesture(g.build(), touch.count * 140L + 60)
                "gesture"
            }
            is Touch.LongPress -> {
                requireFront(pkg)
                gesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(point(touch.at), 0, touch.ms)).build(), touch.ms)
                "gesture"
            }
            is Touch.Swipe -> { requireFront(pkg); swipe(touch); "gesture" }
            is Touch.Down -> {
                requireFront(pkg)
                val s = GestureDescription.StrokeDescription(point(touch.at), 0, 60, true)
                gesture(GestureDescription.Builder().addStroke(s).build(), 60)
                heldStroke = s; heldAt = touch.at
                "gesture"
            }
            is Touch.MoveHeld -> {
                val prev = heldStroke ?: throw LineError("bad_command: no finger is held")
                val from = heldAt!!
                val ms = (hypot(touch.to.x - from.x, touch.to.y - from.y) / 1.2f).toLong().coerceIn(80, 2000)
                val s = prev.continueStroke(Path().apply { moveTo(from.x, from.y); lineTo(touch.to.x, touch.to.y) }, 0, ms, true)
                gesture(GestureDescription.Builder().addStroke(s).build(), ms)
                heldStroke = s; heldAt = touch.to
                "gesture"
            }
            Touch.Up -> { lift(); "gesture" }
            is Touch.Key -> key(touch.action, pkg)
            is Touch.TypeText -> {
                requireFront(pkg)
                val f = focusedField(pkg, waitMs = 1500, openSearch = true)
                insert(f, touch.text)
                "ime"
            }
            is Touch.Pause -> { Thread.sleep(touch.ms); "noop" }
        }
    }

    private fun point(p: Pt) = Path().apply { moveTo(p.x.coerceAtLeast(0f), p.y.coerceAtLeast(0f)) }

    private fun swipe(t: Touch.Swipe) {
        val a = t.path.first()
        val path = Path().apply {
            moveTo(a.x, a.y)
            t.path.drop(1).forEach { lineTo(it.x, it.y) }
        }
        val end = t.path.last()
        try {
            var s: GestureDescription.StrokeDescription? = null
            if (t.pressMs > 0) {
                s = GestureDescription.StrokeDescription(point(a), 0, t.pressMs, true)
                gesture(GestureDescription.Builder().addStroke(s).build(), t.pressMs)
                s = s.continueStroke(path, 0, t.ms, t.holdMs > 0)
            } else {
                s = GestureDescription.StrokeDescription(path, 0, t.ms, t.holdMs > 0)
            }
            gesture(GestureDescription.Builder().addStroke(s).build(), t.ms)
            if (t.holdMs > 0 && !cancelled.get()) {
                val hold = s.continueStroke(point(end), 0, t.holdMs, false)
                gesture(GestureDescription.Builder().addStroke(hold).build(), t.holdMs)
            }
        } catch (e: LineError) {
            if (cancelled.get()) throw e
            // Some phones refuse continued strokes: one plain stroke instead.
            val plain = Path().apply { moveTo(a.x, a.y); t.path.drop(1).forEach { lineTo(it.x, it.y) } }
            gesture(GestureDescription.Builder().addStroke(
                GestureDescription.StrokeDescription(plain, 0, t.pressMs + t.ms + t.holdMs)).build(), t.pressMs + t.ms + t.holdMs)
        }
    }

    private fun lift() {
        val prev = heldStroke ?: return
        val at = heldAt ?: return
        heldStroke = null; heldAt = null
        try {
            gesture(GestureDescription.Builder().addStroke(prev.continueStroke(point(at), 0, 40, false)).build(), 40, force = true)
        } catch (_: LineError) {
            // Cancelled by the system: the finger is up anyway.
        }
    }

    /** Dispatch and wait for the gesture to finish. Throws when the system cancelled it. */
    private fun gesture(g: GestureDescription, ms: Long, force: Boolean = false) {
        if (!force && cancelled.get()) throw LineError("bad_command: interrupted by the user")
        val o = overlay
        o?.ownGesture(ms)
        val done = CountDownLatch(1)
        var ok = false
        val sent = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) { ok = true; done.countDown() }
            override fun onCancelled(gestureDescription: GestureDescription?) { done.countDown() }
        }, null)
        try {
            if (!sent) throw LineError("bad_command: Android refused the gesture")
            if (!done.await(ms + 3000, TimeUnit.MILLISECONDS)) throw LineError("bad_command: the gesture did not finish")
            if (!ok) throw LineError("bad_command: the gesture was interrupted")
        } finally {
            o?.ownGestureDone()
        }
    }

    override fun releaseAll(): List<String> {
        if (heldStroke == null) return emptyList()
        lift()
        return listOf("mouse_left")
    }

    override fun cancel() {
        // Android cannot take back a gesture in flight: the next step of the
        // line does not start, and the session lifts a held finger (releaseAll).
        cancelledAt = System.currentTimeMillis()
        cancelled.set(true)
    }

    // ------------------------------------------------------------------ keys

    /**
     * The text field typing goes to: the one with input focus; else a focused
     * editable node in the app in front (some apps report input focus late or
     * on a container); else the only text field on screen, focused first.
     */
    /** What a look for the text field found: the field, or why there is none. */
    private class FieldLook(val field: AccessibilityNodeInfo?, val editable: Int, val nodes: Int, val app: String?)

    /**
     * The text field keys and typing go to: the input-focused field, else a
     * focused editable one in the app in front, else one inside the focused
     * view, else the only one on screen (focused for the user). Null when
     * none; `nodes` counts what the app lets Freefall read at all.
     */
    private fun lookForField(pkg: String?): FieldLook {
        val f = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (f != null && f.isEditable) {
            if (pkg != null && f.packageName != pkg) throw LineError("off_target_element")
            return FieldLook(f, 1, 1, f.packageName?.toString())
        }
        val roots = appWindows().filter { it.isActive || it.isFocused }.mapNotNull { it.root }
            .ifEmpty { listOfNotNull(rootInActiveWindow) }
            .filter { pkg == null || it.packageName == pkg }
        val editable = mutableListOf<AccessibilityNodeInfo>()
        var nodes = 0
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 50 || nodes > 3000) return
            nodes++
            if (n.isEditable && n.isVisibleToUser && n.isEnabled && editable.size < 9) editable += n
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        roots.forEach { walk(it, 0) }
        val app = roots.firstOrNull()?.packageName?.toString()
        fun found(n: AccessibilityNodeInfo) = FieldLook(n, editable.size, nodes, app)
        editable.firstOrNull { it.isFocused }?.let { return found(it) }
        // A field inside the focused view (a search bar wrapping its EditText).
        f?.let { c -> editable.firstOrNull { e -> isInside(e, c) }?.let { return found(it) } }
        if (editable.size == 1) {
            val only = editable[0]
            if (!only.isPassword) {
                only.performAction(AccessibilityNodeInfo.ACTION_FOCUS) || only.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                return found(only)
            }
        }
        return FieldLook(null, editable.size, nodes, app)
    }

    /**
     * The field to type in. `waitMs`: a tap that opens a search page or shows
     * the keyboard takes a moment, so look again until then. `openSearch`
     * (typing only): with no text field at all, press the app's search button
     * (many apps show a button that opens the search page), then wait for the
     * field it opens.
     */
    private fun focusedField(pkg: String?, waitMs: Long = 0, openSearch: Boolean = false): AccessibilityNodeInfo {
        val start = System.currentTimeMillis()
        var look = lookForField(pkg)
        while (look.field == null && System.currentTimeMillis() - start < waitMs && !cancelled.get()) {
            Thread.sleep(POLL_MS)
            look = lookForField(pkg)
        }
        look.field?.let { return it }
        var pressed: String? = null
        if (openSearch && look.editable == 0 && !cancelled.get()) {
            pressed = pressSearch(pkg)
            if (pressed != null) {
                val opened = System.currentTimeMillis()
                while (System.currentTimeMillis() - opened < 2500 && !cancelled.get()) {
                    Thread.sleep(POLL_MS)
                    look = lookForField(pkg)
                    look.field?.let { return it }
                }
            }
        }
        val app = look.app?.let { appName(it) } ?: "the app in front"
        throw LineError(
            when {
                look.editable > 0 -> "bad_command: no text field has focus (${look.editable} on screen); tap the one to type in first"
                look.nodes <= 3 -> "bad_command: $app shows Freefall nothing to type in (it hides its screen from " +
                    "accessibility services: turn Freefall off and on in Settings > Accessibility, then try again)"
                pressed != null -> "bad_command: pressed $pressed but no text field opened in $app; tap the search field first"
                else -> "bad_command: no text field on screen in $app (${look.nodes} items read); tap the field you want to type in first"
            },
        )
    }

    /**
     * Press the search button of the app in front, if it has one: a visible,
     * clickable control whose resource id says search, or whose text or
     * description starts with "Search". Returns what was pressed, or null.
     */
    private fun pressSearch(pkg: String?): String? {
        val roots = appWindows().filter { it.isActive || it.isFocused }.mapNotNull { it.root }
            .ifEmpty { listOfNotNull(rootInActiveWindow) }
            .filter { pkg == null || it.packageName == pkg }
        var best: AccessibilityNodeInfo? = null
        var bestTop = Int.MAX_VALUE
        var seen = 0
        fun searchy(n: AccessibilityNodeInfo): Boolean {
            val text = (clean(n.text) ?: clean(n.contentDescription) ?: "").lowercase()
            if (Regex("^(search|find)\\b").containsMatchIn(text)) return true
            val raw = n.viewIdResourceName?.substringAfter(":id/") ?: return false
            val words = raw.replace(Regex("([a-z0-9])([A-Z])"), "$1_$2").lowercase().split('_', '-', '.')
            return words.none { it in NOT_SEARCH } && words.any { it in SEARCH_WORDS }
        }
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 50 || seen > 3000) return
            seen++
            if (n.isVisibleToUser && !n.isPassword && searchy(n)) {
                var c: AccessibilityNodeInfo? = n
                var hops = 0
                while (c != null && !c.isClickable && hops < 4) { c = c.parent; hops++ }
                if (c != null && c.isClickable && c.isEnabled) {
                    val top = Rect().also { c.getBoundsInScreen(it) }.top
                    // The top-most one: the search bar, not a "search history" row lower down.
                    if (top < bestTop) { best = c; bestTop = top }
                }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        roots.forEach { walk(it, 0) }
        val b = best ?: return null
        val name = clean(b.text) ?: clean(b.contentDescription) ?: clean(innerText(b)) ?:
            b.viewIdResourceName?.substringAfter(":id/") ?: "the search button"
        return if (b.performAction(AccessibilityNodeInfo.ACTION_CLICK)) "\"${name.take(40)}\"" else null
    }

    private fun isInside(inner: AccessibilityNodeInfo, outer: AccessibilityNodeInfo): Boolean {
        val a = Rect().also { inner.getBoundsInScreen(it) }
        val b = Rect().also { outer.getBoundsInScreen(it) }
        return b.contains(a)
    }

    private fun currentText(f: AccessibilityNodeInfo): String =
        if (f.isShowingHintText || f.isPassword) "" else f.text?.toString().orEmpty()

    /**
     * Put `text` in the field. SET_TEXT first; when the field refuses it or
     * shows something else afterwards (some apps ignore it), paste the part
     * that was typed (`typed`) through the clipboard instead.
     */
    private fun setText(f: AccessibilityNodeInfo, text: String, cursor: Int, typed: String? = null) {
        val before = currentText(f)
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        val ok = f.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (ok) select(f, cursor, cursor)
        if (f.isPassword) {
            if (ok) return
            throw LineError("bad_command: this password field does not take text from Freefall")
        }
        if (ok && (typed == null || landed(f, text))) return
        // Paste only into a field that did not change at all: one that took
        // the text and shows it formatted ("1234" as "12 34") must not get it twice.
        if (!typed.isNullOrEmpty() && unchanged(f, before) && paste(f, typed)) return
        if (ok) return // it took the action; the app shows the text its own way
        throw LineError("bad_command: this text field does not take text from Freefall (it refused typing and pasting)")
    }

    private fun unchanged(f: AccessibilityNodeInfo, before: String): Boolean {
        f.refresh()
        return currentText(f) == before
    }

    /** The field shows `text` (checked a few times: some apps update it a moment later). */
    private fun landed(f: AccessibilityNodeInfo, text: String): Boolean {
        repeat(4) { i ->
            if (i > 0) Thread.sleep(60)
            f.refresh()
            if (currentText(f) == text) return true
        }
        return false
    }

    /** Paste through the clipboard at the cursor. True when the field took it. */
    private fun paste(f: AccessibilityNodeInfo, s: String): Boolean {
        val before = currentText(f)
        val cm = getSystemService(ClipboardManager::class.java) ?: return false
        val clip = ClipData.newPlainText("Freefall", s)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            // Kept out of the clipboard preview Android shows (ClipDescription.EXTRA_IS_SENSITIVE).
            clip.description.extras = android.os.PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
            }
        }
        val latch = CountDownLatch(1)
        android.os.Handler(mainLooper).post {
            try { cm.setPrimaryClip(clip) } finally { latch.countDown() }
        }
        latch.await(1, TimeUnit.SECONDS)
        if (!f.performAction(AccessibilityNodeInfo.ACTION_PASTE)) return false
        repeat(5) { i ->
            if (i > 0) Thread.sleep(60)
            f.refresh()
            val now = currentText(f)
            if (now != before && now.contains(s)) return true
        }
        return false
    }

    private fun select(f: AccessibilityNodeInfo, start: Int, end: Int) {
        val args = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
        }
        f.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args)
    }

    /** Type into a field at its cursor (replacing a selection). Newlines press enter in one-line fields. */
    private fun insert(f: AccessibilityNodeInfo, text: String) {
        val parts = text.split('\n')
        parts.forEachIndexed { i, part ->
            if (part.isNotEmpty()) insertPlain(f, part)
            if (i < parts.size - 1) {
                if (f.isMultiLine) insertPlain(f, "\n") else enter(f)
            }
        }
    }

    private fun insertPlain(f: AccessibilityNodeInfo, s: String) {
        f.refresh()
        if (f.isPassword) {
            // A password's characters cannot be read back: the typed text replaces it.
            setText(f, s, s.length)
            return
        }
        val cur = currentText(f)
        var a = f.textSelectionStart
        var b = f.textSelectionEnd
        if (a < 0 || b < 0 || a > cur.length || b > cur.length) { a = cur.length; b = cur.length }
        if (a > b) { val t = a; a = b; b = t }
        val out = cur.substring(0, a) + s + cur.substring(b)
        setText(f, out, a + s.length, typed = s)
    }

    private fun enter(f: AccessibilityNodeInfo) {
        if (f.performAction(AccessibilityAction.ACTION_IME_ENTER.id)) return
        if (f.isMultiLine) { insertPlain(f, "\n"); return }
        throw LineError("bad_command: this field has no enter action; tap its send or search button")
    }

    /**
     * The list of all apps (Samsung's Apps screen, the app drawer): home, then
     * a swipe up from the lower middle of the home screen, which opens it on
     * One UI, Pixel and most launchers. Android's own "all apps" action is
     * not used: launchers may ignore it while Android still reports success.
     */
    private fun allApps(): String {
        if (!performGlobalAction(GLOBAL_ACTION_HOME)) throw LineError("bad_command: Android refused home")
        Thread.sleep(700) // the home screen settles (its open animation)
        if (cancelled.get()) throw LineError("bad_command: interrupted by the user")
        val (w, h) = screenSize()
        swipe(Touch.Swipe(listOf(Pt(w / 2f, h * 0.72f), Pt(w / 2f, h * 0.22f)), 260, 0))
        return "global-action+gesture"
    }

    private fun key(k: KeyAction, pkg: String?): String {
        when (k) {
            is KeyAction.System -> {
                if (k.action == KeyAction.Global.ALL_APPS) return allApps()
                val action = when (k.action) {
                    KeyAction.Global.BACK -> GLOBAL_ACTION_BACK
                    KeyAction.Global.HOME -> GLOBAL_ACTION_HOME
                    KeyAction.Global.RECENTS -> GLOBAL_ACTION_RECENTS
                    KeyAction.Global.NOTIFICATIONS -> GLOBAL_ACTION_NOTIFICATIONS
                    KeyAction.Global.QUICK_SETTINGS -> GLOBAL_ACTION_QUICK_SETTINGS
                    KeyAction.Global.ALL_APPS -> GLOBAL_ACTION_HOME // handled above
                }
                if (k.action == KeyAction.Global.BACK) requireFront(pkg)
                if (!performGlobalAction(action)) throw LineError("bad_command: Android refused $k")
                return "global-action"
            }
            is KeyAction.Text -> {
                requireFront(pkg)
                val f = focusedField(pkg, waitMs = 600)
                f.refresh()
                val cur = currentText(f)
                var a = f.textSelectionStart.coerceIn(0, cur.length)
                var b = f.textSelectionEnd.coerceIn(0, cur.length)
                if (f.textSelectionStart < 0) { a = cur.length; b = cur.length }
                if (a > b) { val t = a; a = b; b = t }
                when (k.action) {
                    KeyAction.Edit.ENTER -> enter(f)
                    KeyAction.Edit.BACKSPACE -> when {
                        f.isPassword -> setText(f, "", 0)
                        a != b -> setText(f, cur.substring(0, a) + cur.substring(b), a)
                        a > 0 -> {
                            val start = cur.offsetByCodePoints(a, -1)
                            setText(f, cur.substring(0, start) + cur.substring(a), start)
                        }
                    }
                    KeyAction.Edit.FORWARD_DELETE -> when {
                        a != b -> setText(f, cur.substring(0, a) + cur.substring(b), a)
                        a < cur.length -> setText(f, cur.substring(0, a) + cur.substring(cur.offsetByCodePoints(a, 1)), a)
                    }
                    KeyAction.Edit.SELECT_ALL -> select(f, 0, cur.length)
                    KeyAction.Edit.COPY -> if (!f.performAction(AccessibilityNodeInfo.ACTION_COPY)) throw LineError("bad_command: nothing to copy")
                    KeyAction.Edit.CUT -> if (!f.performAction(AccessibilityNodeInfo.ACTION_CUT)) throw LineError("bad_command: nothing to cut")
                    KeyAction.Edit.PASTE -> if (!f.performAction(AccessibilityNodeInfo.ACTION_PASTE)) throw LineError("bad_command: nothing to paste")
                }
                return "ime"
            }
            is KeyAction.Cursor -> {
                requireFront(pkg)
                val f = focusedField(pkg)
                val gran = if (k.dir == KeyAction.Dir.UP || k.dir == KeyAction.Dir.DOWN)
                    AccessibilityNodeInfo.MOVEMENT_GRANULARITY_LINE else AccessibilityNodeInfo.MOVEMENT_GRANULARITY_CHARACTER
                val forward = k.dir == KeyAction.Dir.RIGHT || k.dir == KeyAction.Dir.DOWN
                val args = Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_MOVEMENT_GRANULARITY_INT, gran)
                    putBoolean(AccessibilityNodeInfo.ACTION_ARGUMENT_EXTEND_SELECTION_BOOLEAN, false)
                }
                val act = if (forward) AccessibilityNodeInfo.ACTION_NEXT_AT_MOVEMENT_GRANULARITY
                else AccessibilityNodeInfo.ACTION_PREVIOUS_AT_MOVEMENT_GRANULARITY
                if (!f.performAction(act, args)) throw LineError("bad_command: the cursor cannot move further")
                return "ime"
            }
            is KeyAction.Focus -> {
                requireFront(pkg)
                val f = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: throw LineError("bad_command: nothing has focus")
                val next = f.focusSearch(if (k.forward) View.FOCUS_FORWARD else View.FOCUS_BACKWARD)
                    ?: throw LineError("bad_command: no next field")
                next.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                if (next.isEditable) next.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                return "ax"
            }
            is KeyAction.Page -> {
                requireFront(pkg)
                val (w, h) = screenSize()
                val a = Pt(w / 2f, h * (if (k.down) 0.78f else 0.22f))
                val b = Pt(w / 2f, h * (if (k.down) 0.22f else 0.78f))
                swipe(Touch.Swipe(listOf(a, b), 350, 120))
                return "gesture"
            }
            is KeyAction.Insert -> {
                requireFront(pkg)
                insert(focusedField(pkg, waitMs = 600), k.text)
                return "ime"
            }
        }
    }

    // ------------------------------------------------------------ open, copy

    override fun open(target: String, pkg: String?): String {
        val t = target.trim()
        val looksLikeUrl = !t.contains(' ') && (t.startsWith("http://") || t.startsWith("https://") ||
            Regex("^[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)+(/.*)?$").matches(t))
        if (looksLikeUrl) {
            if (pkg != null) throw LineError("off_target_app: in Private mode Freefall stays in ${appName(pkg)}")
            val uri = Uri.parse(if (t.startsWith("http")) t else "https://$t")
            if (uri.scheme != "https" && uri.scheme != "http") throw LineError("bad_command: only web addresses open")
            val view = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val before = frontPackage()
            startActivity(view)
            // Android can drop a launch without an error: the page is open once another app
            // came to the front, or at once when the app that shows it was there already.
            val shows = packageManager.resolveActivity(view, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
            if (before != null && before == shows) return "intent"
            val end = System.currentTimeMillis() + 3000
            while (System.currentTimeMillis() < end && !cancelled.get()) {
                val front = frontPackage()
                if (front != null && (front != before || front == shows)) return "intent ($front)"
                Thread.sleep(POLL_MS)
            }
            if (cancelled.get()) throw LineError("bad_command: interrupted by the user")
            // An app that shows this site itself may already have been in front: not a failure Freefall can be sure of.
            return "intent (${before ?: "the same app"} stayed in front)"
        }
        val pm = packageManager
        val match = findApp(t, launcherApps(false)) ?: findApp(t, launcherApps(true)) // or installed since
            ?: throw LineError("bad_command: no app named \"$t\" on this phone")
        val found = match.pkg
        if (pkg != null && found != pkg) throw LineError("off_target_app: in Private mode Freefall stays in ${appName(pkg)}")
        val label = match.label
        val intent = pm.getLaunchIntentForPackage(found) ?: throw LineError("bad_command: $label cannot be opened")
        if (frontPackage() == found) return "launcher" // already in front
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
        // Android can drop a launch without an error (a phone's own rules on
        // starting apps from the background): check that it came to the front.
        if (cameToFront(found, 3000)) return "launcher"
        // Else tap its icon, as a person would: the home screen may always open apps.
        val tapped = tapIcon(label)
        if (tapped != null && cameToFront(found, 3000)) return "launcher-icon ($tapped)"
        throw LineError(
            "bad_command: $label did not open (Android ignored the launch" +
                (if (tapped == null) ", and its icon is not on the home or Apps screen" else ", and tapping its icon did not open it") + ")",
        )
    }

    private class LauncherApp(val label: String, val pkg: String)

    @Volatile private var apps: Pair<Long, List<LauncherApp>>? = null

    /** The phone's apps by label. Reading every label takes a while, so the list is kept for ten minutes. */
    private fun launcherApps(again: Boolean): List<LauncherApp> {
        val now = System.currentTimeMillis()
        apps?.let { (at, list) -> if (!again && now - at < 600_000) return list }
        val pm = packageManager
        val list = pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), PackageManager.MATCH_ALL,
        ).map { LauncherApp(it.loadLabel(pm).toString(), it.activityInfo.packageName) }
        apps = now to list
        return list
    }

    private fun findApp(name: String, list: List<LauncherApp>): LauncherApp? =
        list.getOrNull(AppNames.match(name, list.map { it.label }))

    /** `pkg` is the app in front within `ms`. */
    private fun cameToFront(pkg: String, ms: Long): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end && !cancelled.get()) {
            if (frontPackage() == pkg) return true
            Thread.sleep(POLL_MS)
        }
        return frontPackage() == pkg
    }

    /**
     * Tap an app's icon by its label: on the home screen, else on the Apps
     * screen (home, then a swipe up). Returns where it was found, or null.
     */
    private fun tapIcon(label: String): String? {
        fun clickLabel(): Boolean {
            val want = label.trim().lowercase()
            val roots = appWindows().mapNotNull { it.root }.ifEmpty { listOfNotNull(rootInActiveWindow) }
            var hit: AccessibilityNodeInfo? = null
            fun walk(n: AccessibilityNodeInfo?, depth: Int) {
                if (n == null || hit != null || depth > 40) return
                val name = (clean(n.text) ?: clean(n.contentDescription))?.lowercase()
                // Launchers add badges to the description ("Gallery, 3 notifications").
                if (n.isVisibleToUser && name != null && (name == want || name.startsWith("$want,"))) hit = n
                for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
            }
            roots.forEach { walk(it, 0) }
            var c = hit ?: return false
            var hops = 0
            while (!c.isClickable && hops < 4) { c = c.parent ?: break; hops++ }
            if (c.isClickable && c.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            val r = Rect().also { (hit ?: c).getBoundsInScreen(it) }
            perform(Touch.Tap(Pt(r.exactCenterX(), r.exactCenterY()), 1), Mode.DRIVE, null)
            return true
        }
        if (!performGlobalAction(GLOBAL_ACTION_HOME)) return null
        Thread.sleep(700)
        if (cancelled.get()) return null
        if (clickLabel()) return "home screen"
        allApps()
        Thread.sleep(700)
        if (cancelled.get()) return null
        return if (clickLabel()) "Apps screen" else null
    }

    override fun copyImage(png: ByteArray): String {
        val dir = File(cacheDir, "clips").apply { mkdirs() }
        val f = File(dir, "freefall-${System.currentTimeMillis()}.png")
        dir.listFiles()?.filter { it.name != f.name }?.forEach { it.delete() }
        f.writeBytes(png)
        val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
        val cm = getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newUri(contentResolver, "Freefall image", uri))
        return "clipboard"
    }
}
