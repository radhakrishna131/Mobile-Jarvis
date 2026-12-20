package inc.`fun`.joyride

import inc.`fun`.joyride.skydive.AgentProtocol
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Base64

data class AiTurn(val isUser: Boolean, val text: String)

class AiHttpException(val status: Int, message: String) : IOException(message)

class AiTimeoutException(message: String) : IOException(message)

/**
 * Lightweight HTTPS client for Gemini Native and OpenAI-compatible endpoints
 * (OpenRouter, NVIDIA NIM, Groq, Custom), supporting both buffered and SSE streaming dispatch.
 */
class AiClient {
    @Volatile
    private var activeConnection: HttpURLConnection? = null

    @Volatile
    private var cancelled = false

    fun cancel() {
        cancelled = true
        runCatching { activeConnection?.disconnect() }
    }

    fun reset() {
        cancelled = false
    }

    fun complete(
        config: AiConfig,
        systemPrompt: String,
        history: List<AiTurn>,
        userPrompt: String,
        jpegBytes: ByteArray?,
        audioWavBytes: ByteArray? = null,
    ): String {
        require(config.isReady()) { "AI provider or API key is not configured." }
        val baseUrl = config.effectiveBaseUrl()
        val model = config.effectiveModel()
        val base64Image = jpegBytes?.let { Base64.getEncoder().encodeToString(it) }
        val base64Audio = audioWavBytes?.let { Base64.getEncoder().encodeToString(it) }

        val (endpoint, headers, payload) = when (config.provider.wireFormat) {
            WireFormat.GEMINI -> buildGeminiRequest(
                baseUrl,
                model,
                config.apiKey,
                systemPrompt,
                history,
                userPrompt,
                base64Image,
                base64Audio,
                stream = false,
            )
            WireFormat.OPENAI_COMPAT -> buildOpenAiRequest(
                config.provider,
                baseUrl,
                model,
                config.apiKey,
                systemPrompt,
                history,
                userPrompt,
                base64Image,
                stream = false,
            )
        }

        val timeoutMs = config.effectiveApiTimeoutMs()
        val responseBody = postWithRetry(endpoint, headers, payload.toString(), timeoutMs)
        val json = JSONObject(responseBody)
        return when (config.provider.wireFormat) {
            WireFormat.GEMINI -> parseGeminiResponse(json)
            WireFormat.OPENAI_COMPAT -> parseOpenAiResponse(json)
        }
    }

    /**
     * Streams SSE chunks and invokes [onJsonObject] as soon as each complete JSON action object
     * finishes arriving (enabling line-by-line multi-step dispatch while the model still writes).
     */
    fun completeStreaming(
        config: AiConfig,
        systemPrompt: String,
        history: List<AiTurn>,
        userPrompt: String,
        jpegBytes: ByteArray?,
        audioWavBytes: ByteArray? = null,
        onJsonObject: (JSONObject) -> Unit,
    ): String {
        require(config.isReady()) { "AI provider or API key is not configured." }
        val baseUrl = config.effectiveBaseUrl()
        val model = config.effectiveModel()
        val base64Image = jpegBytes?.let { Base64.getEncoder().encodeToString(it) }
        val base64Audio = audioWavBytes?.let { Base64.getEncoder().encodeToString(it) }

        val (endpoint, headers, payload) = when (config.provider.wireFormat) {
            WireFormat.GEMINI -> buildGeminiRequest(
                baseUrl,
                model,
                config.apiKey,
                systemPrompt,
                history,
                userPrompt,
                base64Image,
                base64Audio,
                stream = true,
            )
            WireFormat.OPENAI_COMPAT -> buildOpenAiRequest(
                config.provider,
                baseUrl,
                model,
                config.apiKey,
                systemPrompt,
                history,
                userPrompt,
                base64Image,
                stream = true,
            )
        }

        return postStreamingWithRetry(
            endpoint,
            headers,
            payload.toString(),
            config.provider.wireFormat,
            config.effectiveApiTimeoutMs(),
            onJsonObject,
        )
    }

    fun testConnection(config: AiConfig): String {
        val prev = cancelled
        cancelled = false
        try {
            return complete(
                config = config,
                systemPrompt = "You are a connectivity check. Reply concisely.",
                history = emptyList(),
                userPrompt = """Reply with JSON: {"ok":true}""",
                jpegBytes = null,
            )
        } finally {
            cancelled = prev
        }
    }

    private fun postWithRetry(
        endpoint: String,
        headers: Map<String, String>,
        body: String,
        timeoutMs: Long,
    ): String {
        val deadlineNs = System.nanoTime() + timeoutMs * 1_000_000L
        var retried = false
        while (true) {
            if (cancelled) throw IOException("Cancelled")
            val remainingMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)
            if (remainingMs < 500L) throw AiTimeoutException("API timed out after ${timeoutMs / 1000L}s")
            try {
                return postOnce(endpoint, headers, body, remainingMs)
            } catch (e: java.net.SocketTimeoutException) {
                throw AiTimeoutException("API timed out after ${timeoutMs / 1000L}s")
            } catch (e: AiHttpException) {
                val leftAfterMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)
                if ((e.status == 429 || e.status == 503) && !retried && leftAfterMs >= 2_500L && !cancelled) {
                    retried = true
                    try {
                        Thread.sleep(1_000L)
                    } catch (_: InterruptedException) {
                        throw IOException("Cancelled")
                    }
                    continue
                }
                throw e
            }
        }
    }

    private fun postStreamingWithRetry(
        endpoint: String,
        headers: Map<String, String>,
        body: String,
        wireFormat: WireFormat,
        timeoutMs: Long,
        onJsonObject: (JSONObject) -> Unit,
    ): String {
        val deadlineNs = System.nanoTime() + timeoutMs * 1_000_000L
        var retried = false
        while (true) {
            if (cancelled) throw IOException("Cancelled")
            val remainingMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)
            if (remainingMs < 500L) throw AiTimeoutException("API timed out after ${timeoutMs / 1000L}s")
            try {
                return postStreamOnce(endpoint, headers, body, wireFormat, timeoutMs, deadlineNs, onJsonObject)
            } catch (e: java.net.SocketTimeoutException) {
                throw AiTimeoutException("API timed out after ${timeoutMs / 1000L}s")
            } catch (e: AiHttpException) {
                val leftAfterMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)
                if ((e.status == 429 || e.status == 503) && !retried && leftAfterMs >= 2_500L && !cancelled) {
                    retried = true
                    try {
                        Thread.sleep(1_000L)
                    } catch (_: InterruptedException) {
                        throw IOException("Cancelled")
                    }
                    continue
                }
                throw e
            }
        }
    }

    private fun postOnce(
        endpoint: String,
        headers: Map<String, String>,
        body: String,
        remainingTimeoutMs: Long,
    ): String {
        val connection = openPost(endpoint, headers, body, remainingTimeoutMs)
        try {
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (status !in 200..299) {
                throw AiHttpException(status, formatError(status, text))
            }
            return text
        } finally {
            activeConnection = null
            if (cancelled) runCatching { connection.disconnect() }
        }
    }

    private fun postStreamOnce(
        endpoint: String,
        headers: Map<String, String>,
        body: String,
        wireFormat: WireFormat,
        timeoutMs: Long,
        deadlineNs: Long,
        onJsonObject: (JSONObject) -> Unit,
    ): String {
        val remainingMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(1_000L)
        val connection = openPost(endpoint, headers + ("Accept" to "text/event-stream"), body, remainingMs)
        try {
            val status = connection.responseCode
            if (status !in 200..299) {
                val err = connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                throw AiHttpException(status, formatError(status, err))
            }
            val contentType = connection.contentType.orEmpty().lowercase()
            if (!contentType.contains("event-stream")) {
                val plain = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val json = JSONObject(plain)
                val text = when (wireFormat) {
                    WireFormat.GEMINI -> parseGeminiResponse(json)
                    WireFormat.OPENAI_COMPAT -> parseOpenAiResponse(json)
                }
                AgentProtocol.extractAllJsonObjects(text).forEach(onJsonObject)
                return text
            }

            val accumulated = StringBuilder()
            var emittedCount = 0
            BufferedReader(InputStreamReader(connection.inputStream, Charsets.UTF_8)).use { reader ->
                while (!cancelled) {
                    if (System.nanoTime() > deadlineNs) {
                        runCatching { connection.disconnect() }
                        throw AiTimeoutException("API timed out after ${timeoutMs / 1000L}s")
                    }
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data.isEmpty() || data == "[DONE]") continue
                    val delta = extractSseDelta(data, wireFormat)
                    if (delta.isNotEmpty()) {
                        accumulated.append(delta)
                        val found = AgentProtocol.extractAllJsonObjects(accumulated.toString())
                        while (emittedCount < found.size) {
                            onJsonObject(found[emittedCount++])
                        }
                    }
                }
            }
            val full = accumulated.toString().trim()
            if (full.isEmpty()) throw IOException("Provider stream returned empty content")
            return full
        } finally {
            activeConnection = null
            if (cancelled) runCatching { connection.disconnect() }
        }
    }

    private fun openPost(
        endpoint: String,
        headers: Map<String, String>,
        body: String,
        timeoutMs: Long,
    ): HttpURLConnection {
        val connectMs = minOf(8_000L, timeoutMs).coerceAtLeast(3_000L).toInt()
        val readMs = timeoutMs.coerceIn(3_000L, 60_000L).toInt()
        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            useCaches = false
            connectTimeout = connectMs
            readTimeout = readMs
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("User-Agent", "Jarvis-Android/1")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        activeConnection = connection
        val payloadBytes = body.toByteArray(Charsets.UTF_8)
        connection.setFixedLengthStreamingMode(payloadBytes.size)
        connection.outputStream.use { it.write(payloadBytes) }
        return connection
    }

    companion object {
        internal data class RequestSpec(
            val endpoint: String,
            val headers: Map<String, String>,
            val payload: JSONObject,
        )

        internal fun extractSseDelta(jsonLine: String, wireFormat: WireFormat): String =
            runCatching {
                val json = JSONObject(jsonLine)
                when (wireFormat) {
                    WireFormat.GEMINI -> {
                        val parts = json.optJSONArray("candidates")
                            ?.optJSONObject(0)
                            ?.optJSONObject("content")
                            ?.optJSONArray("parts") ?: return ""
                        buildString {
                            for (i in 0 until parts.length()) {
                                val p = parts.optJSONObject(i) ?: continue
                                if (p.optBoolean("thought", false)) continue
                                append(p.optString("text", ""))
                            }
                        }
                    }
                    WireFormat.OPENAI_COMPAT -> {
                        val choice = json.optJSONArray("choices")?.optJSONObject(0) ?: return ""
                        choice.optJSONObject("delta")?.optString("content", "")
                            ?: choice.optJSONObject("message")?.optString("content", "")
                            ?: ""
                    }
                }
            }.getOrDefault("")

        internal fun buildGeminiRequest(
            baseUrl: String,
            model: String,
            apiKey: String,
            systemPrompt: String,
            history: List<AiTurn>,
            userPrompt: String,
            base64Image: String?,
            base64Audio: String? = null,
            stream: Boolean = false,
        ): RequestSpec {
            val cleanModel = model.removePrefix("models/")
            val encodedModel = URLEncoder.encode(cleanModel, Charsets.UTF_8.name()).replace("+", "%20")
            val method = if (stream) "streamGenerateContent?alt=sse" else "generateContent"
            val endpoint = "${baseUrl.trimEnd('/')}/models/$encodedModel:$method"
            val contents = JSONArray()
            for (turn in history) {
                contents.put(
                    JSONObject()
                        .put("role", if (turn.isUser) "user" else "model")
                        .put("parts", JSONArray().put(JSONObject().put("text", turn.text))),
                )
            }
            val userParts = JSONArray().put(JSONObject().put("text", userPrompt))
            if (base64Audio != null) {
                userParts.put(
                    JSONObject().put(
                        "inline_data",
                        JSONObject()
                            .put("mime_type", "audio/wav")
                            .put("data", base64Audio),
                    ),
                )
            }
            if (base64Image != null) {
                userParts.put(
                    JSONObject().put(
                        "inline_data",
                        JSONObject()
                            .put("mime_type", "image/jpeg")
                            .put("data", base64Image),
                    ),
                )
            }
            contents.put(JSONObject().put("role", "user").put("parts", userParts))

            val payload = JSONObject()
                .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
                .put("contents", contents)
                .put(
                    "generationConfig",
                    JSONObject()
                        .put("temperature", 0.2)
                        .put("maxOutputTokens", 2048)
                        .apply {
                            if (!stream) put("responseMimeType", "application/json")
                            if (cleanModel.startsWith("gemini-2.5-flash")) {
                                put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                            }
                        },
                )

            val headers = buildMap {
                if (apiKey.isNotBlank()) put("x-goog-api-key", apiKey)
            }
            return RequestSpec(endpoint, headers, payload)
        }

        internal fun buildOpenAiRequest(
            provider: AiProvider,
            baseUrl: String,
            model: String,
            apiKey: String,
            systemPrompt: String,
            history: List<AiTurn>,
            userPrompt: String,
            base64Image: String?,
            stream: Boolean = false,
        ): RequestSpec {
            val cleanBase = baseUrl.trimEnd('/')
            val endpoint = if (cleanBase.endsWith("/chat/completions")) cleanBase else "$cleanBase/chat/completions"

            val messages = JSONArray()
            messages.put(JSONObject().put("role", "system").put("content", systemPrompt))
            for (turn in history) {
                messages.put(
                    JSONObject()
                        .put("role", if (turn.isUser) "user" else "assistant")
                        .put("content", turn.text),
                )
            }

            if (base64Image != null) {
                val content = JSONArray()
                    .put(JSONObject().put("type", "text").put("text", userPrompt))
                    .put(
                        JSONObject()
                            .put("type", "image_url")
                            .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$base64Image")),
                    )
                messages.put(JSONObject().put("role", "user").put("content", content))
            } else {
                messages.put(JSONObject().put("role", "user").put("content", userPrompt))
            }

            val payload = JSONObject()
                .put("model", model)
                .put("temperature", 0.2)
                .put("max_tokens", 2048)
                .put("stream", stream)
                .put("messages", messages)

            val headers = buildMap {
                if (apiKey.isNotBlank()) put("Authorization", "Bearer $apiKey")
                if (provider == AiProvider.OPENROUTER) {
                    put("HTTP-Referer", "https://github.com/radhakrishna131/Mobile-Jarvis")
                    put("X-Title", "Jarvis")
                }
            }
            return RequestSpec(endpoint, headers, payload)
        }

        internal fun parseGeminiResponse(json: JSONObject): String {
            val candidates = json.optJSONArray("candidates")
                ?: throw IOException("Gemini returned no candidates")
            if (candidates.length() == 0) {
                throw IOException("Gemini returned empty candidates")
            }
            val parts = candidates.getJSONObject(0)
                .optJSONObject("content")
                ?.optJSONArray("parts")
                ?: throw IOException("Gemini candidate missing content parts")
            val text = buildString {
                for (i in 0 until parts.length()) {
                    val part = parts.getJSONObject(i)
                    if (part.optBoolean("thought", false)) continue
                    val value = part.optString("text", "")
                    if (value.isNotEmpty()) append(value)
                }
            }.trim()
            if (text.isEmpty()) throw IOException("Gemini returned empty text")
            return text
        }

        internal fun parseOpenAiResponse(json: JSONObject): String {
            val choices = json.optJSONArray("choices")
                ?: throw IOException("Provider returned no choices")
            if (choices.length() == 0) throw IOException("Provider returned empty choices")
            val message = choices.getJSONObject(0).optJSONObject("message")
                ?: throw IOException("Choice missing message")
            val rawContent = message.opt("content")
            val text = when (rawContent) {
                is String -> rawContent
                is JSONArray -> buildString {
                    for (i in 0 until rawContent.length()) {
                        val item = rawContent.optJSONObject(i) ?: continue
                        if (item.optString("type") == "text" || item.has("text")) {
                            append(item.optString("text", ""))
                        }
                    }
                }
                else -> ""
            }.trim()
            if (text.isEmpty()) throw IOException("Provider returned empty content")
            return text
        }

        internal fun formatError(status: Int, body: String): String {
            val detail = runCatching {
                val obj = JSONObject(body)
                obj.optJSONObject("error")?.optString("message")
                    ?: obj.optString("message").takeIf { it.isNotBlank() }
                    ?: obj.optString("detail").takeIf { it.isNotBlank() }
            }.getOrNull()?.take(180)
            return when (status) {
                401, 403 -> "API key rejected (HTTP $status)${if (detail != null) ": $detail" else ""}"
                404 -> "Model or endpoint not found (HTTP 404)${if (detail != null) ": $detail" else ""}"
                429 -> "Rate limited (HTTP 429)${if (detail != null) ": $detail" else " — wait a moment or try another model"}"
                else -> "Provider HTTP $status${if (detail != null) ": $detail" else ""}"
            }
        }
    }
}
