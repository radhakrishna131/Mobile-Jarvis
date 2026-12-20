package inc.`fun`.joyride

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import androidx.core.content.ContextCompat
import inc.`fun`.joyride.skydive.AgentAction
import inc.`fun`.joyride.skydive.AgentProtocol
import inc.`fun`.joyride.skydive.ExecutionMode
import inc.`fun`.joyride.skydive.WakeWordService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bidirectional OpenAI Realtime WebSocket client (`wss://api.openai.com/v1/realtime`, ported from
 * jiwa's `app/realtime.js`): supports `gpt-realtime-2.1` / `gpt-realtime-2.1-mini` (`reasoning.effort = low`),
 * 24 kHz PCM16LE mic streaming with server VAD (`270ms` silence, `300ms` prefix), audio playback with
 * speech-started barge-in flush, image updates, and UI function tool execution.
 */
internal class OpenAiRealtimeClient(
    private val context: Context,
    private val config: AiConfig,
    private val screenWidth: Int,
    private val screenHeight: Int,
    private val executionMode: ExecutionMode,
    private val contextNotesBlock: String,
    private val onStatus: (String) -> Unit,
    private val onTranscript: (String) -> Unit,
    private val onAction: suspend (AgentAction) -> GeminiLiveClient.ToolExecutionResult,
    private val onDone: (String) -> Unit,
    private val onError: (String) -> Unit,
) : AutoCloseable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val closed = AtomicBoolean(false)
    private val sessionReady = AtomicBoolean(false)

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var lastFrameSentMs: Long = 0L

    @Volatile
    private var connectDeferred: CompletableDeferred<Boolean>? = null

    private var audioTrack: AudioTrack? = null
    private var audioRecord: AudioRecord? = null
    private var micJob: Job? = null
    private val trackLock = Any()

    suspend fun connect(initialPrompt: String?, initialJpeg: ByteArray?): Boolean {
        if (closed.get()) return false
        val deferred = CompletableDeferred<Boolean>()
        connectDeferred = deferred

        val model = config.effectiveRealtimeModel()
        val url = "wss://api.openai.com/v1/realtime?model=${URLEncoder.encode(model, "UTF-8")}"
        val req = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer ${config.apiKey.trim()}")
            .build()

        webSocket = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (closed.get()) {
                    webSocket.close(1000, "closed")
                    deferred.complete(false)
                    return
                }
                webSocket.send(buildSessionUpdate(model).toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleEvent(text, deferred)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleEvent(bytes.utf8(), deferred)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!deferred.isCompleted) deferred.complete(false)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!deferred.isCompleted) deferred.complete(false)
                if (!closed.get()) {
                    val code = response?.code
                    val msg = when (code) {
                        401, 403 -> "Check your OpenAI API key and Realtime model access."
                        429 -> "OpenAI Realtime quota or rate limit reached."
                        else -> t.message ?: "OpenAI Realtime connection failed."
                    }
                    Log.w("Jarvis", "OpenAI Realtime error ($code): $msg")
                    onError(msg)
                }
            }
        })

        val ok = try {
            deferred.await()
        } catch (_: Exception) {
            false
        }
        if (!ok || closed.get()) return false

        startAudioOutputIfNeeded()
        startMicStreamingIfPermitted()
        if (initialJpeg != null) sendScreenFrame(initialJpeg, force = true)
        if (!initialPrompt.isNullOrBlank()) sendTextPrompt(initialPrompt)
        return true
    }

    private fun buildSessionUpdate(model: String): JSONObject {
        val sysPrompt = buildString {
            append(AgentProtocol.systemPrompt(screenWidth, screenHeight, executionMode, config.speechLanguage))
            append("\nREALTIME VOICE MODE: Answer briefly and invoke tools (`act`, `open_app`, `open_url`, `ink`, `report_status`) to perform screen actions. Wait for tool output before assuming screen changed.")
            if (contextNotesBlock.isNotBlank()) {
                append('\n').append(contextNotesBlock)
            }
        }
        val session = JSONObject()
            .put("type", "realtime")
            .put(
                "output_modalities",
                JSONArray().apply {
                    put("text")
                    if (config.voiceReplies) put("audio")
                },
            )
            .put("instructions", sysPrompt)
            .put("tools", buildRealtimeTools())
            .put(
                "audio",
                JSONObject().put(
                    "input",
                    JSONObject()
                        .put("format", JSONObject().put("type", "audio/pcm").put("rate", SAMPLE_RATE))
                        .put(
                            "turn_detection",
                            JSONObject()
                                .put("type", "server_vad")
                                .put("silence_duration_ms", 270)
                                .put("prefix_padding_ms", 300)
                                .put("create_response", true)
                                .put("interrupt_response", true),
                        ),
                ),
            )
        if (model in setOf("gpt-realtime-2.1", "gpt-realtime-2.1-mini")) {
            session.put("reasoning", JSONObject().put("effort", "low"))
        }
        return JSONObject().put("type", "session.update").put("session", session)
    }

    private fun buildRealtimeTools(): JSONArray {
        fun prop(type: String, desc: String): JSONObject =
            JSONObject().put("type", type).put("description", desc)

        fun fnTool(name: String, description: String, props: JSONObject, required: List<String>): JSONObject =
            JSONObject()
                .put("type", "function")
                .put("name", name)
                .put("description", description)
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "object")
                        .put("properties", props)
                        .put("required", JSONArray(required)),
                )

        val actProps = JSONObject()
            .put("action", prop("string", "One of tap, double_tap, long_press, swipe, type, key, wait"))
            .put("element_id", prop("integer", "Target #id from UI tree"))
            .put("target", prop("string", "Exact visible button or field label"))
            .put("x", prop("integer", "X pixel coordinate"))
            .put("y", prop("integer", "Y pixel coordinate"))
            .put("to_x", prop("integer", "Swipe end X"))
            .put("to_y", prop("integer", "Swipe end Y"))
            .put("direction", prop("string", "up, down, left, right"))
            .put("text", prop("string", "Text to insert"))
            .put("submit", prop("boolean", "Submit after typing"))
            .put("effect", prop("string", "none, send, pay, delete, agree"))
            .put("key", prop("string", "back, home, apps, recents, enter"))
            .put("ms", prop("integer", "Wait duration ms"))

        return JSONArray()
            .put(fnTool("act", "Execute one Android UI gesture or key press.", actProps, listOf("action")))
            .put(fnTool("open_app", "Open an installed app by name.", JSONObject().put("app", prop("string", "App name")), listOf("app")))
            .put(fnTool("open_url", "Open a safe http/https URL.", JSONObject().put("url", prop("string", "URL")), listOf("url")))
            .put(
                fnTool(
                    "ink",
                    "Draw a visual guide annotation overlay.",
                    JSONObject()
                        .put("shape", prop("string", "circle, arrow, highlight, label, clear"))
                        .put("x", prop("integer", "X coordinate"))
                        .put("y", prop("integer", "Y coordinate"))
                        .put("to_x", prop("integer", "End X"))
                        .put("to_y", prop("integer", "End Y"))
                        .put("radius", prop("integer", "Radius"))
                        .put("color", prop("string", "blue, red, green"))
                        .put("text", prop("string", "Label caption")),
                    listOf("shape"),
                ),
            )
            .put(
                fnTool(
                    "report_status",
                    "Report task completion or short status.",
                    JSONObject()
                        .put("message", prop("string", "Short final answer"))
                        .put("done", prop("boolean", "True when task complete")),
                    listOf("message", "done"),
                ),
            )
    }

    private fun handleEvent(raw: String, readySignal: CompletableDeferred<Boolean>) {
        val evt = runCatching { JSONObject(raw) }.getOrNull() ?: return
        when (evt.optString("type")) {
            "session.created", "session.updated" -> {
                sessionReady.set(true)
                if (!readySignal.isCompleted) readySignal.complete(true)
                onStatus("OpenAI Realtime ready")
            }
            "input_audio_buffer.speech_started" -> {
                flushAudioOutput()
            }
            "response.output_audio_transcript.delta",
            "response.audio_transcript.delta",
            "response.output_text.delta",
            "response.text.delta" -> {
                val delta = evt.optString("delta", "")
                if (delta.isNotBlank()) onTranscript(delta)
            }
            "response.output_audio.delta",
            "response.audio.delta" -> {
                val b64 = evt.optString("delta", "")
                if (b64.isNotBlank() && config.voiceReplies) {
                    playPcm24k(Base64.decode(b64, Base64.DEFAULT))
                }
            }
            "response.output_item.done" -> {
                val item = evt.optJSONObject("item") ?: return
                if (item.optString("type") == "function_call") {
                    val callId = item.optString("call_id")
                    val name = item.optString("name")
                    val args = runCatching { JSONObject(item.optString("arguments", "{}")) }.getOrElse { JSONObject() }
                    dispatchFunctionCall(callId, name, args)
                }
            }
            "error" -> {
                val errMsg = evt.optJSONObject("error")?.optString("message", "Realtime error") ?: "Realtime error"
                Log.w("Jarvis", "OpenAI Realtime server error: $errMsg")
                if (!readySignal.isCompleted) readySignal.complete(false)
                onError(errMsg)
            }
        }
    }

    private fun dispatchFunctionCall(callId: String, name: String, args: JSONObject) {
        scope.launch {
            if (name == "report_status") {
                val msgText = args.optString("message", "Done")
                val done = args.optBoolean("done", true)
                sendToolOutput(callId, """{"ok":true}""")
                if (done) onDone(msgText)
                return@launch
            }
            val merged = JSONObject(args.toString())
            when (name) {
                "open_app" -> merged.put("action", "open_app")
                "open_url" -> merged.put("action", "open_url")
                "ink" -> merged.put("action", "ink")
                "act" -> if (!merged.has("action")) merged.put("action", "wait")
            }
            val action = runCatching { AgentProtocol.parseJsonObject(merged, screenWidth, screenHeight) }.getOrNull()
            val outcome = if (action != null) onAction(action) else GeminiLiveClient.ToolExecutionResult("Invalid tool args")
            sendToolOutput(callId, JSONObject().put("result", outcome.result).toString())
            outcome.screenshotJpeg?.let { sendScreenFrame(it, force = true) }
            if (outcome.finished) {
                onDone(outcome.result)
            } else {
                sendJson(JSONObject().put("type", "response.create"))
            }
        }
    }

    private fun sendToolOutput(callId: String, outputJson: String) {
        sendJson(
            JSONObject()
                .put("type", "conversation.item.create")
                .put(
                    "item",
                    JSONObject()
                        .put("type", "function_call_output")
                        .put("call_id", callId)
                        .put("output", outputJson),
                ),
        )
    }

    fun sendTextPrompt(text: String) {
        if (closed.get() || !sessionReady.get()) return
        sendJson(
            JSONObject()
                .put("type", "conversation.item.create")
                .put(
                    "item",
                    JSONObject()
                        .put("type", "message")
                        .put("role", "user")
                        .put("content", JSONArray().put(JSONObject().put("type", "input_text").put("text", text))),
                ),
        )
        sendJson(JSONObject().put("type", "response.create"))
    }

    fun sendScreenFrame(jpegBytes: ByteArray, force: Boolean = false) {
        if (closed.get() || !sessionReady.get()) return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastFrameSentMs < MIN_FRAME_INTERVAL_MS) return
        lastFrameSentMs = now
        val dataUrl = "data:image/jpeg;base64," + Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        sendJson(
            JSONObject()
                .put("type", "conversation.item.create")
                .put(
                    "item",
                    JSONObject()
                        .put("type", "message")
                        .put("role", "user")
                        .put(
                            "content",
                            JSONArray().put(
                                JSONObject()
                                    .put("type", "input_image")
                                    .put("image_url", dataUrl),
                            ),
                        ),
                ),
        )
    }

    private fun sendJson(obj: JSONObject) {
        runCatching { webSocket?.send(obj.toString()) }
    }

    private fun startAudioOutputIfNeeded() {
        if (!config.voiceReplies) return
        synchronized(trackLock) {
            if (audioTrack != null) return
            val minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(4800)
            audioTrack = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build(),
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
                .also { it.play() }
        }
    }

    private fun playPcm24k(pcm: ByteArray) {
        synchronized(trackLock) {
            val track = audioTrack ?: return
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) runCatching { track.play() }
            runCatching { track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING) }
        }
    }

    private fun flushAudioOutput() {
        synchronized(trackLock) {
            val track = audioTrack ?: return
            runCatching {
                track.pause()
                track.flush()
                track.play()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startMicStreamingIfPermitted() {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) return

        micJob?.cancel()
        micJob = scope.launch {
            val waitElapsed = WakeWordService.msSinceMicRelease()
            if (waitElapsed < 260L) delay(260L - waitElapsed)
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(4800)
            val sources = intArrayOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)
            var recorder: AudioRecord? = null
            for (attempt in 0 until 3) {
                if (!isActive || closed.get()) break
                for (src in sources) {
                    val cand = runCatching {
                        AudioRecord(
                            src,
                            SAMPLE_RATE,
                            AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT,
                            minBuf * 2,
                        ).takeIf { it.state == AudioRecord.STATE_INITIALIZED }
                    }.getOrNull() ?: continue
                    runCatching { cand.startRecording() }
                    if (cand.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        recorder = cand
                        break
                    }
                    runCatching { cand.stop() }
                    runCatching { cand.release() }
                }
                if (recorder != null) break
                delay(200L)
            }
            val activeRecorder = recorder ?: return@launch
            val aec = runCatching {
                if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(activeRecorder.audioSessionId)?.apply { enabled = true } else null
            }.getOrNull()
            val ns = runCatching {
                if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(activeRecorder.audioSessionId)?.apply { enabled = true } else null
            }.getOrNull()

            audioRecord = activeRecorder
            val chunk = ByteArray(4800) // 100 ms @ 24 kHz mono 16-bit
            try {
                while (isActive && !closed.get()) {
                    val read = activeRecorder.read(chunk, 0, chunk.size)
                    if (read > 0 && sessionReady.get()) {
                        sendJson(
                            JSONObject()
                                .put("type", "input_audio_buffer.append")
                                .put("audio", Base64.encodeToString(chunk, 0, read, Base64.NO_WRAP)),
                        )
                    } else {
                        delay(20L)
                    }
                }
            } finally {
                runCatching { aec?.release() }
                runCatching { ns?.release() }
                runCatching { activeRecorder.stop() }
                runCatching { activeRecorder.release() }
                if (audioRecord === activeRecorder) audioRecord = null
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        connectDeferred?.complete(false)
        micJob?.cancel()
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
        synchronized(trackLock) {
            runCatching { audioTrack?.pause() }
            runCatching { audioTrack?.flush() }
            runCatching { audioTrack?.release() }
            audioTrack = null
        }
        runCatching { webSocket?.close(1000, "closed") }
        webSocket = null
        http.dispatcher.executorService.shutdown()
        scope.cancel()
    }

    companion object {
        private const val SAMPLE_RATE = 24_000
        private const val MIN_FRAME_INTERVAL_MS = 1000L
    }
}
