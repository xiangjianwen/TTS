package com.tts.client

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 远程控制服务端接口封装（与 TTS 共用同一个服务端，默认端口 8765）。
 * 所有方法都是阻塞调用，必须放在后台线程执行。
 */
object RemoteApi {

    const val DEFAULT_PORT = 8765

    data class Frame(val bytes: ByteArray, val width: Int, val height: Int)

    /** 规范化地址：补 http://、去末尾 /；没写端口补 8765。 */
    fun normalizeBase(input: String): String {
        var text = input.trim()
        if (text.isEmpty()) return ""
        if (!text.startsWith("http://") && !text.startsWith("https://")) {
            text = "http://" + text
        }
        text = text.trimEnd('/')
        val rest = text.substringAfter("://")
        if (!rest.contains(":")) {
            text = "$text:$DEFAULT_PORT"
        }
        return text
    }

    private fun connection(url: String, token: String, timeoutMs: Int): HttpURLConnection {
        return (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            if (token.isNotBlank()) setRequestProperty("X-Token", token)
            useCaches = false
        }
    }

    fun info(base: String, token: String, timeoutMs: Int = 6000): String? {
        val conn = connection("$base/rc/info", token, timeoutMs)
        try {
            if (conn.responseCode !in 200..299) return null
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    /** 拉取一帧画面（JPEG）。返回 null 表示本次失败。 */
    fun fetchFrame(
        base: String,
        token: String,
        quality: Int,
        maxWidth: Int,
        timeoutMs: Int = 8000
    ): Frame? {
        val conn = connection("$base/rc/screen?quality=$quality&maxw=$maxWidth", token, timeoutMs)
        try {
            if (conn.responseCode !in 200..299) return null
            val width = conn.getHeaderField("X-Screen-W")?.toIntOrNull() ?: 0
            val height = conn.getHeaderField("X-Screen-H")?.toIntOrNull() ?: 0
            val buffer = ByteArrayOutputStream(256 * 1024)
            conn.inputStream.use { input ->
                val chunk = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(chunk)
                    if (read <= 0) break
                    buffer.write(chunk, 0, read)
                }
            }
            val bytes = buffer.toByteArray()
            if (bytes.isEmpty()) return null
            return Frame(bytes, width, height)
        } finally {
            conn.disconnect()
        }
    }

    fun post(base: String, path: String, token: String, body: String, timeoutMs: Int = 5000): Boolean {
        val conn = connection(base + path, token, timeoutMs)
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            return conn.responseCode in 200..299
        } finally {
            conn.disconnect()
        }
    }

    fun sendText(base: String, token: String, text: String): Boolean {
        if (text.isEmpty()) return true
        val body = org.json.JSONObject().put("text", text).toString()
        return post(base, "/rc/text", token, body, 8000)
    }

    fun sendKey(base: String, token: String, repeat: Int, vararg keys: String): Boolean {
        val body = org.json.JSONObject()
            .put("keys", org.json.JSONArray(keys.toList()))
            .put("repeat", repeat)
            .toString()
        return post(base, "/rc/key", token, body, 8000)
    }
}
