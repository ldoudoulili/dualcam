package com.dbvcam.dualcamera

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Size
import android.view.Surface

/**
 * 双路推流服务：后置、前置各一条独立通道，可以单独开、单独关、单独设分辨率。
 *
 * 两路能否同时打开由机型决定。第二路失败只影响它自己，另一路继续跑。
 */
class StreamService : Service() {

    companion object {
        const val PORT_BACK = 8899
        const val PORT_FRONT = 8900
        const val ACTION_START = "com.dbvcam.dualcamera.START"
        const val ACTION_STOP = "com.dbvcam.dualcamera.STOP"
        const val ACTION_STOP_ALL = "com.dbvcam.dualcamera.STOP_ALL"
        const val EXTRA_LANE = "lane"
        const val LANE_BACK = "back"
        const val LANE_FRONT = "front"

        private const val CHANNEL_ID = "dualcam"
        private const val NOTIFICATION_ID = 1101

        @Volatile var backRunning = false
        @Volatile var frontRunning = false

        val isStreaming: Boolean get() = backRunning || frontRunning

        @Volatile var lastError: String? = null

        @Volatile var backUrl = ""
        @Volatile var frontUrl = ""
        @Volatile var backSize = "—"
        @Volatile var frontSize = "—"
        @Volatile var backState = "未启动"
        @Volatile var frontState = "未启动"
        @Volatile var backClients = 0
        @Volatile var frontClients = 0
    }

    private class Lane(val key: String, val port: Int, val label: String) {
        var server: HttpStreamServer? = null
        var encoder: VideoEncoder? = null
        var camera: CameraController? = null
        var width = 0
        var height = 0
        var ok = false
        var note = "未启动"
    }

    private var backLane: Lane? = null
    private var frontLane: Lane? = null

    private fun prefs() = getSharedPreferences("dualcamera", MODE_PRIVATE)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_ALL -> {
                stopLane(LANE_BACK)
                stopLane(LANE_FRONT)
                shutdownIfIdle()
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                val lane = intent.getStringExtra(EXTRA_LANE) ?: LANE_BACK
                stopLane(lane)
                shutdownIfIdle()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                startForeground(NOTIFICATION_ID, buildNotification())
                when (intent.getStringExtra(EXTRA_LANE)) {
                    LANE_FRONT -> startLaneByKey(LANE_FRONT)
                    else -> startLaneByKey(LANE_BACK)
                }
                notifyStatus()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopLane(LANE_BACK)
        stopLane(LANE_FRONT)
        super.onDestroy()
    }

    private fun startLaneByKey(key: String) {
        if (key == LANE_BACK) startBack() else startFront()
    }

    private fun cameras(): Pair<String, String>? {
        val backId = CameraController.pickCameraId(this, false)
        val frontId = CameraController.pickCameraId(this, true)
        if (backId == frontId) {
            lastError = "只检测到一台可用相机，前置与后置无法区分"
            return null
        }
        return backId to frontId
    }

    private fun startBack() {
        if (backRunning) return
        lastError = null
        val ids = cameras() ?: run {
            backState = "无可用相机"
            return
        }
        val w = prefs().getInt("backW", 1280)
        val h = prefs().getInt("backH", 720)
        backUrl = "http://${NetworkUtils.localIpAddress()}:$PORT_BACK/stream.ts"
        backSize = "—"
        backState = "启动中"

        val lane = Lane(LANE_BACK, PORT_BACK, "后置")
        backLane = lane
        backRunning = startLane(lane, ids.first, w, h, 30, bitRateFor(w, h))
        if (!backRunning) {
            lastError = "后置那路没能启动：" + lane.note
        }
    }

    private fun startFront() {
        if (frontRunning) return
        lastError = null
        val ids = cameras() ?: run {
            frontState = "无可用相机"
            return
        }
        val w = prefs().getInt("frontW", 1280)
        val h = prefs().getInt("frontH", 720)
        frontUrl = "http://${NetworkUtils.localIpAddress()}:$PORT_FRONT/stream.ts"
        frontSize = "—"
        frontState = "启动中"

        val lane = Lane(LANE_FRONT, PORT_FRONT, "前置")
        frontLane = lane
        frontRunning = startLane(lane, ids.second, w, h, 30, bitRateFor(w, h))
        if (!frontRunning) {
            lastError = "前置那路没能启动：" + lane.note
        }
    }

    private fun bitRateFor(w: Int, h: Int): Int = if (w * h >= 1920 * 1080) 8_000_000 else 4_500_000

    private fun startLane(lane: Lane, cameraId: String, reqW: Int, reqH: Int, fps: Int, bitRate: Int): Boolean {
        val srv = HttpStreamServer(lane.port)
        srv.onClientCountChanged = { count ->
            if (lane.key == LANE_BACK) backClients = count else frontClients = count
            notifyStatus()
        }
        if (!srv.start()) {
            lane.note = "端口 ${lane.port} 被占用"
            setState(lane, "端口被占用")
            return false
        }
        lane.server = srv

        val size: Size = CameraController.chooseSize(this, cameraId, reqW, reqH)
        lane.width = size.width
        lane.height = size.height
        if (lane.key == LANE_BACK) backSize = "${size.width}×${size.height}" else frontSize = "${size.width}×${size.height}"

        val enc = VideoEncoder(
            width = size.width,
            height = size.height,
            fps = fps,
            bitRate = bitRate,
            onFrame = { data, pts, key -> srv.publish(HttpStreamServer.Frame(data, pts, key)) },
            onCodecConfig = { csd -> srv.setCodecConfig(csd) },
            onError = { msg ->
                lane.note = msg
                setState(lane, "编码失败")
                lastError = msg
                notifyStatus()
            }
        )
        if (!enc.start()) {
            lane.note = "编码器启动失败，可能是该分辨率不被支持"
            setState(lane, "编码器失败")
            srv.stop()
            return false
        }
        lane.encoder = enc

        val surface: Surface = enc.inputSurface ?: run {
            lane.note = "编码器输入 Surface 创建失败"
            setState(lane, "编码器失败")
            srv.stop()
            return false
        }

        val cam = CameraController(
            context = this,
            targetSurface = surface,
            size = size,
            fps = fps,
            cameraId = cameraId,
            onError = { msg ->
                lane.note = friendlyError(msg)
                setState(lane, "相机异常")
                lastError = lane.note
                notifyStatus()
            }
        )
        if (!cam.open()) {
            lane.note = "相机打开失败"
            setState(lane, "相机失败")
            enc.stop()
            srv.stop()
            return false
        }
        lane.camera = cam
        lane.ok = true
        setState(lane, "运行中")
        return true
    }

    /** 把底层错误码翻成人话。 */
    private fun friendlyError(msg: String): String = when {
        msg.contains("错误码 2") -> "设备不支持前后摄像头同时打开（系统限制）"
        msg.contains("错误码 1") -> "相机被其他应用占用"
        msg.contains("错误码 4") -> "相机被系统回收，请重新开始"
        else -> msg
    }

    private fun setState(lane: Lane, text: String) {
        if (lane.key == LANE_BACK) backState = text else frontState = text
        notifyStatus()
    }

    private fun stopLane(key: String) {
        val lane = if (key == LANE_BACK) backLane else frontLane
        if (lane != null) {
            try { lane.camera?.close() } catch (_: Exception) {}
            try { lane.encoder?.stop() } catch (_: Exception) {}
            try { lane.server?.stop() } catch (_: Exception) {}
        }
        if (key == LANE_BACK) {
            backLane = null
            backRunning = false
            backClients = 0
            backState = "已停止"
            backUrl = ""
            backSize = "—"
        } else {
            frontLane = null
            frontRunning = false
            frontClients = 0
            frontState = "已停止"
            frontUrl = ""
            frontSize = "—"
        }
        notifyStatus()
    }

    private fun shutdownIfIdle() {
        if (!backRunning && !frontRunning) {
            @Suppress("DEPRECATION")
            stopForeground(true)
            stopSelf()
        }
    }

    private fun notifyStatus() {
        if (!isStreaming) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0

        val intent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), flags
        )
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, StreamService::class.java).setAction(ACTION_STOP_ALL), flags
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "双路推流", NotificationManager.IMPORTANCE_LOW
            )
            channel.description = "显示双路推流的运行状态"
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }

        val parts = ArrayList<String>()
        if (backRunning) parts.add("后置 $backSize") else if (backState != "未启动") parts.add("后置 $backState")
        if (frontRunning) parts.add("前置 $frontSize") else if (frontState != "未启动") parts.add("前置 $frontState")
        val text = parts.joinToString(" · ").ifEmpty { lastError ?: "正在启动" }

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        return builder
            .setContentTitle("双镜头推流")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentIntent(intent)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "全部停止", stopIntent).build())
            .build()
    }
}
