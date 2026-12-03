package com.tts.client

import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * 服务端 HTTP 接口封装（与 Win10 服务端 /安卓服务端一致）。
 * 所有方法都是阻塞调用，必须放在后台线程执行。
 */
object TtsApi {

    data class Response(val code: Int, val body: String) {
        val ok: Boolean get() = code in 200..299

        fun json(): JSONObject = JSONObject(body)
    }

    /** 把用户输入的地址规范化：补 http://、去掉末尾 /、未写端口时补 8765。 */
    fun normalizeBase(input: String): String {
        var text = input.trim()
        if (text.isEmpty()) return ""
        if (!text.startsWith("http://") && !text.startsWith("https://")) {
            text = "http://" + text
        }
        text = text.trimEnd('/')
        val rest = text.substringAfter("://")
        if (!rest.contains(":")) text = "$text:8765"
        return text
    }

    fun request(
        base: String,
        path: String,
        token: String,
        postBody: String? = null,
        timeoutMs: Int = 8000
    ): Response {
        val conn = (URL(base + path).openConnection() as HttpURLConnection).apply {
            requestMethod = if (postBody == null) "GET" else "POST"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            if (token.isNotBlank()) setRequestProperty("X-Token", token)
            if (postBody != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        try {
            if (postBody != null) {
                conn.outputStream.use { it.write(postBody.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use(BufferedReader::readText).orEmpty()
            return Response(code, body)
        } finally {
            conn.disconnect()
        }
    }

    /** 上传文件：base64 放在 JSON 里，与服务端 /upload 对应。dir 为服务端根目录下的相对路径。 */
    fun upload(
        base: String,
        token: String,
        filename: String,
        bytes: ByteArray,
        dir: String = "",
        timeoutMs: Int = 60000
    ): Pair<Boolean, String> {
        val payload = JSONObject()
            .put("filename", filename)
            .put("data", java.util.Base64.getEncoder().encodeToString(bytes))
            .put("dir", dir)
        return try {
            val resp = request(base, "/upload", token, payload.toString(), timeoutMs)
            if (resp.ok) {
                val json = resp.json()
                if (json.optBoolean("ok")) true to "已保存到服务端：${json.optString("path")}"
                else false to (json.optString("error").ifBlank { "上传失败" })
            } else {
                false to "HTTP ${resp.code}"
            }
        } catch (e: Exception) {
            false to (e.message ?: "上传失败")
        }
    }

    /** 上传答对/答错音效（MP3），kind 为 correct 或 wrong。 */
    fun saveQuizSound(
        base: String,
        token: String,
        kind: String,
        filename: String,
        bytes: ByteArray,
        timeoutMs: Int = 60000
    ): Pair<Boolean, String> {
        val payload = JSONObject()
            .put("kind", kind)
            .put("filename", filename)
            .put("data", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
        return try {
            val resp = request(base, "/quiz/sound/save", token, payload.toString(), timeoutMs)
            val json = runCatching { resp.json() }.getOrNull()
            if (resp.ok && json?.optBoolean("ok") == true) {
                true to ""
            } else {
                false to (json?.optString("error").orEmpty().ifEmpty { "HTTP ${resp.code}" })
            }
        } catch (e: Exception) {
            false to (e.message ?: "上传失败")
        }
    }

    /** 恢复默认音效。 */
    fun resetQuizSound(base: String, token: String, kind: String): Pair<Boolean, String> {
        val payload = JSONObject().put("kind", kind)
        return try {
            val resp = request(base, "/quiz/sound/reset", token, payload.toString(), 10000)
            val json = runCatching { resp.json() }.getOrNull()
            if (resp.ok && json?.optBoolean("ok") == true) true to ""
            else false to (json?.optString("error").orEmpty().ifEmpty { "HTTP ${resp.code}" })
        } catch (e: Exception) {
            false to (e.message ?: "操作失败")
        }
    }

    /** 在电脑上试听当前音效。 */
    fun testQuizSound(base: String, token: String, kind: String): Pair<Boolean, String> {
        val payload = JSONObject().put("kind", kind)
        return try {
            val resp = request(base, "/quiz/sound/test", token, payload.toString(), 10000)
            val json = runCatching { resp.json() }.getOrNull()
            if (resp.ok && json?.optBoolean("ok") == true) true to ""
            else false to (json?.optString("error").orEmpty().ifEmpty { "HTTP ${resp.code}" })
        } catch (e: Exception) {
            false to (e.message ?: "试听失败")
        }
    }

    /** 在电视端执行 shell 命令（服务端 /shell）。返回 (json, error)。 */
    fun shell(
        base: String,
        token: String,
        cmd: String,
        timeoutMs: Int = 25000
    ): Pair<JSONObject?, String?> {
        val payload = JSONObject()
            .put("cmd", cmd)
            .put("timeout_s", 15)
            .put("root", true)
        return try {
            val resp = request(base, "/shell", token, payload.toString(), timeoutMs)
            val json = runCatching { resp.json() }.getOrNull()
            when {
                resp.code == 501 -> null to "电视端服务版本较旧，暂不支持远程命令，请先更新电视端"
                !resp.ok -> null to (json?.optString("error").orEmpty().ifEmpty { "HTTP ${resp.code}" })
                json == null -> null to "返回格式错误"
                else -> json to null
            }
        } catch (e: Exception) {
            null to (e.message ?: "执行失败")
        }
    }

    /** 重启电视端无线 ADB。返回 (json, error)。 */
    fun restartAdb(base: String, token: String, timeoutMs: Int = 30000): Pair<JSONObject?, String?> {
        return try {
            val resp = request(base, "/adb/restart", token, "{}", timeoutMs)
            val json = runCatching { resp.json() }.getOrNull()
            when {
                resp.code == 501 -> null to "电视端服务版本较旧，暂不支持重启 ADB，请先更新电视端"
                !resp.ok -> null to (json?.optString("error").orEmpty().ifEmpty { "HTTP ${resp.code}" })
                json == null -> null to "返回格式错误"
                else -> json to null
            }
        } catch (e: Exception) {
            null to (e.message ?: "重启 ADB 失败")
        }
    }

    /** 查询电视端 ADB 状态。返回 (json, error)。 */
    fun adbStatus(base: String, token: String, timeoutMs: Int = 8000): Pair<JSONObject?, String?> {
        return try {
            val resp = request(base, "/adb/status", token, null, timeoutMs)
            val json = runCatching { resp.json() }.getOrNull()
            when {
                resp.code == 501 -> null to "电视端服务版本较旧，暂不支持查询 ADB 状态，请先更新电视端"
                !resp.ok -> null to (json?.optString("error").orEmpty().ifEmpty { "HTTP ${resp.code}" })
                json == null -> null to "返回格式错误"
                else -> json to null
            }
        } catch (e: Exception) {
            null to (e.message ?: "查询失败")
        }
    }

    /** 浏览服务端目录。返回 (json, error)，json 含 path/parent/dirs/files。 */
    fun browse(
        base: String,
        token: String,
        path: String,
        timeoutMs: Int = 8000
    ): Pair<JSONObject?, String?> {
        return try {
            val encoded = java.net.URLEncoder.encode(path, "UTF-8")
            val resp = request(base, "/browse?path=$encoded", token, null, timeoutMs)
            if (!resp.ok) return null to "HTTP ${resp.code}"
            val json = resp.json()
            if (!json.optBoolean("ok")) {
                return null to json.optString("error").ifBlank { "读取目录失败" }
            }
            json to null
        } catch (e: Exception) {
            null to (e.message ?: "读取目录失败")
        }
    }

    /** 获取服务端可下载文件列表。 */
    fun listFiles(
        base: String,
        token: String,
        timeoutMs: Int = 8000
    ): Pair<List<Pair<String, Long>>, String?> {
        return try {
            val resp = request(base, "/files", token, null, timeoutMs)
            if (!resp.ok) return emptyList<Pair<String, Long>>() to "HTTP ${resp.code}"
            val json = resp.json()
            if (!json.optBoolean("ok")) return emptyList<Pair<String, Long>>() to
                    json.optString("error").ifBlank { "获取列表失败" }
            val arr = json.optJSONArray("files")
            val list = mutableListOf<Pair<String, Long>>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val item = arr.getJSONObject(i)
                    list.add(item.optString("name") to item.optLong("size"))
                }
            }
            list to null
        } catch (e: Exception) {
            emptyList<Pair<String, Long>>() to (e.message ?: "获取列表失败")
        }
    }

    /** 下载服务端文件，返回原始字节。 */
    fun downloadBytes(
        base: String,
        token: String,
        name: String,
        dir: String = "",
        timeoutMs: Int = 60000
    ): ByteArray {
        val encoded = java.net.URLEncoder.encode(name, "UTF-8")
        val dirParam = java.net.URLEncoder.encode(dir, "UTF-8")
        val conn = (URL("$base/download?name=$encoded&dir=$dirParam").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            if (token.isNotBlank()) setRequestProperty("X-Token", token)
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.bufferedReader()?.use(BufferedReader::readText).orEmpty()
                throw java.io.IOException("HTTP $code $err")
            }
            return conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }
}
