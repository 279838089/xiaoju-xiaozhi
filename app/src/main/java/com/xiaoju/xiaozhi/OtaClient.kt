package com.xiaoju.xiaozhi

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * 小智 OTA 客户端：查询设备配置 / 激活状态。
 * 协议参考 xiaozhi-esp32 docs/ota_zh.md
 */
class OtaClient(private val prefs: Prefs) {

    data class Config(
        val wsUrl: String,
        val token: String,
        val activationCode: String? = null
    )

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val jsonType = "application/json; charset=utf-8".toMediaType()

    /** 查询 OTA 配置；若需要激活则返回 activationCode（调用方需轮询 pollActivate） */
    fun fetch(): Config {
        val body = buildOtaBody().toString().toRequestBody(jsonType)
        val req = Request.Builder()
            .url(OTA_URL)
            .header("Content-Type", "application/json")
            .header("Device-Id", prefs.deviceId)
            .header("Client-Id", prefs.clientId)
            .header("User-Agent", "xiaoju-phone/1.0.0")
            .header("Accept-Language", "zh-CN")
            .header("Activation-Version", "1")
            .post(body)
            .build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IllegalStateException("OTA HTTP ${resp.code}: ${text.take(160)}")
            val j = JSONObject(text)
            val ws = j.optJSONObject("websocket")
            val act = j.optJSONObject("activation")
            if (act != null && act.optString("code").isNotEmpty()) {
                return Config(
                    wsUrl = ws?.optString("url").orEmpty(),
                    token = ws?.optString("token").orEmpty(),
                    activationCode = act.optString("code")
                )
            }
            if (ws == null) throw IllegalStateException("OTA 未返回 websocket 配置")
            val url = ws.optString("url")
            if (url.isEmpty()) throw IllegalStateException("OTA 返回的 websocket 地址为空")
            return Config(url, ws.optString("token"))
        }
    }

    /** 轮询激活状态：202 等待 / 200 已激活 */
    fun pollActivate(): Boolean {
        val req = Request.Builder()
            .url(ACTIVATE_URL)
            .header("Content-Type", "application/json")
            .header("Device-Id", prefs.deviceId)
            .header("Client-Id", prefs.clientId)
            .header("User-Agent", "xiaoju-phone/1.0.0")
            .header("Accept-Language", "zh-CN")
            .header("Activation-Version", "1")
            .post("{}".toRequestBody(jsonType))
            .build()
        http.newCall(req).execute().use { resp ->
            return resp.code == 200
        }
    }

    private fun buildOtaBody(): JSONObject {
        val now = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date())
        return JSONObject().apply {
            put("version", 2)
            put("language", "zh-CN")
            put("flash_size", 16777216)
            put("minimum_free_heap_size", "65536")
            put("mac_address", prefs.deviceId)
            put("uuid", prefs.clientId)
            put("chip_model_name", "esp32s3")
            put("application", JSONObject().apply {
                put("name", "xiaozhi")
                put("version", "2.5.4")
                put("compile_time", now)
                put("idf_version", "v6.1-beta1")
                put("elf_sha256", "0".repeat(64))
            })
            put("board", JSONObject().apply {
                put("type", "xiaoju-phone")
                put("name", "xiaoju-phone")
                put("manufacturer", "xiaoju")
                put("ssid", "XiaoJuPhone")
                put("rssi", -55)
                put("channel", 6)
                put("ip", "192.168.1.100")
                put("mac", prefs.deviceId)
            })
            put("protocol", JSONObject().apply {
                put("features", JSONObject().apply { put("mcp", true) })
            })
        }
    }

    companion object {
        const val OTA_URL = "https://api.tenclass.net/xiaozhi/ota/"
        const val ACTIVATE_URL = "https://api.tenclass.net/xiaozhi/ota/activate"
    }
}
