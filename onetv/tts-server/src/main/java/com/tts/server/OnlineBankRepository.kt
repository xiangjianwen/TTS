package com.tts.server

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * 在线题库：WebDAV 上的 online_bank.txt。
 * 与 Windows 端格式一致，下载后缓存到本地，断网仍可出题。
 */
class OnlineBankRepository(
    private val context: Context,
    private val bank: BankRepository
) {

    companion object {
        private const val REMOTE_URL =
            "https://your-webdav.example.com/dav/TtsServer/online_bank.txt"
        private const val DAV_USER = ""
        private const val DAV_PASSWORD = ""
        private const val ONLINE_PREFIX = "online:"
        private val SUBJECTS = listOf("数学", "语文", "英语")
        private val TERMS = listOf("上", "下")
        private val GRADE_NAMES = mapOf(
            1 to "一年级", 2 to "二年级", 3 to "三年级",
            4 to "四年级", 5 to "五年级", 6 to "六年级"
        )
        private const val HEADER = """# TTS 在线题库（坚果云）
# 一行一题，用竖线 | 分隔 12 列；以 # 开头的行是注释，会被忽略
# 列：年级|学期|学科|单元|知识点|题目|A|B|C|D|正确答案|解析
# 年级填 1-6；学期填 上 或 下；学科填 数学/语文/英语
# 正确答案可写 A/B/C/D 或 1/2/3/4；解析可以留空
"""
    }

    private val cacheFile = File(context.filesDir, "online_bank.txt")

    @Volatile
    private var items: List<Question> = emptyList()

    @Volatile
    private var errors: List<JSONObject> = emptyList()

    @Volatile
    private var text: String = ""

    @Volatile
    var lastSync: Long = 0L
        private set

    @Volatile
    var lastError: String = ""
        private set

    @Volatile
    private var autoThread: Thread? = null

    @Volatile
    private var autoRunning = false

    val count: Int get() = items.size

    @Synchronized
    fun loadCache() {
        try {
            if (!cacheFile.exists()) return
            applyText(cacheFile.readText(Charsets.UTF_8))
        } catch (e: Throwable) {
            lastError = "读取在线题库缓存失败：${e.message}"
        }
    }

    /** 首次启动缓存为空时后台拉取。 */
    fun preloadAsync() {
        if (count > 0) return
        Thread({ refresh(30000) }, "online-bank-preload").apply {
            isDaemon = true
            start()
        }
    }

    /** 下载并解析，成功返回 true。 */
    @Synchronized
    fun refresh(timeoutMs: Int = 20000): Boolean {
        return try {
            val raw = fetchText(timeoutMs)
            if (raw == null) return false
            writeCache(raw)
            applyText(raw)
            lastSync = System.currentTimeMillis()
            lastError = ""
            true
        } catch (e: Throwable) {
            lastError = friendlyError(e)
            false
        }
    }

    /**
     * 保存单题：index 有效则替换，否则追加。成功后回传坚果云并刷新内存。
     */
    @Synchronized
    fun saveItem(payload: JSONObject): JSONObject {
        val draft = try {
            normalizeItem(payload)
        } catch (e: IllegalArgumentException) {
            return JSONObject().put("ok", false).put("error", e.message ?: "题目不合法")
        }
        val list = items.toMutableList()
        val index = payload.optInt("index", -1)
        if (index in list.indices) {
            list[index] = draft.copy(id = ONLINE_PREFIX + index)
        } else {
            list.add(draft.copy(id = ONLINE_PREFIX + list.size))
        }
        val newText = serialize(list)
        return if (push(newText)) {
            writeCache(newText)
            applyText(newText)
            lastSync = System.currentTimeMillis()
            lastError = ""
            JSONObject().put("ok", true).put("index", if (index in items.indices) index else list.lastIndex)
                .put("total", items.size)
        } else {
            JSONObject().put("ok", false).put("error", lastError.ifBlank { "保存到坚果云失败" })
        }
    }

    @Synchronized
    fun deleteItem(index: Int): JSONObject {
        if (index !in items.indices) {
            return JSONObject().put("ok", false).put("error", "题目不存在，请刷新后重试")
        }
        val list = items.toMutableList().apply { removeAt(index) }
        val newText = serialize(list)
        return if (push(newText)) {
            writeCache(newText)
            applyText(newText)
            lastSync = System.currentTimeMillis()
            lastError = ""
            JSONObject().put("ok", true).put("total", items.size)
        } else {
            JSONObject().put("ok", false).put("error", lastError.ifBlank { "删除失败" })
        }
    }

    /** 整份保存或批量追加原文，保存前逐行校验。 */
    @Synchronized
    fun saveText(raw: String, append: Boolean): JSONObject {
        var value = raw.replace("\r\n", "\n").replace("\r", "\n")
        val parsed = parse(value)
        if (parsed.second.isNotEmpty()) {
            val first = parsed.second.first()
            return JSONObject().put("ok", false)
                .put("error", "第 ${first.optInt("line")} 行：${first.optString("error")}")
                .put("errors", JSONArray(parsed.second))
        }
        if (parsed.first.isEmpty()) {
            return JSONObject().put("ok", false)
                .put("error", "没有解析到题目（空行和 # 注释会被忽略）")
                .put("errors", JSONArray())
        }
        if (append) {
            val existing = text.trimEnd('\n')
            value = (if (existing.isNotEmpty()) "$existing\n" else "") + value.trim('\n') + "\n"
            val merged = parse(value)
            if (merged.second.isNotEmpty()) {
                return JSONObject().put("ok", false)
                    .put("error", "与现有题库合并后格式错误")
                    .put("errors", JSONArray(merged.second))
            }
        }
        return if (push(value)) {
            writeCache(value)
            applyText(value)
            lastSync = System.currentTimeMillis()
            lastError = ""
            JSONObject().put("ok", true).put("total", items.size).put("errors", JSONArray())
        } else {
            JSONObject().put("ok", false).put("error", lastError.ifBlank { "保存失败" })
                .put("errors", JSONArray())
        }
    }

    fun response(refreshed: Boolean): JSONObject {
        val arr = JSONArray()
        for ((index, q) in items.withIndex()) {
            val json = q.toJson().put("index", index).put("line", 0)
            arr.put(json)
        }
        return JSONObject()
            .put("ok", if (refreshed) lastError.isEmpty() else true)
            .put("items", arr)
            .put("errors", JSONArray(errors))
            .put("total", items.size)
            .put("text", text)
            .put("last_sync", lastSync / 1000)
            .put("error", lastError)
    }

    fun startAutoRefresh(intervalMs: Long = 6 * 60 * 60 * 1000L) {
        if (autoRunning) return
        autoRunning = true
        autoThread = Thread({
            while (autoRunning) {
                try {
                    Thread.sleep(intervalMs)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                if (autoRunning) refresh(30000)
            }
        }, "online-bank-auto").apply {
            isDaemon = true
            start()
        }
    }

    fun stopAutoRefresh() {
        autoRunning = false
        autoThread?.interrupt()
        autoThread = null
    }

    // ---------- 内部实现 ----------

    private fun applyText(raw: String) {
        val parsed = parse(raw)
        items = parsed.first
        errors = parsed.second
        text = raw
        bank.setOnlineQuestions(items)
    }

    private fun parse(raw: String): Pair<List<Question>, List<JSONObject>> {
        val result = mutableListOf<Question>()
        val problems = mutableListOf<JSONObject>()
        val lines = raw.replace("\r\n", "\n").replace("\r", "\n").split("\n")
        for ((index, rawLine) in lines.withIndex()) {
            val line = rawLine.trim().trimStart('\uFEFF')
            if (line.isEmpty() || line.startsWith("#")) continue
            val lineno = index + 1
            val parts = line.split("|").map { it.trim() }
            if (parts.size != 12) {
                problems.add(
                    JSONObject().put("line", lineno)
                        .put("error", "应为 12 列，当前 ${parts.size} 列（字段内的竖线请改成 ／）")
                )
                continue
            }
            val grade = parts[0].toIntOrNull()
            if (grade == null) {
                problems.add(JSONObject().put("line", lineno).put("error", "年级不是数字：${parts[0]}"))
                continue
            }
            if (grade !in 1..6) {
                problems.add(JSONObject().put("line", lineno).put("error", "年级必须是 1-6"))
                continue
            }
            val term = parts[1]
            if (term !in TERMS) {
                problems.add(JSONObject().put("line", lineno).put("error", "学期必须是 上 或 下"))
                continue
            }
            val subject = parts[2]
            if (subject !in SUBJECTS) {
                problems.add(JSONObject().put("line", lineno).put("error", "学科必须是 数学/语文/英语"))
                continue
            }
            val questionText = parts[5]
            if (questionText.isEmpty()) {
                problems.add(JSONObject().put("line", lineno).put("error", "题目内容为空"))
                continue
            }
            val options = parts.subList(6, 10)
            if (options.any { it.isEmpty() }) {
                problems.add(JSONObject().put("line", lineno).put("error", "四个选项不能为空"))
                continue
            }
            val answer = parseAnswer(parts[10])
            if (answer == null) {
                problems.add(JSONObject().put("line", lineno).put("error", "正确答案必须是 A-D 或 1-4"))
                continue
            }
            val position = result.size
            result.add(
                Question(
                    id = ONLINE_PREFIX + position,
                    source = "online",
                    grade = grade,
                    gradeLabel = GRADE_NAMES[grade] ?: "",
                    term = term,
                    subject = subject,
                    chapter = parts[3],
                    topic = parts[4],
                    text = questionText,
                    options = options,
                    answerIndex = answer,
                    explain = parts[11]
                )
            )
        }
        return Pair(result, problems)
    }

    private fun parseAnswer(value: String): Int? {
        val text = value.trim().uppercase(Locale.ROOT)
        if (text in listOf("A", "B", "C", "D")) return "ABCD".indexOf(text)
        if (text in listOf("1", "2", "3", "4")) return text.toInt() - 1
        return null
    }

    private fun serialize(list: List<Question>): String {
        val builder = StringBuilder(HEADER)
        for (q in list) {
            val options = q.options + List((4 - q.options.size).coerceAtLeast(0)) { "" }
            builder.append(
                listOf(
                    q.grade.toString(), clean(q.term), clean(q.subject), clean(q.chapter),
                    clean(q.topic), clean(q.text), clean(options[0]), clean(options[1]),
                    clean(options[2]), clean(options[3]), "ABCD"[q.answerIndex.coerceIn(0, 3)],
                    clean(q.explain)
                ).joinToString("|")
            ).append('\n')
        }
        return builder.toString()
    }

    private fun normalizeItem(payload: JSONObject): Question {
        val grade = payload.optInt("grade", 0)
        require(grade in 1..6) { "年级必须是 1-6" }
        val term = payload.optString("term").trim()
        require(term in TERMS) { "学期必须是 上 或 下" }
        val subject = payload.optString("subject").trim()
        require(subject in SUBJECTS) { "学科必须是 数学/语文/英语" }
        val questionText = clean(payload.optString("text"))
        require(questionText.isNotEmpty()) { "题目内容不能为空" }
        val optionsJson = payload.optJSONArray("options") ?: throw IllegalArgumentException("需要 4 个选项")
        require(optionsJson.length() == 4) { "需要 4 个选项" }
        val options = (0 until 4).map { clean(optionsJson.optString(it)) }
        require(options.all { it.isNotEmpty() }) { "选项不能为空" }
        val answer = payload.optInt("answer_index", -1)
        require(answer in 0..3) { "正确答案必须是 1-4" }
        return Question(
            id = "",
            source = "online",
            grade = grade,
            gradeLabel = GRADE_NAMES[grade] ?: "",
            term = term,
            subject = subject,
            chapter = clean(payload.optString("chapter")).take(80),
            topic = clean(payload.optString("topic")).take(80),
            text = questionText,
            options = options,
            answerIndex = answer,
            explain = clean(payload.optString("explain")).take(500)
        )
    }

    private fun clean(value: String): String =
        value.replace("\r", " ").replace("\n", " ").replace("|", "／").trim()

    private fun fetchText(timeoutMs: Int): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = URL(REMOTE_URL).openConnection() as HttpURLConnection
            connection.requestMethod = "GET"
            connection.connectTimeout = 8000
            connection.readTimeout = timeoutMs
            connection.setRequestProperty("Authorization", authHeader())
            connection.setRequestProperty("User-Agent", "TtsServer/bank")
            val code = connection.responseCode
            if (code == 404) {
                // 文件还没建，视为空题库
                return ""
            }
            if (code !in 200..299) {
                lastError = "下载在线题库失败：HTTP $code"
                return null
            }
            connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } catch (e: Throwable) {
            lastError = friendlyError(e)
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun push(raw: String): Boolean {
        var connection: HttpURLConnection? = null
        return try {
            connection = URL(REMOTE_URL).openConnection() as HttpURLConnection
            connection.requestMethod = "PUT"
            connection.doOutput = true
            connection.connectTimeout = 8000
            connection.readTimeout = 25000
            connection.setRequestProperty("Authorization", authHeader())
            connection.setRequestProperty("User-Agent", "TtsServer/bank")
            connection.setRequestProperty("Content-Type", "text/plain; charset=utf-8")
            connection.outputStream.use { it.write(raw.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code !in 200..299) {
                lastError = "上传在线题库失败：HTTP $code"
                return false
            }
            true
        } catch (e: Throwable) {
            lastError = friendlyError(e)
            false
        } finally {
            connection?.disconnect()
        }
    }

    private fun authHeader(): String {
        val token = Base64.encodeToString(
            "$DAV_USER:$DAV_PASSWORD".toByteArray(Charsets.UTF_8), Base64.NO_WRAP
        )
        return "Basic $token"
    }

    private fun friendlyError(e: Throwable): String {
        val message = e.message ?: e.javaClass.simpleName
        return "在线题库网络错误：$message"
    }

    private fun writeCache(raw: String) {
        try {
            val tmp = File(context.filesDir, "online_bank.txt.tmp")
            tmp.writeText(raw, Charsets.UTF_8)
            if (cacheFile.exists()) cacheFile.delete()
            tmp.renameTo(cacheFile)
        } catch (_: Throwable) {
        }
    }
}
