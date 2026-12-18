package dev.freefall.android.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings as SysSettings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.ui.Alignment
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.freefall.android.FreefallApp
import dev.freefall.android.agent.AgentService
import dev.freefall.android.agent.CaptureConsentActivity
import dev.freefall.android.agent.FreefallService

class MainActivity : ComponentActivity(), UiHost {
    private val app get() = FreefallApp.get()
    /** Bumped on resume so permission rows refresh after a trip to Settings. */
    private var resumes by mutableIntStateOf(0)

    private val askMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> resumes++; if (ok) FreefallService.refreshMic(this) }
    private val askNotify = registerForActivityResult(ActivityResultContracts.RequestPermission()) { resumes++ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        lifecycle.addObserver(LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME) {
                resumes++
                if (micOn()) FreefallService.refreshMic(this)
            }
        })
        setContent { Root() }
    }

    override fun accessibilityOn() = AgentService.enabled(this) && AgentService.instance != null
    override fun micOn() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    override fun notifyOn() = Build.VERSION.SDK_INT < 33 ||
        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    override fun openAccessibility() = startActivity(Intent(SysSettings.ACTION_ACCESSIBILITY_SETTINGS))
    override fun askMicrophone() = askMic.launch(Manifest.permission.RECORD_AUDIO)
    override fun askNotifications() { if (Build.VERSION.SDK_INT >= 33) askNotify.launch(Manifest.permission.POST_NOTIFICATIONS) }
    fun openAppSettings() = startActivity(Intent(SysSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))

    /** Start Freefall: the capture consent, then the foreground service. */
    override fun startAgent(): String? {
        if (!accessibilityOn()) return "Turn on Freefall in Accessibility settings first."
        if (!notifyOn()) askNotifications()
        startActivity(Intent(this, CaptureConsentActivity::class.java))
        return null
    }

    override fun quitAgent() { FreefallService.quit(this) }
    override fun restart() = recreate()
    override fun ui(block: () -> Unit) = runOnUiThread(block)
    override fun copy(label: String, text: String) {
        val cm = getSystemService(android.content.ClipboardManager::class.java)
        cm.setPrimaryClip(android.content.ClipData.newPlainText(label, text))
    }

    @Composable
    private fun Root() {
        FreefallTheme {
            @Suppress("UNUSED_EXPRESSION") resumes // read so the tree recomposes on resume
            var onboarded by rememberSaveable { mutableStateOf(app.settings.onboarded) }
            if (!onboarded) {
                Onboarding(this, resumes) { onboarded = true; app.settings.onboarded = true }
                return@FreefallTheme
            }
            var tab by rememberSaveable { mutableIntStateOf(0) }
            var input by rememberSaveable { mutableStateOf("") }
            GlassPage(chrome = {
                BottomChrome(tab, { tab = it }, input, { input = it }, Modifier.align(Alignment.BottomCenter))
            }) {
                AnimatedContent(tab, transitionSpec = {
                    val dir = if (targetState > initialState) 1 else -1
                    (slideInHorizontally(spring(dampingRatio = 0.85f, stiffness = 380f)) { dir * it / 4 } + fadeIn()) togetherWith
                        (slideOutHorizontally(spring(stiffness = 380f)) { -dir * it / 4 } + fadeOut())
                }, label = "tab") { t ->
                    val m = Modifier
                    when (t) {
                        0 -> Home(this@MainActivity, resumes, m)
                        1 -> SettingsScreen(this@MainActivity, m)
                        2 -> HistoryScreen(this@MainActivity, m) { tab = 0 }
                        else -> Diagnostics(this@MainActivity, resumes, m)
                    }
                }
            }
        }
    }
}
