package com.xiaoju.xiaozhi

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import io.github.jaredmdobson.concentus.OpusDecoder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

/**
 * 音频引擎：
 *  - 麦克风采集 16kHz 单声道 PCM16，60ms 一帧 → Opus 编码 → onFrame
 *  - 下行 Opus 帧 → 解码 → AudioTrack 流式播放 → onVolLevel
 */
class AudioEngine(
    private val onFrame: (ByteArray, Int) -> Unit,
    private val onMicLevel: (Float) -> Unit,
    private val onVolLevel: (Float) -> Unit,
    private val onPlaybackDone: () -> Unit,
    private val onError: (String) -> Unit
) {
    // ============================ 录音 ============================
    @Volatile private var recording = false
    private var micThread: Thread? = null

    @Synchronized
    fun startMic() {
        if (recording) return
        recording = true
        micThread = Thread({ micLoop() }, "xj-mic").also { it.start() }
    }

    @Synchronized
    fun stopMic() {
        if (!recording) return
        recording = false
        micThread?.let { t -> runCatching { t.join(400) } }
        micThread = null
        onMicLevel(0f)
    }

    /** 打开 16kHz 单声道录音器：优先 VOICE_RECOGNITION，初始化失败退回普通 MIC */
    @SuppressLint("MissingPermission")
    private fun openRecorder(): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(
            OpusCodec.UPLINK_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val bufBytes = maxOf(minBuf * 2, 4096)
        fun create(src: Int) = AudioRecord(
            src, OpusCodec.UPLINK_RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, bufBytes
        )
        val preferred = create(MediaRecorder.AudioSource.VOICE_RECOGNITION)
        if (preferred.state == AudioRecord.STATE_INITIALIZED) return preferred
        runCatching { preferred.release() }
        val fallback = create(MediaRecorder.AudioSource.MIC)
        if (fallback.state == AudioRecord.STATE_INITIALIZED) return fallback
        runCatching { fallback.release() }
        return null
    }

    @SuppressLint("MissingPermission")
    private fun micLoop() {
        var rec: AudioRecord? = null
        try {
            val r = openRecorder()
            if (r == null) {
                onError("麦克风初始化失败，请在系统设置中检查权限")
                return
            }
            rec = r
            val enc = OpusCodec.newEncoder()
            val pcm = ShortArray(OpusCodec.FRAME_SAMPLES)
            val out = ByteArray(OpusCodec.MAX_OPUS_FRAME)
            r.startRecording()
            while (recording) {
                var off = 0
                while (off < pcm.size && recording) {
                    val n = r.read(pcm, off, pcm.size - off)
                    if (n <= 0) break
                    off += n
                }
                if (!recording || off < pcm.size) break
                var sum = 0L
                for (v in pcm) sum += v.toLong() * v
                onMicLevel(sqrt(sum.toDouble() / pcm.size).toFloat() / 32768f)
                val len = enc.encode(pcm, 0, pcm.size, out, 0, out.size)
                if (len > 0) onFrame(out, len)
            }
        } catch (t: Throwable) {
            onError("录音异常: ${t.message ?: t.javaClass.simpleName}")
        } finally {
            runCatching { rec?.stop() }
            runCatching { rec?.release() }
        }
    }

    // ============================ 播放 ============================
    private val playQueue = LinkedBlockingQueue<ByteArray>(600)
    @Volatile private var playerRunning = false
    private var playerThread: Thread? = null
    private var track: AudioTrack? = null
    private var decoder: OpusDecoder? = null
    private var playRate = 24000
    private var ttsEndPending = false
    private var lastWriteAt = 0L
    private val decLock = Any()

    @Synchronized
    fun startTts(sampleRate: Int) {
        val rate = if (sampleRate in 8000..48000) sampleRate else 24000
        playQueue.clear()
        ttsEndPending = false
        lastWriteAt = 0
        if (track == null || playRate != rate) {
            releaseTrack()
            playRate = rate
            decoder = OpusCodec.newDecoder(rate)
            track = buildTrack(rate)
        }
        val t = track ?: return
        runCatching { t.play() }
        if (!playerRunning) {
            playerRunning = true
            playerThread = Thread({ playerLoop() }, "xj-player").also { it.start() }
        }
    }

    fun writeOpus(data: ByteArray) {
        if (!playQueue.offer(data)) {
            playQueue.poll()
            playQueue.offer(data)
        }
    }

    /** 收到服务端 tts stop：等队列和硬件缓冲都播完再回调 onPlaybackDone */
    fun markTtsStop() {
        synchronized(this) { ttsEndPending = true }
        maybeFinish()
    }

    /** 打断：清空所有待播数据 */
    @Synchronized
    fun interrupt() {
        playQueue.clear()
        ttsEndPending = false
        lastWriteAt = 0
        track?.let { runCatching { it.pause(); it.flush() } }
        synchronized(decLock) { runCatching { decoder?.resetState() } }
        onVolLevel(0f)
    }

    private fun maybeFinish() {
        var done = false
        synchronized(this) {
            if (!ttsEndPending || !playQueue.isEmpty()) return
            // 队列已空，再等硬件缓冲播完（最后写入后至少 420ms）
            if (android.os.SystemClock.elapsedRealtime() - lastWriteAt < 420) return
            ttsEndPending = false
            done = true
        }
        if (done) {
            onVolLevel(0f)
            onPlaybackDone()
        }
    }

    private fun playerLoop() {
        try {
            while (playerRunning) {
                val data = playQueue.poll(30, TimeUnit.MILLISECONDS)
                if (data == null) {
                    maybeFinish()
                    continue
                }
                val dec = decoder ?: continue
                val out = ShortArray(OpusCodec.MAX_DECODE_SAMPLES)
                val n = try {
                    synchronized(decLock) { dec.decode(data, 0, data.size, out, 0, out.size, false) }
                } catch (e: Exception) {
                    0
                }
                if (n > 0) {
                    var sum = 0L
                    for (i in 0 until n) sum += out[i].toLong() * out[i]
                    onVolLevel(sqrt(sum.toDouble() / n).toFloat() / 32768f)
                    lastWriteAt = android.os.SystemClock.elapsedRealtime()
                    track?.write(out, 0, n)
                }
                if (playQueue.isEmpty()) maybeFinish()
            }
        } catch (_: Throwable) {
        }
    }

    private fun buildTrack(rate: Int): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val bufBytes = maxOf(minBuf * 3, rate * 2 * 300 / 1000)   // 至少 300ms 缓冲
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val fmt = AudioFormat.Builder()
            .setSampleRate(rate)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        return AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(fmt)
            .setBufferSizeInBytes(bufBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    private fun releaseTrack() {
        track?.let { t -> runCatching { t.pause(); t.flush(); t.release() } }
        track = null
    }

    // ============================ 待机语音监测（本地 VAD：只算音量，不上传） ============================
    @Volatile private var monitorOn = false
    private var monitorThread: Thread? = null

    @Synchronized
    fun startMonitor(onLevel: (Float) -> Unit) {
        if (monitorOn || recording) return
        monitorOn = true
        monitorThread = Thread({ monitorLoop(onLevel) }, "xj-monitor").also { it.start() }
    }

    @Synchronized
    fun stopMonitor() {
        if (!monitorOn) return
        monitorOn = false
        monitorThread?.let { t -> runCatching { t.join(300) } }
        monitorThread = null
    }

    @SuppressLint("MissingPermission")
    private fun monitorLoop(onLevel: (Float) -> Unit) {
        var rec: AudioRecord? = null
        try {
            val r = openRecorder() ?: return
            rec = r
            val pcm = ShortArray(OpusCodec.FRAME_SAMPLES)
            r.startRecording()
            while (monitorOn) {
                val n = r.read(pcm, 0, pcm.size)
                if (n <= 0) break
                var sum = 0L
                for (i in 0 until n) sum += pcm[i].toLong() * pcm[i]
                onLevel(sqrt(sum.toDouble() / n).toFloat() / 32768f)
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { rec?.stop() }
            runCatching { rec?.release() }
        }
    }

    fun release() {
        stopMic()
        stopMonitor()
        playerRunning = false
        playQueue.clear()
        playerThread?.let { t -> runCatching { t.join(300) } }
        playerThread = null
        releaseTrack()
        decoder = null
    }
}
