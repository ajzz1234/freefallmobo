package dev.freefall.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The same cases as clients/core/src/lines.rs, so every client reads a line alike. */
class LinesTest {
    @Test
    fun parsesTheDemoScriptAndElements() {
        assertEquals(Line.Move(640, 360), Lines.parse("move 640 360"))
        assertEquals(Line.Click(640, 360, Button.RIGHT, 2), Lines.parse("click 640 360 right x2"))
        assertEquals(Line.Type("hello \"you\"\n"), Lines.parse("type \"hello \\\"you\\\"\\n\""))
        assertEquals(Line.Press(listOf("cmd", "space")), Lines.parse("press cmd+Space"))
        assertEquals(Line.PressElement(3), Lines.parse("press #3"))
        assertEquals(Line.PressElement(3), Lines.parse("click #3"))
        assertEquals(Line.TypeElement(2, "Jev"), Lines.parse("type #2 \"Jev\""))
        assertEquals(Line.FocusElement(9), Lines.parse("focus #9"))
        assertEquals(Line.NoInput("say"), Lines.parse("say \"This is a dry run.\""))
        assertEquals(1L to 2L, Lines.parse("drag 1 2 3 4").point)
        assertEquals(Line.Hold("control"), Lines.parse("hold Control"))
        assertEquals(Line.Hold("mouse_left"), Lines.parse("hold mouse"))
        assertEquals(Line.Hold("mouse_right"), Lines.parse("hold mouse right"))
        assertEquals(Line.Release("mouse_left"), Lines.parse("release mouse"))
        assertEquals(Line.Release("all"), Lines.parse("release all"))
    }

    @Test
    fun readsLinesAsModelsWriteThem() {
        assertEquals(Line.Click(10, 20, Button.LEFT, 1), Lines.parse("CLICK 10, 20"))
        assertEquals(Line.Click(11, 20, Button.LEFT, 1), Lines.parse("click 10.6 20.5")) // half to even
        assertEquals(Line.Click(3, 4, Button.RIGHT, 1), Lines.parse("right_click 3 4"))
        assertEquals(Line.Double(3, 4), Lines.parse("double_click 3 4"))
        assertEquals(Line.Move(3, 4), Lines.parse("hover 3 4"))
        assertEquals(Line.Wait(250), Lines.parse("sleep 250 ms"))
        assertEquals(Line.Press(listOf("ctrl", "t")), Lines.parse("hotkey ctrl + t"))
        assertEquals(Line.Press(listOf("cmd", "+")), Lines.parse("press cmd++"))
        assertEquals(Line.Press(listOf("cmd", ",")), Lines.parse("press cmd+,"))
        for ((line, text) in listOf(
            "type hello" to "hello",
            "write 'hi'" to "hi",
            "type: \"a\"" to "a",
            "type \"it\\'s\"" to "it's",
            "type \"C:\\dir\"" to "C:\\dir",
            "type \"a\" b" to "\"a\" b",
        )) {
            assertEquals(line, Line.Type(text), Lines.parse(line))
        }
    }

    @Test
    fun parsesOpenAndDrawLines() {
        val open = Lines.parse("open \"Chrome\"")
        assertEquals(Line.Open("Chrome"), open)
        assertTrue("open acts, so the mode gate applies", open.postsInput)
        assertEquals(Line.Open("https://example.com/a?b=1"), Lines.parse("open \"https://example.com/a?b=1\""))
        assertEquals(Line.DrawLine("box"), Lines.parse("box 1 2 3 4 \"Send\" @s keep"))
        assertEquals(Line.DrawLine("clear"), Lines.parse("clear"))
        assertFalse(Lines.parse("answer \"hi\"").postsInput)
        assertEquals(Line.Copy(1, 2, 30, 40), Lines.parse("copy 1 2 30 40"))
    }

    @Test
    fun rejectsMalformedLines() {
        for (bad in listOf(
            "", "click", "click 1", "click 1 2 sideways", "click 1 2 x9", "click 1e3 2", "click1 2",
            "type \"cut off", "type \"\"", "press", "press a++b", "press +", "focus 3", "press #0", "press #3 x2",
            "right_click #3", "type #2 hello", "hold mouse sideways", "wait 99999", "scroll 0 0 0 2147483648",
            "open \"\"", "open \"a\nb\"", "rm -rf /",
        )) {
            try {
                Lines.parse(bad)
                fail("accepted: $bad")
            } catch (e: LineError) {
            }
        }
        try {
            Lines.parse("type \"${"a".repeat(Lines.MAX_TYPE_CHARS + 1)}\"")
            fail("accepted a long type")
        } catch (e: LineError) {
        }
    }
}
