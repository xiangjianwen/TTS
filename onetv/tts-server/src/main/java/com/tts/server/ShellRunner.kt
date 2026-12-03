package com.tts.server

import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 在电视本机执行 shell 命令（有 root 时走 su），并提供无线 ADB 状态查询与重启。
 * 只给令牌校验通过后的 /shell、/adb 相关接口使用。
 */
object ShellRunner {

    private const val TAG = "ShellRunner"
    private const val MAX_OUTPUT_CHARS = 64 * 1024
    private const val DEFAULT_PORT = 5555

    data class Result(
        val code: Int,
        val stdout: String,
        val stderr: String,
        val timedOut: Boolean,
        val truncated: Boolean,
        val asRoot: Boolean,
        val durationMs: Long
    )

    fun hasRoot(): Boolean {
        val result = execInternal(listOf("su", "-c", "id"), 5000, false)
        return result.code == 0 && result.stdout.contains("uid=0")
    }

    /** 执行任意命令；preferRoot 为 true 且系统有 root 时自动用 su 执行。 */
    fun exec(command: String, timeoutMs: Long = 15_000, preferRoot: Boolean = true): Result {
        val root = preferRoot && hasRoot()
        val argv = if (root) listOf("su", "-c", command) else listOf("sh", "-c", command)
        return execInternal(argv, timeoutMs, root)
    }

    fun adbStatus(): JSONObject {
        val adbd = getprop("init.svc.adbd")
        val servicePort = getprop("service.adb.tcp.port")
        val persistPort = getprop("persist.adb.tcp.port")
        val port = (servicePort.ifBlank { persistPort }).toIntOrNull() ?: DEFAULT_PORT
        val enabled = execInternal(
            listOf("sh", "-c", "settings get global adb_enabled"), 3000, false
        ).stdout.trim()
        return JSONObject()
            .put("ok", true)
            .put("platform", "android-tv")
            .put("adbd", adbd)
            .put("port", port)
            .put("service_port", servicePort)
            .put("persist_port", persistPort)
            .put("adb_enabled", enabled)
            .put("listening", isPortListening(port))
            .put("root", hasRoot())
    }

    /** 重启无线 ADB：root 下重启 adbd；无 root 时切换 adb_enabled 开关。 */
    fun restartAdb(): JSONObject {
        val servicePort = getprop("service.adb.tcp.port")
        val persistPort = getprop("persist.adb.tcp.port")
        val port = (servicePort.ifBlank { persistPort }).toIntOrNull() ?: DEFAULT_PORT
        val root = hasRoot()
        val result: Result
        if (root) {
            val cmd = buildString {
                if (persistPort.isBlank()) append("setprop persist.adb.tcp.port $port; ")
                append("setprop service.adb.tcp.port $port; stop adbd; start adbd")
            }
            result = execInternal(listOf("su", "-c", cmd), 12_000, true)
        } else {
            result = execInternal(
                listOf(
                    "sh", "-c",
                    "settings put global adb_enabled 0; sleep 1; settings put global adb_enabled 1"
                ),
                12_000, false
            )
        }
        // 给 adbd 一点时间开始监听
        try {
            Thread.sleep(1200)
        } catch (_: InterruptedException) {
        }
        val output = (result.stdout + result.stderr).trim()
        return JSONObject()
            .put("ok", result.code == 0)
            .put("method", if (root) "root" else "settings")
            .put("root", root)
            .put("port", port)
            .put("listening", isPortListening(port))
            .put("adbd", getprop("init.svc.adbd"))
            .put("output", output)
    }

    private fun getprop(name: String): String =
        execInternal(listOf("sh", "-c", "getprop $name"), 3000, false).stdout.trim()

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

    private fun execInternal(argv: List<String>, timeoutMs: Long, asRoot: Boolean): Result {
        val start = System.currentTimeMillis()
        val out = StringBuilder()
        val err = StringBuilder()
        val truncated = AtomicBoolean(false)
        var process: Process? = null
        try {
            val p = ProcessBuilder(argv).start()
            process = p
            val outThread = Thread {
                if (drain(p.inputStream, out)) truncated.set(true)
            }
            val errThread = Thread {
                if (drain(p.errorStream, err)) truncated.set(true)
            }
            outThread.start()
            errThread.start()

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
            val timedOut = exit == -1
            if (timedOut) {
                try { p.destroy() } catch (_: Throwable) {}
                try { p.waitFor() } catch (_: Throwable) {}
            }
            outThread.join(800)
            errThread.join(800)
            return Result(
                code = if (timedOut) -1 else exit,
                stdout = out.toString(),
                stderr = err.toString(),
                timedOut = timedOut,
                truncated = truncated.get(),
                asRoot = asRoot,
                durationMs = System.currentTimeMillis() - start
            )
        } catch (e: Throwable) {
            Log.w(TAG, "执行失败：${argv.joinToString(" ")}", e)
            return Result(-1, out.toString(), e.message ?: "", false, truncated.get(), asRoot,
                System.currentTimeMillis() - start)
        } finally {
            try { process?.destroy() } catch (_: Throwable) {}
        }
    }

    /** 读取流并写入 sb，超出上限时丢弃剩余内容并返回 true。 */
    private fun drain(input: InputStream, sb: StringBuilder): Boolean {
        var truncated = false
        try {
            BufferedReader(InputStreamReader(input)).use { reader ->
                val buffer = CharArray(4096)
                while (true) {
                    val read = reader.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    val room = MAX_OUTPUT_CHARS - sb.length
                    if (room <= 0) {
                        truncated = true
                        continue
                    }
                    if (read <= room) {
                        sb.append(buffer, 0, read)
                    } else {
                        sb.append(buffer, 0, room)
                        truncated = true
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return truncated
    }
}
