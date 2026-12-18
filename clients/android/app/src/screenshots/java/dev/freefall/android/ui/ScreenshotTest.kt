package dev.freefall.android.ui

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.android.resources.NightMode
import dev.freefall.android.FreefallApp
import dev.freefall.android.agent.ChatLine
import dev.freefall.android.agent.Controller
import dev.freefall.android.core.Mode
import org.json.JSONObject
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Renders the screens on the JVM with Android's layoutlib (no device), so the
 * design can be looked at: ./gradlew -Pfreefall.screenshots=true recordPaparazziDebug
 * Layoutlib draws no RenderEffect, so glass shows as its tinted surface here
 * (as on Android 11); blur and lens show on a phone.
 */
class ScreenshotTest {
    @get:Rule
    val paparazzi = Paparazzi(deviceConfig = DeviceConfig.PIXEL_6, maxPercentDifference = 1.0)

    private val host = object : UiHost {
        override fun accessibilityOn() = true
        override fun micOn() = false
        override fun notifyOn() = true
        override fun openAccessibility() {}
        override fun askMicrophone() {}
        override fun askNotifications() {}
        override fun startAgent(): String? = null
        override fun quitAgent() {}
        override fun restart() {}
        override fun ui(block: () -> Unit) = block()
        override fun copy(label: String, text: String) {}
    }

    @Before
    fun app() {
        val app = FreefallApp()
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
            .apply { isAccessible = true }.invoke(app, MemoryContext(paparazzi.context))
        app.onCreate()
        app.settings.provider = "OpenRouter"
        app.settings.mode = Mode.DRIVE
        app.settings.driveConsent = true
    }

    private fun conversation() {
        val c = FreefallApp.get().controller
        c.phase = Controller.Phase.READY
        c.label = "Thinking"
        c.agentOn = true
        c.running = true
        c.sessionMode = Mode.DRIVE
        c.chat.clear()
        c.chat += ChatLine("You", "Turn on dark mode and set the screen timeout to 2 minutes")
        c.chat += ChatLine("Freefall", "Opening Settings › Display.")
        c.chat += ChatLine("Freefall", "Dark theme is on. Now the screen timeout…")
        c.tasks["1"] = JSONObject().put("task_id", 1).put("state", "active").put("title", "Dark mode and 2 minute timeout")
    }

    @Composable
    private fun Page(tab: Int, content: @Composable () -> Unit) {
        FreefallTheme {
            GlassPage(chrome = { BottomChrome(tab, {}, "", {}, Modifier.align(Alignment.BottomCenter)) }) {
                Box { content() }
            }
        }
    }

    @Test
    fun home() {
        conversation()
        paparazzi.snapshot { Page(0) { Home(host, 0, Modifier) } }
    }

    @Test
    fun homeDark() {
        conversation()
        paparazzi.unsafeUpdateConfig(deviceConfig = DeviceConfig.PIXEL_6.copy(nightMode = NightMode.NIGHT))
        paparazzi.snapshot { Page(0) { Home(host, 0, Modifier) } }
    }

    @Test
    fun homeIdle() {
        val c = FreefallApp.get().controller
        c.running = false
        c.chat.clear()
        c.tasks.clear()
        paparazzi.snapshot { Page(0) { Home(host, 0, Modifier) } }
    }

    @Test
    fun settings() {
        paparazzi.snapshot { Page(1) { SettingsScreen(host, Modifier) } }
    }

    @Test
    fun history() {
        FreefallApp.get().settings.history = """["Find a pizza place nearby","Reply to Sam that I'm 10 minutes late","Turn on dark mode"]"""
        paparazzi.snapshot { Page(2) { HistoryScreen(host, Modifier) {} } }
    }

    @Test
    fun onboarding() {
        paparazzi.snapshot { FreefallTheme { Onboarding(host, 0) {} } }
    }
}
