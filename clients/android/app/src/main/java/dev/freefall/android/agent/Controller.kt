package dev.freefall.android.agent

import android.content.Intent
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.freefall.android.FreefallApp
import dev.freefall.android.core.AxAction
import dev.freefall.android.core.AxElement
import dev.freefall.android.core.AxFocus
import dev.freefall.android.core.AxNode
import dev.freefall.android.core.ClientSession
import dev.freefall.android.core.Device
import dev.freefall.android.core.DrawOp
import dev.freefall.android.core.LineError
import dev.freefall.android.core.Mapping
import dev.freefall.android.core.Mode
import dev.freefall.android.core.Pt
import dev.freefall.android.core.SessionConfig
import dev.freefall.android.core.SessionUi
import dev.freefall.android.core.Touch
import dev.freefall.android.core.WsTransport
import dev.freefall.android.data.Problems
import dev.freefall.android.data.Providers
import dev.freefall.android.ui.MainActivity
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** One line of the conversation shown in the app. */
data class ChatLine(val who: String, val text: String, val at: Long = System.currentTimeMillis())

/**
 * The app's one agent: starts the brain, opens the session, feeds it frames,
 * shows what it says and does, and stops it (app/Sources/FreefallApp/AppState.swift).
 * State is Compose state, so the screens follow it.
 */
class Controller(private val app: FreefallApp) : SessionUi, OverlayActions, AgentService.Listener {
    enum class Phase { IDLE, STARTING_BRAIN, CONNECTING, READY, FAILED }

    var phase by mutableStateOf(Phase.IDLE); internal set
    var label by mutableStateOf(""); internal set
    var error by mutableStateOf<String?>(null); internal set
    var talking by mutableStateOf(false); internal set
    var live by mutableStateOf(false); internal set
    var agentOn by mutableStateOf(false); internal set
    var captureNote by mutableStateOf<String?>(null); internal set
    /** The mode the running session got (Demo is always a dry run; Drive needs consent). */
    var sessionMode by mutableStateOf<Mode?>(null); internal set
    var partial by mutableStateOf(""); internal set
    val chat = mutableStateListOf<ChatLine>()
    val tasks = mutableStateMapOf<String, JSONObject>()
    val log = mutableStateListOf<String>()

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "freefall-controller").apply { isDaemon = true } }
    private val frames = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "freefall-frames").apply { isDaemon = true } }
    private var frameTask: ScheduledFuture<*>? = null
    @Volatile private var session: ClientSession? = null
    private var capture: Capture? = null
    private var overlay: Overlay? = null
    private var agent: AgentService? = null
    private val voice = Voice(app)
    /** Compose state (thread-safe), so Start/Quit follows it by itself. */
    internal var running by mutableStateOf(false)
    private var retries = 0
    /** Each connect is a new generation; callbacks of an older session are dropped. */
    private val generation = AtomicInteger()
    private var retryTask: ScheduledFuture<*>? = null
    /** The brain has speech-to-text this session (session.created "stt" is not off). */
    @Volatile private var brainStt = false
    /** This run, the brain's speech-to-text failed (no key, no credit...): use the phone's. */
    @Volatile private var brainSpeechBroken = false
    /** This run, every recognizer on the phone failed: use the brain's if it has one. */
    @Volatile private var phoneSpeechBroken = false
    private var talkOnPhone = false
    private var talkStartedAt = 0L
    /** The press that ended a tap-to-talk utterance: its release does nothing more. */
    private var ignoreUp = false
    private var lastHash = 0
    private var lastSent = 0L

    val active: Boolean get() = running

    private fun note(line: String) = main.post {
        log += line
        while (log.size > 300) log.removeAt(0)
    }

    private fun addChat(who: String, text: String) = main.post {
        chat += ChatLine(who, text)
        while (chat.size > 200) chat.removeAt(0)
    }

    // --------------------------------------------------------------- agent

    fun attachAgent(service: AgentService) = main.post {
        agent = service
        agentOn = true
        service.listener = this
        service.filterVolume = app.settings.volumeStop
        val o = Overlay(service, this)
        overlay = o
        service.overlay = o
        if (running) o.show(app.settings.bubble)
    }

    fun detachAgent() = main.post {
        agent = null
        agentOn = false
        overlay = null
        if (running) {
            error = "Freefall's accessibility service was turned off, so Freefall cannot see or act. Turn it on again in Accessibility settings."
            stop()
        }
    }

    /** Calls the accessibility service when it runs; a clear error when it does not. */
    private val device = object : Device {
        private fun a() = agent ?: AgentService.instance
            ?: throw LineError("bad_command: Freefall's accessibility service is off, so it cannot act")
        override fun tree(pkg: String?, m: Mapping): List<AxNode> = a().tree(pkg, m)
        override fun axAct(element: AxElement, action: AxAction, pkg: String?) = a().axAct(element, action, pkg)
        override fun perform(touch: Touch, mode: Mode, pkg: String?) = a().perform(touch, mode, pkg)
        override fun releaseAll(): List<String> = (agent ?: AgentService.instance)?.releaseAll() ?: emptyList()
        override fun open(target: String, pkg: String?) = a().open(target, pkg)
        override fun copyImage(png: ByteArray) = a().copyImage(png)
        override fun cancel() { (agent ?: AgentService.instance)?.cancel() }
        override fun focus(pkg: String?): AxFocus? = (agent ?: AgentService.instance)?.focus(pkg)
    }

    // --------------------------------------------------------- start, stop

    /** Start (from FreefallService, after it is in the foreground). */
    fun start(projection: MediaProjection?) {
        capture?.close()
        capture = Capture(projection) { agent ?: AgentService.instance }
        captureNote = if (projection == null) "Screen capture was not allowed: Freefall uses accessibility screenshots (slower)." else null
        running = true
        retries = 0
        error = null
        main.post { overlay?.show(app.settings.bubble) }
        connect()
    }

    /** Settings changed: open a new session with them (restarting the brain if needed). */
    fun restartSession() {
        if (!running) return
        val old = session
        session = null
        retries = 0
        connect() // a new generation first, so closing the old session is not taken for a lost one
        worker.execute { old?.close() }
    }

    private fun connect() {
        val my = generation.incrementAndGet()
        retryTask?.cancel(false)
        retryTask = null
        worker.execute { connect(my) }
    }

    private fun connect(my: Int) {
        if (!running || my != generation.get()) return
        val a = agent ?: AgentService.instance
        if (a == null) {
            fail("Turn on Freefall in Settings > Accessibility first: it is how Freefall sees the screen and taps.")
            return
        }
        phase = Phase.STARTING_BRAIN
        label = "Starting the brain"
        val run = try {
            app.brain.ensure()
        } catch (e: Exception) {
            fail(e.message ?: "The brain did not start.")
            return
        }
        if (!running) return
        phase = Phase.CONNECTING
        label = "Connecting"
        val s = app.settings
        val provider = Providers.named(s.provider)
        val mode = Providers.effectiveMode(s.mode, provider, s.driveConsent, s.privatePackage.isNotEmpty())
        val pkg = s.privatePackage.ifEmpty { null }
        val cfg = SessionConfig(
            mode = mode,
            privatePackage = pkg,
            privateName = pkg?.let { s.privateName.ifEmpty { a.appName(it) } },
            driveConsent = s.driveConsent,
            confirmations = s.confirmations,
            appNotes = s.appNotes,
            ownerToken = run.token,
            draw = s.draw,
            speak = s.speak,
        )
        sessionMode = mode
        val (sw, sh) = a.screenSize()
        WsTransport.connect(
            "ws://127.0.0.1:${run.port}/v1/session",
            makeSession = { t -> ClientSession(cfg, t, device, Link(my)) },
            onOpen = { cs ->
                if (!running || my != generation.get()) {
                    cs.close() // replaced while it connected
                } else {
                    val prev = session
                    session = cs
                    if (prev != null && prev !== cs) prev.close()
                    cs.frontChanged(a.frontPackage(), a.frontPackage()?.let { a.appName(it) })
                    cs.start(sw, sh)
                }
            },
            onFail = { why -> if (my == generation.get()) retryOrFail("Could not connect to the brain: $why") },
        )
    }

    /**
     * One session's view of the controller. Only the newest session may report
     * that it closed or failed: an older one (closed on purpose by a restart)
     * must not drop the session that replaced it or start another reconnect.
     */
    private inner class Link(private val gen: Int) : SessionUi by this@Controller {
        private fun current() = gen == generation.get()
        override fun sessionCreated(data: JSONObject) { if (current()) this@Controller.sessionCreated(data) }
        override fun error(code: String, message: String, speechFallback: Boolean) {
            if (current()) this@Controller.error(code, message, speechFallback)
        }
        override fun stopped(why: String) { if (current()) this@Controller.stopped(why) }
        override fun closed(reason: String?) { if (current()) this@Controller.closed(reason) }
    }

    private fun retryOrFail(why: String) {
        note(why)
        if (!running) return
        if (retries < 3) {
            retries++
            label = "Reconnecting"
            retryTask = worker.schedule({ connect() }, 1500L * retries, TimeUnit.MILLISECONDS)
        } else fail(why)
    }

    private fun fail(why: String) {
        phase = Phase.FAILED
        error = why
        label = "Not running"
        note("error: $why")
        main.post { overlay?.status("Freefall: not running") }
    }

    /** Quit: end the session, capture and brain (the notification's Quit). */
    fun stop() {
        running = false
        frameTask?.cancel(false); frameTask = null
        voice.stopMic(); voice.stopPlaying(); voice.stopSpeaking()
        talking = false; live = false
        val s = session
        session = null
        s?.close()
        capture?.close(); capture = null
        main.post { overlay?.hide() }
        worker.execute { app.brain.stop() }
        phase = Phase.IDLE
        label = ""
        sessionMode = null
    }

    // -------------------------------------------------------------- frames

    private fun startFrames() {
        frameTask?.cancel(false)
        lastHash = 0
        frameTask = frames.scheduleWithFixedDelay({
            try {
                pumpFrame()
            } catch (e: Throwable) {
                note("capture: ${e.javaClass.simpleName}: ${e.message}")
            }
        }, 0, 250, TimeUnit.MILLISECONDS)
    }

    private fun pumpFrame() {
        val s = session ?: return
        val c = capture ?: return
        if (s.created == null) return
        val now = System.currentTimeMillis()
        // Accessibility screenshots are rate-limited by Android.
        if (!c.usesProjection && now - lastSent < 600) return
        val f = c.grab(app.settings.frameWidth, s.cfg.privatePackage)
        c.lastError?.let { if (captureNote != it) captureNote = it }
        f ?: return
        val h = f.jpeg.contentHashCode()
        if (h == lastHash && now - lastSent < 1000) return
        lastHash = h
        lastSent = now
        s.offerFrame(f.jpeg, f.width, f.height, f.screenW, f.screenH, s.now(), f.front)
    }

    // --------------------------------------------------------------- input

    fun send(text: String, spoken: Boolean = false) {
        val t = text.trim()
        if (t.isEmpty()) return
        val s = session
        if (s == null || s.created == null) {
            error = if (running) "Freefall is still starting." else "Start Freefall first."
            return
        }
        voice.stopSpeaking()
        addChat("You", t)
        remember(t)
        s.sendText(t, spoken = spoken)
    }

    private fun remember(t: String) {
        val arr = try { JSONArray(app.settings.history) } catch (_: Exception) { JSONArray() }
        val out = JSONArray().put(t)
        for (i in 0 until arr.length()) if (arr.optString(i) != t && out.length() < 50) out.put(arr.optString(i))
        app.settings.history = out.toString()
    }

    /**
     * Phone recognizer or the brain's speech-to-text. Auto prefers the phone's
     * (free, no key, works with any model) and uses the brain's when the phone
     * has none or all of its recognizers failed; each falls back to the other
     * after it fails, for the rest of this run.
     */
    /** Diagnostics: the speech setting, what this phone has and what failed this run. */
    fun speechReport(): String =
        "setting=${app.settings.speech} next=${if (usePhoneSpeech()) "phone" else "brain"} brain_stt=$brainStt " +
            "brain_failed=$brainSpeechBroken phone_failed=$phoneSpeechBroken mic_in_background=${FreefallService.micType} " +
            "recognizers=${voice.recognizers()}"

    private fun usePhoneSpeech(): Boolean {
        val phoneOk = voice.recognizerAvailable && !phoneSpeechBroken
        val brainOk = brainStt && !brainSpeechBroken
        return when (app.settings.speech) {
            "phone" -> true
            "brain" -> !brainOk && voice.recognizerAvailable
            else -> phoneOk || !brainOk
        }
    }

    /**
     * The mic: hold to talk (release sends), or tap once to talk and let it end
     * by itself after a pause (the phone's recognizer) or tap again to send.
     */
    override fun talkDown() {
        if (talking) {
            ignoreUp = true
            finishTalk()
            return
        }
        ignoreUp = false
        val s = session
        if (s == null) {
            tell(if (running) "Not connected to the brain yet (${label.ifEmpty { "starting" }}). Wait for Ready, then tap the mic again."
                 else "Tap Start first, then the mic.")
            return
        }
        if (live) {
            tell("Live is on: just speak. Tap the Live button to turn it off.")
            return
        }
        if (!voice.micAllowed()) {
            tell("Allow the microphone for Freefall (Settings > Permissions), then tap the mic again.")
            return
        }
        voice.stopSpeaking()
        talking = true
        talkStartedAt = System.currentTimeMillis()
        main.post { overlay?.status("Listening…") }
        talkOnPhone = usePhoneSpeech()
        if (talkOnPhone) {
            partial = ""
            watchTalk(60)
            voice.listenOnPhone(app.settings.language,
                partial = { partial = it; overlay?.status("“$it”") },
                log = { note(it) }) { text, why ->
                talking = false
                partial = ""
                when {
                    !text.isNullOrBlank() -> send(text, spoken = true)
                    why == null -> main.post { overlay?.status("Did not hear anything") }
                    else -> {
                        main.post { overlay?.status("Speech failed") }
                        if (!why.startsWith("Freefall may not use") && !why.contains("stopped (")) phoneSpeechBroken = true
                        val next = if (phoneSpeechBroken && brainStt && !brainSpeechBroken)
                            " Next time the brain's speech-to-text is used." else ""
                        error = why + next
                        addChat("Error", why + next)
                    }
                }
            }
        } else {
            s.beginTalk()
            if (!voice.startMic { s.sendAudio(it) }) {
                talking = false
                tell("The microphone did not start (another app may be using it).")
                return
            }
            // Tap to talk on the brain's path: send after 30 s at most.
            val started = talkStartedAt
            worker.schedule({ if (talking && talkStartedAt == started && !talkOnPhone) finishTalk() }, 30, TimeUnit.SECONDS)
        }
    }

    override fun talkUp() {
        if (!talking || ignoreUp) { ignoreUp = false; return }
        // A short tap: keep listening (tap again to send, or the phone's recognizer ends by itself).
        if (System.currentTimeMillis() - talkStartedAt < 600) {
            main.post { overlay?.status(if (talkOnPhone) "Listening… (stops after a pause)" else "Listening… tap to send") }
            return
        }
        finishTalk()
    }

    /** A message where the user looks: the status card and the conversation. */
    private fun tell(message: String) {
        error = message
        addChat("Error", message)
        main.post { overlay?.status(message.take(80)) }
    }

    /**
     * The phone's recognizer must answer within `seconds`; one that never does
     * (some phones' services) would otherwise leave the mic stuck on, and every
     * later tap would do nothing.
     */
    private fun watchTalk(seconds: Long) {
        val started = talkStartedAt
        worker.schedule({
            if (talking && talkOnPhone && talkStartedAt == started) {
                voice.cancelListening()
                talking = false
                partial = ""
                phoneSpeechBroken = true
                tell("The phone's speech recognizer did not answer. Tap the mic and try again" +
                    (if (brainStt && !brainSpeechBroken) " (the brain's speech-to-text is used now)." else "."))
            }
        }, seconds, TimeUnit.SECONDS)
    }

    private fun finishTalk() {
        if (!talking) return
        if (talkOnPhone) {
            voice.stopListening()
            watchTalk(5)
        } else {
            voice.stopMic()
            session?.endAudio()
            talking = false
        }
    }

    fun toggleLive() {
        val s = session ?: return
        if (live) {
            s.stopLive()
            voice.stopMic()
            live = false
            return
        }
        if (!voice.micAllowed()) {
            error = "Allow the microphone for Live."
            return
        }
        s.startLive(app.settings.liveProvider, app.settings.speak)
        voice.startMic(live = true) { s.sendAudio(it) }
        live = true
    }

    fun taskAction(type: String, id: Any) = session?.taskAction(type, id)

    fun pushMemory() = session?.setMemory(app.settings.memory)

    fun saveRoutine(routine: JSONObject) {
        val arr = try { JSONArray(app.settings.routines) } catch (_: Exception) { JSONArray() }
        arr.put(routine)
        app.settings.routines = arr.toString()
        session?.setRoutines(arr)
    }

    // ------------------------------------------------- AgentService.Listener

    override fun volumeDown() { session?.escape(false) }
    override fun escapeKey() { session?.escape(false) }
    override fun frontChanged(pkg: String?, name: String?) { session?.frontChanged(pkg, name) }

    // ------------------------------------------------------ OverlayActions

    override fun stopPressed() {
        voice.stopSpeaking(); voice.stopPlaying()
        session?.escape(immediate = true) ?: overlay?.clearDrawings(byUser = true)
    }

    override fun openApp() {
        app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
    }

    override fun answerInsert(text: String) { session?.insertAnswer(text) }
    override fun drawingsCleared(ids: List<String>) { session?.drawEvent("cleared", ids, "user") }
    override fun userTouch() { session?.userTouched(null) }

    // ----------------------------------------------------------- SessionUi

    override fun sessionCreated(data: JSONObject) {
        retries = 0
        brainStt = data.optString("stt", "off").let { it.isNotEmpty() && it != "off" }
        phase = Phase.READY
        label = "Ready"
        error = null
        main.post { overlay?.status("Ready") }
        val s = session ?: return
        if (app.settings.memory.isNotBlank()) s.setMemory(app.settings.memory)
        try {
            val r = JSONArray(app.settings.routines)
            if (r.length() > 0) s.setRoutines(r)
        } catch (_: Exception) {
        }
        if (sessionMode != app.settings.mode) {
            val why = when {
                Providers.named(app.settings.provider).scripted -> "The Demo model only plans (dry run): pick a real model to act."
                else -> "Drive needs your consent: running in ${sessionMode?.wire}."
            }
            addChat("Freefall", why)
        }
        startFrames()
    }

    override fun label(label: String, detail: String?) {
        this.label = label
        main.post { overlay?.status(if (detail.isNullOrBlank()) label else "$label · $detail") }
    }

    override fun say(text: String) {
        addChat("Freefall", text)
        main.post { overlay?.status(text.take(80)) }
        if (app.settings.speak && !live) voice.speak(text)
    }

    override fun task(data: JSONObject) {
        val id = data.opt("task_id")?.toString() ?: return
        main.post { tasks[id] = data }
    }

    override fun confirm(id: String, summary: String, countdownS: Double, reply: (Boolean) -> Unit) {
        val o = overlay
        if (o == null) {
            reply(false); return
        }
        o.confirm(summary, countdownS, reply)
    }

    override fun target(cmdId: String, at: Pt?) { overlay?.target(at) }

    override fun acting(cmdId: String, line: String, at: Pt?) {
        overlay?.target(null)
        at?.let { overlay?.acting(it) }
        note("> $line")
    }

    override fun draw(op: DrawOp, mapping: Mapping): String? {
        val o = overlay ?: return "draw_paused"
        if (op.kind == "answer") {
            o.answer(op.text ?: return "bad_command: answer needs text")
            return null
        }
        val secure = try { (agent ?: AgentService.instance)?.secureRects() ?: emptyList() } catch (_: Throwable) { emptyList() }
        return o.draw(op, mapping, secure)
    }

    override fun point(at: Pt, label: String?) { overlay?.point(at, label) }
    override fun ink(data: JSONObject, mapping: Mapping?) { overlay?.ink(data, mapping) }

    override fun error(code: String, message: String, speechFallback: Boolean) {
        note("error $code: $message")
        if (speechFallback || code == "audio") {
            talking = false
            brainSpeechBroken = true
            val then = if (voice.recognizerAvailable && !phoneSpeechBroken)
                " The phone's recognizer is used now: tap the mic and say it again." else ""
            addChat("Error", "The brain could not turn your speech into text. ${Problems.explain(message)}$then")
        } else addChat("Error", Problems.explain(message.ifEmpty { code }))
        if (code == "not_ours") fail(message)
    }

    override fun liveState(data: JSONObject) {
        live = data.optBoolean("on", false)
        if (!live) voice.stopMic()
    }

    override fun liveTranscript(role: String, text: String, final: Boolean) {
        if (final && text.isNotBlank()) addChat(if (role == "user") "You" else "Freefall", text)
    }

    override fun liveActivity(who: String, active: Boolean, interrupted: Boolean) {
        // Only a real barge-in stops the voice (the mic sends silence while it plays, so this is the user).
        if (interrupted) voice.stopPlaying()
    }

    override fun voiceOut(pcm: ByteArray) {
        if (app.settings.speak) voice.play(pcm)
    }

    override fun stopped(why: String) {
        label = why
        main.post {
            overlay?.status(why)
            overlay?.clearDrawings(byUser = true)
        }
    }

    override fun closed(reason: String?) {
        frameTask?.cancel(false)
        session = null
        if (talking && !talkOnPhone) { voice.stopMic(); talking = false } // its audio had nowhere to go
        if (running) retryOrFail("The session ended${reason?.let { ": $it" } ?: ""}")
    }

    override fun log(line: String) { note(line) }
}
