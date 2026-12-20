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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bidirectional Gemini Live WebSocket client (`BidiGenerateContent`):
 * streams 16 kHz PCM16LE audio + change-gated JPEG frames (<= 1 fps), plays 24 kHz PCM16LE
 * audio replies with barge-in interruption flush, supports sessionResumption +
 * contextWindowCompression, and executes UI tool calls via [onAction].
 */
internal class GeminiLiveClient(
    private val context: Context,
    private val config: AiConfig,
    private val screenWidth: Int,
    private val screenHeight: Int,
    private val executionMode: ExecutionMode,
    private val appNotesBlock: String,
    private val onStatus: (String) -> Unit,
    private val onTranscript: (String) -> Unit,
    private val onAction: suspend (AgentAction) -> ToolExecutionResult,
    private val onDone: (String) -> Unit,
    private val onError: (String) -> Unit,
) : AutoCloseable {

    data class ToolExecutionResult(
        val result: String,
        val screenshotJpeg: ByteArray? = null,
        val finished: Boolean = false,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val closed = AtomicBoolean(false)
    private val setupReady = AtomicBoolean(false)

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var resumptionHandle: String? = null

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
        openSocket(deferred)
        val ok = try {
            deferred.await()
        } catch (_: Exception) {
            false
        }
        if (!ok || closed.get()) return false

        startAudioOutputIfNeeded()
        startMicStreamingIfPermitted()
        if (initialJpeg != null) {
            sendScreenFrame(initialJpeg, force = true)
        }
        if (!initialPrompt.isNullOrBlank()) {
            sendTextPrompt(initialPrompt)
        }
        return true
    }

    private fun openSocket(readySignal: CompletableDeferred<Boolean>?) {
        if (closed.get()) {
            readySignal?.complete(false)
            return
        }
        setupReady.set(false)
        val request = Request.Builder()
            .url(WS_URL)
            .addHeader("x-goog-api-key", config.apiKey.trim())
            .build()

        webSocket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (closed.get()) {
                    webSocket.close(1000, "closed")
                    readySignal?.complete(false)
                    return
                }
                webSocket.send(buildSetupPayload().toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleServerMessage(text, readySignal)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleServerMessage(bytes.utf8(), readySignal)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (readySignal?.isCompleted == false) {
                    readySignal.complete(false)
                }
                if (!closed.get() && !resumptionHandle.isNullOrBlank()) {
                    scheduleReconnect()
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (readySignal?.isCompleted == false) {
                    readySignal.complete(false)
                }
                if (!closed.get()) {
                    Log.w("Jarvis", "Gemini Live failure: ${t.message}")
                    if (!resumptionHandle.isNullOrBlank()) {
                        scheduleReconnect()
                    } else {
                        onError(t.message ?: "Gemini Live connection error")
                    }
                }
            }
        })
    }

    private fun scheduleReconnect() {
        if (closed.get()) return
        scope.launch {
            delay(600L)
            if (!closed.get()) {
                onStatus("Reconnecting Gemini Live...")
                openSocket(null)
            }
        }
    }

    private fun buildSetupPayload(): JSONObject {
        val modelName = config.effectiveLiveModel().let { m ->
            if (m.startsWith("models/")) m else "models/$m"
        }
        val sysText = buildString {
            append(AgentProtocol.systemPrompt(screenWidth, screenHeight, executionMode, config.speechLanguage))
            append("\nLIVE VOICE MODE: Speak concisely to the user in their language and use tool calls (`act`, `open_app`, `open_url`, `ink`, `report_status`) to perform screen actions or draw guides. Wait for tool results before assuming UI changed.")
            if (appNotesBlock.isNotBlank()) {
                append('\n').append(appNotesBlock)
            }
        }
        val resumption = JSONObject().apply {
            val handle = resumptionHandle
            if (!handle.isNullOrBlank()) put("handle", handle)
        }
        val setup = JSONObject()
            .put("model", modelName)
            .put(
                "generationConfig",
                JSONObject().put("responseModalities", JSONArray().put("AUDIO")),
            )
            .put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", sysText)),
                ),
            )
            .put("outputAudioTranscription", JSONObject())
            .put(
                "realtimeInputConfig",
                JSONObject().put("activityHandling", "START_OF_ACTIVITY_INTERRUPTS"),
            )
            .put(
                "contextWindowCompression",
                JSONObject().put("slidingWindow", JSONObject()),
            )
            .put("sessionResumption", resumption)
            .put("tools", buildToolsSchema())

        return JSONObject().put("setup", setup)
    }

    private fun buildToolsSchema(): JSONArray {
        fun prop(type: String, desc: String): JSONObject =
            JSONObject().put("type", type).put("description", desc)

        val actProps = JSONObject()
            .put("action", prop("STRING", "One of tap, double_tap, long_press, swipe, type, key, wait"))
            .put("element_id", prop("INTEGER", "Target #id from UI tree"))
            .put("x", prop("INTEGER", "X pixel coordinate"))
            .put("y", prop("INTEGER", "Y pixel coordinate"))
            .put("to_x", prop("INTEGER", "Swipe target X"))
            .put("to_y", prop("INTEGER", "Swipe target Y"))
            .put("direction", prop("STRING", "Swipe direction: up, down, left, right"))
            .put("text", prop("STRING", "Text to type"))
            .put("submit", prop("BOOLEAN", "Press enter after typing"))
            .put("key", prop("STRING", "home, back, recents, notifications, enter"))
            .put("ms", prop("INTEGER", "Wait duration milliseconds"))
            .put("say", prop("STRING", "Short spoken narration"))
            .put("lang", prop("STRING", "BCP-47 language tag"))

        val actDecl = JSONObject()
            .put("name", "act")
            .put("description", "Execute one UI gesture or key press on the Android phone.")
            .put(
                "parameters",
                JSONObject()
                    .put("type", "OBJECT")
                    .put("properties", actProps)
                    .put("required", JSONArray().put("action")),
            )

        val openAppDecl = JSONObject()
            .put("name", "open_app")
            .put("description", "Launch an installed Android app directly by name.")
            .put(
                "parameters",
                JSONObject()
                    .put("type", "OBJECT")
                    .put("properties", JSONObject().put("app", prop("STRING", "App name")))
                    .put("required", JSONArray().put("app")),
            )

        val openUrlDecl = JSONObject()
            .put("name", "open_url")
            .put("description", "Open an http/https URL directly on the device.")
            .put(
                "parameters",
                JSONObject()
                    .put("type", "OBJECT")
                    .put("properties", JSONObject().put("url", prop("STRING", "URL to open")))
                    .put("required", JSONArray().put("url")),
            )

        val inkProps = JSONObject()
            .put("shape", prop("STRING", "circle, arrow, highlight, label, or clear"))
            .put("x", prop("INTEGER", "Start/center X"))
            .put("y", prop("INTEGER", "Start/center Y"))
            .put("to_x", prop("INTEGER", "End X for arrow or highlight"))
            .put("to_y", prop("INTEGER", "End Y for arrow or highlight"))
            .put("radius", prop("INTEGER", "Radius for circle"))
            .put("color", prop("STRING", "blue, red, or green"))
            .put("text", prop("STRING", "Label caption"))
            .put("clear", prop("BOOLEAN", "Clear previous ink first"))

        val inkDecl = JSONObject()
            .put("name", "ink")
            .put("description", "Draw visual guide annotations on the screen overlay without touching.")
            .put(
                "parameters",
                JSONObject()
                    .put("type", "OBJECT")
                    .put("properties", inkProps)
                    .put("required", JSONArray().put("shape")),
            )

        val statusDecl = JSONObject()
            .put("name", "report_status")
            .put("description", "Mark the current task finished or report status.")
            .put(
                "parameters",
                JSONObject()
                    .put("type", "OBJECT")
                    .put(
                        "properties",
                        JSONObject()
                            .put("message", prop("STRING", "Final answer or status"))
                            .put("done", prop("BOOLEAN", "True when task is complete")),
                    )
                    .put("required", JSONArray().put("message").put("done")),
            )

        val fnDecls = JSONArray()
            .put(actDecl)
            .put(openAppDecl)
            .put(openUrlDecl)
            .put(inkDecl)
            .put(statusDecl)

        return JSONArray().put(JSONObject().put("functionDeclarations", fnDecls))
    }

    private fun handleServerMessage(raw: String, readySignal: CompletableDeferred<Boolean>?) {
        val msg = runCatching { JSONObject(raw) }.getOrNull() ?: return

        if (msg.has("setupComplete")) {
            setupReady.set(true)
            readySignal?.complete(true)
            onStatus("Gemini Live ready")
        }

        msg.optJSONObject("sessionResumptionUpdate")?.let { upd ->
            val resumable = upd.optBoolean("resumable", false)
            val newHandle = upd.optString("newHandle", "").trim()
            if (resumable && newHandle.isNotEmpty()) {
                resumptionHandle = newHandle
            }
        }

        msg.optJSONObject("goAway")?.let {
            Log.i("Jarvis", "Gemini Live GoAway received, scheduling resume")
            webSocket?.close(1000, "goAway")
        }

        msg.optJSONObject("serverContent")?.let { sc ->
            if (sc.optBoolean("interrupted", false)) {
                flushAudioOutput()
            }
            sc.optJSONObject("outputTranscription")?.optString("text", "")?.takeIf { it.isNotBlank() }?.let {
                onTranscript(it)
            }
            val parts = sc.optJSONObject("modelTurn")?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    val txt = part.optString("text", "")
                    if (txt.isNotBlank()) onTranscript(txt)
                    val inline = part.optJSONObject("inlineData")
                    if (inline != null) {
                        val mime = inline.optString("mimeType", "")
                        val data = inline.optString("data", "")
                        if (mime.startsWith("audio/pcm") && data.isNotBlank() && config.voiceReplies) {
                            playPcm24k(Base64.decode(data, Base64.DEFAULT))
                        }
                    }
                }
            }
        }

        msg.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
            scope.launch {
                val responses = JSONArray()
                var finishMsg: String? = null
                var latestJpeg: ByteArray? = null
                for (i in 0 until calls.length()) {
                    val call = calls.optJSONObject(i) ?: continue
                    val id = call.optString("id")
                    val name = call.optString("name")
                    val args = call.optJSONObject("args") ?: JSONObject()

                    if (name == "report_status") {
                        val msgText = args.optString("message", "Done")
                        val isDone = args.optBoolean("done", true)
                        responses.put(
                            JSONObject()
                                .put("id", id)
                                .put("name", name)
                                .put("response", JSONObject().put("result", "ok")),
                        )
                        if (isDone) finishMsg = msgText
                        continue
                    }

                    val action = toolCallToAction(name, args)
                    val outcome = if (action != null) {
                        onAction(action)
                    } else {
                        ToolExecutionResult("Unsupported tool call: $name")
                    }
                    if (outcome.screenshotJpeg != null) latestJpeg = outcome.screenshotJpeg
                    responses.put(
                        JSONObject()
                            .put("id", id)
                            .put("name", name)
                            .put("response", JSONObject().put("result", outcome.result)),
                    )
                    if (outcome.finished) {
                        finishMsg = outcome.result
                    }
                }
                if (!closed.get()) {
                    sendJson(
                        JSONObject().put(
                            "toolResponse",
                            JSONObject().put("functionResponses", responses),
                        ),
                    )
                    latestJpeg?.let { sendScreenFrame(it, force = true) }
                    finishMsg?.let { onDone(it) }
                }
            }
        }
    }

    private fun toolCallToAction(name: String, args: JSONObject): AgentAction? {
        val merged = JSONObject(args.toString())
        when (name) {
            "open_app" -> merged.put("action", "open_app")
            "open_url" -> merged.put("action", "open_url")
            "ink" -> merged.put("action", "ink")
            "act" -> if (!merged.has("action")) merged.put("action", "wait")
            else -> return null
        }
        return AgentProtocol.parseJsonObject(merged, screenWidth, screenHeight)
    }

    fun sendTextPrompt(text: String) {
        if (closed.get() || !setupReady.get()) return
        val turn = JSONObject()
            .put("role", "user")
            .put("parts", JSONArray().put(JSONObject().put("text", text)))
        val payload = JSONObject().put(
            "clientContent",
            JSONObject()
                .put("turns", JSONArray().put(turn))
                .put("turnComplete", true),
        )
        sendJson(payload)
    }

    fun sendScreenFrame(jpegBytes: ByteArray, force: Boolean = false) {
        if (closed.get() || !setupReady.get()) return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastFrameSentMs < MIN_FRAME_INTERVAL_MS) return
        lastFrameSentMs = now
        val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        val chunk = JSONObject()
            .put("mimeType", "image/jpeg")
            .put("data", b64)
        sendJson(
            JSONObject().put(
                "realtimeInput",
                JSONObject().put("mediaChunks", JSONArray().put(chunk)),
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
                OUT_SAMPLE_RATE,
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
                        .setSampleRate(OUT_SAMPLE_RATE)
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
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                runCatching { track.play() }
            }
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
            if (waitElapsed < 260L) {
                delay(260L - waitElapsed)
            }
            val minBuf = AudioRecord.getMinBufferSize(
                IN_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(3200)
            val sources = intArrayOf(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC,
            )
            var recorder: AudioRecord? = null
            for (attempt in 0 until 3) {
                if (!isActive || closed.get()) break
                for (src in sources) {
                    val cand = runCatching {
                        AudioRecord(
                            src,
                            IN_SAMPLE_RATE,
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
            val chunk = ByteArray(3200) // 100 ms @ 16 kHz mono 16-bit
            try {
                while (isActive && !closed.get()) {
                    val read = activeRecorder.read(chunk, 0, chunk.size)
                    if (read > 0 && setupReady.get()) {
                        val b64 = Base64.encodeToString(chunk, 0, read, Base64.NO_WRAP)
                        val media = JSONObject()
                            .put("mimeType", "audio/pcm;rate=$IN_SAMPLE_RATE")
                            .put("data", b64)
                        sendJson(
                            JSONObject().put(
                                "realtimeInput",
                                JSONObject().put("mediaChunks", JSONArray().put(media)),
                            ),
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
        runCatching { webSocket?.close(1000, "session closed") }
        webSocket = null
        http.dispatcher.executorService.shutdown()
        scope.cancel()
    }

    companion object {
        private const val WS_URL =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        private const val IN_SAMPLE_RATE = 16_000
        private const val OUT_SAMPLE_RATE = 24_000
        private const val MIN_FRAME_INTERVAL_MS = 1000L
    }
}
