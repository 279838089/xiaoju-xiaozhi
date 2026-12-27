package com.xiaoju.xiaozhi

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 定位 + 天气：
 *  - LocationManager 取当前位置（先 lastKnown，过期则单次请求更新，15s 超时）
 *  - Open-Meteo（无需 key）取当地实时天气
 *  - Geocoder / OSM Nominatim 反查城市名（失败则留空）
 */
class LocationWeather(private val context: Context) {

    data class Info(
        val lat: Double,
        val lon: Double,
        val city: String,
        val tempC: Int,
        val code: Int,
        val label: String,
        val kind: String,      // clear | cloudy | fog | rain | snow | storm
        val updatedAt: Long
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("city", city).put("temp", tempC).put("label", label)
            .put("kind", kind).put("lat", lat).put("lon", lon).put("ts", updatedAt)
    }

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    fun hasPermission(): Boolean {
        val fine = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    /** 后台定位 + 拉天气，主线程回调（失败/无权限回调 null） */
    fun refresh(cb: (Info?) -> Unit) {
        if (!hasPermission()) {
            main.post { cb(null) }
            return
        }
        io.execute {
            try {
                val loc = getLocation()
                if (loc == null) {
                    Log.d("XiaoJu", "loc: unavailable")
                    main.post { cb(null) }
                    return@execute
                }
                val weather = fetchWeather(loc.latitude, loc.longitude)
                val city = reverseGeocode(loc.latitude, loc.longitude)
                val code = weather?.first ?: -1
                val temp = weather?.second ?: 0
                val (label, kind) = describe(code)
                val info = Info(loc.latitude, loc.longitude, city, temp, code, label, kind, System.currentTimeMillis())
                Log.d("XiaoJu", "weather: ${city} ${temp}C ${label} code=$code lat=${"%.3f".format(loc.latitude)} lon=${"%.3f".format(loc.longitude)}")
                main.post { cb(info) }
            } catch (t: Throwable) {
                Log.d("XiaoJu", "weather err: ${t.message}")
                main.post { cb(null) }
            }
        }
    }

    // ---------------- 定位 ----------------

    @SuppressLint("MissingPermission")
    private fun getLocation(): Location? {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        var best: Location? = null
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
            try {
                if (!lm.isProviderEnabled(p)) continue
                val l = lm.getLastKnownLocation(p) ?: continue
                if (best == null || l.time > best.time) best = l
            } catch (_: Throwable) {}
        }
        // 10 分钟内的位置直接用
        if (best != null && System.currentTimeMillis() - best.time < 10 * 60_000L) return best

        // 否则请求一次更新（网络定位 + GPS 都挂上，谁先来用谁），最多等 15 秒
        val latch = CountDownLatch(1)
        val got = AtomicReference<Location?>(best)
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                val cur = got.get()
                if (cur == null || location.accuracy <= cur.accuracy || location.time > cur.time) got.set(location)
                latch.countDown()
            }
            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }
        var requested = false
        for (p in listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)) {
            try {
                if (lm.isProviderEnabled(p)) {
                    lm.requestLocationUpdates(p, 0L, 0f, listener, Looper.getMainLooper())
                    requested = true
                }
            } catch (_: Throwable) {}
        }
        if (requested) {
            try { latch.await(15, TimeUnit.SECONDS) } catch (_: Throwable) {}
            runCatching { lm.removeUpdates(listener) }
        }
        return got.get()
    }

    // ---------------- 天气 ----------------

    private fun fetchWeather(lat: Double, lon: Double): Pair<Int, Int>? {
        val url = String.format(
            Locale.US,
            "https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f&current=temperature_2m,weather_code&timezone=auto",
            lat, lon
        )
        try {
            http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                if (!r.isSuccessful) { Log.d("XiaoJu", "weather http ${r.code}"); return null }
                val text = r.body?.string() ?: return null
                val cur = JSONObject(text).optJSONObject("current") ?: return null
                val temp = Math.round(cur.optDouble("temperature_2m", 0.0)).toInt()
                val code = cur.optInt("weather_code", -1)
                return Pair(code, temp)
            }
        } catch (t: Throwable) {
            Log.d("XiaoJu", "weather fetch err: ${t.message}")
            return null
        }
    }

    private fun describe(code: Int): Pair<String, String> = when (code) {
        0 -> "晴" to "clear"
        1 -> "少云" to "clear"
        2 -> "多云" to "cloudy"
        3 -> "阴" to "cloudy"
        45, 48 -> "雾" to "fog"
        51, 53, 55, 56, 57 -> "毛毛雨" to "rain"
        61, 63, 65, 66, 67 -> "雨" to "rain"
        71, 73, 75, 77 -> "雪" to "snow"
        80, 81, 82 -> "阵雨" to "rain"
        85, 86 -> "阵雪" to "snow"
        95, 96, 99 -> "雷雨" to "storm"
        else -> "--" to "clear"
    }

    // ---------------- 城市名 ----------------

    @Suppress("DEPRECATION")
    private fun reverseGeocode(lat: Double, lon: Double): String {
        // 1) 系统 Geocoder（国内部分机型不可用，失败就走下一步）
        try {
            if (Geocoder.isPresent()) {
                val list = Geocoder(context, Locale.CHINA).getFromLocation(lat, lon, 1)
                if (!list.isNullOrEmpty()) {
                    val a = list[0]
                    val name = a.locality ?: a.subAdminArea ?: a.adminArea ?: a.featureName ?: ""
                    if (name.isNotEmpty()) return name
                }
            }
        } catch (_: Throwable) {}
        // 2) OSM Nominatim 兜底
        try {
            val url = String.format(
                Locale.US,
                "https://nominatim.openstreetmap.org/reverse?format=jsonv2&lat=%.5f&lon=%.5f&accept-language=zh-CN&zoom=10",
                lat, lon
            )
            val req = Request.Builder().url(url).header("User-Agent", "xiaoju-xiaozhi/1.0").build()
            http.newCall(req).execute().use { r ->
                if (r.isSuccessful) {
                    val j = JSONObject(r.body?.string() ?: "")
                    val addr = j.optJSONObject("address")
                    if (addr != null) {
                        for (k in listOf("city", "town", "county", "state")) {
                            val v = addr.optString(k)
                            if (v.isNotEmpty()) return v
                        }
                    }
                }
            }
        } catch (_: Throwable) {}
        return ""
    }
}
