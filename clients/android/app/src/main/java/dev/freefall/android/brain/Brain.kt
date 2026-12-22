package dev.freefall.android.brain

import android.content.Context
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import dev.freefall.android.core.Owner
import dev.freefall.android.data.Provider
import dev.freefall.android.data.Providers
import dev.freefall.android.data.Secrets
import dev.freefall.android.data.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * The Freefall brain (src/freefall, the same Python the desktop app runs),
 * embedded with Chaquopy and served on 127.0.0.1 inside this app's process.
 * Mirrors app/Sources/FreefallClient/BrainProcess.swift: a fresh owner token
 * per start, only the keys this setup needs, restart on a changed model or key.
 */
class Brain(private val context: Context, private val settings: Settings, private val secrets: Secrets) {
    data class Running(val port: Int, val token: String, val fingerprint: Int, val provider: Provider)

    @Volatile var running: Running? = null
        private set

    private fun py(): Python {
        if (!Python.isStarted()) Python.start(AndroidPlatform(context))
        return Python.getInstance()
    }

    private fun module() = py().getModule("freefall_android")

    /** What this start would use: provider, keys, extra env and args. */
    private data class Plan(val provider: Provider, val spec: String, val keys: Map<String, String>,
                            val env: Map<String, String>, val args: List<String>) {
        val fingerprint: Int get() = listOf(spec, keys.toSortedMap().toString(), env.toSortedMap().toString(), args).hashCode()
    }

    private fun plan(): Plan {
        val provider = Providers.named(settings.provider)
        val spec = provider.spec(settings.model(provider.name))
        val keys = Providers.brainKeyEnvs(provider, settings.liveProvider)
            .associateWith { secrets.get(it).orEmpty() }.filterValues { it.isNotEmpty() }
        val env = mutableMapOf<String, String>()
        if (provider.needsUrl) {
            env["FREEFALL_OPENAI_COMPATIBLE_BASE_URL"] = settings.customUrl
            if (settings.allowCleartext) env["FREEFALL_ALLOW_CLEARTEXT_BASE_URL"] = "1"
        }
        val args = mutableListOf<String>()
        args += Providers.sttArgs(keys.containsKey("OPENAI_API_KEY"), keys.containsKey("GEMINI_API_KEY"), provider)
        args += Providers.deciderArgs(provider, spec)
        val lang = settings.language
        if (lang.length in 2..3 && lang.all { it.isLetter() }) args += listOf("--stt-language", lang)
        return Plan(provider, spec, keys, env, args)
    }

    /** True when settings changed since the running brain started (it must restart). */
    fun stale(): Boolean = running?.let { it.fingerprint != plan().fingerprint } ?: false

    /**
     * Start the brain (or keep the one running with the same settings) and wait
     * until it listens. Blocks: call off the main thread. Returns the port and
     * the owner token, or throws with plain words for the user.
     */
    @Synchronized
    fun ensure(timeoutMs: Long = 60_000): Running {
        val p = plan()
        running?.let { r ->
            if (r.fingerprint == p.fingerprint && status().optString("status") == "running" && listening(r.port)) return r
        }
        stop()
        val port = freePort(settings.port)
        val token = Owner.randomHex(32)
        val home = context.filesDir.absolutePath
        val cfg = JSONObject()
            .put("home", home)
            .put("tmp", context.cacheDir.absolutePath)
            .put("port", port)
            .put("token", token)
            .put("provider", p.spec)
            .put("keys", JSONObject(p.keys as Map<*, *>))
            .put("env", JSONObject(p.env as Map<*, *>))
            .put("args", JSONArray(p.args))
        module().callAttr("start", cfg.toString())
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val s = status()
            when (s.optString("status")) {
                "failed" -> throw IllegalStateException(explain(s.optString("error")))
                "running" -> if (listening(port)) {
                    return Running(port, token, p.fingerprint, p.provider).also { running = it }
                }
            }
            Thread.sleep(150)
        }
        throw IllegalStateException("The brain did not start within ${timeoutMs / 1000} s. See Diagnostics for its log.")
    }

    @Synchronized
    fun stop() {
        running = null
        if (Python.isStarted()) {
            try {
                module().callAttr("stop", 5.0)
            } catch (_: Throwable) {
            }
        }
    }

    /** The user starts to speak: open the connection to the model now (no request, no data). Returns at once. */
    fun prepare() {
        if (running == null || !Python.isStarted()) return
        thread(name = "freefall-prepare", isDaemon = true) { runCatching { module().callAttr("prepare") } }
    }

    fun status(): JSONObject = try {
        JSONObject(module().callAttr("status").toString())
    } catch (e: Throwable) {
        JSONObject().put("status", "failed").put("error", "${e.javaClass.simpleName}: ${e.message}")
    }

    /** The brain's recent output (redacted by the brain's own redactor). */
    fun log(lines: Int = 300): String = try {
        module().callAttr("log_lines", lines).toString()
    } catch (e: Throwable) {
        "log unavailable: ${e.message}"
    }

    /** Diagnostics: import the brain and its dependencies. */
    fun checkImports(): String = try {
        module().callAttr("check_imports").toString()
    } catch (e: Throwable) {
        "FAIL python: ${e.javaClass.simpleName}: ${e.message}"
    }

    private fun explain(error: String): String = when {
        error.contains("base URL", ignoreCase = true) -> "The Custom server address was refused: $error"
        error.isBlank() -> "The brain stopped. See Diagnostics for its log."
        else -> "The brain stopped: $error"
    }

    companion object {
        fun listening(port: Int): Boolean = try {
            Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 300); true }
        } catch (_: Exception) {
            false
        }

        /** `want`, or the next free port of the ten after it (as the Mac app). */
        fun freePort(want: Int): Int {
            for (p in want..want + 10) {
                try {
                    ServerSocket().use { s ->
                        s.reuseAddress = true
                        s.bind(InetSocketAddress("127.0.0.1", p))
                    }
                    return p
                } catch (_: Exception) {
                }
            }
            throw IllegalStateException("Port $want and the next 10 are used by other apps, so the brain could not start. " +
                "Set another port in Settings.")
        }
    }
}
