package com.dbvcam.dualcamera

/**
 * 极简 MPEG-TS 封装器：只封装单路 H.264 视频。
 *
 * 目标是让 OBS / ffmpeg / 抖音直播伴侣的"摄像头"链路能直接读懂 HTTP 上的
 * `video/mp2t` 流，因此这里只生成必需的 PAT / PMT / PES 结构。
 *
 * 输出为 Annex-B 形式的 H.264 访问单元，每个访问单元打包成一个 PES。
 */
class MpegTsMuxer {

    companion object {
        private const val TS_PACKET_SIZE = 188
        private const val MAX_PAYLOAD = TS_PACKET_SIZE - 4  // 184
        private const val PID_PAT = 0x0000
        private const val PID_PMT = 0x1000
        private const val PID_VIDEO = 0x0100
        private const val STREAM_TYPE_H264 = 0x1B

        /** PAT/PMT 的重发间隔（毫秒），客户端可能中途接入，需要周期性重发。 */
        private const val SECTION_INTERVAL_MS = 100L
    }

    private var ccPat = 0
    private var ccPmt = 0
    private var ccVideo = 0
    private var lastSectionMs = Long.MIN_VALUE
    private var pendingHeader = true
    private var basePtsUs = Long.MIN_VALUE

    /**
     * 生成流的起始头（PAT + PMT）。每个新客户端都必须先收到这段。
     */
    fun header(): ByteArray {
        val out = ByteArrayBuilder(TS_PACKET_SIZE * 8)
        ccPat = writeSection(out, buildPat(), PID_PAT, ccPat)
        ccPmt = writeSection(out, buildPmt(), PID_PMT, ccPmt)
        lastSectionMs = System.currentTimeMillis()
        pendingHeader = false
        return out.toByteArray()
    }

    /**
     * 封装一个 H.264 访问单元。
     *
     * @param annexB 含 Annex-B 起始码的 SPS/PPS/IDR/P 数据
     * @param ptsUs  显示时间戳，单位微秒（来自 MediaCodec）
     * @param forceSections 是否强制先插入 PAT/PMT
     */
    fun mux(annexB: ByteArray, ptsUs: Long, forceSections: Boolean = false, isConfig: Boolean = false): ByteArray {
        val out = ByteArrayBuilder(annexB.size + 64)
        val now = System.currentTimeMillis()

        if (forceSections || pendingHeader || now - lastSectionMs >= SECTION_INTERVAL_MS) {
            ccPat = writeSection(out, buildPat(), PID_PAT, ccPat)
            ccPmt = writeSection(out, buildPmt(), PID_PMT, ccPmt)
            lastSectionMs = now
            pendingHeader = false
        }

        // MediaCodec 给的是开机后的绝对时间戳（可能几十亿微秒），
        // 这里按每个客户端首帧归一到 0，避免解码端 start_time 过大导致缓冲/时间轴异常。
        val relativeUs = if (isConfig) {
            0L
        } else {
            if (basePtsUs == Long.MIN_VALUE) basePtsUs = ptsUs
            (ptsUs - basePtsUs).coerceAtLeast(0L)
        }
        // 90kHz 时钟
        val pts90 = (relativeUs * 90L / 1000L) and 0x1FFFFFFFFL
        ccVideo = writePes(out, annexB, pts90, PID_VIDEO, ccVideo, streamId = 0xE0)
        return out.toByteArray()
    }

    // ---------------------------------------------------------------- sections

    private fun buildPat(): ByteArray {
        // 长度：3 字节头 + 5 字节固定 + 4 字节 program + 4 字节 CRC
        val s = ByteArray(16)
        s[0] = 0x00                                   // table_id = PAT
        s[1] = 0xB0.toByte()                          // section_syntax_indicator + reserved
        s[2] = 0x0D                                   // section_length = 13
        s[3] = 0x00; s[4] = 0x01                      // transport_stream_id
        s[5] = 0xC1.toByte()                          // reserved + version 1 + current
        s[6] = 0x00; s[7] = 0x00                      // section_number / last
        s[8] = 0x00; s[9] = 0x01                      // program_number = 1
        s[10] = (0xE0 or ((PID_PMT shr 8) and 0x1F)).toByte()  // reserved 111 + PID 高 5 位
        s[11] = (PID_PMT and 0xFF).toByte()
        putCrc32(s, 12, 0, 12)
        return s
    }

    private fun buildPmt(): ByteArray {
        // 3 头 + 9 固定 + 5 视频 ES + 4 CRC
        val s = ByteArray(21)
        s[0] = 0x02                                   // table_id = PMT
        s[1] = 0xB0.toByte()
        s[2] = 0x12                                   // section_length = 18
        s[3] = 0x00; s[4] = 0x01                      // program_number = 1
        s[5] = 0xC1.toByte()
        s[6] = 0x00; s[7] = 0x00
        s[8] = ((PID_VIDEO shr 8) and 0x1F or 0xE0).toByte()  // PCR_PID
        s[9] = (PID_VIDEO and 0xFF).toByte()
        s[10] = 0xF0.toByte(); s[11] = 0x00           // program_info_length = 0
        s[12] = STREAM_TYPE_H264.toByte()
        s[13] = ((PID_VIDEO shr 8) and 0x1F or 0xE0).toByte()
        s[14] = (PID_VIDEO and 0xFF).toByte()
        s[15] = 0xF0.toByte(); s[16] = 0x00           // ES_info_length = 0
        putCrc32(s, 17, 0, 17)
        return s
    }

    // ---------------------------------------------------------------- packing

    private fun writeSection(out: ByteArrayBuilder, section: ByteArray, pid: Int, ccIn: Int): Int {
        var cc = ccIn
        var offset = 0
        while (offset < section.size) {
            val pusi = offset == 0
            val len = minOf(MAX_PAYLOAD, section.size - offset)
            out.write(0x47)
            out.write((if (pusi) 0x40 else 0x00) or ((pid shr 8) and 0x1F))
            out.write(pid and 0xFF)
            out.write(0x10 or (cc and 0x0F))          // payload only
            cc = (cc + 1) and 0x0F
            out.write(section, offset, len)
            for (i in len until MAX_PAYLOAD) out.write(0xFF)
            offset += len
        }
        return cc
    }

    private fun writePes(out: ByteArrayBuilder, payload: ByteArray, pts90: Long,
                         pid: Int, ccIn: Int, streamId: Int): Int {
        // PES 头 14 字节：6 固定 + 3 标志 + 5 PTS
        val pes = ByteArray(14 + payload.size)
        pes[0] = 0x00; pes[1] = 0x00; pes[2] = 0x01
        pes[3] = streamId.toByte()
        pes[4] = 0x00; pes[5] = 0x00                  // packet_length = 0（不定长）
        pes[6] = 0x80.toByte()                        // '10' + 无加扰 + 未对齐
        pes[7] = 0x80.toByte()                        // 仅 PTS
        pes[8] = 0x05                                 // PES 扩展头长度
        writePts(pes, 9, pts90, 0x2)
        System.arraycopy(payload, 0, pes, 14, payload.size)

        var cc = ccIn
        var offset = 0
        val total = pes.size
        while (offset < total) {
            val remaining = total - offset
            val pusi = offset == 0
            out.write(0x47)
            out.write((if (pusi) 0x40 else 0x00) or ((pid shr 8) and 0x1F))
            out.write(pid and 0xFF)

            if (remaining >= MAX_PAYLOAD) {
                out.write(0x10 or (cc and 0x0F))
                out.write(pes, offset, MAX_PAYLOAD)
                offset += MAX_PAYLOAD
            } else {
                // 最后一包：用 adaptation field 补齐
                val payloadLen = remaining
                val afLen = MAX_PAYLOAD - payloadLen - 1
                out.write(0x30 or (cc and 0x0F))
                out.write(afLen)
                if (afLen > 0) {
                    out.write(0x00)                       // flags
                    for (i in 1 until afLen) out.write(0xFF)
                }
                out.write(pes, offset, payloadLen)
                offset += payloadLen
            }
            cc = (cc + 1) and 0x0F
        }
        return cc
    }

    private fun writePts(buf: ByteArray, off: Int, pts: Long, prefix: Int) {
        buf[off]     = ((prefix shl 4) or (((pts shr 30) and 0x07).toInt() shl 1) or 0x01).toByte()
        buf[off + 1] = ((pts shr 22) and 0xFF).toByte()
        buf[off + 2] = ((((pts shr 15) and 0x7F) shl 1) or 0x01).toByte()
        buf[off + 3] = ((pts shr 7) and 0xFF).toByte()
        buf[off + 4] = (((pts and 0x7F) shl 1) or 0x01).toByte()
    }

    private fun putCrc32(buf: ByteArray, at: Int, from: Int, to: Int) {
        val crc = crc32Mpeg(buf, from, to)
        buf[at]     = ((crc shr 24) and 0xFF).toByte()
        buf[at + 1] = ((crc shr 16) and 0xFF).toByte()
        buf[at + 2] = ((crc shr 8) and 0xFF).toByte()
        buf[at + 3] = (crc and 0xFF).toByte()
    }

    private fun crc32Mpeg(data: ByteArray, from: Int, to: Int): Long {
        var crc = 0xFFFFFFFFL
        for (i in from until to) {
            crc = crc xor ((data[i].toLong() and 0xFFL) shl 24)
            for (bit in 0 until 8) {
                crc = if ((crc and 0x80000000L) != 0L) {
                    ((crc shl 1) xor 0x04C11DB7L) and 0xFFFFFFFFL
                } else {
                    (crc shl 1) and 0xFFFFFFFFL
                }
            }
        }
        return crc and 0xFFFFFFFFL
    }
}

/**
 * 判断一段 Annex-B 码流里是否自带 SPS（NAL type 7）。
 *
 * 客户端中途接入、或者 OBS 断线重连时，编码器未必立刻给出带 SPS/PPS 的 IDR，
 * 所以要在关键帧前按需补发一次。
 */
fun annexBContainsSps(data: ByteArray): Boolean {
    var i = 0
    while (i + 4 < data.size) {
        if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
            val headerIndex = when {
                data[i + 2] == 1.toByte() -> i + 3
                data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte() -> i + 4
                else -> -1
            }
            if (headerIndex > 0 && headerIndex < data.size) {
                val nalType = data[headerIndex].toInt() and 0x1F
                if (nalType == 7) return true
                i = headerIndex
                continue
            }
        }
        i++
    }
    return false
}

/** 轻量可增长字节缓冲，避免大量小写入时反复扩容。 */
class ByteArrayBuilder(initial: Int = 256) {
    private var buf = ByteArray(initial)
    private var len = 0

    fun write(b: Int) {
        ensure(1)
        buf[len++] = b.toByte()
    }

    fun write(src: ByteArray, off: Int, count: Int) {
        ensure(count)
        System.arraycopy(src, off, buf, len, count)
        len += count
    }

    private fun ensure(extra: Int) {
        if (len + extra <= buf.size) return
        var cap = buf.size * 2
        while (cap < len + extra) cap *= 2
        buf = buf.copyOf(cap)
    }

    fun toByteArray(): ByteArray = buf.copyOf(len)
}
