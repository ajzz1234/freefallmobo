package dev.freefall.android.agent

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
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

    val recognizerAvailable: Boolean get() = SpeechRecognizer.isRecognitionAvailable(ctx)

    /** Stream the microphone to `sink` in ~100 ms chunks until [stopMic]. */
    @SuppressLint("MissingPermission")
    fun startMic(sink: (ByteArray) -> Unit): Boolean {
        if (!micAllowed() || recording.get()) return false
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val r = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(min, CHUNK * 4))
        } catch (e: Exception) {
            return false
        }
        if (r.state != AudioRecord.STATE_INITIALIZED) {
            r.release(); return false
        }
        record = r
        recording.set(true)
        r.startRecording()
        Thread({
            val buf = ByteArray(CHUNK)
            while (recording.get()) {
                val n = r.read(buf, 0, buf.size)
                if (n > 0) sink(buf.copyOf(n))
            }
            try { r.stop() } catch (_: Exception) {}
            r.release()
        }, "freefall-mic").start()
        return true
    }

    fun stopMic() {
        recording.set(false)
        record = null
    }

    val micOn: Boolean get() = recording.get()

    /** The phone's recognizer: one utterance, `done(text)` with the best result (null = nothing heard). */
    fun listenOnPhone(language: String, partial: (String) -> Unit, done: (String?, String?) -> Unit) = main.post {
        recognizer?.destroy()
        val r = SpeechRecognizer.createSpeechRecognizer(ctx)
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onPartialResults(partialResults: Bundle?) {
                partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let(partial)
            }
            override fun onResults(results: Bundle?) {
                done(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull(), null)
            }
            override fun onError(error: Int) {
                val why = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> null
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Freefall may not use the microphone."
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "The phone's speech recognizer needs the network."
                    else -> "The phone's speech recognizer failed (error $error)."
                }
                done(null, why)
            }
        })
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        if (language.isNotEmpty()) i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
        r.startListening(i)
    }

    fun stopListening() = main.post { recognizer?.stopListening() }

    /** Live's voice: PCM16 24 kHz mono, played in order. */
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
                .setBufferSizeInBytes(maxOf(min, RATE))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            track = t
            t.play()
            while (true) {
                val chunk = playQueue.poll(1500, java.util.concurrent.TimeUnit.MILLISECONDS) ?: break
                t.write(chunk, 0, chunk.size)
            }
            try { t.stop() } catch (_: Exception) {}
            t.release()
            track = null
        }, "freefall-voice-out").apply { start() }
    }

    /** Stop Live's voice now (the user interrupted). */
    fun stopPlaying() {
        playQueue.clear()
        try { track?.pause(); track?.flush() } catch (_: Exception) {}
    }

    fun speak(text: String) = main.post {
        val t = tts
        if (t == null) {
            tts = TextToSpeech(ctx) { status ->
                ttsReady = status == TextToSpeech.SUCCESS
                if (ttsReady) tts?.speak(text, TextToSpeech.QUEUE_ADD, null, "say")
            }
            return@post
        }
        if (ttsReady) t.speak(text, TextToSpeech.QUEUE_ADD, null, "say")
    }

    fun stopSpeaking() = main.post { tts?.stop() }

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
