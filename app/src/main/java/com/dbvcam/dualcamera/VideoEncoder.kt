package com.dbvcam.dualcamera

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import java.nio.ByteBuffer

/**
 * H.264 硬编码器：输入是 Surface（由 Camera2 直接渲染进来），输出是 Annex-B 码流。
 */
class VideoEncoder(
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val bitRate: Int,
    private val onFrame: (data: ByteArray, ptsUs: Long, keyFrame: Boolean) -> Unit,
    private val onCodecConfig: (ByteArray) -> Unit,
    private val onError: (String) -> Unit
) {

    private var codec: MediaCodec? = null
    private var thread: Thread? = null

    @Volatile
    private var running = false

    /** 供 Camera2 作为 capture target 使用。必须在 [start] 之后取。 */
    var inputSurface: Surface? = null
        private set

    fun start(): Boolean {
        return try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                // 下面这些是可选的调优项，部分设备的编码器不认，失败就跳过
                try {
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                } catch (_: Exception) {}
                try {
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                    setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42)
                } catch (_: Exception) {}
                // 放弃 B 帧，进一步压低端到端延迟
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    try { setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0) } catch (_: Exception) {}
                }
            }

            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = codec.createInputSurface()
            inputSurface = surface
            codec.start()
            this.codec = codec
            running = true
            thread = Thread({ drainLoop(codec) }, "video-encoder").apply {
                isDaemon = true
                start()
            }
            true
        } catch (e: Exception) {
            Logs.e("编码器初始化失败: ${e.message}")
            onError("编码器初始化失败: ${e.message}")
            release()
            false
        }
    }

    fun requestKeyFrame() {
        codec?.let {
            try {
                val p = android.os.Bundle()
                p.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                it.setParameters(p)
            } catch (_: Exception) {}
        }
    }

    fun stop() {
        running = false
        thread?.join(1000)
        thread = null
        release()
    }

    private fun release() {
        try {
            codec?.stop()
        } catch (_: Exception) {}
        try {
            codec?.release()
        } catch (_: Exception) {}
        codec = null
        inputSurface = null
    }

    private fun drainLoop(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var configSent = false

        while (running) {
            val index = try {
                codec.dequeueOutputBuffer(info, 10_000)
            } catch (e: Exception) {
                if (running) onError("编码器输出异常: ${e.message}")
                break
            }

            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val fmt = codec.outputFormat
                    // csd-0 和 csd-1 都要保留：不同机型把 SPS 和 PPS 分别放在这两个键里，
                    // 只取其中一个会丢掉 SPS，解码端就直接不认这个流了。
                    val merged = ByteArrayBuilder(128)
                    for (key in listOf("csd-0", "csd-1")) {
                        val csd = fmt.getByteBuffer(key) ?: continue
                        val bytes = ByteArray(csd.remaining())
                        csd.get(bytes)
                        if (bytes.isNotEmpty()) merged.write(bytes, 0, bytes.size)
                    }
                    val config = merged.toByteArray()
                    if (config.isNotEmpty()) {
                        configSent = true
                        onCodecConfig(config)
                    }
                }

                index >= 0 -> {
                    val buffer = codec.getOutputBuffer(index)
                    if (buffer == null) {
                        codec.releaseOutputBuffer(index, false)
                    } else {
                        if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            val data = ByteArray(info.size)
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            buffer.get(data)
                            val key = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                            // 首帧如果不是关键帧，等一个关键帧再开始，避免客户端解不出来
                            if (configSent || key) {
                                onFrame(data, info.presentationTimeUs, key)
                            }
                        }
                        codec.releaseOutputBuffer(index, false)
                    }
                }
            }
        }
    }
}
