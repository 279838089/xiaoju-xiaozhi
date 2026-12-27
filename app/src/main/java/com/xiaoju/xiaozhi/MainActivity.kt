package com.xiaoju.xiaozhi

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 小橘子 · 小智版主界面：
 * 全屏 WebView 加载 assets/web/index.html（小橘子动画引擎），
 * 原生层负责小智语音链路（XiaozhiClient）并把状态/字幕/音量推给 JS（window.XiaoJu）。
 */
class MainActivity : Activity(), XiaozhiClient.Listener {

    private lateinit var prefs: Prefs
    private lateinit var client: XiaozhiClient
    private lateinit var webView: WebView
    private val ui = Handler(Looper.getMainLooper())

    private lateinit var cam: CameraWatcher
    private lateinit var locWeather: LocationWeather
    private var lastWeatherAt = 0L
    private var weatherLoading = false
    private var lastPresenceAt = 0L
    private var lastCamPatchAt = 0L
    private var lastPresenceSent = false
    private var pageReady = false
    private var lastJsError = ""
    private var diagView: TextView? = null
    private var state = "idle"
    private var connected = true
    private var lastError = ""
    private var emotion = "neutral"
    private var history = JSONArray()
    private var rounds = 0

    private var micSentAt = 0L
    private var volSentAt = 0L

    private var batteryPct = 100
    private var charging = false
    private var wifi = 3

    private var lastInteraction = 0L
    private var panelShown = false
    private var panelShownAt = 0L
    private var sleepy = false

    // 手势
    private var downX = 0f
    private var downY = 0f
    private var downAt = 0L
    private var longFired = false

    private fun now() = System.currentTimeMillis()

    private val longPressRunnable = Runnable {
        longFired = true
        lastInteraction = now()
        if (panelShown) hidePanel()
        openSettings()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        lastInteraction = now()

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyOrientation()
        setupWebView()
        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        root.addView(webView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        diagView = TextView(this).apply {
            text = "小橘子启动中…"
            setTextColor(0xFF29E3FF.toInt())
            textSize = 15f
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            setPadding(56, 56, 56, 56)
            visibility = View.VISIBLE
        }
        root.addView(diagView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        setContentView(root)
        enterImmersive()

        loadHistory()
        client = XiaozhiClient(prefs, this)
        cam = CameraWatcher(this) { present, x, y -> onCameraPresence(present, x, y) }
        locWeather = LocationWeather(this)
        lastWeatherAt = prefs.weatherTs

        val batteryFilter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        val screenFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(batteryReceiver, batteryFilter, Context.RECEIVER_NOT_EXPORTED)
            registerReceiver(screenReceiver, screenFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(batteryReceiver, batteryFilter)
            registerReceiver(screenReceiver, screenFilter)
        }
        requestPermsIfNeeded()
        ui.postDelayed(ticker, 4000)
    }

    override fun onResume() {
        super.onResume()
        enterImmersive()
        applyOrientation()
        if (::client.isInitialized && pageReady) client.onConfigChanged()
        if (pageReady) patchJS(JSONObject().put("character", prefs.character))
        if (::cam.isInitialized) syncCamera()
        refreshWeatherIfNeeded()
    }

    override fun onPause() {
        super.onPause()
        if (::cam.isInitialized) cam.stop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersive()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // 返回键不退出，避免误触；退出请用设置页里的按钮
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        if (::cam.isInitialized) cam.stop()
        runCatching { unregisterReceiver(batteryReceiver) }
        runCatching { unregisterReceiver(screenReceiver) }
        if (::client.isInitialized) client.shutdown()
        super.onDestroy()
    }

    // ============================ 摄像头互动（有人靠近→睁眼 / 视线跟随） ============================

    private fun syncCamera() {
        val want = prefs.cameraEnabled && state == "idle"
        cam.enabled = prefs.cameraEnabled
        if (want && !cam.running) cam.start()
        else if (!want && cam.running) cam.stop()
    }

    private fun onCameraPresence(present: Boolean, x: Float, y: Float) {
        ui.post { handleCameraPresence(present, x, y) }
    }

    private fun handleCameraPresence(present: Boolean, x: Float, y: Float) {
        if (state != "idle") return
        val t = now()
        if (present) lastPresenceAt = t
        val changed = present != lastPresenceSent
        if (!changed && t - lastCamPatchAt < 100) return
        lastCamPatchAt = t
        lastPresenceSent = present
        val o = JSONObject().put("presence", present)
        if (present) o.put("lookX", x.toDouble()).put("lookY", y.toDouble())
        patchJS(o)
        if (present && sleepy) {
            sleepy = false
            patchJS(JSONObject().put("sleepy", false))
        }
    }

    // ============================ 界面设置 ============================

    private fun applyOrientation() {
        requestedOrientation = when (prefs.orientation) {
            1 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            2 -> ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
            else -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
    }

    @Suppress("DEPRECATION")
    private fun enterImmersive() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
    }

    private fun setupWebView() {
        webView = WebView(this)
        webView.setBackgroundColor(Color.BLACK)
        webView.overScrollMode = View.OVER_SCROLL_NEVER
        webView.isVerticalScrollBarEnabled = false
        webView.isHorizontalScrollBarEnabled = false
        webView.isLongClickable = false
        webView.setOnLongClickListener { true }
        val s = webView.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.setSupportZoom(false)
        s.builtInZoomControls = false
        s.displayZoomControls = false
        s.textZoom = 100
        s.cacheMode = WebSettings.LOAD_NO_CACHE
        s.allowFileAccess = true
        s.useWideViewPort = false
        s.loadWithOverviewMode = false
        WebView.setWebContentsDebuggingEnabled(true)
        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(m: ConsoleMessage?): Boolean {
                if (m != null) {
                    Log.d("XiaoJu", "JS: ${m.message()} (${m.sourceId()}:${m.lineNumber()})")
                    if (m.messageLevel() == ConsoleMessage.MessageLevel.ERROR) lastJsError = m.message()
                }
                return true
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                pageReady = true
                lastJsError = ""
                pushAll()
                client.onConfigChanged()
                ui.postDelayed({ checkFrontend() }, 1800)
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                val desc = if (Build.VERSION.SDK_INT >= 23) error?.description?.toString() ?: "" else ""
                showDiag("小橘子页面加载失败\n\n$desc\n${request?.url ?: ""}")
            }
        }
        webView.setOnTouchListener { _, ev -> handleTouch(ev); true }
        webView.loadUrl("file:///android_asset/web/index.html")
    }

    // ============================ 手势 ============================

    private fun handleTouch(ev: MotionEvent) {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x; downY = ev.y; downAt = now(); longFired = false
                ui.postDelayed(longPressRunnable, 650)
            }
            MotionEvent.ACTION_MOVE -> {
                if (Math.abs(ev.x - downX) > 40 || Math.abs(ev.y - downY) > 40) {
                    ui.removeCallbacks(longPressRunnable)
                }
            }
            MotionEvent.ACTION_UP -> {
                ui.removeCallbacks(longPressRunnable)
                if (longFired) { longFired = false; return }
                val moved = Math.abs(ev.x - downX) > 40 || Math.abs(ev.y - downY) > 40
                val dur = now() - downAt
                if (!moved && dur < 600) onTap()
            }
            MotionEvent.ACTION_CANCEL -> {
                ui.removeCallbacks(longPressRunnable)
                longFired = false
            }
        }
    }

    private fun onTap() {
        lastInteraction = now()
        if (sleepy) {
            sleepy = false
            patchJS(JSONObject().put("sleepy", false))
        }
        if (panelShown) { hidePanel(); return }
        client.tap()
    }

    private fun openSettings() {
        runCatching { startActivity(Intent(this, SettingsActivity::class.java)) }
    }

    // ============================ 权限 ============================

    private fun requestPermsIfNeeded() {
        val need = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.RECORD_AUDIO)
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.CAMERA)
        }
        if (prefs.weatherEnabled && (
                checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED ||
                    checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED
                )
        ) {
            need.add(Manifest.permission.ACCESS_FINE_LOCATION)
            need.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            need.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1001)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                lastError = "需要麦克风权限才能对话，请在系统设置里允许"
                connected = false
                patchJS(JSONObject().put("connected", false).put("error", lastError))
            }
            syncCamera()
            refreshWeatherIfNeeded(true)
        }
    }

    // ============================ JS 桥接 ============================

    private fun js(code: String) {
        if (!pageReady) return
        ui.post { runCatching { webView.evaluateJavascript(code, null) } }
    }

    private fun patchJS(o: JSONObject) = js("XiaoJu.patch($o)")

    private fun decodeJsString(v: String?): String {
        if (v == null || v == "null") return ""
        return try { JSONArray("[$v]").optString(0, "") } catch (_: Throwable) { v.trim('"') }
    }

    /** 检测前端脚本是否真的跑起来了；连续几次都没出帧才显示错误（避免 WebView 被遮挡时误报/纯黑屏无从排查） */
    private fun checkFrontend(attempt: Int = 1) {
        if (!pageReady) return
        webView.evaluateJavascript(
            "(window.XiaoJu && typeof XiaoJu.alive === 'function') ? XiaoJu.alive() : 'NO_JS'"
        ) { v ->
            val s = decodeJsString(v)
            val frames = s.substringBefore('|').toIntOrNull() ?: -1
            val jsErr = s.substringAfter('|', "")
            val bad = s == "NO_JS" || frames <= 0 || jsErr.isNotEmpty() || lastJsError.isNotEmpty()
            if (!bad) {
                hideDiag()
            } else if (attempt < 3) {
                // 刚启动或被通知栏 / 锁屏遮挡时 rAF 可能还没出帧，过 2 秒再看一次
                ui.postDelayed({ checkFrontend(attempt + 1) }, 2000)
            } else {
                val detail = when {
                    lastJsError.isNotEmpty() -> lastJsError
                    jsErr.isNotEmpty() -> jsErr
                    else -> "脚本未执行（可能是 WebView 版本过旧）"
                }
                showDiag("小橘子脚本没有正常运行\n\n$detail\n\n请截图反馈；\n也可用 USB 连电脑执行：\nadb logcat -s XiaoJu")
            }
        }
    }

    private fun showDiag(msg: String) {
        ui.post {
            val v = diagView ?: return@post
            v.text = msg
            v.visibility = View.VISIBLE
        }
    }

    private fun hideDiag() {
        ui.post {
            val v = diagView ?: return@post
            if (v.visibility != View.GONE) v.visibility = View.GONE
        }
    }

    private fun pushAll() {
        val o = JSONObject()
        o.put("state", state)
        o.put("character", prefs.character)
        o.put("emotion", emotion)
        o.put("subtitle", "")
        o.put("connected", connected)
        o.put("error", lastError)
        o.put("battery", batteryPct)
        o.put("charging", charging)
        o.put("wifi", wifi)
        o.put("rounds", rounds)
        o.put("history", history)
        o.put("sleepy", sleepy)
        o.put("mic", 0.0)
        o.put("vol", 0.0)
        prefs.weatherJson.takeIf { it.isNotEmpty() }?.let {
            runCatching { o.put("weather", JSONObject(it)) }
        }
        patchJS(o)
    }

    private fun normLevel(v: Float): Double = sqrt(min(1.0, (v * 3.5).toDouble()))

    // ============================ 小智回调（主线程） ============================

    override fun onState(state: String) {
        this.state = state
        if (state == "listening" || state == "thinking" || state == "speaking" || state == "connecting") {
            lastInteraction = now()
            if (sleepy) { sleepy = false; patchJS(JSONObject().put("sleepy", false)) }
            if (panelShown) hidePanel()
        }
        val o = JSONObject().put("state", state)
        when (state) {
            "listening" -> o.put("subtitle", "").put("emotion", "neutral").put("vol", 0.0).put("connected", connected).put("error", "")
            "idle" -> o.put("subtitle", "").put("vol", 0.0).put("connected", connected).put("error", lastError).put("emotion", "neutral")
            "error" -> o.put("connected", connected).put("error", lastError).put("emotion", "neutral")
            "connecting" -> o.put("error", "")
        }
        patchJS(o)
        syncCamera()
    }

    override fun onConnected(ok: Boolean) {
        connected = ok
        if (ok) lastError = ""
        patchJS(JSONObject().put("connected", ok).put("error", if (ok) "" else lastError))
    }

    override fun onSubtitle(text: String) {
        patchJS(JSONObject().put("subtitle", text))
    }

    override fun onEmotion(emotion: String) {
        this.emotion = emotion
        patchJS(JSONObject().put("emotion", emotion))
    }

    override fun onMicLevel(level: Float) {
        val t = now()
        if (t - micSentAt >= 90) {
            micSentAt = t
            patchJS(JSONObject().put("mic", normLevel(level)))
        }
    }

    override fun onVolume(level: Float) {
        val t = now()
        if (t - volSentAt >= 90 || level < 0.001f) {
            volSentAt = t
            patchJS(JSONObject().put("vol", normLevel(level)))
        }
    }

    override fun onRoundDone(user: String, ai: String) {
        rounds++
        val list = ArrayList<JSONObject>()
        for (i in 0 until history.length()) {
            history.optJSONObject(i)?.let { list.add(it) }
        }
        list.add(JSONObject().put("u", user).put("a", ai))
        while (list.size > 12) list.removeAt(0)
        history = JSONArray(list)
        saveHistory()
        patchJS(JSONObject().put("rounds", rounds).put("history", history))
    }

    override fun onError(message: String) {
        lastError = message
    }

    override fun onNeedActivation(code: String) {
        lastError = "需要激活：请打开 xiaozhi.me 输入激活码 $code"
    }

    // ============================ 历史与电量 ============================

    private fun loadHistory() {
        rounds = prefs.rounds
        history = try { JSONArray(prefs.historyJson) } catch (_: Throwable) { JSONArray() }
    }

    private fun saveHistory() {
        prefs.historyJson = history.toString()
        prefs.rounds = rounds
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            val lvl = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            if (lvl >= 0 && scale > 0) batteryPct = lvl * 100 / scale
            val st = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            charging = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> client.stopSession()
                Intent.ACTION_SCREEN_ON -> lastInteraction = now()
            }
        }
    }

    private fun readWifi(): Int {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val net = cm.activeNetwork ?: return 0
            val caps = cm.getNetworkCapabilities(net) ?: return 0
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return 1
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return 4   // 移动网络按满格显示
            if (Build.VERSION.SDK_INT >= 29) {
                val ss = caps.signalStrength
                if (ss != NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED) {
                    return when {
                        ss >= -55 -> 4
                        ss >= -66 -> 3
                        ss >= -77 -> 2
                        ss >= -88 -> 1
                        else -> 0
                    }
                }
            }
            3
        } catch (_: Throwable) { 3 }
    }

    // ============================ 定时器：屏保 / 打盹 / 电量 ============================

    private val ticker = object : Runnable {
        override fun run() {
            runCatching { tick() }
            ui.postDelayed(this, 5000)
        }
    }

    private fun tick() {
        val t = now()
        wifi = readWifi()
        patchJS(JSONObject().put("battery", batteryPct).put("charging", charging).put("wifi", wifi))

        val busy = state == "listening" || state == "thinking" || state == "speaking" || state == "connecting"
        if (busy) {
            lastInteraction = t
            if (panelShown) { panelShown = false; js("XiaoJu.hideInfo()") }
            return
        }
        val idleMs = t - lastInteraction

        // 面板屏保
        if (!panelShown && prefs.panelEnabled && state == "idle" && connected && idleMs >= prefs.panelIdleSec * 1000L) {
            panelShown = true
            panelShownAt = t
            js("XiaoJu.showInfo()")
        }
        if (panelShown && t - panelShownAt >= prefs.panelShowSec * 1000L) {
            hidePanel()
        }

        // 长时间无人：猫眼打盹（摄像头最近 5 秒内看到过人就不打盹）
        val sleepAfter = prefs.sleepAfterSec
        if (!sleepy && sleepAfter > 0 && state == "idle" && idleMs >= sleepAfter * 1000L && (t - lastPresenceAt) > 5000) {
            sleepy = true
            patchJS(JSONObject().put("sleepy", true))
        }
        refreshWeatherIfNeeded()
    }

    // ============================ 定位与天气 ============================

    private fun refreshWeatherIfNeeded(force: Boolean = false) {
        if (!prefs.weatherEnabled) return
        if (!::locWeather.isInitialized || !locWeather.hasPermission()) return
        val t = now()
        if (!force && lastWeatherAt > 0 && t - lastWeatherAt < 30 * 60_000L) return
        if (weatherLoading) return
        weatherLoading = true
        locWeather.refresh { info ->
            weatherLoading = false
            if (info != null) {
                lastWeatherAt = info.updatedAt
                prefs.weatherTs = info.updatedAt
                prefs.weatherJson = info.toJson().toString()
                patchJS(JSONObject().put("weather", info.toJson()))
            }
        }
    }

    private fun hidePanel() {
        panelShown = false
        lastInteraction = now()
        js("XiaoJu.hideInfo()")
    }
}
