package inc.`fun`.joyride.skydive

import android.content.SharedPreferences
import inc.`fun`.joyride.AiClient
import inc.`fun`.joyride.AiConfig
import inc.`fun`.joyride.AiConfigStore
import inc.`fun`.joyride.AiProvider
import inc.`fun`.joyride.AiTurn
import inc.`fun`.joyride.AppNotesStore
import inc.`fun`.joyride.ContextMemoryStore
import inc.`fun`.joyride.TasksAndResearchManager
import inc.`fun`.joyride.WireFormat
import inc.`fun`.joyride.WorkflowStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProtocolTest {
    @Test fun rotationPreservesCaptureBudgetAndEvenDimensions() {
        assertEquals(540 to 1212, SkydiveScreenCapture.captureSize(1080, 2426))
        assertEquals(1212 to 540, SkydiveScreenCapture.captureSize(2426, 1080))
        assertEquals(540 to 540, SkydiveScreenCapture.captureSize(1080, 1080))
    }

    @Test fun parsesDirectFencedAndEmbeddedActionsWithClamping() {
        val fenced = """
            Sure, tapping Settings now:
            ```json
            {"thought":"Open settings","say":"Opening Settings","action":"tap","x":900,"y":-10}
            ```
        """.trimIndent()
        val tap = AgentProtocol.parse(fenced, 540, 1212) as AgentAction.Tap
        assertEquals(539, tap.x)
        assertEquals(0, tap.y)
        assertEquals("Opening Settings", tap.say)

        val swipeDir = AgentProtocol.parse("""{"action":"scroll","direction":"up"}""", 540, 1200) as AgentAction.Swipe
        assertEquals(270, swipeDir.fromX)
        assertEquals(270, swipeDir.toX)
        assertTrue(swipeDir.fromY > swipeDir.toY)

        val typed = AgentProtocol.parse(
            """{"action":"type","text":"hello world","x":100,"y":200,"submit":true}""",
            540,
            1200,
        ) as AgentAction.TypeText
        assertEquals("hello world", typed.text)
        assertEquals(100, typed.x)
        assertEquals(200, typed.y)
        assertTrue(typed.submit)

        val done = AgentProtocol.parse("""{"action":"done","say":"Wi-Fi ఆన్ చేశాను","lang":"te-IN"}""", 540, 1200) as AgentAction.Done
        assertEquals("Wi-Fi ఆన్ చేశాను", done.say)
        assertEquals("te-IN", done.lang)

        val tapByElementId = AgentProtocol.parse(
            """{"action":"tap","element_id":2,"say":"Tapping search"}""",
            540,
            1200,
            elementCenters = mapOf(1 to (50 to 50), 2 to (270 to 140)),
        ) as AgentAction.Tap
        assertEquals(270, tapByElementId.x)
        assertEquals(140, tapByElementId.y)

        assertTrue(UiTreeSummary.isVisibleBounds(0, 0, 100, 100, 0, 0, 540, 1200))
        assertFalse(UiTreeSummary.isVisibleBounds(600, 0, 700, 100, 0, 0, 540, 1200))

        assertThrows(IllegalArgumentException::class.java) {
            AgentProtocol.parse("""{"action":"tap","x":10}""", 540, 1200)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AgentProtocol.parse("""{"action":"unknown"}""", 540, 1200)
        }
    }

    @Test fun buildsAndParsesGeminiAndOpenAiCompatiblePayloads() {
        val gemReq = AiClient.buildGeminiRequest(
            baseUrl = "https://generativelanguage.googleapis.com/v1beta/",
            model = "gemini-2.5-flash",
            apiKey = "AIzaTestKey",
            systemPrompt = "sys",
            history = listOf(AiTurn(true, "goal"), AiTurn(false, "{}")),
            userPrompt = "step 2",
            base64Image = "AAAA",
            base64Audio = "V0FW",
        )
        assertEquals("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent", gemReq.endpoint)
        assertEquals("AIzaTestKey", gemReq.headers["x-goog-api-key"])
        assertEquals(0, gemReq.payload.getJSONObject("generationConfig").getJSONObject("thinkingConfig").getInt("thinkingBudget"))
        val proReq = AiClient.buildGeminiRequest(
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            model = "gemini-2.5-pro",
            apiKey = "AIzaTestKey",
            systemPrompt = "sys",
            history = emptyList(),
            userPrompt = "step 1",
            base64Image = null,
        )
        assertFalse(proReq.payload.getJSONObject("generationConfig").has("thinkingConfig"))
        val contents = gemReq.payload.getJSONArray("contents")
        assertEquals(3, contents.length())
        assertEquals(3, contents.getJSONObject(2).getJSONArray("parts").length())
        assertEquals("audio/wav", contents.getJSONObject(2).getJSONArray("parts").getJSONObject(1).getJSONObject("inline_data").getString("mime_type"))

        val gemResp = JSONObject().put(
            "candidates",
            JSONArray().put(
                JSONObject().put(
                    "content",
                    JSONObject().put(
                        "parts",
                        JSONArray()
                            .put(JSONObject().put("thought", true).put("text", "internal reasoning"))
                            .put(JSONObject().put("text", """{"action":"done","say":"Ready"}""")),
                    ),
                ),
            ),
        )
        assertEquals("""{"action":"done","say":"Ready"}""", AiClient.parseGeminiResponse(gemResp))

        val orReq = AiClient.buildOpenAiRequest(
            provider = AiProvider.OPENROUTER,
            baseUrl = "https://openrouter.ai/api/v1",
            model = "google/gemini-2.0-flash-exp:free",
            apiKey = "sk-or-test",
            systemPrompt = "sys",
            history = emptyList(),
            userPrompt = "step 1",
            base64Image = "BBBB",
        )
        assertEquals("https://openrouter.ai/api/v1/chat/completions", orReq.endpoint)
        assertEquals("Bearer sk-or-test", orReq.headers["Authorization"])
        assertEquals("Jarvis", orReq.headers["X-Title"])

        val nvReq = AiClient.buildOpenAiRequest(
            provider = AiProvider.NVIDIA,
            baseUrl = "https://integrate.api.nvidia.com/v1/chat/completions",
            model = "meta/llama-3.2-90b-vision-instruct",
            apiKey = "nvapi-test",
            systemPrompt = "sys",
            history = emptyList(),
            userPrompt = "step 1",
            base64Image = null,
        )
        assertEquals("https://integrate.api.nvidia.com/v1/chat/completions", nvReq.endpoint)

        val openAiResp = JSONObject().put(
            "choices",
            JSONArray().put(
                JSONObject().put(
                    "message",
                    JSONObject().put(
                        "content",
                        JSONArray().put(JSONObject().put("type", "text").put("text", """{"action":"wait","ms":500}""")),
                    ),
                ),
            ),
        )
        assertEquals("""{"action":"wait","ms":500}""", AiClient.parseOpenAiResponse(openAiResp))
    }

    @Test fun configStoreIsolatesKeysPerProviderAndChecksReadiness() {
        val prefs = MemoryPrefs()
        val store = AiConfigStore(prefs, seal = { it }, unseal = { it })
        assertFalse(store.current().isReady())

        store.save(AiConfig(AiProvider.GEMINI, "AIza-123", "gemini-2.5-flash", ""))
        store.save(AiConfig(AiProvider.OPENROUTER, "sk-or-456", "qwen/qwen2.5-vl-72b-instruct:free", ""))
        store.save(AiConfig(AiProvider.NVIDIA, "nvapi-789", "meta/llama-3.2-90b-vision-instruct", ""))

        assertEquals(AiProvider.NVIDIA, store.selectedProvider)
        assertEquals("nvapi-789", store.current().apiKey)
        assertEquals("AIza-123", store.forProvider(AiProvider.GEMINI).apiKey)
        assertEquals("sk-or-456", store.forProvider(AiProvider.OPENROUTER).apiKey)
        assertTrue(store.forProvider(AiProvider.GEMINI).isReady())
        assertEquals("gemini-3.5-flash-lite", store.forProvider(AiProvider.GEMINI).effectiveModel())
        assertEquals("gemini-3.8-live", AiConfig.DEFAULT_LIVE_MODEL)
        assertEquals(15_000L, store.current().effectiveApiTimeoutMs())
        store.apiTimeoutSec = 2
        assertEquals(6, store.apiTimeoutSec)
        store.apiTimeoutSec = 120
        assertEquals(60, store.apiTimeoutSec)

        val customNoKey = AiConfig(AiProvider.CUSTOM, "", "llava", "http://127.0.0.1:11434/v1")
        assertTrue(customNoKey.isReady())
        assertFalse(AiConfig(AiProvider.NVIDIA, "", "meta/llama-3.2-90b-vision-instruct", "").isReady())
    }

    @Test fun wakeWordMatchesJarvisWithOptionalPrefixAndExtractsTrailingCommand() {
        assertEquals("", WakeWordParser.match("jarvis")?.command)
        assertEquals("", WakeWordParser.match("Hey Jarvis!")?.command)
        assertEquals("", WakeWordParser.match("ok, jarvis.")?.command)
        assertEquals("open YouTube", WakeWordParser.match("jarvis open YouTube")?.command)
        assertEquals("turn on Wi-Fi", WakeWordParser.match("Hey Jarvis, turn on Wi-Fi")?.command)
        assertEquals("open settings", WakeWordParser.match("please jarvis open settings")?.command)
        assertEquals("open youtube", WakeWordParser.match("jar vis open youtube")?.command)
        assertEquals("", WakeWordParser.match("Jarvas")?.command)
        assertEquals("scroll down", WakeWordParser.match("hi jarvice scroll down")?.command)

        assertNull(WakeWordParser.match(null))
        assertNull(WakeWordParser.match(""))
        assertNull(WakeWordParser.match("jarvison"))
        assertNull(WakeWordParser.match("open service menu"))
        assertNull(WakeWordParser.match("open settings"))

        assertEquals("open camera", WakeWordParser.matchAny(listOf("open camera", "jervis open camera"))?.command)
        val wav = VoiceController.wrapWav(ByteArray(320), 16_000)
        assertEquals(44 + 320, wav.size)
        assertEquals('R'.code.toByte(), wav[0])
        assertEquals('W'.code.toByte(), wav[8])
    }

    @Test fun instantCommandsParseZeroLlmNavigationScrollTypeAndOpen() {
        val instant = InstantCommands()
        val back = instant.parse("go back", 540, 1200)
        assertNotNull(back)
        assertEquals("back", (back!!.action as AgentAction.PressKey).key)

        val home = instant.parse("go home", 540, 1200)
        assertEquals("home", (home!!.action as AgentAction.PressKey).key)

        val scrollDown = instant.parse("scroll down", 540, 1200)
        val swipe1 = scrollDown!!.action as AgentAction.Swipe
        assertTrue(swipe1.fromY > swipe1.toY)

        // Repeat half the last scroll within 15s
        val repeatMore = instant.parse("a little more", 540, 1200)
        val swipe2 = repeatMore!!.action as AgentAction.Swipe
        assertTrue(swipe2.fromY > swipe2.toY)
        assertTrue((swipe2.fromY - swipe2.toY) < (swipe1.fromY - swipe1.toY))

        val typed = instant.parse("type hello world", 540, 1200)
        assertEquals("hello world", (typed!!.action as AgentAction.TypeText).text)

        val openUrl = instant.parse("open github.com", 540, 1200)
        assertEquals("https://github.com", (openUrl!!.action as AgentAction.OpenUrl).url)

        val openApp = instant.parse("open YouTube", 540, 1200)
        assertEquals("YouTube", (openApp!!.action as AgentAction.OpenApp).app)

        assertNull(instant.parse("send an email to mom about dinner", 540, 1200))
    }

    @Test fun appLauncherValidatesSafeUrlsAndBlocksUnsafeSchemes() {
        val url = AppLauncher.parseOpenTarget("example.com/docs") as AppLauncher.OpenTarget.Url
        assertEquals("https://example.com/docs", url.uri)

        assertTrue(AppLauncher.parseOpenTarget("javascript:alert(1)") is AppLauncher.OpenTarget.Rejected)
        assertTrue(AppLauncher.parseOpenTarget("file:///etc/passwd") is AppLauncher.OpenTarget.Rejected)
        assertTrue(AppLauncher.parseOpenTarget("intent://foo#Intent;end") is AppLauncher.OpenTarget.Rejected)

        val app = AppLauncher.parseOpenTarget("WhatsApp") as AppLauncher.OpenTarget.App
        assertEquals("WhatsApp", app.name)
    }

    @Test fun safetyGateEnforcesDenyFastPathAndRiskyFloor() {
        val searchBox = UiTreeSummary.UiElementInfo(
            id = 1,
            label = "Search chats",
            shortId = "search_src",
            editable = true,
            clickable = true,
            centerX = 270,
            centerY = 120,
            left = 40,
            top = 90,
            right = 500,
            bottom = 150,
        )
        assertEquals(
            SafetyGate.Verdict.Allow,
            SafetyGate.evaluate(
                AgentAction.TypeText("", "", "en", "weather today"),
                searchBox,
                confirmationsEnabled = true,
            ),
        )

        val sendBtn = searchBox.copy(id = 2, label = "Send message", shortId = "send_btn", editable = false)
        assertTrue(
            SafetyGate.evaluate(
                AgentAction.Tap("", "", "en", 270, 120, elementId = 2),
                sendBtn,
                confirmationsEnabled = true,
            ) is SafetyGate.Verdict.Confirm,
        )

        val passField = searchBox.copy(id = 3, label = "Password", shortId = "password_input")
        assertTrue(
            SafetyGate.evaluate(
                AgentAction.TypeText("", "", "en", "secret123"),
                passField,
                confirmationsEnabled = true,
            ) is SafetyGate.Verdict.Confirm,
        )

        assertTrue(
            SafetyGate.evaluate(
                AgentAction.TypeText("", "", "en", "rm -rf /data"),
                searchBox,
                confirmationsEnabled = true,
            ) is SafetyGate.Verdict.Deny,
        )

        assertTrue(
            SafetyGate.evaluate(
                AgentAction.OpenUrl("", "", "en", "javascript:alert(1)"),
                null,
                confirmationsEnabled = true,
            ) is SafetyGate.Verdict.Deny,
        )
    }

    @Test fun appNotesStreamingNdjsonSseDeltasAndTelemetryWork() {
        val notesStore = AppNotesStore(MemoryPrefs())
        notesStore.addNote("WhatsApp", "Keep replies concise")
        val matched = notesStore.notesForApp("com.whatsapp", "WhatsApp")
        assertEquals(listOf("Keep replies concise"), matched)
        assertTrue(notesStore.notesForApp("com.android.settings", "Settings").isEmpty())

        val objs = AgentProtocol.extractAllJsonObjects(
            """{"action":"tap","x":10,"y":20}
               {"action":"type","text":"hi"}""",
        )
        assertEquals(2, objs.size)
        assertEquals("tap", objs[0].getString("action"))
        assertEquals("hi", objs[1].getString("text"))

        val ink = AgentProtocol.parse(
            """{"action":"ink","shape":"circle","x":100,"y":200,"radius":35,"color":"green"}""",
            540,
            1200,
        ) as AgentAction.Ink
        assertEquals("circle", ink.shape)
        assertEquals("green", ink.color)

        val sseGemini = """{"candidates":[{"content":{"parts":[{"text":"{\"action\":\"done\"}"}]}}]}"""
        assertEquals("""{"action":"done"}""", AiClient.extractSseDelta(sseGemini, WireFormat.GEMINI))

        val sseOpenAi = """{"choices":[{"delta":{"content":"{\"action\":\"wait\"}"}}]}"""
        assertEquals("""{"action":"wait"}""", AiClient.extractSseDelta(sseOpenAi, WireFormat.OPENAI_COMPAT))

        val tempLog = File.createTempFile("jarvis-telemetry", ".jsonl").apply { deleteOnExit() }
        tempLog.delete()
        val telemetry = SessionTelemetry(tempLog)
        telemetry.record(
            SessionTelemetry.StepMetrics(
                step = 1,
                provider = "instant",
                model = "regex",
                mode = "act",
                action = "Swipe",
                instantHit = true,
                captureMs = 0,
                inferenceMs = 2,
                safetyMs = 0,
                dispatchMs = 15,
                totalMs = 17,
            ),
        )
        val report = telemetry.summaryReport(5)
        assertTrue(report.contains("Instant fast-path hits: 1/1"))
    }

    @Test fun uiTargetResolverPiiScrubbingAndActionVerifierWork() {
        assertEquals("[redacted]", UiTreeSummary.cleanLabel("sk-1234567890abcdef"))
        assertEquals("[redacted]", UiTreeSummary.cleanLabel("user@example.com"))
        assertEquals("[redacted]", UiTreeSummary.cleanLabel("OTP 482910"))
        assertEquals("Order history", UiTreeSummary.cleanLabel("Order history"))

        val searchBtn = UiTreeSummary.UiElementInfo(
            id = 1,
            label = "Search",
            shortId = "search_btn",
            editable = false,
            clickable = true,
            centerX = 480,
            centerY = 120,
            left = 450,
            top = 90,
            right = 510,
            bottom = 150,
            role = "button",
        )
        val micBtn = searchBtn.copy(id = 2, label = "Voice search", shortId = "mic_btn", centerX = 420, left = 395, right = 445)
        // Model slightly missed Search button by aiming at x=435 near mic; named aim snaps to Search's center (480, 120).
        val aimed = UiTargetResolver.aim(listOf(micBtn, searchBtn), "Search", 435, 120, 540, 1200)
        assertNotNull(aimed)
        assertEquals(480, aimed!!.x)
        assertEquals(120, aimed.y)
        assertEquals(1, aimed.element.id)

        // Editable field preserves interior X so cursor lands where requested.
        val inputField = searchBtn.copy(id = 3, label = "Message", editable = true, centerX = 250, left = 40, right = 460, role = "field")
        val aimedField = UiTargetResolver.aim(listOf(inputField), "Message", 180, 120, 540, 1200)
        assertEquals(180, aimedField!!.x)

        // Visual row ordering filters Sponsored ads when picking ordinal items.
        val sponsored = searchBtn.copy(id = 4, label = "Sponsored Ad Shoe Sale", centerX = 200, centerY = 300, top = 250, bottom = 350, left = 20, right = 500)
        val res1 = searchBtn.copy(id = 5, label = "First Video", centerX = 200, centerY = 450, top = 400, bottom = 500, left = 20, right = 500)
        val res2 = searchBtn.copy(id = 6, label = "Second Video", centerX = 200, centerY = 600, top = 550, bottom = 650, left = 20, right = 500)
        val ordered = UiTargetResolver.ordered(listOf(res2, sponsored, res1), filterAds = true)
        assertEquals(listOf(5, 6), ordered.map { it.id })

        // ActionVerifier: pre-flight switch skip, duplicate blocker, and post-action verification
        val wifiSwitch = searchBtn.copy(id = 7, label = "Wi-Fi", checkable = true, checked = true, role = "switch")
        assertTrue(ActionVerifier.isAlreadySatisfied(wifiSwitch, desiredChecked = true))
        assertFalse(ActionVerifier.isAlreadySatisfied(wifiSwitch, desiredChecked = false))

        val attempts = ActionVerifier.Attempts()
        val sendTap = AgentAction.Tap("", "", "en", 480, 1000, elementId = 8, target = "Send", effect = "send")
        val sendBtn = searchBtn.copy(id = 8, label = "Send", centerY = 1000, top = 970, bottom = 1030)
        assertNull(attempts.claim(sendTap, sendBtn, "send"))
        assertNotNull(attempts.claim(sendTap, sendBtn, "send"))

        val snapBefore = UiTreeSummary.UiSnapshot("", mapOf(7 to wifiSwitch), focusedApp = "com.android.settings")
        val exp = ActionVerifier.buildExpectation(
            AgentAction.Tap("", "", "en", wifiSwitch.centerX, wifiSwitch.centerY, wifiSwitch.id, "Wi-Fi"),
            wifiSwitch,
            snapBefore,
            desiredChecked = false,
        )
        val snapAfter = UiTreeSummary.UiSnapshot("", mapOf(7 to wifiSwitch.copy(checked = false)), focusedApp = "com.android.settings")
        val vr = ActionVerifier.verifyOutcome(exp, snapBefore, snapAfter, frameChanged = true)
        assertTrue(vr.confirmed)

        val clickExp = ActionVerifier.buildExpectation(sendTap, searchBtn, snapBefore, null)
        val unchangedVr = ActionVerifier.verifyOutcome(clickExp, snapBefore, snapBefore, frameChanged = false)
        assertFalse(unchangedVr.confirmed)
        assertTrue(unchangedVr.feedback.contains("No visible change"))
    }

    @Test fun safetyGateHarmlessWhitelistMultilingualRiskAndSendPreviewWork() {
        val navTab = UiTreeSummary.UiElementInfo(
            id = 1,
            label = "Order history",
            shortId = "orders_tab",
            editable = false,
            clickable = true,
            centerX = 120,
            centerY = 1100,
            left = 40,
            top = 1070,
            right = 200,
            bottom = 1130,
        )
        assertEquals(
            SafetyGate.Verdict.Allow,
            SafetyGate.evaluate(AgentAction.Tap("", "", "en", 120, 1100, 1, "Order history"), navTab, confirmationsEnabled = true),
        )

        val hindiPay = navTab.copy(id = 2, label = "भुगतान करें")
        assertTrue(
            SafetyGate.evaluate(AgentAction.Tap("", "", "hi", 120, 1100, 2, "भुगतान करें"), hindiPay, confirmationsEnabled = true) is SafetyGate.Verdict.Confirm,
        )

        val sendBtn = navTab.copy(id = 3, label = "Send")
        val sendVerdict = SafetyGate.evaluate(
            AgentAction.Tap("", "", "en", 120, 1100, 3, "Send", "send"),
            sendBtn,
            confirmationsEnabled = true,
            typedPreview = "See you at 5pm",
        ) as SafetyGate.Verdict.Confirm
        assertTrue(sendVerdict.prompt.contains("See you at 5pm"))
    }

    @Test fun hinglishInstantWorkflowsMemoryAndTasksWork() {
        val instant = InstantCommands()
        val hnScroll = instant.parse("neeche scroll karo", 540, 1200)
        assertNotNull(hnScroll)
        assertTrue((hnScroll!!.action as AgentAction.Swipe).fromY > (hnScroll.action as AgentAction.Swipe).toY)

        val thodaAur = instant.parse("thoda aur", 540, 1200)
        assertNotNull(thodaAur)

        val openDevanagari = instant.parse("सेटिंग्स kholo", 540, 1200)
        assertEquals("Settings", (openDevanagari!!.action as AgentAction.OpenApp).app)

        val item1 = UiTreeSummary.UiElementInfo(1, "First Video", "", false, true, 200, 300, 50, 260, 400, 340)
        val item2 = UiTreeSummary.UiElementInfo(2, "Second Video", "", false, true, 200, 500, 50, 460, 400, 540)
        val ord = instant.parse("play the second video", 540, 1200, elements = listOf(item1, item2))
        assertEquals(2, (ord!!.action as AgentAction.Tap).elementId)

        // Parameterized workflows
        val wfStore = WorkflowStore(MemoryPrefs())
        val saved = wfStore.handleCommand("Save workflow YTSearch as open YouTube | wait for Search | click Search | type {{query}}")
        assertTrue(saved is WorkflowStore.CommandOutcome.Message)
        val run = wfStore.handleCommand("Run workflow YTSearch with lofi beats") as WorkflowStore.CommandOutcome.Execute
        assertEquals(4, run.steps.size)
        assertEquals("type lofi beats", (run.steps[3] as WorkflowStore.ResolvedStep.Instant).text)

        // Sanitized conversation memory + preferences
        val mem = ContextMemoryStore(MemoryPrefs(), seal = { it }, unseal = { it })
        assertNull(ContextMemoryStore.excerpt("type my password 123456"))
        assertNull(ContextMemoryStore.excerpt("email test@example.com"))
        mem.recordOpenedApp("Chrome")
        mem.recordExchange("What is the capital of India?", "New Delhi.")
        assertTrue(mem.handleCommand("Remember my browser is Brave") is ContextMemoryStore.CommandAction.Reply)
        assertEquals("Brave", mem.getPreference("browser"))
        val recalled = mem.handleCommand("What did we discuss about India?") as ContextMemoryStore.CommandAction.Reply
        assertTrue(recalled.text.contains("New Delhi"))
        val prevApp = mem.handleCommand("Open previous app") as ContextMemoryStore.CommandAction.OpenApp
        assertEquals("Chrome", prevApp.appName)

        // Tasks & research parsing
        val tasksMgr = TasksAndResearchManager(
            context = null,
            prefs = MemoryPrefs(),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            fetcher = { topic -> "$topic: Summary from Wikipedia" },
        )
        val rem = tasksMgr.handleCommand("Remind me in 5 minutes to call Alex")
        assertTrue(rem!!.contains("Reminder set for 5m"))
        val res = tasksMgr.handleCommand("Research Mars")
        assertTrue(res!!.contains("Researching \"Mars\""))
        assertTrue(tasksMgr.summaryReport().contains("Summary from Wikipedia"))

        // Regression tests for v0.5.1 fixes (Instagram package visibility + Hinglish chalu karo + app aliases)
        assertEquals("instagram", AppLauncher.normalizeAppQuery("insta"))
        assertEquals("youtube", AppLauncher.normalizeAppQuery("YT"))
        assertEquals("whatsapp", AppLauncher.normalizeAppQuery("wa"))
        val chalu = instant.parse("instagram chalu karo", 540, 1200)
        assertEquals("instagram", (chalu!!.action as AgentAction.OpenApp).app)

        val manifest = File("src/main/AndroidManifest.xml").takeIf { it.exists() }
            ?: File("app/src/main/AndroidManifest.xml")
        assertTrue("Manifest must declare CATEGORY_LAUNCHER in <queries>", manifest.readText().contains("android.intent.category.LAUNCHER"))
    }

    private class MemoryPrefs : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private val removals = mutableSetOf<String>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = this
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removals.add(key) }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) data.clear()
                removals.forEach { data.remove(it) }
                data.putAll(pending)
            }
        }
    }
}
