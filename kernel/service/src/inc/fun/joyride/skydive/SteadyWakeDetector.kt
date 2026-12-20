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
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Zero-flicker wake-word listener: holds ONE steady 16 kHz AudioRecord stream with hardware
 * NoiseSuppressor + AGC and only opens a pipe to SpeechRecognizer when local VAD detects speech.
 * Because SpeechRecognizer reads from the ParcelFileDescriptor pipe (EXTRA_AUDIO_SOURCE) rather
 * than opening/closing the physical microphone every 2 seconds, Android's mic indicator stays steady.
 */
internal class SteadyWakeDetector(
    private val context: Context,
    private val languageTag: () -> String,
    private val onWake: (WakeWordParser.Match) -> Unit,
    private val onUnavailable: (String) -> Unit = {},
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val stopUtterance = AtomicBoolean(false)

    @Volatile
    private var worker: Thread? = null

    @Volatile
    private var recognizer: SpeechRecognizer? = null

    @Volatile
    private var recognizerIsOnDevice = false

    @Volatile
    private var preferOnDevice = false

    @Volatile
    private var pendingMatch: WakeWordParser.Match? = null

    @Volatile
    private var currentUtteranceStartedAt = 0L

    @Volatile
    private var pipeQuickErrors = 0

    private val lock = Any()

    private val settleRunnable = Runnable {
        val match = pendingMatch ?: return@Runnable
        pendingMatch = null
        dispatchWake(match)
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            running.set(false)
            onUnavailable("Microphone permission missing")
            return
        }
        val canStd = SpeechRecognizer.isRecognitionAvailable(context)
        val canOnDev = SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        if (!canStd && !canOnDev) {
            running.set(false)
            onUnavailable("Speech recognition unavailable")
            return
        }
        val t = Thread(::runAudioLoop, "Jarvis-SteadyWake").apply {
            isDaemon = true
            start()
        }
        worker = t
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        stopUtterance.set(true)
        main.removeCallbacksAndMessages(null)
        pendingMatch = null
        val t = worker
        worker = null
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(350L) }
        }
        postOrRunOnMain { destroyRecognizer() }
    }

    override fun close() = stop()

    @SuppressLint("MissingPermission")
    private fun runAudioLoop() {
        val waitElapsed = WakeWordService.msSinceMicRelease()
        if (waitElapsed < 220L) {
            runCatching { Thread.sleep(220L - waitElapsed) }
        }
        val recorder = openSteadyRecorder()
        if (recorder == null) {
            running.set(false)
            onUnavailable("Could not open microphone")
            return
        }

        val ns = runCatching {
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true } else null
        }.getOrNull()
        val agc = runCatching {
            if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(recorder.audioSessionId)?.apply { enabled = true } else null
        }.getOrNull()

        val sampleRate = 16_000
        val chunkSamples = sampleRate / 50 // 20ms = 320 samples = 640 bytes
        val samples = ShortArray(chunkSamples)
        val ringCount = 20 // 400ms pre-roll
        val ring = Array(ringCount) { ByteArray(chunkSamples * 2) }
        var ringHead = 0
        var ringFilled = 0

        var noiseFloor = 85.0
        var calibrationFrames = 0
        var aboveCount = 0

        var pipeOut: OutputStream? = null
        var utteranceStartMs = 0L
        var silenceMs = 0L
        var cooldownUntilMs = 0L

        try {
            while (running.get()) {
                val read = recorder.read(samples, 0, samples.size)
                if (read <= 0) {
                    if (read < 0) break
                    continue
                }
                val now = SystemClock.elapsedRealtime()
                val rms = computeRms(samples, read)
                val slot = ring[ringHead]
                encodePcm16Into(samples, read, slot)

                val out = pipeOut
                if (out == null) {
                    ringHead = (ringHead + 1) % ringCount
                    if (ringFilled < ringCount) ringFilled++

                    val capped = minOf(rms, 260.0)
                    if (calibrationFrames < 8) {
                        noiseFloor = (noiseFloor * calibrationFrames + capped) / (calibrationFrames + 1)
                        calibrationFrames++
                    } else {
                        noiseFloor = noiseFloor * 0.97 + minOf(rms, noiseFloor * 1.6) * 0.03
                    }

                    if (now < cooldownUntilMs || calibrationFrames < 4) {
                        aboveCount = 0
                        continue
                    }

                    val triggerThreshold = maxOf(140.0, noiseFloor * 2.0)
                    if (rms > triggerThreshold) {
                        aboveCount++
                    } else {
                        aboveCount = 0
                    }

                    if (aboveCount >= 2) {
                        aboveCount = 0
                        val started = beginPipeRecognition()
                        if (started != null) {
                            pipeOut = started
                            utteranceStartMs = now
                            currentUtteranceStartedAt = now
                            silenceMs = 0L
                            stopUtterance.set(false)
                            // Flush pre-roll chronological oldest -> newest (note current frame is already in ring!).
                            val writeOk = runCatching {
                                val oldestIdx = if (ringFilled < ringCount) 0 else ringHead
                                val count = ringFilled
                                for (i in 0 until count) {
                                    val idx = (oldestIdx + i) % ringCount
                                    started.write(ring[idx], 0, chunkSamples * 2)
                                }
                                true
                            }.getOrDefault(false)
                            if (!writeOk) {
                                runCatching { started.close() }
                                pipeOut = null
                                cooldownUntilMs = now + 400L
                            }
                        } else {
                            cooldownUntilMs = now + 500L
                        }
                    }
                } else {
                    val holdThreshold = maxOf(110.0, noiseFloor * 1.5)
                    if (rms > holdThreshold) {
                        silenceMs = 0L
                    } else {
                        silenceMs += 20L
                    }

                    val writeOk = runCatching {
                        out.write(slot, 0, read * 2)
                        true
                    }.getOrDefault(false)

                    val finished = !writeOk ||
                        stopUtterance.get() ||
                        silenceMs >= 850L ||
                        (now - utteranceStartMs) >= 5_500L

                    if (finished) {
                        runCatching { out.flush() }
                        runCatching { out.close() }
                        pipeOut = null
                        ringFilled = 0
                        ringHead = 0
                        cooldownUntilMs = now + 220L
                    }
                }
            }
        } finally {
            runCatching { pipeOut?.close() }
            runCatching { ns?.release() }
            runCatching { agc?.release() }
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
            WakeWordService.markMicReleased()
        }
    }

    @SuppressLint("MissingPermission")
    private fun openSteadyRecorder(): AudioRecord? {
        val sampleRate = 16_000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) return null
        val bufSize = maxOf(minBuf * 2, sampleRate * 2)
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )
        for (attempt in 0 until 3) {
            if (!running.get()) return null
            for (src in sources) {
                val cand = runCatching {
                    AudioRecord(
                        src,
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufSize,
                    ).takeIf { it.state == AudioRecord.STATE_INITIALIZED }
                }.getOrNull() ?: continue
                runCatching { cand.startRecording() }
                if (cand.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    return cand
                }
                runCatching { cand.stop() }
                runCatching { cand.release() }
            }
            runCatching { Thread.sleep(200L) }
        }
        return null
    }

    private fun beginPipeRecognition(): OutputStream? {
        val pipe = runCatching { ParcelFileDescriptor.createPipe() }.getOrNull() ?: return null
        val readSide = pipe[0]
        val writeSide = pipe[1]
        val out = ParcelFileDescriptor.AutoCloseOutputStream(writeSide)

        main.post {
            if (!running.get()) {
                runCatching { readSide.close() }
                return@post
            }
            startPipeRecognizer(readSide)
        }
        return out
    }

    private fun startPipeRecognizer(readSide: ParcelFileDescriptor) {
        val canStd = SpeechRecognizer.isRecognitionAvailable(context)
        val canOnDev = SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        val useOnDevice = canOnDev && (preferOnDevice || !canStd)

        synchronized(lock) {
            if (recognizer == null || recognizerIsOnDevice != useOnDevice) {
                destroyRecognizer()
                recognizerIsOnDevice = useOnDevice
                recognizer = if (useOnDevice) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(context.applicationContext)
                } else {
                    SpeechRecognizer.createSpeechRecognizer(context.applicationContext)
                }.apply {
                    setRecognitionListener(listener)
                }
            } else {
                main.removeCallbacks(settleRunnable)
                pendingMatch = null
                runCatching { recognizer?.cancel() }
            }
        }

        val sr = recognizer
        if (sr == null) {
            runCatching { readSide.close() }
            return
        }

        val lang = languageTag().trim()
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, arrayListOf("Jarvis", "Hey Jarvis", "Okay Jarvis"))
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, readSide)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16_000)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            if (lang.isNotBlank()) {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, lang)
            }
            if (useOnDevice) {
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }
        }

        runCatching { sr.startListening(intent) }.onFailure { err ->
            Log.w("Jarvis", "Pipe SpeechRecognizer failed: ${err.message}")
            stopUtterance.set(true)
        }
        // Recognizer duplicates the Binder FD inside startListening(); close our read-end copy.
        runCatching { readSide.close() }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            pipeQuickErrors = 0
        }

        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            handleResults(partialResults, isFinal = false)
        }

        override fun onResults(results: Bundle?) {
            stopUtterance.set(true)
            handleResults(results, isFinal = true)
        }

        override fun onError(error: Int) {
            stopUtterance.set(true)
            if (!running.get()) return
            if (error == SpeechRecognizer.ERROR_CLIENT || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                val elapsed = SystemClock.elapsedRealtime() - currentUtteranceStartedAt
                if (elapsed < 400L) {
                    pipeQuickErrors++
                    if (pipeQuickErrors >= 2 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
                        preferOnDevice = !preferOnDevice
                        pipeQuickErrors = 0
                    }
                }
                destroyRecognizer()
            }
        }
    }

    private fun handleResults(bundle: Bundle?, isFinal: Boolean) {
        if (!running.get()) return
        val candidates = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
        val match = WakeWordParser.matchAny(candidates) ?: return
        main.removeCallbacks(settleRunnable)
        if (isFinal) {
            pendingMatch = null
            dispatchWake(match)
        } else {
            pendingMatch = match
            main.postDelayed(settleRunnable, 700L)
        }
    }

    private fun dispatchWake(match: WakeWordParser.Match) {
        if (!running.get()) return
        stop()
        onWake(match)
    }

    private fun destroyRecognizer() {
        synchronized(lock) {
            runCatching { recognizer?.cancel() }
            runCatching { recognizer?.destroy() }
            recognizer = null
        }
    }

    private fun postOrRunOnMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else main.post(action)
    }

    private companion object {
        fun computeRms(samples: ShortArray, count: Int): Double {
            var sum = 0.0
            for (i in 0 until count) {
                val v = samples[i].toDouble()
                sum += v * v
            }
            return sqrt(sum / count)
        }

        fun encodePcm16Into(samples: ShortArray, count: Int, out: ByteArray) {
            for (i in 0 until count) {
                val v = samples[i].toInt()
                out[i * 2] = (v and 0xff).toByte()
                out[i * 2 + 1] = ((v ushr 8) and 0xff).toByte()
            }
        }
    }
}
