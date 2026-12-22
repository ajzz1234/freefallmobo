package dev.freefall.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.nio.IntBuffer

class ScreenHashTest {
    private val pill = intArrayOf(2, 2, 6, 5)

    private fun screen(change: Pair<Int, Int>? = null): IntBuffer {
        val a = IntArray(12 * 10) { it % 12 } // 10 visible columns, 2 of padding
        change?.let { (x, y) -> a[y * 12 + x] = 999 }
        return IntBuffer.wrap(a)
    }

    private fun hash(b: IntBuffer, skip: IntArray? = pill) = ScreenHash.of(b, 10, 10, 12, skip)

    @Test fun thePillAndThePaddingAreNotTheScreen() {
        assertEquals(hash(screen()), hash(screen(3 to 4)))
        assertEquals(hash(screen()), hash(screen(11 to 4)))
        assertNotEquals(hash(screen(), null), hash(screen(3 to 4), null))
    }

    @Test fun anythingElseIs() {
        for (at in listOf(0 to 0, 9 to 8, 1 to 4, 6 to 4, 3 to 6)) assertNotEquals("$at", hash(screen()), hash(screen(at)))
    }

    @Test fun aPillPartlyOffTheScreen() {
        hash(screen(), intArrayOf(-5, -5, 30, 30)); hash(screen(), intArrayOf(8, 8, 99, 99))
    }
}
