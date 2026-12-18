package dev.freefall.android.ui

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.runtime.snapshotFlow
import android.content.Intent
import android.content.pm.PackageManager
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Done
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.School
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.freefall.android.FreefallApp
import dev.freefall.android.agent.Controller
import dev.freefall.android.core.Mode
import dev.freefall.android.data.Providers
import org.json.JSONArray
import org.json.JSONObject
import kotlin.concurrent.thread

private val app get() = FreefallApp.get()

/** Room at the bottom of each screen for the floating toolbar and nav. */
val ChromeSpace = 96.dp

// ------------------------------------------------------------------ model

/** Model, key and server: any model the Freefall brain supports. */
@Composable
fun ModelSettings(onSaved: () -> Unit = {}) {
    val s = app.settings
    var providerName by remember { mutableStateOf(s.provider) }
    val provider = Providers.named(providerName)
    var model by remember(providerName) { mutableStateOf(s.model(providerName)) }
    var key by remember(providerName) { mutableStateOf("") }
    var url by remember { mutableStateOf(s.customUrl) }
    var cleartext by remember { mutableStateOf(s.allowCleartext) }
    var saved by remember(providerName) { mutableStateOf(provider.keyEnv?.let { app.secrets.has(it) } ?: true) }
    var msg by remember { mutableStateOf<String?>(null) }

    DropField("Model provider", providerName, Providers.all, { it.name }) { providerName = it.name }
    Caption(provider.keyHint)
    AnimatedVisibility(!provider.scripted) {
        SoftField(model, { model = it }, "Model", placeholder = provider.defaultModel.ifEmpty { "e.g. qwen3-vl:8b" })
    }
    AnimatedVisibility(provider.needsUrl) {
        Column {
            SoftField(url, { url = it }, "Server address", placeholder = "https://my-computer:11434/v1",
                keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri))
            ToggleRow("Allow http:// to another computer",
                "Sends your key and screenshots unencrypted over your network. Prefer https or a tunnel.", cleartext) { cleartext = it }
        }
    }
    provider.keyEnv?.let { env ->
        SoftField(key, { key = it }, if (saved) "API key · saved, type to replace" else "API key",
            keyboard = KeyboardOptions(keyboardType = KeyboardType.Password), visual = PasswordVisualTransformation())
        Caption("Encrypted with the phone's keystore ($env). Only the brain inside this app gets it, and it sends it only to ${provider.name}.")
    }
    if (provider.keyEnv != "OPENAI_API_KEY" && !provider.scripted) OpenAIKeyRow()
    Gap(10)
    Row(verticalAlignment = Alignment.CenterVertically) {
        PillButton("Save", icon = Icons.Rounded.Done) {
            if (provider.needsUrl && !url.trim().startsWith("http")) {
                msg = "Enter the server's address, starting with https://"
                return@PillButton
            }
            if (provider.keyEnv != null && !provider.keyOptional && key.isBlank() && !saved) {
                msg = "Paste your ${provider.name} key first."
                return@PillButton
            }
            s.provider = provider.name
            s.setModel(provider.name, model)
            s.customUrl = url
            s.allowCleartext = cleartext
            if (key.isNotBlank()) provider.keyEnv?.let { app.secrets.set(it, key); saved = true; key = "" }
            msg = "Saved"
            app.controller.restartSession()
            onSaved()
        }
        AnimatedVisibility(msg != null, enter = fadeIn() + scaleIn()) {
            Text(msg.orEmpty(), modifier = Modifier.padding(start = 12.dp), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun OpenAIKeyRow() {
    var key by remember { mutableStateOf("") }
    var saved by remember { mutableStateOf(app.secrets.has("OPENAI_API_KEY")) }
    Gap(4)
    SoftField(key, { key = it }, if (saved) "OpenAI key for voice · saved" else "OpenAI key for voice (optional)",
        visual = PasswordVisualTransformation())
    Caption("Optional: the brain's speech-to-text and safety checker. Without it the phone's own recognizer hears you.")
    AnimatedVisibility(key.isNotBlank()) {
        TextButton(onClick = { app.secrets.set("OPENAI_API_KEY", key); key = ""; saved = true }) { Text("Save OpenAI key") }
    }
}

// --------------------------------------------------------------- hero art

/** The Expressive badge: a cookie that turns into a burst while Freefall works. */
@Composable
fun HeroBadge(busy: Boolean, size: Int = 56, color: Color = MaterialTheme.colorScheme.primary) {
    val turn by rememberInfiniteTransition(label = "turn").animateFloat(0f, 360f,
        infiniteRepeatable(tween(if (busy) 4_000 else 16_000, easing = LinearEasing), RepeatMode.Restart), label = "r")
    val p by animateFloatAsState(if (busy) 1f else 0f, spring(dampingRatio = 0.5f, stiffness = 120f), label = "morph")
    MorphingShape(MaterialShapes.Cookie9Sided, MaterialShapes.SoftBurst, p, color, Modifier.size(size.dp), rotation = turn)
}

// ------------------------------------------------------------- onboarding

@Composable
fun Onboarding(a: UiHost, resumes: Int, done: () -> Unit) {
    var step by remember { mutableIntStateOf(0) }
    val shapes = listOf(MaterialShapes.Cookie9Sided, MaterialShapes.Clover8Leaf, MaterialShapes.SoftBurst, MaterialShapes.Flower)
    @Suppress("UNUSED_EXPRESSION") resumes
    GlassPage {
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().verticalScroll(rememberScrollState()).padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val turn by rememberInfiniteTransition(label = "o").animateFloat(0f, 360f,
                    infiniteRepeatable(tween(14_000, easing = LinearEasing)), label = "o")
                val from = shapes[step.coerceIn(0, 3)]
                val to = shapes[(step + 1) % 4]
                val prog by animateFloatAsState(if (step % 2 == 0) 0f else 1f, spring(dampingRatio = 0.55f, stiffness = 80f), label = "p")
                Box(Modifier.size(84.dp), contentAlignment = Alignment.Center) {
                    MorphingShape(from, to, prog, MaterialTheme.colorScheme.tertiaryContainer, Modifier.size(84.dp), rotation = turn)
                    Icon(Icons.Rounded.AutoAwesome, null, tint = MaterialTheme.colorScheme.onTertiaryContainer, modifier = Modifier.size(32.dp))
                }
                Spacer(Modifier.size(16.dp))
                Column {
                    Text("Freefall", style = MaterialTheme.typography.displaySmall, color = MaterialTheme.colorScheme.primary)
                    Text("STEP ${step + 1} OF 4", style = MaterialTheme.typography.labelSmall)
                }
            }
            Gap(14)
            val progress by animateFloatAsState((step + 1) / 4f, spring(stiffness = 60f), label = "progress")
            LinearWavyProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            Gap(14)
            Text("An AI that uses your phone for you: ask, and it looks at the screen and taps, types and scrolls.",
                style = MaterialTheme.typography.titleMedium)
            Gap(10)
            AnimatedContent(step, transitionSpec = {
                (slideInHorizontally(spring(dampingRatio = 0.8f, stiffness = 300f)) { it / 3 } + fadeIn()) togetherWith
                    (slideOutHorizontally { -it / 3 } + fadeOut())
            }, label = "step") { st ->
                Column {
                    when (st) {
                        0 -> {
                            GlassSection("What it sends, and to whom") {
                                listOf(
                                    Icons.Rounded.Visibility to "Screenshots and what you ask go to the model you pick (OpenRouter, OpenAI, Anthropic, Gemini, DeepSeek, Vercel or your own server). Nothing goes to Freefall's makers.",
                                    Icons.Rounded.Smartphone to "The brain runs inside this app, on your phone. Your keys stay in the phone's keystore.",
                                    Icons.Rounded.School to "Password fields are blacked out before a screenshot leaves the phone.",
                                    Icons.Rounded.TouchApp to "It starts in Dry run: it plans and shows what it would do, and touches nothing.",
                                    Icons.Rounded.PowerSettingsNew to "Volume down twice, or Stop, stops it at once.",
                                ).forEach { (icon, t) ->
                                    Row(Modifier.padding(vertical = 6.dp)) {
                                        Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                                        Spacer(Modifier.size(12.dp))
                                        Text(t, style = MaterialTheme.typography.bodyMedium)
                                    }
                                }
                            }
                            PillButton("Continue", Modifier.fillMaxWidth(), accent = true) { step = 1 }
                        }
                        1 -> {
                            GlassSection("Pick a model") { ModelSettings { } }
                            Caption("Start with Demo (no key, no network) to see how it works.")
                            Gap()
                            PillButton("Continue", Modifier.fillMaxWidth(), accent = true) { step = 2 }
                        }
                        2 -> {
                            GlassSection("Permissions") {
                                PermissionLine("Accessibility", "How Freefall sees the screen and taps for you. Settings › Accessibility › Freefall.",
                                    a.accessibilityOn(), "Open") { a.openAccessibility() }
                                PermissionLine("Notifications", "Shows that Freefall is running, with Stop.", a.notifyOn(), "Allow") { a.askNotifications() }
                                PermissionLine("Microphone", "Optional: tap the mic to talk to it.", a.micOn(), "Allow") { a.askMicrophone() }
                                Caption("When you start, Android asks to share your screen: choose the entire screen.")
                            }
                            PillButton("Continue", Modifier.fillMaxWidth(), accent = true, enabled = a.accessibilityOn()) { step = 3 }
                            if (!a.accessibilityOn()) Caption("Turn on Accessibility to continue.", Modifier.padding(start = 8.dp))
                        }
                        else -> {
                            GlassSection("Ready") {
                                Text("See it work first: a dry run with the Demo model plans a few steps and shows where it would tap, without touching anything.")
                            }
                            PillButton("See it work first", Modifier.fillMaxWidth(), icon = Icons.Rounded.PlayArrow, accent = true) {
                                app.settings.provider = "Demo"
                                app.settings.mode = Mode.DRY_RUN
                                done()
                                a.startAgent()
                            }
                            Gap()
                            PillButton("Done", Modifier.fillMaxWidth(), outlined = true, onClick = done)
                        }
                    }
                    if (st > 0) TextButton(onClick = { step-- }) { Text("Back") }
                }
            }
        }
    }
}

// ------------------------------------------------------------------- home

fun modeName(m: Mode) = when (m) {
    Mode.DRY_RUN -> "Dry run"
    Mode.GUIDE -> "Guide"
    Mode.BACKGROUND -> "One app"
    Mode.DRIVE -> "Phone"
}

private fun modeIcon(m: Mode) = when (m) {
    Mode.DRY_RUN -> Icons.Rounded.Visibility
    Mode.GUIDE -> Icons.Rounded.School
    Mode.BACKGROUND -> Icons.Rounded.Apps
    Mode.DRIVE -> Icons.Rounded.Smartphone
}

private fun modeNote(m: Mode, askFirst: Boolean) = when (m) {
    Mode.DRY_RUN -> "Plans and shows where it would tap. Touches nothing: pick Phone (or One app) to let it act."
    Mode.GUIDE -> "Shows you how, with arrows and notes. Never acts."
    Mode.BACKGROUND -> "Acts only in the app you pick, only while it is on screen."
    Mode.DRIVE -> if (askFirst) "Uses the whole phone like you would. Asks before sending, buying, deleting or typing where it cannot tell."
        else "Full control: uses the whole phone like you would, without asking."
}

@Composable
fun Home(a: UiHost, resumes: Int, modifier: Modifier) {
    val c = app.controller
    val s = app.settings
    var mode by remember { mutableStateOf(s.mode) }
    var askDrive by remember { mutableStateOf(false) }
    var pickApp by remember { mutableStateOf(false) }
    var privateName by remember { mutableStateOf(s.privateName) }
    var startError by remember { mutableStateOf<String?>(null) }
    @Suppress("UNUSED_EXPRESSION") resumes

    fun setMode(m: Mode) {
        mode = m
        s.mode = m
        if (m == Mode.BACKGROUND && s.privatePackage.isEmpty()) pickApp = true
        c.restartSession()
    }

    val list = rememberLazyListState()
    LaunchedEffect(c.chat.size) {
        if (c.chat.isEmpty()) return@LaunchedEffect
        // Before the first layout the list reports 0 items: wait for it, never scroll to -1.
        val n = snapshotFlow { list.layoutInfo.totalItemsCount }.first { it > 0 }
        list.animateScrollToItem(n - 1)
    }
    LazyColumn(modifier.fillMaxSize(), state = list,
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = ChromeSpace + 72.dp)) {
        item {
            Row(Modifier.statusBarsPadding().padding(top = 8.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Freefall", style = MaterialTheme.typography.displaySmall)
                    Text(when (c.phase) {
                        Controller.Phase.IDLE -> "NOT RUNNING"
                        Controller.Phase.READY -> c.label.ifEmpty { "Ready" }.uppercase()
                        else -> c.label.uppercase()
                    }, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }
                val busy = c.phase == Controller.Phase.STARTING_BRAIN || c.phase == Controller.Phase.CONNECTING ||
                    (c.phase == Controller.Phase.READY && c.label !in listOf("Ready", "Listening", "Paused", "", "Stopped"))
                Box(Modifier.size(64.dp), contentAlignment = Alignment.Center) {
                    AnimatedContent(busy, label = "badge") { b ->
                        if (b) LoadingIndicator(Modifier.size(64.dp)) else HeroBadge(c.active, 56,
                            if (c.phase == Controller.Phase.FAILED) MaterialTheme.colorScheme.error
                            else if (c.active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant)
                    }
                }
            }
        }
        item {
            GlassCard(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                val model = Providers.named(s.provider)
                Text(model.name + if (!model.scripted) " · " + s.model(model.name).ifEmpty { model.defaultModel } else "",
                    style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text((c.sessionMode?.let { "SESSION · ${modeName(it).uppercase()}" } ?: "MODE · ${modeName(mode).uppercase()}"),
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                AnimatedVisibility((startError ?: c.error) != null, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                    Text(startError ?: c.error ?: "", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 6.dp))
                }
                c.captureNote?.let { Caption(it) }
                Gap(12)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    AnimatedContent(c.active, label = "start") { on ->
                        if (on) PillButton("Quit", icon = Icons.Rounded.PowerSettingsNew, outlined = true) { a.quitAgent() }
                        else PillButton("Start", icon = Icons.Rounded.PlayArrow, accent = true) { startError = a.startAgent() }
                    }
                    if (!c.agentOn) PillButton("Accessibility", small = true, outlined = true) { a.openAccessibility() }
                }
            }
        }
        item {
            Gap(6)
            ConnectedChoice(Mode.entries, mode, ::modeName, ::modeIcon) { m ->
                if (m == Mode.DRIVE && !s.driveConsent) askDrive = true else setMode(m)
            }
            AnimatedContent(mode to c.askFirst, label = "note") { (m, ask) -> Caption(modeNote(m, ask), Modifier.padding(start = 6.dp, top = 4.dp)) }
            AnimatedVisibility(mode == Mode.DRIVE || mode == Mode.BACKGROUND, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                Box(Modifier.fillMaxWidth().padding(top = 4.dp).clip(RoundedCornerShape(20.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.55f)).padding(horizontal = 10.dp)) {
                    ToggleRow("Ask before acting",
                        if (c.askFirst) "On: asks before sending, buying, deleting, or pressing Enter where it cannot tell what it sends."
                        else "Off: full control. It does everything without asking. Dangerous commands are still refused, and Stop or volume down twice stops it.",
                        c.askFirst) { c.setConfirmations(it) }
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 4.dp).clip(RoundedCornerShape(20.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.55f)).padding(horizontal = 14.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Apps, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                Spacer(Modifier.size(8.dp))
                Text(if (privateName.isEmpty()) "Private mode off · sees the whole screen" else "Private · only $privateName",
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                TextButton(onClick = { pickApp = true }) { Text(if (privateName.isEmpty()) "Pick app" else "Change") }
                if (privateName.isNotEmpty()) IconButton(onClick = {
                    s.privatePackage = ""; s.privateName = ""; privateName = ""
                    if (mode == Mode.BACKGROUND) setMode(Mode.DRY_RUN) else c.restartSession()
                }) { Icon(Icons.Rounded.Close, "Private mode off") }
            }
        }
        val tasks = c.tasks.values.filter { it.optString("state") == "active" || it.optString("state") == "queued" || it.has("routine") }
        if (tasks.isNotEmpty()) item {
            GlassCard(Modifier.fillMaxWidth().padding(vertical = 8.dp), padding = 12.dp) {
                Text("TASKS", style = MaterialTheme.typography.labelSmall)
                tasks.forEach { t -> TaskRow(t) }
            }
        }
        if (c.chat.isEmpty()) item {
            GlassCard(Modifier.fillMaxWidth().padding(vertical = 10.dp), tint = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)) {
                Text("Ask for something", style = MaterialTheme.typography.titleMedium)
                Caption("“Turn on dark mode”, “find a pizza place nearby”, “reply to Sam that I'm late”. Tap the mic and speak.")
            }
        }
        itemsIndexed(c.chat, key = { i, l -> "${l.at}-$i" }) { _, line ->
            Box(Modifier.animateItem()) { ChatBubble(line.who, line.text) }
        }
        if (c.partial.isNotEmpty()) item { ChatBubble("You", "“${c.partial}”") }
    }

    if (askDrive) AlertDialog(
        onDismissRequest = { askDrive = false },
        shape = RoundedCornerShape(32.dp),
        icon = { HeroBadge(true, 40) },
        title = { Text("Let Freefall use the whole phone?") },
        text = {
            Text("It taps, types and opens apps for you, anywhere on the phone. It asks before sending, buying or deleting " +
                "(unless you turn off Ask before acting). Volume down twice or Stop stops it at once.")
        },
        confirmButton = { PillButton("Allow", accent = true, small = true) { s.driveConsent = true; askDrive = false; setMode(Mode.DRIVE) } },
        dismissButton = { TextButton(onClick = { askDrive = false }) { Text("Cancel") } },
    )
    if (pickApp) AppPicker(onDismiss = { pickApp = false }) { pkg, name ->
        s.privatePackage = pkg; s.privateName = name; privateName = name
        pickApp = false
        c.restartSession()
    }
}

/** Chat bubbles: yours filled, Freefall's on glass, with one tighter corner (the tail). */
@Composable
private fun ChatBubble(who: String, text: String) {
    val mine = who == "You"
    val err = who == "Error"
    val shape = if (mine) RoundedCornerShape(24.dp, 24.dp, 6.dp, 24.dp) else RoundedCornerShape(24.dp, 24.dp, 24.dp, 6.dp)
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
        val m = Modifier.widthIn(max = 300.dp)
        when {
            mine -> Text(text, color = MaterialTheme.colorScheme.onPrimary, modifier = m.clip(shape)
                .background(MaterialTheme.colorScheme.primary).padding(horizontal = 16.dp, vertical = 10.dp))
            err -> Text(text, color = MaterialTheme.colorScheme.onErrorContainer, modifier = m.clip(shape)
                .background(MaterialTheme.colorScheme.errorContainer).padding(horizontal = 16.dp, vertical = 10.dp))
            else -> Text(text, modifier = m.glass(shape, lens = false, shadow = false).padding(horizontal = 16.dp, vertical = 10.dp))
        }
    }
}

@Composable
private fun TaskRow(t: JSONObject) {
    val c = app.controller
    val id: Any = t.opt("task_id") ?: return
    val state = t.optString("state")
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        if (state == "active") LoadingIndicator(Modifier.size(28.dp)) else Icon(Icons.Rounded.Done, null, Modifier.size(20.dp))
        Spacer(Modifier.size(8.dp))
        Text(t.optString("title"), modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        when (state) {
            "active" -> TextButton(onClick = { c.taskAction("task.finish", id) }) { Text("Done") }
            "queued" -> TextButton(onClick = { c.taskAction("task.activate", id) }) { Text("Start") }
        }
        if (state == "active" || state == "queued") IconButton(onClick = { c.taskAction("task.dismiss", id) }) {
            Icon(Icons.Rounded.Close, "Dismiss")
        }
        t.optJSONObject("routine")?.let { r ->
            PillButton("Save routine", small = true, accent = true) { c.saveRoutine(r); c.tasks.remove(id.toString()) }
        }
    }
}

@Composable
private fun AppPicker(onDismiss: () -> Unit, onPick: (String, String) -> Unit) {
    val pm = app.packageManager
    val apps = remember {
        pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), PackageManager.MATCH_ALL)
            .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .filter { it.first != app.packageName }
            .distinctBy { it.first }
            .sortedBy { it.second.lowercase() }
    }
    var q by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(32.dp),
        title = { Text("Freefall sees and acts only in…") },
        text = {
            Column {
                SoftField(q, { q = it }, "Search apps")
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(apps.filter { q.isBlank() || it.second.contains(q, true) }) { (pkg, name) ->
                        Text(name, Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable { onPick(pkg, name) }
                            .padding(horizontal = 8.dp, vertical = 12.dp))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

// --------------------------------------------------------------- settings

@Composable
fun SettingsScreen(a: UiHost, modifier: Modifier) {
    val s = app.settings
    val c = app.controller
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).statusBarsPadding()
        .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = ChromeSpace)) {
        Text("Settings", style = MaterialTheme.typography.displaySmall, modifier = Modifier.padding(vertical = 8.dp))
        GlassSection("Model") { ModelSettings() }
        GlassSection("Voice") {
            var speech by remember { mutableStateOf(s.speech) }
            var lang by remember { mutableStateOf(s.language) }
            var live by remember { mutableStateOf(s.liveProvider) }
            var speak by remember { mutableStateOf(s.speak) }
            var keep by remember { mutableStateOf(s.keepListening) }
            ToggleRow("Keep listening",
                "Tap the mic once: it keeps listening and runs each thing you say, until you tap it again, press Stop, " +
                    "or say \"stop listening\". Off: tap the mic for each command.", keep) { keep = it; s.keepListening = it }
            Gap(6)
            Text("Speech to text", style = MaterialTheme.typography.bodyLarge)
            Gap(6)
            ConnectedChoice(listOf("auto", "phone", "brain"), speech,
                { mapOf("auto" to "Auto", "phone" to "Phone", "brain" to "Brain")[it]!! }) { speech = it; s.speech = it }
            Caption("Each command is sent after a pause (with Keep listening off you can also hold the mic, and let go to send). Auto uses the phone's recognizer, and the brain's speech-to-text (OpenAI or Gemini key) when the phone's fails.")
            val langs = listOf("" to "Detect automatically", "en" to "English", "es" to "Spanish", "fr" to "French", "de" to "German",
                "pt" to "Portuguese", "ar" to "Arabic", "hi" to "Hindi", "zh" to "Chinese", "ja" to "Japanese", "ko" to "Korean", "ru" to "Russian")
            DropField("Language", langs.firstOrNull { it.first == lang }?.second ?: lang, langs, { it.second }) {
                lang = it.first; s.language = it.first
            }
            DropField("Live voice model", live, Providers.live, { "${it.first} (${it.second})" }) { live = it.first; s.liveProvider = it.first }
            ToggleRow("Speak replies", "Reads Freefall's answers aloud.", speak) { speak = it; s.speak = it }
        }
        GlassSection("Safety and behaviour") {
            var notes by remember { mutableStateOf(s.appNotes) }
            var draw by remember { mutableStateOf(s.draw) }
            var bubble by remember { mutableStateOf(s.bubble) }
            var vol by remember { mutableStateOf(s.volumeStop) }
            ToggleRow("Ask before acting", "Before sending, buying, deleting, or pressing Enter where it cannot tell what it sends. Off: full control.",
                c.askFirst) { c.setConfirmations(it) }
            ToggleRow("App notes", "Short notes the model keeps about apps it learned to use.", notes) { notes = it; s.appNotes = it }
            ToggleRow("Drawings", "Arrows, boxes and notes on screen.", draw) { draw = it; s.draw = it }
            ToggleRow("Floating bubble", "Status, talk and Stop over other apps.", bubble) { bubble = it; s.bubble = it }
            ToggleRow("Volume down twice stops Freefall", null, vol) { vol = it; s.volumeStop = it }
            if (s.driveConsent) TextButton(onClick = { s.driveConsent = false; if (s.mode == Mode.DRIVE) s.mode = Mode.DRY_RUN }) {
                Text("Withdraw consent for Phone mode")
            }
        }
        GlassSection("Screen") {
            var w by remember { mutableFloatStateOf(s.frameWidth.toFloat()) }
            Text("Screenshot width · ${w.toInt()} px")
            Caption("Larger is sharper, slower and costs more.")
            Slider(w, { w = it }, valueRange = 480f..1080f, steps = 4, onValueChangeFinished = { s.frameWidth = w.toInt() })
        }
        GlassSection("Memory") {
            var mem by remember { mutableStateOf(s.memory) }
            SoftField(mem, { mem = it.take(2000) }, "Things Freefall should know about you", singleLine = false, minLines = 3)
            PillButton("Save", small = true) { s.memory = mem; c.pushMemory() }
        }
        GlassSection("Routines") {
            val r = try { JSONArray(s.routines) } catch (_: Exception) { JSONArray() }
            if (r.length() == 0) Caption("Saved routines appear here (offered after a task succeeds).")
            for (i in 0 until r.length()) Text("• " + (r.optJSONObject(i)?.optString("name")?.ifEmpty { null }
                ?: r.optJSONObject(i)?.optString("title") ?: "routine"))
            if (r.length() > 0) TextButton(onClick = { s.routines = "[]" }) { Text("Delete all") }
        }
        GlassSection("Brain") {
            var port by remember { mutableStateOf(s.port.toString()) }
            SoftField(port, { port = it.filter { ch -> ch.isDigit() }.take(5) }, "Port (on this phone only)",
                keyboard = KeyboardOptions(keyboardType = KeyboardType.Number))
            PillButton("Apply", small = true, outlined = true) {
                port.toIntOrNull()?.takeIf { it in 1024..65535 }?.let { s.port = it; c.restartSession() }
            }
        }
        GlassSection("Permissions") {
            PermissionLine("Accessibility", "Sees the screen and taps.", a.accessibilityOn(), "Open") { a.openAccessibility() }
            PermissionLine("Microphone", "Push to talk and Live.", a.micOn(), "Allow") { a.askMicrophone() }
            PermissionLine("Notifications", "Running notice with Stop.", a.notifyOn(), "Allow") { a.askNotifications() }
        }
        TextButton(onClick = { s.onboarded = false; a.restart() }) { Text("Show the introduction again") }
    }
}

// ---------------------------------------------------------------- history

@Composable
fun HistoryScreen(a: UiHost, modifier: Modifier, goHome: () -> Unit) {
    var items by remember { mutableStateOf(try { JSONArray(app.settings.history) } catch (_: Exception) { JSONArray() }) }
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = ChromeSpace)) {
        item {
            Text("History", style = MaterialTheme.typography.displaySmall, modifier = Modifier.statusBarsPadding().padding(vertical = 8.dp))
            Caption("Tap one to ask again.")
            Gap()
        }
        if (items.length() == 0) item {
            GlassCard(Modifier.fillMaxWidth()) { Text("Nothing yet."); Caption("What you ask appears here.") }
        }
        items((0 until items.length()).map { items.optString(it) }) { t ->
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp).glass(RoundedCornerShape(24.dp), lens = false, shadow = false)
                .clickable { app.controller.send(t); goHome() }.padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(t, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                Icon(Icons.AutoMirrored.Rounded.Send, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
            }
        }
        if (items.length() > 0) item {
            TextButton(onClick = { app.settings.history = "[]"; items = JSONArray() }) { Text("Clear") }
        }
    }
}

// ------------------------------------------------------------ diagnostics

@Composable
fun Diagnostics(a: UiHost, resumes: Int, modifier: Modifier) {
    val c = app.controller
    var status by remember { mutableStateOf(app.brain.status().toString()) }
    var imports by remember { mutableStateOf("") }
    var brainLog by remember { mutableStateOf("") }
    var tests by remember { mutableStateOf("") }
    var testText by remember { mutableStateOf("") }
    val testFocus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    @Suppress("UNUSED_EXPRESSION") resumes
    fun refresh() {
        thread {
            val st = app.brain.status().toString()
            val lg = app.brain.log(200)
            a.ui { status = st; brainLog = lg }
        }
    }
    LaunchedEffect(Unit) { refresh() }
    val report = buildString {
        appendLine("Freefall for Android ${dev.freefall.android.BuildConfig.VERSION_NAME}, Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT}), ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
        appendLine("accessibility: ${if (a.accessibilityOn()) "on" else "off"}, microphone: ${a.micOn()}, notifications: ${a.notifyOn()}")
        appendLine("phase: ${c.phase} label: ${c.label} mode: ${c.sessionMode?.wire} (chosen: ${app.settings.mode.wire}, " +
            "phone consent: ${app.settings.driveConsent}, app: ${app.settings.privateName.ifEmpty { "none" }}, ask before acting: ${c.askFirst})")
        appendLine("provider: ${app.settings.provider}")
        appendLine("capture: ${c.captureNote ?: "screen capture"}")
        appendLine("error: ${c.error}")
        appendLine("brain: $status")
        appendLine("speech: ${c.speechReport()}")
        if (imports.isNotEmpty()) appendLine(imports)
        if (tests.isNotEmpty()) appendLine("--- tests\n$tests")
        appendLine("--- app log"); c.log.takeLast(60).forEach { appendLine(it) }
        appendLine("--- brain log"); appendLine(brainLog.lines().takeLast(120).joinToString("\n"))
    }
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).statusBarsPadding()
        .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = ChromeSpace)) {
        Text("Diagnostics", style = MaterialTheme.typography.displaySmall, modifier = Modifier.padding(vertical = 8.dp))
        Caption("Keys are never shown here; the brain redacts them from its log.")
        Gap()
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PillButton("Refresh", icon = Icons.Rounded.Refresh, small = true, outlined = true) { refresh() }
            PillButton("Check brain", small = true, outlined = true) {
                imports = "checking…"
                thread { val r = app.brain.checkImports(); a.ui { imports = r } }
            }
            PillButton("Copy", icon = Icons.Rounded.ContentCopy, small = true, accent = true) {
                a.copy("Freefall report", report)
            }
        }
        Gap()
        GlassSection("Test what Freefall can do here") {
            Caption("No model or key needed. Test controls goes Home, opens Recents, presses Back, opens Settings and comes back here. " +
                "Test typing types into the box below the way the agent does.")
            Gap(6)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton("Test controls", small = true, outlined = true) {
                    tests = "testing controls…"
                    c.testControls { tests = it }
                }
                PillButton("Test typing", small = true, outlined = true) {
                    testText = ""
                    testFocus.requestFocus()
                    scope.launch {
                        kotlinx.coroutines.delay(500)
                        c.testTyping { r -> tests = r + "\nbox shows: “" + testText + "”" }
                    }
                }
            }
            SoftField(testText, { testText = it }, "Typing test box", modifier = Modifier.focusRequester(testFocus))
        }
        Gap()
        GlassCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp), padding = 14.dp) {
            Text(report, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp)
        }
    }
}

