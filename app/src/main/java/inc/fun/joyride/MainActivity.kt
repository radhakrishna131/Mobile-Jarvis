package inc.`fun`.joyride

import android.Manifest
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.app.StatusBarManager
import android.content.*
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.*
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.animation.DecelerateInterpolator
import android.widget.*
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.ComponentActivity
import inc.`fun`.joyride.art.*
import inc.`fun`.joyride.skydive.FloatingBubbleService
import inc.`fun`.joyride.skydive.SessionTelemetry
import inc.`fun`.joyride.skydive.SkydiveForeground
import inc.`fun`.joyride.skydive.SkydiveWindows
import inc.`fun`.joyride.skydive.WakeWordService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {
    private enum class Page { WELCOME, ACCESS, HOME }

    private val aiStore by lazy { AiConfigStore(applicationContext) }
    private val setup by lazy { getSharedPreferences("setup", MODE_PRIVATE) }
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val live get() = SkydiveForeground.active != null
    private val connected get() = SkydiveWindows.instance != null
    private val controls by lazy { ComponentName(this, SkydiveWindows::class.java) }

    // A service can still be enabled while Android is rebinding it after an update.
    private val controlsEnabled get() = connected || isServiceEnabled(contentResolver, controls)
    private val controlsWait = ControlsWait()
    private val main = Handler(Looper.getMainLooper())
    private val reconnectTimeout = Runnable { refresh() }
    private val back = OnBackInvokedCallback { goBack() }
    private lateinit var container: ScrollView
    private lateinit var pages: FrameLayout
    private val current get() = pages.getChildAt(pages.childCount - 1)
    private lateinit var page: Page
    private var unwrapped = false
    private enum class AccessStep { INTRO, GUIDE, RETRY }
    private var accessStep = AccessStep.INTRO
    private var widgetStart = false
    private var offerWidget = false
    private var pendingStart = false
    private var pendingTask = ""
    private var wakeTrigger = false
    private var wakeTask = ""
    private var popup: PopupMenu? = null
    private var dialog: AlertDialog? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        container = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            setOnApplyWindowInsetsListener { v, insets ->
                val safe = insets.getInsets(
                    WindowInsets.Type.systemBars() or
                        WindowInsets.Type.displayCutout() or WindowInsets.Type.ime(),
                )
                val pad = ((windowManager.currentWindowMetrics.bounds.width() - safe.left - safe.right - dp(520)) / 2)
                    .coerceAtLeast(0)
                v.setPadding(safe.left + pad, safe.top, safe.right + pad, safe.bottom)
                insets
            }
        }
        pages = FrameLayout(this)
        container.addView(pages, MATCH_PARENT, MATCH_PARENT)
        setContentView(container)
        unwrapped = state?.getBoolean("unwrapped") == true
        accessStep = state?.getString("accessStep")?.let(AccessStep::valueOf) ?: AccessStep.INTRO
        pendingStart = state?.getBoolean("pendingStart") == true
        pendingTask = state?.getString("pendingTask").orEmpty()
        controlsWait.deadline = state?.getLong("controlsDeadline") ?: 0L
        widgetStart = state?.getBoolean("widgetStart") ?: isWidgetStart(intent)
        if (state == null) readWakeIntent(intent)
        val saved = state?.getString("page")?.let { runCatching { Page.valueOf(it) }.getOrNull() }
        show(
            when {
                live -> Page.HOME
                saved != null -> saved
                !setup.getBoolean("welcomed", false) -> Page.WELCOME
                !setup.getBoolean("finished", false) -> Page.ACCESS
                else -> Page.HOME
            },
        )
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("page", page.name)
        out.putBoolean("unwrapped", (current as? WelcomeView)?.unwrapped ?: unwrapped)
        out.putString("accessStep", accessStep.name)
        out.putBoolean("widgetStart", widgetStart)
        out.putBoolean("pendingStart", pendingStart)
        out.putString("pendingTask", pendingTask)
        out.putLong("controlsDeadline", controlsWait.deadline)
    }

    private fun show(next: Page, rebuild: Boolean = false) {
        if (::page.isInitialized && page == next && !rebuild) return
        offerWidget = false
        page = next
        val intro = (current as? WelcomeView)?.takeIf {
            next == Page.ACCESS && it.width > 0 && ValueAnimator.areAnimatorsEnabled()
        }
        if (intro == null) pages.removeAllViews()
        val screen = when (next) {
            Page.WELCOME -> WelcomeView(this, unwrapped) {
                unwrapped = true
                setup.edit().putBoolean("welcomed", true).apply()
                if (setup.getBoolean("finished", false)) show(Page.HOME) else show(Page.ACCESS)
            }
            Page.ACCESS -> SetupView(this, true, ::goBack, ::enableAccess, ::skip)
            Page.HOME -> HomeView(
                context = this,
                start = { task ->
                    if (live) SkydiveForeground.active?.end() else startSession(task)
                },
                options = ::options,
                openSettings = ::openApiSettings,
                github = { browse(Uri.parse("https://github.com/radhakrishna131/Mobile-Jarvis")) },
                toggleWake = ::toggleWakeWord,
                cycleMode = ::cycleExecutionMode,
                toggleOverlay = ::toggleOverlayBubble,
            )
        }
        pages.addView(screen, MATCH_PARENT, MATCH_PARENT)
        if (intro != null) {
            // Cover the greeting in place. Joy stays at his final pose until the new page passes.
            intro.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            screen.setBackgroundColor(Color.BLACK)
            screen.translationX = intro.width.toFloat()
            screen.animate().translationX(0f).setDuration(300).setInterpolator(DecelerateInterpolator())
                .withEndAction { pages.removeView(intro) }.start()
        }
        container.scrollTo(0, 0)
        onBackInvokedDispatcher.unregisterOnBackInvokedCallback(back)
        if (next == Page.ACCESS) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back)
        }
        refresh()
    }

    private fun goBack() {
        when (page) {
            Page.ACCESS -> {
                if (accessStep != AccessStep.INTRO && controlsEnabled) return finishSetup()
                when (accessStep) {
                    AccessStep.RETRY -> showAccessGuide()
                    AccessStep.GUIDE -> {
                        accessStep = AccessStep.INTRO
                        show(Page.ACCESS, rebuild = true)
                    }
                    AccessStep.INTRO -> {
                        unwrapped = true
                        if (pendingStart) skip() else show(Page.WELCOME)
                    }
                }
            }
            else -> Unit
        }
    }

    private fun refresh() {
        if (page == Page.ACCESS && (accessStep != AccessStep.INTRO || pendingStart) && controlsEnabled) return finishSetup()
        when (val view = current) {
            is SetupView -> {
                val title = "I can use any app you ask me to"
                val controlsName = getString(R.string.controls_name)
                if (controlsEnabled) {
                    view.show(title, "You can turn off $controlsName in Accessibility at any time.", "Continue")
                } else if (accessStep != AccessStep.INTRO) {
                    view.showAccessHelp(accessStep == AccessStep.RETRY, ::openAppInfo, ::showAccessGuide)
                } else {
                    view.show(title, getString(R.string.enable_controls, controlsName), "Enable app access", canSkip = true)
                }
            }
            is HomeView -> {
                val cfg = aiStore.current()
                val label = if (cfg.isReady()) {
                    "${cfg.provider.displayName} · ${cfg.effectiveModel()}"
                } else {
                    getString(R.string.set_api_key_prompt)
                }
                view.showProvider(label, cfg.isReady())
                view.showWakeState(aiStore.wakeWordEnabled)
                view.showExecutionMode(aiStore.executionMode)
                view.showOverlayState(aiStore.floatingBubbleOverApps, Settings.canDrawOverlays(this))

                if (controlsWait.deadline != 0L && visible.value === this) {
                    main.removeCallbacks(reconnectTimeout)
                    when (controlsWait.advance(SystemClock.uptimeMillis(), connected, controlsEnabled)) {
                        ControlsWait.Result.ENABLE -> return show(Page.ACCESS)
                        ControlsWait.Result.WAIT -> main.postAtTime(reconnectTimeout, controlsWait.deadline)
                        ControlsWait.Result.READY -> {
                            if (pendingTask.isBlank()) requestVoicePermissions() else launchForeground()
                        }
                        ControlsWait.Result.TIMEOUT -> {
                            pendingStart = false
                            pendingTask = ""
                            message = getString(R.string.controls_timeout)
                        }
                        ControlsWait.Result.IDLE -> Unit
                    }
                }
                if (!widgetStart && !live && !pendingStart && message.isEmpty() && visible.value === this) {
                    offerWidget = offerWidget || StartWidget.takeOffer(this, setup)
                }
                val status = if (controlsWait.deadline != 0L) getString(R.string.controls_wait) else message
                view.show(live, pendingStart, status, if (offerWidget) ::addWidget else null)
            }
        }
    }

    private fun toggleWakeWord() {
        if (live || pendingStart) return
        if (aiStore.wakeWordEnabled) {
            aiStore.wakeWordEnabled = false
            WakeWordService.stop(this)
            refresh()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE_WAKE)
            return
        }
        aiStore.wakeWordEnabled = true
        WakeWordService.start(this)
        refresh()
    }

    private fun openApiSettings() {
        if (live || pendingStart) return
        dialog?.dismiss()
        dialog = AiSettingsDialog.show(this, aiStore, uiScope) {
            message = ""
            refresh()
        }
    }

    private fun browse(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "A web browser is required.", Toast.LENGTH_LONG).show()
        }
    }

    private fun showAccessGuide() {
        accessStep = AccessStep.GUIDE
        refresh()
    }

    private fun openAppInfo() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            accessStep = AccessStep.RETRY
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Touch and hold Jarvis, then tap App info.", Toast.LENGTH_LONG).show()
        }
    }

    private fun enableAccess() {
        if (controlsEnabled) return finishSetup()
        try {
            // Stock Settings scrolls to and highlights this preference. Other Settings apps can ignore it.
            startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .putExtra(":settings:fragment_args_key", controls.flattenToString()),
            )
            accessStep = AccessStep.GUIDE
            Toast.makeText(
                this,
                getString(R.string.controls_hint, getString(R.string.controls_name)),
                Toast.LENGTH_LONG,
            ).show()
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Open Accessibility in Android Settings.", Toast.LENGTH_LONG).show()
        }
    }

    private fun skip() {
        pendingStart = false
        pendingTask = ""
        finishSetup()
    }

    private fun finishSetup() {
        accessStep = AccessStep.INTRO
        setup.edit().putBoolean("finished", true).apply()
        val resumeStart = pendingStart
        val task = pendingTask
        pendingStart = false
        pendingTask = ""
        show(Page.HOME)
        if (resumeStart) startSession(task)
    }

    private fun addWidget() {
        offerWidget = false
        refresh()
        if (!StartWidget.requestPin(this, setup)) {
            dialog?.dismiss()
            dialog = AlertDialog.Builder(this).setTitle(R.string.add_widget).setMessage(R.string.manual_widget)
                .setPositiveButton(android.R.string.ok, null).show()
        }
    }

    private fun addTile() {
        val manager = getSystemService(StatusBarManager::class.java)
        if (manager == null) {
            Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_LONG).show()
            return
        }
        manager.requestAddTileService(
            ComponentName(this, StartTile::class.java),
            getString(R.string.app_name),
            Icon.createWithResource(this, R.drawable.notification_cursor),
            mainExecutor,
        ) { result ->
            when (result) {
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED,
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> Unit
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                    Toast.makeText(this, R.string.tile_already_added, Toast.LENGTH_SHORT).show()
                else -> Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun options(anchor: View) {
        if (live || pendingStart || popup != null) return
        val options = PopupMenu(this, anchor, Gravity.END, 0, R.style.InstantPopupMenu)
        options.menu.add(R.string.api_settings).setOnMenuItemClickListener {
            openApiSettings()
            true
        }
        options.menu.add("App Notes").setOnMenuItemClickListener {
            openAppNotesDialog()
            true
        }
        options.menu.add("Workflows & Routines").setOnMenuItemClickListener {
            openWorkflowsDialog()
            true
        }
        options.menu.add("Tasks & Research").setOnMenuItemClickListener {
            openTasksResearchDialog()
            true
        }
        options.menu.add("Memory & Preferences").setOnMenuItemClickListener {
            openMemoryDialog()
            true
        }
        options.menu.add("Last Run Stats").setOnMenuItemClickListener {
            openStatsDialog()
            true
        }
        options.menu.add(R.string.add_widget).setOnMenuItemClickListener {
            addWidget()
            true
        }
        options.menu.add(R.string.add_tile).setOnMenuItemClickListener {
            addTile()
            true
        }
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            options.menu.add(R.string.replay_setup).setOnMenuItemClickListener {
                unwrapped = false
                show(Page.WELCOME)
                true
            }
        }
        options.setOnDismissListener { popup = null }
        popup = options
        options.show()
    }

    private fun cycleExecutionMode() {
        if (live || pendingStart) return
        val next = aiStore.executionMode.next()
        aiStore.executionMode = next
        Toast.makeText(this, "Mode: ${next.label}", Toast.LENGTH_SHORT).show()
        refresh()
    }

    private fun openAppNotesDialog() {
        val store = AppNotesStore(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(10))
        }
        val appField = EditText(this).apply {
            hint = "App name or package (e.g. WhatsApp)"
            setTextColor(Color.WHITE)
            setHintTextColor(0xff8e8e93.toInt())
            isSingleLine = true
        }
        val noteField = EditText(this).apply {
            hint = "Instruction note (max 200 chars)"
            setTextColor(Color.WHITE)
            setHintTextColor(0xff8e8e93.toInt())
        }
        val listText = TextView(this).apply {
            textSize = 13f
            setTextColor(0xffd4d4d8.toInt())
            setPadding(0, dp(10), 0, 0)
        }
        fun reloadList() {
            val all = store.listAll()
            listText.text = if (all.isEmpty()) {
                "No saved app notes yet (up to ${AppNotesStore.MAX_APPS} apps, ${AppNotesStore.MAX_LINES} notes each)."
            } else {
                all.entries.joinToString("\n\n") { (app, lines) ->
                    "$app:\n" + lines.joinToString("\n") { "  • $it" }
                }
            }
        }
        reloadList()

        root.addView(appField)
        root.addView(noteField)
        val addBtn = Button(this).apply {
            text = "Add Note"
            isAllCaps = false
            setOnClickListener {
                val app = appField.text.toString().trim()
                val note = noteField.text.toString().trim()
                if (app.isNotEmpty() && note.isNotEmpty()) {
                    store.addNote(app, note)
                    noteField.setText("")
                    reloadList()
                }
            }
        }
        root.addView(addBtn)
        root.addView(listText)

        dialog?.dismiss()
        dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Per-App Notes")
            .setView(ScrollView(this).apply { addView(root) })
            .setNeutralButton("Clear All") { _, _ -> store.clear() }
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun openStatsDialog() {
        val telemetry = SessionTelemetry(this)
        val tv = TextView(this).apply {
            text = telemetry.summaryReport(15)
            textSize = 13f
            setTextColor(0xffe4e4e7.toInt())
            setPadding(dp(20), dp(14), dp(20), dp(10))
        }
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Last Run Stats")
            .setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun toggleOverlayBubble() {
        if (live || pendingStart) return
        if (!Settings.canDrawOverlays(this)) {
            aiStore.floatingBubbleOverApps = true
            Toast.makeText(this, "Enable 'Display over other apps' for Jarvis", Toast.LENGTH_LONG).show()
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName"),
                    ),
                )
            }
            return
        }
        val next = !aiStore.floatingBubbleOverApps
        aiStore.floatingBubbleOverApps = next
        FloatingBubbleService.sync(this)
        Toast.makeText(this, if (next) "Floating orb enabled" else "Floating orb hidden", Toast.LENGTH_SHORT).show()
        refresh()
    }

    private fun openWorkflowsDialog() {
        val store = WorkflowStore(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(10))
        }
        val nameField = EditText(this).apply {
            hint = "Routine name (e.g. Search YT)"
            setTextColor(Color.WHITE)
            setHintTextColor(0xff8e8e93.toInt())
            isSingleLine = true
        }
        val stepsField = EditText(this).apply {
            hint = "Steps: open YouTube | wait for Search | click Search | type {{query}}"
            setTextColor(Color.WHITE)
            setHintTextColor(0xff8e8e93.toInt())
        }
        val listTv = TextView(this).apply {
            textSize = 13f
            setTextColor(0xffd4d4d8.toInt())
            setPadding(0, dp(10), 0, 0)
        }
        fun reload() {
            val all = store.listAll()
            listTv.text = if (all.isEmpty()) {
                "No saved workflows. Tip: you can also say \"Save routine <name> as <step1> | <step2>\"."
            } else {
                all.joinToString("\n\n") { wf ->
                    "${wf.name}${if (wf.fields.isNotEmpty()) " (${wf.fields.joinToString()})" else ""}:\n" +
                        wf.rawSteps.joinToString("\n") { "  • $it" }
                }
            }
        }
        reload()
        val addBtn = Button(this).apply {
            text = "Save Workflow"
            isAllCaps = false
            setOnClickListener {
                val n = nameField.text.toString().trim()
                val s = stepsField.text.toString().split('|').map { it.trim() }.filter { it.isNotEmpty() }
                store.save(n, s).onSuccess {
                    nameField.setText("")
                    stepsField.setText("")
                    reload()
                }.onFailure { err ->
                    Toast.makeText(this@MainActivity, err.message ?: "Invalid workflow", Toast.LENGTH_SHORT).show()
                }
            }
        }
        root.addView(nameField)
        root.addView(stepsField)
        root.addView(addBtn)
        root.addView(listTv)

        dialog?.dismiss()
        dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Workflows & Routines")
            .setView(ScrollView(this).apply { addView(root) })
            .setNeutralButton("Clear All") { _, _ -> store.clear() }
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun openTasksResearchDialog() {
        val manager = TasksAndResearchManager(this)
        val tv = TextView(this).apply {
            text = manager.summaryReport()
            textSize = 13f
            setTextColor(0xffe4e4e7.toInt())
            setPadding(dp(20), dp(14), dp(20), dp(10))
        }
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Tasks & Research")
            .setView(ScrollView(this).apply { addView(tv) })
            .setNeutralButton("Clear All") { _, _ -> manager.clearAll() }
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun openMemoryDialog() {
        val memory = ContextMemoryStore(this)
        val prefsMap = memory.listPreferences()
        val entries = memory.recentEntries()
        val content = buildString {
            append("Persistence (7 days encrypted): ").append(if (memory.persistEnabled) "On" else "Session only (30m)")
            append("\n\nSaved Preferences:\n")
            if (prefsMap.isEmpty()) append("  (none — say \"Remember my browser is Chrome\")")
            else prefsMap.forEach { (k, v) -> append("  • $k = $v\n") }
            append("\nRecent Exchanges:\n")
            if (entries.isEmpty()) append("  (none yet)")
            else entries.takeLast(8).forEach { e ->
                if (e.app.isNotEmpty()) append("  • Opened: ${e.app}\n")
                else append("  • Q: ${e.question}\n    A: ${e.answer}\n")
            }
        }
        val tv = TextView(this).apply {
            text = content
            textSize = 13f
            setTextColor(0xffe4e4e7.toInt())
            setPadding(dp(20), dp(14), dp(20), dp(10))
        }
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Memory & Preferences")
            .setView(ScrollView(this).apply { addView(tv) })
            .setNeutralButton("Clear Memory") { _, _ -> memory.clearAll() }
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun startSession(task: String) {
        if (page != Page.HOME || live || pendingStart) return
        offerWidget = false
        if (!aiStore.current().isReady()) {
            message = "Set a free API key first (Gemini, OpenRouter, NVIDIA, etc.)."
            refresh()
            openApiSettings()
            return
        }
        message = ""
        pendingTask = task.trim()
        pendingStart = true
        controlsWait.begin(SystemClock.uptimeMillis())
        refresh()
    }

    private fun requestVoicePermissions() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE)
        } else {
            launchForeground()
        }
    }

    private fun launchForeground() {
        val task = pendingTask
        pendingStart = false
        pendingTask = ""
        if (aiStore.current().isReady() && !live) {
            if (!connected) {
                message = getString(R.string.controls_timeout)
                WakeWordService.resumeAfterSession(this)
            } else {
                startForegroundService(
                    Intent(this, SkydiveForeground::class.java)
                        .putExtra("task", task),
                )
            }
        } else {
            WakeWordService.resumeAfterSession(this)
        }
        refresh()
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, names, grants)
        if (code == MICROPHONE_WAKE) {
            if (grants.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                aiStore.wakeWordEnabled = true
                WakeWordService.start(this)
            } else {
                message = "Allow microphone access for hands-free \"Jarvis\" wake word."
            }
            refresh()
            return
        }
        if (code != MICROPHONE || !pendingStart) return
        if (grants.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            launchForeground()
        } else {
            pendingStart = false
            pendingTask = ""
            message = "Allow microphone access for voice mode, or type a task below."
            refresh()
        }
    }

    private fun readWakeIntent(source: Intent?) {
        if (source?.getBooleanExtra(WakeWordService.EXTRA_WAKE_TRIGGER, false) == true) {
            wakeTrigger = true
            wakeTask = source.getStringExtra(WakeWordService.EXTRA_WAKE_TASK).orEmpty()
            source.removeExtra(WakeWordService.EXTRA_WAKE_TRIGGER)
            source.removeExtra(WakeWordService.EXTRA_WAKE_TASK)
        }
    }

    // Only the private widget alias may request Start. Recents and ordinary launches just open the UI.
    private fun isWidgetStart(source: Intent) = source.component?.className == "$packageName.WidgetStart" &&
        source.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        widgetStart = isWidgetStart(intent)
        readWakeIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        visible.value = this
        if (wakeTrigger) {
            wakeTrigger = false
            val command = wakeTask
            wakeTask = ""
            if (setup.getBoolean("finished", false) && page != Page.HOME) {
                show(Page.HOME)
            }
            if (page == Page.HOME && !live && !pendingStart) {
                dialog?.dismiss()
                startSession(command)
                return
            }
        }
        if (aiStore.wakeWordEnabled && !live && !pendingStart) {
            WakeWordService.resumeAfterSession(this)
        }
        FloatingBubbleService.sync(this)
        refresh()
        if (widgetStart) {
            widgetStart = false
            if (page == Page.HOME && !live && !pendingStart) {
                dialog?.dismiss()
                startSession("")
            }
        }
    }

    override fun onPause() {
        main.removeCallbacks(reconnectTimeout)
        popup?.dismiss()
        offerWidget = false
        visible.compareAndSet(this, null)
        super.onPause()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        uiScope.cancel()
        super.onDestroy()
    }

    companion object {
        internal fun isServiceEnabled(resolver: ContentResolver, service: ComponentName): Boolean {
            val enabled = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            return enabled?.split(':')?.any { ComponentName.unflattenFromString(it) == service } == true
        }

        private const val MICROPHONE = 1
        private const val MICROPHONE_WAKE = 2
        private val visible = MutableStateFlow<MainActivity?>(null)
        private var message = ""

        fun update(text: String? = null) {
            if (text != null) message = text
            visible.value?.refresh()
        }
    }
}
