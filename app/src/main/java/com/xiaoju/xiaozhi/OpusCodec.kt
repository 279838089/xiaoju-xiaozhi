package com.xiaoju.xiaozhi

import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusDecoder
import io.github.jaredmdobson.concentus.OpusEncoder

/** Opus 编解码参数与工厂（上行 16kHz / 60ms 帧，下行采样率跟随服务端 hello） */
object OpusCodec {
    const val UPLINK_RATE = 16000
    const val FRAME_MS = 60
    const val FRAME_SAMPLES = UPLINK_RATE * FRAME_MS / 1000   // 960
    const val MAX_OPUS_FRAME = 1500
    /** 解码输出缓冲：最大 120ms @48k */
    const val MAX_DECODE_SAMPLES = 5760

    fun newEncoder(): OpusEncoder {
        val enc = OpusEncoder(UPLINK_RATE, 1, OpusApplication.OPUS_APPLICATION_VOIP)
        enc.bitrate = 24000
        enc.complexity = 3
        enc.useVBR = true
        enc.useInbandFEC = false
        return enc
    }

    fun newDecoder(sampleRate: Int): OpusDecoder = OpusDecoder(sampleRate, 1)
}
