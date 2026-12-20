package inc.`fun`.joyride.skydive

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID
import kotlin.math.sqrt

/**
 * Owns single-microphone capture and TTS for an active Jarvis session:
 * - Raw 16kHz WAV capture with AGC/NoiseSuppressor and steady single-open VAD ([recordAudioCommand])
 * - Multilingual SpeechRecognizer listening ([listen])
 * - Zero-flicker "Jarvis" barge-in monitor via [SteadyWakeDetector] ([startWakeMonitor] / [pauseWakeMonitor])
 * - Pauses wake monitoring while TTS is speaking or user command mic is open.
 */
internal class VoiceController(private val context: Context) : AutoCloseable {
    sealed class ListenResult {
        data class Text(val value: String) : ListenResult()
        data object NoMatch : ListenResult()
        data class Unavailable(val reason: String) : ListenResult()
    }

    sealed class AudioResult {
        data class Clip(val wavBytes: ByteArray) : AudioResult()
        data object NoSpeech : AudioResult()
        data class Unavailable(val reason: String) : AudioResult()
    }

    private enum class Mode { IDLE, COMMAND, AUDIO_VAD, WAKE_MONITOR }

    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ttsReady = CompletableDeferred<Boolean>()
    private var defaultTtsLocale: Locale = Locale.getDefault()
    private var commandRecognizer: SpeechRecognizer? = null
    @Volatile
    private var wakeDetector: SteadyWakeDetector? = null
    @Volatile
    private var lastMicReleaseAtMs = 0L

    @Volatile
    private var mode = Mode.IDLE
    private var activeListen: CompletableDeferred<ListenResult>? = null
    private var partialListenCallback: ((String) -> Unit)? = null
    private var activeSpeak: CompletableDeferred<Unit>? = null
    private var wakeCallback: ((String) -> Unit)? = null
    @Volatile
    private var wakeMonitorEnabled = false
    private var currentLanguageTag = ""
    @Volatile
    private var ttsSpeaking = false

    @Volatile
    private var recordingCancelled = false

    @Volatile
    private var closed = false

    fun initTts() {
        main.post {
            if (closed || tts != null) return@post
            tts = TextToSpeech(context.applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    defaultTtsLocale = Locale.getDefault()
                    tts?.language = defaultTtsLocale
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {}
                        override fun onDone(utteranceId: String?) { onTtsFinished() }
                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) { onTtsFinished() }
                        override fun onError(utteranceId: String?, errorCode: Int) { onTtsFinished() }
                    })
                    ttsReady.complete(true)
                } else {
                    ttsReady.complete(false)
                }
            }
        }
    }

    private fun onTtsFinished() {
        main.post {
            ttsSpeaking = false
            activeSpeak?.complete(Unit)
            if (!closed && wakeMonitorEnabled && mode == Mode.WAKE_MONITOR) {
                startSteadyWakeDetector()
            }
        }
    }

    suspend fun speak(text: String, languageTag: String = "") {
        if (closed || text.isBlank()) return
        val ready = withTimeoutOrNull(2500L) { ttsReady.await() } ?: false
        if (!ready || closed) return
        val done = CompletableDeferred<Unit>()
        main.post {
            if (closed) {
                done.complete(Unit)
                return@post
            }
            ttsSpeaking = true
            if (mode == Mode.WAKE_MONITOR) {
                stopSteadyWakeDetector()
            }
            activeSpeak?.complete(Unit)
            activeSpeak = done
            val engine = tts
            if (engine != null) {
                val targetLocale = languageTag.trim().takeIf { it.isNotEmpty() }
                    ?.let { Locale.forLanguageTag(it) }
                if (targetLocale != null && engine.isLanguageAvailable(targetLocale) >= TextToSpeech.LANG_AVAILABLE) {
                    engine.language = targetLocale
                } else {
                    engine.language = defaultTtsLocale
                }
            }
            val id = UUID.randomUUID().toString()
            val queued = engine?.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
            if (queued != TextToSpeech.SUCCESS) {
                ttsSpeaking = false
                done.complete(Unit)
            }
        }
        withTimeoutOrNull(14_000L) { done.await() }
        main.post {
            ttsSpeaking = false
            if (!closed && wakeMonitorEnabled && mode == Mode.WAKE_MONITOR) {
                startSteadyWakeDetector()
            }
        }
    }

    fun startWakeMonitor(languageTag: String = "", onWake: (command: String) -> Unit) {
        main.post {
            if (closed) return@post
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return@post
            currentLanguageTag = languageTag.trim()
            wakeCallback = onWake
            wakeMonitorEnabled = true
            if (mode != Mode.COMMAND && mode != Mode.AUDIO_VAD && !ttsSpeaking) {
                mode = Mode.WAKE_MONITOR
                startSteadyWakeDetector()
            }
        }
    }

    fun pauseWakeMonitor() {
        wakeMonitorEnabled = false
        val d = wakeDetector
        wakeDetector = null
        if (mode == Mode.WAKE_MONITOR) mode = Mode.IDLE
        if (d != null) {
            d.stop()
            lastMicReleaseAtMs = SystemClock.elapsedRealtime()
        }
    }

    private fun startSteadyWakeDetector() {
        if (closed || !wakeMonitorEnabled || mode != Mode.WAKE_MONITOR || ttsSpeaking) return
        if (wakeDetector == null) {
            wakeDetector = SteadyWakeDetector(
                context = context.applicationContext,
                languageTag = { currentLanguageTag },
                onWake = { match ->
                    main.post {
                        if (!closed && mode == Mode.WAKE_MONITOR) {
                            wakeMonitorEnabled = false
                            mode = Mode.IDLE
                            wakeCallback?.invoke(match.command)
                        }
                    }
                },
            )
        }
        wakeDetector?.start()
    }

    private fun stopSteadyWakeDetector() {
        wakeDetector?.stop()
        wakeDetector = null
        lastMicReleaseAtMs = SystemClock.elapsedRealtime()
    }

    /**
     * Keeps a single steady AudioRecord open up to 18s while waiting for speech so the mic
     * indicator never flickers off/on between short retry windows.
     */
    suspend fun recordAudioCommand(
        onSpeechStarted: (() -> Unit)? = null,
        onStillWaiting: (() -> Unit)? = null,
    ): AudioResult {
        if (closed) return AudioResult.Unavailable("Session ended")
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return AudioResult.Unavailable("Allow microphone permission to use voice.")
        }

        val readyToRecord = CompletableDeferred<Unit>()
        wakeMonitorEnabled = false
        stopSteadyWakeDetector()
        main.post {
            recordingCancelled = false
            destroyCommandRecognizer()
            mode = Mode.AUDIO_VAD
            readyToRecord.complete(Unit)
        }
        readyToRecord.await()

        val result = withContext(Dispatchers.IO) {
            waitForMicHalRelease()
            captureWavWithVad(onSpeechStarted, onStillWaiting)
        }

        main.post {
            lastMicReleaseAtMs = SystemClock.elapsedRealtime()
            if (mode == Mode.AUDIO_VAD) {
                mode = Mode.IDLE
            }
        }
        return result
    }

    private fun waitForMicHalRelease() {
        val wakeElapsed = WakeWordService.msSinceMicRelease()
        val localElapsed = if (lastMicReleaseAtMs == 0L) Long.MAX_VALUE
        else (SystemClock.elapsedRealtime() - lastMicReleaseAtMs).coerceAtLeast(0L)
        val minElapsed = minOf(wakeElapsed, localElapsed)
        if (minElapsed < MIC_HAL_SETTLE_MS) {
            runCatching { Thread.sleep(MIC_HAL_SETTLE_MS - minElapsed) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun captureWavWithVad(
        onSpeechStarted: (() -> Unit)?,
        onStillWaiting: (() -> Unit)?,
    ): AudioResult {
        val sampleRate = 16_000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) return AudioResult.Unavailable("Audio recorder unavailable")
        val bufferSize = maxOf(minBuf * 2, sampleRate * 2)

        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )
        var recorder: AudioRecord? = null
        for (attempt in 0 until 3) {
            if (closed || recordingCancelled) break
            for (src in sources) {
                val candidate = runCatching {
                    AudioRecord(
                        src,
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufferSize,
                    ).takeIf { it.state == AudioRecord.STATE_INITIALIZED }
                }.getOrNull() ?: continue

                runCatching { candidate.startRecording() }
                if (candidate.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    recorder = candidate
                    break
                }
                runCatching { candidate.stop() }
                runCatching { candidate.release() }
            }
            if (recorder != null) break
            runCatching { Thread.sleep(220L) }
        }
        val activeRecorder = recorder ?: return AudioResult.Unavailable("Microphone busy")

        val noiseSuppressor = runCatching {
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(activeRecorder.audioSessionId)?.apply { enabled = true } else null
        }.getOrNull()
        val agc = runCatching {
            if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(activeRecorder.audioSessionId)?.apply { enabled = true } else null
        }.getOrNull()

        val chunkSamples = sampleRate / 50 // 20 ms = 320 samples
        val chunk = ShortArray(chunkSamples)
        val pcmOut = ByteArrayOutputStream(sampleRate * 4)
        val preRoll = ArrayDeque<ByteArray>(16)

        var noiseFloor = 85.0
        var calibrationFrames = 0
        var speechStarted = false
        var activeSpeechMs = 0L
        var silenceMs = 0L
        val startedAt = SystemClock.elapsedRealtime()
        var speechStartedAt = 0L
        var notifiedStillWaiting = false

        try {
            while (!closed && !recordingCancelled) {
                val now = SystemClock.elapsedRealtime()
                if (!speechStarted) {
                    val waitElapsed = now - startedAt
                    if (!notifiedStillWaiting && waitElapsed >= 8_500L) {
                        notifiedStillWaiting = true
                        onStillWaiting?.invoke()
                    }
                    if (waitElapsed > 18_000L) break
                } else if (now - speechStartedAt > 14_000L) {
                    break
                }

                val read = activeRecorder.read(chunk, 0, chunk.size)
                if (read <= 0) {
                    if (read < 0) break
                    continue
                }

                var sumSq = 0.0
                for (i in 0 until read) {
                    val s = chunk[i].toDouble()
                    sumSq += s * s
                }
                val rms = sqrt(sumSq / read)
                val bytes = shortsToLittleEndian(chunk, read)

                if (!speechStarted) {
                    val cappedSample = minOf(rms, 260.0)
                    if (calibrationFrames < 6) {
                        noiseFloor = (noiseFloor * calibrationFrames + cappedSample) / (calibrationFrames + 1)
                        calibrationFrames++
                    } else {
                        noiseFloor = noiseFloor * 0.96 + minOf(rms, noiseFloor * 1.6) * 0.04
                    }
                    val threshold = maxOf(140.0, noiseFloor * 2.0)
                    preRoll.addLast(bytes)
                    if (preRoll.size > 15) preRoll.removeFirst()

                    if (rms > threshold && calibrationFrames >= 3) {
                        speechStarted = true
                        speechStartedAt = now
                        activeSpeechMs = 20L
                        silenceMs = 0L
                        while (preRoll.isNotEmpty()) {
                            pcmOut.write(preRoll.removeFirst())
                        }
                        onSpeechStarted?.invoke()
                    }
                } else {
                    pcmOut.write(bytes)
                    val holdThreshold = maxOf(110.0, noiseFloor * 1.5)
                    if (rms > holdThreshold) {
                        activeSpeechMs += 20L
                        silenceMs = 0L
                    } else {
                        silenceMs += 20L
                        if (silenceMs >= 750L) break
                    }
                }
            }
        } finally {
            runCatching { noiseSuppressor?.release() }
            runCatching { agc?.release() }
            runCatching { activeRecorder.stop() }
            runCatching { activeRecorder.release() }
        }

        if (!speechStarted || activeSpeechMs < 140L || pcmOut.size() < sampleRate / 3) {
            return AudioResult.NoSpeech
        }
        return AudioResult.Clip(wrapWav(pcmOut.toByteArray(), sampleRate))
    }

    suspend fun listen(languageTag: String = "", onPartial: ((String) -> Unit)? = null): ListenResult {
        if (closed) return ListenResult.Unavailable("Session ended")
        val result = CompletableDeferred<ListenResult>()
        main.post {
            if (closed) {
                result.complete(ListenResult.Unavailable("Session ended"))
                return@post
            }
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                result.complete(ListenResult.Unavailable("Allow microphone permission to use voice."))
                return@post
            }
            if (!isSpeechAvailable()) {
                result.complete(ListenResult.Unavailable("Speech recognition is unavailable on this device. Enter a task on Home instead."))
                return@post
            }

            currentLanguageTag = languageTag.trim()
            wakeMonitorEnabled = false
            stopSteadyWakeDetector()
            destroyCommandRecognizer()
            activeListen?.complete(ListenResult.NoMatch)
            activeListen = result
            partialListenCallback = onPartial
            mode = Mode.COMMAND

            val waitMs = maxOf(0L, MIC_HAL_SETTLE_MS - WakeWordService.msSinceMicRelease())
            val launchListen = Runnable {
                if (closed || mode != Mode.COMMAND || activeListen !== result) return@Runnable
                val sr = createCommandRecognizer()
                commandRecognizer = sr
                sr.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}

                    override fun onPartialResults(partialResults: Bundle?) {
                        if (mode != Mode.COMMAND) return
                        val partial = extractFirst(partialResults)
                        if (partial.isNotEmpty()) partialListenCallback?.invoke(partial)
                    }

                    override fun onResults(results: Bundle?) {
                        if (mode != Mode.COMMAND) return
                        val spoken = extractFirst(results)
                        finishCommandListen(
                            if (spoken.isEmpty()) ListenResult.NoMatch else ListenResult.Text(spoken),
                        )
                    }

                    override fun onError(error: Int) {
                        if (mode != Mode.COMMAND) return
                        val out = when (error) {
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                                ListenResult.Unavailable("Allow microphone permission to use voice.")
                            else -> ListenResult.NoMatch
                        }
                        finishCommandListen(out)
                    }
                })

                runCatching { sr.startListening(buildCommandIntent(currentLanguageTag)) }.onFailure {
                    finishCommandListen(ListenResult.Unavailable("Could not start speech recognizer."))
                }
            }
            if (waitMs > 0L) main.postDelayed(launchListen, waitMs) else launchListen.run()
        }
        return withTimeoutOrNull(25_000L) { result.await() } ?: ListenResult.NoMatch.also {
            main.post {
                if (mode == Mode.COMMAND && activeListen === result) {
                    finishCommandListen(ListenResult.NoMatch)
                }
            }
        }
    }

    private fun finishCommandListen(outcome: ListenResult) {
        partialListenCallback = null
        val target = activeListen
        activeListen = null
        destroyCommandRecognizer()
        mode = Mode.IDLE
        target?.complete(outcome)
    }

    private fun isSpeechAvailable(): Boolean =
        SpeechRecognizer.isRecognitionAvailable(context) ||
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

    private fun createCommandRecognizer(): SpeechRecognizer {
        val app = context.applicationContext
        return if (SpeechRecognizer.isRecognitionAvailable(app)) {
            SpeechRecognizer.createSpeechRecognizer(app)
        } else {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(app)
        }
    }

    private fun buildCommandIntent(languageTag: String): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, arrayListOf("Jarvis", "Hey Jarvis"))
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 3500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2800L)
            if (languageTag.isNotBlank()) {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
            } else if (Build.VERSION.SDK_INT >= 34) {
                putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION, true)
                putExtra(
                    RecognizerIntent.EXTRA_ENABLE_LANGUAGE_SWITCH,
                    RecognizerIntent.LANGUAGE_SWITCH_BALANCED,
                )
            }
        }

    private fun extractFirst(bundle: Bundle?): String =
        bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull()?.trim().orEmpty()

    private fun destroyCommandRecognizer() {
        val hadRec = commandRecognizer != null
        runCatching { commandRecognizer?.cancel() }
        runCatching { commandRecognizer?.destroy() }
        commandRecognizer = null
        if (hadRec) {
            lastMicReleaseAtMs = SystemClock.elapsedRealtime()
        }
    }

    override fun close() {
        closed = true
        recordingCancelled = true
        wakeMonitorEnabled = false
        mode = Mode.IDLE
        wakeDetector?.stop()
        wakeDetector = null
        activeListen?.complete(ListenResult.NoMatch)
        activeSpeak?.complete(Unit)
        main.post {
            stopSteadyWakeDetector()
            destroyCommandRecognizer()
            runCatching { tts?.stop() }
            runCatching { tts?.shutdown() }
            tts = null
        }
    }

    companion object {
        private const val MIC_HAL_SETTLE_MS = 140L

        internal fun shortsToLittleEndian(samples: ShortArray, count: Int): ByteArray {
            val out = ByteArray(count * 2)
            for (i in 0 until count) {
                val v = samples[i].toInt()
                out[i * 2] = (v and 0xff).toByte()
                out[i * 2 + 1] = ((v ushr 8) and 0xff).toByte()
            }
            return out
        }

        internal fun wrapWav(pcmBytes: ByteArray, sampleRate: Int = 16_000): ByteArray {
            val totalAudioLen = pcmBytes.size
            val totalDataLen = totalAudioLen + 36
            val byteRate = sampleRate * 2
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put('R'.code.toByte()); put('I'.code.toByte()); put('F'.code.toByte()); put('F'.code.toByte())
                putInt(totalDataLen)
                put('W'.code.toByte()); put('A'.code.toByte()); put('V'.code.toByte()); put('E'.code.toByte())
                put('f'.code.toByte()); put('m'.code.toByte()); put('t'.code.toByte()); put(' '.code.toByte())
                putInt(16) // PCM subchunk size
                putShort(1) // PCM format
                putShort(1) // mono
                putInt(sampleRate)
                putInt(byteRate)
                putShort(2) // block align
                putShort(16) // bits per sample
                put('d'.code.toByte()); put('a'.code.toByte()); put('t'.code.toByte()); put('a'.code.toByte())
                putInt(totalAudioLen)
            }.array()
            return header + pcmBytes
        }
    }
}
