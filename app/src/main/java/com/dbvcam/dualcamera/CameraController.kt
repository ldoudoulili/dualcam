package com.dbvcam.dualcamera

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.StreamConfigurationMap
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import kotlin.math.abs

/**
 * 一台相机的基本信息。
 */
data class CameraInfo(val id: String, val facing: Int, val label: String)

/**
 * Camera2 采集：把画面直接渲染进编码器的输入 Surface。
 */
class CameraController(
    private val context: Context,
    private val targetSurface: Surface,
    private val size: Size,
    private val fps: Int,
    private val cameraId: String,
    private val onError: (String) -> Unit
) {

    companion object {
        /**
         * 按“前置 / 后置”挑一台相机。
         *
         * 不只看 LENS_FACING：部分机型的朝向标记是反的（标着后置其实是前置），
         * 所以再叠加两条硬件特征做交叉判断——真正的后置一般有闪光灯，
         * 且传感器方向通常是 90；前置无闪光灯，方向通常是 270。
         * 三者投票，多数票胜出，尽量不依赖单一标记。
         */
        fun pickCameraId(context: Context, wantFront: Boolean): String {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val ids = manager.cameraIdList
            if (ids.isEmpty()) return "0"

            fun votes(id: String): Int {
                val chars = try {
                    manager.getCameraCharacteristics(id)
                } catch (e: Exception) {
                    return 0
                }
                var score = 0
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                if (facing != null) {
                    val isFrontByMark = facing == CameraCharacteristics.LENS_FACING_FRONT
                    score += if (isFrontByMark == wantFront) 1 else -1
                }
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                score += if (hasFlash != wantFront) 1 else -1

                val orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
                if (orientation == 90 || orientation == 270) {
                    val isFrontByOrientation = orientation == 270
                    score += if (isFrontByOrientation == wantFront) 1 else -1
                }
                return score
            }

            // 只在“数字 ID 是主摄”的机型上优先 0/1，避免直接吃进外接或深度相机
            val best = ids.maxByOrNull { votes(it) }
            if (best != null && votes(best) > 0) return best

            val fallback = findCamera(
                context,
                if (wantFront) CameraCharacteristics.LENS_FACING_FRONT
                else CameraCharacteristics.LENS_FACING_BACK
            )
            return fallback?.first ?: ids.first()
        }

        /**
         * 列出设备上所有相机。直接按 ID 选，不依赖厂商上报的朝向标记——
         * 有些机型的 LENS_FACING 是反的，只看标记会选错镜头。
         */
        fun listCameras(context: Context): List<CameraInfo> {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            return manager.cameraIdList.mapNotNull { id ->
                try {
                    val chars = manager.getCameraCharacteristics(id)
                    val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: return@mapNotNull null
                    val facingLabel = when (facing) {
                        CameraCharacteristics.LENS_FACING_FRONT -> "前置"
                        CameraCharacteristics.LENS_FACING_BACK -> "后置"
                        CameraCharacteristics.LENS_FACING_EXTERNAL -> "外接"
                        else -> "未知"
                    }
                    CameraInfo(id, facing, "ID $id（系统标记$facingLabel）")
                } catch (e: Exception) {
                    null
                }
            }
        }

        /** 找一台指定朝向的相机，返回 (cameraId, 传感器方向)。 */
        fun findCamera(context: Context, facing: Int): Pair<String, Int>? {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            for (id in manager.cameraIdList) {
                val chars = manager.getCameraCharacteristics(id)
                val f = chars.get(CameraCharacteristics.LENS_FACING) ?: continue
                if (f == facing) {
                    val orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
                    return id to orientation
                }
            }
            return null
        }

        /**
         * 在相机支持的输出尺寸里挑一个最接近请求的。比例优先，其次像素数。
         */
        fun chooseSize(context: Context, cameraId: String, reqW: Int, reqH: Int): Size {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val chars = try {
                manager.getCameraCharacteristics(cameraId)
            } catch (e: Exception) {
                return Size(reqW, reqH)
            }
            val map: StreamConfigurationMap? =
                chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(ImageFormat.PRIVATE)
                ?: map?.getOutputSizes(SurfaceTexture::class.java)
            if (sizes.isNullOrEmpty()) return Size(reqW, reqH)

            val reqAspect = reqW.toFloat() / reqH
            val sameAspect = sizes.filter { abs(it.width.toFloat() / it.height - reqAspect) < 0.03f }
            if (sameAspect.isNotEmpty()) {
                // 同比例里选像素数不超过请求的最大一档，保证不放大
                val targetPixels = reqW.toLong() * reqH
                val notLarger = sameAspect.filter { it.width.toLong() * it.height <= targetPixels }
                if (notLarger.isNotEmpty()) {
                    return notLarger.maxByOrNull { it.width.toLong() * it.height }!!
                }
                return sameAspect.minByOrNull { abs(it.width.toLong() * it.height - targetPixels) }!!
            }
            // 没有同比例：选像素数最接近的
            val targetPixels = reqW.toLong() * reqH
            return sizes.minByOrNull { abs(it.width.toLong() * it.height - targetPixels) } ?: Size(reqW, reqH)
        }
    }

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    @Volatile
    private var running = false

    fun open(): Boolean {
        return try {
            val deviceId = cameraId.ifEmpty {
                findCamera(context, CameraCharacteristics.LENS_FACING_BACK)?.first ?: ""
            }
            if (deviceId.isEmpty()) {
                onError("没有找到可用的摄像头")
                return false
            }
            val ht = HandlerThread("camera").apply { start() }
            thread = ht
            handler = Handler(ht.looper)
            running = true
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            manager.openCamera(deviceId, object : CameraDevice.StateCallback() {
                override fun onOpened(dev: CameraDevice) {
                    device = dev
                    createSession(dev)
                }

                override fun onDisconnected(dev: CameraDevice) {
                    onError("相机被占用或断开")
                    dev.close()
                    device = null
                }

                override fun onError(dev: CameraDevice, error: Int) {
                    onError("相机打开失败，错误码 $error")
                    dev.close()
                    device = null
                }
            }, handler)
            true
        } catch (e: SecurityException) {
            onError("没有相机权限")
            false
        } catch (e: Exception) {
            onError("相机启动异常: ${e.message}")
            false
        }
    }

    private fun createSession(dev: CameraDevice) {
        try {
            @Suppress("DEPRECATION")
            dev.createCaptureSession(listOf(targetSurface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(sess: CameraCaptureSession) {
                    if (!running) {
                        sess.close()
                        return
                    }
                    session = sess
                    startRepeating(dev, sess)
                }

                override fun onConfigureFailed(sess: CameraCaptureSession) {
                    onError("相机会话配置失败（分辨率可能不被支持）")
                }
            }, handler)
        } catch (e: Exception) {
            onError("创建会话异常: ${e.message}")
        }
    }

    private fun startRepeating(dev: CameraDevice, sess: CameraCaptureSession) {
        try {
            val builder = dev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            builder.addTarget(targetSurface)
            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            // 直播需要持续对焦，而不是锁死
            try {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            } catch (_: Exception) {}
            try {
                builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
            } catch (_: Exception) {}
            try {
                builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                    android.util.Range(fps, fps))
            } catch (_: Exception) {}
            @Suppress("DEPRECATION")
            sess.setRepeatingRequest(builder.build(), null, handler)
        } catch (e: Exception) {
            onError("启动预览请求失败: ${e.message}")
        }
    }

    fun close() {
        running = false
        try { session?.stopRepeating() } catch (_: Exception) {}
        try { session?.close() } catch (_: Exception) {}
        session = null
        try { device?.close() } catch (_: Exception) {}
        device = null
        handler?.removeCallbacksAndMessages(null)
        thread?.quitSafely()
        thread = null
        handler = null
    }
}
