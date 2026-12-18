package dev.freefall.android.core

import kotlin.math.max
import kotlin.math.sqrt

/**
 * Finds utterances in a continuous microphone stream (PCM16 mono), for
 * hands-free listening on the brain's speech-to-text: nothing is sent until
 * someone speaks (with a short lead-in so the first word is whole), and an
 * utterance ends after a pause. The noise floor follows the room while it is
 * quiet, so a fan or traffic does not count as speech.
 */
class Vad(
    private val rate: Int = 24_000,
    private val silenceMs: Long = 900,
    private val maxMs: Long = 30_000,
    private val leadInMs: Long = 300,
) {
    sealed class Out {
        /** Nothing to send. */
        object Quiet : Out()
        /** Speech began: send the lead-in and this chunk. */
        class Begin(val audio: List<ByteArray>) : Out()
        /** Still speaking: send this chunk. */
        class Speech(val audio: ByteArray) : Out()
        /** The pause after speech (or the time limit): send this chunk, then end the utterance. */
        class End(val audio: ByteArray) : Out()
    }

    /** The room's level while nobody speaks. Starts low: the mic may open mid-sentence. */
    private var floor = QUIET_ROOM
    private var speaking = false
    private var levelSum = 0.0
    private var levelCount = 0
    private var loudMs = 0L
    private var quietMs = 0L
    private var spokenMs = 0L
    private val lead = ArrayDeque<ByteArray>()

    /** Forget the current utterance (Freefall's own voice is playing, or the mic paused). */
    fun reset() {
        speaking = false
        loudMs = 0; quietMs = 0; spokenMs = 0
        lead.clear()
    }

    fun feed(pcm: ByteArray): Out {
        val ms = pcm.size / 2 * 1000L / rate
        val level = rms(pcm)
        val loud = level > max(MIN_LEVEL, floor * LOUDER_THAN_FLOOR)
        if (!speaking) {
            if (!loud) floor = floor * 0.95 + level * 0.05
            lead.addLast(pcm)
            var kept = lead.sumOf { it.size / 2 * 1000L / rate }
            while (kept > leadInMs + ms && lead.size > 1) kept -= lead.removeFirst().size / 2 * 1000L / rate
            loudMs = if (loud) loudMs + ms else 0
            if (loudMs < START_MS) return Out.Quiet
            speaking = true
            quietMs = 0
            spokenMs = 0
            levelSum = 0.0
            levelCount = 0
            val audio = lead.toList()
            lead.clear()
            return Out.Begin(audio)
        }
        spokenMs += ms
        levelSum += level
        levelCount++
        quietMs = if (loud) 0 else quietMs + ms
        if (quietMs >= silenceMs || spokenMs >= maxMs) {
            // Loud without a pause for the whole limit: a steady noise (a fan,
            // traffic), not a person. It becomes the floor, so it is not heard again.
            if (quietMs < silenceMs && levelCount > 0) floor = max(floor, levelSum / levelCount)
            reset()
            return Out.End(pcm)
        }
        return Out.Speech(pcm)
    }

    companion object {
        /** Quieter than this is never speech (PCM16 RMS; a quiet room is ~50-200). */
        const val MIN_LEVEL = 500.0
        const val LOUDER_THAN_FLOOR = 3.0
        /** Loud this long before it counts: a click or a knock is shorter. */
        const val START_MS = 150L
        const val QUIET_ROOM = 150.0

        fun rms(pcm: ByteArray): Double {
            val n = pcm.size / 2
            if (n == 0) return 0.0
            var sum = 0.0
            for (i in 0 until n) {
                val v = ((pcm[2 * i + 1].toInt() shl 8) or (pcm[2 * i].toInt() and 0xFF)).toShort().toDouble()
                sum += v * v
            }
            return sqrt(sum / n)
        }
    }
}
