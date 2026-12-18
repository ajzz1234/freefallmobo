package dev.freefall.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

class VadTest {
    /** 100 ms of PCM16 at 24 kHz: a tone of `amp`, or quiet noise. */
    private fun chunk(amp: Int, seed: Int = 0): ByteArray {
        val n = 2400
        val out = ByteArray(n * 2)
        for (i in 0 until n) {
            val v = if (amp > 0) (amp * sin(i * 2 * Math.PI * 220 / 24_000)).toInt() else ((i * 7919 + seed * 31) % 200) - 100
            out[2 * i] = (v and 0xFF).toByte()
            out[2 * i + 1] = (v shr 8).toByte()
        }
        return out
    }

    @Test
    fun silenceSendsNothingSpeechBeginsWithItsLeadInAndEndsAfterAPause() {
        val vad = Vad()
        repeat(10) { assertTrue(vad.feed(chunk(0, it)) is Vad.Out.Quiet) }
        // A knock (one loud chunk) is not speech.
        assertTrue(vad.feed(chunk(4000)) is Vad.Out.Quiet)
        assertTrue(vad.feed(chunk(0, 99)) is Vad.Out.Quiet)
        // Speech: it begins on the second loud chunk, with the lead-in before it.
        assertTrue(vad.feed(chunk(4000)) is Vad.Out.Quiet)
        val begin = vad.feed(chunk(4000))
        assertTrue(begin is Vad.Out.Begin)
        assertTrue("lead-in of about 300 ms", (begin as Vad.Out.Begin).audio.size in 3..5)
        repeat(5) { assertTrue(vad.feed(chunk(3000)) is Vad.Out.Speech) }
        // A short breath does not end it; 900 ms of quiet does.
        repeat(4) { assertTrue(vad.feed(chunk(0, it)) is Vad.Out.Speech) }
        assertTrue(vad.feed(chunk(3000)) is Vad.Out.Speech)
        var ended = -1
        for (i in 1..12) {
            if (vad.feed(chunk(0, i)) is Vad.Out.End) { ended = i; break }
        }
        assertEquals(9, ended)
        // And it listens for the next one.
        repeat(3) { assertTrue(vad.feed(chunk(0, it)) is Vad.Out.Quiet) }
    }

    @Test
    fun aLongUtteranceEndsAtTheLimit() {
        val vad = Vad(maxMs = 2_000)
        vad.feed(chunk(4000))
        assertTrue(vad.feed(chunk(4000)) is Vad.Out.Begin)
        var outs = 0
        while (vad.feed(chunk(4000)) !is Vad.Out.End) { outs++; assertTrue(outs < 30) }
        assertEquals(19, outs)
    }

    @Test
    fun speechAlreadyUnderwayWhenTheMicOpensIsHeard() {
        val vad = Vad()
        assertTrue(vad.feed(chunk(4000)) is Vad.Out.Quiet)
        assertTrue(vad.feed(chunk(4000)) is Vad.Out.Begin)
    }

    @Test
    fun aSteadyNoisyRoomIsLearnedAfterOneCappedUtterance() {
        val vad = Vad(maxMs = 2_000)
        // A fan: steady and loud from the start. It reads as speech once, up to the limit...
        var begins = 0
        var ends = 0
        repeat(100) {
            when (vad.feed(chunk(900))) {
                is Vad.Out.Begin -> begins++
                is Vad.Out.End -> ends++
                else -> {}
            }
        }
        assertEquals(1, begins)
        assertEquals(1, ends)
        // ...and someone speaking over it is still heard.
        vad.feed(chunk(5000))
        assertTrue(vad.feed(chunk(5000)) is Vad.Out.Begin)
    }
}
