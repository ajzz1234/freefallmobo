package dev.freefall.android.agent

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The microphone and the speaker (app/Sources/FreefallClient/Audio.swift and
 * Speech.swift): push to talk as PCM16 24 kHz mono to the brain's
 * speech-to-text, or the phone's own recognizer; Live's voice out; spoken
 * replies with the phone's text-to-speech.
 */
class Voice(private val ctx: Context) {
    private val main = Handler(Looper.getMainLooper())
    private var record: AudioRecord? = null
    private val recording = AtomicBoolean(false)
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var track: AudioTrack? = null
    private val playQueue = LinkedBlockingQueue<ByteArray>()
    private var player: Thread? = null

    fun micAllowed() = ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /**
     * Stream the microphone to `sink` in ~100 ms chunks until [stopMic].
     * `live`: a conversation with a voice model. The mic then uses the phone's
     * echo canceller (VOICE_COMMUNICATION), and while the model's own voice is
     * playing it sends silence instead, so the model never hears itself and
     * cuts its answer off (tap Stop or the mic to interrupt it).
     */
    @SuppressLint("MissingPermission")
    fun startMic(live: Boolean = false, sink: (ByteArray) -> Unit): Boolean {
        if (!micAllowed() || recording.get()) return false
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val source = if (live) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.VOICE_RECOGNITION
        val r = try {
            AudioRecord(source, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, CHUNK * 4))
        } catch (e: Exception) {
            return false
        }
        if (r.state != AudioRecord.STATE_INITIALIZED) {
            r.release(); return false
        }
        val effects = mutableListOf<android.media.audiofx.AudioEffect>()
        if (live) {
            try {
                if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(r.audioSessionId)?.let { it.enabled = true; effects += it }
                if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(r.audioSessionId)?.let { it.enabled = true; effects += it }
            } catch (_: Exception) {
            }
        }
        record = r
        recording.set(true)
        r.startRecording()
        Thread({
            val buf = ByteArray(CHUNK)
            while (recording.get()) {
                val n = r.read(buf, 0, buf.size)
                if (n > 0) sink(if (live && voicePlaying()) ByteArray(n) else buf.copyOf(n))
            }
            try { r.stop() } catch (_: Exception) {}
            effects.forEach { try { it.release() } catch (_: Exception) {} }
            r.release()
        }, "freefall-mic").start()
        return true
    }

    fun stopMic() {
        recording.set(false)
        record = null
    }

    val micOn: Boolean get() = recording.get()

    /**
     * The ways this phone can recognize speech, best first: the system default,
     * the on-device recognizer (Android 12+), then every recognition service
     * installed (Google, Samsung...). Some phones' default answers with
     * ERROR_SERVER_DISCONNECTED (11) or BUSY at once; the next one is tried then.
     */
    private class Way(val name: String, val make: () -> SpeechRecognizer)

    private fun ways(): List<Way> {
        val out = mutableListOf<Way>()
        if (SpeechRecognizer.isRecognitionAvailable(ctx)) out += Way("default") { SpeechRecognizer.createSpeechRecognizer(ctx) }
        if (Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)) {
            out += Way("on-device") { SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx) }
        }
        val services = try {
            ctx.packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
        } catch (_: Exception) {
            emptyList()
        }
        for (ri in services) {
            val c = ComponentName(ri.serviceInfo.packageName, ri.serviceInfo.name)
            out += Way(c.flattenToShortString()) { SpeechRecognizer.createSpeechRecognizer(ctx, c) }
        }
        return out
    }

    val recognizerAvailable: Boolean get() = ways().isNotEmpty()

    fun recognizers(): List<String> = ways().map { it.name }

    /** The way that last worked, tried first next time. */
    private var goodWay: String? = null
    private var listenId = 0

    /**
     * The phone's recognizer: one utterance, `done(text, problem)` with the best
     * result (text null and problem null = nothing heard). It ends by itself
     * after a pause; [stopListening] ends it sooner. `log` gets each attempt.
     */
    fun listenOnPhone(
        language: String, partial: (String) -> Unit, log: (String) -> Unit = {}, done: (String?, String?) -> Unit,
    ) = main.post {
        val all = ways()
        if (all.isEmpty()) {
            done(null, "This phone has no speech recognizer. Install Google's \"Speech Recognition & Synthesis\" app, or pick Brain in Settings > Voice.")
            return@post
        }
        val order = all.sortedBy { if (it.name == goodWay) 0 else 1 }
        val id = ++listenId
        attempt(id, order, 0, language, withLanguage = language.isNotEmpty(), failures = mutableListOf(), partial, log, done)
    }

    private fun attempt(
        id: Int, order: List<Way>, i: Int, language: String, withLanguage: Boolean, failures: MutableList<String>,
        partial: (String) -> Unit, log: (String) -> Unit, done: (String?, String?) -> Unit, again: Boolean = false,
    ) {
        if (id != listenId) return
        recognizer?.let { try { it.destroy() } catch (_: Exception) {} }
        recognizer = null
        if (i >= order.size) {
            done(null, "The phone's speech recognizer failed (${failures.joinToString(", ")}). " +
                "Try again, or pick Brain in Settings > Voice with an OpenAI or Gemini key.")
            return
        }
        val way = order[i]
        val r = try {
            way.make()
        } catch (e: Exception) {
            failures += "${way.name}: ${e.javaClass.simpleName}"
            log("speech: ${way.name} could not start (${e.javaClass.simpleName})")
            attempt(id, order, i + 1, language, language.isNotEmpty(), failures, partial, log, done)
            return
        }
        recognizer = r
        var heard = false
        var finished = false
        log("speech: listening with ${way.name}${if (withLanguage) " ($language)" else ""}")
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() { heard = true }
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onPartialResults(partialResults: Bundle?) {
                partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    ?.takeIf { it.isNotBlank() }?.let { heard = true; partial(it) }
            }
            override fun onResults(results: Bundle?) {
                if (finished || id != listenId) return
                finished = true
                goodWay = way.name
                done(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull(), null)
            }
            override fun onError(error: Int) {
                if (finished || id != listenId) return
                finished = true
                log("speech: ${way.name} error $error (${errorName(error)})")
                when {
                    error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                        goodWay = way.name
                        done(null, null)
                    }
                    error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                        done(null, "Freefall may not use the microphone: allow it in Settings > Apps > Freefall > Permissions.")
                    // The language is not installed for this recognizer: the same one, in the phone's language.
                    withLanguage && (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                        error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE) -> main.postDelayed({
                        attempt(id, order, i, language, false, failures, partial, log, done)
                    }, 150)
                    // Its service was still closing the last session: the same recognizer, once
                    // more after a moment. Going to the next one instead made hands-free
                    // bounce between them, a second or more deaf each time.
                    !heard && !again && (error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED ||
                        error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_CLIENT) ->
                        main.postDelayed({
                            attempt(id, order, i, language, withLanguage, failures, partial, log, done, again = true)
                        }, 300)
                    // Speech already started: another recognizer cannot hear it again.
                    heard -> done(null, "The phone's speech recognizer stopped (${errorName(error)}). Say it again.")
                    else -> {
                        failures += "${way.name}: ${errorName(error)}"
                        main.postDelayed({
                            attempt(id, order, i + 1, language, language.isNotEmpty(), failures, partial, log, done)
                        }, 250)
                    }
                }
            }
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.packageName)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        if (withLanguage) intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, java.util.Locale.forLanguageTag(language).toLanguageTag())
        try {
            r.startListening(intent)
        } catch (e: Exception) {
            finished = true
            failures += "${way.name}: ${e.javaClass.simpleName}"
            attempt(id, order, i + 1, language, language.isNotEmpty(), failures, partial, log, done)
        }
    }

    /** End the current utterance now (it is still recognized). */
    fun stopListening() = main.post { recognizer?.stopListening() }

    /** Drop the current utterance. */
    fun cancelListening() = main.post {
        listenId++
        recognizer?.let { try { it.cancel(); it.destroy() } catch (_: Exception) {} }
        recognizer = null
    }

    private fun errorName(e: Int) = when (e) {
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "network timeout"
        SpeechRecognizer.ERROR_NETWORK -> "no network"
        SpeechRecognizer.ERROR_AUDIO -> "microphone busy or failed"
        SpeechRecognizer.ERROR_SERVER -> "recognizer server error"
        SpeechRecognizer.ERROR_CLIENT -> "client error"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "no speech"
        SpeechRecognizer.ERROR_NO_MATCH -> "no match"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "busy"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "no microphone permission"
        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "too many requests"
        SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "recognizer disconnected"
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "language not supported"
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "language not installed"
        SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT -> "cannot check support"
        else -> "error $e"
    } + " [$e]"

    /** Frames written to the voice track, to know when it has played them all. */
    @Volatile private var framesWritten = 0L

    /** Live's voice is still coming out of the speaker. */
    fun voicePlaying(): Boolean {
        val t = track ?: return playQueue.isNotEmpty()
        val head = try { t.playbackHeadPosition.toLong() and 0xFFFFFFFFL } catch (_: Exception) { return false }
        return playQueue.isNotEmpty() || framesWritten - head > RATE / 20 // more than 50 ms still to play
    }

    /** Live's voice: PCM16 24 kHz mono, played in order, with 1 s of buffer against network gaps. */
    fun play(pcm: ByteArray) {
        playQueue.offer(pcm)
        if (player?.isAlive == true) return
        player = Thread({
            val min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val t = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(maxOf(min, RATE * 2)) // 1 s
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            framesWritten = 0
            track = t
            // Start once ~200 ms are queued (or the first chunk waited 200 ms), so it does not stutter at once.
            val waitUntil = System.currentTimeMillis() + 200
            while (playQueue.sumOf { it.size } < RATE * 2 / 5 && System.currentTimeMillis() < waitUntil) Thread.sleep(20)
            t.play()
            while (true) {
                val chunk = playQueue.poll(1500, java.util.concurrent.TimeUnit.MILLISECONDS) ?: break
                if (t.playState != AudioTrack.PLAYSTATE_PLAYING) t.play() // after stopPlaying
                val n = t.write(chunk, 0, chunk.size)
                if (n > 0) framesWritten += n / 2
            }
            // Let the buffer play out before releasing it.
            val end = System.currentTimeMillis() + 1500
            while (voicePlaying() && System.currentTimeMillis() < end) Thread.sleep(30)
            try { t.stop() } catch (_: Exception) {}
            t.release()
            track = null
        }, "freefall-voice-out").apply { start() }
    }

    /** Stop Live's voice now (the user interrupted). The next answer plays again. */
    fun stopPlaying() {
        playQueue.clear()
        val t = track ?: return
        try {
            t.pause(); t.flush()
            framesWritten = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        } catch (_: Exception) {
        }
    }

    /** Replies that came while the phone's text-to-speech was still starting. */
    private val pendingSpeech = mutableListOf<String>()
    /** A reply was just handed to text-to-speech, which takes a moment to start talking. */
    @Volatile private var speakGraceUntil = 0L

    /** Freefall's own voice is (about to be) playing: hands-free listening waits, so it never hears itself. */
    val speakingNow: Boolean
        get() = System.currentTimeMillis() < speakGraceUntil || voicePlaying() ||
            try { tts?.isSpeaking == true } catch (_: Exception) { false }

    fun speak(text: String) {
        speakGraceUntil = System.currentTimeMillis() + 1200
        speakOnMain(text)
    }

    private fun speakOnMain(text: String) = main.post {
        val t = tts
        if (t == null) {
            pendingSpeech += text
            tts = TextToSpeech(ctx) { status ->
                ttsReady = status == TextToSpeech.SUCCESS
                val engine = tts
                if (ttsReady && engine != null) {
                    engine.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    pendingSpeech.forEach { engine.speak(it, TextToSpeech.QUEUE_ADD, null, "say${it.hashCode()}") }
                }
                pendingSpeech.clear()
            }
            return@post
        }
        if (ttsReady) t.speak(text, TextToSpeech.QUEUE_ADD, null, "say${text.hashCode()}")
        else pendingSpeech += text
    }

    fun stopSpeaking() = main.post { pendingSpeech.clear(); tts?.stop() }

    fun close() {
        stopMic()
        stopPlaying()
        main.post {
            recognizer?.destroy(); recognizer = null
            tts?.shutdown(); tts = null
        }
    }

    companion object {
        const val RATE = 24_000
        /** 100 ms of PCM16 mono at 24 kHz. */
        const val CHUNK = RATE / 10 * 2
    }
}
