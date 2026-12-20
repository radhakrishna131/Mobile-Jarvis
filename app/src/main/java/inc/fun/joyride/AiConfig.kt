package inc.`fun`.joyride

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties.BLOCK_MODE_GCM
import android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE
import android.security.keystore.KeyProperties.PURPOSE_DECRYPT
import android.security.keystore.KeyProperties.PURPOSE_ENCRYPT
import inc.`fun`.joyride.skydive.ExecutionMode
import org.json.JSONObject
import java.security.Key
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

enum class WireFormat { GEMINI, OPENAI_COMPAT }

enum class AiProvider(
    val id: String,
    val displayName: String,
    val defaultBaseUrl: String,
    val defaultModel: String,
    val keyHint: String,
    val helpText: String,
    val models: List<String>,
    val wireFormat: WireFormat,
) {
    GEMINI(
        id = "gemini",
        displayName = "Google Gemini",
        defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta",
        defaultModel = "gemini-3.5-flash-lite",
        keyHint = "AIza...",
        helpText = "Free API key from Google AI Studio (aistudio.google.com)",
        models = listOf(
            "gemini-3.5-flash-lite",
            "gemini-3.6-flash",
            "gemini-3.8-flash",
            "gemini-4-hydrogen",
            "gemini-4-neon",
        ),
        wireFormat = WireFormat.GEMINI,
    ),
    OPENROUTER(
        id = "openrouter",
        displayName = "OpenRouter",
        defaultBaseUrl = "https://openrouter.ai/api/v1",
        defaultModel = "google/gemini-2.0-flash-exp:free",
        keyHint = "sk-or-v1-...",
        helpText = "Free vision models (:free) at openrouter.ai/keys",
        models = listOf(
            "google/gemini-2.0-flash-exp:free",
            "qwen/qwen2.5-vl-72b-instruct:free",
            "meta-llama/llama-3.2-11b-vision-instruct:free",
            "nvidia/nemotron-nano-12b-v2-vl:free",
            "openrouter/free",
        ),
        wireFormat = WireFormat.OPENAI_COMPAT,
    ),
    NVIDIA(
        id = "nvidia",
        displayName = "NVIDIA NIM",
        defaultBaseUrl = "https://integrate.api.nvidia.com/v1",
        defaultModel = "meta/llama-3.2-90b-vision-instruct",
        keyHint = "nvapi-...",
        helpText = "Free API credits at build.nvidia.com",
        models = listOf(
            "meta/llama-3.2-90b-vision-instruct",
            "qwen/qwen2.5-vl-7b-instruct",
            "nvidia/llama-3.1-nemotron-nano-vl-8b-v1",
            "meta/llama-3.2-11b-vision-instruct",
        ),
        wireFormat = WireFormat.OPENAI_COMPAT,
    ),
    GROQ(
        id = "groq",
        displayName = "Groq",
        defaultBaseUrl = "https://api.groq.com/openai/v1",
        defaultModel = "meta-llama/llama-4-scout-17b-16e-instruct",
        keyHint = "gsk_...",
        helpText = "Free tier API key at console.groq.com",
        models = listOf(
            "meta-llama/llama-4-scout-17b-16e-instruct",
            "meta-llama/llama-4-maverick-17b-128e-instruct",
        ),
        wireFormat = WireFormat.OPENAI_COMPAT,
    ),
    OPENAI(
        id = "openai",
        displayName = "OpenAI",
        defaultBaseUrl = "https://api.openai.com/v1",
        defaultModel = "gpt-4o-mini",
        keyHint = "sk-...",
        helpText = "API key from platform.openai.com (supports OpenAI Realtime WebSocket)",
        models = listOf(
            "gpt-4o-mini",
            "gpt-4o",
            "gpt-4.1-mini",
        ),
        wireFormat = WireFormat.OPENAI_COMPAT,
    ),
    CUSTOM(
        id = "custom",
        displayName = "Custom (OpenAI-Compatible)",
        defaultBaseUrl = "",
        defaultModel = "",
        keyHint = "API key (optional for local server)",
        helpText = "Any OpenAI-compatible /v1/chat/completions vision endpoint",
        models = emptyList(),
        wireFormat = WireFormat.OPENAI_COMPAT,
    );

    companion object {
        fun fromId(id: String?): AiProvider = entries.firstOrNull { it.id == id } ?: GEMINI
    }
}

data class AiConfig(
    val provider: AiProvider,
    val apiKey: String,
    val model: String,
    val baseUrl: String,
    val voiceReplies: Boolean = true,
    val speechLanguage: String = "",
    val directAudioForGemini: Boolean = true,
    val geminiLiveWebSocket: Boolean = false,
    val liveModel: String = DEFAULT_LIVE_MODEL,
    val realtimeWebSocket: Boolean = false,
    val realtimeModel: String = DEFAULT_REALTIME_MODEL,
    val deciderModel: String = "",
    val confirmRiskyActions: Boolean = true,
    val smartPointerReturn: Boolean = true,
    val persistMemory: Boolean = false,
    val floatingBubbleOverApps: Boolean = false,
    val apiTimeoutSec: Int = DEFAULT_API_TIMEOUT_SEC,
    val executionMode: ExecutionMode = ExecutionMode.ACT,
) {
    fun effectiveBaseUrl(): String = baseUrl.trim().ifEmpty { provider.defaultBaseUrl }.trimEnd('/')

    fun effectiveModel(): String = model.trim().ifEmpty { provider.defaultModel }

    fun effectiveLiveModel(): String = liveModel.trim().ifEmpty { DEFAULT_LIVE_MODEL }

    fun effectiveRealtimeModel(): String = realtimeModel.trim().ifEmpty { DEFAULT_REALTIME_MODEL }

    fun effectiveApiTimeoutMs(): Long = apiTimeoutSec.coerceIn(MIN_API_TIMEOUT_SEC, MAX_API_TIMEOUT_SEC) * 1000L

    fun isReady(): Boolean {
        if (effectiveModel().isBlank() || effectiveBaseUrl().isBlank()) return false
        return provider == AiProvider.CUSTOM || apiKey.isNotBlank()
    }

    companion object {
        const val DEFAULT_LIVE_MODEL = "gemini-3.8-live"
        const val DEFAULT_REALTIME_MODEL = "gpt-realtime-2.1-mini"
        const val DEFAULT_API_TIMEOUT_SEC = 15
        const val MIN_API_TIMEOUT_SEC = 6
        const val MAX_API_TIMEOUT_SEC = 60
    }
}

/** Local encrypted storage for per-provider API keys and model preferences. No login required. */
class AiConfigStore internal constructor(
    private val store: SharedPreferences,
    private val seal: (ByteArray) -> ByteArray,
    private val unseal: (ByteArray) -> ByteArray,
) {
    constructor(context: Context) : this(
        store = context.getSharedPreferences("ai_config", Context.MODE_PRIVATE),
        seal = { plain -> KeyStoreBox.encrypt(plain) },
        unseal = { cipher -> KeyStoreBox.decrypt(cipher) },
    )

    var selectedProvider: AiProvider
        get() = AiProvider.fromId(store.getString(KEY_PROVIDER, AiProvider.GEMINI.id))
        set(value) {
            store.edit().putString(KEY_PROVIDER, value.id).apply()
        }

    var voiceReplies: Boolean
        get() = store.getBoolean(KEY_VOICE_REPLIES, true)
        set(value) {
            store.edit().putBoolean(KEY_VOICE_REPLIES, value).apply()
        }

    var wakeWordEnabled: Boolean
        get() = store.getBoolean(KEY_WAKE_WORD, false)
        set(value) {
            store.edit().putBoolean(KEY_WAKE_WORD, value).apply()
        }

    var speechLanguage: String
        get() = store.getString(KEY_SPEECH_LANG, "").orEmpty()
        set(value) {
            store.edit().putString(KEY_SPEECH_LANG, value.trim()).apply()
        }

    var directAudioForGemini: Boolean
        get() = store.getBoolean(KEY_DIRECT_AUDIO, true)
        set(value) {
            store.edit().putBoolean(KEY_DIRECT_AUDIO, value).apply()
        }

    var geminiLiveWebSocket: Boolean
        get() = store.getBoolean(KEY_GEMINI_LIVE, false)
        set(value) {
            store.edit().putBoolean(KEY_GEMINI_LIVE, value).apply()
        }

    var liveModel: String
        get() {
            val saved = store.getString(KEY_LIVE_MODEL, AiConfig.DEFAULT_LIVE_MODEL).orEmpty().trim()
            return if (saved.isEmpty() || saved.startsWith("gemini-2.5-flash-native-audio")) {
                AiConfig.DEFAULT_LIVE_MODEL
            } else saved
        }
        set(value) {
            store.edit().putString(KEY_LIVE_MODEL, value.trim()).apply()
        }

    var realtimeWebSocket: Boolean
        get() = store.getBoolean(KEY_OPENAI_REALTIME, false)
        set(value) {
            store.edit().putBoolean(KEY_OPENAI_REALTIME, value).apply()
        }

    var realtimeModel: String
        get() = store.getString(KEY_REALTIME_MODEL, AiConfig.DEFAULT_REALTIME_MODEL).orEmpty()
        set(value) {
            store.edit().putString(KEY_REALTIME_MODEL, value.trim()).apply()
        }

    var smartPointerReturn: Boolean
        get() = store.getBoolean(KEY_SMART_POINTER_RETURN, true)
        set(value) {
            store.edit().putBoolean(KEY_SMART_POINTER_RETURN, value).apply()
        }

    var persistMemory: Boolean
        get() = store.getBoolean(KEY_PERSIST_MEMORY, false)
        set(value) {
            store.edit().putBoolean(KEY_PERSIST_MEMORY, value).apply()
        }

    var floatingBubbleOverApps: Boolean
        get() = store.getBoolean(KEY_FLOATING_BUBBLE, false)
        set(value) {
            store.edit().putBoolean(KEY_FLOATING_BUBBLE, value).apply()
        }

    var apiTimeoutSec: Int
        get() = store.getInt(KEY_API_TIMEOUT_SEC, AiConfig.DEFAULT_API_TIMEOUT_SEC)
            .coerceIn(AiConfig.MIN_API_TIMEOUT_SEC, AiConfig.MAX_API_TIMEOUT_SEC)
        set(value) {
            store.edit().putInt(
                KEY_API_TIMEOUT_SEC,
                value.coerceIn(AiConfig.MIN_API_TIMEOUT_SEC, AiConfig.MAX_API_TIMEOUT_SEC),
            ).apply()
        }

    var deciderModel: String
        get() = store.getString(KEY_DECIDER_MODEL, "").orEmpty()
        set(value) {
            store.edit().putString(KEY_DECIDER_MODEL, value.trim()).apply()
        }

    var confirmRiskyActions: Boolean
        get() = store.getBoolean(KEY_CONFIRM_RISKY, true)
        set(value) {
            store.edit().putBoolean(KEY_CONFIRM_RISKY, value).apply()
        }

    var executionMode: ExecutionMode
        get() = ExecutionMode.fromId(store.getString(KEY_EXEC_MODE, ExecutionMode.ACT.id))
        set(value) {
            store.edit().putString(KEY_EXEC_MODE, value.id).apply()
        }

    fun current(): AiConfig = forProvider(selectedProvider)

    fun forProvider(provider: AiProvider): AiConfig {
        val keys = loadKeys()
        val apiKey = keys.optString(provider.id, "")
        val rawModel = store.getString("model_${provider.id}", "").orEmpty().trim()
        val model = when {
            rawModel.isBlank() -> provider.defaultModel
            provider == AiProvider.GEMINI && rawModel in LEGACY_GEMINI_MODELS -> provider.defaultModel
            else -> rawModel
        }
        val baseUrl = store.getString("url_${provider.id}", "").orEmpty().ifBlank { provider.defaultBaseUrl }
        return AiConfig(
            provider = provider,
            apiKey = apiKey,
            model = model,
            baseUrl = baseUrl,
            voiceReplies = voiceReplies,
            speechLanguage = speechLanguage,
            directAudioForGemini = directAudioForGemini,
            geminiLiveWebSocket = geminiLiveWebSocket,
            liveModel = liveModel,
            realtimeWebSocket = realtimeWebSocket,
            realtimeModel = realtimeModel,
            deciderModel = deciderModel,
            confirmRiskyActions = confirmRiskyActions,
            smartPointerReturn = smartPointerReturn,
            persistMemory = persistMemory,
            floatingBubbleOverApps = floatingBubbleOverApps,
            apiTimeoutSec = apiTimeoutSec,
            executionMode = executionMode,
        )
    }

    fun save(config: AiConfig) {
        val keys = loadKeys()
        val trimmedKey = config.apiKey.trim()
        if (trimmedKey.isEmpty()) keys.remove(config.provider.id) else keys.put(config.provider.id, trimmedKey)
        val sealed = Base64.getEncoder().encodeToString(seal(keys.toString().toByteArray(Charsets.UTF_8)))
        store.edit()
            .putString(KEY_PROVIDER, config.provider.id)
            .putString(KEY_SECRETS, sealed)
            .putString("model_${config.provider.id}", config.model.trim())
            .putString("url_${config.provider.id}", config.baseUrl.trim())
            .putBoolean(KEY_VOICE_REPLIES, config.voiceReplies)
            .putString(KEY_SPEECH_LANG, config.speechLanguage.trim())
            .putBoolean(KEY_DIRECT_AUDIO, config.directAudioForGemini)
            .putBoolean(KEY_GEMINI_LIVE, config.geminiLiveWebSocket)
            .putString(KEY_LIVE_MODEL, config.liveModel.trim())
            .putBoolean(KEY_OPENAI_REALTIME, config.realtimeWebSocket)
            .putString(KEY_REALTIME_MODEL, config.realtimeModel.trim())
            .putString(KEY_DECIDER_MODEL, config.deciderModel.trim())
            .putBoolean(KEY_CONFIRM_RISKY, config.confirmRiskyActions)
            .putBoolean(KEY_SMART_POINTER_RETURN, config.smartPointerReturn)
            .putBoolean(KEY_PERSIST_MEMORY, config.persistMemory)
            .putBoolean(KEY_FLOATING_BUBBLE, config.floatingBubbleOverApps)
            .putInt(
                KEY_API_TIMEOUT_SEC,
                config.apiTimeoutSec.coerceIn(AiConfig.MIN_API_TIMEOUT_SEC, AiConfig.MAX_API_TIMEOUT_SEC),
            )
            .putString(KEY_EXEC_MODE, config.executionMode.id)
            .apply()
    }

    private fun loadKeys(): JSONObject {
        val raw = store.getString(KEY_SECRETS, null) ?: return JSONObject()
        return runCatching {
            val bytes = Base64.getDecoder().decode(raw)
            JSONObject(String(unseal(bytes), Charsets.UTF_8))
        }.getOrElse { JSONObject() }
    }

    private object KeyStoreBox {
        private const val ALIAS = "joyride.aikeys"

        private fun key(): Key {
            val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            return keys.getKey(ALIAS, null) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
                init(
                    KeyGenParameterSpec.Builder(ALIAS, PURPOSE_ENCRYPT or PURPOSE_DECRYPT)
                        .setBlockModes(BLOCK_MODE_GCM)
                        .setEncryptionPaddings(ENCRYPTION_PADDING_NONE)
                        .build(),
                )
                generateKey()
            }
        }

        fun encrypt(plain: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            return cipher.iv + cipher.doFinal(plain)
        }

        fun decrypt(data: ByteArray): ByteArray {
            require(data.size > 12)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data.copyOf(12)))
            return cipher.doFinal(data, 12, data.size - 12)
        }
    }

    private companion object {
        const val KEY_PROVIDER = "provider"
        const val KEY_SECRETS = "secrets"
        const val KEY_VOICE_REPLIES = "voice_replies"
        const val KEY_WAKE_WORD = "wake_word"
        const val KEY_SPEECH_LANG = "speech_lang"
        const val KEY_DIRECT_AUDIO = "direct_audio"
        const val KEY_GEMINI_LIVE = "gemini_live"
        const val KEY_LIVE_MODEL = "live_model"
        const val KEY_OPENAI_REALTIME = "openai_realtime"
        const val KEY_REALTIME_MODEL = "realtime_model"
        const val KEY_DECIDER_MODEL = "decider_model"
        const val KEY_CONFIRM_RISKY = "confirm_risky"
        const val KEY_SMART_POINTER_RETURN = "smart_pointer_return"
        const val KEY_PERSIST_MEMORY = "persist_memory"
        const val KEY_FLOATING_BUBBLE = "floating_bubble"
        const val KEY_API_TIMEOUT_SEC = "api_timeout_sec"
        const val KEY_EXEC_MODE = "exec_mode"
        val LEGACY_GEMINI_MODELS = setOf(
            "gemini-2.5-flash",
            "gemini-2.5-flash-lite",
            "gemini-2.0-flash",
            "gemini-2.5-pro",
            "gemini-1.5-flash",
            "gemini-1.5-pro",
        )
    }
}
