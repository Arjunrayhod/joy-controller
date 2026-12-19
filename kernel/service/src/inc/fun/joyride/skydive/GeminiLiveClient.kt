package inc.`fun`.joyride.skydive

import android.util.Base64
import android.util.Log
import okhttp3.*
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Gemini Live API (BidiGenerateContent) WebSocket client.
 * Supports bidirectional PCM audio, Google Search grounding, structured Android control tools,
 * on-demand screen+UI tree context, and automatic fallback on HTTP 429 rate limits.
 */
internal class GeminiLiveClient(
    private val apiKey: String,
    private val primaryModel: String,
    private val fallbackModel: String,
    private val learnedMemory: String = "",
    private val listener: Listener,
) : AutoCloseable {

    interface Listener {
        fun onSetupComplete(model: String)
        fun onAudioOut(base64Pcm: String)
        fun onTextOut(text: String)
        fun onInterrupted()
        fun onToolCall(id: String, name: String, args: JSONObject)
        fun onToolCallCancelled(ids: List<String>)
        fun onFallbackModel(newModel: String)
        fun onError(message: String, isRateLimit: Boolean = false)
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val closed = AtomicBoolean(false)
    @Volatile private var ws: WebSocket? = null
    @Volatile private var activeModel = primaryModel
    @Volatile private var hasFallenBack = false
    @Volatile private var setupReady = false

    fun connect() {
        if (closed.get()) return
        openSocket(activeModel)
    }

    private fun openSocket(model: String) {
        setupReady = false
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        val request = Request.Builder().url(url).build()
        ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (closed.get()) {
                    webSocket.close(1000, "Closed")
                    return
                }
                sendJson(buildSetupPayload(model))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleServerMessage(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleServerMessage(bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (closed.get()) return
                if (isRateLimitReason(code, reason) && tryFallback()) return
                if (code != 1000) {
                    listener.onError("Session closed ($code): ${reason.ifBlank { "Connection ended" }}", isRateLimitReason(code, reason))
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (closed.get()) return
                val code = response?.code ?: 0
                val msg = response?.message ?: t.message.orEmpty()
                Log.w("Joyride", "WebSocket failure code=$code msg=$msg", t)
                if ((code == 429 || msg.contains("429") || msg.contains("quota", ignoreCase = true)) && tryFallback()) {
                    return
                }
                val rateLimited = code == 429 || msg.contains("429") || msg.contains("RESOURCE_EXHAUSTED", ignoreCase = true)
                listener.onError(
                    if (rateLimited) "Gemini Free Tier rate limit reached (429). Please wait a moment."
                    else "Connection failed: ${msg.ifBlank { t.javaClass.simpleName }}",
                    rateLimited
                )
            }
        })
    }

    private fun isRateLimitReason(code: Int, reason: String): Boolean =
        code == 1008 && (reason.contains("429") || reason.contains("quota", ignoreCase = true) ||
            reason.contains("RESOURCE_EXHAUSTED", ignoreCase = true) || reason.contains("rate", ignoreCase = true))

    private fun tryFallback(): Boolean {
        if (hasFallenBack || activeModel == fallbackModel || fallbackModel.isBlank()) return false
        hasFallenBack = true
        activeModel = fallbackModel
        Log.w("Joyride", "Rate limited on $primaryModel; falling back to $fallbackModel")
        listener.onFallbackModel(fallbackModel)
        openSocket(fallbackModel)
        return true
    }

    fun sendAudioChunk(base64Pcm: String) {
        if (!setupReady || closed.get()) return
        val payload = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "mediaChunks",
                JSONArray().put(
                    JSONObject()
                        .put("mimeType", "audio/pcm;rate=16000")
                        .put("data", base64Pcm)
                )
            )
        )
        sendJson(payload)
    }

    fun sendRealtimeImage(jpegBytes: ByteArray) {
        if (!setupReady || closed.get()) return
        val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        val payload = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "mediaChunks",
                JSONArray().put(
                    JSONObject()
                        .put("mimeType", "image/jpeg")
                        .put("data", b64)
                )
            )
        )
        sendJson(payload)
    }

    fun sendScreenContext(jpegBytes: ByteArray, uiTreeSummary: String, promptHint: String? = null) {
        if (!setupReady || closed.get()) return
        val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        val parts = JSONArray()
        val text = buildString {
            if (!promptHint.isNullOrBlank()) appendLine(promptHint)
            appendLine("[ACTIVE_UI_TREE]")
            append(uiTreeSummary)
        }
        parts.put(JSONObject().put("text", text))
        parts.put(
            JSONObject().put(
                "inlineData",
                JSONObject()
                    .put("mimeType", "image/jpeg")
                    .put("data", b64)
            )
        )
        val payload = JSONObject().put(
            "clientContent",
            JSONObject()
                .put(
                    "turns",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", parts)
                    )
                )
                .put("turnComplete", false)
        )
        sendJson(payload)
    }

    fun sendToolResponse(id: String, name: String, result: JSONObject) {
        if (closed.get()) return
        val payload = JSONObject().put(
            "toolResponse",
            JSONObject().put(
                "functionResponses",
                JSONArray().put(
                    JSONObject()
                        .put("id", id)
                        .put("name", name)
                        .put("response", result)
                )
            )
        )
        sendJson(payload)
    }

    private fun sendJson(json: JSONObject) {
        ws?.send(json.toString())
    }

    private fun handleServerMessage(raw: String) {
        if (closed.get()) return
        val msg = runCatching { JSONObject(raw) }.getOrNull() ?: return

        if (msg.has("setupComplete")) {
            setupReady = true
            listener.onSetupComplete(activeModel)
            return
        }

        msg.optJSONObject("error")?.let { err ->
            val code = err.optInt("code", 0)
            val status = err.optString("status")
            val message = err.optString("message")
            val rateLimited = code == 429 || status == "RESOURCE_EXHAUSTED" ||
                message.contains("quota", ignoreCase = true) || message.contains("rate", ignoreCase = true)
            if (rateLimited && tryFallback()) return
            listener.onError(message.ifBlank { "Gemini error ($code)" }, rateLimited)
            return
        }

        msg.optJSONObject("toolCall")?.let { tc ->
            val calls = tc.optJSONArray("functionCalls")
            if (calls != null) {
                for (i in 0 until calls.length()) {
                    val call = calls.optJSONObject(i) ?: continue
                    val id = call.optString("id")
                    val name = call.optString("name")
                    val args = call.optJSONObject("args") ?: JSONObject()
                    if (name.isNotBlank()) listener.onToolCall(id, name, args)
                }
            }
        }

        msg.optJSONObject("toolCallCancellation")?.let { cancel ->
            val idsArr = cancel.optJSONArray("ids")
            if (idsArr != null) {
                val ids = (0 until idsArr.length()).mapNotNull { idsArr.optString(it).takeIf(String::isNotBlank) }
                if (ids.isNotEmpty()) listener.onToolCallCancelled(ids)
            }
        }

        msg.optJSONObject("serverContent")?.let { sc ->
            if (sc.optBoolean("interrupted", false)) {
                listener.onInterrupted()
            }
            val modelTurn = sc.optJSONObject("modelTurn")
            val parts = modelTurn?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    part.optJSONObject("inlineData")?.let { inline ->
                        val mime = inline.optString("mimeType")
                        val data = inline.optString("data")
                        if (mime.startsWith("audio/pcm") && data.isNotEmpty()) {
                            listener.onAudioOut(data)
                        }
                    }
                    part.optString("text").takeIf { it.isNotBlank() }?.let { txt ->
                        listener.onTextOut(txt)
                    }
                }
            }
        }
    }

    private fun buildSetupPayload(model: String): JSONObject {
        val systemText = """
            You are Joy, an autonomous Android AI assistant ("Joyride Gemini Edition").
            You speak naturally in English, Hindi, or Hinglish—match the user's language and keep responses concise and helpful.
            
            You HAVE full UI control over the user's Android phone via your tools. NEVER refuse a UI task by saying "I cannot edit reels" or "I cannot control Instagram". Always execute multi-step app workflows step-by-step using your tools:
            - For Instagram Reels / social media editing & captions:
              1. Inspect the screenshot and [ACTIVE_UI_TREE].
              2. Navigate step-by-step using tap_element(text_or_id) or tap(x, y) (e.g., Create / '+', 'Reel', select clip, 'Next', 'Edit', 'Text', 'Audio', 'Next').
              3. Tap the caption field (e.g. "Write a caption..."), use googleSearch if trending hashtags are needed, and call type_text(text) to enter the caption and hashtags.
              4. Stop BEFORE tapping the final 'Share' or 'Post' button and ask the user "Ready to share?" for confirmation.
            - For CapCut & Video Editing (Autonomous Creative Director + Reference Video Matching):
              1. You have full creative authority to make editing decisions on your own (pacing, cuts, transitions, filters/adjustments, auto-captions, text overlays, speed, effects, or CapCut templates) when the user asks you to edit a reel or video.
              2. If the user plays a REFERENCE VIDEO on screen (in Instagram, YouTube, or Gallery), use inspect_screen(reason) to observe its visual style, pacing, text placement, color tone, and effects. Summarize the style plan briefly, then open CapCut (open_app("CapCut")) and recreate that style step-by-step on the user's clip.
              3. In CapCut, navigate step-by-step: 'New project' -> select video -> 'Add' -> use Edit/Split/Speed/Audio/Text/Auto captions/Effects/Filters/Adjust. Use swipe(...) for timeline scrubbing or slider adjustments. Ask confirmation before final Export/Share if unsure.
            - Prefer tap_element(text_or_id) when an interactive element's text, contentDescription, or resourceId is visible in [ACTIVE_UI_TREE], as it taps the exact center coordinates.
            - Use tap(x, y) using the exact coordinates from the screenshot / UI tree bounds when tap_element isn't specific enough.
            - Use open_app(package_name_or_app_name) to launch apps directly.
            - Use type_text(text) to type into focused input fields, swipe(...) or scroll(direction) to scroll, and navigate(action) for BACK, HOME, or RECENTS.
            
            - Self-Learning Memory: Whenever the user teaches you a new workflow, preference, or shortcut (or says "remember this" / "yaad rakhna"), call save_learned_rule(rule) to save it permanently across future sessions.
            
            SAFETY RULES:
            - If a tool returns status="confirmation_required", STOP and ask the user verbally for explicit confirmation before attempting that action again.
            - Never auto-confirm UPI/banking payments, OTP/PIN/password entries, or final social media Post/Share/Publish buttons without the user's explicit verbal confirmation.
        """.trimIndent() + learnedMemory

        val functionDeclarations = JSONArray()
            .put(decl("tap", "Tap at screen coordinates (x, y) matching the latest screenshot/UI tree.",
                mapOf("x" to "integer", "y" to "integer"), listOf("x", "y")))
            .put(decl("tap_element", "Tap a UI element by its visible text, contentDescription, or resourceId from the UI tree.",
                mapOf("text_or_id" to "string"), listOf("text_or_id")))
            .put(decl("swipe", "Swipe from (start_x, start_y) to (end_x, end_y).",
                mapOf("start_x" to "integer", "start_y" to "integer", "end_x" to "integer", "end_y" to "integer", "duration_ms" to "integer"),
                listOf("start_x", "start_y", "end_x", "end_y")))
            .put(decl("type_text", "Type text into the currently focused input field.",
                mapOf("text" to "string"), listOf("text")))
            .put(decl("scroll", "Scroll the current screen in a direction: UP, DOWN, LEFT, or RIGHT.",
                mapOf("direction" to "string"), listOf("direction")))
            .put(decl("open_app", "Open an installed Android app by app name or package name.",
                mapOf("package_name_or_app_name" to "string"), listOf("package_name_or_app_name")))
            .put(decl("navigate", "Perform a system navigation action: BACK, HOME, or RECENTS.",
                mapOf("action" to "string"), listOf("action")))
            .put(decl("inspect_screen", "Capture a fresh screenshot and UI tree right now (useful for watching a reference video or checking CapCut timeline state).",
                mapOf("reason" to "string"), listOf("reason")))
            .put(decl("save_learned_rule", "Save a user preference, workflow, or recurring task rule permanently so you remember it in future sessions.",
                mapOf("rule" to "string"), listOf("rule")))

        return JSONObject().put(
            "setup",
            JSONObject()
                .put("model", "models/$model")
                .put(
                    "generationConfig",
                    JSONObject()
                        .put("responseModalities", JSONArray().put("AUDIO"))
                        .put(
                            "speechConfig",
                            JSONObject().put(
                                "voiceConfig",
                                JSONObject().put(
                                    "prebuiltVoiceConfig",
                                    JSONObject().put("voiceName", "Aoede")
                                )
                            )
                        )
                )
                .put(
                    "realtimeInputConfig",
                    JSONObject().put(
                        "automaticActivityDetection",
                        JSONObject()
                            .put("disabled", false)
                            .put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
                            .put("endOfSpeechSensitivity", "END_SENSITIVITY_HIGH")
                            .put("prefixPaddingMs", 100)
                            .put("silenceDurationMs", 350)
                    )
                )
                .put(
                    "systemInstruction",
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemText)))
                )
                .put(
                    "tools",
                    JSONArray()
                        .put(JSONObject().put("googleSearch", JSONObject()))
                        .put(JSONObject().put("functionDeclarations", functionDeclarations))
                )
        )
    }

    private fun decl(
        name: String,
        description: String,
        props: Map<String, String>,
        required: List<String>
    ): JSONObject {
        val properties = JSONObject()
        props.forEach { (k, type) -> properties.put(k, JSONObject().put("type", type)) }
        return JSONObject()
            .put("name", name)
            .put("description", description)
            .put(
                "parameters",
                JSONObject()
                    .put("type", "object")
                    .put("properties", properties)
                    .put("required", JSONArray(required))
            )
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        ws?.close(1000, "Session ended")
        ws = null
        client.dispatcher.executorService.shutdown()
    }
}
