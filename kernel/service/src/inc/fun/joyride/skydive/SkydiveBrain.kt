package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import inc.`fun`.joyride.AiClient
import inc.`fun`.joyride.AiConfig
import inc.`fun`.joyride.AiConfigStore
import inc.`fun`.joyride.AiHttpException
import inc.`fun`.joyride.AiProvider
import inc.`fun`.joyride.AiTimeoutException
import inc.`fun`.joyride.AiTurn
import inc.`fun`.joyride.AppNotesStore
import inc.`fun`.joyride.ContextMemoryStore
import inc.`fun`.joyride.GeminiLiveClient
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.OpenAiRealtimeClient
import inc.`fun`.joyride.R
import inc.`fun`.joyride.TasksAndResearchManager
import inc.`fun`.joyride.WireFormat
import inc.`fun`.joyride.WorkflowStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.coroutines.resume

/**
 * Vision-and-action orchestrator with:
 * - Zero-LLM [InstantCommands] fast path
 * - Optional [GeminiLiveClient] bidirectional WebSocket voice + screen streaming
 * - Change-gated [SkydiveScreenCapture] + streamed SSE NDJSON dispatch
 * - [ExecutionMode] enforcement (Act / Guide / Dry-run)
 * - Code-enforced [SafetyGate] + [FastDecider] + confirmation pill
 * - Per-app instructions via [AppNotesStore] and 6-clock telemetry via [SessionTelemetry]
 */
internal class SkydiveBrain(
    private val owner: SkydiveForeground,
    private val task: String,
    private val initialSize: Pair<Int, Int>,
    private val fromVoice: Boolean = false,
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val client = AiClient()
    private val decider = FastDecider(client)
    private val instant = InstantCommands()
    private val attempts = ActionVerifier.Attempts()
    private val voiceIo = VoiceController(owner)
    private val appNotes by lazy { AppNotesStore(owner) }
    private val memoryStore by lazy { ContextMemoryStore(owner) }
    private val workflowStore by lazy { WorkflowStore(owner) }
    private val tasksManager by lazy { TasksAndResearchManager(owner) }
    private val telemetry by lazy { SessionTelemetry(owner) }
    private val voiceMode = task.isBlank() || fromVoice
    private val sessionLock = Any()

    @Volatile
    private var capture: SkydiveScreenCapture? = null

    @Volatile
    private var captureDims: Pair<Int, Int> = initialSize

    @Volatile
    private var lastCursor: Pair<Int, Int>? = null

    @Volatile
    private var lastTypedText: String = ""

    @Volatile
    private var lastTypedApp: String = ""

    @Volatile
    private var liveClient: GeminiLiveClient? = null

    @Volatile
    private var openAiRealtimeClient: OpenAiRealtimeClient? = null

    @Volatile
    private var taskJob: Job? = null

    @Volatile
    private var closed = false

    fun start() {
        scope.launch {
            try {
                val store = AiConfigStore(owner)
                val config = store.current()
                if (!config.isReady()) {
                    finish("Set an API key in Settings first.")
                    return@launch
                }
                if (config.voiceReplies || voiceMode || store.wakeWordEnabled) {
                    voiceIo.initTts()
                }
                val screenCapture = SkydiveScreenCapture(
                    ax = owner.accessibilityService(),
                    targetSize = initialSize,
                    setOverlayHidden = owner::setCaptureHidden,
                )
                capture = screenCapture
                withContext(Dispatchers.Main) {
                    if (!closed) owner.connected(voiceMode)
                }
                // Let overlay attach / optional Home transition settle quickly before first turn.
                delay(if (task.isBlank()) 220L else 120L)
                if (closed) return@launch

                launchSession(initialTask = task.trim(), continueToVoice = voiceMode)
            } catch (_: CancellationException) {
                // Normal shutdown or restart.
            } catch (e: Exception) {
                if (!closed) {
                    Log.w("Jarvis", "Brain error: ${e.message}")
                    finish(e.message?.take(120) ?: "AI session failed")
                }
            }
        }
    }

    fun resize(next: Pair<Int, Int>) {
        captureDims = next
        capture?.resize(next)
    }

    /** Stops the currently running task immediately and starts a fresh session in-place. */
    fun restartSession(newCommand: String) {
        if (closed) return
        Log.i("Jarvis", "Wake word 'jarvis' triggered restart (command='${newCommand.take(40)}')")
        main.post {
            if (!closed) {
                owner.interruptInput()
                owner.clearVisuals()
                owner.announceLocal(if (newCommand.isBlank()) "Listening · Tap to stop" else "\"$newCommand\"")
            }
        }
        client.cancel()
        closeLiveClient()
        synchronized(sessionLock) {
            taskJob?.cancel()
            taskJob = null
        }
        scope.launch {
            delay(150L)
            if (closed) return@launch
            client.reset()
            capture?.resetChangeGate()
            launchSession(initialTask = newCommand.trim(), continueToVoice = true)
        }
    }

    private fun enableWakeMonitor(languageTag: String) {
        voiceIo.startWakeMonitor(languageTag) { command ->
            restartSession(command)
        }
    }

    private fun closeLiveClient() {
        val live = liveClient
        liveClient = null
        runCatching { live?.close() }
        val rt = openAiRealtimeClient
        openAiRealtimeClient = null
        runCatching { rt?.close() }
    }

    private fun launchSession(initialTask: String, continueToVoice: Boolean) {
        synchronized(sessionLock) {
            if (closed) return
            taskJob?.cancel()
            taskJob = scope.launch {
                try {
                    val config = AiConfigStore(owner).current()
                    memoryStore.persistEnabled = config.persistMemory
                    if (!config.isReady()) {
                        finish("Set an API key in Settings first.")
                        return@launch
                    }

                    if (continueToVoice &&
                        config.provider == AiProvider.GEMINI &&
                        config.geminiLiveWebSocket
                    ) {
                        val handled = runLiveVoiceSession(initialTask, config)
                        if (closed || handled) {
                            if (!closed) finish(null)
                            return@launch
                        }
                        enableWakeMonitor(config.speechLanguage)
                    } else if (continueToVoice &&
                        config.provider == AiProvider.OPENAI &&
                        config.realtimeWebSocket
                    ) {
                        val handled = runOpenAiRealtimeSession(initialTask, config)
                        if (closed || handled) {
                            if (!closed) finish(null)
                            return@launch
                        }
                        enableWakeMonitor(config.speechLanguage)
                    }

                    if (initialTask.isNotEmpty()) {
                        main.post {
                            owner.announceLocal("Working · Tap to stop")
                            MainActivity.update(owner.getString(R.string.working))
                        }
                        runTaskLoop(initialTask, config)
                    }
                    if (closed) return@launch
                    if (continueToVoice) {
                        runVoiceLoop()
                    } else {
                        finish(null)
                    }
                } catch (_: CancellationException) {
                    // Superseded by a wake-word restart or service shutdown.
                } catch (e: Exception) {
                    if (!closed) {
                        Log.w("Jarvis", "Session error: ${e.message}")
                        finish(e.message?.take(120) ?: "AI session failed")
                    }
                }
            }
        }
    }

    private suspend fun runLiveVoiceSession(initialTask: String, config: AiConfig): Boolean {
        val initialSnap = captureSnapshot()
        val w = initialSnap?.frame?.width ?: captureDims.first
        val h = initialSnap?.frame?.height ?: captureDims.second
        val pkg = withContext(Dispatchers.Main) { focusedPackageName() }
        val doneSignal = CompletableDeferred<Boolean>()

        main.post {
            owner.announceLocal("Connecting Gemini Live… · Tap to stop")
            MainActivity.update(owner.getString(R.string.listening))
        }

        val live = GeminiLiveClient(
            context = owner,
            config = config,
            screenWidth = w,
            screenHeight = h,
            executionMode = config.executionMode,
            appNotesBlock = buildAppNotesBlock(pkg),
            onStatus = { msg ->
                main.post {
                    if (!closed) owner.announceLocal("$msg · Tap to stop")
                }
            },
            onTranscript = { text ->
                main.post {
                    if (!closed && text.isNotBlank()) owner.announceLocal(text.trim().take(120))
                }
            },
            onAction = { action ->
                val stepStart = SystemClock.elapsedRealtime()
                val tCap0 = stepStart
                val snap = captureSnapshot()
                val tCap1 = SystemClock.elapsedRealtime()
                val epoch = snap?.epoch ?: currentEpoch()
                val frameW = snap?.frame?.width ?: w
                val frameH = snap?.frame?.height ?: h
                val ui = snap?.uiSnapshot ?: UiTreeSummary.UiSnapshot("", emptyMap())

                val outcome = executeAction(
                    action = action,
                    epoch = epoch,
                    captureWidth = frameW,
                    captureHeight = frameH,
                    uiSnapshot = ui,
                    config = config,
                )
                val tEnd = SystemClock.elapsedRealtime()
                telemetry.record(
                    SessionTelemetry.StepMetrics(
                        step = 0,
                        provider = "gemini-live",
                        model = config.effectiveLiveModel(),
                        mode = config.executionMode.id,
                        action = action::class.simpleName ?: "action",
                        instantHit = false,
                        captureMs = tCap1 - tCap0,
                        inferenceMs = 0L,
                        safetyMs = outcome.safetyMs,
                        dispatchMs = outcome.dispatchMs,
                        totalMs = tEnd - stepStart,
                    ),
                )
                val afterSnap = if (outcome.ok) captureSnapshot() else null
                GeminiLiveClient.ToolExecutionResult(
                    result = outcome.message,
                    screenshotJpeg = afterSnap?.frame?.jpeg,
                    finished = outcome.terminal,
                )
            },
            onDone = { msg ->
                main.post { if (!closed) owner.announceLocal(msg) }
                if (!doneSignal.isCompleted) doneSignal.complete(true)
            },
            onError = { err ->
                Log.w("Jarvis", "Live fallback after error: $err")
                if (!doneSignal.isCompleted) doneSignal.complete(false)
            },
        )
        liveClient = live

        val connected = live.connect(
            initialPrompt = initialTask.ifBlank { null },
            initialJpeg = initialSnap?.frame?.jpeg,
        )
        if (!connected) {
            closeLiveClient()
            return false
        }

        // Background frame feeder capped at <= 1 fps and only sent when dHash changes.
        val frameFeeder = scope.launch {
            while (isActive && !closed && !doneSignal.isCompleted) {
                delay(1050L)
                val changedFrame = capture?.captureJpegIfChanged()
                if (changedFrame != null && changedFrame.changed) {
                    live.sendScreenFrame(changedFrame.jpeg)
                }
            }
        }

        val ok = try {
            doneSignal.await()
        } finally {
            frameFeeder.cancel()
            closeLiveClient()
        }
        return ok
    }

    private suspend fun runOpenAiRealtimeSession(initialTask: String, config: AiConfig): Boolean {
        val initialSnap = captureSnapshot()
        val w = initialSnap?.frame?.width ?: captureDims.first
        val h = initialSnap?.frame?.height ?: captureDims.second
        val pkg = withContext(Dispatchers.Main) { focusedPackageName() }
        val contextNotes = buildList {
            buildAppNotesBlock(pkg).takeIf { it.isNotBlank() }?.let(::add)
            memoryStore.describeForPrompt().takeIf { it.isNotBlank() }?.let(::add)
        }.joinToString("\n")
        val doneSignal = CompletableDeferred<Boolean>()

        main.post {
            owner.announceLocal("Connecting OpenAI Realtime… · Tap to stop")
            MainActivity.update(owner.getString(R.string.listening))
        }

        val rt = OpenAiRealtimeClient(
            context = owner,
            config = config,
            screenWidth = w,
            screenHeight = h,
            executionMode = config.executionMode,
            contextNotesBlock = contextNotes,
            onStatus = { msg -> main.post { if (!closed) owner.announceLocal("$msg · Tap to stop") } },
            onTranscript = { text -> main.post { if (!closed && text.isNotBlank()) owner.announceLocal(text.trim().take(120)) } },
            onAction = { action ->
                val stepStart = SystemClock.elapsedRealtime()
                val snap = captureSnapshot()
                val tCap1 = SystemClock.elapsedRealtime()
                val epoch = snap?.epoch ?: currentEpoch()
                val frameW = snap?.frame?.width ?: w
                val frameH = snap?.frame?.height ?: h
                val ui = snap?.uiSnapshot ?: UiTreeSummary.UiSnapshot("", emptyMap())

                val outcome = executeAction(
                    action = action,
                    epoch = epoch,
                    captureWidth = frameW,
                    captureHeight = frameH,
                    uiSnapshot = ui,
                    config = config,
                )
                val tEnd = SystemClock.elapsedRealtime()
                telemetry.record(
                    SessionTelemetry.StepMetrics(
                        step = 0,
                        provider = "openai-realtime",
                        model = config.effectiveRealtimeModel(),
                        mode = config.executionMode.id,
                        action = action::class.simpleName ?: "action",
                        instantHit = false,
                        captureMs = tCap1 - stepStart,
                        inferenceMs = 0L,
                        safetyMs = outcome.safetyMs,
                        dispatchMs = outcome.dispatchMs,
                        totalMs = tEnd - stepStart,
                    ),
                )
                val afterSnap = if (outcome.ok) captureSnapshot() else null
                GeminiLiveClient.ToolExecutionResult(
                    result = outcome.message,
                    screenshotJpeg = afterSnap?.frame?.jpeg,
                    finished = outcome.terminal,
                )
            },
            onDone = { msg ->
                main.post { if (!closed) owner.announceLocal(msg) }
                if (!doneSignal.isCompleted) doneSignal.complete(true)
            },
            onError = { err ->
                Log.w("Jarvis", "OpenAI Realtime fallback after error: $err")
                if (!doneSignal.isCompleted) doneSignal.complete(false)
            },
        )
        openAiRealtimeClient = rt

        val connected = rt.connect(
            initialPrompt = initialTask.ifBlank { null },
            initialJpeg = initialSnap?.frame?.jpeg,
        )
        if (!connected) {
            closeLiveClient()
            return false
        }

        val frameFeeder = scope.launch {
            while (isActive && !closed && !doneSignal.isCompleted) {
                delay(1050L)
                val changedFrame = capture?.captureJpegIfChanged()
                if (changedFrame != null && changedFrame.changed) {
                    rt.sendScreenFrame(changedFrame.jpeg)
                }
            }
        }

        val ok = try {
            doneSignal.await()
        } finally {
            frameFeeder.cancel()
            closeLiveClient()
        }
        return ok
    }

    private suspend fun runVoiceLoop() {
        var idleTimeouts = 0
        while (!closed && scope.isActive) {
            val config = AiConfigStore(owner).current()
            if (!config.isReady()) {
                finish("API key is missing. Update Settings.")
                return
            }
            main.post {
                owner.announceLocal("Listening… · Tap to stop")
                MainActivity.update(owner.getString(R.string.listening))
            }

            voiceIo.pauseWakeMonitor()
            if (config.provider.wireFormat == WireFormat.GEMINI && config.directAudioForGemini) {
                when (
                    val clip = voiceIo.recordAudioCommand(
                        onSpeechStarted = {
                            if (!closed) main.post { owner.announceLocal("Hearing you… · Tap to stop") }
                        },
                        onStillWaiting = {
                            if (!closed) main.post { owner.announceLocal("Listening — speak now · Tap to stop") }
                        },
                    )
                ) {
                    is VoiceController.AudioResult.Clip -> {
                        idleTimeouts = 0
                        main.post {
                            owner.announceLocal("Thinking… · Tap to stop")
                            MainActivity.update(owner.getString(R.string.working))
                        }
                        runTaskLoop(initialGoal = "", config = config, initialAudioWav = clip.wavBytes)
                        continue
                    }
                    VoiceController.AudioResult.NoSpeech -> {
                        idleTimeouts++
                        if (idleTimeouts >= 2) {
                            finish("No voice command heard")
                            return
                        }
                        continue
                    }
                    is VoiceController.AudioResult.Unavailable -> {
                        Log.w("Jarvis", "Direct audio unavailable (${clip.reason}), falling back to SpeechRecognizer")
                    }
                }
            }

            when (val heard = voiceIo.listen(config.speechLanguage) { partial ->
                if (!closed) main.post { owner.announceLocal(partial) }
            }) {
                is VoiceController.ListenResult.Text -> {
                    idleTimeouts = 0
                    val wake = WakeWordParser.match(heard.value)
                    val spoken = (wake?.command ?: heard.value).trim()
                    if (spoken.isEmpty()) {
                        main.post { owner.announceLocal("Listening… · Tap to stop") }
                        continue
                    }
                    if (spoken.lowercase() in STOP_PHRASES) {
                        if (config.voiceReplies) voiceIo.speak("Stopping.")
                        finish(null)
                        return
                    }
                    main.post {
                        owner.announceLocal("\"$spoken\"")
                        MainActivity.update(owner.getString(R.string.working))
                    }
                    runTaskLoop(spoken, config)
                }
                VoiceController.ListenResult.NoMatch -> {
                    idleTimeouts++
                    if (idleTimeouts == 1) {
                        main.post { owner.announceLocal("Listening — say a command") }
                    } else if (idleTimeouts >= 3) {
                        finish("No voice command heard")
                        return
                    }
                }
                is VoiceController.ListenResult.Unavailable -> {
                    finish(heard.reason)
                    return
                }
            }
        }
    }

    private suspend fun runTaskLoop(
        initialGoal: String,
        config: AiConfig,
        initialAudioWav: ByteArray? = null,
    ) {
        client.reset()
        try {
            runTaskLoopInternal(initialGoal, config, initialAudioWav)
        } finally {
            voiceIo.pauseWakeMonitor()
        }
    }

    private suspend fun runTaskLoopInternal(
        initialGoal: String,
        config: AiConfig,
        initialAudioWav: ByteArray? = null,
    ) {
        attempts.reset()
        memoryStore.persistEnabled = config.persistMemory
        val desiredGoalState = if (initialGoal.isNotBlank()) ActionVerifier.desiredStateFromGoal(initialGoal) else null

        // 0. Reminders / Background Research, Conversation Memory, Workflows, and Zero-LLM Instant Commands.
        if (initialGoal.isNotBlank()) {
            tasksManager.handleCommand(initialGoal)?.let { msg ->
                main.post { owner.announceLocal(msg) }
                if (config.voiceReplies) voiceIo.speak(msg, config.speechLanguage)
                return
            }

            memoryStore.handleCommand(initialGoal)?.let { memAction ->
                when (memAction) {
                    is ContextMemoryStore.CommandAction.Reply -> {
                        main.post { owner.announceLocal(memAction.text) }
                        if (config.voiceReplies) voiceIo.speak(memAction.text, config.speechLanguage)
                        return
                    }
                    is ContextMemoryStore.CommandAction.OpenApp -> {
                        val pkg = withContext(Dispatchers.IO) { AppLauncher.openApp(owner, memAction.appName) }
                        val msg = if (pkg != null) "Opening ${memAction.appName}" else "Could not open ${memAction.appName}"
                        main.post { owner.announceLocal(msg) }
                        if (config.voiceReplies) voiceIo.speak(msg, config.speechLanguage)
                        if (pkg != null) return
                    }
                }
            }

            workflowStore.handleCommand(initialGoal)?.let { wfOutcome ->
                when (wfOutcome) {
                    is WorkflowStore.CommandOutcome.Message -> {
                        main.post { owner.announceLocal(wfOutcome.text) }
                        if (config.voiceReplies) voiceIo.speak(wfOutcome.text, config.speechLanguage)
                        return
                    }
                    is WorkflowStore.CommandOutcome.Execute -> {
                        if (executeWorkflow(wfOutcome.name, wfOutcome.steps, config)) return
                    }
                }
            }
        }

        // 1. Zero-LLM Instant Commands fast path (Act / Dry-run).
        if (initialGoal.isNotBlank() && config.executionMode != ExecutionMode.GUIDE) {
            val t0 = SystemClock.elapsedRealtime()
            val needsTree = Regex("""\b(1st|first|2nd|second|3rd|third|4th|fourth|5th|fifth|last|pahla|pehle|doosra|dusra|teesra|tisra|chautha|panchva|aakhiri)\b""", RegexOption.IGNORE_CASE)
                .containsMatchIn(initialGoal)
            val uiElements = if (needsTree) {
                withContext(Dispatchers.Main) { owner.summarizeUi(captureDims.first, captureDims.second).elements.values }
            } else emptyList()
            val match = instant.parse(initialGoal, captureDims.first, captureDims.second, lastCursor, uiElements)
            val tParse = SystemClock.elapsedRealtime()
            if (match != null) {
                val epoch = currentEpoch()
                withContext(Dispatchers.Main) { owner.ensureFrameDims(captureDims.first, captureDims.second) }
                val outcome = executeAction(
                    action = match.action,
                    epoch = epoch,
                    captureWidth = captureDims.first,
                    captureHeight = captureDims.second,
                    uiSnapshot = UiTreeSummary.UiSnapshot("", emptyMap()),
                    config = config,
                    desiredState = desiredGoalState,
                    allowTerminalSkip = !isMultiClauseGoal(initialGoal),
                )
                val tTotal = SystemClock.elapsedRealtime() - t0
                telemetry.record(
                    SessionTelemetry.StepMetrics(
                        step = 1,
                        provider = "instant",
                        model = "regex",
                        mode = config.executionMode.id,
                        action = match.action::class.simpleName ?: "instant",
                        instantHit = true,
                        captureMs = 0L,
                        inferenceMs = tParse - t0,
                        safetyMs = outcome.safetyMs,
                        dispatchMs = outcome.dispatchMs,
                        totalMs = tTotal,
                    ),
                )
                if (outcome.ok) {
                    val spoken = match.action.say.ifBlank { match.summary }
                    main.post { owner.announceLocal(spoken) }
                    if (config.voiceReplies) voiceIo.speak(spoken, config.speechLanguage)
                    return
                }
            }
        }

        val history = ArrayDeque<AiTurn>()
        val recentSigs = ArrayDeque<String>()
        var noProgressSteps = 0
        // Start barge-in wake monitor ONLY when entering the slower AI vision-action loop (never for 20ms instant commands).
        if (voiceMode || AiConfigStore(owner).wakeWordEnabled) {
            enableWakeMonitor(config.speechLanguage)
        }
        val effectiveGoalLabel = initialGoal.ifBlank { "user's spoken audio request from step 1" }
        var currentPrompt = if (initialAudioWav != null) {
            "Listen carefully to the user's attached voice audio (any language or accent). " +
                "Understand their request, inspect the screenshot, and perform the first step. " +
                "If the user asked to stop/cancel/exit, respond with action=\"done\"."
        } else {
            "User goal: $initialGoal\nInspect the screenshot and perform the next step."
        }

        for (step in 1..MAX_STEPS) {
            if (closed || !scope.isActive) return
            val stepStart = SystemClock.elapsedRealtime()

            val tCap0 = SystemClock.elapsedRealtime()
            val snapshot = captureSnapshot() ?: run {
                delay(500L)
                captureSnapshot()
            }
            val tCap1 = SystemClock.elapsedRealtime()

            val frame = snapshot?.frame
            val epoch = snapshot?.epoch ?: currentEpoch()
            val uiSnapshot = snapshot?.uiSnapshot ?: withContext(Dispatchers.Main) {
                owner.summarizeUi(captureDims.first, captureDims.second)
            }
            val frameW = frame?.width ?: captureDims.first
            val frameH = frame?.height ?: captureDims.second
            val mode = config.executionMode
            val pkg = withContext(Dispatchers.Main) { focusedPackageName() }
            val notesBlock = buildAppNotesBlock(pkg)
            val memBlock = memoryStore.describeForPrompt()
            val system = buildString {
                append(AgentProtocol.systemPrompt(frameW, frameH, mode, config.speechLanguage))
                if (notesBlock.isNotBlank()) {
                    append('\n').append(notesBlock)
                }
                if (memBlock.isNotBlank()) {
                    append('\n').append(memBlock)
                }
            }
            val changeNote = when {
                frame == null -> "\n[Screenshot temporarily unavailable — use the visible UI elements list below]"
                step > 1 && !frame.changed -> "\n[Screen unchanged since last step]"
                else -> ""
            }
            val stepPrompt = "$currentPrompt$changeNote\n\nStep $step/$MAX_STEPS\n${uiSnapshot.text}"
            val stepAudio = if (step == 1) initialAudioWav else null
            val sendImage = if (frame != null && (step == 1 || frame.changed)) frame.jpeg else null

            // Stream SSE line-by-line with strict wall-clock API timeout.
            val streamChannel = Channel<AgentAction>(Channel.UNLIMITED)
            val tInf0 = SystemClock.elapsedRealtime()
            val hardTimeoutMs = config.effectiveApiTimeoutMs() + 1_500L
            val streamDeferred = scope.async(Dispatchers.IO) {
                try {
                    runCatching {
                        client.completeStreaming(
                            config = config,
                            systemPrompt = system,
                            history = history.toList(),
                            userPrompt = stepPrompt,
                            jpegBytes = sendImage,
                            audioWavBytes = stepAudio,
                            onJsonObject = { obj ->
                                AgentProtocol.parseJsonObject(
                                    obj,
                                    frameW,
                                    frameH,
                                    uiSnapshot.elementCenters,
                                )?.let { streamChannel.trySend(it) }
                            },
                        )
                    }.getOrElse { streamErr ->
                        if (closed || streamErr is CancellationException || streamErr is AiTimeoutException) {
                            throw streamErr
                        }
                        if (streamErr is AiHttpException && streamErr.status in setOf(401, 403, 404)) {
                            throw streamErr
                        }
                        Log.w("Jarvis", "SSE stream fallback to buffered request: ${streamErr.message}")
                        client.complete(
                            config = config,
                            systemPrompt = system,
                            history = history.toList(),
                            userPrompt = stepPrompt,
                            jpegBytes = sendImage,
                            audioWavBytes = stepAudio,
                        )
                    }
                } finally {
                    streamChannel.close()
                }
            }

            var dispatchedCount = 0
            var lastActionName = ""
            var lastActionSig = ""
            var lastOutcome: ExecOutcome? = null
            var lastSafetyMs = 0L
            var totalDispatchMs = 0L
            var abortStreamLoop = false

            val timedOut = kotlinx.coroutines.withTimeoutOrNull(hardTimeoutMs) {
                for (action in streamChannel) {
                    if (closed || !scope.isActive || abortStreamLoop) continue
                    dispatchedCount++
                    lastActionName = action::class.simpleName ?: "action"
                    lastActionSig = actionSignature(action)

                    if (action.say.isNotBlank() && action !is AgentAction.Done && action !is AgentAction.Ask) {
                        main.post { owner.announceLocal(action.say) }
                    }

                    when (action) {
                        is AgentAction.Done -> {
                            val finalText = action.say.ifBlank { "Done" }
                            memoryStore.recordExchange(effectiveGoalLabel, finalText)
                            main.post { owner.announceLocal(finalText) }
                            if (config.voiceReplies) voiceIo.speak(finalText, action.lang)
                            val tEnd = SystemClock.elapsedRealtime()
                            telemetry.record(
                                SessionTelemetry.StepMetrics(
                                    step = step,
                                    provider = config.provider.id,
                                    model = config.effectiveModel(),
                                    mode = mode.id,
                                    action = "Done",
                                    instantHit = false,
                                    captureMs = tCap1 - tCap0,
                                    inferenceMs = tEnd - tInf0,
                                    safetyMs = 0L,
                                    dispatchMs = totalDispatchMs,
                                    totalMs = tEnd - stepStart,
                                ),
                            )
                            runCatching { streamDeferred.await() }
                            return@withTimeoutOrNull false
                        }
                        is AgentAction.Ask -> {
                            main.post { owner.announceLocal(action.say) }
                            if (config.voiceReplies) voiceIo.speak(action.say, action.lang)
                            runCatching { streamDeferred.await() }
                            if (!voiceMode) {
                                finish(action.say)
                                return@withTimeoutOrNull false
                            }
                            if (config.provider.wireFormat == WireFormat.GEMINI && config.directAudioForGemini) {
                                when (val replyClip = voiceIo.recordAudioCommand()) {
                                    is VoiceController.AudioResult.Clip -> {
                                        runTaskLoop("", config, replyClip.wavBytes)
                                        return@withTimeoutOrNull false
                                    }
                                    is VoiceController.AudioResult.Unavailable -> Unit
                                    VoiceController.AudioResult.NoSpeech -> return@withTimeoutOrNull false
                                }
                            }
                            when (val answer = voiceIo.listen(config.speechLanguage)) {
                                is VoiceController.ListenResult.Text -> {
                                    currentPrompt = "User answered: ${answer.value}\nContinue goal: $effectiveGoalLabel"
                                    abortStreamLoop = true
                                }
                                is VoiceController.ListenResult.Unavailable -> {
                                    finish(answer.reason)
                                    return@withTimeoutOrNull false
                                }
                                VoiceController.ListenResult.NoMatch -> return@withTimeoutOrNull false
                            }
                        }
                        else -> {
                            val activeEpoch = if (dispatchedCount == 1) epoch else (currentEpoch().takeIf { it >= 0 } ?: epoch)
                            val outcome = executeAction(
                                action = action,
                                epoch = activeEpoch,
                                captureWidth = frameW,
                                captureHeight = frameH,
                                uiSnapshot = uiSnapshot,
                                config = config,
                                desiredState = desiredGoalState,
                                allowTerminalSkip = !isMultiClauseGoal(effectiveGoalLabel),
                            )
                            if (outcome.terminal) {
                                main.post { owner.announceLocal(outcome.message) }
                                if (config.voiceReplies) voiceIo.speak(outcome.message, action.lang)
                                return@withTimeoutOrNull false
                            }
                            lastOutcome = outcome
                            lastSafetyMs += outcome.safetyMs
                            totalDispatchMs += outcome.dispatchMs
                            if (!outcome.ok) {
                                abortStreamLoop = true
                            }
                        }
                    }
                }
                true
            }

            if (timedOut == null) {
                client.cancel()
                streamDeferred.cancel()
                client.reset()
                val msg = "API timed out (${config.apiTimeoutSec}s) - ready for next command"
                main.post { owner.announceLocal(msg) }
                if (config.voiceReplies) voiceIo.speak("Request timed out.", config.speechLanguage)
                return
            }
            if (timedOut == false) return

            val rawReply = try {
                kotlinx.coroutines.withTimeoutOrNull(hardTimeoutMs) { streamDeferred.await() }
            } catch (e: AiTimeoutException) {
                client.cancel()
                client.reset()
                val msg = "API timed out (${config.apiTimeoutSec}s) - ready for next command"
                main.post { owner.announceLocal(msg) }
                if (config.voiceReplies) voiceIo.speak("Request timed out.", config.speechLanguage)
                return
            }
            if (rawReply == null) {
                client.cancel()
                streamDeferred.cancel()
                client.reset()
                val msg = "API timed out (${config.apiTimeoutSec}s) - ready for next command"
                main.post { owner.announceLocal(msg) }
                if (config.voiceReplies) voiceIo.speak("Request timed out.", config.speechLanguage)
                return
            }
            val tInf1 = SystemClock.elapsedRealtime()
            if (closed || !scope.isActive) return

            if (dispatchedCount == 0) {
                val fallback = runCatching {
                    AgentProtocol.parse(rawReply, frameW, frameH, uiSnapshot.elementCenters)
                }.getOrElse { parseErr ->
                    Log.w("Jarvis", "Action parse failed on step $step: ${parseErr.message}")
                    noProgressSteps++
                    if (noProgressSteps >= 2) {
                        val msg = "Could not understand AI reply - ready for next command"
                        main.post { owner.announceLocal(msg) }
                        if (config.voiceReplies) voiceIo.speak("Could not finish that task.", config.speechLanguage)
                        return
                    }
                    appendTurn(history, AiTurn(true, "Step $step: ${uiSnapshot.text}"))
                    appendTurn(history, AiTurn(false, rawReply.take(400)))
                    currentPrompt = "Your previous reply could not be parsed (${parseErr.message}). " +
                        "Reply ONLY with valid JSON matching the schema for: $effectiveGoalLabel"
                    continue
                }
                if (fallback.say.isNotBlank() && fallback !is AgentAction.Done && fallback !is AgentAction.Ask) {
                    main.post { owner.announceLocal(fallback.say) }
                }
                when (fallback) {
                    is AgentAction.Done -> {
                        val finalText = fallback.say.ifBlank { "Done" }
                        memoryStore.recordExchange(effectiveGoalLabel, finalText)
                        main.post { owner.announceLocal(finalText) }
                        if (config.voiceReplies) voiceIo.speak(finalText, fallback.lang)
                        return
                    }
                    is AgentAction.Ask -> {
                        main.post { owner.announceLocal(fallback.say) }
                        if (config.voiceReplies) voiceIo.speak(fallback.say, fallback.lang)
                        if (!voiceMode) {
                            finish(fallback.say)
                            return
                        }
                        when (val answer = voiceIo.listen(config.speechLanguage)) {
                            is VoiceController.ListenResult.Text -> {
                                currentPrompt = "User answered: ${answer.value}\nContinue goal: $effectiveGoalLabel"
                            }
                            is VoiceController.ListenResult.Unavailable -> {
                                finish(answer.reason)
                                return
                            }
                            VoiceController.ListenResult.NoMatch -> return
                        }
                    }
                    else -> {
                        val outcome = executeAction(fallback, epoch, frameW, frameH, uiSnapshot, config, desiredGoalState, allowTerminalSkip = !isMultiClauseGoal(effectiveGoalLabel))
                        if (outcome.terminal) {
                            main.post { owner.announceLocal(outcome.message) }
                            if (config.voiceReplies) voiceIo.speak(outcome.message, fallback.lang)
                            return
                        }
                        lastActionName = fallback::class.simpleName ?: "action"
                        lastActionSig = actionSignature(fallback)
                        lastOutcome = outcome
                        lastSafetyMs += outcome.safetyMs
                        totalDispatchMs += outcome.dispatchMs
                    }
                }
            }

            val outcome = lastOutcome
            val resultNote = outcome?.message?.take(140) ?: "no action executed"
            appendTurn(history, AiTurn(true, "Goal: $effectiveGoalLabel (step $step)"))
            appendTurn(history, AiTurn(false, "Ran $lastActionName -> $resultNote"))

            val tEnd = SystemClock.elapsedRealtime()
            telemetry.record(
                SessionTelemetry.StepMetrics(
                    step = step,
                    provider = config.provider.id,
                    model = config.effectiveModel(),
                    mode = mode.id,
                    action = lastActionName.ifBlank { "multi" },
                    instantHit = false,
                    captureMs = tCap1 - tCap0,
                    inferenceMs = (tInf1 - tInf0 - totalDispatchMs - lastSafetyMs).coerceAtLeast(0L),
                    safetyMs = lastSafetyMs,
                    dispatchMs = totalDispatchMs,
                    totalMs = tEnd - stepStart,
                ),
            )

            // Circuit breaker: stop if AI repeats the exact same action 3 times or makes zero progress twice.
            val madeNoProgress = outcome == null || !outcome.ok || lastActionName == "Wait" || outcome.message.contains("No visible change")
            if (madeNoProgress) {
                noProgressSteps++
            } else {
                noProgressSteps = 0
            }
            if (lastActionSig.isNotEmpty()) {
                val repeats = recentSigs.count { it == lastActionSig }
                recentSigs.addLast(lastActionSig)
                while (recentSigs.size > 4) recentSigs.removeFirst()
                if (repeats >= 2) {
                    val stopMsg = "Stopped repeating the same action - ready for next command"
                    main.post { owner.announceLocal(stopMsg) }
                    if (config.voiceReplies) voiceIo.speak("I stopped repeating that step.", config.speechLanguage)
                    return
                }
                if (repeats == 1 && madeNoProgress) {
                    currentPrompt = "STOP repeating $lastActionSig — it produced no change. Try a different button/action or return action=\"done\" for goal: $effectiveGoalLabel"
                    continue
                }
            }
            if (noProgressSteps >= 3) {
                val stopMsg = "No progress after 3 steps - ready for next command"
                main.post { owner.announceLocal(stopMsg) }
                if (config.voiceReplies) voiceIo.speak("No progress. Ready for the next command.", config.speechLanguage)
                return
            }

            if (outcome != null && !abortStreamLoop && currentPrompt.isNotBlank()) {
                currentPrompt = nextPrompt(effectiveGoalLabel, outcome.message, outcome.ok)
            } else if (outcome != null && abortStreamLoop) {
                currentPrompt = "Previous action stopped (${outcome.message}). Inspect the current screen and continue goal: $effectiveGoalLabel"
            }
        }

        val limitMsg = "Stopped after $MAX_STEPS steps."
        main.post { owner.announceLocal(limitMsg) }
        if (config.voiceReplies) voiceIo.speak(limitMsg)
    }

    private suspend fun executeWorkflow(
        name: String,
        steps: List<WorkflowStore.ResolvedStep>,
        config: AiConfig,
    ): Boolean {
        main.post { owner.announceLocal("Running workflow \"$name\"…") }
        for (wfStep in steps) {
            if (closed || !scope.isActive) return false
            when (wfStep) {
                is WorkflowStore.ResolvedStep.Wait -> delay(wfStep.ms)
                is WorkflowStore.ResolvedStep.WaitForLabel -> {
                    var found: UiTreeSummary.UiElementInfo? = null
                    repeat(20) {
                        if (found != null || closed) return@repeat
                        val snap = withContext(Dispatchers.Main) { owner.summarizeUi(captureDims.first, captureDims.second) }
                        found = WorkflowStore.findMatchingLabel(snap, wfStep.label)
                        if (found == null) delay(200L)
                    }
                    if (found == null) {
                        main.post { owner.announceLocal("Workflow paused: \"${wfStep.label}\" did not appear") }
                        return false
                    }
                }
                is WorkflowStore.ResolvedStep.ExpectLabel -> {
                    val snap = withContext(Dispatchers.Main) { owner.summarizeUi(captureDims.first, captureDims.second) }
                    if (WorkflowStore.findMatchingLabel(snap, wfStep.label) == null) {
                        main.post { owner.announceLocal("Workflow stopped: expected \"${wfStep.label}\"") }
                        return false
                    }
                }
                is WorkflowStore.ResolvedStep.ClickLabel -> {
                    val snap = captureSnapshot() ?: return false
                    val el = WorkflowStore.findMatchingLabel(snap.uiSnapshot, wfStep.label) ?: return false
                    val tap = AgentAction.Tap("Workflow tap", "Tapping ${el.label}", "", el.centerX, el.centerY, el.id, el.label)
                    val out = executeAction(tap, snap.epoch, snap.frame.width, snap.frame.height, snap.uiSnapshot, config)
                    if (!out.ok) return false
                }
                is WorkflowStore.ResolvedStep.Instant -> {
                    val match = instant.parse(wfStep.text, captureDims.first, captureDims.second, lastCursor) ?: return false
                    val snap = captureSnapshot()
                    val out = executeAction(
                        action = match.action,
                        epoch = snap?.epoch ?: currentEpoch(),
                        captureWidth = snap?.frame?.width ?: captureDims.first,
                        captureHeight = snap?.frame?.height ?: captureDims.second,
                        uiSnapshot = snap?.uiSnapshot ?: UiTreeSummary.UiSnapshot("", emptyMap()),
                        config = config,
                    )
                    if (!out.ok) return false
                }
            }
        }
        val doneMsg = "Completed workflow \"$name\"."
        main.post { owner.announceLocal(doneMsg) }
        if (config.voiceReplies) voiceIo.speak(doneMsg, config.speechLanguage)
        return true
    }

    private data class ExecOutcome(
        val ok: Boolean,
        val message: String,
        val terminal: Boolean = false,
        val safetyMs: Long = 0L,
        val dispatchMs: Long = 0L,
    )

    private suspend fun executeAction(
        action: AgentAction,
        epoch: Long,
        captureWidth: Int,
        captureHeight: Int,
        uiSnapshot: UiTreeSummary.UiSnapshot,
        config: AiConfig,
        desiredState: Boolean? = null,
        allowTerminalSkip: Boolean = true,
    ): ExecOutcome {
        when (action) {
            is AgentAction.Done -> return ExecOutcome(true, action.say.ifBlank { "Done" }, terminal = true)
            is AgentAction.Ask -> return ExecOutcome(true, action.say)
            is AgentAction.Wait -> {
                val t0 = SystemClock.elapsedRealtime()
                delay(action.ms)
                return ExecOutcome(true, "Waited ${action.ms}ms", dispatchMs = SystemClock.elapsedRealtime() - t0)
            }
            is AgentAction.Ink -> {
                val t0 = SystemClock.elapsedRealtime()
                val ok = withContext(Dispatchers.Main) {
                    owner.overlays()?.drawGuideAction(action, captureWidth, captureHeight) ?: false
                }
                if (action.say.isNotBlank() && config.voiceReplies) {
                    voiceIo.speak(action.say, action.lang)
                }
                return ExecOutcome(ok, "ink(${action.shape})", dispatchMs = SystemClock.elapsedRealtime() - t0)
            }
            else -> Unit
        }

        // Smart Snap-to-Control (jiwa aim()): snap Tap / DoubleTap / LongPress / TypeText to matched accessible control.
        val snappedAction = snapActionToControl(action, uiSnapshot, captureWidth, captureHeight)
        val targetElement = resolveTargetElement(snappedAction, uiSnapshot)

        // Pre-flight state check: skip tapping switch/checkbox/radio already in requested state.
        if ((snappedAction is AgentAction.Tap || snappedAction is AgentAction.DoubleTap) &&
            ActionVerifier.isAlreadySatisfied(targetElement, desiredState)
        ) {
            val stateWord = if (desiredState == true) "already ON" else "already OFF"
            return ExecOutcome(
                ok = true,
                message = "\"${targetElement?.label.orEmpty()}\" is $stateWord.",
                terminal = allowTerminalSkip,
            )
        }

        // Update remembered pointer location for follow-up instant commands.
        when (snappedAction) {
            is AgentAction.Tap -> lastCursor = snappedAction.x to snappedAction.y
            is AgentAction.DoubleTap -> lastCursor = snappedAction.x to snappedAction.y
            is AgentAction.LongPress -> lastCursor = snappedAction.x to snappedAction.y
            is AgentAction.TypeText -> if (snappedAction.x != null && snappedAction.y != null) {
                lastCursor = snappedAction.x to snappedAction.y
            }
            else -> Unit
        }

        val mode = config.executionMode
        if (mode == ExecutionMode.GUIDE) {
            previewActionAsGuide(snappedAction, captureWidth, captureHeight)
            if (snappedAction.say.isNotBlank() && config.voiceReplies) {
                voiceIo.speak(snappedAction.say, snappedAction.lang)
            }
            return ExecOutcome(true, "Guide shown (touch suppressed in Guide mode)")
        }

        val currentApp = uiSnapshot.focusedApp
        val typedPreview = if (lastTypedApp.isNotEmpty() && lastTypedApp == currentApp) lastTypedText else null

        val tSafety0 = SystemClock.elapsedRealtime()
        val verdict = withContext(Dispatchers.IO) {
            SafetyGate.evaluate(
                action = snappedAction,
                targetElement = targetElement,
                confirmationsEnabled = config.confirmRiskyActions && mode == ExecutionMode.ACT,
                config = config,
                decider = decider,
                typedPreview = typedPreview,
            )
        }
        when (verdict) {
            is SafetyGate.Verdict.Deny -> {
                val safetyMs = SystemClock.elapsedRealtime() - tSafety0
                main.post { owner.announceLocal("Blocked: ${verdict.reason}") }
                return ExecOutcome(false, "Blocked: ${verdict.reason}", safetyMs = safetyMs)
            }
            is SafetyGate.Verdict.Confirm -> {
                previewCoordsForAction(snappedAction, captureWidth, captureHeight)
                main.post { owner.announceLocal(verdict.prompt) }
                if (config.voiceReplies) voiceIo.speak(verdict.prompt, snappedAction.lang)
                val approved = owner.overlays()?.confirmRiskyAction(verdict.prompt) ?: false
                val safetyMs = SystemClock.elapsedRealtime() - tSafety0
                if (!approved) {
                    return ExecOutcome(false, "Cancelled by user (${verdict.reason})", safetyMs = safetyMs)
                }
            }
            SafetyGate.Verdict.Allow -> Unit
        }
        val safetyMs = SystemClock.elapsedRealtime() - tSafety0

        if (mode == ExecutionMode.DRY_RUN) {
            previewActionAsGuide(snappedAction, captureWidth, captureHeight)
            delay(450L)
            return ExecOutcome(true, "Dry-run preview: ${snappedAction::class.simpleName}", safetyMs = safetyMs)
        }

        // Duplicate mutating-action blocker (Attempts) — ONLY claim right before real ACT dispatch.
        val actionEffect = when (snappedAction) {
            is AgentAction.Tap -> snappedAction.effect
            is AgentAction.DoubleTap -> snappedAction.effect
            is AgentAction.LongPress -> snappedAction.effect
            is AgentAction.TypeText -> snappedAction.effect
            else -> ""
        }
        attempts.claim(snappedAction, targetElement, actionEffect)?.let { dupReason ->
            main.post { owner.announceLocal(dupReason) }
            return ExecOutcome(false, dupReason, safetyMs = safetyMs)
        }

        // Ensure frame dims are set before instant gestures/taps that skipped screenshot capture.
        withContext(Dispatchers.Main) { owner.ensureFrameDims(captureWidth, captureHeight) }

        // Pre-tap freshness check (select()/stale()): ensure control did not vanish while waiting/confirming.
        if ((snappedAction is AgentAction.Tap || snappedAction is AgentAction.DoubleTap || snappedAction is AgentAction.LongPress) &&
            targetElement != null && uiSnapshot.elements.isNotEmpty()
        ) {
            val freshUi = withContext(Dispatchers.Main) { owner.summarizeUi(captureWidth, captureHeight) }
            if (freshUi.elements.isNotEmpty() && !ActionVerifier.isStillPresent(targetElement, freshUi)) {
                return ExecOutcome(false, "Screen changed before tap (${targetElement.label}); re-inspecting.", safetyMs = safetyMs)
            }
        }

        val expectation = ActionVerifier.buildExpectation(snappedAction, targetElement, uiSnapshot, desiredState)

        // ACT mode execution
        val tDisp0 = SystemClock.elapsedRealtime()
        var ok = false
        var detail = snappedAction::class.simpleName ?: "action"

        when (snappedAction) {
            is AgentAction.OpenApp -> {
                val pkg = withContext(Dispatchers.IO) { AppLauncher.openApp(owner, snappedAction.app) }
                ok = pkg != null
                if (ok) memoryStore.recordOpenedApp(snappedAction.app)
                detail = if (pkg != null) "open_app(${snappedAction.app} -> $pkg)" else "open_app(${snappedAction.app} not found)"
                delay(if (ok) 500L else 100L)
            }
            is AgentAction.OpenUrl -> {
                ok = withContext(Dispatchers.IO) { AppLauncher.openUrl(owner, snappedAction.url) }
                detail = "open_url(${snappedAction.url})"
                delay(if (ok) 500L else 100L)
            }
            is AgentAction.Tap -> {
                ok = dispatchAwait("click", epoch) {
                    put("x", snappedAction.x)
                    put("y", snappedAction.y)
                    put("mouse_button", "left")
                }
                detail = "tap(${snappedAction.x},${snappedAction.y})"
                delay(280L)
            }
            is AgentAction.DoubleTap -> {
                val ok1 = dispatchAwait("click", epoch) {
                    put("x", snappedAction.x)
                    put("y", snappedAction.y)
                    put("mouse_button", "left")
                }
                delay(65L)
                val freshEpoch = currentEpoch()
                val ok2 = if (freshEpoch >= 0) {
                    dispatchAwait("click", freshEpoch) {
                        put("x", snappedAction.x)
                        put("y", snappedAction.y)
                        put("mouse_button", "left")
                    }
                } else false
                ok = ok1 && ok2
                detail = "double_tap(${snappedAction.x},${snappedAction.y})"
                delay(280L)
            }
            is AgentAction.LongPress -> {
                ok = dispatchAwait("click", epoch) {
                    put("x", snappedAction.x)
                    put("y", snappedAction.y)
                    put("mouse_button", "right")
                }
                detail = "long_press(${snappedAction.x},${snappedAction.y})"
                delay(280L)
            }
            is AgentAction.Swipe -> {
                ok = dispatchAwait("drag", epoch) {
                    put("from_x", snappedAction.fromX)
                    put("from_y", snappedAction.fromY)
                    put("to_x", snappedAction.toX)
                    put("to_y", snappedAction.toY)
                }
                detail = "swipe(${snappedAction.fromX},${snappedAction.fromY}->${snappedAction.toX},${snappedAction.toY})"
                delay(360L)
            }
            is AgentAction.TypeText -> {
                if (snappedAction.x != null && snappedAction.y != null) {
                    dispatchAwait("click", epoch) {
                        put("x", snappedAction.x)
                        put("y", snappedAction.y)
                        put("mouse_button", "left")
                    }
                    // Allow Search bar / soft keyboard focus transition before typing.
                    delay(300L)
                }
                val typeEpoch = currentEpoch().takeIf { it >= 0 } ?: epoch
                ok = dispatchAwait("type_text", typeEpoch) {
                    put("text", snappedAction.text)
                }
                if (!ok) {
                    // Retry once with refreshed epoch in case keyboard animation incremented generation.
                    delay(280L)
                    val retryEpoch = currentEpoch().takeIf { it >= 0 } ?: typeEpoch
                    ok = dispatchAwait("type_text", retryEpoch) {
                        put("text", snappedAction.text)
                    }
                }
                if (ok) {
                    lastTypedText = snappedAction.text
                    lastTypedApp = uiSnapshot.focusedApp
                    if (snappedAction.submit) {
                        delay(120L)
                        val submitEpoch = currentEpoch().takeIf { it >= 0 } ?: typeEpoch
                        dispatchAwait("press_key", submitEpoch) { put("key", "enter") }
                    }
                }
                detail = "type(${snappedAction.text.take(30)})"
                delay(260L)
            }
            is AgentAction.PressKey -> {
                ok = when (snappedAction.key.lowercase()) {
                    "home" -> withContext(Dispatchers.Main) {
                        owner.performGlobal(AccessibilityService.GLOBAL_ACTION_HOME)
                    }
                    "recents" -> withContext(Dispatchers.Main) {
                        owner.performGlobal(AccessibilityService.GLOBAL_ACTION_RECENTS)
                    }
                    "notifications", "notification" -> withContext(Dispatchers.Main) {
                        owner.performGlobal(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
                    }
                    "apps", "drawer", "spotlight" -> dispatchAwait("press_key", epoch) {
                        put("key", "spotlight")
                    }
                    else -> dispatchAwait("press_key", epoch) {
                        put("key", snappedAction.key)
                    }
                }
                detail = "key(${snappedAction.key})"
                delay(280L)
            }
            else -> Unit
        }

        // Smart Pointer Return: gently return cursor to idle resting spot after pointer clicks.
        if (config.smartPointerReturn &&
            (snappedAction is AgentAction.Tap || snappedAction is AgentAction.DoubleTap || snappedAction is AgentAction.LongPress)
        ) {
            withContext(Dispatchers.Main) { owner.returnPointerIdle(750L) }
        }

        // Post-action verification (expectation & proves) when we had a baseline snapshot.
        var verifiedDetail = detail
        if (ok && expectation != null && uiSnapshot.elements.isNotEmpty()) {
            val afterUi = withContext(Dispatchers.Main) { owner.summarizeUi(captureWidth, captureHeight) }
            val treeChanged = afterUi.elements.size != uiSnapshot.elements.size ||
                afterUi.focusedApp != uiSnapshot.focusedApp ||
                afterUi.text != uiSnapshot.text
            val vr = ActionVerifier.verifyOutcome(expectation, uiSnapshot, afterUi, frameChanged = treeChanged)
            if (!vr.confirmed) {
                verifiedDetail = "$detail — ${vr.feedback}"
            } else if (vr.feedback.startsWith("Verified:")) {
                verifiedDetail = "$detail (${vr.feedback})"
            }
        }

        val dispatchMs = SystemClock.elapsedRealtime() - tDisp0
        return ExecOutcome(ok = ok, message = verifiedDetail, safetyMs = safetyMs, dispatchMs = dispatchMs)
    }

    private fun snapActionToControl(
        action: AgentAction,
        uiSnapshot: UiTreeSummary.UiSnapshot,
        capW: Int,
        capH: Int,
    ): AgentAction {
        if (uiSnapshot.elements.isEmpty()) return action
        return when (action) {
            is AgentAction.Tap -> {
                val aimed = UiTargetResolver.aim(uiSnapshot.elements.values, action.target, action.x, action.y, capW, capH)
                if (aimed != null) action.copy(x = aimed.x, y = aimed.y, elementId = aimed.element.id) else action
            }
            is AgentAction.DoubleTap -> {
                val aimed = UiTargetResolver.aim(uiSnapshot.elements.values, action.target, action.x, action.y, capW, capH)
                if (aimed != null) action.copy(x = aimed.x, y = aimed.y, elementId = aimed.element.id) else action
            }
            is AgentAction.LongPress -> {
                val aimed = UiTargetResolver.aim(uiSnapshot.elements.values, action.target, action.x, action.y, capW, capH)
                if (aimed != null) action.copy(x = aimed.x, y = aimed.y, elementId = aimed.element.id) else action
            }
            is AgentAction.TypeText -> if (action.x != null && action.y != null) {
                val aimed = UiTargetResolver.aim(uiSnapshot.elements.values, action.target, action.x, action.y, capW, capH)
                if (aimed != null) action.copy(x = aimed.x, y = aimed.y, elementId = aimed.element.id) else action
            } else action
            else -> action
        }
    }

    private fun resolveTargetElement(
        action: AgentAction,
        uiSnapshot: UiTreeSummary.UiSnapshot,
    ): UiTreeSummary.UiElementInfo? = when (action) {
        is AgentAction.Tap ->
            action.elementId?.let(uiSnapshot.elements::get) ?: uiSnapshot.findElementAt(action.x, action.y)
        is AgentAction.DoubleTap ->
            action.elementId?.let(uiSnapshot.elements::get) ?: uiSnapshot.findElementAt(action.x, action.y)
        is AgentAction.LongPress ->
            action.elementId?.let(uiSnapshot.elements::get) ?: uiSnapshot.findElementAt(action.x, action.y)
        is AgentAction.TypeText ->
            action.elementId?.let(uiSnapshot.elements::get)
                ?: if (action.x != null && action.y != null) uiSnapshot.findElementAt(action.x, action.y) else null
        else -> null
    }

    private suspend fun previewCoordsForAction(action: AgentAction, capW: Int, capH: Int) {
        val (px, py) = when (action) {
            is AgentAction.Tap -> action.x to action.y
            is AgentAction.DoubleTap -> action.x to action.y
            is AgentAction.LongPress -> action.x to action.y
            is AgentAction.TypeText -> if (action.x != null && action.y != null) action.x to action.y else return
            else -> return
        }
        withContext(Dispatchers.Main) {
            owner.pointPreview(px, py, capW, capH)
        }
    }

    private suspend fun previewActionAsGuide(action: AgentAction, capW: Int, capH: Int) {
        withContext(Dispatchers.Main) {
            val overlays = owner.overlays() ?: return@withContext
            when (action) {
                is AgentAction.Tap -> {
                    owner.pointPreview(action.x, action.y, capW, capH)
                    overlays.drawGuideAction(
                        AgentAction.Ink(
                            thought = action.thought,
                            say = action.say,
                            lang = action.lang,
                            shape = "circle",
                            x = action.x,
                            y = action.y,
                            radius = 36,
                            color = "blue",
                            text = action.say.takeIf { it.isNotBlank() }?.take(32),
                            clear = true,
                        ),
                        capW,
                        capH,
                    )
                }
                is AgentAction.DoubleTap -> {
                    owner.pointPreview(action.x, action.y, capW, capH)
                    overlays.drawGuideAction(
                        AgentAction.Ink(action.thought, action.say, action.lang, "circle", action.x, action.y, radius = 40, color = "green", clear = true),
                        capW,
                        capH,
                    )
                }
                is AgentAction.LongPress -> {
                    owner.pointPreview(action.x, action.y, capW, capH)
                    overlays.drawGuideAction(
                        AgentAction.Ink(action.thought, action.say, action.lang, "circle", action.x, action.y, radius = 44, color = "red", clear = true),
                        capW,
                        capH,
                    )
                }
                is AgentAction.Swipe -> {
                    owner.pointPreview(action.toX, action.toY, capW, capH)
                    overlays.drawGuideAction(
                        AgentAction.Ink(
                            action.thought,
                            action.say,
                            action.lang,
                            "arrow",
                            action.fromX,
                            action.fromY,
                            toX = action.toX,
                            toY = action.toY,
                            color = "blue",
                            clear = true,
                        ),
                        capW,
                        capH,
                    )
                }
                is AgentAction.TypeText -> {
                    if (action.x != null && action.y != null) {
                        owner.pointPreview(action.x, action.y, capW, capH)
                        overlays.drawGuideAction(
                            AgentAction.Ink(
                                action.thought,
                                action.say,
                                action.lang,
                                "circle",
                                action.x,
                                action.y,
                                radius = 34,
                                color = "blue",
                                text = "Type: ${action.text.take(24)}",
                                clear = true,
                            ),
                            capW,
                            capH,
                        )
                    } else {
                        owner.announceLocal("Preview: type \"${action.text.take(28)}\"")
                    }
                }
                else -> owner.announceLocal("Preview: ${action.say.ifBlank { action::class.simpleName ?: "action" }}")
            }
        }
    }

    private fun focusedPackageName(): String? {
        val ax = owner.accessibilityService()
        return ax.target()?.app ?: ax.rootInActiveWindow?.packageName?.toString()
    }

    private fun buildAppNotesBlock(pkg: String?): String {
        if (pkg.isNullOrBlank()) return ""
        val label = runCatching {
            val info = owner.packageManager.getApplicationInfo(pkg, 0)
            owner.packageManager.getApplicationLabel(info).toString()
        }.getOrNull()
        val notes = appNotes.notesForApp(pkg, label)
        if (notes.isEmpty()) return ""
        return "App-specific user notes for ${label ?: pkg}:\n" + notes.joinToString("\n") { "- $it" }
    }

    private fun isMultiClauseGoal(goal: String): Boolean =
        Regex("""\b(and|then|aur|phir)\b|,""", RegexOption.IGNORE_CASE).containsMatchIn(goal)

    private fun actionSignature(action: AgentAction): String = when (action) {
        is AgentAction.Tap -> "tap:${action.x / 16}:${action.y / 16}:${action.target.lowercase()}"
        is AgentAction.DoubleTap -> "dbl:${action.x / 16}:${action.y / 16}"
        is AgentAction.LongPress -> "long:${action.x / 16}:${action.y / 16}"
        is AgentAction.Swipe -> "swipe:${action.fromX / 32}:${action.fromY / 32}:${action.toX / 32}:${action.toY / 32}"
        is AgentAction.TypeText -> "type:${action.text.trim().lowercase().take(40)}"
        is AgentAction.PressKey -> "key:${action.key.lowercase()}"
        is AgentAction.OpenApp -> "open:${action.app.lowercase()}"
        is AgentAction.OpenUrl -> "url:${action.url.lowercase().take(60)}"
        is AgentAction.Wait -> "wait"
        else -> action::class.simpleName.orEmpty()
    }

    private fun nextPrompt(goal: String, actionName: String, accepted: Boolean): String =
        if (accepted) "Action $actionName executed. Inspect the updated screen and continue goal: $goal"
        else "Action $actionName was rejected or screen changed. Re-check the screen and continue goal: $goal"

    private fun appendTurn(history: ArrayDeque<AiTurn>, turn: AiTurn) {
        history.addLast(turn)
        while (history.size > MAX_HISTORY_TURNS) history.removeFirst()
    }

    private suspend fun currentEpoch(): Long = withContext(Dispatchers.Main) {
        owner.observe()
        owner.generation
    }

    private data class Snapshot(
        val frame: SkydiveScreenCapture.CapturedFrame,
        val epoch: Long,
        val uiSnapshot: UiTreeSummary.UiSnapshot,
    )

    private suspend fun captureSnapshot(): Snapshot? {
        val cap = capture ?: return null
        val pre = withContext(Dispatchers.Main) {
            owner.observe()
            owner.generation
        }
        val frame = cap.captureJpeg() ?: return null
        captureDims = frame.width to frame.height

        return withContext(Dispatchers.Main) {
            if (closed) return@withContext null
            owner.observe()
            val epoch = owner.generation
            if (epoch >= 0) {
                owner.frame(epoch, SystemClock.elapsedRealtime(), frame.width, frame.height)
            }
            val effectiveEpoch = if (epoch >= 0) epoch else pre
            val uiSnapshot = owner.summarizeUi(frame.width, frame.height)
            Snapshot(frame, effectiveEpoch, uiSnapshot)
        }
    }

    private suspend fun dispatchAwait(
        method: String,
        epoch: Long,
        buildParams: JSONObject.() -> Unit,
    ): Boolean {
        if (closed || epoch < 0) return false
        val params = JSONObject().apply {
            put("input_window", epoch)
            buildParams()
        }
        return suspendCancellableCoroutine { cont ->
            main.post {
                if (closed) {
                    if (cont.isActive) cont.resume(false)
                    return@post
                }
                owner.dispatch(method, params) { ok ->
                    if (cont.isActive) cont.resume(ok)
                }
            }
        }
    }

    private fun finish(reason: String?) {
        main.post {
            if (!closed) owner.end(reason)
        }
    }

    override fun close() {
        closed = true
        client.cancel()
        closeLiveClient()
        synchronized(sessionLock) {
            taskJob?.cancel()
            taskJob = null
        }
        voiceIo.close()
        capture?.close()
        capture = null
        scope.cancel()
    }

    companion object {
        private const val MAX_STEPS = 25
        private const val MAX_HISTORY_TURNS = 10
        private val STOP_PHRASES = setOf("stop", "exit", "quit", "cancel", "goodbye", "bye", "never mind", "nevermind")
    }
}
