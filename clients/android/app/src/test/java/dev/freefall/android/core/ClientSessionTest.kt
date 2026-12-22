package dev.freefall.android.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** The session against a scripted brain and a fake phone (no Android, no network). */
class ClientSessionTest {
    class FakeTransport : Transport {
        val texts = LinkedBlockingQueue<JSONObject>()
        val binaries = LinkedBlockingQueue<ByteArray>()
        override fun sendText(text: String): Boolean = texts.add(JSONObject(text))
        override fun sendBinary(bytes: ByteArray): Boolean = binaries.add(bytes)
        override fun close() {}

        fun next(type: String, timeoutMs: Long = 3000): JSONObject {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (true) {
                val left = deadline - System.currentTimeMillis()
                val e = texts.poll(left.coerceAtLeast(1), TimeUnit.MILLISECONDS) ?: error("no $type")
                if (e.getString("type") == type) return e
            }
        }
    }

    class FakeDevice : Device {
        val performed = CopyOnWriteArrayList<Touch>()
        val acted = CopyOnWriteArrayList<Pair<AxElement, AxAction>>()
        val axOnly = CopyOnWriteArrayList<Boolean>()
        val actedIn = CopyOnWriteArrayList<String?>()
        val hits = CopyOnWriteArrayList<Pt>()
        var focused: AxFocus? = null
        val opened = CopyOnWriteArrayList<String>()
        var nodes: List<AxNode> = emptyList()
        var cancels = 0
        override fun tree(pkg: String?, m: Mapping) = nodes
        override fun focus(pkg: String?): AxFocus? = focused
        override fun axAct(element: AxElement, action: AxAction, pkg: String?, axOnly: Boolean): String {
            acted += element to action
            actedIn += pkg
            this.axOnly += axOnly
            return "ax-press"
        }
        override fun perform(touch: Touch, mode: Mode, pkg: String?): String {
            performed += touch
            return "gesture"
        }
        override fun releaseAll(): List<String> = emptyList()
        override fun open(target: String, pkg: String?): String {
            opened += target
            return "launcher"
        }
        override fun copyImage(png: ByteArray) = "clipboard"
        override fun hitAt(at: Pt): String? {
            hits += at
            return "Button \"Gallery\" (clickable) in com.launcher"
        }
        override fun cancel() {
            cancels++
        }
    }

    class Ui : SessionUi {
        val said = CopyOnWriteArrayList<String>()
        val draws = CopyOnWriteArrayList<DrawOp>()
        var confirmAnswer = false
        override fun say(text: String) {
            said += text
        }
        override fun draw(op: DrawOp, mapping: Mapping): String? {
            draws += op
            return null
        }
        override fun confirm(id: String, summary: String, countdownS: Double, reply: (Boolean) -> Unit) = reply(confirmAnswer)
    }

    private fun brain(type: String, data: JSONObject) =
        JSONObject().put("type", type).put("id", "b1").put("session", "s_1").put("ts", 1.0).put("data", data).toString()

    private fun setup(cfg: SessionConfig): Triple<ClientSession, FakeTransport, FakeDevice> {
        val t = FakeTransport()
        val d = FakeDevice()
        val s = ClientSession(cfg, t, d, Ui())
        s.start(1080, 2400)
        val create = t.next(Ev.SESSION_CREATE).getJSONObject("data")
        assertEquals("android", create.getString("platform"))
        s.onText(brain(Ev.SESSION_CREATED, JSONObject().put("session", "s_1").put("brain", "freefall/0.2")))
        s.offerFrame(ByteArray(10), 540, 1200, 1080, 2400, s.now(), "com.example.app")
        t.next(Ev.FRAME_META)
        return Triple(s, t, d)
    }

    private fun commands(vararg lines: String, mode: Mode, extra: (Int, JSONObject) -> Unit = { _, _ -> }): String {
        val cmds = JSONArray()
        lines.forEachIndexed { i, l ->
            val c = JSONObject().put("cmd_id", "c$i").put("line", l).put("frame_seq", 1).put("mode", mode.wire)
            extra(i, c)
            cmds.put(c)
        }
        return brain(Ev.COMMANDS, JSONObject().put("cmds", cmds))
    }

    private fun results(t: FakeTransport): JSONArray = t.next(Ev.COMMAND_RESULTS).getJSONObject("data").getJSONArray("results")

    @Test
    fun sessionCreateNamesAndroidAndItsCapabilities() {
        val t = FakeTransport()
        val s = ClientSession(SessionConfig(mode = Mode.DRIVE, driveConsent = true), t, FakeDevice(), Ui())
        s.start(1080, 2400)
        val d = t.next(Ev.SESSION_CREATE).getJSONObject("data")
        assertEquals("drive", d.getString("mode"))
        assertEquals(listOf("dry-run", "drive"), (0 until d.getJSONArray("modes").length()).map { d.getJSONArray("modes").getString(it) })
        assertTrue(d.getBoolean("drive_consent"))
        assertEquals("screen", d.getString("capture"))
        assertEquals(1080, d.getJSONArray("displays").getJSONObject(0).getInt("width_pt"))
        val caps = d.getJSONArray("capabilities").toString()
        assertTrue(caps.contains("draw") && caps.contains("ax.query") && caps.contains("ax.elements"))
    }

    @Test
    fun dryRunPlansAndPostsNothing() {
        val (s, t, d) = setup(SessionConfig())
        s.onText(commands("click 100 200", "scroll 270 600 0 300", "press back", "type \"hi\"", mode = Mode.DRY_RUN))
        val r = results(t)
        assertEquals(4, r.length())
        for (i in 0 until 4) {
            assertTrue(r.getJSONObject(i).toString(), r.getJSONObject(i).getBoolean("ok"))
            assertEquals("dry-run", r.getJSONObject(i).getJSONObject("observed").getString("via"))
        }
        assertEquals("tap 200 400", r.getJSONObject(0).getJSONObject("observed").getJSONArray("planned").getString(0))
        assertTrue(d.performed.isEmpty())
    }

    @Test
    fun driveWithConsentTouches() {
        val (s, t, d) = setup(SessionConfig(mode = Mode.DRIVE, driveConsent = true))
        s.onText(commands("click 100 200", "press home", "open \"Chrome\"", mode = Mode.DRIVE))
        val r = results(t)
        assertTrue(r.toString(), (0 until 3).all { r.getJSONObject(it).getBoolean("ok") })
        assertEquals(listOf(Touch.Tap(Pt(200f, 400f), 1), Touch.Key(KeyAction.System(KeyAction.Global.HOME))), d.performed.toList())
        assertEquals(listOf("Chrome"), d.opened.toList())
    }

    @Test
    fun driveWithoutConsentAndGuideNeverAct() {
        for (cfg in listOf(SessionConfig(mode = Mode.DRIVE, driveConsent = false), SessionConfig(mode = Mode.GUIDE))) {
            val (s, t, d) = setup(cfg)
            s.onText(commands("click 100 200", mode = cfg.mode))
            val r = results(t).getJSONObject(0)
            assertFalse(r.getBoolean("ok"))
            assertTrue(r.getString("error").startsWith("bad_command"))
            assertTrue(d.performed.isEmpty())
        }
    }

    @Test
    fun aLineForAnotherModeIsRefused() {
        val (s, t, d) = setup(SessionConfig())
        s.onText(commands("click 1 2", mode = Mode.DRIVE))
        assertTrue(results(t).getJSONObject(0).getString("error").contains("mode drive in a dry-run session"))
        assertTrue(d.performed.isEmpty())
    }

    @Test
    fun drawingsGoToTheOverlayInEveryMode() {
        val t = FakeTransport()
        val ui = Ui()
        val s = ClientSession(SessionConfig(mode = Mode.GUIDE), t, FakeDevice(), ui)
        s.start(1080, 2400)
        t.next(Ev.SESSION_CREATE)
        s.onText(brain(Ev.SESSION_CREATED, JSONObject().put("session", "s_1").put("brain", "b")))
        s.offerFrame(ByteArray(1), 540, 1200, 1080, 2400, 0.0, "x")
        s.onText(commands("box 10 20 30 40 \"Send\" @send color=red keep", "answer \"## Hi\\n1. Tap\"", mode = Mode.GUIDE))
        val r = results(t)
        assertEquals("overlay", r.getJSONObject(0).getJSONObject("observed").getString("via"))
        val box = ui.draws[0]
        assertEquals("box", box.kind)
        assertEquals(listOf(10L, 20L, 30L, 40L), box.numbers)
        assertEquals("Send", box.text)
        assertEquals("send", box.id)
        assertTrue(box.keep)
        assertEquals("## Hi\n1. Tap", ui.draws[1].text)
    }

    @Test
    fun privateModeSendsOnlyTheTargetsFramesAndElementTables() {
        val t = FakeTransport()
        val d = FakeDevice()
        d.nodes = listOf(
            AxNode("button", title = "Send", owner = "com.chat", rect = intArrayOf(10, 10, 50, 20), handle = 1),
            AxNode("field", title = "Password", owner = "com.chat", secure = true, rect = intArrayOf(10, 40, 50, 20)),
            AxNode("button", title = "Ad", owner = "com.other", rect = intArrayOf(10, 70, 50, 20)),
        )
        val s = ClientSession(
            SessionConfig(mode = Mode.BACKGROUND, privatePackage = "com.chat", privateName = "Chat"), t, d, Ui(),
        )
        s.start(1080, 2400)
        val create = t.next(Ev.SESSION_CREATE).getJSONObject("data")
        assertEquals("Chat", create.getString("target_app"))
        assertEquals("app", create.getString("capture"))
        s.onText(brain(Ev.SESSION_CREATED, JSONObject().put("session", "s_1").put("brain", "b")))
        s.offerFrame(ByteArray(1), 540, 1200, 1080, 2400, 0.0, "com.other") // another app in front: no frame
        s.offerFrame(ByteArray(1), 540, 1200, 1080, 2400, 0.0, "com.chat")
        val meta = t.next(Ev.FRAME_META).getJSONObject("data")
        assertEquals(1, meta.getInt("seq"))
        val table = t.next(Ev.AX_ELEMENTS).getJSONObject("data")
        val els = table.getJSONArray("elements")
        assertEquals(1, els.length()) // no password field, no other app
        assertEquals("Send", els.getJSONObject(0).getString("title"))
        s.onText(
            commands("press #1", "press home", mode = Mode.BACKGROUND) { i, c ->
                if (i == 0) c.put("element", JSONObject().put("table", table.getString("table")).put("n", 1)).put("ax_only", true)
            },
        )
        val r = results(t)
        assertTrue(r.getJSONObject(0).toString(), r.getJSONObject(0).getBoolean("ok"))
        assertEquals(AxAction.Press, d.acted.single().second)
        assertEquals(listOf(true), d.axOnly.toList()) // the brain's fast path: AX only, never a tap
        assertTrue(r.getJSONObject(1).getString("error").startsWith("off_target_app"))
    }

    @Test
    fun phoneModeSendsTheFrontAppsTablesAndActsByIdInThatApp() {
        val t = FakeTransport()
        val d = FakeDevice()
        d.nodes = listOf(
            AxNode("button", title = "Gallery", owner = "com.launcher", rect = intArrayOf(10, 10, 50, 20), handle = 1),
            AxNode("field", title = "PIN", owner = "com.launcher", secure = true, rect = intArrayOf(10, 40, 50, 20)),
        )
        val logs = CopyOnWriteArrayList<String>()
        val ui = object : SessionUi {
            override fun log(line: String) { logs += line }
        }
        val s = ClientSession(SessionConfig(mode = Mode.DRIVE, driveConsent = true), t, d, ui)
        s.start(1080, 2400)
        val create = t.next(Ev.SESSION_CREATE).getJSONObject("data")
        assertEquals("screen", create.getString("capture"))
        assertTrue(!create.has("target_app"))
        s.onText(brain(Ev.SESSION_CREATED, JSONObject().put("session", "s_1").put("brain", "b")))
        s.offerFrame(ByteArray(1), 540, 1200, 1080, 2400, 0.0, "com.launcher")
        t.next(Ev.FRAME_META)
        val table = t.next(Ev.AX_ELEMENTS).getJSONObject("data")
        val els = table.getJSONArray("elements")
        assertEquals(1, els.length()) // never a password field
        assertEquals("Gallery", els.getJSONObject(0).getString("title"))
        s.onText(
            commands("press #1", "click 100 200", mode = Mode.DRIVE) { i, c ->
                if (i == 0) c.put("element", JSONObject().put("table", table.getString("table")).put("n", 1))
            },
        )
        val r = results(t)
        assertTrue(r.getJSONObject(0).toString(), r.getJSONObject(0).getBoolean("ok"))
        assertEquals(AxAction.Press, d.acted.single().second)
        assertEquals(listOf<String?>("com.launcher"), d.actedIn.toList()) // only in the app the table came from
        assertTrue(r.getJSONObject(1).getBoolean("ok"))
        // A pixel tap logs what it lands on.
        assertEquals(1, d.hits.size)
        assertTrue(logs.toString(), logs.any { it.contains("lands on Button \"Gallery\"") })
    }

    @Test
    fun focusReportsNameTheLastCommandAndAreSentAgainAfterIt() {
        val (s, t, d) = setup(SessionConfig(mode = Mode.DRIVE, driveConsent = true))
        d.focused = AxFocus("AXSearchField", "Search")
        s.onText(commands("click 100 200", mode = Mode.DRIVE))
        // The report right after the tap names it...
        var st = t.next(Ev.CLIENT_STATE).getJSONObject("data")
        assertEquals("c0", st.getJSONObject("ax_focus").getString("after_cmd"))
        results(t)
        // ...and one more goes out a moment later (the brain trusts only a
        // report that arrived over 1.2 s after the line), even when unchanged.
        s.tick()
        Thread.sleep(200)
        assertTrue(t.texts.none { it.getString("type") == Ev.CLIENT_STATE })
        Thread.sleep(1400)
        s.tick()
        st = t.next(Ev.CLIENT_STATE).getJSONObject("data")
        assertEquals("AXSearchField", st.getJSONObject("ax_focus").getString("role"))
        assertEquals("c0", st.getJSONObject("ax_focus").getString("after_cmd"))
        // Once only: nothing changed since.
        s.tick()
        Thread.sleep(200)
        assertTrue(t.texts.none { it.getString("type") == Ev.CLIENT_STATE })
    }

    @Test
    fun everyLineReportsWhatItDid() {
        val t = FakeTransport()
        val ran = CopyOnWriteArrayList<String>()
        val ui = object : SessionUi {
            override fun ran(line: String, ok: Boolean, via: String?, error: String?) { ran += "$line|$ok|$via|$error" }
        }
        val s = ClientSession(SessionConfig(mode = Mode.DRIVE, driveConsent = true), t, FakeDevice(), ui)
        s.start(1080, 2400)
        t.next(Ev.SESSION_CREATE)
        s.onText(brain(Ev.SESSION_CREATED, JSONObject().put("session", "s_1").put("brain", "b")))
        s.offerFrame(ByteArray(1), 540, 1200, 1080, 2400, 0.0, "x")
        s.onText(commands("press home", "press f13", mode = Mode.DRIVE))
        results(t)
        assertEquals("press home|true|gesture|null", ran[0])
        assertTrue(ran[1], ran[1].startsWith("press f13|false|null|bad_command"))
    }

    @Test
    fun escapeTwiceStopsAndNacksWhatIsQueued() {
        val (s, t, d) = setup(SessionConfig(mode = Mode.DRIVE, driveConsent = true))
        s.onText(commands("wait 2000", "click 1 1", mode = Mode.DRIVE))
        Thread.sleep(100)
        s.escape(immediate = true)
        val nack = t.next(Ev.INPUT_NACK).getJSONObject("data")
        assertEquals("escape", nack.getString("scope"))
        assertEquals(2, nack.getJSONArray("cmd_ids").length())
        assertTrue(s.stopped)
        assertTrue(d.cancels > 0)
        assertTrue(d.performed.isEmpty())
        // The next request starts again.
        s.sendText("open chrome")
        t.next(Ev.INPUT_TEXT_APPEND)
        assertFalse(s.stopped)
    }

    @Test
    fun aWaitHoldsTheQueueWithoutBlockingIt() {
        val (s, t, d) = setup(SessionConfig(mode = Mode.DRIVE, driveConsent = true))
        val t0 = System.nanoTime()
        s.onText(commands("wait 300", "click 1 1", mode = Mode.DRIVE))
        val r = results(t)
        assertTrue((System.nanoTime() - t0) / 1e6 >= 290)
        assertEquals(2, r.length())
        assertEquals(1, d.performed.size)
    }

    @Test
    fun confirmationsAreAnsweredByTheUser() {
        val t = FakeTransport()
        val ui = Ui()
        ui.confirmAnswer = true
        val s = ClientSession(SessionConfig(), t, FakeDevice(), ui)
        s.start(1, 1)
        t.next(Ev.SESSION_CREATE)
        s.onText(brain(Ev.SESSION_CREATED, JSONObject().put("session", "s").put("brain", "b")))
        s.onText(brain(Ev.CONFIRM_REQUEST, JSONObject().put("confirm_id", "k1").put("summary", "press return (send)").put("countdown_s", 60)))
        val reply = t.next(Ev.CONFIRM_REPLY).getJSONObject("data")
        assertEquals("k1", reply.getString("confirm_id"))
        assertTrue(reply.getBoolean("approved"))
    }

    @Test
    fun ownerProofIsRequiredBeforeAnythingIsRead() {
        val token = "a".repeat(64)
        val t = FakeTransport()
        val ui = Ui()
        val s = ClientSession(SessionConfig(ownerToken = token), t, FakeDevice(), ui)
        s.start(1, 1)
        val d = t.next(Ev.SESSION_CREATE).getJSONObject("data")
        val nonce = d.getString("owner_nonce")
        assertEquals(Owner.proof(token, Owner.APP, nonce), d.getString("owner_proof"))
        // A say before session.created is dropped; a wrong proof closes.
        s.onText(brain(Ev.SAY, JSONObject().put("text", "ignored")))
        s.onText(brain(Ev.SESSION_CREATED, JSONObject().put("session", "s").put("brain", "b").put("owner_proof", "0".repeat(64))))
        Thread.sleep(200)
        assertEquals(null, s.created)
        assertTrue(ui.said.isEmpty())
        // The right proof opens it.
        val t2 = FakeTransport()
        val s2 = ClientSession(SessionConfig(ownerToken = token), t2, FakeDevice(), ui)
        s2.start(1, 1)
        val n2 = t2.next(Ev.SESSION_CREATE).getJSONObject("data").getString("owner_nonce")
        s2.onText(brain(Ev.SESSION_CREATED, JSONObject().put("session", "s").put("brain", "b").put("owner_proof", Owner.proof(token, Owner.BRAIN, n2))))
        t2.next(Ev.CLIENT_STATE)
        assertNotNull(s2.created)
    }

    @Test
    fun ownerProofMatchesTheBrainsHmac() {
        // hmac.new(b"k"*32, b"freefall owner app\n" + b"n"*32, sha256).hexdigest()
        assertEquals(
            "3890ee4c32465ed50628986a4f559e53dcce93894c371aa25e5736ab29614326",
            Owner.proof("k".repeat(32), Owner.APP, "n".repeat(32)),
        )
    }

    @Test
    fun mediaHeaderIsThirteenBytesBigEndian() {
        val b = Media.encode(Media.SCREEN_FRAME, 1.5, 7, byteArrayOf(9))
        assertEquals(14, b.size)
        val p = Media.decode(b)!!
        assertEquals(1, p.kind)
        assertEquals(1.5, p.ts, 0.0)
        assertEquals(7L, p.seq)
        assertEquals(9.toByte(), p.payload[0])
    }

    @Test
    fun framesDoNotPileUpBehindASlowCommandAndItsOldFrameStillMaps() {
        // 0.3.8 on a phone: `open` took a second, the frames of that second pushed out the
        // size of the one the next tap was planned on, and the task died (no_frame_mapping).
        val t = FakeTransport()
        val gate = java.util.concurrent.CountDownLatch(1)
        val d = object : Device by FakeDevice() {
            override fun open(target: String, pkg: String?): String { gate.await(3, TimeUnit.SECONDS); return "launcher" }
        }
        val s = ClientSession(SessionConfig(mode = Mode.DRIVE, driveConsent = true), t, d, Ui())
        s.start(1080, 2400)
        s.onText(brain(Ev.SESSION_CREATED, JSONObject().put("session", "s_1").put("brain", "b")))
        s.offerFrame(ByteArray(1), 540, 1200, 1080, 2400, 0.0, null)
        t.next(Ev.FRAME_META)
        s.onText(commands("open \"Chrome\"", "click 100 200", mode = Mode.DRIVE))
        Thread.sleep(50)
        repeat(700) { s.offerFrame(ByteArray(it % 100 + 2), 540, 1200, 1080, 2400, 0.0, null) }
        gate.countDown()
        val r = results(t)
        assertTrue(r.toString(), r.getJSONObject(0).getBoolean("ok") && r.getJSONObject(1).getBoolean("ok"))
        assertEquals(2, t.next(Ev.FRAME_META).getJSONObject("data").getInt("seq"))
        Thread.sleep(50)
        assertEquals(2, t.binaries.size) // the first, and only the newest of the 700
        // An answer for a frame no longer kept: the screen's size never changed, so the tap still maps.
        s.onText(commands("click 100 200", mode = Mode.DRIVE) { _, c -> c.put("frame_seq", 999) })
        assertTrue(results(t).getJSONObject(0).getBoolean("ok"))
        // After a fold or a turn it is ambiguous: refused.
        s.offerFrame(ByteArray(1), 540, 600, 1080, 1200, 0.0, null)
        t.next(Ev.FRAME_META)
        s.onText(commands("click 100 200", mode = Mode.DRIVE) { _, c -> c.put("frame_seq", 999) })
        assertEquals("no_frame_mapping", results(t).getJSONObject(0).getString("error"))
    }

    @Test
    fun anElementThatMovedIsPressedWhereItIsNowUnlessItIsAmbiguous() {
        fun node(title: String?, y: Int) = AxNode("button", title = title, owner = "a", rect = intArrayOf(10, y, 50, 20), handle = y)
        fun press(before: List<AxNode>, after: List<AxNode>): Pair<JSONObject, FakeDevice> {
            val t = FakeTransport(); val d = FakeDevice()
            d.nodes = before
            val s = ClientSession(SessionConfig(mode = Mode.DRIVE, driveConsent = true), t, d, Ui())
            s.start(1080, 2400)
            s.onText(brain(Ev.SESSION_CREATED, JSONObject().put("session", "s_1").put("brain", "b")))
            s.offerFrame(ByteArray(1), 540, 1200, 1080, 2400, 0.0, "a")
            val table = t.next(Ev.AX_ELEMENTS).getJSONObject("data").getString("table")
            d.nodes = after
            s.onText(commands("press #1", mode = Mode.DRIVE) { _, c -> c.put("element", JSONObject().put("table", table).put("n", 1)) })
            return results(t).getJSONObject(0) to d
        }
        val (moved, d) = press(listOf(node("Send", 100)), listOf(node("Send", 300)))
        assertTrue(moved.toString(), moved.getBoolean("ok"))
        assertEquals(300, d.acted.single().first.handle)
        assertEquals("stale_target", press(listOf(node("Add", 100)), listOf(node("Add", 300), node("Add", 500))).first.getString("error"))
        assertEquals("stale_target", press(listOf(node(null, 100)), listOf(node(null, 300))).first.getString("error"))
        assertEquals("stale_target", press(listOf(node("Send", 100)), listOf(node("Delete", 100))).first.getString("error"))
    }
}
