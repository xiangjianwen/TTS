package com.tts.server

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 弹题配置、统计、错题本与家长密码的持久化。
 * 文件名与字段尽量与 Windows 端 quiz.json / quiz_stats.json / quiz_wrong.json 对齐。
 */
class QuizRepository(context: Context) {

    private val configFile = File(context.filesDir, "quiz.json")
    private val statsFile = File(context.filesDir, "quiz_stats.json")
    private val wrongFile = File(context.filesDir, "quiz_wrong.json")
    private var config: JSONObject = defaultConfig()
    private var stats: JSONObject = defaultStats()
    private var wrong: JSONArray = JSONArray()

    init {
        config = normalize(readJsonObject(configFile) ?: defaultConfig(), strict = false)
        stats = readJsonObject(statsFile) ?: defaultStats()
        stats.optJSONObject("days") ?: stats.put("days", JSONObject())
        stats.optJSONObject("sudoku") ?: stats.put("sudoku", defaultSudokuStats())
        wrong = readJsonArray(wrongFile) ?: JSONArray()
    }

    // ---------- 配置 ----------
    fun defaultConfig(): JSONObject = JSONObject().apply {
        put("enabled", false)
        put("interval", 600)
        put("grade", 3)
        put("term", "上")
        put("chapter", "")
        put("chapters", JSONArray())
        put("weights", JSONArray(listOf(5, 3, 2)))
        put("mode", "single")
        put("streak", 3)
        put("group_size", 5)
        put("pass_percent", 60)
        put("lock_input", false)
        put("practice", false)
        put("schedule_enabled", false)
        put("windows", JSONArray())
        put("app_filter_enabled", false)
        put("app_rules", JSONArray())
        put("sound_enabled", true)
        put("sound_volume", 100)
        // 切到 HDMI 等外接信号源时暂停出题与拉回（手机端开关可关闭）
        put("hdmi_pause", true)
        put("question_type", "bank")
        put("sudoku_size", 9)
        put("sudoku_level", "medium")
        put("sudoku_level_mode", "fixed")
        put("sudoku_ratios", JSONObject()
            .put("entry", 10)
            .put("easy", 30)
            .put("medium", 40)
            .put("hard", 20))
        put("sudoku_hints", 3)
        put("sudoku_interval", 900)
        put("pin_hash", "")
    }

    fun configSnapshot(): JSONObject = synchronized(this) { JSONObject(config.toString()) }

    @Synchronized
    fun updateConfig(data: JSONObject): Pair<Boolean, String> {
        val merged = JSONObject(config.toString())
        for (key in data.keys()) {
            if (key == "pin" || key == "new_pin") continue
            merged.put(key, data.get(key))
        }
        val normalized = try {
            normalize(merged, strict = true)
        } catch (e: Exception) {
            return Pair(false, "参数不合法：${e.message}")
        }
        val newPin = data.optString("new_pin", "").trim()
        if (newPin.isNotEmpty()) {
            if (!newPin.all { it.isDigit() } || newPin.length !in 4..8) {
                return Pair(false, "家长密码需为 4-8 位数字")
            }
            if (config.optString("pin_hash").isNotEmpty() && !checkPin(data.optString("pin"))) {
                return Pair(false, "家长密码不正确")
            }
            normalized.put("pin_hash", pinHash(newPin))
        }
        config = normalized
        saveJson(configFile, config)
        return Pair(true, "")
    }

    @Synchronized
    fun setConfig(data: JSONObject) {
        config = normalize(data, strict = false)
        saveJson(configFile, config)
    }

    private fun normalize(source: JSONObject, strict: Boolean): JSONObject {
        val json = defaultConfig()
        for (key in source.keys()) json.put(key, source.get(key))
        fun clampInt(key: String, low: Int, high: Int) {
            val value = json.optInt(key, low)
            if (strict && value !in low..high) throw IllegalArgumentException("$key 超出范围")
            json.put(key, value.coerceIn(low, high))
        }
        clampInt("interval", 15, 86400)
        clampInt("sudoku_interval", 15, 86400)
        clampInt("grade", 0, 6)
        clampInt("streak", 1, 20)
        clampInt("group_size", 1, 20)
        clampInt("pass_percent", 0, 100)
        clampInt("sudoku_hints", 0, 9)
        val term = json.optString("term", "")
        if (term !in listOf("", "上", "下")) throw IllegalArgumentException("学期不合法")
        val mode = json.optString("mode", "single")
        if (mode !in listOf("single", "streak", "group")) throw IllegalArgumentException("模式不合法")
        val type = json.optString("question_type", "bank")
        if (type !in listOf("bank", "sudoku")) throw IllegalArgumentException("题型不合法")
        json.put("question_type", type)
        val size = json.optInt("sudoku_size", 9)
        if (size !in listOf(4, 6, 9)) throw IllegalArgumentException("宫格只能是 4、6、9")
        json.put("sudoku_size", size)
        val level = json.optString("sudoku_level", "medium")
        if (level !in SudokuMeta.LEVELS) throw IllegalArgumentException("难度不合法")
        json.put("sudoku_level", level)
        val levelMode = json.optString("sudoku_level_mode", "fixed")
        if (levelMode !in listOf("fixed", "ratio")) throw IllegalArgumentException("难度方式不合法")
        json.put("sudoku_level_mode", levelMode)
        val defaultRatios = mapOf("entry" to 10, "easy" to 30, "medium" to 40, "hard" to 20)
        val ratioSource = json.optJSONObject("sudoku_ratios")
        val ratios = JSONObject()
        var ratioSum = 0
        for (levelKey in SudokuMeta.LEVELS) {
            val raw = ratioSource?.optInt(levelKey, -1) ?: -1
            val value = (if (raw >= 0) raw else defaultRatios.getValue(levelKey)).coerceIn(0, 100)
            ratios.put(levelKey, value)
            ratioSum += value
        }
        if (levelMode == "ratio" && ratioSum <= 0) {
            throw IllegalArgumentException("难度比例之和需大于 0")
        }
        json.put("sudoku_ratios", ratios)
        json.put("chapters", JSONArray(json.optJSONArray("chapters")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
        } ?: emptyList<String>()))
        val weights = json.optJSONArray("weights")
        val weightList = if (weights != null) {
            (0 until minOf(3, weights.length())).map { weights.optInt(it, 0) }.toMutableList()
        } else {
            mutableListOf(5, 3, 2)
        }
        while (weightList.size < 3) weightList.add(1)
        json.put("weights", JSONArray(weightList.map { it.coerceIn(0, 9) }))
        json.put("windows", JSONArray(json.optJSONArray("windows")?.let { arr ->
            (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
        } ?: emptyList<String>()))
        return json
    }

    // ---------- 统计 ----------
    private fun defaultSudokuStats(): JSONObject = JSONObject().apply {
        put("solved", 0)
        put("best", JSONObject())
    }

    private fun defaultStats(): JSONObject = JSONObject().apply {
        put("total", 0)
        put("correct", 0)
        put("streak", 0)
        put("best_streak", 0)
        put("last_unlock", 0)
        put("days", JSONObject())
        put("sudoku", defaultSudokuStats())
    }

    private fun today(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())

    @Synchronized
    fun recordAnswer(correct: Boolean) {
        stats.put("total", stats.optInt("total") + 1)
        val days = stats.optJSONObject("days") ?: JSONObject().also { stats.put("days", it) }
        val dayKey = today()
        val day = days.optJSONObject(dayKey) ?: JSONObject().apply {
            put("total", 0)
            put("correct", 0)
        }
        day.put("total", day.optInt("total") + 1)
        if (correct) {
            stats.put("correct", stats.optInt("correct") + 1)
            val streak = stats.optInt("streak") + 1
            stats.put("streak", streak)
            stats.put("best_streak", maxOf(stats.optInt("best_streak"), streak))
            stats.put("last_unlock", System.currentTimeMillis() / 1000)
            day.put("correct", day.optInt("correct") + 1)
        } else {
            stats.put("streak", 0)
        }
        days.put(dayKey, day)
        saveJson(statsFile, stats)
    }

    @Synchronized
    fun recordSudoku(size: Int, level: String, elapsedSec: Int) {
        val sudoku = stats.optJSONObject("sudoku") ?: defaultSudokuStats().also { stats.put("sudoku", it) }
        sudoku.put("solved", sudoku.optInt("solved") + 1)
        val best = sudoku.optJSONObject("best") ?: JSONObject().also { sudoku.put("best", it) }
        val key = "${size}x$size-$level"
        val previous = best.optInt(key, -1)
        if (previous < 0 || elapsedSec < previous) best.put(key, elapsedSec)
        saveJson(statsFile, stats)
    }

    @Synchronized
    fun statsSnapshot(): JSONObject {
        val days = stats.optJSONObject("days") ?: JSONObject()
        val keys = days.keys().asSequence().sorted().toList().takeLast(14)
        val dayArray = JSONArray()
        for (key in keys) {
            val day = days.optJSONObject(key) ?: continue
            dayArray.put(JSONObject().apply {
                put("date", key)
                put("total", day.optInt("total"))
                put("correct", day.optInt("correct"))
            })
        }
        return JSONObject().apply {
            put("ok", true)
            put("total", stats.optInt("total"))
            put("correct", stats.optInt("correct"))
            put("best_streak", stats.optInt("best_streak"))
            put("days", dayArray)
            put("wrong_count", wrong.length())
        }
    }

    @Synchronized
    fun statsObject(): JSONObject = JSONObject(stats.toString())

    fun todayStats(): JSONObject {
        val days = stats.optJSONObject("days") ?: return JSONObject().put("total", 0).put("correct", 0)
        return days.optJSONObject(today()) ?: JSONObject().put("total", 0).put("correct", 0)
    }

    fun bestStreak(): Int = stats.optInt("best_streak")
    fun lastUnlock(): Long = stats.optLong("last_unlock")

    // ---------- 错题本 ----------
    @Synchronized
    fun addWrong(question: Question) {
        var entry: JSONObject? = null
        for (index in 0 until wrong.length()) {
            val item = wrong.optJSONObject(index) ?: continue
            if (item.optString("id") == question.id) {
                entry = item
                break
            }
        }
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date())
        if (entry == null) {
            entry = JSONObject().apply {
                put("id", question.id)
                put("grade", question.grade)
                put("subject", question.subject)
                put("text", question.text)
                put("options", JSONArray(question.options))
                put("answer_index", question.answerIndex)
                put("explain", question.explain)
                put("count", 0)
                put("review_streak", 0)
            }
            wrong.put(entry)
        }
        entry.put("count", entry.optInt("count") + 1)
        entry.put("review_streak", 0)
        entry.put("last", now)
        while (wrong.length() > 300) {
            val trimmed = JSONArray()
            for (index in 0 until wrong.length() - 1) trimmed.put(wrong.get(index))
            wrong = trimmed
        }
        saveJson(wrongFile, wrong)
    }

    @Synchronized
    fun wrongCount(): Int = wrong.length()

    @Synchronized
    fun wrongList(limit: Int): JSONObject {
        val items = JSONArray()
        for (index in 0 until minOf(limit, wrong.length())) items.put(wrong.get(index))
        return JSONObject().put("ok", true).put("count", wrong.length()).put("items", items)
    }

    @Synchronized
    fun clearWrong() {
        wrong = JSONArray()
        saveJson(wrongFile, wrong)
    }

    @Synchronized
    fun wrongQuestions(limit: Int): List<Question> {
        val result = mutableListOf<Question>()
        for (index in 0 until minOf(limit, wrong.length())) {
            val item = wrong.optJSONObject(index) ?: continue
            result.add(Question.fromJson(item))
        }
        return result
    }

    // ---------- 家长密码 ----------
    fun pinSet(): Boolean = config.optString("pin_hash").isNotEmpty()

    fun checkPin(pin: String): Boolean {
        val stored = config.optString("pin_hash")
        return stored.isEmpty() || pinHash(pin) == stored
    }

    private fun pinHash(pin: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(pin.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    // ---------- 文件 ----------
    private fun readJsonObject(file: File): JSONObject? = try {
        if (file.exists()) JSONObject(file.readText(Charsets.UTF_8)) else null
    } catch (_: Throwable) {
        null
    }

    private fun readJsonArray(file: File): JSONArray? = try {
        if (file.exists()) JSONArray(file.readText(Charsets.UTF_8)) else null
    } catch (_: Throwable) {
        null
    }

    private fun saveJson(file: File, data: Any) {
        try {
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(data.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(data.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }
}
