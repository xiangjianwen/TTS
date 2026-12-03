package com.tts.server

import android.util.Base64
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Method
import fi.iki.elonen.NanoHTTPD.Response
import org.json.JSONArray
import org.json.JSONObject

/**
 * HTTP 服务：接口与 Win10 版保持兼容，手机客户端可直接连接。
 * 电视端暂不支持的接口统一返回 501，避免客户端无响应。
 */
class TtsHttpServer(
    port: Int,
    private val token: String,
    private val engine: SpeechEngine,
    private val quiz: QuizEngine,
    private val repo: QuizRepository,
    private val bank: BankRepository,
    private val online: OnlineBankRepository? = null,
    private val reminders: ReminderManager? = null,
    private val usage: UsageManager? = null
) : NanoHTTPD(port) {

    @Volatile var maxTextLength = 5000
    private val maxAudioBytes = 8 * 1024 * 1024

    override fun serve(session: IHTTPSession): Response {
        val path = session.uri.split('?')[0].trimEnd('/').ifEmpty { "/" }
        try {
            if (path == "/health") {
                return json(200, JSONObject().put("ok", true).put("service", "tts")
                    .put("version", BuildConfig.VERSION_NAME).put("platform", "android-tv"))
            }
            if (!authorized(session)) {
                return json(401, JSONObject().put("ok", false).put("error", "token 无效"))
            }
            return when (session.method) {
                Method.GET -> handleGet(path, session)
                Method.POST -> handlePost(path, session)
                else -> json(405, JSONObject().put("ok", false).put("error", "Method Not Allowed"))
            }
        } catch (e: IllegalArgumentException) {
            return json(400, JSONObject().put("ok", false).put("error", e.message ?: "参数错误"))
        } catch (e: Throwable) {
            Log.e(TAG, "request failed: $path", e)
            return json(500, JSONObject().put("ok", false).put("error", e.message ?: "服务器错误"))
        }
    }

    private fun authorized(s: IHTTPSession): Boolean {
        val header = s.headers["x-token"] ?: s.headers["X-Token"] ?: ""
        val queryToken = s.parms["token"] ?: ""
        return header == token || queryToken == token
    }

    private fun handleGet(path: String, session: IHTTPSession): Response {
        if (isUnsupported(path)) return unsupported()
        return when (path) {
            "/status" -> json(200, JSONObject(engine.status()))
            "/voices" -> {
                val arr = JSONArray()
                for (voice in engine.allVoices) {
                    arr.put(JSONObject().put("name", voice.name).put("id", voice.name))
                }
                json(200, JSONObject().put("ok", true).put("voices", arr))
            }
            "/quiz/status" -> json(200, quiz.statusJson())
            "/quiz/config" -> json(200, configResponse())
            "/quiz/stats" -> json(200, repo.statsSnapshot())
            "/quiz/wrong" -> {
                val limit = session.parms["limit"]?.toIntOrNull() ?: 100
                json(200, repo.wrongList(limit))
            }
            "/quiz/units" -> {
                val grade = session.parms["grade"]?.toIntOrNull() ?: 0
                val term = session.parms["term"] ?: ""
                val subject = session.parms["subject"] ?: ""
                json(200, JSONObject().put("ok", true).put("items", bank.units(grade, term, subject)))
            }
            "/quiz/questions" -> {
                val chapters = session.parms["chapter"]?.takeIf { it.isNotBlank() }?.let { listOf(it) } ?: emptyList()
                val data = bank.listQuestions(
                    session.parms["grade"]?.toIntOrNull() ?: 0,
                    session.parms["term"] ?: "",
                    session.parms["subject"] ?: "",
                    chapters,
                    session.parms["keyword"] ?: session.parms["q"] ?: "",
                    session.parms["limit"]?.toIntOrNull() ?: 50,
                    session.parms["offset"]?.toIntOrNull() ?: 0
                )
                json(200, JSONObject(data.toString()).put("ok", true))
            }
            "/quiz/bank" -> json(200, JSONObject(quiz.bankInfo().toString()).put("ok", true))
            "/reminders" -> json(200, JSONObject()
                .put("ok", true)
                .put("now", reminders?.nowText() ?: "")
                .put("reminders", reminders?.listJson() ?: JSONArray())
                .put("rest", reminders?.restJson() ?: JSONObject()))
            "/usage/status" -> json(200, usage?.statusJson()
                ?: JSONObject().put("ok", false).put("error", "使用时长服务未初始化"))
            "/usage/history" -> json(200, JSONObject()
                .put("ok", true)
                .put("history", usage?.statusJson()?.optJSONObject("history") ?: JSONObject()))
            "/adb/status" -> json(200, ShellRunner.adbStatus())
            "/bank/online" -> {
                val refreshValue = session.parms["refresh"]?.lowercase() ?: ""
                val refresh = refreshValue == "1" || refreshValue == "true"
                val refreshed = if (refresh) online?.refresh() ?: false else false
                val body = online?.response(refreshed)
                    ?: JSONObject().put("ok", false).put("error", "在线题库未初始化")
                json(200, body)
            }
            else -> json(404, JSONObject().put("ok", false).put("error", "未知接口 $path"))
        }
    }

    private fun handlePost(path: String, session: IHTTPSession): Response {
        if (isUnsupported(path)) return unsupported()
        return when (path) {
            "/speak" -> {
                val body = parseJson(session) ?: return badJson()
                val text = body.optString("text").trim()
                if (text.isEmpty()) return json(400, JSONObject().put("ok", false).put("error", "text 不能为空"))
                if (text.length > maxTextLength) {
                    return json(413, JSONObject().put("ok", false).put("error", "文字超出上限 $maxTextLength 字"))
                }
                val voice = body.optString("voice", "").trim()
                val rateRaw = body.opt("rate")
                val volRaw = body.opt("volume")
                val rate = if (rateRaw is Number) {
                    (((rateRaw.toInt()).coerceIn(-10, 10) / 10f) + 1f).coerceIn(0.1f, 2.0f)
                } else null
                val volume = if (volRaw is Number) (volRaw.toInt().coerceIn(0, 100) / 100f) else null
                val queued = engine.speak(text, voice, rate, volume)
                json(200, JSONObject().put("ok", true).put("queued", queued))
            }
            "/speak-audio" -> {
                val body = parseJson(session) ?: return badJson()
                val data = body.optString("data", "")
                if (data.isBlank()) return json(400, JSONObject().put("ok", false).put("error", "data 不能为空"))
                val filename = body.optString("filename", "upload.mp3").lowercase()
                val ext = when {
                    filename.endsWith(".wav") -> "wav"
                    filename.endsWith(".mp3") -> "mp3"
                    else -> return json(400, JSONObject().put("ok", false).put("error", "只支持 wav/mp3 音频"))
                }
                val bytes = try {
                    Base64.decode(data, Base64.DEFAULT)
                } catch (e: Throwable) {
                    return json(400, JSONObject().put("ok", false).put("error", "base64 解码失败"))
                }
                if (bytes.size > maxAudioBytes) {
                    return json(413, JSONObject().put("ok", false).put("error", "音频超出上限 8 MB"))
                }
                engine.playAudio(bytes, ext)
                json(200, JSONObject().put("ok", true).put("queued", 1).put("size_kb", bytes.size / 1024))
            }
            "/shell" -> {
                val body = parseJson(session) ?: return badJson()
                val cmd = body.optString("cmd", "").trim()
                if (cmd.isEmpty()) {
                    return json(400, JSONObject().put("ok", false).put("error", "cmd 不能为空"))
                }
                if (cmd.length > 4000) {
                    return json(413, JSONObject().put("ok", false).put("error", "命令过长（上限 4000 字符）"))
                }
                val timeoutMs = (body.optInt("timeout_s", 15).coerceIn(1, 60)) * 1000L
                val result = ShellRunner.exec(cmd, timeoutMs, body.optBoolean("root", true))
                json(200, JSONObject()
                    .put("ok", result.code == 0)
                    .put("code", result.code)
                    .put("stdout", result.stdout)
                    .put("stderr", result.stderr)
                    .put("as_root", result.asRoot)
                    .put("timed_out", result.timedOut)
                    .put("truncated", result.truncated)
                    .put("duration", result.durationMs / 1000.0))
            }
            "/adb/restart" -> json(200, ShellRunner.restartAdb())
            "/stop" -> {
                engine.stopPlayback()
                json(200, JSONObject().put("ok", true).put("action", "stop"))
            }
            "/clear" -> {
                val cleared = engine.clearQueue()
                json(200, JSONObject().put("ok", true).put("cleared", cleared))
            }
            "/quiz/config" -> {
                val body = parseJson(session) ?: return badJson()
                val result = quiz.setConfigAndRefresh(body)
                if (!result.first) return json(400, JSONObject().put("ok", false).put("error", result.second))
                json(200, configResponse().put("ok", true))
            }
            "/quiz/now" -> {
                if (reminders?.blocksQuiz() == true) {
                    return json(400, JSONObject().put("ok", false).put("error", "定时提醒倒计时中，请稍后再出题"))
                }
                val result = quiz.startSession(manual = true)
                if (!result.first) return json(400, JSONObject().put("ok", false).put("error", result.second))
                json(200, JSONObject().put("ok", true).put("message", "已开始答题"))
            }
            "/quiz/answer" -> {
                val body = parseJson(session) ?: return badJson()
                val result = quiz.answer(body.optInt("index", -1))
                if (!result.first) return json(400, JSONObject().put("ok", false).put("error", result.second))
                json(200, JSONObject().put("ok", true))
            }
            "/quiz/skip" -> {
                val body = parseJson(session) ?: JSONObject()
                val result = quiz.skip(body.optString("pin", ""))
                if (!result.first) return json(403, JSONObject().put("ok", false).put("error", result.second))
                json(200, JSONObject().put("ok", true).put("message", result.second))
            }
            "/quiz/pin" -> {
                val body = parseJson(session) ?: return badJson()
                val newPin = body.optString("new_pin", "").trim()
                if (newPin.isEmpty()) return json(400, JSONObject().put("ok", false).put("error", "新密码不能为空"))
                val payload = JSONObject().put("pin", body.optString("pin", ""))
                    .put("new_pin", newPin)
                val result = repo.updateConfig(payload)
                if (!result.first) return json(403, JSONObject().put("ok", false).put("error", result.second))
                json(200, JSONObject().put("ok", true))
            }
            "/quiz/wrong/clear" -> {
                val body = parseJson(session) ?: JSONObject()
                val result = quiz.clearWrong(body.optString("pin", ""))
                if (!result.first) return json(403, JSONObject().put("ok", false).put("error", result.second))
                json(200, JSONObject().put("ok", true))
            }
            "/quiz/custom/add" -> {
                val body = parseJson(session) ?: return badJson()
                val id = bank.addQuestion(body)
                json(200, JSONObject().put("ok", true).put("id", id))
            }
            "/quiz/custom/delete" -> {
                val body = parseJson(session) ?: return badJson()
                bank.deleteQuestion(body.optString("id"), body.optString("source", ""))
                json(200, JSONObject().put("ok", true))
            }
            "/bank/online/item/save" -> {
                val body = parseJson(session) ?: return badJson()
                json(200, online?.saveItem(body)
                    ?: JSONObject().put("ok", false).put("error", "在线题库未初始化"))
            }
            "/bank/online/item/delete" -> {
                val body = parseJson(session) ?: return badJson()
                val index = body.optInt("index", -1)
                json(200, online?.deleteItem(index)
                    ?: JSONObject().put("ok", false).put("error", "在线题库未初始化"))
            }
            "/bank/online/text/save" -> {
                val body = parseJson(session) ?: return badJson()
                json(200, online?.saveText(body.optString("text"), body.optBoolean("append"))
                    ?: JSONObject().put("ok", false).put("error", "在线题库未初始化"))
            }
            "/reminder/add" -> {
                val body = parseJson(session) ?: return badJson()
                try {
                    val item = reminders?.add(body)
                        ?: return json(200, JSONObject().put("ok", false).put("error", "提醒服务未初始化"))
                    json(200, JSONObject().put("ok", true).put("reminder", item))
                } catch (e: IllegalArgumentException) {
                    json(400, JSONObject().put("ok", false).put("error", e.message ?: "参数错误"))
                }
            }
            "/reminder/delete" -> {
                val body = parseJson(session) ?: return badJson()
                val ok = reminders?.delete(body.optString("id")) ?: false
                json(200, JSONObject().put("ok", ok).put("error", if (ok) "" else "未找到该提醒"))
            }
            "/reminder/toggle" -> {
                val body = parseJson(session) ?: return badJson()
                val item = reminders?.setEnabled(body.optString("id"), body.optBoolean("enabled", true))
                if (item == null) {
                    json(404, JSONObject().put("ok", false).put("error", "未找到该提醒"))
                } else {
                    json(200, JSONObject().put("ok", true).put("reminder", item))
                }
            }
            "/reminder/unlock" -> {
                val released = reminders?.releaseLock() ?: 0
                json(200, JSONObject().put("ok", true).put("released", released))
            }
            "/rest/save" -> {
                val body = parseJson(session) ?: return badJson()
                try {
                    val rest = reminders?.saveRest(body)
                        ?: return json(200, JSONObject().put("ok", false).put("error", "提醒服务未初始化"))
                    json(200, JSONObject().put("ok", true).put("rest", rest))
                } catch (e: IllegalArgumentException) {
                    json(400, JSONObject().put("ok", false).put("error", e.message ?: "参数错误"))
                }
            }
            "/rest/toggle" -> {
                val body = parseJson(session) ?: return badJson()
                val rest = reminders?.setRestEnabled(body.optBoolean("enabled", false))
                    ?: return json(200, JSONObject().put("ok", false).put("error", "提醒服务未初始化"))
                json(200, JSONObject().put("ok", true).put("rest", rest))
            }
            "/usage/save" -> {
                val body = parseJson(session) ?: return badJson()
                val status = usage?.save(body)
                    ?: return json(200, JSONObject().put("ok", false).put("error", "使用时长服务未初始化"))
                json(200, status)
            }
            "/usage/extend" -> {
                val body = parseJson(session) ?: return badJson()
                val minutes = body.optInt("minutes", 15)
                val status = usage?.extend(minutes)
                    ?: return json(200, JSONObject().put("ok", false).put("error", "使用时长服务未初始化"))
                json(200, status)
            }
            "/usage/reset" -> {
                val status = usage?.resetToday()
                    ?: return json(200, JSONObject().put("ok", false).put("error", "使用时长服务未初始化"))
                json(200, status)
            }
            else -> json(404, JSONObject().put("ok", false).put("error", "未知接口 $path"))
        }
    }

    private fun configResponse(): JSONObject {
        val config = repo.configSnapshot()
        return JSONObject().apply {
            put("ok", true)
            put("config", JSONObject(config.toString()).also { it.remove("pin_hash") })
            put("pin_set", repo.pinSet())
            put("bank", quiz.bankInfo())
            put("today", repo.todayStats())
            put("stats", JSONObject().apply {
                put("total", repo.statsObject().optInt("total"))
                put("correct", repo.statsObject().optInt("correct"))
                put("best_streak", repo.bestStreak())
                put("sudoku", repo.statsObject().optJSONObject("sudoku") ?: JSONObject())
            })
            put("wrong_count", repo.wrongCount())
            put("foreground", JSONObject().apply {
                put("enabled", false)
                put("matched", true)
                put("process", "")
                put("title", "")
                put("rules", JSONArray())
            })
            put("sound", JSONObject().apply {
                put("enabled", config.optBoolean("sound_enabled"))
                put("volume", config.optInt("sound_volume", 100))
                put("correct", true)
                put("wrong", true)
            })
        }
    }

    private fun isUnsupported(path: String): Boolean {
        return path == "/exec" || path == "/upload" || path == "/browse" || path == "/files" ||
            path == "/download" || path.startsWith("/update") ||
            path.startsWith("/rc/") || path.startsWith("/quiz/sound")
    }

    private fun unsupported(): Response =
        json(501, JSONObject().put("ok", false)
            .put("supported", false)
            .put("error", "电视端暂不支持该功能"))

    private fun badJson(): Response =
        json(400, JSONObject().put("ok", false).put("error", "JSON 格式错误"))

    private fun parseJson(s: IHTTPSession): JSONObject? {
        val length = (s.headers["content-length"] ?: s.headers["Content-Length"] ?: "0").toIntOrNull() ?: 0
        if (length <= 0) return null
        if (length > 16 * 1024 * 1024) return null
        val bytes = ByteArray(length)
        val input = s.inputStream
        var total = 0
        while (total < length) {
            val read = input.read(bytes, total, length - total)
            if (read <= 0) break
            total += read
        }
        return try {
            JSONObject(String(bytes, 0, total, Charsets.UTF_8))
        } catch (e: Throwable) {
            Log.e(TAG, "json parse", e)
            null
        }
    }

    private fun json(code: Int, obj: JSONObject): Response {
        val status = Response.Status.lookup(code) ?: Response.Status.INTERNAL_ERROR
        return newFixedLengthResponse(status, "application/json; charset=utf-8", obj.toString())
    }

    companion object {
        private const val TAG = "TtsHttpServer"
    }
}
