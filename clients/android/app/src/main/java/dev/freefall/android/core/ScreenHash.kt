package dev.freefall.android.core

import java.nio.IntBuffer

/**
 * A quick fingerprint of a screen frame, leaving out one rectangle: Freefall's
 * own pill, whose dot pulses while it works. Counted in, it made every frame
 * look like a change of the screen, so nothing could tell when it was still.
 */
object ScreenHash {
    /**
     * `pixels`: rows of `stride` ints, `width` of them visible. Every second
     * row counts. `skip`: left, top, right, bottom in pixels, or null.
     */
    fun of(pixels: IntBuffer, width: Int, height: Int, stride: Int, skip: IntArray?): Long {
        val row = IntArray(width)
        var h = 1125899906842597L
        var y = 0
        while (y < height) {
            pixels.position(y * stride)
            pixels.get(row, 0, width)
            val inside = skip != null && y >= skip[1] && y < skip[3]
            val a = if (inside) skip!![0].coerceIn(0, width) else width
            val b = if (inside) skip!![2].coerceIn(a, width) else width
            for (x in 0 until a) h = h * 31 + row[x]
            for (x in b until width) h = h * 31 + row[x]
            y += 2
        }
        return h
    }
}
