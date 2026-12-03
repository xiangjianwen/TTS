package com.tts.server

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.net.Inet4Address
import java.net.NetworkInterface

/** 常驻前台服务：Android TTS + HTTP 服务 + 弹题调度。 */
class ServerService : Service(), SpeechEngine.Listener {

    companion object {
        private const val TAG = "ServerService"
        private const val CHANNEL_ID = "tts_server"
        private const val NOTIFICATION_ID = 1

        @Volatile var running = false
        @Volatile var engine: SpeechEngine? = null
        @Volatile var quizEngine: QuizEngine? = null
        @Volatile var serverPort = 8765
        @Volatile var lastError = ""

        fun start(context: Context) {
            KeepAlive.setEnabled(context, true)
            KeepAlive.schedule(context)
            try {
                ContextCompat.startForegroundService(
                    context, Intent(context, ServerService::class.java)
                )
            } catch (e: Throwable) {
                Log.e(TAG, "start service failed", e)
            }
        }

        /** 系统或任务清理导致停止时使用，保留自动拉起。 */
        fun stop(context: Context) {
            context.stopService(Intent(context, ServerService::class.java))
        }

        /** 用户在仪表盘主动停止：关闭自动重启，不再被闹钟拉起。 */
        fun stopByUser(context: Context) {
            KeepAlive.setEnabled(context, false)
            KeepAlive.cancel(context)
            context.stopService(Intent(context, ServerService::class.java))
        }

        /** 局域网 IPv4，优先返回非回环地址。 */
        fun localIp(context: Context? = null): String =
            localAddresses(context).firstOrNull()?.second ?: "0.0.0.0"

        /**
         * 所有可用 IPv4（含 ZeroTier 的 tun 接口），返回 (接口名, IP)。
         *
         * 同时读取 NetworkInterface 与系统网络列表：开机阶段 ZeroTier 的 VPN 地址
         * 是异步写入的，部分老系统上 Java 接口枚举起初可能拿不到新接口，
         * 用 ConnectivityManager 的链路地址做补充，保证地址一出现就能显示。
         */
        fun localAddresses(context: Context? = null): List<Pair<String, String>> {
            val result = ArrayList<Pair<String, String>>()
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces()
                for (network in interfaces) {
                    if (!network.isUp || network.isLoopback) continue
                    for (address in network.inetAddresses) {
                        if (address is Inet4Address && !address.isLoopbackAddress) {
                            val ip = address.hostAddress ?: continue
                            if (ip.startsWith("169.254.")) continue
                            if (result.none { it.second == ip }) result.add(network.name to ip)
                        }
                    }
                }
            } catch (_: Throwable) {
            }
            if (context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                try {
                    val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE)
                            as? ConnectivityManager
                    val networks = manager?.allNetworks
                    if (manager != null && networks != null) {
                        for (net in networks) {
                            val link = try { manager.getLinkProperties(net) } catch (_: Throwable) { null }
                                ?: continue
                            val name = link.interfaceName ?: ""
                            for (linkAddress in link.linkAddresses) {
                                val address = linkAddress.address
                                if (address !is Inet4Address || address.isLoopbackAddress) continue
                                val ip = address.hostAddress ?: continue
                                if (ip.startsWith("169.254.")) continue
                                if (result.none { it.second == ip }) result.add(name to ip)
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }
            return result
        }
    }

    private var server: TtsHttpServer? = null
    private var repo: QuizRepository? = null
    private var bank: BankRepository? = null
    private var online: OnlineBankRepository? = null
    private var reminders: ReminderManager? = null
    private var usage: UsageManager? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var adbWatchdog: AdbWatchdog? = null
    private var port = 8765
    private var token = "change-me"
    private var logText = "正在启动服务…"
    @Volatile
    private var starting = false
    /** 上一次看到的 IPv4 集合，用于地址变化时刷新通知。 */
    @Volatile
    private var lastAddressSignature = ""
    private val healHandler = Handler(Looper.getMainLooper())
    private val addressRunnable = object : Runnable {
        override fun run() {
            try {
                val signature = localAddresses(applicationContext).joinToString(",") { it.second }
                if (running && signature.isNotEmpty() && signature != lastAddressSignature) {
                    lastAddressSignature = signature
                    logText = "服务已启动：http://${localIp(applicationContext)}:$port"
                    refreshNotification()
                }
            } catch (_: Throwable) {
            }
            healHandler.postDelayed(this, 10_000)
        }
    }
    private val healRunnable = object : Runnable {
        override fun run() {
            try {
                if (!starting && (!running || server?.isAlive() != true)) {
                    if (running) {
                        lastError = "自检发现 HTTP 服务异常，正在重启"
                        logText = lastError
                        running = false
                    }
                    startServer()
                }
            } catch (_: Throwable) {
            }
            healHandler.postDelayed(this, 60_000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        ForegroundTracker.install(application)
        startForeground(NOTIFICATION_ID, buildNotification("正在启动…"))
        acquireLocks()
        KeepAlive.schedule(this)

        val prefs = getSharedPreferences("server_settings", MODE_PRIVATE)
        port = prefs.getInt("port", 8765)
        token = prefs.getString("token", "change-me") ?: "change-me"
        serverPort = port

        engine = SpeechEngine(applicationContext).also {
            it.setListener(this)
            it.setEngine(prefs.getString("engine", "") ?: "")
            it.setRate(prefs.getFloat("rate", 1.0f))
            it.setVolume(prefs.getFloat("volume", 1.0f))
            it.start()
        }

        startServer()
        healHandler.postDelayed(healRunnable, 60_000)
        healHandler.postDelayed(addressRunnable, 3_000)
        adbWatchdog = AdbWatchdog(applicationContext).also { it.start() }
    }

    /** 启动 HTTP/题库/弹题/提醒；失败或异常退出后可被自检再次调用。 */
    private fun startServer() {
        if (starting || running) return
        starting = true
        cleanupRuntime()
        Thread({
            try {
                bank = BankRepository(applicationContext).also { it.open() }
                repo = QuizRepository(applicationContext)
                val onlineBank = OnlineBankRepository(applicationContext, bank!!)
                onlineBank.loadCache()
                onlineBank.preloadAsync()
                onlineBank.startAutoRefresh()
                online = onlineBank
                val quiz = QuizEngine(applicationContext, repo!!, bank!!)
                quizEngine = quiz
                quiz.refreshSchedule()
                val reminderManager = ReminderManager(applicationContext)
                reminderManager.start()
                reminders = reminderManager
                val usageManager = UsageManager(applicationContext)
                usageManager.start()
                usage = usageManager
                server = TtsHttpServer(
                    port, token, engine!!, quiz, repo!!, bank!!, onlineBank, reminderManager, usageManager
                )
                server?.start(fi.iki.elonen.NanoHTTPD.SOCKET_READ_TIMEOUT, false)
                running = true
                lastError = ""
                logText = "服务已启动：http://${localIp(applicationContext)}:$port"
                refreshNotification()
            } catch (e: Throwable) {
                running = false
                lastError = "服务启动失败：${e.message}"
                logText = lastError
                Log.e(TAG, "start server failed", e)
                refreshNotification()
            } finally {
                starting = false
            }
        }, "server-init").start()
    }

    private fun cleanupRuntime() {
        try { quizEngine?.close() } catch (_: Throwable) {}
        try { usage?.shutdown() } catch (_: Throwable) {}
        try { reminders?.shutdown() } catch (_: Throwable) {}
        try { online?.stopAutoRefresh() } catch (_: Throwable) {}
        try { server?.stop() } catch (_: Throwable) {}
        try { bank?.close() } catch (_: Throwable) {}
        quizEngine = null
        reminders = null
        usage = null
        online = null
        server = null
        bank = null
        repo = null
        running = false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 从最近任务划掉后延迟拉起；若用户主动停止则不会触发
        KeepAlive.restartSoon(this, 1500)
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        healHandler.removeCallbacksAndMessages(null)
        try { adbWatchdog?.stop() } catch (_: Throwable) {}
        adbWatchdog = null
        try { quizEngine?.close() } catch (_: Throwable) {}
        try { usage?.shutdown() } catch (_: Throwable) {}
        try { reminders?.releaseLock() } catch (_: Throwable) {}
        try { reminders?.shutdown() } catch (_: Throwable) {}
        try { online?.stopAutoRefresh() } catch (_: Throwable) {}
        try { server?.stop() } catch (_: Throwable) {}
        try { engine?.stop() } catch (_: Throwable) {}
        quizEngine = null
        engine = null
        server = null
        online = null
        reminders = null
        usage = null
        bank?.close()
        bank = null
        running = false
        releaseLocks()
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.cancel(NOTIFICATION_ID)
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID, "TTS 服务", NotificationManager.IMPORTANCE_LOW
        ).apply { description = "保持电视端 TTS 服务常驻" }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val pending = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("TTS 服务端")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_banner_logo)
            .setOngoing(true)
            .setContentIntent(pending)
            .build()
    }

    private fun refreshNotification() {
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIFICATION_ID, buildNotification(logText))
        } catch (_: Throwable) {
        }
    }

    private fun acquireLocks() {
        try {
            val power = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tts:server").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Throwable) {
        }
        try {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "tts:wifi").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseLocks() {
        try { wakeLock?.takeIf { it.isHeld }?.release() } catch (_: Throwable) {}
        try { wifiLock?.takeIf { it.isHeld }?.release() } catch (_: Throwable) {}
        wakeLock = null
        wifiLock = null
    }

    // ---------- SpeechEngine.Listener ----------
    override fun onStatusChanged(ok: Boolean, voiceCount: Int, currentVoice: String, error: String?) {
        logText = if (ok) "语音引擎就绪 · ${voiceCount} 个引擎" else (error ?: "语音引擎不可用")
        lastError = error ?: ""
        refreshNotification()
    }

    override fun onSpeak(text: String) {
        logText = "正在播报：${text.take(24)}${if (text.length > 24) "…" else ""}"
        refreshNotification()
    }

    override fun onLog(msg: String) {
        logText = msg
        refreshNotification()
    }
}
