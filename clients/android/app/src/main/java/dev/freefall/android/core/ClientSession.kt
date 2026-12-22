package dev.freefall.android.core

import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** The socket to the brain. Sends may come from any thread. */
interface Transport {
    fun sendText(text: String): Boolean
    fun sendBinary(bytes: ByteArray): Boolean
    fun close()
}

sealed class AxAction {
    object Press : AxAction()
    object Focus : AxAction()
    data class Insert(val text: String) : AxAction()
}

data class AxFocus(val role: String, val title: String, val context: String? = null)

/**
 * The Android seams (the accessibility service, capture and launcher), so
 * the session runs and is tested on any JVM. Every method may block briefly;
 * the session calls them on its own thread.
 */
interface Device {
    /** Elements of `pkg` (Private mode) or of the app in front (null), rects in frame pixels of `m`. */
    fun tree(pkg: String?, m: Mapping): List<AxNode>
    /**
     * Act on an element without a gesture. Returns `observed.via`; throws [LineError] with the error code.
     * `axOnly` (the brain's fast path): never fall back to a tap at the element's centre; when the
     * element refuses AX focus or press, throw `ax_focus_failed` so the brain checks the line again.
     */
    fun axAct(element: AxElement, action: AxAction, pkg: String?, axOnly: Boolean = false): String
    /** Perform one touch or key. Returns `observed.via`; throws [LineError]. */
    fun perform(touch: Touch, mode: Mode, pkg: String?): String
    /** Lift a held finger, if any. Returns what was released. */
    fun releaseAll(): List<String>
    /** `open "name"`: an app by name, or a web address. Returns `observed.via`. */
    fun open(target: String, pkg: String?): String
    /** `copy X Y W H`: the brain's PNG to the clipboard. */
    fun copyImage(png: ByteArray): String
    /** Stop any gesture in flight now (Esc twice, takeover). Called from any thread. */
    fun cancel()
    /** The focused element of the bound app (or the app in front), never a value. */
    fun focus(pkg: String?): AxFocus? = null
    /** For the log: what is under a screen point (`button "Gallery" in com.app`), or null. */
    fun hitAt(at: Pt): String? = null
}

/** What the session shows and asks: the overlay and the app's screens. */
interface SessionUi {
    fun sessionCreated(data: JSONObject) {}
    fun label(label: String, detail: String?) {}
    fun say(text: String) {}
    fun task(data: JSONObject) {}
    /** Ask the user; call `reply` once (a timeout is a denial). */
    fun confirm(id: String, summary: String, countdownS: Double, reply: (Boolean) -> Unit) = reply(false)
    /** Where a line will act (screen pixels), or null when it was withdrawn. */
    fun target(cmdId: String, at: Pt?) {}
    /** A line is about to act at `at` (screen pixels). */
    fun acting(cmdId: String, line: String, at: Pt?) {}
    /** Show a drawing; null when shown, else the error code (draw_limit, draw_secure_field, draw_paused). */
    fun draw(op: DrawOp, mapping: Mapping): String? = null
    fun point(at: Pt, label: String?) {}
    fun ink(data: JSONObject, mapping: Mapping?) {}
    fun error(code: String, message: String, speechFallback: Boolean) {}
    fun liveState(data: JSONObject) {}
    fun liveTranscript(role: String, text: String, final: Boolean) {}
    fun liveActivity(who: String, active: Boolean, interrupted: Boolean) {}
    fun voiceOut(pcm: ByteArray) {}
    fun stopped(why: String) {}
    fun closed(reason: String?) {}
    fun log(line: String) {}
    /** A command line finished: what it did (`via`) or why it failed (`error`). */
    fun ran(line: String, ok: Boolean, via: String?, error: String?) {}
}

data class SessionConfig(
    val mode: Mode = Mode.DRY_RUN,
    /** Private mode: the one app (package) the session sees and acts in. */
    val privatePackage: String? = null,
    /** The app's name as the user knows it (sent as `target_app`). */
    val privateName: String? = null,
    val driveConsent: Boolean = false,
    val confirmations: Boolean = true,
    val appNotes: Boolean = true,
    val ownerToken: String? = null,
    val clientName: String = "freefall-android/0.3.9",
    val draw: Boolean = true,
    /** Speak replies on the phone (`say` lines and Live's voice). */
    val speak: Boolean = false,
    /** The drawings show in the frames (true for MediaProjection and accessibility screenshots). */
    val drawVisible: Boolean = true,
)

/**
 * One session with the brain: send frames and element tables, run the brain's
 * commands through the mode gate, answer confirmations and queries
 * (clients/core/src/session.rs and app/Sources/FreefallClient/ClientSession.swift).
 *
 * Defaults are the safe ones: dry-run mode (plan, post nothing), full-screen
 * capture unless the user picks Private mode, Esc twice (here: volume down
 * twice, or the Stop button) stops everything.
 *
 * All state lives on one thread; public methods post to it.
 */
class ClientSession(
    val cfg: SessionConfig,
    private val transport: Transport,
    private val device: Device,
    private val ui: SessionUi,
) {
    private val loop: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "freefall-session").apply { isDaemon = true }
    }
    private val started = System.nanoTime()
    private var ids = 0L
    var sessionId: String? = null
        private set
    @Volatile var created: JSONObject? = null
        private set
    private var expectedProof: String? = null
    private var seq = 0L
    private val frames = ArrayDeque<Pair<Long, Mapping>>()
    /** A table sent to the brain: its id, its elements and the package they belong to. */
    private class Table(val name: String, val elements: List<AxElement>, val owner: String?)
    private val tables = ArrayDeque<Table>()
    private var lastTable: Pair<List<AxElement>, Pair<Int, Int>>? = null
    private var tableSerial = 0
    private val queue = ArrayDeque<JSONObject>()
    private var wake: ScheduledFuture<*>? = null
    private var wakeAt = 0L
    private val finished = JSONArray()
    /** Esc twice: nothing more runs until the user asks again. */
    private val stopFlag = AtomicBoolean(false)
    private var held: Pt? = null
    private var pointer: Pt? = null
    private var lastState: String? = null
    private var lastEscapeNs = 0L
    private val closed = AtomicBoolean(false)
    private var running: String? = null
    /** The last command that finished: focus reports name it (`ax_focus.after_cmd`). */
    private var lastRan: String? = null
    /** When the last command finished, and whether a fresh focus report went out since. */
    private var lastDoneNs = 0L
    private var refreshedAfterCmd = true

    val stopped: Boolean get() = stopFlag.get()

    fun now(): Double = (System.nanoTime() - started) / 1e9

    private fun post(block: () -> Unit) {
        if (closed.get()) return
        try {
            loop.execute {
                try {
                    block()
                } catch (e: Throwable) {
                    ui.log("session error: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
        }
    }

    private fun send(type: String, data: JSONObject) {
        ids++
        transport.sendText(Envelope.encode(type, sessionId, now(), ids, data))
    }

    // ------------------------------------------------------------------ start

    /** Send `session.create`. With an owner token, nothing else is read until the brain proves it. */
    fun start(displayW: Int, displayH: Int) = post {
        val modes = JSONArray().put(Mode.DRY_RUN.wire)
        if (cfg.mode != Mode.DRY_RUN) modes.put(cfg.mode.wire)
        val caps = JSONArray().put("ax.query").put("live").put("voice.out").put("routines")
        // Element tables in every mode: the bound app's (Private), or the app in
        // front (Phone), so the model taps real buttons and fields by id.
        caps.put("ax.elements")
        if (cfg.draw) {
            caps.put("draw")
            // The overlay is in what MediaProjection captures: the model sees its own marks.
            if (cfg.drawVisible) caps.put("draw.visible")
        }
        val data = JSONObject()
            .put("client", cfg.clientName)
            .put(
                "displays",
                JSONArray().put(
                    JSONObject().put("id", 1).put("width_pt", displayW).put("height_pt", displayH).put("scale", 1)
                        .put("origin", JSONArray().put(0).put(0)),
                ),
            )
            .put("modes", modes)
            .put("mode", cfg.mode.wire)
            .put("input_backend", if (cfg.mode.postsNothing) "dry-run" else "android-accessibility")
            .put("capabilities", caps)
            .put("capture", if (cfg.privatePackage != null) "app" else "screen")
            .put("platform", "android")
            .put("confirmations", cfg.confirmations)
        if (cfg.privatePackage != null) data.put("target_app", cfg.privateName ?: cfg.privatePackage)
        if (cfg.mode == Mode.DRIVE) data.put("drive_consent", cfg.driveConsent)
        if (!cfg.appNotes) data.put("app_notes", false)
        cfg.ownerToken?.let { token ->
            val nonce = Owner.randomHex(32)
            data.put("owner_nonce", nonce).put("owner_proof", Owner.proof(token, Owner.APP, nonce))
            expectedProof = Owner.proof(token, Owner.BRAIN, nonce)
        }
        send(Ev.SESSION_CREATE, data)
    }

    // --------------------------------------------------------------- incoming

    fun onText(text: String) = post { handle(text) }

    fun onBinary(bytes: ByteArray) = post {
        if (created == null) return@post
        val p = Media.decode(bytes) ?: return@post
        if (p.kind == Media.VOICE_OUT) ui.voiceOut(p.payload)
    }

    fun onClosed(reason: String?) {
        if (closed.getAndSet(true)) return
        device.cancel()
        try {
            device.releaseAll()
        } catch (_: Throwable) {
        }
        ui.closed(reason)
        loop.shutdownNow()
    }

    fun close() {
        if (closed.get()) return
        post { releaseQuietly() }
        transport.close()
        onClosed(null)
    }

    private fun handle(text: String) {
        val e = try {
            Envelope.decode(text)
        } catch (ex: Exception) {
            ui.log("bad brain message: ${ex.message}")
            return
        }
        val d = e.data
        if (created == null) {
            // Until the brain proves the owner token, only session.created is read.
            if (e.type != Ev.SESSION_CREATED) return
            val want = expectedProof
            if (want != null && !Owner.matches(d.optStringOrNull("owner_proof"), want)) {
                ui.error("not_ours", NOT_OURS, false)
                transport.close()
                onClosed(NOT_OURS)
                return
            }
            sessionId = d.optString("session")
            created = d
            ui.sessionCreated(d)
            sendState()
            return
        }
        when (e.type) {
            Ev.LABEL -> {
                val label = d.optString("label")
                if (label == "Paused" || label == "Listening") {
                    // The task ended: what is left never runs and nothing stays held.
                    queue.clear()
                    cancelWake()
                    releaseQuietly()
                }
                ui.label(label, d.optStringOrNull("detail"))
            }
            Ev.SAY -> ui.say(d.optString("text"))
            Ev.ERROR -> ui.error(d.optString("code"), d.optString("message"), d.optBoolean("speech_fallback", false))
            Ev.TASK_UPDATED -> ui.task(d)
            Ev.COMMANDS -> {
                val cmds = d.optJSONArray("cmds") ?: JSONArray()
                for (i in 0 until cmds.length()) queue.addLast(cmds.getJSONObject(i))
                runQueue()
            }
            Ev.SAFETY_STARTED -> {
                val t = d.optJSONObject("target")
                val m = mappingFor(d.optLong("frame_seq", -1))
                if (t != null && m != null) {
                    ui.target(d.optString("cmd_id"), m.toScreen(Math.round(t.optDouble("x")), Math.round(t.optDouble("y"))))
                }
            }
            Ev.SAFETY_FINISHED -> if (d.optBoolean("withdrawn", false)) ui.target(d.optString("cmd_id"), null)
            Ev.CONFIRM_REQUEST -> confirm(d)
            Ev.AX_QUERY -> answerQuery(d)
            Ev.INK_DRAW -> ui.ink(d, frames.peekLast()?.second)
            Ev.LIVE_STATE -> ui.liveState(d)
            Ev.LIVE_TRANSCRIPT -> {
                // Live keeps listening after a stop: the user speaking again is asking again.
                if (d.optString("role") == "user" && d.optBoolean("final", false) && d.optString("text").isNotBlank()) resume()
                ui.liveTranscript(d.optString("role"), d.optString("text"), d.optBoolean("final", false))
            }
            Ev.LIVE_ACTIVITY -> ui.liveActivity(d.optString("who"), d.optBoolean("active"), d.optBoolean("interrupted"))
            Ev.CLOCK_REPORT -> {}
            Ev.SESSION_CREATED -> {}
            else -> {}
        }
    }

    private fun confirm(d: JSONObject) {
        val id = d.optString("confirm_id")
        val answered = AtomicBoolean(false)
        val reply = { approved: Boolean ->
            if (!answered.getAndSet(true)) {
                post { send(Ev.CONFIRM_REPLY, JSONObject().put("confirm_id", id).put("approved", approved && !stopped)) }
            }
        }
        if (stopped) {
            reply(false)
            return
        }
        ui.confirm(id, d.optString("summary"), d.optDouble("countdown_s", 60.0), reply)
    }

    // ----------------------------------------------------------------- frames

    /**
     * A captured frame. `front` is the package in front when it was taken;
     * in Private mode a frame of anything but the bound app is never sent.
     */
    fun offerFrame(jpeg: ByteArray, width: Int, height: Int, screenW: Int, screenH: Int, captured: Double, front: String?) {
        // Only the newest frame waits for this thread. While a command ran for
        // seconds (open, a long swipe) every frame used to queue up behind it,
        // each with a full read of the screen's elements, and the brain then
        // worked through old screens while the newest one waited.
        if (waiting.getAndSet(Offer(jpeg, width, height, screenW, screenH, captured, front)) == null) post { sendFrame() }
    }

    private class Offer(
        val jpeg: ByteArray, val width: Int, val height: Int, val screenW: Int, val screenH: Int,
        val captured: Double, val front: String?,
    )

    private val waiting = AtomicReference<Offer?>(null)

    private fun sendFrame() {
            val o = waiting.getAndSet(null) ?: return
            val (width, height) = o.width to o.height
            val (screenW, screenH) = o.screenW to o.screenH
            if (created == null) return
            if (cfg.privatePackage != null && o.front != cfg.privatePackage) return
            seq++
            val s = seq
            transport.sendBinary(Media.encode(Media.SCREEN_FRAME, now(), s, o.jpeg))
            val meta = JSONObject().put("seq", s).put("width", width).put("height", height).put("display", 1)
                .put("scale", width.toDouble() / screenW).put("captured", o.captured)
            if (cfg.privatePackage != null) {
                meta.put("region", JSONArray().put(0).put(0).put(screenW).put(screenH)).put("windows", 1)
            }
            send(Ev.FRAME_META, meta)
            val m = Mapping(width, height, screenW, screenH)
            frames.addLast(s to m)
            while (frames.size > KEEP_FRAMES) frames.removeFirst()
            sendTable(s, m)
        }

    private fun sendTable(s: Long, m: Mapping) {
        val tree = try {
            device.tree(cfg.privatePackage, m)
        } catch (e: Throwable) {
            ui.log("accessibility read failed: ${e.message}")
            return
        }
        val (elements, truncated) = Elements.table(tree, cfg.privatePackage, m.frameW, m.frameH)
        // Whose elements these are: the bound app, or the app that was in front.
        val owner = cfg.privatePackage ?: tree.firstNotNullOfOrNull { it.owner }
        val size = m.frameW to m.frameH
        val last = lastTable
        if (last != null && last.second == size && last.first.size == elements.size &&
            last.first.indices.all { last.first[it].wireEquals(elements[it]) } && tables.isNotEmpty()
        ) {
                val name = tables.removeLast().name
            tables.addLast(Table(name, plain(elements), owner))
            send(
                Ev.AX_ELEMENTS,
                JSONObject().put("table", name).put("frame_seq", s).put("frame", JSONArray().put(m.frameW).put(m.frameH))
                    .put("unchanged", true),
            )
            return
        }
        tableSerial++
        val name = "t$tableSerial"
        tables.addLast(Table(name, plain(elements), owner))
        while (tables.size > KEEP_TABLES) tables.removeFirst()
        lastTable = plain(elements) to size
        val data = JSONObject().put("table", name).put("frame_seq", s).put("frame", JSONArray().put(m.frameW).put(m.frameH))
            .put("elements", JSONArray().also { a -> elements.forEach { a.put(it.toJson()) } })
        if (truncated) data.put("truncated", true)
        send(Ev.AX_ELEMENTS, data)
    }

    /** Without the handles: acting reads the screen again, and old handles would hold old screens in memory. */
    private fun plain(elements: List<AxElement>) = elements.map { if (it.handle == null) it else it.copy(handle = null) }

    private fun answerQuery(d: JSONObject) {
        val m = frames.peekLast()?.second
        val data = JSONObject().put("query_id", d.optString("query_id"))
        if (m == null) {
            data.put("elements", JSONArray()).put("app", JSONObject.NULL)
        } else {
            val tree = try {
                device.tree(cfg.privatePackage, m)
            } catch (e: Throwable) {
                emptyList()
            }
            val (elements, _) = Elements.table(tree, cfg.privatePackage, m.frameW, m.frameH)
            data.put("app", cfg.privateName ?: JSONObject.NULL)
                .put("elements", JSONArray().also { a -> elements.forEach { a.put(it.toJson()) } })
                .put("frame", JSONArray().put(m.frameW).put(m.frameH))
        }
        send(Ev.AX_RESULT, data)
    }

    private fun mappingFor(s: Long): Mapping? = frames.firstOrNull { it.first == s }?.second

    // -------------------------------------------------------------- commands

    private fun runQueue() {
        while (queue.isNotEmpty()) {
            val c = queue.peekFirst()
            val line = c.optString("line")
            val parsed = try {
                Lines.parse(line)
            } catch (e: LineError) {
                null
            }
            if (parsed is Line.Wait && !stopped) {
                val nowNs = System.nanoTime()
                if (wake == null) {
                    wakeAt = nowNs + parsed.ms * 1_000_000
                    wake = loop.schedule({ wake = null; wakeAt = 0; runQueueAfterWait() }, parsed.ms, TimeUnit.MILLISECONDS)
                    break
                }
                if (nowNs < wakeAt) break
            }
            queue.pollFirst()
            finished.put(execute(c))
        }
        sendResults()
    }

    private fun runQueueAfterWait() {
        // The wait at the front is over: acknowledge it and go on.
        val c = queue.peekFirst() ?: return
        if ((try { Lines.parse(c.optString("line")) } catch (e: LineError) { null }) is Line.Wait) {
            queue.pollFirst()
            finished.put(result(c, ok = true, observed = JSONObject().put("via", "noop")))
        }
        runQueue()
    }

    private fun cancelWake() {
        wake?.cancel(false)
        wake = null
        wakeAt = 0
    }

    private fun sendResults() {
        if (finished.length() == 0) return
        val results = JSONArray()
        while (finished.length() > 0) results.put(finished.remove(0))
        send(Ev.COMMAND_RESULTS, JSONObject().put("results", results))
    }

    private fun result(c: JSONObject, ok: Boolean, observed: JSONObject? = null, error: String? = null): JSONObject {
        val r = JSONObject().put("cmd_id", c.optString("cmd_id")).put("ok", ok).put("at", now())
        if (error != null) r.put("error", error)
        if (observed != null) r.put("observed", observed)
        return r
    }

    private fun execute(c: JSONObject): JSONObject {
        running = c.optString("cmd_id")
        val r = try {
            result(c, ok = true, observed = run(c))
        } catch (e: LineError) {
            result(c, ok = false, error = e.message ?: "bad_command")
        } catch (e: Throwable) {
            result(c, ok = false, error = "bad_command: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            lastRan = running
            running = null
            lastDoneNs = System.nanoTime()
            refreshedAfterCmd = false
            sendState()
        }
        try {
            ui.ran(c.optString("line"), r.optBoolean("ok"), r.optJSONObject("observed")?.optString("via"), r.optStringOrNull("error"))
        } catch (_: Throwable) {
        }
        return r
    }

    private fun checkMode(cmdMode: String?) {
        val m = cmdMode?.let { Mode.of(it) }
        if (m != null && m != cfg.mode) throw LineError("bad_command: mode ${m.wire} in a ${cfg.mode.wire} session")
        when (cfg.mode) {
            Mode.DRY_RUN -> {}
            Mode.GUIDE -> throw LineError("bad_command: guide mode never acts")
            Mode.BACKGROUND -> if (cfg.privatePackage == null) throw LineError("no_target_app")
            Mode.DRIVE -> if (!cfg.driveConsent) throw LineError("bad_command: drive needs consent")
        }
    }

    private fun frameMapping(c: JSONObject): Mapping {
        val s = if (c.has("frame_seq")) c.optLong("frame_seq") else if (c.has("seq")) c.optLong("seq") else -1
        val newest = frames.peekLast()?.second
        return mappingFor(s) ?: newest.takeIf { s < 0 || onlySize() } ?: throw LineError("no_frame_mapping")
    }

    /** Every frame kept has one size: a frame no longer kept maps to the screen the same way. */
    private fun onlySize(): Boolean {
        val m = frames.peekLast()?.second ?: return false
        return frames.all { it.second == m }
    }

    private fun run(c: JSONObject): JSONObject {
        if (stopped) throw LineError("bad_command: stopped by the user")
        val lineText = c.optString("line")
        val line = try {
            Lines.parse(lineText)
        } catch (e: LineError) {
            throw LineError("bad_command: ${e.message}")
        }
        when (line) {
            is Line.DrawLine -> return drawLine(c, lineText, line)
            is Line.NoInput -> {
                if (line.verb == "point") return pointLine(c, lineText)
                return JSONObject().put("via", "noop")
            }
            is Line.Wait -> return JSONObject().put("via", "noop")
            is Line.Copy -> {
                val png = c.optJSONObject("image")?.optString("png")
                if (png.isNullOrEmpty()) throw LineError("bad_command: copy without the brain's image")
                if (cfg.mode == Mode.DRY_RUN) return planned("copy to clipboard")
                checkMode(c.optString("mode", null))
                return JSONObject().put("via", device.copyImage(java.util.Base64.getDecoder().decode(png)))
            }
            else -> {}
        }
        checkMode(c.optString("mode", null))
        if (line.isElement) return runElement(c, line)
        if (line is Line.Release && line.key == "all") {
            if (cfg.mode == Mode.DRY_RUN) return planned("release all")
            return JSONObject().put("via", "hid-events").put("released", JSONArray(releaseFinger()))
        }
        if (line is Line.Open) {
            if (cfg.mode == Mode.DRY_RUN) return planned("open")
            return JSONObject().put("via", device.open(line.target, cfg.privatePackage))
        }
        if (line is Line.Hold || line is Line.Release) return holdRelease(c, line)
        val m = frameMapping(c)
        val touches = TouchPlanner.plan(line, m, held)
        if (cfg.privatePackage != null) {
            touches.filterIsInstance<Touch.Key>().firstOrNull { it.action.leavesApp }?.let {
                throw LineError("off_target_app: in Private mode Freefall stays in ${cfg.privateName ?: "the shared app"}")
            }
        }
        val at = line.point?.let { (x, y) -> m.toScreen(x, y) }
        if (at != null) pointer = at
        ui.acting(c.optString("cmd_id"), lineText, at)
        if (cfg.mode == Mode.DRY_RUN) {
            return JSONObject().put("via", "dry-run").put("planned", JSONArray(touches.map { it.describe() }))
        }
        // What a tap lands on, read before it: the log then shows a miss plainly.
        val hit = if (at != null && touches.any { it is Touch.Tap || it is Touch.LongPress }) {
            listed(line.point!!) ?: try { device.hitAt(at) } catch (_: Throwable) { null }
        } else null
        if (at != null && hit != null) ui.log("tap ${at.x.toInt()},${at.y.toInt()} lands on $hit")
        var via = "noop"
        for (t in touches) {
            if (stopped) throw LineError("bad_command: interrupted by the user")
            via = device.perform(t, cfg.mode, cfg.privatePackage)
            if (t is Touch.MoveHeld) held = t.to
        }
        return JSONObject().put("via", via)
    }

    /** The smallest listed control at a frame point, from the newest table (no new read of the screen). */
    private fun listed(p: Pair<Long, Long>): String? = lastTable?.first
        ?.filter { p.first >= it.x && p.first < it.x + it.w && p.second >= it.y && p.second < it.y + it.h }
        ?.minByOrNull { it.w.toLong() * it.h }
        ?.let { "${it.role} \"${(it.title ?: it.label ?: it.placeholder ?: it.id ?: "").take(40)}\"" }

    private fun planned(what: String) = JSONObject().put("via", "dry-run").put("planned", JSONArray().put(what))

    private fun holdRelease(c: JSONObject, line: Line): JSONObject {
        val key = if (line is Line.Hold) line.key else (line as Line.Release).key
        if (key.startsWith("mouse_")) {
            val m = frameMapping(c)
            if (line is Line.Hold) {
                val at = pointer ?: Pt(m.screenW / 2f, m.screenH / 2f)
                if (cfg.mode == Mode.DRY_RUN) return planned("finger down $at")
                device.perform(Touch.Down(at), cfg.mode, cfg.privatePackage)
                held = at
                return JSONObject().put("via", "hid-events")
            }
            if (cfg.mode == Mode.DRY_RUN) return planned("finger up")
            if (held == null) return JSONObject().put("via", "noop")
            device.perform(Touch.Up, cfg.mode, cfg.privatePackage)
            held = null
            return JSONObject().put("via", "hid-events")
        }
        // Modifiers: a touch screen has none to hold; the brain tracks them.
        if (Keys.normalize(key) in setOf("ctrl", "shift", "alt", "fn")) {
            return JSONObject().put("via", if (cfg.mode == Mode.DRY_RUN) "dry-run" else "noop")
        }
        throw LineError("bad_command: hold works only for the mouse (a finger) on Android; use press $key")
    }

    private fun releaseFinger(): List<String> {
        val out = try {
            device.releaseAll()
        } catch (e: Throwable) {
            emptyList()
        }
        held = null
        return out
    }

    private fun releaseQuietly(): List<String> = if (cfg.mode.postsNothing || held == null) {
        held = null
        emptyList()
    } else releaseFinger()

    private fun drawLine(c: JSONObject, text: String, line: Line.DrawLine): JSONObject {
        val rect = elementRect(c)
        val op = try {
            Draw.parse(text, rect)
        } catch (e: LineError) {
            throw LineError("bad_command: ${e.message}")
        }
        if (op.element != null && rect == null) throw LineError("stale_target")
        val m = frameMapping(c)
        ui.draw(op, m)?.let { throw LineError(it) }
        return JSONObject().put("via", "overlay")
    }

    private fun pointLine(c: JSONObject, text: String): JSONObject {
        val op = Draw.parse(text, elementRect(c))
        val m = frames.peekLast()?.second ?: return JSONObject().put("via", "noop")
        val target = c.optJSONObject("target")
        val at = when {
            target != null -> m.toScreen(Math.round(target.optDouble("x")), Math.round(target.optDouble("y")))
            op.elementRect != null -> {
                val r = op.elementRect
                m.toScreen((r[0] + r[2] / 2).toLong(), (r[1] + r[3] / 2).toLong())
            }
            op.numbers.size >= 2 -> m.toScreen(op.numbers[0], op.numbers[1])
            else -> return JSONObject().put("via", "noop")
        }
        ui.point(at, op.text)
        return JSONObject().put("via", "overlay")
    }

    private fun elementRect(c: JSONObject): IntArray? {
        val r = c.optJSONObject("element") ?: return null
        val table = tables.firstOrNull { it.name == r.optString("table") }?.elements ?: return null
        val el = table.firstOrNull { it.n == r.optInt("n") } ?: return null
        return intArrayOf(el.x, el.y, el.w, el.h)
    }

    private fun runElement(c: JSONObject, line: Line): JSONObject {
        val r = c.optJSONObject("element") ?: throw LineError("bad_command: element line without a table")
        val n = when (line) {
            is Line.PressElement -> line.n
            is Line.TypeElement -> line.n
            is Line.FocusElement -> line.n
            else -> throw LineError("bad_command")
        }
        if (n != r.optInt("n")) throw LineError("bad_command: element id differs from the table reference")
        val held = tables.firstOrNull { it.name == r.optString("table") } ?: throw LineError("stale_target")
        val el = held.elements.firstOrNull { it.n == n } ?: throw LineError("stale_target")
        // Private mode: only the bound app. Phone mode: the app the table was read
        // from, which must still be in front (else the re-read below finds nothing).
        val pkg = cfg.privatePackage ?: held.owner
        // Re-read: the element must still be there with the same role, name and frame.
        val m = frames.peekLast()?.second ?: throw LineError("no_frame_mapping")
        val (now, _) = Elements.table(device.tree(pkg, m), pkg, m.frameW, m.frameH)
        // Moved a little since (a list that settled, the keyboard opening): the
        // one element with the same role and names is still the one that was meant.
        val current = now.firstOrNull { it.sameAs(el) }
            ?: now.filter { it.namedLike(el) }.singleOrNull()
            ?: throw LineError("stale_target")
        val action = when (line) {
            is Line.PressElement -> AxAction.Press
            is Line.FocusElement -> AxAction.Focus
            is Line.TypeElement -> AxAction.Insert(line.text)
            else -> throw LineError("bad_command")
        }
        if (current.enabled == false && action != AxAction.Focus) throw LineError("element_disabled")
        val readBack = JSONObject().put("role", current.role).put("title", current.title ?: JSONObject.NULL)
            .put("label", current.label ?: JSONObject.NULL)
        val center = m.toScreen((current.x + current.w / 2).toLong(), (current.y + current.h / 2).toLong())
        ui.acting(c.optString("cmd_id"), c.optString("line"), center)
        if (cfg.mode == Mode.DRY_RUN) {
            val verb = when (action) {
                AxAction.Press -> "press"; AxAction.Focus -> "focus"; is AxAction.Insert -> "insert"
            }
            return JSONObject().put("via", "dry-run").put("planned", JSONArray().put("ax $verb #$n")).put("element", readBack)
        }
        val via = device.axAct(current, action, pkg, c.optBoolean("ax_only", false))
        return JSONObject().put("via", via).put("element", readBack)
    }

    // ------------------------------------------------------------ user input

    /**
     * Esc twice: volume down twice within a second, a hardware Esc twice, or
     * the Stop button (`immediate`). Stops what runs now; the next request
     * from the user starts again.
     */
    fun escape(immediate: Boolean = false) {
        val t = System.nanoTime()
        val double = immediate || (lastEscapeNs != 0L && t - lastEscapeNs <= 1_000_000_000L)
        lastEscapeNs = if (double) 0L else t
        if (!double) {
            post { if (queue.isNotEmpty() || running != null) interrupt("user-input") }
            return
        }
        stopFlag.set(true)
        device.cancel()
        post { interrupt("escape") }
        ui.stopped("Stopped")
    }

    /** The user touched the screen (not the agent's own gesture). */
    fun userTouched(at: Pt?) = post {
        if (at != null) pointer = at
        val interrupts = cfg.mode != Mode.BACKGROUND && cfg.mode != Mode.GUIDE
        if (interrupts && (queue.isNotEmpty() || running != null || held != null)) {
            ui.log("your touch on another app took over: the task stopped")
            device.cancel()
            interrupt("user-input")
        }
    }

    private fun interrupt(scope: String) {
        val released = releaseFinger()
        cancelWake()
        val ids = queue.map { it.optString("cmd_id") }
        val at = now()
        for (c in queue) {
            finished.put(JSONObject().put("cmd_id", c.optString("cmd_id")).put("ok", false).put("at", at)
                .put("error", "bad_command: interrupted by the user"))
        }
        queue.clear()
        send(
            Ev.INPUT_NACK,
            JSONObject().put("scope", scope).put("cmd_ids", JSONArray(ids)).put("released", JSONArray(released)),
        )
        sendResults()
    }

    // --------------------------------------------------------------- outgoing

    private fun resume() {
        stopFlag.set(false)
        lastEscapeNs = 0L
    }

    fun sendText(text: String, spoken: Boolean = false, replay: Boolean = false, routineOnly: Boolean = false) = post {
        resume()
        val d = JSONObject().put("text", text)
        if (spoken) d.put("spoken", true)
        if (replay) d.put("replay", true)
        if (routineOnly) d.put("routine_only", true)
        send(Ev.INPUT_TEXT_APPEND, d)
    }

    private var audioSeq = 0L

    /** Push to talk or Live: PCM16 24 kHz mono, little endian. */
    fun sendAudio(pcm: ByteArray) = post {
        audioSeq++
        transport.sendBinary(Media.encode(Media.AUDIO_IN, now(), audioSeq, pcm))
    }

    fun beginTalk() = post { resume() }

    fun endAudio() = post { send(Ev.INPUT_AUDIO_END, JSONObject()) }

    fun startLive(provider: String?, speak: Boolean) = post {
        resume()
        val d = JSONObject().put("speak", speak)
        if (provider != null) d.put("provider", provider)
        send(Ev.LIVE_START, d)
    }

    fun stopLive() = post { send(Ev.LIVE_STOP, JSONObject()) }

    fun taskAction(type: String, id: Any) = post {
        // Running a task again (Start, Resume) is the user asking again: lines run.
        if (type == Ev.TASK_ACTIVATE) resume()
        send(type, JSONObject().put("task_id", id))
    }

    /** Resume after a stop without a new request (the pill's Resume). */
    fun resumeInput() = post { resume() }

    fun setMemory(text: String) = post { send(Ev.MEMORY_SET, JSONObject().put("text", text.take(2000))) }

    fun setRoutines(routines: JSONArray) = post {
        if (created?.optBoolean("routines", false) == true) send(Ev.ROUTINES_SET, JSONObject().put("routines", routines))
    }

    fun insertAnswer(text: String) = post { send(Ev.ANSWER_INSERT, JSONObject().put("text", text.take(2000))) }

    fun drawEvent(kind: String, ids: List<String> = emptyList(), by: String = "user") = post {
        if (!cfg.draw) return@post
        val d = JSONObject().put("kind", kind).put("by", by)
        if (ids.isNotEmpty()) d.put("ids", JSONArray(ids.take(32)))
        send(Ev.DRAW_EVENT, d)
    }

    /**
     * Called every half second: reports focus changes, and once more a moment
     * after each command. The brain trusts a focus report only when it names
     * the last command that ran (`after_cmd`) and arrived a little after it
     * (FOCUS_REPORT_LAG_S): one sent right after a tap may predate the new focus.
     */
    fun tick() = post {
        if (created == null || running != null || queue.isNotEmpty()) return@post
        val due = !refreshedAfterCmd && System.nanoTime() - lastDoneNs >= REFRESH_AFTER_CMD_NS
        if (due) refreshedAfterCmd = true
        sendState(force = due)
    }

    /** client.state on change: held input, pointer, the app in front under the privacy rule. */
    private fun sendState(force: Boolean = false) {
        if (created == null) return
        val front = when {
            cfg.privatePackage != null -> if (frontPackage == cfg.privatePackage) cfg.privateName else null
            else -> frontName
        }
        val p = pointer
        val d = JSONObject()
            .put("held", JSONArray(if (held != null) listOf("mouse_left") else emptyList<String>()))
            .put("frontmost_app", front ?: JSONObject.NULL)
            .put("pointer", JSONObject().put("x", (p?.x ?: 0f).toDouble()).put("y", (p?.y ?: 0f).toDouble()))
        if (cfg.mode == Mode.DRIVE) d.put("drive_consent", cfg.driveConsent)
        try {
            device.focus(cfg.privatePackage)?.let { f ->
                val o = JSONObject().put("role", f.role).put("title", f.title)
                f.context?.let { o.put("context", it) }
                // The last command that had run when focus was read: the brain
                // drops a report a later focus-moving command made stale.
                lastRan?.let { o.put("after_cmd", it) }
                d.put("ax_focus", o)
            }
        } catch (_: Throwable) {
        }
        val text = d.toString()
        if (text == lastState && !force) return
        lastState = text
        send(Ev.CLIENT_STATE, d)
    }

    /** The app in front changed (from the accessibility service). */
    fun frontChanged(pkg: String?, name: String?) = post {
        frontPackage = pkg
        frontName = name
        sendState()
    }

    private var frontPackage: String? = null
    private var frontName: String? = null

    /** The package in front, as the accessibility service last reported it. */
    val front: String? get() = frontPackage

    companion object {
        /** Only sizes are kept, so many: a model's answer may come seconds after the frame it saw. */
        const val KEEP_FRAMES = 600
        const val KEEP_TABLES = 40
        /** A little over the brain's FOCUS_REPORT_LAG_S (1.2 s). */
        const val REFRESH_AFTER_CMD_NS = 1_500_000_000L
        const val NOT_OURS = "The brain did not prove it is the brain this app started, so nothing was sent. " +
            "Close Freefall and open it again."
    }
}
