package com.tts.server

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 电视端仪表盘：显示地址与运行状态，提供启停、试听、立即弹题、
 * 语音/语速/音量调节。适用于遥控器（D-pad）操作。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var tvAddress: TextView
    private lateinit var tvState: TextView
    private lateinit var tvQuiz: TextView
    private lateinit var tvLog: TextView
    private lateinit var btnToggle: Button
    private lateinit var btnTest: Button
    private lateinit var btnQuizNow: Button
    private lateinit var btnVoice: Button
    private lateinit var btnRateDown: Button
    private lateinit var btnRateUp: Button
    private lateinit var btnVolDown: Button
    private lateinit var btnVolUp: Button

    private val prefs by lazy { getSharedPreferences("server_settings", MODE_PRIVATE) }
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val main = Handler(Looper.getMainLooper())
    private val logLines = ArrayDeque<String>()
    private var lastError = ""

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* 拒绝也不影响服务运行，仅影响弹题全屏通知 */ }

    private val refreshRunnable = object : Runnable {
        override fun run() {
            refresh()
            main.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        enterFullscreen()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        tvAddress = findViewById(R.id.tvAddress)
        tvState = findViewById(R.id.tvState)
        tvQuiz = findViewById(R.id.tvQuiz)
        tvLog = findViewById(R.id.tvLog)
        btnToggle = findViewById(R.id.btnToggle)
        btnTest = findViewById(R.id.btnTest)
        btnQuizNow = findViewById(R.id.btnQuizNow)
        btnVoice = findViewById(R.id.btnVoice)
        btnRateDown = findViewById(R.id.btnRateDown)
        btnRateUp = findViewById(R.id.btnRateUp)
        btnVolDown = findViewById(R.id.btnVolDown)
        btnVolUp = findViewById(R.id.btnVolUp)

        btnToggle.setOnClickListener { toggleService() }
        btnTest.setOnClickListener { testSpeak() }
        btnQuizNow.setOnClickListener { quizNow() }
        btnVoice.setOnClickListener { cycleVoice() }
        btnRateDown.setOnClickListener { adjustRate(-0.1f) }
        btnRateUp.setOnClickListener { adjustRate(0.1f) }
        btnVolDown.setOnClickListener { adjustVolume(-0.1f) }
        btnVolUp.setOnClickListener { adjustVolume(0.1f) }

        btnToggle.requestFocus()
        requestNotificationPermission()

        // 电视开机后直接进入仪表盘：自动拉起常驻服务
        ServerService.start(this)
        requestIgnoreBatteryOptimizations()
        log("正在启动服务…")
    }

    /** Android 6+ 加入电池优化白名单，减少待机时被系统清理。 */
    private fun requestIgnoreBatteryOptimizations() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        if (prefs.getBoolean("asked_battery_opt", false)) return
        try {
            val power = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (power.isIgnoringBatteryOptimizations(packageName)) return
            prefs.edit().putBoolean("asked_battery_opt", true).apply()
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (_: Throwable) {
            // 部分电视系统没有该设置页，忽略即可
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onResume() {
        super.onResume()
        enterFullscreen()
        refresh()
        main.removeCallbacks(refreshRunnable)
        main.postDelayed(refreshRunnable, 1000)
    }

    override fun onPause() {
        main.removeCallbacks(refreshRunnable)
        super.onPause()
    }

    private fun enterFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun refresh() {
        val port = prefs.getInt("port", 8765)
        val running = ServerService.running
        val addresses = ServerService.localAddresses(this)
        tvAddress.text = if (addresses.isEmpty()) "http://0.0.0.0:$port" else addresses.joinToString("\n") { (name, ip) ->
            (if (name.startsWith("tun")) "ZeroTier " else "") + "http://$ip:$port"
        }

        val engine = ServerService.engine
        val rate = prefs.getFloat("rate", 1.0f)
        val volume = prefs.getFloat("volume", 1.0f)
        val guarded = KeepAlive.isEnabled(this)
        tvState.text = when {
            running -> "运行中 · 语速 ${"%.1f".format(rate)} · 音量 ${(volume * 100).toInt()}%" +
                if (guarded) " · 自动守护" else ""
            ServerService.lastError.isNotBlank() -> "启动失败：${ServerService.lastError}"
            guarded -> "服务未启动（守护中，将自动拉起）"
            else -> "服务未启动（自动重启已关闭）"
        }
        btnToggle.text = if (running) "停止服务" else "启动服务"

        val status = ServerService.lastError.ifBlank { if (engine == null) "" else "" }
        if (status.isNotBlank() && status != lastError) {
            lastError = status
            log(status)
        }

        tvQuiz.text = quizStatusText()
    }

    private fun quizStatusText(): String {
        val quiz = ServerService.quizEngine ?: return "弹题：未就绪"
        val status = runCatching { quiz.statusJson() }.getOrNull() ?: return "弹题：未就绪"
        return when (status.optString("state")) {
            "asking" -> "弹题：答题中 · ${status.optString("progress")}"
            "pending" -> {
                val left = status.optInt("seconds_left")
                "弹题：${formatSeconds(left)} 后弹出"
            }
            else -> "弹题：已关闭"
        }
    }

    private fun formatSeconds(total: Int): String {
        val m = total / 60
        val s = total % 60
        return if (m > 0) "${m}分${s}秒" else "${s}秒"
    }

    // ---------- 操作 ----------
    private fun toggleService() {
        if (ServerService.running) {
            confirmStop()
        } else {
            ServerService.start(this)
            log("正在启动服务…")
            main.postDelayed({ refresh() }, 1500)
        }
    }

    private fun confirmStop() {
        AlertDialog.Builder(this)
            .setTitle("停止服务")
            .setMessage("停止后将暂停语音播报和定时弹题。确定要停止吗？")
            .setPositiveButton("停止") { _, _ ->
                ServerService.stopByUser(this)
                log("已停止服务（自动重启已关闭）")
                main.postDelayed({ refresh() }, 500)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun testSpeak() {
        val engine = ServerService.engine
        if (engine == null) {
            toast("服务尚未就绪")
            return
        }
        engine.speak("你好，电视服务端已就绪")
        log("试听播报")
    }

    private fun quizNow() {
        val quiz = ServerService.quizEngine
        if (quiz == null) {
            toast("服务尚未就绪")
            return
        }
        val result = quiz.startSession(manual = true)
        if (!result.first) {
            toast(result.second)
            log(result.second)
        } else {
            log("已发起弹题")
        }
    }

    private fun cycleVoice() {
        val engine = ServerService.engine
        if (engine == null) {
            toast("服务尚未就绪")
            return
        }
        val voices = engine.allVoices
        if (voices.isEmpty()) {
            toast("语音引擎尚未就绪")
            return
        }
        val current = prefs.getString("engine", "") ?: ""
        val index = voices.indexOfFirst { it.name == current }
        val next = voices[(index + 1) % voices.size]
        prefs.edit().putString("engine", next.name).apply()
        engine.setEngine(next.name)
        val label = next.label.ifBlank() { next.name }
        log("语音切换为：$label")
        toast("语音：$label")
    }

    private fun adjustRate(delta: Float) {
        val rate = (prefs.getFloat("rate", 1.0f) + delta).coerceIn(0.5f, 2.0f)
        prefs.edit().putFloat("rate", rate).apply()
        ServerService.engine?.setRate(rate)
        log("语速：${"%.1f".format(rate)}")
        refresh()
    }

    private fun adjustVolume(delta: Float) {
        val volume = (prefs.getFloat("volume", 1.0f) + delta).coerceIn(0f, 1f)
        prefs.edit().putFloat("volume", volume).apply()
        ServerService.engine?.setVolume(volume)
        log("音量：${(volume * 100).toInt()}%")
        refresh()
    }

    private fun log(msg: String) {
        val line = "[${timeFormat.format(Date())}] $msg"
        logLines.addLast(line)
        while (logLines.size > 300) logLines.removeFirst()
        tvLog.text = logLines.joinToString("\n")
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
