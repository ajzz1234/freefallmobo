package dev.freefall.android.ui

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.android.resources.NightMode
import dev.freefall.android.agent.BubbleView
import org.junit.Rule
import org.junit.Test

/**
 * The floating pill (BubbleView) over a busy, colourful app screen, light and
 * dark, in its states: idle, working with a reply, listening, stopped.
 */
class PillScreenshotTest {
    @get:Rule
    val paparazzi = Paparazzi(deviceConfig = DeviceConfig.PIXEL_6, maxPercentDifference = 1.0)

    private val none = object : BubbleView.Actions {
        override fun talkDown() {}
        override fun talkUp() {}
        override fun stopPressed() {}
        override fun resumePressed() {}
    }

    /** A stand-in app screen: a photo-like gradient, a card, lines of text. */
    private fun scene(vararg pills: View): View {
        val ctx = paparazzi.context
        val d = ctx.resources.displayMetrics.density
        val root = FrameLayout(ctx)
        root.background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xFF1E88E5.toInt(), 0xFFFFB74D.toInt(), 0xFF43A047.toInt(), 0xFFE91E63.toInt()),
        )
        val text = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding((20 * d).toInt(), (40 * d).toInt(), 0, 0) }
        repeat(14) { i ->
            text.addView(TextView(ctx).apply {
                setText(if (i % 3 == 0) "Weather today · 21° and sunny" else "Search results and news headlines appear here")
                setTextColor(if (i % 2 == 0) Color.BLACK else Color.WHITE); textSize = 18f
            })
        }
        root.addView(text)
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding((12 * d).toInt(), (60 * d).toInt(), 0, 0) }
        pills.forEach { p ->
            col.addView(p, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = (22 * d).toInt(); gravity = Gravity.START })
        }
        root.addView(col)
        return root
    }

    private fun pills(): Array<View> {
        val ctx = paparazzi.context
        val idle = BubbleView(ctx, none).apply { setStatus("Ready") }
        val working = BubbleView(ctx, none).apply {
            setState(BubbleView.State.WORKING)
            setStatus("Working · Opening Chrome")
            setReply("I searched for pizza places nearby. Luigi's is 400 m away and open until 11 pm; it has 4.6 stars.")
        }
        val listening = BubbleView(ctx, none).apply { setTalking(true); setStatus("“show my recent apps”") }
        val stopped = BubbleView(ctx, none).apply {
            setState(BubbleView.State.STOPPED)
            setStatus("Stopped · ▶ resumes")
        }
        return arrayOf(idle, working, listening, stopped)
    }

    @Test
    fun pillLight() {
        paparazzi.snapshot(scene(*pills()))
    }

    @Test
    fun pillDark() {
        paparazzi.unsafeUpdateConfig(deviceConfig = DeviceConfig.PIXEL_6.copy(nightMode = NightMode.NIGHT))
        paparazzi.snapshot(scene(*pills()))
    }
}
