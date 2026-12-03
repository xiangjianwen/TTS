package com.tts.server

import android.os.SystemClock

/**
 * 电视信号源状态（Amlogic/MBX 平台）。
 *
 * 固件在系统属性 `media.input.source` 中记录当前信号源：
 * 0 = 安卓系统界面，非 0（如 1）= HDMI 等外部输入。
 * 该属性不存在时按“安卓界面”处理。
 */
object HdmiState {

    private const val PROP = "media.input.source"
    private const val CACHE_MS = 1000L

    @Volatile
    private var cachedAt = 0L

    @Volatile
    private var cached = false

    /**
     * 当前是否停留在 HDMI 等外部信号源（不属于安卓界面）。
     * fresh = true 时跳过缓存重新读取，用于切换信号源后的关键判定，
     * 避免用切换前的旧值把界面抢回安卓端。
     */
    fun isExternalInput(fresh: Boolean = false): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (!fresh && now - cachedAt <= CACHE_MS) return cached
        cached = read()
        cachedAt = now
        return cached
    }

    /** 读取原始属性值，便于诊断（属性不存在时为空串）。 */
    fun rawValue(): String = readRaw() ?: ""

    private fun read(): Boolean {
        val value = readRaw() ?: return false
        val number = value.toIntOrNull() ?: return false
        return number != 0
    }

    private fun readRaw(): String? {
        var process: Process? = null
        return try {
            val p = ProcessBuilder("getprop", PROP).redirectErrorStream(true).start()
            process = p
            val line = p.inputStream.bufferedReader().use { it.readLine() }
            line?.trim()
        } catch (_: Throwable) {
            null
        } finally {
            try { process?.destroy() } catch (_: Throwable) {}
        }
    }
}
