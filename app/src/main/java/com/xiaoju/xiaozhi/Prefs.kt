package com.xiaoju.xiaozhi

import android.content.Context
import android.content.SharedPreferences
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID

/** 本地配置（SharedPreferences 封装） */
class Prefs(context: Context) {
    val appContext: Context = context.applicationContext
    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences("xiaoju_cfg", Context.MODE_PRIVATE)

    /** 服务模式：official = 官方小智（自动 OTA 获取地址与 token）；custom = 自定义 WebSocket 服务器 */
    var mode: String
        get() = sp.getString("mode", "official") ?: "official"
        set(v) { sp.edit().putString("mode", v).apply() }

    var customUrl: String
        get() = sp.getString("custom_url", "") ?: ""
        set(v) { sp.edit().putString("custom_url", v.trim()).apply() }

    var customToken: String
        get() = sp.getString("custom_token", "") ?: ""
        set(v) { sp.edit().putString("custom_token", v.trim()).apply() }

    /** 设备 MAC 风格 ID，首次生成后固定 */
    val deviceId: String
        get() {
            var v = sp.getString("device_id", null)
            if (v.isNullOrBlank()) {
                v = randomDeviceId()
                sp.edit().putString("device_id", v).apply()
            }
            return v
        }

    /** 客户端实例 UUID，首次生成后固定 */
    val clientId: String
        get() {
            var v = sp.getString("client_id", null)
            if (v.isNullOrBlank()) {
                v = UUID.randomUUID().toString()
                sp.edit().putString("client_id", v).apply()
            }
            return v
        }

    fun regenerateDeviceId() {
        sp.edit().putString("device_id", randomDeviceId()).putString("client_id", UUID.randomUUID().toString()).apply()
    }

    /** 角色形象：xiaoju = 默认 OLED 猫脸；zero = 赛罗；charmander = 小火龙 */
    var character: String
        get() = sp.getString("character", Personas.DEFAULT_ID) ?: Personas.DEFAULT_ID
        set(v) { sp.edit().putString("character", v).apply() }

    /** 一轮回答结束后，是否继续聆听（会话内连续对话） */
    var autoContinue: Boolean
        get() = sp.getBoolean("auto_continue", true)
        set(v) { sp.edit().putBoolean("auto_continue", v).apply() }

    /** 常听模式：待机也保持聆听（用服务端 VAD 代替本地唤醒词，更耗电/流量） */
    var alwaysListen: Boolean
        get() = sp.getBoolean("always_listen", false)
        set(v) { sp.edit().putBoolean("always_listen", v).apply() }

    /** 直接说话唤醒：待机时本地监测麦克风音量（不上传），一开口就自动进入聆听 */
    var voiceWake: Boolean
        get() = sp.getBoolean("voice_wake", true)
        set(v) { sp.edit().putBoolean("voice_wake", v).apply() }

    /** 摄像头互动：有人靠近自动睁眼 + 猫眼视线跟随（本机处理，不预览不上传） */
    var cameraEnabled: Boolean
        get() = sp.getBoolean("camera_enabled", true)
        set(v) { sp.edit().putBoolean("camera_enabled", v).apply() }

    /** 定位与天气：用定位获取当地天气（显示在像素营地，并可通过 MCP 提供给小智） */
    var weatherEnabled: Boolean
        get() = sp.getBoolean("weather_enabled", true)
        set(v) { sp.edit().putBoolean("weather_enabled", v).apply() }

    /** 最近一次天气缓存（JSON） */
    var weatherJson: String
        get() = sp.getString("weather_json", "") ?: ""
        set(v) { sp.edit().putString("weather_json", v).apply() }

    var weatherTs: Long
        get() = sp.getLong("weather_ts", 0L)
        set(v) { sp.edit().putLong("weather_ts", v).apply() }

    /** 空闲时展示像素猫信息面板（屏保） */
    var panelEnabled: Boolean
        get() = sp.getBoolean("panel_enabled", true)
        set(v) { sp.edit().putBoolean("panel_enabled", v).apply() }

    /** 空闲多少秒后展示面板 */
    var panelIdleSec: Int
        get() = sp.getInt("panel_idle_sec", 180)
        set(v) { sp.edit().putInt("panel_idle_sec", v.coerceIn(15, 3600)).apply() }

    /** 面板展示多少秒后自动收回 */
    val panelShowSec: Int
        get() = sp.getInt("panel_show_sec", 28)

    /** 空闲多少秒后猫眼打盹（0 = 不打盹） */
    var sleepAfterSec: Int
        get() = sp.getInt("sleep_after_sec", 900)
        set(v) { sp.edit().putInt("sleep_after_sec", v.coerceIn(0, 86400)).apply() }

    /** 屏幕方向：0 = 横屏（原版视觉最佳） 1 = 竖屏（画面自动旋转 90°） 2 = 自动 */
    var orientation: Int
        get() = sp.getInt("orientation", 0)
        set(v) { sp.edit().putInt("orientation", v).apply() }

    /** 最近对话历史（JSON 数组字符串） */
    var historyJson: String
        get() = sp.getString("history", "[]") ?: "[]"
        set(v) { sp.edit().putString("history", v).apply() }

    var rounds: Int
        get() = sp.getInt("rounds", 0)
        set(v) { sp.edit().putInt("rounds", v).apply() }

    companion object {
        fun randomDeviceId(): String {
            val b = ByteArray(6)
            SecureRandom().nextBytes(b)
            b[0] = ((b[0].toInt() and 0xFC) or 0x02).toByte() // 本地管理、单播
            return b.joinToString(":") { String.format(Locale.US, "%02x", it.toInt() and 0xff) }
        }
    }
}
