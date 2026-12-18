package dev.freefall.android.core

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The client against the real brain (src/freefall) with the scripted demo
 * model, started through the app's own entry point
 * (app/src/main/python/freefall_android.py) exactly as the phone starts it:
 * loopback, owner token, keys only from the app.
 *
 * Needs FREEFALL_PYTHON: a Python with the brain's runtime dependencies
 * (`make test-android` sets it). Skipped without it.
 */
class BrainE2ETest {
    private var brain: Process? = null

    @After
    fun stop() {
        brain?.outputStream?.close()
        brain?.destroy()
        brain?.waitFor(5, TimeUnit.SECONDS)
        brain?.destroyForcibly()
    }

    private fun repo(): File {
        var d = File("").absoluteFile
        while (!File(d, "src/freefall").isDirectory) d = d.parentFile ?: error("repository root not found")
        return d
    }

    private fun startBrain(
        port: Int, token: String, provider: String = "fake:demo",
        args: List<String> = listOf("--decider", "local", "--stt", "off"), keys: Map<String, String> = emptyMap(),
    ): List<String> {
        val python = System.getenv("FREEFALL_PYTHON")
        assumeTrue("FREEFALL_PYTHON not set", !python.isNullOrEmpty())
        val root = repo()
        val home = kotlin.io.path.createTempDirectory("freefall-home").toFile()
        val cfg = JSONObject()
            .put("home", home.absolutePath)
            .put("port", port)
            .put("token", token)
            .put("provider", provider)
            .put("keys", JSONObject(keys as Map<*, *>))
            .put("args", org.json.JSONArray(args))
        val script = """
            import sys, time, json
            sys.path[:0] = [${pyStr(File(root, "src").path)}, ${pyStr(File(root, "clients/android/app/src/main/python").path)}]
            import freefall_android as f
            f.start(${pyStr(cfg.toString())})
            for _ in range(600):
                time.sleep(0.1)
                if json.loads(f.status())["status"] in ("stopped", "failed"):
                    break
            print(f.log_lines(), flush=True)
            print(f.status(), flush=True)
        """.trimIndent()
        val p = ProcessBuilder(python, "-I", "-c", script).directory(home).redirectErrorStream(true).start()
        brain = p
        val out = CopyOnWriteArrayList<String>()
        Thread { p.inputStream.bufferedReader().forEachLine { out += it } }.apply { isDaemon = true }.start()
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline) {
            try {
                Socket("127.0.0.1", port).close()
                return out
            } catch (e: Exception) {
                if (!p.isAlive) error("brain exited: ${out.joinToString("\n")}")
                Thread.sleep(100)
            }
        }
        error("brain did not listen: ${out.joinToString("\n")}")
    }

    private fun pyStr(s: String) = JSONObject.quote(s)

    private fun freePort() = ServerSocket(0).use { it.localPort }

    /** A 540x1200 JPEG made with Pillow (test resources). */
    private fun jpeg(w: Int, h: Int): ByteArray {
        check(w == 540 && h == 1200)
        return javaClass.classLoader!!.getResourceAsStream("frame.jpg")!!.readBytes()
    }

    class Recorder : SessionUi {
        val created = CountDownLatch(1)
        val done = CountDownLatch(1)
        val listening = CountDownLatch(1)
        val acted = CopyOnWriteArrayList<String>()
        val said = CopyOnWriteArrayList<String>()
        val tasks = CopyOnWriteArrayList<JSONObject>()
        val errors = CopyOnWriteArrayList<String>()
        @Volatile var closedReason: String? = null
        override fun sessionCreated(data: JSONObject) = created.countDown()
        override fun acting(cmdId: String, line: String, at: Pt?) {
            acted += line
        }
        override fun say(text: String) {
            said += text
        }
        override fun task(data: JSONObject) {
            tasks += data
            if (data.optString("state") == "done") done.countDown()
        }
        override fun label(label: String, detail: String?) {
            if (label == "Listening" && tasks.isNotEmpty()) listening.countDown()
        }
        override fun error(code: String, message: String, speechFallback: Boolean) {
            errors += "$code: $message"
        }
        override fun closed(reason: String?) {
            closedReason = reason
        }
    }

    class NoDevice : Device {
        val performed = CopyOnWriteArrayList<Touch>()
        // One button on screen: the brain gets an element table with every frame.
        override fun tree(pkg: String?, m: Mapping) =
            listOf(AxNode("button", title = "Search", owner = "com.example", rect = intArrayOf(200, 580, 140, 40), handle = 1))
        override fun axAct(element: AxElement, action: AxAction, pkg: String?, axOnly: Boolean) = throw LineError("no")
        override fun perform(touch: Touch, mode: Mode, pkg: String?): String {
            performed += touch
            return "gesture"
        }
        override fun releaseAll() = emptyList<String>()
        override fun open(target: String, pkg: String?) = "launcher"
        override fun copyImage(png: ByteArray) = "clipboard"
        override fun cancel() {}
    }

    private fun connect(port: Int, cfg: SessionConfig, ui: SessionUi, device: Device): ClientSession {
        var session: ClientSession? = null
        val opened = CountDownLatch(1)
        var failure: String? = null
        WsTransport.connect(
            "ws://127.0.0.1:$port/v1/session",
            { t -> ClientSession(cfg, t, device, ui).also { session = it } },
            { s -> s.start(1080, 2400); opened.countDown() },
            { why -> failure = why; opened.countDown() },
        )
        assertTrue("socket opened", opened.await(10, TimeUnit.SECONDS))
        assertEquals(null, failure)
        return session!!
    }

    @Test
    fun theDemoDryRunPlansTouchesOnTheRealBrain() {
        val port = freePort()
        val token = Owner.randomHex(32)
        val log = startBrain(port, token)
        val ui = Recorder()
        val device = NoDevice()
        val s = connect(port, SessionConfig(ownerToken = token), ui, device)
        assertTrue("session.created with the owner proof: $log", ui.created.await(10, TimeUnit.SECONDS))
        val frame = jpeg(540, 1200)
        s.offerFrame(frame, 540, 1200, 1080, 2400, s.now(), "com.example")
        s.sendText("show me a dry run")
        // Keep frames coming, as the capture loop does.
        val feeder = Thread {
            while (!Thread.interrupted()) {
                try {
                    Thread.sleep(300)
                } catch (e: InterruptedException) {
                    break
                }
                s.offerFrame(frame, 540, 1200, 1080, 2400, s.now(), "com.example")
            }
        }.apply { isDaemon = true; start() }
        val finished = ui.done.await(40, TimeUnit.SECONDS)
        feeder.interrupt()
        assertTrue("task done; errors=${ui.errors} acted=${ui.acted} log=$log", finished)
        assertTrue(ui.acted.toString(), ui.acted.any { it.startsWith("click 270 600") })
        assertTrue(ui.said.toString(), ui.said.any { it.contains("dry run") })
        assertTrue("dry-run posts nothing", device.performed.isEmpty())
        // The brain took the Phone screen's element tables (no target app): no error.
        assertTrue(ui.errors.toString(), ui.errors.isEmpty())
        s.close()
    }

    @Test
    fun anotherClientWithoutTheTokenGetsNoSession() {
        val port = freePort()
        startBrain(port, Owner.randomHex(32))
        val ui = Recorder()
        val s = connect(port, SessionConfig(ownerToken = Owner.randomHex(32)), ui, NoDevice())
        Thread.sleep(1500)
        assertEquals(null, s.created)
        assertTrue(ui.closedReason.toString(), ui.closedReason != null)
    }

    @Test
    fun aScriptedModelRefusesToDrive() {
        val port = freePort()
        val token = Owner.randomHex(32)
        startBrain(port, token)
        val ui = Recorder()
        val s = connect(port, SessionConfig(mode = Mode.DRIVE, driveConsent = true, ownerToken = token), ui, NoDevice())
        assertTrue(ui.created.await(10, TimeUnit.SECONDS))
        s.offerFrame(jpeg(540, 1200), 540, 1200, 1080, 2400, s.now(), "x")
        s.sendText("show me a dry run")
        val deadline = System.currentTimeMillis() + 10_000
        while (ui.errors.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(100)
        assertTrue(ui.errors.toString(), ui.errors.any { it.startsWith("dry_run_only") })
    }

    /**
     * Probe (FREEFALL_PROBE_PROVIDER=gemini:...): the brain started exactly as the
     * app starts it (no extra args), Phone mode, a real provider with a dummy key.
     * Prints everything that comes back. Not an assertion test.
     */
    @Test
    fun probeRealProviderAsThePhoneStartsIt() {
        val spec = System.getenv("FREEFALL_PROBE_PROVIDER")
        assumeTrue(!spec.isNullOrEmpty())
        val port = freePort()
        val token = Owner.randomHex(32)
        val keyEnv = System.getenv("FREEFALL_PROBE_KEY_ENV") ?: "GEMINI_API_KEY"
        val log = startBrain(port, token, spec!!, args = (System.getenv("FREEFALL_PROBE_ARGS") ?: "").split(" ").filter { it.isNotEmpty() }, keys = mapOf(keyEnv to "AIzaDummyKeyForProbe0000000000000000000"))
        val ui = object : SessionUi {
            override fun sessionCreated(data: JSONObject) = println("CREATED $data")
            override fun acting(cmdId: String, line: String, at: Pt?) = println("ACT $line")
            override fun say(text: String) = println("SAY $text")
            override fun task(data: JSONObject) = println("TASK $data")
            override fun label(label: String, detail: String?) = println("LABEL $label $detail")
            override fun error(code: String, message: String, speechFallback: Boolean) = println("ERROR $code $message fallback=$speechFallback")
            override fun closed(reason: String?) = println("CLOSED $reason")
            override fun log(line: String) = println("LOG $line")
            override fun stopped(why: String) = println("STOPPED $why")
        }
        val s = connect(port, SessionConfig(mode = Mode.DRIVE, driveConsent = true, ownerToken = token), ui, NoDevice())
        Thread.sleep(2000)
        val frame = jpeg(540, 1200)
        s.offerFrame(frame, 540, 1200, 1080, 2400, s.now(), "com.android.launcher")
        if (System.getenv("FREEFALL_PROBE_AUDIO") != null) {
            // 1.5 s of a 440 Hz tone, PCM16 24 kHz mono, in 100 ms chunks, as the mic sends it.
            s.beginTalk()
            repeat(15) { c ->
                val pcm = ByteArray(4800)
                for (i in 0 until 2400) {
                    val v = (Math.sin(2 * Math.PI * 440 * (c * 2400 + i) / 24000.0) * 8000).toInt()
                    pcm[2 * i] = v.toByte(); pcm[2 * i + 1] = (v shr 8).toByte()
                }
                s.sendAudio(pcm)
            }
            s.endAudio()
        } else s.sendText(System.getenv("FREEFALL_PROBE_TEXT") ?: "go to the home screen")
        repeat(40) { Thread.sleep(300); s.offerFrame(frame, 540, 1200, 1080, 2400, s.now(), "com.android.launcher") }
        println("BRAIN LOG:\n" + log.joinToString("\n"))
        s.close()
    }
}
