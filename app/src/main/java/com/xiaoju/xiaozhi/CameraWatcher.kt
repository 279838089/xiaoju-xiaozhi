package com.xiaoju.xiaozhi

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import kotlin.math.abs

/**
 * 前置摄像头「有人吗 / 在哪」检测（本地处理，无预览、不上传）
 * 算法沿用 XiaoJu Desk 的肤色 YCbCr 阈值 + 帧间运动重心，输入为 YUV_420_888 平面。
 */
class CameraWatcher(private val context: Context, private val listener: Listener) {

    fun interface Listener {
        /** present=有人；x,y∈[0,1]，1=屏幕右/下（已镜像、已按横屏方向转换） */
        fun onPresence(present: Boolean, x: Float, y: Float)
    }

    @Volatile var enabled: Boolean = true
    @Volatile var running: Boolean = false
        private set

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var mgr: CameraManager? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null

    private var prevYs: ByteArray? = null
    private var lastAnalyzeAt = 0L
    private var present = false
    private var lastReportAt = 0L

    private val frameIntervalMs = 100L      // ~10fps 分析
    private val step = 4                    // 采样步长（像素）

    fun start() {
        if (running || !enabled) return
        running = true
        val t = HandlerThread("xj-cam").also { it.start() }
        thread = t
        val h = Handler(t.looper)
        handler = h
        h.post { openCamera() }
    }

    fun stop() {
        if (!running) return
        running = false
        val h = handler
        val t = thread
        handler = null
        thread = null
        h?.post {
            closeCamera()
            t?.quitSafely()
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (!running) return
        try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            mgr = cm
            var fid: String? = null
            for (cid in cm.cameraIdList) {
                val ch = cm.getCameraCharacteristics(cid)
                if (ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT) {
                    fid = cid
                    break
                }
            }
            if (fid == null) {
                Log.d("XiaoJu", "cam: no front camera")
                running = false
                return
            }
            cm.openCamera(fid, deviceCb, handler)
        } catch (t: Throwable) {
            Log.d("XiaoJu", "cam open err: ${t.message ?: t.javaClass.simpleName}")
            running = false
        }
    }

    private val deviceCb = object : CameraDevice.StateCallback() {
        override fun onOpened(c: CameraDevice) {
            if (!running) { c.close(); return }
            camera = c
            startSession(c)
        }
        override fun onDisconnected(c: CameraDevice) {
            c.close()
            if (camera === c) camera = null
        }
        override fun onError(c: CameraDevice, error: Int) {
            Log.d("XiaoJu", "cam device err=$error")
            c.close()
            if (camera === c) camera = null
        }
    }

    private fun startSession(c: CameraDevice) {
        try {
            val ch = mgr!!.getCameraCharacteristics(c.id)
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888) ?: emptyArray<Size>()
            var best: Size? = null
            for (s in sizes) {
                if (s.width <= 640 && s.height <= 480) {
                    if (best == null || s.width * s.height > best.width * best.height) best = s
                }
            }
            if (best == null && sizes.isNotEmpty()) best = sizes[0]
            if (best == null) { Log.d("XiaoJu", "cam: no sizes"); return }
            val r = ImageReader.newInstance(best.width, best.height, ImageFormat.YUV_420_888, 2)
            reader = r
            r.setOnImageAvailableListener({ rd ->
                val img = rd.acquireLatestImage() ?: return@setOnImageAvailableListener
                try { onFrame(img) } catch (_: Throwable) {} finally { img.close() }
            }, handler)
            @Suppress("DEPRECATION")
            c.createCaptureSession(listOf(r.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (!running) return
                    session = s
                    try {
                        val req = c.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                        req.addTarget(r.surface)
                        req.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        s.setRepeatingRequest(req.build(), null, handler)
                    } catch (t: Throwable) {
                        Log.d("XiaoJu", "cam req err: ${t.message}")
                    }
                }
                override fun onConfigureFailed(s: CameraCaptureSession) { Log.d("XiaoJu", "cam session failed") }
            }, handler)
        } catch (t: Throwable) {
            Log.d("XiaoJu", "cam session err: ${t.message}")
        }
    }

    private fun closeCamera() {
        runCatching { session?.close() }; session = null
        runCatching { reader?.close() }; reader = null
        runCatching { camera?.close() }; camera = null
        prevYs = null
    }

    private fun onFrame(img: Image) {
        if (!enabled) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastAnalyzeAt < frameIntervalMs) return
        lastAnalyzeAt = now

        val w = img.width
        val h = img.height
        val py = img.planes[0]
        val pu = img.planes[1]
        val pv = img.planes[2]
        val yb = py.buffer
        val ub = pu.buffer
        val vb = pv.buffer
        val yRow = py.rowStride; val yPix = py.pixelStride
        val uRow = pu.rowStride; val uPix = pu.pixelStride
        val vRow = pv.rowStride; val vPix = pv.pixelStride

        val cols = (w - 1) / step
        val rows = (h - 1) / step
        if (cols <= 0 || rows <= 0) return
        val cur = ByteArray(cols * rows)
        val prev = prevYs
        var sCnt = 0; var sx = 0; var sy = 0
        var mCnt = 0; var mx = 0; var my = 0
        var idx = 0
        var ry = 0
        while (ry < rows) {
            val y = 1 + ry * step
            var rx = 0
            while (rx < cols) {
                val x = 1 + rx * step
                val Y = yb.get(y * yRow + x * yPix).toInt() and 0xFF
                cur[idx] = Y.toByte()
                if (prev != null) {
                    val d = abs(Y - (prev[idx].toInt() and 0xFF))
                    if (d > 26) { mCnt++; mx += x; my += y }
                }
                if (Y in 45..235) {
                    val ci = (y shr 1)
                    val cj = (x shr 1)
                    val Cb = ub.get(ci * uRow + cj * uPix).toInt() and 0xFF
                    val Cr = vb.get(ci * vRow + cj * vPix).toInt() and 0xFF
                    if (Cb in 80..128 && Cr in 133..176 && Cr - Cb > 18) { sCnt++; sx += x; sy += y }
                }
                idx++; rx++
            }
            ry++
        }
        prevYs = cur
        val total = (cols * rows).coerceAtLeast(1)
        val skinFrac = sCnt.toFloat() / total
        val moveFrac = if (prev == null) 0f else mCnt.toFloat() / total
        val nowPresent = skinFrac > 0.020f || moveFrac > 0.060f

        var ux = 0.5f
        var uy = 0.5f
        if (nowPresent) {
            if (sCnt >= 8) {
                ux = sx.toFloat() / sCnt / w
                uy = sy.toFloat() / sCnt / h
            } else if (mCnt > 0) {
                ux = mx.toFloat() / mCnt / w
                uy = my.toFloat() / mCnt / h
            }
        }

        // 状态变化立即上报；持续有人时每 120ms 报一次位置
        val changed = nowPresent != present
        present = nowPresent
        if (!changed && now - lastReportAt < 120) return
        lastReportAt = now
        val mapped = mapToScreen(ux, uy, h > w)
        listener.onPresence(nowPresent, mapped.first, mapped.second)
    }

    /**
     * 把传感器帧坐标 (ux,uy) 映射为横屏界面坐标（1 = 屏幕右/下）。
     * 前置摄像头左右镜像；帧为竖幅（高>宽，常见于手机前摄）时，横屏下屏幕 X 来自帧的 y 轴。
     */
    private fun mapToScreen(ux: Float, uy: Float, frameIsPortrait: Boolean): Pair<Float, Float> {
        return if (frameIsPortrait) {
            // 帧为竖幅：屏幕横向 = 帧纵向（并镜像），屏幕纵向 = 帧横向
            Pair(1f - uy, ux)
        } else {
            // 帧为横幅：屏幕横向 = 帧横向（镜像），屏幕纵向 = 帧纵向
            Pair(1f - ux, uy)
        }
    }
}
