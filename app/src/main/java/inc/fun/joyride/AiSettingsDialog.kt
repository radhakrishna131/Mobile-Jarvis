package inc.`fun`.joyride

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import inc.`fun`.joyride.art.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Dark-styled modal dialog to configure a free API key & provider (Gemini, OpenRouter, NVIDIA, Groq, Custom). */
internal object AiSettingsDialog {
    fun show(
        context: Context,
        store: AiConfigStore,
        scope: CoroutineScope,
        onSaved: () -> Unit,
    ): AlertDialog {
        val ink = 0xffe6e6e6.toInt()
        val muted = 0xffa1a1a6.toInt()
        val cardBg = 0xff1c1c1e.toInt()
        val fieldBg = 0xff2c2c2e.toInt()
        val accent = 0xff596fad.toInt()

        var selectedProvider = store.selectedProvider
        var testJob: Job? = null
        val client = AiClient()

        fun roundedBg(color: Int, radiusDp: Int = 12) = GradientDrawable().apply {
            setColor(color)
            cornerRadius = context.dp(radiusDp).toFloat()
        }

        fun sectionLabel(text: String) = TextView(context).apply {
            this.text = text
            textSize = 13f
            setTextColor(muted)
            typeface = Typeface.create(Typeface.DEFAULT, 600, false)
            setPadding(0, context.dp(12), 0, context.dp(6))
        }

        fun styledInput(hint: String, secret: Boolean = false) = EditText(context).apply {
            this.hint = hint
            setHintTextColor(0xff6e6e73.toInt())
            setTextColor(ink)
            textSize = 15f
            background = roundedBg(fieldBg, 12)
            setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
            isSingleLine = true
            inputType = if (secret) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            }
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(20), context.dp(14), context.dp(20), context.dp(10))
            setBackgroundColor(cardBg)
        }

        val providers = AiProvider.entries
        val providerSpinner = Spinner(context).apply {
            background = roundedBg(fieldBg, 12)
            setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
            adapter = object : ArrayAdapter<String>(
                context,
                android.R.layout.simple_spinner_item,
                providers.map { it.displayName },
            ) {
                override fun getView(pos: Int, convertView: View?, parent: android.view.ViewGroup): View {
                    return (super.getView(pos, convertView, parent) as TextView).apply {
                        setTextColor(ink)
                        textSize = 15f
                        setPadding(context.dp(4), context.dp(4), context.dp(4), context.dp(4))
                    }
                }

                override fun getDropDownView(pos: Int, convertView: View?, parent: android.view.ViewGroup): View {
                    return (super.getDropDownView(pos, convertView, parent) as TextView).apply {
                        setBackgroundColor(fieldBg)
                        setTextColor(ink)
                        textSize = 15f
                        setPadding(context.dp(16), context.dp(12), context.dp(16), context.dp(12))
                    }
                }
            }.apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        }

        val helpNote = TextView(context).apply {
            textSize = 12.5f
            setTextColor(0xff8ea2d4.toInt())
            setPadding(0, context.dp(6), 0, 0)
        }

        val keyInput = styledInput("", secret = true)
        var keyVisible = false
        val toggleKeyBtn = Button(context).apply {
            text = "Show"
            isAllCaps = false
            textSize = 12.5f
            setTextColor(ink)
            background = roundedBg(0xff3a3a3c.toInt(), 10)
            minimumHeight = 0
            minimumWidth = 0
            setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
            setOnClickListener {
                keyVisible = !keyVisible
                val sel = keyInput.selectionEnd.coerceAtLeast(0)
                keyInput.inputType = if (keyVisible) {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                } else {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                keyInput.setSelection(sel.coerceAtMost(keyInput.text?.length ?: 0))
                text = if (keyVisible) "Hide" else "Show"
            }
        }
        val keyRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(keyInput, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(toggleKeyBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginStart = context.dp(8)
            })
        }

        val modelInput = styledInput("Model ID")
        val presetRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val presetScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(presetRow)
        }

        val baseUrlLabel = sectionLabel("Base URL")
        val baseUrlInput = styledInput("https://...")

        val voiceCheck = CheckBox(context).apply {
            text = "Speak Jarvis's replies aloud (TTS)"
            isChecked = store.voiceReplies
            setTextColor(ink)
            textSize = 14f
            setPadding(context.dp(4), context.dp(8), 0, context.dp(4))
        }

        val directAudioCheck = CheckBox(context).apply {
            text = "Send raw voice audio to Gemini (best clarity & multilingual)"
            isChecked = store.directAudioForGemini
            setTextColor(ink)
            textSize = 13.5f
            setPadding(context.dp(4), context.dp(4), 0, context.dp(4))
        }

        val liveCheck = CheckBox(context).apply {
            text = "Gemini Live WebSocket (full-duplex voice + barge-in)"
            isChecked = store.geminiLiveWebSocket
            setTextColor(ink)
            textSize = 13.5f
            setPadding(context.dp(4), context.dp(4), 0, context.dp(4))
        }

        val liveModelLabel = sectionLabel("Gemini Live Model")
        val liveModelInput = styledInput(AiConfig.DEFAULT_LIVE_MODEL).apply {
            setText(store.liveModel)
        }

        val realtimeCheck = CheckBox(context).apply {
            text = "OpenAI Realtime WebSocket (gpt-realtime-2.1 + server VAD)"
            isChecked = store.realtimeWebSocket
            setTextColor(ink)
            textSize = 13.5f
            setPadding(context.dp(4), context.dp(4), 0, context.dp(4))
        }

        val realtimeModelLabel = sectionLabel("OpenAI Realtime Model")
        val realtimeModelInput = styledInput(AiConfig.DEFAULT_REALTIME_MODEL).apply {
            setText(store.realtimeModel)
        }

        val deciderModelLabel = sectionLabel("Fast Decider Model (optional)")
        val deciderModelInput = styledInput("e.g. gemini-3.5-flash-lite (blank = local heuristic)").apply {
            setText(store.deciderModel)
        }

        val timeoutLabel = sectionLabel("API Timeout (seconds, 6-60)")
        val timeoutInput = styledInput("15").apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(store.apiTimeoutSec.toString())
        }

        val confirmRiskyCheck = CheckBox(context).apply {
            text = "Confirm risky actions (Send / Delete / Pay / Passwords)"
            isChecked = store.confirmRiskyActions
            setTextColor(ink)
            textSize = 13.5f
            setPadding(context.dp(4), context.dp(4), 0, context.dp(4))
        }

        val smartPointerCheck = CheckBox(context).apply {
            text = "Smart pointer return (idle cursor glides back after click)"
            isChecked = store.smartPointerReturn
            setTextColor(ink)
            textSize = 13.5f
            setPadding(context.dp(4), context.dp(4), 0, context.dp(4))
        }

        val persistMemoryCheck = CheckBox(context).apply {
            text = "Remember conversation history for 7 days (encrypted)"
            isChecked = store.persistMemory
            setTextColor(ink)
            textSize = 13.5f
            setPadding(context.dp(4), context.dp(4), 0, context.dp(4))
        }

        val languageOptions = listOf(
            "" to "Auto (Multilingual)",
            "hi-Latn" to "Hinglish (Hindi + English, Roman script)",
            "en-IN" to "English (India)",
            "en-US" to "English (US)",
            "te-IN" to "Telugu (తెలుగు)",
            "hi-IN" to "Hindi (हिन्दी)",
            "ta-IN" to "Tamil (தமிழ்)",
            "kn-IN" to "Kannada (ಕನ್ನಡ)",
            "ml-IN" to "Malayalam (മലയാളം)",
            "es-ES" to "Spanish (Español)",
            "fr-FR" to "French (Français)",
            "de-DE" to "German (Deutsch)",
            "ar-SA" to "Arabic (العربية)",
            "ja-JP" to "Japanese (日本語)",
            "ko-KR" to "Korean (한국어)",
            "zh-CN" to "Chinese (中文)",
        )
        val langLabel = sectionLabel("Voice Language")
        val langSpinner = Spinner(context).apply {
            background = roundedBg(fieldBg, 12)
            setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
            adapter = object : ArrayAdapter<String>(
                context,
                android.R.layout.simple_spinner_item,
                languageOptions.map { it.second },
            ) {
                override fun getView(pos: Int, convertView: View?, parent: android.view.ViewGroup): View {
                    return (super.getView(pos, convertView, parent) as TextView).apply {
                        setTextColor(ink)
                        textSize = 14.5f
                        setPadding(context.dp(4), context.dp(4), context.dp(4), context.dp(4))
                    }
                }

                override fun getDropDownView(pos: Int, convertView: View?, parent: android.view.ViewGroup): View {
                    return (super.getDropDownView(pos, convertView, parent) as TextView).apply {
                        setBackgroundColor(fieldBg)
                        setTextColor(ink)
                        textSize = 14.5f
                        setPadding(context.dp(16), context.dp(12), context.dp(16), context.dp(12))
                    }
                }
            }.apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            val savedLang = store.speechLanguage
            val idx = languageOptions.indexOfFirst { it.first.equals(savedLang, ignoreCase = true) }
            setSelection(if (idx >= 0) idx else 0)
        }

        val testStatus = TextView(context).apply {
            textSize = 13f
            setTextColor(muted)
            visibility = View.GONE
            setPadding(0, context.dp(8), 0, 0)
        }

        val testButton = Button(context).apply {
            text = "Test connection"
            isAllCaps = false
            textSize = 14f
            setTextColor(Color.WHITE)
            background = roundedBg(accent, 100)
            minimumHeight = context.dp(40)
            setPadding(context.dp(18), context.dp(6), context.dp(18), context.dp(6))
        }

        fun draftConfig(): AiConfig = AiConfig(
            provider = selectedProvider,
            apiKey = keyInput.text.toString().trim(),
            model = modelInput.text.toString().trim(),
            baseUrl = baseUrlInput.text.toString().trim(),
            voiceReplies = voiceCheck.isChecked,
            speechLanguage = languageOptions.getOrNull(langSpinner.selectedItemPosition)?.first.orEmpty(),
            directAudioForGemini = directAudioCheck.isChecked,
            geminiLiveWebSocket = liveCheck.isChecked,
            liveModel = liveModelInput.text.toString().trim().ifBlank { AiConfig.DEFAULT_LIVE_MODEL },
            realtimeWebSocket = realtimeCheck.isChecked,
            realtimeModel = realtimeModelInput.text.toString().trim().ifBlank { AiConfig.DEFAULT_REALTIME_MODEL },
            deciderModel = deciderModelInput.text.toString().trim(),
            confirmRiskyActions = confirmRiskyCheck.isChecked,
            smartPointerReturn = smartPointerCheck.isChecked,
            persistMemory = persistMemoryCheck.isChecked,
            floatingBubbleOverApps = store.floatingBubbleOverApps,
            apiTimeoutSec = timeoutInput.text.toString().trim().toIntOrNull()
                ?.coerceIn(AiConfig.MIN_API_TIMEOUT_SEC, AiConfig.MAX_API_TIMEOUT_SEC)
                ?: AiConfig.DEFAULT_API_TIMEOUT_SEC,
            executionMode = store.executionMode,
        )

        fun refreshLiveVisibility(provider: AiProvider) {
            val isGemini = provider == AiProvider.GEMINI
            val showGeminiLive = isGemini && liveCheck.isChecked
            liveCheck.visibility = if (isGemini) View.VISIBLE else View.GONE
            liveModelLabel.visibility = if (showGeminiLive) View.VISIBLE else View.GONE
            liveModelInput.visibility = if (showGeminiLive) View.VISIBLE else View.GONE

            val isOpenAi = provider == AiProvider.OPENAI
            val showOpenAiRt = isOpenAi && realtimeCheck.isChecked
            realtimeCheck.visibility = if (isOpenAi) View.VISIBLE else View.GONE
            realtimeModelLabel.visibility = if (showOpenAiRt) View.VISIBLE else View.GONE
            realtimeModelInput.visibility = if (showOpenAiRt) View.VISIBLE else View.GONE
        }
        liveCheck.setOnCheckedChangeListener { _, _ -> refreshLiveVisibility(selectedProvider) }
        realtimeCheck.setOnCheckedChangeListener { _, _ -> refreshLiveVisibility(selectedProvider) }

        fun populateProvider(provider: AiProvider) {
            selectedProvider = provider
            val saved = store.forProvider(provider)
            helpNote.text = provider.helpText
            keyInput.hint = provider.keyHint
            keyInput.setText(saved.apiKey)
            modelInput.hint = provider.defaultModel.ifEmpty { "vision-model-id" }
            modelInput.setText(saved.model)
            baseUrlInput.hint = provider.defaultBaseUrl.ifEmpty { "https://your-endpoint/v1" }
            baseUrlInput.setText(saved.baseUrl)
            val showUrl = provider == AiProvider.CUSTOM
            baseUrlLabel.visibility = if (showUrl) View.VISIBLE else View.GONE
            baseUrlInput.visibility = if (showUrl) View.VISIBLE else View.GONE
            directAudioCheck.visibility = if (provider.wireFormat == WireFormat.GEMINI) View.VISIBLE else View.GONE
            refreshLiveVisibility(provider)
            testStatus.visibility = View.GONE

            presetRow.removeAllViews()
            presetScroll.visibility = if (provider.models.isEmpty()) View.GONE else View.VISIBLE
            for (preset in provider.models) {
                val chip = TextView(context).apply {
                    text = preset
                    textSize = 12f
                    setTextColor(ink)
                    background = roundedBg(fieldBg, 100)
                    setPadding(context.dp(12), context.dp(7), context.dp(12), context.dp(7))
                    setOnClickListener { modelInput.setText(preset) }
                }
                presetRow.addView(chip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    marginEnd = context.dp(6)
                })
            }
        }

        providerSpinner.setSelection(providers.indexOf(selectedProvider).coerceAtLeast(0))
        populateProvider(selectedProvider)
        providerSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val chosen = providers[position]
                if (chosen != selectedProvider) populateProvider(chosen)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        testButton.setOnClickListener {
            val draft = draftConfig()
            if (!draft.isReady()) {
                testStatus.setTextColor(0xffff6b6b.toInt())
                testStatus.text = "Enter an API key${if (draft.provider == AiProvider.CUSTOM) ", Base URL," else ""} and model first."
                testStatus.visibility = View.VISIBLE
                return@setOnClickListener
            }
            testJob?.cancel()
            testButton.isEnabled = false
            testButton.alpha = 0.6f
            testStatus.setTextColor(muted)
            testStatus.text = "Testing ${draft.provider.displayName}…"
            testStatus.visibility = View.VISIBLE
            testJob = scope.launch {
                val result = withContext(Dispatchers.IO) { runCatching { client.testConnection(draft) } }
                testButton.isEnabled = true
                testButton.alpha = 1f
                result.onSuccess {
                    testStatus.setTextColor(0xff34d399.toInt())
                    testStatus.text = "Connected to ${draft.effectiveModel()}!"
                }.onFailure { err ->
                    testStatus.setTextColor(0xffff6b6b.toInt())
                    testStatus.text = err.message ?: "Connection failed"
                }
            }
        }

        root.addView(sectionLabel("AI Provider"))
        root.addView(providerSpinner, MATCH_PARENT, WRAP_CONTENT)
        root.addView(helpNote, MATCH_PARENT, WRAP_CONTENT)
        root.addView(sectionLabel("API Key"))
        root.addView(keyRow, MATCH_PARENT, WRAP_CONTENT)
        root.addView(sectionLabel("Vision Model"))
        root.addView(modelInput, MATCH_PARENT, WRAP_CONTENT)
        root.addView(presetScroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = context.dp(8)
        })
        root.addView(baseUrlLabel)
        root.addView(baseUrlInput, MATCH_PARENT, WRAP_CONTENT)
        root.addView(langLabel)
        root.addView(langSpinner, MATCH_PARENT, WRAP_CONTENT)
        root.addView(directAudioCheck, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = context.dp(6)
        })
        root.addView(liveCheck, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = context.dp(4)
        })
        root.addView(liveModelLabel)
        root.addView(liveModelInput, MATCH_PARENT, WRAP_CONTENT)
        root.addView(realtimeCheck, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = context.dp(4)
        })
        root.addView(realtimeModelLabel)
        root.addView(realtimeModelInput, MATCH_PARENT, WRAP_CONTENT)
        root.addView(deciderModelLabel)
        root.addView(deciderModelInput, MATCH_PARENT, WRAP_CONTENT)
        root.addView(timeoutLabel)
        root.addView(timeoutInput, MATCH_PARENT, WRAP_CONTENT)
        root.addView(confirmRiskyCheck, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = context.dp(6)
        })
        root.addView(smartPointerCheck, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = context.dp(4)
        })
        root.addView(persistMemoryCheck, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = context.dp(4)
        })
        root.addView(voiceCheck, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = context.dp(4)
        })
        root.addView(testButton, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            topMargin = context.dp(10)
        })
        root.addView(testStatus, MATCH_PARENT, WRAP_CONTENT)

        val scroll = ScrollView(context).apply { addView(root) }

        val dialog = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("AI Brain Settings")
            .setView(scroll)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                store.save(draftConfig())
                onSaved()
            }
            .create()
        dialog.setOnDismissListener {
            testJob?.cancel()
            client.cancel()
        }
        dialog.show()
        return dialog
    }
}
