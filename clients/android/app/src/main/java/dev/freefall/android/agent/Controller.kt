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
    private var talkingState by mutableStateOf(false)
    /** Push to talk is listening (the pill's mic lights up). */
    var talking: Boolean
        get() = talkingState
        internal set(v) {
            talkingState = v
            refreshPill()
        }
    /**
     * Keep listening (Settings › Voice, on by default): one tap on the mic and
     * it listens, runs what it heard, and listens again, until the mic is
     * tapped again, Stop is pressed, or the user says "stop listening".
     */
    var handsFree by mutableStateOf(false); internal set
    /** Said while a task was running: sent when it ends (the brain runs one task at a time). */
    @Volatile private var heldCommand: String? = null
    private var handsFreeFailures = 0
    private var handsFreeRound = 0
    /** Stop was pressed: the pill offers Resume until the user asks again. */
    @Volatile private var stoppedShown = false
    var live by mutableStateOf(false); internal set
    var agentOn by mutableStateOf(false); internal set
    var captureNote by mutableStateOf<String?>(null); internal set
    /** The mode the running session got (Demo is always a dry run; Drive needs consent). */
    var sessionMode by mutableStateOf<Mode?>(null); internal set
    var partial by mutableStateOf(""); internal set
    /** "Ask before acting" (session.create `confirmations`); off is full control. */
    var askFirst by mutableStateOf(app.settings.confirmations); internal set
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
    private var lastJpeg: ByteArray? = null
    private var lastLook = 0L
    private var lastSent = 0L
    private var lastTick = 0L
    /** "Always allow": open a new session without confirmations once the task ends. */
    @Volatile private var restartWhenIdle = false
    /** This request, the user was told that a dry run touches nothing. */
    @Volatile private var dryRunTold = false

    val active: Boolean get() = running

    /** The pill's dot and Stop / Resume button follow the session. */
    private fun refreshPill() = main.post {
        val o = overlay ?: return@post
        o.talking(talkingState)
        o.state(when {
            stoppedShown -> BubbleView.State.STOPPED
            talkingState && !handsFree -> BubbleView.State.LISTENING
            label in IDLE_LABELS || label.isEmpty() || phase != Phase.READY ->
                if (handsFree) BubbleView.State.LISTENING else BubbleView.State.IDLE
            else -> BubbleView.State.WORKING
        })
    }

    /** The user asked again (typed, spoke, Resume): the pill leaves its stopped state. */
    private fun unstop() {
        if (stoppedShown) {
            stoppedShown = false
            refreshPill()
        }
    }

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
        refreshPill()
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
        override fun axAct(element: AxElement, action: AxAction, pkg: String?, axOnly: Boolean) =
            a().axAct(element, action, pkg, axOnly)
        override fun perform(touch: Touch, mode: Mode, pkg: String?) = a().perform(touch, mode, pkg)
        override fun releaseAll(): List<String> = (agent ?: AgentService.instance)?.releaseAll() ?: emptyList()
        override fun open(target: String, pkg: String?) = a().open(target, pkg)
        override fun copyImage(png: ByteArray) = a().copyImage(png)
        override fun cancel() { (agent ?: AgentService.instance)?.cancel() }
        override fun focus(pkg: String?): AxFocus? = (agent ?: AgentService.instance)?.focus(pkg)
        override fun hitAt(at: Pt): String? = (agent ?: AgentService.instance)?.hitAt(at)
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
            clientName = "freefall-android/${dev.freefall.android.BuildConfig.VERSION_NAME}",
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
        lastJpeg = null
        frameTask = frames.scheduleWithFixedDelay({
            try {
                pumpFrame()
            } catch (e: Throwable) {
                note("capture: ${e.javaClass.simpleName}: ${e.message}")
            }
        }, 0, FRAME_MS, TimeUnit.MILLISECONDS)
    }

    /** A task or Live is on: look at the screen as often as it helps. */
    private val working: Boolean get() = live || !(label in IDLE_LABELS || label.isEmpty())

    private fun pumpFrame() {
        val s = session ?: return
        if (s.created == null) return
        val now = System.currentTimeMillis()
        // The focus report for the safety gate (what Return or a typed space would press).
        if (now - lastTick >= 500) {
            lastTick = now
            s.tick()
        }
        val c = capture ?: return
        if (!working && now - lastLook < IDLE_FRAME_MS) return
        lastLook = now
        // Accessibility screenshots are rate-limited by Android.
        if (!c.usesProjection && now - lastSent < 600) return
        val f = c.grab(app.settings.frameWidth, s.cfg.privatePackage, overlay?.pill)
        c.lastError?.let { if (captureNote != it) captureNote = it }
        f ?: return
        // The same bytes: the screen is as it was (capture leaves out the pill's own
        // animation). Sent once a second all the same, so the brain knows it is current.
        val same = f.jpeg === lastJpeg || lastJpeg?.contentEquals(f.jpeg) == true
        if (same && now - lastSent < 1000) return
        lastJpeg = f.jpeg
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
        dryRunTold = false
        unstop()
        addChat("You", t)
        remember(t)
        note("you (${if (spoken) "spoken" else "typed"}, planner): $t")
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
        if (handsFree) {
            pauseHandsFree("Paused · tap the mic to listen")
            return
        }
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
        unstop()
        if (app.settings.keepListening) {
            startHandsFree()
            return
        }
        talking = true
        talkStartedAt = System.currentTimeMillis()
        main.post { overlay?.status("Listening…") }
        app.brain.prepare()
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
                        main.post { overlay?.status("Speech failed"); overlay?.reply(why) }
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
        if (handsFree) return // a tap toggles hands-free; letting go changes nothing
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
        main.post {
            overlay?.status("Needs you")
            overlay?.reply(message)
        }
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

    // ---------------------------------------------------------- hands-free

    private fun startHandsFree() {
        handsFree = true
        handsFreeFailures = 0
        heldCommand = null
        talking = true
        note("keep listening: on")
        listenAgain()
    }

    /** Stop listening (mic tapped, Stop, "stop listening", disconnected or the recognizer keeps failing). */
    private fun pauseHandsFree(status: String) {
        if (!handsFree) return
        handsFree = false
        handsFreeRound++
        heldCommand = null
        if (talkOnPhone) voice.cancelListening() else voice.stopMic()
        talking = false
        partial = ""
        note("keep listening: off ($status)")
        main.post { overlay?.status(status) }
        refreshPill()
    }

    /** One more utterance: after Freefall's own voice has finished, so it never hears itself. */
    private fun listenAgain() {
        if (!handsFree) return
        val s = session
        if (s == null) {
            pauseHandsFree("Not connected · tap the mic")
            return
        }
        if (voice.speakingNow) {
            main.postDelayed({ listenAgain() }, 300)
            return
        }
        val round = ++handsFreeRound
        talkOnPhone = usePhoneSpeech()
        talkStartedAt = System.currentTimeMillis()
        if (!talkOnPhone) {
            listenWithBrain(s, round)
            return
        }
        partial = ""
        main.post { overlay?.status(heldCommand?.let { "Next: “${it.take(30)}” · listening" } ?: "Listening…") }
        // A recognizer that never answers (some phones' services) must not leave hands-free stuck.
        worker.schedule({ main.post { if (handsFree && round == handsFreeRound) { voice.cancelListening(); listenAgain() } } },
            70, TimeUnit.SECONDS)
        app.brain.prepare()
        voice.listenOnPhone(app.settings.language,
            partial = { partial = it; overlay?.status("“$it”") },
            log = { note(it) }) { text, why ->
            if (!handsFree || round != handsFreeRound) return@listenOnPhone
            partial = ""
            when {
                !text.isNullOrBlank() -> { handsFreeFailures = 0; heardHandsFree(text) }
                why == null -> {} // silence: listen again
                else -> {
                    handsFreeFailures++
                    note("hands-free: $why")
                    if (handsFreeFailures >= 3 || why.startsWith("Freefall may not use") ||
                        why.startsWith("This phone has no speech recognizer")) {
                        addChat("Error", why)
                        pauseHandsFree("Mic paused: ${why.take(60)}")
                        return@listenOnPhone
                    }
                }
            }
            main.postDelayed({ listenAgain() }, if (why != null) 800L else 200L)
        }
    }

    /**
     * Hands-free on the brain's speech-to-text: the mic stays open and only
     * speech goes to the brain, one utterance at a time (Vad), never silence.
     */
    private fun listenWithBrain(s: ClientSession, round: Int) {
        if (!voice.micAllowed()) {
            pauseHandsFree("Allow the microphone for Freefall")
            return
        }
        val vad = dev.freefall.android.core.Vad()
        main.post { overlay?.status("Listening…") }
        s.beginTalk()
        val ok = voice.startMic { pcm ->
            if (!handsFree || round != handsFreeRound) return@startMic
            if (voice.speakingNow) { vad.reset(); return@startMic }
            when (val o = vad.feed(pcm)) {
                is dev.freefall.android.core.Vad.Out.Begin -> {
                    o.audio.forEach { s.sendAudio(it) }
                    main.post { overlay?.status("Hearing you…") }
                }
                is dev.freefall.android.core.Vad.Out.Speech -> s.sendAudio(o.audio)
                is dev.freefall.android.core.Vad.Out.End -> {
                    s.sendAudio(o.audio)
                    s.endAudio()
                    s.beginTalk()
                    main.post { overlay?.status("Listening…") }
                }
                else -> {}
            }
        }
        if (!ok) pauseHandsFree("The microphone did not start (another app may be using it)")
    }

    /** What hands-free heard: a command, "stop", or "stop listening". */
    private fun heardHandsFree(text: String) {
        val t = text.trim()
        val low = t.lowercase().trimEnd('.', '!', '?')
        if (STOP_LISTENING.matches(low)) {
            addChat("You", t)
            pauseHandsFree("Paused · tap the mic to listen")
            return
        }
        val busy = !(label in IDLE_LABELS || label.isEmpty())
        if (busy && !STOP_WORDS.matches(low)) {
            // One task at a time: this one runs when the current one ends.
            heldCommand = t
            note("next, after this task: $t")
            main.post { overlay?.status("Next: “${t.take(30)}”") }
            return
        }
        send(t, spoken = true)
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
        unstop()
        pauseHandsFree("Live is on")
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
        pauseHandsFree("Stopped · tap the mic to listen")
        // A mic left open would turn the next tap into "send what you heard".
        if (talking) {
            if (talkOnPhone) voice.cancelListening() else voice.stopMic()
            talking = false
            partial = ""
        }
        val s = session
        if (s == null) {
            overlay?.clearDrawings(byUser = true)
            return
        }
        stoppedShown = true
        s.escape(immediate = true)
        note("stopped by you (Stop)")
        main.post { overlay?.status("Stopped · ▶ resumes") }
        refreshPill()
    }

    /**
     * Resume after Stop: the task that was stopped runs again from where the
     * screen is now. With none, Freefall just listens again.
     */
    override fun resumePressed() {
        val s = session
        if (s == null) {
            tell(if (running) "Not connected to the brain yet: wait for Ready." else "Tap Start in the app first.")
            return
        }
        stoppedShown = false
        s.resumeInput()
        val last = tasks.values.filter { it.optString("state") == "stopped" }.maxByOrNull { it.optInt("task_id") }
        val id = last?.opt("task_id")
        if (id != null) {
            note("resume: task $id")
            s.taskAction(dev.freefall.android.core.Ev.TASK_ACTIVATE, id)
            main.post { overlay?.status("Resuming · ${last.optString("title").take(40)}") }
            addChat("Freefall", "Resuming “${last.optString("title")}”.")
        } else {
            main.post { overlay?.status("Ready · tap the mic") }
        }
        refreshPill()
    }

    override fun openApp() {
        app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
    }

    override fun answerInsert(text: String) { session?.insertAnswer(text) }
    override fun drawingsCleared(ids: List<String>) { session?.drawEvent("cleared", ids, "user") }
    override fun userTouch() { session?.userTouched(null) }

    override fun alwaysAllow() {
        app.settings.confirmations = false
        main.post { askFirst = false }
        note("confirmations turned off from the card (Always allow)")
        addChat("Freefall", "Full control is on: I won't ask before acting any more. " +
            "Turn “Ask before acting” back on under the mode buttons on Home whenever you like.")
        // Read at session.create only: a new session once this task is done.
        restartWhenIdle = true
    }

    /** "Ask before acting": on asks before sending, buying, deleting or typing where it cannot tell; off is full control. */
    fun setConfirmations(on: Boolean) {
        askFirst = on
        if (app.settings.confirmations == on) return
        app.settings.confirmations = on
        note("confirmations ${if (on) "on" else "off"}")
        if (label in IDLE_LABELS || label.isEmpty()) restartSession() else restartWhenIdle = true
    }

    /**
     * Diagnostics: the system actions Freefall uses, straight through the
     * accessibility service (no brain, no model): Home, Recents, Back. Each
     * line says whether Android accepted it.
     */
    fun testControls(done: (String) -> Unit) {
        val a = agent ?: AgentService.instance
        if (a == null) {
            done("accessibility service: OFF (turn on Freefall in Settings › Accessibility)")
            return
        }
        worker.execute {
            val out = StringBuilder("accessibility service: on\n")
            // Apps that guard against tapjacking hide their screens from services that are not tools.
            val tool = if (android.os.Build.VERSION.SDK_INT >= 31) {
                try { a.serviceInfo?.isAccessibilityTool } catch (e: Throwable) { null }
            } else true // Android 11 and older hide nothing from services
            out.append("accessibility tool (reads protected apps): ${when (tool) { true -> "yes"; false -> "NO: turn Freefall off and on in Settings › Accessibility"; else -> "unknown" }}\n")
            for ((name, action) in listOf(
                "home" to android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME,
                "recents" to android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS,
                "back" to android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK,
            )) {
                val ok = try { a.performGlobalAction(action) } catch (e: Throwable) { false }
                out.append("press $name: ${if (ok) "OK" else "REFUSED by Android"}\n")
                Thread.sleep(1200)
            }
            out.append("front app now: ${a.frontPackage()}\n")
            // Opening an app the way the agent does (with its check that the app came to the front).
            val opened = try { "OK via " + a.open("Settings", null) } catch (e: Throwable) { "FAILED: ${e.message}" }
            out.append("open Settings: $opened")
            Thread.sleep(800)
            note("test controls: ${out.toString().replace("\n", "; ")}")
            openApp()
            main.post { done(out.toString()) }
        }
    }

    /** Diagnostics: type into the focused field of this app the way the agent does. */
    fun testTyping(done: (String) -> Unit) {
        val a = agent ?: AgentService.instance
        if (a == null) {
            done("accessibility service: OFF")
            return
        }
        worker.execute {
            val r = try {
                "typing: OK via " + a.perform(Touch.TypeText("Freefall can type"), Mode.DRIVE, null)
            } catch (e: Throwable) {
                "typing: FAILED: ${e.message}"
            }
            note("test typing: $r")
            main.post { done(r) }
        }
    }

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
                app.settings.mode == Mode.BACKGROUND -> "One app mode needs an app: tap Pick app on Home. " +
                    "Until then this is a dry run and touches nothing."
                else -> "Phone mode needs your consent (tap Phone on Home and allow it). " +
                    "Running as ${sessionMode?.let { if (it == Mode.DRY_RUN) "a dry run, which touches nothing" else it.wire }}."
            }
            addChat("Freefall", why)
        }
        startFrames()
    }

    override fun label(label: String, detail: String?) {
        this.label = label
        refreshPill()
        if (restartWhenIdle && label in IDLE_LABELS) {
            restartWhenIdle = false
            main.post { restartSession() }
        }
        if (label in IDLE_LABELS && handsFree) {
            heldCommand?.let { next ->
                heldCommand = null
                main.postDelayed({ if (handsFree) send(next, spoken = true) }, 300)
            }
        }
        main.post {
            overlay?.status(if (stoppedShown) "Stopped · ▶ resumes" else if (detail.isNullOrBlank()) label else "$label · $detail")
        }
    }

    override fun say(text: String) {
        addChat("Freefall", text)
        // The reply in small text on the pill: readable with the sound off.
        main.post { overlay?.reply(text) }
        if (app.settings.speak && !live) {
            voice.speak(text)
            // Hands-free: drop a listen that has heard nothing yet, so the reply is
            // not taken for a command; listening starts again once it has been said.
            if (handsFree && talkOnPhone) main.post {
                if (handsFree && partial.isEmpty()) {
                    voice.cancelListening()
                    handsFreeRound++
                    main.postDelayed({ listenAgain() }, 300)
                }
            }
        }
    }

    override fun task(data: JSONObject) {
        val id = data.opt("task_id")?.toString() ?: return
        main.post { tasks[id] = data }
    }

    override fun confirm(id: String, summary: String, countdownS: Double, reply: (Boolean) -> Unit) {
        note("asks: $summary")
        val o = overlay
        if (o == null) {
            note("no overlay to ask on: denied")
            reply(false); return
        }
        o.confirm(summary, countdownS) { ok ->
            note(if (ok) "you allowed: $summary" else "denied (or no answer): $summary")
            reply(ok)
        }
    }

    override fun ran(line: String, ok: Boolean, via: String?, error: String?) {
        note(if (ok) "ok ($via): $line" else "FAILED: $line: $error")
        if (ok && via == "dry-run" && !dryRunTold) {
            dryRunTold = true
            addChat("Freefall", "Dry run: I planned “${line.take(60)}” but touched nothing. " +
                "Pick Phone (or One app) on Home to let me act.")
        }
        if (!ok && error != null && QUIET_ERRORS.none { error.startsWith(it) } && !error.contains("interrupted by the user")) {
            val text = "Could not do “${line.take(60)}”: ${error.removePrefix("bad_command: ")}"
            addChat("Error", text)
            main.post { overlay?.reply(text) }
        }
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
        if (handsFree && !talkOnPhone && (speechFallback || code == "audio")) {
            // Hands-free on the brain's speech: a cough or a door is "No speech
            // heard"; keep listening. A real speech failure moves to the phone's recognizer.
            if (!speechFallback && message.startsWith("No speech heard")) return
            brainSpeechBroken = true
            voice.stopMic()
            handsFreeRound++
            val text = "The brain could not turn your speech into text. ${Problems.explain(message)}" +
                if (usePhoneSpeech()) " Still listening, with the phone's recognizer." else ""
            addChat("Error", text)
            main.post { overlay?.reply(text) }
            if (usePhoneSpeech()) main.postDelayed({ listenAgain() }, 300)
            else pauseHandsFree("Mic paused: speech to text failed")
            return
        }
        if (handsFree && message.startsWith("busy")) {
            // Heard while a task runs (the brain's speech path): only "stop" acts then.
            main.post { overlay?.status("Busy · say stop, or wait") }
            return
        }
        if (speechFallback || code == "audio") {
            talking = false
            brainSpeechBroken = true
            val then = if (voice.recognizerAvailable && !phoneSpeechBroken)
                " The phone's recognizer is used now: tap the mic and say it again." else ""
            val text = "The brain could not turn your speech into text. ${Problems.explain(message)}$then"
            addChat("Error", text)
            main.post { overlay?.reply(text) }
        } else {
            val text = Problems.explain(message.ifEmpty { code })
            addChat("Error", text)
            main.post { overlay?.reply(text) }
        }
        if (code == "not_ours") fail(message)
    }

    override fun liveState(data: JSONObject) {
        live = data.optBoolean("on", false)
        if (!live) voice.stopMic()
    }

    override fun liveTranscript(role: String, text: String, final: Boolean) {
        if (final && text.isNotBlank()) {
            addChat(if (role == "user") "You" else "Freefall", text)
            note(if (role == "user") "you (Live): $text" else "Live said: $text")
            if (role == "user") unstop() else main.post { overlay?.reply(text) }
        }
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
        stoppedShown = true
        refreshPill()
        main.post {
            overlay?.status(why)
            overlay?.clearDrawings(byUser = true)
        }
    }

    override fun closed(reason: String?) {
        pauseHandsFree("Disconnected · tap the mic")
        frameTask?.cancel(false)
        session = null
        if (talking && !talkOnPhone) { voice.stopMic(); talking = false } // its audio had nowhere to go
        if (running) retryOrFail("The session ended${reason?.let { ": $it" } ?: ""}")
    }

    override fun log(line: String) { note(line) }

    companion object {
        /** Labels the brain shows when no task runs. */
        const val FRAME_MS = 100L
        const val IDLE_FRAME_MS = 250L
        val IDLE_LABELS = setOf("Listening", "Paused", "Ready")
        /** Hands-free: these turn the mic off. */
        val STOP_LISTENING = Regex("(?:please\\s+)?(?:stop|pause|end)\\s+listening|mic(?:rophone)?\\s+off|go\\s+to\\s+sleep|that'?s\\s+all")
        /** Hands-free: these go to the brain at once, even while a task runs (it stops the task). */
        val STOP_WORDS = Regex("(?:please\\s+)?(?:stop|cancel|halt|enough|stop\\s+it|stop\\s+that|never\\s*mind|ruko|bas)")
        /** Refusals the brain recovers from by itself (it re-reads the screen or checks again). */
        private val QUIET_ERRORS = listOf(
            "ax_focus_failed", "stale_target", "no_frame_mapping", "denied:", "bad_command: stopped by the user",
        )
    }
}
