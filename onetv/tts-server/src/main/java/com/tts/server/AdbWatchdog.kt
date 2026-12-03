package com.tts.server

import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.HandlerThread
import android.provider.Settings
import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket

/**
 * ADB 看门狗：让电视的网络 ADB 掉线后能自动恢复，无需手动关开开关。
 *
 * 修复优先级：
 * 1) 有 root：保证 TCP 端口属性存在，adbd 未运行或端口未监听时重启 adbd；
 * 2) 无 root 但已授予 WRITE_SECURE_SETTINGS：把 adb_enabled 关→开一次（等价手动切换）；
 * 3) 都没有：只记录状态，不反复尝试。
 *
 * 端口处于监听状态时不会重启 adbd，避免打断正常连接。
 */
class AdbWatchdog(private val context: Context) {

    companion object {
        private const val TAG = "AdbWatchdog"
        private const val CHECK_INTERVAL_MS = 60_000L
        private const val MIN_REPAIR_GAP_MS = 120_000L
        private const val DEFAULT_PORT = 5555

        /** 最近一次检查结果，便于诊断。 */
        @Volatile
        var lastState = ""
    }

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var rootAvailable: Boolean? = null
    private var lastRepairAt = 0L
    private var lastComplaint = ""

    fun start() {
        if (handler != null) return
        val t = HandlerThread("adb-watchdog").also { it.start() }
        thread = t
        handler = Handler(t.looper)
        handler?.post(tick)
    }

    fun stop() {
        handler?.removeCallbacksAndMessages(null)
        thread?.quitSafely()
        handler = null
        thread = null
    }

    private val tick = object : Runnable {
        override fun run() {
            try {
                check()
            } catch (e: Throwable) {
                Log.w(TAG, "检查失败", e)
            }
            handler?.postDelayed(this, CHECK_INTERVAL_MS)
        }
    }

    private fun check() {
        val adbd = getprop("init.svc.adbd")
        val servicePort = getprop("service.adb.tcp.port").trim()
        val persistPort = getprop("persist.adb.tcp.port").trim()
        val port = (servicePort.ifEmpty { persistPort }).toIntOrNull() ?: DEFAULT_PORT
        val listening = isPortListening(port)
        val adbEnabled = isAdbEnabled()
        lastState = "adbd=$adbd tcpService=$servicePort tcpPersist=$persistPort " +
                "listen($port)=$listening adbEnabled=$adbEnabled root=$rootAvailable"
        Log.i(TAG, lastState)

        if (adbd == "running" && listening) return

        val now = System.currentTimeMillis()
        if (now - lastRepairAt < MIN_REPAIR_GAP_MS) return
        lastRepairAt = now

        when {
            hasRoot() -> repairByRoot(if (servicePort.isNotEmpty()) port else (persistPort.toIntOrNull() ?: DEFAULT_PORT))
            canWriteSecureSettings() -> repairBySettings()
            else -> complainOnce("无 root 且未授予 WRITE_SECURE_SETTINGS，无法自动修复 ADB")
        }
    }

    private fun repairByRoot(port: Int) {
        Log.i(TAG, "尝试用 root 重启 adbd（端口 $port）")
        if (getprop("persist.adb.tcp.port").isBlank()) {
            exec("su -c \"setprop persist.adb.tcp.port $port\"")
        }
        val result = exec(
            "su -c \"setprop service.adb.tcp.port $port; stop adbd; start adbd\"",
            8000
        )
        Log.i(TAG, "root 重启结果：${result.second.trim()}")
        lastComplaint = ""
    }

    private fun repairBySettings() {
        Log.i(TAG, "尝试通过系统设置切换 adb_enabled")
        try {
            // 先关再开，模拟手动切换开关，系统会重启 adbd
            Settings.Global.putInt(context.contentResolver, Settings.Global.ADB_ENABLED, 0)
            Thread.sleep(800)
            Settings.Global.putInt(context.contentResolver, Settings.Global.ADB_ENABLED, 1)
            Log.i(TAG, "adb_enabled 已重新打开")
            lastComplaint = ""
        } catch (e: Throwable) {
            complainOnce("写 adb_enabled 失败：${e.message}")
        }
    }

    private fun hasRoot(): Boolean {
        rootAvailable?.let { return it }
        val (code, output) = exec("su -c id", 5000)
        val ok = code == 0 && output.contains("uid=0")
        rootAvailable = ok
        Log.i(TAG, "root 可用：$ok")
        return ok
    }

    private fun canWriteSecureSettings(): Boolean {
        val granted = context.packageManager.checkPermission(
            android.Manifest.permission.WRITE_SECURE_SETTINGS, context.packageName
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            complainOnce("未授予 WRITE_SECURE_SETTINGS（可在 adb 执行 pm grant 授权）")
        }
        return granted
    }

    private fun isAdbEnabled(): Boolean = runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1
    }.getOrDefault(false)

    private fun isPortListening(port: Int): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), 700)
                true
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun getprop(name: String): String {
        val (code, output) = exec("getprop $name", 3000)
        return if (code == 0) output.trim() else ""
    }

    private fun complainOnce(message: String) {
        if (message == lastComplaint) return
        lastComplaint = message
        Log.w(TAG, message)
    }

    /** 返回 (退出码, 输出)；超时会杀掉进程。 */
    private fun exec(command: String, timeoutMs: Long = 5000): Pair<Int, String> {
        var process: Process? = null
        return try {
            val p = ProcessBuilder("sh", "-c", command)
                .redirectErrorStream(true)
                .start()
            process = p
            val output = StringBuilder()
            val readerThread = Thread {
                try {
                    BufferedReader(InputStreamReader(p.inputStream)).use { reader ->
                        reader.forEachLine { output.append(it).append('\n') }
                    }
                } catch (_: Throwable) {
                }
            }
            readerThread.start()
            val deadline = System.currentTimeMillis() + timeoutMs
            var exit = -1
            while (System.currentTimeMillis() < deadline) {
                try {
                    exit = p.exitValue()
                    break
                } catch (_: IllegalThreadStateException) {
                    Thread.sleep(50)
                }
            }
            if (exit == -1) {
                try { p.destroy() } catch (_: Throwable) {}
            }
            readerThread.join(500)
            exit to output.toString()
        } catch (e: Throwable) {
            Pair(-1, e.message ?: "")
        } finally {
            try { process?.destroy() } catch (_: Throwable) {}
        }
    }
}
