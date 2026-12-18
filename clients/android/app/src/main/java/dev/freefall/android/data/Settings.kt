package dev.freefall.android.data

import android.content.Context
import android.content.SharedPreferences
import dev.freefall.android.core.Mode

/** Plain settings (never keys: those live in [Secrets]). */
class Settings(context: Context) {
    private val p: SharedPreferences = context.getSharedPreferences("freefall", Context.MODE_PRIVATE)

    private fun str(k: String, d: String) = p.getString(k, d) ?: d
    private fun put(k: String, v: String?) = p.edit().putString(k, v).apply()
    private fun putB(k: String, v: Boolean) = p.edit().putBoolean(k, v).apply()

    var onboarded: Boolean
        get() = p.getBoolean("onboarded", false)
        set(v) = putB("onboarded", v)

    var provider: String
        get() = str("provider", "Demo")
        set(v) = put("provider", v)

    /** The model per provider (empty = the provider's default). */
    fun model(provider: String): String = str("model.$provider", "")
    fun setModel(provider: String, v: String) = put("model.$provider", v.trim())

    /** Custom provider: the server address, e.g. https://my-pc.tailnet:11434/v1 */
    var customUrl: String
        get() = str("customUrl", "")
        set(v) = put("customUrl", v.trim())

    /** Allow http:// to a non-loopback Custom server (keys and screenshots unencrypted). */
    var allowCleartext: Boolean
        get() = p.getBoolean("allowCleartext", false)
        set(v) = putB("allowCleartext", v)

    var mode: Mode
        get() = Mode.of(str("mode", Mode.DRY_RUN.wire)) ?: Mode.DRY_RUN
        set(v) = put("mode", v.wire)

    /** The user said yes to Drive (the agent uses the whole phone). */
    var driveConsent: Boolean
        get() = p.getBoolean("driveConsent", false)
        set(v) = putB("driveConsent", v)

    /** Private mode: the one app Freefall sees and acts in (package), or empty. */
    var privatePackage: String
        get() = str("privatePackage", "")
        set(v) = put("privatePackage", v)
    var privateName: String
        get() = str("privateName", "")
        set(v) = put("privateName", v)

    var confirmations: Boolean
        get() = p.getBoolean("confirmations", true)
        set(v) = putB("confirmations", v)
    var appNotes: Boolean
        get() = p.getBoolean("appNotes", true)
        set(v) = putB("appNotes", v)
    var draw: Boolean
        get() = p.getBoolean("draw", true)
        set(v) = putB("draw", v)
    /** Speak replies aloud (say lines and Live). */
    var speak: Boolean
        get() = p.getBoolean("speak", false)
        set(v) = putB("speak", v)
    /** The mic keeps listening after each command until it is tapped again (hands-free). */
    var keepListening: Boolean
        get() = p.getBoolean("keepListening", true)
        set(v) = putB("keepListening", v)

    var liveProvider: String
        get() = str("liveProvider", Providers.live.first().first)
        set(v) = put("liveProvider", v)

    /**
     * Push to talk: "auto" (the brain's speech-to-text with an OpenAI key, else
     * the phone's recognizer), "phone" (always the phone's), "brain".
     */
    var speech: String
        get() = str("speech", "auto")
        set(v) = put("speech", v)

    /** Speech language (ISO 639-1), "" = automatic. */
    var language: String
        get() = str("language", "")
        set(v) = put("language", v)

    /** Width of the frames sent to the model, in pixels. */
    var frameWidth: Int
        get() = p.getInt("frameWidth", 720)
        set(v) = p.edit().putInt("frameWidth", v.coerceIn(360, 1440)).apply()

    var port: Int
        get() = p.getInt("port", 8765)
        set(v) = p.edit().putInt("port", v).apply()

    /** Volume down twice stops the agent (Esc twice on a computer). */
    var volumeStop: Boolean
        get() = p.getBoolean("volumeStop", true)
        set(v) = putB("volumeStop", v)

    /** The floating bubble with the mic and Stop. */
    var bubble: Boolean
        get() = p.getBoolean("bubble", true)
        set(v) = putB("bubble", v)

    /** The user's notes for the model ("memory.set"). */
    var memory: String
        get() = str("memory", "")
        set(v) = put("memory", v.take(2000))

    /** Saved routines (JSON array as the brain's routines.set takes). */
    var routines: String
        get() = str("routines", "[]")
        set(v) = put("routines", v)

    /** Recent requests (newest first), as a JSON array of strings. */
    var history: String
        get() = str("history", "[]")
        set(v) = put("history", v)
}
