package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.os.*
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import inc.`fun`.joyride.AgentMemoryStore
import inc.`fun`.joyride.GeminiAuthStore
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.R
import inc.`fun`.joyride.StartWidget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

class SkydiveForeground : Service() {
    companion object {
        private val current = MutableStateFlow<SkydiveForeground?>(null)
        val session = current.asStateFlow()
        val active get() = current.value
        private const val UI_CAPTURE_DEBOUNCE_MS = 3000L
        private const val TOOL_SETTLE_DELAY_MS = 250L
    }

    private val main = Handler(Looper.getMainLooper())
    private val ioExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "Joyride-CaptureIO") }
    private val timing by lazy {
        JSONObject(assets.open("skydive/timing.json").bufferedReader().use { it.readText() })
    }
    private val start = SystemClock.elapsedRealtime()
    private lateinit var ax: SkydiveWindows
    private lateinit var screen: Rect
    private var controls: SkydiveOverlays? = null
    private var gesture: SkydiveGesture? = null
    private var capturer: ScreenCapturer? = null
    private var audioEngine: GeminiAudioEngine? = null
    private var gemini: GeminiLiveClient? = null
    private var target: SkydiveWindows.Target? = null

    private var lastObservedPackage = ""
    private var lastCaptureAt = 0L
    private var lastCapWidth = 0
    private var lastCapHeight = 0
    private var frameCount = 0

    @Volatile var generation = -1L
        private set

    private val locked = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = end("Screen locked")
    }

    private val timeoutRunnable = Runnable {
        end(getString(R.string.pill_timeout), timedOut = true)
    }

    private var liveShareEnabled = false
    private val liveShareRunnable = object : Runnable {
        override fun run() {
            if (active !== this@SkydiveForeground || !liveShareEnabled) return
            captureAndSendContext(useRealtimeImageOnly = true)
            main.postDelayed(this, 1000L)
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { end(); stopSelf(); return START_NOT_STICKY }
        if (active != null) return START_NOT_STICKY

        val projection = intent?.getParcelableExtra("projection", Intent::class.java)
        val task = intent?.getStringExtra("task")
        val access = SkydiveWindows.instance
        val auth = GeminiAuthStore(this)
        val apiKey = auth.getApiKey()

        if (access == null || task == null || projection == null || apiKey.isNullOrBlank()) {
            stopSelf()
            return START_NOT_STICKY
        }

        ax = access
        ax.dismissEndAlert()

        val manager = getSystemService(NotificationManager::class.java)!!
        manager.createNotificationChannel(
            NotificationChannel("session", getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW)
        )
        val stop = PendingIntent.getService(
            this, 0, Intent(this, javaClass).setAction("stop"), PendingIntent.FLAG_IMMUTABLE
        )
        val note = Notification.Builder(this, "session")
            .setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(getString(R.string.session_active))
            .setContentText("Tap to stop Gemini voice & control")
            .setContentIntent(stop)
            .setOngoing(true)
            .build()

        val audioFlag = if (task.isEmpty()) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or audioFlag)
        current.value = this
        registerReceiver(locked, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)

        try {
            screen = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
            controls = SkydiveOverlays(ax, timing.getJSONObject("overlay").getLong("announcementMs"))
            gesture = SkydiveGesture(ax, screen, controls!!, timing.getJSONObject("input").getLong("skydiveHoldMs"))
            MainActivity.update(getString(R.string.connecting))
            StartWidget.refresh(this)
            ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)

            capturer = ScreenCapturer(this, projection, screen) {
                end("Screen sharing stopped")
            }

            val client = GeminiLiveClient(
                apiKey = apiKey,
                primaryModel = auth.selectedModel,
                fallbackModel = auth.fallbackModel,
                learnedMemory = AgentMemoryStore(this).formatForPrompt(),
                listener = geminiListener
            )
            gemini = client

            if (task.isEmpty()) {
                audioEngine = GeminiAudioEngine(
                    context = this,
                    onPcmCaptured = { b64 -> gemini?.sendAudioChunk(b64) },
                    onError = { err -> main.post { end(err) } }
                )
            }

            client.connect()

            val timeoutMins = auth.sessionTimeoutMinutes
            if (timeoutMins > 0) {
                main.postDelayed(timeoutRunnable, timeoutMins * 60_000L)
            }
            liveShareEnabled = auth.liveScreenShare
        } catch (e: Exception) {
            Log.e("Joyride", "Could not start Gemini session", e)
            end("Could not start Gemini session. Check permissions and API key.")
        }
        return START_NOT_STICKY
    }

    private val geminiListener = object : GeminiLiveClient.Listener {
        override fun onSetupComplete(model: String) {
            main.post {
                if (active !== this@SkydiveForeground) return@post
                audioEngine?.start()
                controls?.connected(audioEngine != null)
                MainActivity.update(getString(if (audioEngine != null) R.string.listening else R.string.working))
                observe()
                // Send initial screen context once UI settles
                main.postDelayed({ captureAndSendContext("Initial screen state") }, 400L)
                if (liveShareEnabled) {
                    main.postDelayed(liveShareRunnable, 1200L)
                }
                Log.i("Joyride", "Gemini Live connected ($model) in ${SystemClock.elapsedRealtime() - start} ms")
            }
        }

        override fun onAudioOut(base64Pcm: String) {
            audioEngine?.enqueuePcmBase64(base64Pcm)
        }

        override fun onTextOut(text: String) {
            // Optional captioning if Gemini emits text alongside audio
            Log.d("Joyride", "Gemini text: $text")
        }

        override fun onInterrupted() {
            audioEngine?.interruptPlayback()
        }

        override fun onToolCall(id: String, name: String, args: JSONObject) {
            main.post {
                if (active !== this@SkydiveForeground) return@post
                executeToolCall(id, name, args)
            }
        }

        override fun onToolCallCancelled(ids: List<String>) {
            main.post { gesture?.cancel() }
        }

        override fun onFallbackModel(newModel: String) {
            main.post {
                if (active !== this@SkydiveForeground) return@post
                controls?.announce("Rate limited — switching to $newModel")
                Toast.makeText(this@SkydiveForeground, "Switching to $newModel (429 fallback)", Toast.LENGTH_SHORT).show()
            }
        }

        override fun onError(message: String, isRateLimit: Boolean) {
            main.post {
                if (active !== this@SkydiveForeground) return@post
                end(message)
            }
        }
    }

    private fun executeToolCall(id: String, name: String, args: JSONObject) {
        controls?.dismissGreeting()
        val root = ax.rootInActiveWindow
        val currentPkg = root?.packageName?.toString()

        when (name) {
            "open_app" -> {
                val query = args.optString("package_name_or_app_name")
                val ok = LocalCommandRouter.openApp(this, query)
                finishToolCall(id, name, ok, if (ok) "Opened $query" else "App '$query' not found", delayMs = if (ok) 1200L else TOOL_SETTLE_DELAY_MS)
            }
            "navigate" -> {
                val action = args.optString("action")
                val ok = LocalCommandRouter.navigate(ax, action)
                finishToolCall(id, name, ok, if (ok) "Navigated $action" else "Navigation $action failed")
            }
            "inspect_screen" -> {
                val reason = args.optString("reason", "Inspect screen")
                finishToolCall(id, name, true, "Captured fresh screen: $reason", delayMs = 50L)
            }
            "save_learned_rule" -> {
                val rule = args.optString("rule")
                val ok = AgentMemoryStore(this).addRule(rule)
                if (ok) controls?.announce("Saved to memory")
                finishToolCall(id, name, ok, if (ok) "Remembered: $rule" else "Empty rule", delayMs = 50L)
            }
            "scroll" -> {
                val dir = args.optString("direction", "DOWN")
                gesture?.scrollDirection(dir) { ok ->
                    finishToolCall(id, name, ok, if (ok) "Scrolled $dir" else "Scroll failed")
                } ?: finishToolCall(id, name, false, "Gesture engine unavailable")
            }
            "swipe" -> {
                val sx = scaleX(args.optDouble("start_x", 0.0).toFloat())
                val sy = scaleY(args.optDouble("start_y", 0.0).toFloat())
                val ex = scaleX(args.optDouble("end_x", 0.0).toFloat())
                val ey = scaleY(args.optDouble("end_y", 0.0).toFloat())
                val dur = args.optLong("duration_ms", 220L)
                gesture?.swipeScreen(sx, sy, ex, ey, dur) { ok ->
                    finishToolCall(id, name, ok, if (ok) "Swiped" else "Swipe failed")
                } ?: finishToolCall(id, name, false, "Gesture engine unavailable")
            }
            "tap" -> {
                val rawX = args.optDouble("x", -1.0).toFloat()
                val rawY = args.optDouble("y", -1.0).toFloat()
                val sx = scaleX(rawX)
                val sy = scaleY(rawY)
                val check = SafetyGuardrails.inspectAction(currentPkg, "", root, isTextEntry = false)
                if (check.requiresConfirmation) {
                    controls?.announce(check.promptMessage)
                    gemini?.sendToolResponse(
                        id, name,
                        JSONObject()
                            .put("status", "confirmation_required")
                            .put("category", check.category)
                            .put("message", check.promptMessage)
                    )
                    return
                }
                gesture?.tapScreen(sx, sy) { ok ->
                    finishToolCall(id, name, ok, if (ok) "Tapped ($sx, $sy)" else "Tap failed")
                } ?: finishToolCall(id, name, false, "Gesture engine unavailable")
            }
            "tap_element" -> {
                val query = args.optString("text_or_id")
                val match = UiTreeSerializer.findElement(root, query)
                if (match == null) {
                    finishToolCall(id, name, false, "Element '$query' not found in UI tree")
                    return
                }
                val check = SafetyGuardrails.inspectAction(currentPkg, match.label, root, isTextEntry = false)
                if (check.requiresConfirmation) {
                    controls?.announce(check.promptMessage)
                    gemini?.sendToolResponse(
                        id, name,
                        JSONObject()
                            .put("status", "confirmation_required")
                            .put("category", check.category)
                            .put("message", check.promptMessage)
                    )
                    return
                }
                gesture?.tapScreen(match.centerX.toFloat(), match.centerY.toFloat()) { ok ->
                    finishToolCall(id, name, ok, if (ok) "Tapped '${match.label}'" else "Tap failed")
                } ?: finishToolCall(id, name, false, "Gesture engine unavailable")
            }
            "type_text" -> {
                val text = args.optString("text")
                val check = SafetyGuardrails.inspectAction(currentPkg, text, root, isTextEntry = true)
                if (check.requiresConfirmation) {
                    controls?.announce(check.promptMessage)
                    gemini?.sendToolResponse(
                        id, name,
                        JSONObject()
                            .put("status", "confirmation_required")
                            .put("category", check.category)
                            .put("message", check.promptMessage)
                    )
                    return
                }
                val win = target
                var ok = if (win != null) SkydiveEditor.apply(ax, win, JSONObject(), text) else false
                if (!ok) {
                    ok = setTextOnEditableNode(root, text)
                }
                finishToolCall(id, name, ok, if (ok) "Typed text" else "Could not type text — tap the text field first")
            }
            else -> finishToolCall(id, name, false, "Unknown tool: $name")
        }
    }

    private fun setTextOnEditableNode(root: android.view.accessibility.AccessibilityNodeInfo?, text: String): Boolean {
        if (root == null || text.isEmpty()) return false
        val queue = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            for (i in 0 until node.childCount) node.getChild(i)?.let(queue::addLast)
            if (node.isVisibleToUser && node.isEditable && !node.isPassword && !SkydiveEditor.sensitive(node.inputType)) {
                node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_FOCUS)
                val args = Bundle().apply {
                    putCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }
                if (node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return true
            }
        }
        return false
    }

    private fun finishToolCall(id: String, name: String, ok: Boolean, detail: String, delayMs: Long = TOOL_SETTLE_DELAY_MS) {
        main.postDelayed({
            if (active !== this) return@postDelayed
            captureAndSendContext("Screen after $name")
            val uiSummary = UiTreeSerializer.serialize(ax.rootInActiveWindow)
            gemini?.sendToolResponse(
                id, name,
                JSONObject()
                    .put("status", if (ok) "ok" else "failed")
                    .put("detail", detail)
                    .put("ui_summary", uiSummary)
            )
        }, delayMs)
    }

    private fun scaleX(x: Float): Float =
        if (lastCapWidth > 0 && x <= lastCapWidth) x * screen.width() / lastCapWidth else x

    private fun scaleY(y: Float): Float =
        if (lastCapHeight > 0 && y <= lastCapHeight) y * screen.height() / lastCapHeight else y

    private fun captureAndSendContext(hint: String? = null, useRealtimeImageOnly: Boolean = false) {
        val cap = capturer ?: return
        val tree = UiTreeSerializer.serialize(ax.rootInActiveWindow)
        ioExecutor.execute {
            if (active !== this) return@execute
            val frame = cap.captureJpeg(quality = 50) ?: return@execute
            lastCapWidth = frame.width
            lastCapHeight = frame.height
            lastCaptureAt = SystemClock.elapsedRealtime()
            frameCount++
            if (useRealtimeImageOnly) {
                gemini?.sendRealtimeImage(frame.jpeg)
            } else {
                gemini?.sendScreenContext(frame.jpeg, tree, hint)
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::screen.isInitialized) observe()
    }

    fun observe() {
        if (active !== this) return
        val bounds = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
        val resized = bounds != screen
        val next = runCatching { ax.target() }.getOrNull()
        if (resized) {
            screen.set(bounds)
            capturer?.resize(bounds)
        }
        if (target != next || resized) {
            controls?.targetChanged(next != null)
            target = next
            generation = if (next == null) -1L else generation + 1
        }
        // Smart Screen Capture: only send a lightweight realtime frame when the active app changes (debounced)
        val pkg = ax.rootInActiveWindow?.packageName?.toString().orEmpty()
        val now = SystemClock.elapsedRealtime()
        if (pkg.isNotEmpty() && pkg != lastObservedPackage && now - lastCaptureAt >= UI_CAPTURE_DEBOUNCE_MS) {
            lastObservedPackage = pkg
            captureAndSendContext(useRealtimeImageOnly = true)
        }
    }

    fun interruptInput() {
        gesture?.cancel()
        audioEngine?.interruptPlayback()
    }

    fun end(reason: String? = null, timedOut: Boolean = false) {
        if (active !== this) return
        current.value = null
        liveShareEnabled = false
        ax.clearBinding()
        generation = -1
        main.removeCallbacksAndMessages(null)
        gesture?.cancel()
        runCatching { unregisterReceiver(locked) }
        gemini?.close()
        gemini = null
        audioEngine?.close()
        audioEngine = null
        capturer?.close()
        capturer = null
        ioExecutor.shutdownNow()

        val pillShown = try {
            timedOut && reason != null && controls?.showEndPill(reason) == true
        } catch (e: RuntimeException) {
            Log.w("Joyride", "Could not show timeout message", e)
            false
        }
        if (!pillShown) controls?.close()
        StartWidget.refresh(this)
        if (reason == null && frameCount > 0) StartWidget.sessionCompleted(this)
        MainActivity.update(reason.orEmpty())
        val message = reason ?: "Session ended"
        if (reason != null && !pillShown) Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
        Log.i("Joyride", "$message · $frameCount on-demand captures")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        end()
        super.onDestroy()
    }
}
