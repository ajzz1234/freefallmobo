package dev.freefall.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TouchTest {
    // A 1080x2400 phone sent as 540x1200 frames.
    private val m = Mapping(540, 1200, 1080, 2400)

    @Test
    fun clicksTapAndRightClickLongPresses() {
        assertEquals(listOf(Touch.Tap(Pt(200f, 400f), 1)), TouchPlanner.plan(Lines.parse("click 100 200"), m, null))
        assertEquals(listOf(Touch.Tap(Pt(200f, 400f), 2)), TouchPlanner.plan(Lines.parse("double 100 200"), m, null))
        val long = TouchPlanner.plan(Lines.parse("click 100 200 right"), m, null).single() as Touch.LongPress
        assertEquals(Pt(200f, 400f), long.at)
        assertTrue(long.ms >= 500)
    }

    @Test
    fun pointsOutsideTheScreenshotAreRefused() {
        for (line in listOf("click 540 10", "click 10 1200", "click -1 5", "scroll 600 10 0 100")) {
            try {
                TouchPlanner.plan(Lines.parse(line), m, null)
                fail(line)
            } catch (e: LineError) {
                assertTrue(e.message!!.startsWith("bad_command"))
            }
        }
    }

    @Test
    fun scrollDownMovesTheFingerUpByTheDistance() {
        val s = TouchPlanner.plan(Lines.parse("scroll 270 600 0 300"), m, null).single() as Touch.Swipe
        val (a, b) = s.path
        assertEquals(a.x, b.x, 0.01f)
        assertEquals(-600f, b.y - a.y, 0.5f) // 300 frame px = 600 screen px, finger up
        assertTrue("a pause at the end stops the fling", s.holdMs > 0)
    }

    @Test
    fun scrollUpMovesTheFingerDown() {
        val s = TouchPlanner.plan(Lines.parse("scroll 270 600 0 -200"), m, null).single() as Touch.Swipe
        assertEquals(400f, s.path[1].y - s.path[0].y, 0.5f)
    }

    @Test
    fun aLongScrollIsSplitAndStaysOffTheEdges() {
        val swipes = TouchPlanner.plan(Lines.parse("scroll 270 1190 0 3000"), m, null).filterIsInstance<Touch.Swipe>()
        assertTrue(swipes.size > 1)
        var total = 0f
        for (s in swipes) {
            for (p in s.path) {
                assertTrue("y ${p.y} off the bottom edge", p.y <= 2400 * (1 - TouchPlanner.EDGE_FRACTION))
                assertTrue("y ${p.y} off the top edge", p.y >= 2400 * TouchPlanner.EDGE_FRACTION)
            }
            total += s.path[0].y - s.path[1].y
        }
        assertEquals(6000f, total, 1f)
    }

    @Test
    fun horizontalScroll() {
        val s = TouchPlanner.plan(Lines.parse("scroll 270 600 100 0"), m, null).single() as Touch.Swipe
        assertEquals(-200f, s.path[1].x - s.path[0].x, 0.5f)
    }

    @Test
    fun sidewaysSwipesFlickOnceAndStayOffTheEdges() {
        // "swipe left" (the brain's instant plan): the finger moves left 0.6 of the width in one flick.
        val left = TouchPlanner.plan(Lines.parse("scroll 270 600 324 0"), m, null).single() as Touch.Swipe
        assertEquals(-648f, left.path[1].x - left.path[0].x, 0.5f)
        assertEquals(left.path[0].y, left.path[1].y, 0.01f)
        assertEquals("lifts while moving, so a pager turns its page", 0L, left.holdMs)
        assertTrue("fast enough to fling: ${left.ms} ms", left.ms <= 400)
        // "swipe right": the finger moves right.
        val right = TouchPlanner.plan(Lines.parse("scroll 270 600 -324 0"), m, null).single() as Touch.Swipe
        assertEquals(648f, right.path[1].x - right.path[0].x, 0.5f)
        for (p in left.path + right.path) {
            assertTrue("x ${p.x} off the edges", p.x >= 1080 * TouchPlanner.EDGE_FRACTION - 0.5f && p.x <= 1080 * (1 - TouchPlanner.EDGE_FRACTION) + 0.5f)
        }
    }

    @Test
    fun moveIsAPointerUpdateUnlessAFingerIsDown() {
        assertTrue(TouchPlanner.plan(Lines.parse("move 10 10"), m, null).isEmpty())
        assertEquals(listOf(Touch.MoveHeld(Pt(20f, 20f))), TouchPlanner.plan(Lines.parse("move 10 10"), m, Pt(0f, 0f)))
    }

    @Test
    fun keysMapToAndroidActions() {
        fun key(line: String) = (TouchPlanner.plan(Lines.parse(line), m, null).single() as Touch.Key).action
        assertEquals(KeyAction.System(KeyAction.Global.BACK), key("press back"))
        assertEquals(KeyAction.System(KeyAction.Global.BACK), key("press Esc"))
        assertEquals(KeyAction.System(KeyAction.Global.HOME), key("press home"))
        assertEquals(KeyAction.System(KeyAction.Global.RECENTS), key("press overview"))
        assertEquals(KeyAction.System(KeyAction.Global.NOTIFICATIONS), key("press notifications"))
        assertEquals(KeyAction.Text(KeyAction.Edit.ENTER), key("press Enter"))
        assertEquals(KeyAction.Text(KeyAction.Edit.BACKSPACE), key("press backspace"))
        assertEquals(KeyAction.Text(KeyAction.Edit.FORWARD_DELETE), key("press del"))
        assertEquals(KeyAction.Text(KeyAction.Edit.SELECT_ALL), key("press ctrl+a"))
        assertEquals(KeyAction.Text(KeyAction.Edit.SELECT_ALL), key("press cmd+a"))
        assertEquals(KeyAction.Text(KeyAction.Edit.PASTE), key("hotkey ctrl + v"))
        assertEquals(KeyAction.Focus(false), key("press shift+tab"))
        assertEquals(KeyAction.Cursor(KeyAction.Dir.LEFT), key("press left"))
        assertTrue(KeyAction.System(KeyAction.Global.HOME).leavesApp)
        assertTrue(!KeyAction.System(KeyAction.Global.BACK).leavesApp)
        for (line in listOf("press cmd+t", "press f5", "press ctrl+shift+t", "press a")) {
            try {
                key(line)
                fail(line)
            } catch (e: LineError) {
                assertTrue(e.message!!.contains("not a key on this Android phone"))
            }
        }
    }
}
