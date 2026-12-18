package dev.freefall.android.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.freefall.android.FreefallApp
import dev.freefall.android.agent.Controller

private val tabs: List<Pair<String, ImageVector>> = listOf(
    "Home" to Icons.Rounded.AutoAwesome,
    "Settings" to Icons.Rounded.Tune,
    "History" to Icons.Rounded.History,
    "Diagnostics" to Icons.Rounded.MonitorHeart,
)

/** The floating glass nav pill: the chosen tab grows into a pink pill with its name. */
@Composable
fun FloatingNav(tab: Int, onTab: (Int) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.glass(RoundedCornerShape(50), tint = MaterialTheme.colorScheme.surface.copy(alpha = 0.38f), blur = 10.dp)
            .padding(6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        tabs.forEachIndexed { i, (name, icon) ->
            val on = i == tab
            val bg by animateColorAsState(if (on) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.surface.copy(alpha = 0f), label = "navbg")
            Row(
                Modifier.clip(RoundedCornerShape(50)).background(bg)
                    .clickable(remember { MutableInteractionSource() }, null) { onTab(i) }
                    .padding(horizontal = if (on) 16.dp else 14.dp, vertical = 12.dp)
                    .animateContentSize(spring(dampingRatio = 0.7f, stiffness = 400f)),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(icon, name, tint = if (on) MaterialTheme.colorScheme.onTertiaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(22.dp))
                if (on) {
                    Spacer(Modifier.width(8.dp))
                    Text(name, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = MaterialTheme.colorScheme.onTertiaryContainer)
                }
            }
        }
    }
}

/**
 * The floating toolbar on Home: Live, the text field, the cookie mic (hold
 * to talk; it blooms into a sun while it listens) and Send / Stop.
 */
@Composable
fun InputToolbar(input: String, onInput: (String) -> Unit, modifier: Modifier = Modifier) {
    val c = FreefallApp.get().controller
    val scheme = MaterialTheme.colorScheme
    fun send() { c.send(input); onInput("") }
    Row(
        modifier.fillMaxWidth()
            .glass(RoundedCornerShape(36.dp), tint = scheme.surface.copy(alpha = 0.5f), blur = 12.dp)
            .padding(start = 8.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val liveBg by animateColorAsState(if (c.live) scheme.tertiaryContainer else scheme.surfaceContainerHigh.copy(alpha = 0.6f), label = "live")
        Box(Modifier.size(44.dp).clip(RoundedCornerShape(if (c.live) 14.dp else 22.dp)).background(liveBg)
            .clickable(enabled = c.phase == Controller.Phase.READY) { c.toggleLive() }, contentAlignment = Alignment.Center) {
            Icon(Icons.Rounded.GraphicEq, "Live voice", tint = if (c.live) scheme.onTertiaryContainer else scheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(10.dp))
        Box(Modifier.weight(1f).padding(vertical = 10.dp)) {
            if (input.isEmpty()) Text(if (c.talking) "Listening…" else "Ask Freefall…", color = scheme.onSurfaceVariant)
            BasicTextField(input, onInput, Modifier.fillMaxWidth(), maxLines = 4,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = scheme.onSurface), cursorBrush = SolidColor(scheme.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send), keyboardActions = KeyboardActions(onSend = { send() }))
        }
        Spacer(Modifier.width(6.dp))
        MicButton(c.talking, onDown = { c.talkDown() }, onUp = { c.talkUp() })
        Spacer(Modifier.width(6.dp))
        val busy = c.active && c.phase == Controller.Phase.READY && c.label !in listOf("Ready", "Listening", "Paused", "Stopped", "")
        AnimatedContent(when { input.isNotBlank() -> 1; busy -> 2; else -> 0 }, transitionSpec = {
            (scaleIn(spring(dampingRatio = 0.5f)) + fadeIn()) togetherWith (scaleOut() + fadeOut())
        }, label = "action") { which ->
            when (which) {
                1 -> Box(Modifier.size(48.dp).clip(RoundedCornerShape(16.dp)).background(scheme.primary).clickable { send() },
                    contentAlignment = Alignment.Center) { Icon(Icons.AutoMirrored.Rounded.Send, "Send", tint = scheme.onPrimary) }
                2 -> Box(Modifier.size(48.dp).clip(RoundedCornerShape(16.dp)).background(scheme.error).clickable { c.stopPressed() },
                    contentAlignment = Alignment.Center) { Icon(Icons.Rounded.Stop, "Stop", tint = scheme.onError) }
                else -> Spacer(Modifier.size(0.dp))
            }
        }
    }
}

@Composable
private fun MicButton(talking: Boolean, onDown: () -> Unit, onUp: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val p by animateFloatAsState(if (talking) 1f else 0f, spring(dampingRatio = 0.45f, stiffness = 300f), label = "mic")
    val turn by rememberInfiniteTransition(label = "micturn").animateFloat(0f, 360f,
        infiniteRepeatable(tween(6_000, easing = LinearEasing), RepeatMode.Restart), label = "t")
    Box(Modifier.size(52.dp).scale(1f + 0.12f * p).pointerInput(Unit) {
        detectTapGestures(onPress = {
            onDown()
            tryAwaitRelease()
            onUp()
        })
    }, contentAlignment = Alignment.Center) {
        MorphingShape(MaterialShapes.Cookie9Sided, MaterialShapes.Sunny, p,
            if (talking) scheme.tertiaryContainer else scheme.primaryContainer, Modifier.size(52.dp), rotation = if (talking) turn else 0f)
        Icon(Icons.Rounded.Mic, "Talk: tap, or hold", tint = if (talking) scheme.onTertiaryContainer else scheme.onPrimaryContainer)
    }
}

/** Home's toolbar above the nav, both floating on glass, lifted by the keyboard. */
@Composable
fun BottomChrome(tab: Int, onTab: (Int) -> Unit, input: String, onInput: (String) -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.navigationBarsPadding().imePadding().padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        AnimatedVisibility(tab == 0, enter = fadeIn() + scaleIn(initialScale = 0.9f), exit = fadeOut() + scaleOut(targetScale = 0.9f)) {
            Column {
                InputToolbar(input, onInput)
                Spacer(Modifier.height(10.dp))
            }
        }
        FloatingNav(tab, onTab)
    }
}
