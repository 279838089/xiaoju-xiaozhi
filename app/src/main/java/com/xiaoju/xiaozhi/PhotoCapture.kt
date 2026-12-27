package com.xiaoju.xiaozhi

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 前置摄像头拍一张 JPEG（用于 MCP 工具 self.camera.take_photo → 服务端视觉理解）
 * 与 CameraWatcher 互斥：只应在对话中（待机相机已关）调用。
 */
object PhotoCapture {
    private const val TAG = "XiaoJu"

    /** 异步拍照；回调在拍照线程上，可能为 null（失败/超时） */
    fun captureJpeg(context: Context, cb: (ByteArray?) -> Unit) {
        val done = AtomicBoolean(false)
        val thread = HandlerThread("xj-photo").also { it.start() }
        val handler = Handler(thread.looper)

        fun finish(data: ByteArray?) {
            if (done.compareAndSet(false, true)) {
                cb(data)
                thread.quitSafely()
            }
        }

        handler.postDelayed({ finish(null) }, 9000)

        handler.post {
            try {
                val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                var fid: String? = null
                for (cid in cm.cameraIdList) {
                    val ch = cm.getCameraCharacteristics(cid)
                    if (ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT) {
                        fid = cid
                        break
                    }
                }
                if (fid == null) { finish(null); return@post }
                val ch = cm.getCameraCharacteristics(fid)
                val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val sizes = map?.getOutputSizes(ImageFormat.JPEG) ?: emptyArray<Size>()
                var best: Size? = null
                for (s in sizes) {
                    if (s.width <= 1280 && s.height <= 1280) {
                        if (best == null || s.width * s.height > best.width * best.height) best = s
                    }
                }
                if (best == null && sizes.isNotEmpty()) best = sizes[0]
                if (best == null) { finish(null); return@post }
                val w = best.width
                val h = best.height
                Log.d(TAG, "photo: open $fid ${w}x$h")

                @SuppressLint("MissingPermission")
                cm.openCamera(fid, object : CameraDevice.StateCallback() {
                    override fun onOpened(c: CameraDevice) {
                        if (done.get()) { runCatching { c.close() }; return }
                        try {
                            val ir = ImageReader.newInstance(w, h, ImageFormat.JPEG, 1)
                            ir.setOnImageAvailableListener({ r ->
                                val img = r.acquireLatestImage()
                                var bytes: ByteArray? = null
                                if (img != null) {
                                    try {
                                        val buf = img.planes[0].buffer
                                        bytes = ByteArray(buf.remaining())
                                        buf.get(bytes)
                                    } catch (_: Throwable) {
                                    } finally {
                                        runCatching { img.close() }
                                    }
                                }
                                runCatching { r.close() }
                                runCatching { c.close() }
                                Log.d(TAG, "photo: got ${bytes?.size ?: 0} bytes")
                                finish(bytes)
                            }, handler)
                            @Suppress("DEPRECATION")
                            c.createCaptureSession(listOf(ir.surface), object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(s: CameraCaptureSession) {
                                    if (done.get()) return
                                    try {
                                        val req = c.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                                        req.addTarget(ir.surface)
                                        s.capture(req.build(), null, handler)
                                    } catch (t: Throwable) {
                                        Log.d(TAG, "photo capture err: ${t.message}")
                                        runCatching { c.close() }
                                        finish(null)
                                    }
                                }
                                override fun onConfigureFailed(s: CameraCaptureSession) {
                                    Log.d(TAG, "photo session failed")
                                    runCatching { c.close() }
                                    finish(null)
                                }
                            }, handler)
                        } catch (t: Throwable) {
                            Log.d(TAG, "photo session err: ${t.message}")
                            runCatching { c.close() }
                            finish(null)
                        }
                    }
                    override fun onDisconnected(c: CameraDevice) {
                        c.close(); finish(null)
                    }
                    override fun onError(c: CameraDevice, error: Int) {
                        Log.d(TAG, "photo camera err=$error")
                        c.close(); finish(null)
                    }
                }, handler)
            } catch (t: Throwable) {
                Log.d(TAG, "photo err: ${t.message}")
                finish(null)
            }
        }
    }
}
