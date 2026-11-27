package com.dbvcam.dualcamera

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast

/**
 * 主界面：后置与前置两张独立的卡，各自有分辨率下拉和开关按钮。
 */
class MainActivity : Activity() {

    private lateinit var statusView: TextView
    private lateinit var statusDot: View
    private lateinit var backStateView: TextView
    private lateinit var frontStateView: TextView
    private lateinit var backUrlView: TextView
    private lateinit var frontUrlView: TextView
    private lateinit var backSpinner: Spinner
    private lateinit var frontSpinner: Spinner
    private lateinit var backButton: Button
    private lateinit var frontButton: Button

    private var pendingLane: String? = null

    private val ui = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            render()
            ui.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusView = findViewById(R.id.status)
        statusDot = findViewById(R.id.status_dot)
        backStateView = findViewById(R.id.back_state)
        frontStateView = findViewById(R.id.front_state)
        backUrlView = findViewById(R.id.back_url)
        frontUrlView = findViewById(R.id.front_url)
        backSpinner = findViewById(R.id.back_resolution)
        frontSpinner = findViewById(R.id.front_resolution)
        backButton = findViewById(R.id.back_toggle)
        frontButton = findViewById(R.id.front_toggle)

        setupResolution(backSpinner, "back")
        setupResolution(frontSpinner, "front")

        findViewById<TextView>(R.id.copy_back).setOnClickListener { copy(backUrlView) }
        findViewById<TextView>(R.id.copy_front).setOnClickListener { copy(frontUrlView) }

        backButton.setOnClickListener { toggleLane(StreamService.LANE_BACK) }
        frontButton.setOnClickListener { toggleLane(StreamService.LANE_FRONT) }

        ensureCameraPermission()
        ui.post(refresh)
    }

    override fun onDestroy() {
        ui.removeCallbacks(refresh)
        super.onDestroy()
    }

    private fun prefs() = getSharedPreferences("dualcamera", MODE_PRIVATE)

    /** 每路一份分辨率配置，键名用 back / front 区分。 */
    private fun setupResolution(spinner: Spinner, prefix: String) {
        val resolutions = arrayOf("1280 × 720（推荐）", "1920 × 1080", "960 × 540")
        spinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, resolutions
        )
        val savedW = prefs().getInt(prefix + "W", 1280)
        spinner.setSelection(when (savedW) { 1920 -> 1; 960 -> 2; else -> 0 }, false)
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val (w, h) = when (position) {
                    1 -> 1920 to 1080
                    2 -> 960 to 540
                    else -> 1280 to 720
                }
                prefs().edit().putInt(prefix + "W", w).putInt(prefix + "H", h).apply()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun toggleLane(lane: String) {
        val running = if (lane == StreamService.LANE_BACK) StreamService.backRunning else StreamService.frontRunning
        if (running) {
            startService(
                Intent(this, StreamService::class.java)
                    .setAction(StreamService.ACTION_STOP)
                    .putExtra(StreamService.EXTRA_LANE, lane)
            )
        } else {
            pendingLane = lane
            if (ensureCameraPermission()) startLane(lane)
        }
        ui.postDelayed({ render() }, 300)
    }

    private fun startLane(lane: String) {
        val intent = Intent(this, StreamService::class.java)
            .setAction(StreamService.ACTION_START)
            .putExtra(StreamService.EXTRA_LANE, lane)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun copy(view: TextView) {
        val text = view.text?.toString().orEmpty()
        if (text.isEmpty()) return
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("推流地址", text))
        Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show()
    }

    private fun ensureCameraPermission(): Boolean {
        val needed = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.CAMERA)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isEmpty()) return true
        requestPermissions(needed.toTypedArray(), 1001)
        return false
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != 1001) return
        val granted = permissions.indices.any {
            permissions[it] == Manifest.permission.CAMERA &&
                    (grantResults.getOrNull(it) ?: PackageManager.PERMISSION_DENIED) == PackageManager.PERMISSION_GRANTED
        }
        if (granted) {
            pendingLane?.let { startLane(it) }
        } else {
            Toast.makeText(this, "没有相机权限，无法采集画面", Toast.LENGTH_LONG).show()
        }
        pendingLane = null
    }

    private fun tintDot(color: Int) {
        statusDot.backgroundTintList = ColorStateList.valueOf(color)
    }

    private fun laneColor(state: String): Int = when {
        state == "运行中" -> getColorCompat(R.color.ok)
        state.contains("失败") || state.contains("异常") || state.contains("占用") -> getColorCompat(R.color.danger)
        else -> getColorCompat(R.color.idle)
    }

    private fun render() {
        val backRunning = StreamService.backRunning
        val frontRunning = StreamService.frontRunning

        backButton.text = if (backRunning) "停止后置" else "开始后置"
        frontButton.text = if (frontRunning) "停止前置" else "开始前置"
        backButton.setBackgroundResource(if (backRunning) R.drawable.bg_button_stop else R.drawable.bg_button_primary)
        frontButton.setBackgroundResource(if (frontRunning) R.drawable.bg_button_stop else R.drawable.bg_button_primary)

        val ip = NetworkUtils.localIpAddress()
        backUrlView.text = StreamService.backUrl.ifEmpty { "http://$ip:${StreamService.PORT_BACK}/stream.ts" }
        frontUrlView.text = StreamService.frontUrl.ifEmpty { "http://$ip:${StreamService.PORT_FRONT}/stream.ts" }

        val backState = StreamService.backState
        val frontState = StreamService.frontState
        backStateView.text = if (backRunning) "运行中 · ${StreamService.backSize} · ${StreamService.backClients} 客户端" else backState
        frontStateView.text = if (frontRunning) "运行中 · ${StreamService.frontSize} · ${StreamService.frontClients} 客户端" else frontState
        backStateView.setTextColor(laneColor(if (backRunning) "运行中" else backState))
        frontStateView.setTextColor(laneColor(if (frontRunning) "运行中" else frontState))

        val error = StreamService.lastError
        val summary = when {
            backRunning && frontRunning -> "两路都在推流"
            backRunning -> "仅后置在推流"
            frontRunning -> "仅前置在推流"
            else -> "两路都未启动"
        }
        when {
            error != null && !backRunning && !frontRunning -> {
                statusView.text = error
                statusView.setTextColor(getColorCompat(R.color.danger))
                tintDot(getColorCompat(R.color.danger))
            }
            backRunning || frontRunning -> {
                statusView.text = summary
                statusView.setTextColor(getColorCompat(R.color.ok))
                tintDot(getColorCompat(R.color.ok))
            }
            else -> {
                statusView.text = summary
                statusView.setTextColor(getColorCompat(R.color.idle))
                tintDot(getColorCompat(R.color.idle))
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun getColorCompat(id: Int): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) getColor(id) else resources.getColor(id)
}
