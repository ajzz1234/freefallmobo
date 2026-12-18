package dev.freefall.android.core

import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** protocol/freefall-protocol.v1.json, as this client uses it. */
enum class Mode(val wire: String) {
    DRY_RUN("dry-run"), BACKGROUND("background"), DRIVE("drive"), GUIDE("guide");

    val postsNothing: Boolean get() = this == DRY_RUN || this == GUIDE

    companion object {
        fun of(s: String?): Mode? = entries.firstOrNull { it.wire == s }
    }
}

object Ev {
    const val SESSION_CREATE = "session.create"
    const val INPUT_TEXT_APPEND = "input.text.append"
    const val INPUT_AUDIO_END = "input.audio.end"
    const val COMMAND_RESULTS = "computer.command.results"
    const val INPUT_NACK = "computer.input.nack"
    const val TASK_ACTIVATE = "task.activate"
    const val TASK_DISMISS = "task.dismiss"
    const val TASK_FINISH = "task.finish"
    const val CONFIRM_REPLY = "confirm.reply"
    const val CLIENT_STATE = "client.state"
    const val FRAME_META = "media.frame.meta"
    const val LIVE_START = "live.start"
    const val LIVE_STOP = "live.stop"
    const val AX_RESULT = "ax.result"
    const val AX_ELEMENTS = "ax.elements"
    const val MEMORY_SET = "memory.set"
    const val ANSWER_INSERT = "answer.insert"
    const val DRAW_EVENT = "draw.event"
    const val ROUTINES_SET = "routines.set"

    const val SESSION_CREATED = "session.created"
    const val LABEL = "computer.label.updated"
    const val COMMANDS = "computer.commands"
    const val SAFETY_STARTED = "computer.safety.started"
    const val SAFETY_FINISHED = "computer.safety.finished"
    const val CONFIRM_REQUEST = "confirm.request"
    const val INK_DRAW = "ink.draw"
    const val SAY = "say"
    const val TASK_UPDATED = "task.updated"
    const val CLOCK_REPORT = "clock.report"
    const val ERROR = "error"
    const val LIVE_STATE = "live.state"
    const val LIVE_TRANSCRIPT = "live.transcript"
    const val LIVE_ACTIVITY = "live.activity"
    const val AX_QUERY = "ax.query"

    val CAPABILITIES = listOf("ax.query", "ax.elements", "live", "voice.out", "draw", "draw.visible", "routines")
}

object Envelope {
    fun encode(type: String, session: String?, ts: Double, id: Long, data: JSONObject): String =
        JSONObject()
            .put("type", type)
            .put("id", "a$id")
            .put("session", session ?: JSONObject.NULL)
            .put("ts", ts)
            .put("data", data)
            .toString()

    data class Incoming(val type: String, val data: JSONObject)

    fun decode(text: String): Incoming {
        val o = JSONObject(text)
        return Incoming(o.getString("type"), o.optJSONObject("data") ?: JSONObject())
    }
}

/** The 13-byte media header: kind u8, ts f64, seq u32, big endian. */
object Media {
    const val SCREEN_FRAME = 1
    const val AUDIO_IN = 2
    const val VOICE_OUT = 3
    const val HEADER = 13

    fun encode(kind: Int, ts: Double, seq: Long, payload: ByteArray): ByteArray {
        val b = ByteBuffer.allocate(HEADER + payload.size).order(ByteOrder.BIG_ENDIAN)
        b.put(kind.toByte()).putDouble(ts).putInt((seq and 0xFFFFFFFFL).toInt()).put(payload)
        return b.array()
    }

    data class Packet(val kind: Int, val ts: Double, val seq: Long, val payload: ByteArray)

    fun decode(bytes: ByteArray): Packet? {
        if (bytes.size < HEADER) return null
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val kind = b.get().toInt() and 0xFF
        val ts = b.double
        val seq = b.int.toLong() and 0xFFFFFFFFL
        return Packet(kind, ts, seq, bytes.copyOfRange(HEADER, bytes.size))
    }
}

/**
 * The owner proof (src/freefall/server/__init__.py): the app that starts the
 * brain hands it a fresh token; each side proves it holds it with
 * HMAC-SHA256(token, role + nonce). On a phone this matters: any app can
 * connect to 127.0.0.1, and the brain serves only this app.
 */
object Owner {
    const val APP = "freefall owner app\n"
    const val BRAIN = "freefall owner brain\n"
    private val rng = SecureRandom()

    fun randomHex(bytes: Int = 32): String {
        val b = ByteArray(bytes)
        rng.nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }

    fun proof(token: String, role: String, nonce: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(token.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal((role + nonce).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    fun matches(a: String?, b: String): Boolean {
        if (a == null || a.length != b.length) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].code xor b[i].code)
        return diff == 0
    }
}

fun JSONObject.optStringOrNull(key: String): String? =
    if (has(key) && !isNull(key)) optString(key) else null

fun jsonArrayOf(items: Iterable<Any?>): JSONArray = JSONArray().also { a -> items.forEach { a.put(it) } }
