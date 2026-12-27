package com.xiaoju.xiaozhi

import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 小智 WebSocket 客户端（协议参考 xiaozhi-esp32 docs/websocket_zh.md）
 *
 * 状态机：idle → connecting → listening → thinking → speaking → listening … → idle
 * 所有协议逻辑都在单线程 worker 上串行执行；回调通过 main Handler 抛给 UI。
 */
class XiaozhiClient(private val prefs: Prefs, private val listener: Listener) {

    interface Listener {
        fun onState(state: String)                 // connecting | listening | thinking | speaking | idle | error
        fun onConnected(ok: Boolean)
        fun onSubtitle(text: String)
        fun onEmotion(emotion: String)
        fun onMicLevel(level: Float)
        fun onVolume(level: Float)
        fun onRoundDone(user: String, ai: String)
        fun onError(message: String)
        fun onNeedActivation(code: String)
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "xz-worker").apply { isDaemon = true }
    }
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private val ota = OtaClient(prefs)

    private val audio = AudioEngine(
        onFrame = { data, len -> runOnWorker { onMicFrame(data, len) } },
        onMicLevel = { lvl -> runOnWorker { onMicLevelInternal(lvl) } },
        onVolLevel = { lvl -> emit { listener.onVolume(lvl) } },
        onPlaybackDone = { runOnWorker { handlePlaybackDone() } },
        onError = { msg -> runOnWorker { fail(msg, reconnect = false) } }
    )

    // ======================= 以下字段只在 worker 线程访问 =======================
    private var ws: WebSocket? = null
    private var sessionId = ""
    private var helloOk = false
    private var phase = "idle"
    private var convActive = false
    private var persistentListen = false
    private var downSampleRate = 24000
    private var lastVoiceAt = 0L
    private var listenStartedAt = 0L
    private var connectingAt = 0L
    private var ignoreTtsUntil = 0L
    private var lastUserText = ""
    private var lastAiText = ""
    private var expectTtsStop = false
    private var retryCount = 0
    private var retryScheduled = false
    private var activationPolling = false
    private var shutdown = false
    private var monitorRunning = false
    private var voiceHits = 0
    private var wakeCooldownUntil = 0L
    private var visionUrl = ""
    private var visionToken = ""

    init {
        worker.scheduleAtFixedRate({ runOnWorker { tick() } }, 500, 500, TimeUnit.MILLISECONDS)
    }

    // ======================= 主线程可调用的入口 =======================
    /** 设置变更后调用（常听模式 / 语音唤醒开关等） */
    fun onConfigChanged() = runOnWorker {
        if (shutdown) return@runOnWorker
        if (prefs.alwaysListen && !convActive && phase == "idle") startSession(true)
        else if (!prefs.alwaysListen && persistentListen) stopSessionInternal()
        // 语音唤醒：保持一条预连接（hello 握手好但不发 listen），一开口立即进入聆听
        if (!prefs.alwaysListen && prefs.voiceWake && !convActive && phase == "idle" && !(helloOk && ws != null)) {
            retryCount = 0
            ensureConnection()
        }
        if (!prefs.voiceWake && monitorRunning) stopMonitor()
    }

    /** 用户轻点屏幕 */
    fun tap() = runOnWorker { onTap() }

    /** 结束当前会话 */
    fun stopSession() = runOnWorker { stopSessionInternal() }

    fun shutdown() {
        shutdown = true
        runOnWorker {
            try { ws?.close(1000, "bye") } catch (_: Throwable) {}
            ws = null
            helloOk = false
            stopMonitor()
            audio.release()
        }
    }

    // ======================= 内部工具 =======================
    private fun now() = System.currentTimeMillis()

    private fun runOnWorker(fn: () -> Unit) {
        try {
            worker.execute {
                try { fn() } catch (t: Throwable) { log("worker error: $t") }
            }
        } catch (_: Throwable) {}
    }

    private fun emit(fn: () -> Unit) {
        main.post { try { fn() } catch (_: Throwable) {} }
    }

    private fun log(msg: String) {
        Log.d("XiaoJu", msg)
    }

    // ======================= 用户交互 =======================
    private fun onTap() {
        when (phase) {
            "idle", "error" -> startSession(false)
            "connecting" -> { /* 连接很快，忽略 */ }
            "listening" -> stopSessionInternal()
            "thinking" -> stopSessionInternal()
            "speaking" -> interruptSpeaking()
        }
    }

    private fun startSession(persistent: Boolean) {
        stopMonitor()
        convActive = true
        persistentListen = persistent
        retryCount = 0
        lastUserText = ""
        lastAiText = ""
        if (helloOk && ws != null) sendListenStart() else ensureConnection()
    }

    private fun stopSessionInternal() {
        convActive = false
        persistentListen = false
        val sock = ws
        if (sock != null && helloOk) {
            val msg = when (phase) {
                "listening" -> JSONObject().put("session_id", sessionId).put("type", "listen").put("state", "stop")
                "thinking", "speaking" -> JSONObject().put("session_id", sessionId).put("type", "abort")
                else -> null
            }
            if (msg != null) runCatching { sock.send(msg.toString()) }
        }
        audio.stopMic()
        audio.interrupt()
        expectTtsStop = false
        phase = "idle"
        emit {
            listener.onState("idle")
            listener.onSubtitle("")
            listener.onVolume(0f)
        }
        syncVoiceMonitor()
    }

    // ======================= 语音唤醒（本地音量监测，不上传） =======================
    private fun stopMonitor() {
        if (!monitorRunning) return
        monitorRunning = false
        voiceHits = 0
        audio.stopMonitor()
    }

    private fun syncVoiceMonitor() {
        val want = !shutdown && prefs.voiceWake && !prefs.alwaysListen &&
                phase == "idle" && !convActive && helloOk && ws != null
        if (want && !monitorRunning) {
            monitorRunning = true
            voiceHits = 0
            audio.startMonitor { lvl -> runOnWorker { onMonitorLevel(lvl) } }
        } else if (!want && monitorRunning) {
            stopMonitor()
        }
    }

    private fun onMonitorLevel(level: Float) {
        if (!monitorRunning || phase != "idle" || convActive) return
        val t = now()
        if (t < wakeCooldownUntil) return
        if (level > 0.055f) {
            voiceHits++
            if (voiceHits >= 2) {
                voiceHits = 0
                wakeCooldownUntil = t + 2500
                log("voice wake (level=" + String.format(java.util.Locale.US, "%.3f", level) + ")")
                startSession(false)
            }
        } else {
            voiceHits = 0
        }
    }

    private fun interruptSpeaking() {
        val sock = ws
        if (sock != null && helloOk) {
            runCatching {
                sock.send(
                    JSONObject().put("session_id", sessionId).put("type", "abort")
                        .put("reason", "wake_word_detected").toString()
                )
            }
        }
        audio.interrupt()
        expectTtsStop = false
        ignoreTtsUntil = now() + 1200
        emit { listener.onVolume(0f) }
        if (convActive && helloOk && ws != null) sendListenStart()
        else { phase = "idle"; emit { listener.onState("idle") } }
    }

    // ======================= 连接管理 =======================
    private fun ensureConnection() {
        if (phase == "connecting") return
        phase = "connecting"
        connectingAt = now()
        emit { listener.onState("connecting") }

        val url: String
        val token: String
        try {
            if (prefs.mode == "custom") {
                url = prefs.customUrl
                token = prefs.customToken
                if (!url.startsWith("ws://") && !url.startsWith("wss://")) {
                    throw IllegalStateException("请在设置里填写 ws:// 或 wss:// 地址")
                }
            } else {
                val cfg = ota.fetch()
                if (!cfg.activationCode.isNullOrEmpty()) {
                    emit { listener.onNeedActivation(cfg.activationCode) }
                    startActivationPolling()
                    fail("需要激活：请打开 xiaozhi.me 输入激活码 ${cfg.activationCode}", reconnect = false)
                    return
                }
                url = cfg.wsUrl
                token = cfg.token
            }
        } catch (t: Throwable) {
            fail("获取小智配置失败：${t.message ?: t.javaClass.simpleName}", reconnect = false)
            return
        }

        val auth = when {
            token.isEmpty() -> ""
            token.startsWith("Bearer ") -> token
            else -> "Bearer $token"
        }
        val req = Request.Builder().url(url)
            .header("Protocol-Version", "1")
            .header("Device-Id", prefs.deviceId)
            .header("Client-Id", prefs.clientId)
            .apply { if (auth.isNotEmpty()) header("Authorization", auth) }
            .build()
        try {
            ws = http.newWebSocket(req, wsListener)
        } catch (t: Throwable) {
            fail("连接失败：${t.message ?: t.javaClass.simpleName}", reconnect = false)
        }
    }

    private val wsListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            runOnWorker {
                if (ws !== webSocket) return@runOnWorker
                log("ws open ${response.code}")
                val hello = JSONObject()
                    .put("type", "hello")
                    .put("version", 1)
                    .put("features", JSONObject().put("mcp", true))
                    .put("transport", "websocket")
                    .put(
                        "audio_params", JSONObject()
                            .put("format", "opus")
                            .put("sample_rate", OpusCodec.UPLINK_RATE)
                            .put("channels", 1)
                            .put("frame_duration", OpusCodec.FRAME_MS)
                    )
                webSocket.send(hello.toString())
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            runOnWorker { if (ws === webSocket) handleText(text) }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            runOnWorker { if (ws === webSocket) handleBinary(bytes) }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            log("ws closing $code $reason")
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            runOnWorker { if (ws === webSocket) handleDisconnect("与服务器的连接已断开") }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            runOnWorker {
                if (ws === webSocket) handleDisconnect("网络异常：${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    private fun handleDisconnect(reason: String) {
        if (shutdown) return
        ws = null
        helloOk = false
        stopMonitor()
        audio.stopMic()
        audio.interrupt()
        expectTtsStop = false
        if (convActive || persistentListen || prefs.voiceWake) {
            fail(reason, reconnect = true)
        } else {
            phase = "idle"
            emit { listener.onState("idle") }
        }
    }

    private fun fail(msg: String, reconnect: Boolean) {
        log("FAIL: $msg")
        phase = "error"
        emit {
            listener.onError(msg)
            listener.onConnected(false)
            listener.onState("error")
        }
        if (reconnect && (convActive || persistentListen || prefs.voiceWake)) scheduleReconnect()
    }

    private fun scheduleReconnect() {
        if (retryScheduled || shutdown) return
        retryScheduled = true
        retryCount++
        val delay = minOf(15000L, 1500L shl minOf(retryCount - 1, 4))
        log("reconnect in ${delay}ms (try $retryCount)")
        worker.schedule({
            runOnWorker {
                retryScheduled = false
                if (!shutdown && (convActive || persistentListen || prefs.voiceWake)) {
                    phase = "idle"
                    ensureConnection()
                }
            }
        }, delay, TimeUnit.MILLISECONDS)
    }

    private fun startActivationPolling() {
        if (activationPolling) return
        activationPolling = true
        worker.schedule({
            runOnWorker {
                var activated = false
                try { activated = ota.pollActivate() } catch (_: Throwable) {}
                activationPolling = false
                if (activated) {
                    log("activation ok, reconnecting")
                    phase = "idle"
                    ensureConnection()
                } else if (!shutdown) {
                    startActivationPolling()
                }
            }
        }, 3000, TimeUnit.MILLISECONDS)
    }

    // ======================= 协议消息 =======================
    private fun sendListenStart() {
        val sock = ws ?: return
        if (!helloOk) return
        lastUserText = ""
        lastAiText = ""
        expectTtsStop = false
        val msg = JSONObject()
            .put("session_id", sessionId)
            .put("type", "listen")
            .put("state", "start")
            .put("mode", "auto")
        sock.send(msg.toString())
        audio.startMic()
        phase = "listening"
        listenStartedAt = now()
        lastVoiceAt = listenStartedAt
        emit {
            listener.onState("listening")
            listener.onSubtitle("")
        }
    }

    private fun enterThinking() {
        if (phase == "thinking") return
        audio.stopMic()
        expectTtsStop = false
        phase = "thinking"
        emit { listener.onState("thinking") }
    }

    private fun handleText(text: String) {
        val j = try { JSONObject(text) } catch (e: Exception) { log("bad json: $text"); return }
        val type = j.optString("type")
        if (type != "hello" && type != "mcp" && (phase == "idle" || phase == "error")) {
            log("drop $type while $phase")
            return
        }
        when (type) {
            "hello" -> {
                helloOk = true
                sessionId = j.optString("session_id")
                val ap = j.optJSONObject("audio_params")
                val sr = ap?.optInt("sample_rate", 24000) ?: 24000
                if (sr in 8000..48000) downSampleRate = sr
                retryCount = 0
                log("hello session=$sessionId down=$downSampleRate")
                emit { listener.onConnected(true) }
                if (convActive) sendListenStart()
                else {
                    phase = "idle"
                    emit { listener.onState("idle") }
                    syncVoiceMonitor()
                }
            }
            "stt" -> {
                val t = j.optString("text")
                if (t.isNotEmpty()) {
                    lastUserText = t
                    emit { listener.onSubtitle(t) }
                }
                if (phase == "listening") enterThinking()
            }
            "llm" -> {
                val e = j.optString("emotion")
                if (e.isNotEmpty()) emit { listener.onEmotion(e) }
            }
            "tts" -> handleTts(j)
            "mcp" -> handleMcp(j.optJSONObject("payload"))
            "system" -> log("system: $text")
            else -> log("msg: $text")
        }
    }

    private fun handleTts(j: JSONObject) {
        when (j.optString("state")) {
            "start" -> {
                expectTtsStop = true
                if (phase != "speaking") {
                    phase = "speaking"
                    emit { listener.onState("speaking") }
                    audio.startTts(downSampleRate)
                }
            }
            "sentence_start" -> {
                val t = j.optString("text")
                if (t.isNotEmpty() && !t.startsWith("%")) {
                    lastAiText += t
                    emit { listener.onSubtitle(t) }
                }
            }
            "stop" -> {
                if (expectTtsStop) audio.markTtsStop() else log("ignore stale tts stop")
            }
        }
    }

    private fun handleBinary(bytes: ByteString) {
        if (phase == "idle" || phase == "error" || phase == "connecting") return   // 会话已结束，丢弃残留音频
        if (phase == "listening" && now() < ignoreTtsUntil) return                   // 打断后残留的旧音频
        if (phase != "speaking") {
            // 未收到 tts start 即来音频：容错进入说话状态
            phase = "speaking"
            expectTtsStop = true
            emit { listener.onState("speaking") }
            audio.startTts(downSampleRate)
        }
        if (expectTtsStop) audio.writeOpus(bytes.toByteArray())
    }

    private fun handleMcp(payload: JSONObject?) {
        if (payload == null) return
        val method = payload.optString("method")
        val id = payload.opt("id")
        when (method) {
            "initialize" -> {
                val params = payload.optJSONObject("params")
                // 服务端下发的视觉理解接口（设备拍照 → 上传 → 拿到文字描述）
                val vision = params?.optJSONObject("capabilities")?.optJSONObject("vision")
                if (vision != null) {
                    val u = vision.optString("url")
                    if (u.startsWith("http://") || u.startsWith("https://")) {
                        visionUrl = u
                        visionToken = vision.optString("token")
                        log("vision config: $u")
                    }
                }
                val pv = params?.optString("protocolVersion")?.takeIf { it.isNotEmpty() } ?: "2024-11-05"
                val result = JSONObject()
                    .put("protocolVersion", pv)
                    .put("capabilities", JSONObject().put("tools", JSONObject()))
                    .put("serverInfo", JSONObject().put("name", "xiaoju-phone").put("version", "1.0.0"))
                mcpRespond(id, result)
            }
            "tools/list" -> {
                val tools = JSONArray()
                if (prefs.weatherEnabled) {
                    tools.put(
                        JSONObject()
                            .put("name", "self.location.get")
                            .put("description", "获取设备当前所在的经纬度、城市名和当地实时天气（用户问「我在哪」「这里天气怎么样」时使用）")
                            .put("inputSchema", JSONObject().put("type", "object").put("properties", JSONObject()))
                    )
                }
                if (visionUrl.isNotEmpty()) {
                    val props = JSONObject().put(
                        "question",
                        JSONObject().put("type", "string").put("description", "The question that you want to ask about the photo.")
                    )
                    tools.put(
                        JSONObject()
                            .put("name", "self.camera.take_photo")
                            .put(
                                "description",
                                "Always remember you have a camera. If the user asks you to see something, use this tool to take a photo and then explain it.\n" +
                                    "Args:\n  `question`: The question that you want to ask about the photo.\n" +
                                    "Return:\n  A JSON object that provides the photo information."
                            )
                            .put(
                                "inputSchema",
                                JSONObject().put("type", "object").put("properties", props)
                                    .put("required", JSONArray().put("question"))
                            )
                    )
                }
                mcpRespond(id, JSONObject().put("tools", tools))
            }
            "tools/call" -> {
                val params = payload.optJSONObject("params")
                val name = params?.optString("name") ?: ""
                when (name) {
                    "self.location.get" -> {
                        val text = prefs.weatherJson.ifEmpty { "{\"error\":\"位置尚未获取成功\"}" }
                        mcpRespond(id, mcpTextResult(text, false))
                    }
                    "self.camera.take_photo" -> {
                        val q = params?.optJSONObject("arguments")?.optString("question").orEmpty()
                        takePhotoAndExplain(id, q)
                    }
                    else -> {
                        val err = JSONObject().put("code", -32601).put("message", "No such tool")
                        val p = JSONObject().put("jsonrpc", "2.0").put("id", id).put("error", err)
                        ws?.send(
                            JSONObject().put("session_id", sessionId).put("type", "mcp").put("payload", p).toString()
                        )
                    }
                }
            }
            else -> { /* notifications/initialized 等忽略 */ }
        }
    }

    // ======================= 拍照给 AI 看（self.camera.take_photo） =======================
    private fun takePhotoAndExplain(id: Any?, question: String) {
        val url = visionUrl
        val token = visionToken
        if (url.isEmpty()) {
            mcpRespond(id, mcpTextResult("视觉服务不可用（未收到服务端的 vision 配置）", true))
            return
        }
        log("camera tool: take_photo q=${question.take(60)}")
        PhotoCapture.captureJpeg(prefs.appContext) { jpeg ->
            if (jpeg == null || jpeg.isEmpty()) {
                runOnWorker { mcpRespond(id, mcpTextResult("拍照失败", true)) }
                return@captureJpeg
            }
            val text = uploadExplain(url, token, question, jpeg)
            runOnWorker {
                if (text != null) {
                    log("camera tool result: " + text.take(120))
                    mcpRespond(id, mcpTextResult(text, false))
                } else {
                    mcpRespond(id, mcpTextResult("图片理解失败（上传或识别出错）", true))
                }
            }
        }
    }

    private fun mcpTextResult(text: String, isError: Boolean): JSONObject {
        val content = JSONArray().put(JSONObject().put("type", "text").put("text", text))
        return JSONObject().put("content", content).put("isError", isError)
    }

    private fun uploadExplain(url: String, token: String, question: String, jpeg: ByteArray): String? {
        return try {
            val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("question", question.take(300))
                .addFormDataPart("file", "camera.jpg", jpeg.toRequestBody("image/jpeg".toMediaType()))
                .build()
            val req = Request.Builder().url(url)
                .header("Device-Id", prefs.deviceId)
                .header("Client-Id", prefs.clientId)
                .apply { if (token.isNotEmpty()) header("Authorization", "Bearer $token") }
                .post(body)
                .build()
            http.newCall(req).execute().use { r ->
                val t = r.body?.string() ?: ""
                if (!r.isSuccessful) {
                    log("vision http ${r.code}: ${t.take(120)}")
                    return null
                }
                t.ifEmpty { null }
            }
        } catch (t: Throwable) {
            log("vision err: ${t.message}")
            null
        }
    }

    private fun mcpRespond(id: Any?, result: JSONObject) {
        val p = JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result)
        ws?.send(JSONObject().put("session_id", sessionId).put("type", "mcp").put("payload", p).toString())
    }

    // ======================= 音频回调 =======================
    private fun onMicFrame(data: ByteArray, len: Int) {
        if (phase != "listening" || !helloOk) return
        val sock = ws ?: return
        runCatching { sock.send(data.toByteString(0, len)) }
    }

    private fun onMicLevelInternal(level: Float) {
        if (phase == "listening" && level > 0.045f) lastVoiceAt = now()
        emit { listener.onMicLevel(level) }
    }

    private fun handlePlaybackDone() {
        if (!expectTtsStop) return
        expectTtsStop = false
        val u = lastUserText
        val a = lastAiText
        if (u.isNotEmpty() || a.isNotEmpty()) emit { listener.onRoundDone(u, a) }
        lastUserText = ""
        lastAiText = ""
        if (shutdown) return
        if (convActive && (prefs.autoContinue || persistentListen) && helloOk && ws != null) {
            sendListenStart()
        } else {
            convActive = false
            phase = "idle"
            emit {
                listener.onState("idle")
                listener.onSubtitle("")
            }
            syncVoiceMonitor()
        }
    }

    // ======================= 定时检查 =======================
    private fun tick() {
        if (shutdown) return
        val t = now()
        if (phase == "connecting" && t - connectingAt > 15000) {
            try { ws?.cancel() } catch (_: Throwable) {}
            ws = null
            helloOk = false
            fail("连接超时，请检查网络", reconnect = true)
            return
        }
        if (phase == "listening" && convActive && !persistentListen && !prefs.alwaysListen) {
            if (t - maxOf(lastVoiceAt, listenStartedAt) > 12000) {
                log("silence timeout, back to idle")
                stopSessionInternal()
            }
        }
        syncVoiceMonitor()
    }
}
