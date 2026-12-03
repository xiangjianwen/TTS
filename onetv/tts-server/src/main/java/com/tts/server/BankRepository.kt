package com.tts.server

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Random

/** 题库中的一道题。 */
data class Question(
    val id: String,
    val source: String,
    val grade: Int,
    val gradeLabel: String,
    val term: String,
    val subject: String,
    val chapter: String,
    val topic: String,
    val text: String,
    val options: List<String>,
    val answerIndex: Int,
    val explain: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("source", source)
        put("grade", grade)
        put("grade_label", gradeLabel)
        put("term", term)
        put("subject", subject)
        put("chapter", chapter)
        put("topic", topic)
        put("text", text)
        put("options", JSONArray(options))
        put("answer_index", answerIndex)
        put("explain", explain)
    }

    companion object {
        fun fromJson(json: JSONObject): Question {
            val options = json.optJSONArray("options")?.let { arr ->
                (0 until arr.length()).map { arr.optString(it, "") }
            } ?: listOf("", "", "", "")
            return Question(
                id = json.optString("id"),
                source = json.optString("source", "builtin"),
                grade = json.optInt("grade", 0),
                gradeLabel = json.optString("grade_label", ""),
                term = json.optString("term", ""),
                subject = json.optString("subject", ""),
                chapter = json.optString("chapter", ""),
                topic = json.optString("topic", ""),
                text = json.optString("text", ""),
                options = options,
                answerIndex = json.optInt("answer_index", 0).coerceIn(0, 3),
                explain = json.optString("explain", "")
            )
        }
    }
}

/**
 * 题库仓库：assets 内置题库（只读）+ 用户题库（可写）+ 删除标记。
 * 数据格式与 Windows 端 quiz.db / quiz_user.db 保持一致。
 */
class BankRepository(private val context: Context) {

    companion object {
        private val SUBJECTS = listOf("数学", "语文", "英语")
        private val TERMS = listOf("上", "下")
        private const val CUSTOM_PREFIX = "custom:"
        private val GRADE_NAMES = mapOf(
            1 to "一年级", 2 to "二年级", 3 to "三年级",
            4 to "四年级", 5 to "五年级", 6 to "六年级", 0 to "不限年级"
        )
    }

    private var builtin: SQLiteDatabase? = null
    private var user: SQLiteDatabase? = null
    private var online: List<Question> = emptyList()
    private var deleted: MutableSet<String> = mutableSetOf()
    private var version = ""
    private var updated = ""
    private val rng = Random()
    var lastError = ""

    @Synchronized
    fun open() {
        if (builtin != null) return
        try {
            val dbFile = File(context.filesDir, "quiz.db")
            if (!dbFile.exists()) {
                context.assets.open("quiz.db").use { input ->
                    dbFile.outputStream().use { output -> input.copyTo(output) }
                }
            }
            builtin = SQLiteDatabase.openDatabase(
                dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY
            )
            builtin?.rawQuery("SELECT k, v FROM meta", null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    when (cursor.getString(0)) {
                        "version" -> version = cursor.getString(1)
                        "updatedAt" -> updated = cursor.getString(1)
                    }
                }
            }
            val userDb = SQLiteDatabase.openOrCreateDatabase(
                File(context.filesDir, "quiz_user.db"), null
            )
            userDb.execSQL(
                """CREATE TABLE IF NOT EXISTS custom_questions (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    grade INTEGER NOT NULL,
                    grade_label TEXT DEFAULT '',
                    term TEXT NOT NULL DEFAULT '上',
                    subject TEXT NOT NULL DEFAULT '数学',
                    chapter TEXT DEFAULT '',
                    topic TEXT DEFAULT '',
                    text TEXT NOT NULL,
                    opt_a TEXT NOT NULL,
                    opt_b TEXT NOT NULL,
                    opt_c TEXT NOT NULL,
                    opt_d TEXT NOT NULL,
                    answer_index INTEGER NOT NULL DEFAULT 0,
                    explain TEXT DEFAULT '',
                    created_at TEXT DEFAULT ''
                )"""
            )
            userDb.execSQL(
                """CREATE TABLE IF NOT EXISTS deleted_questions (
                    qid TEXT PRIMARY KEY,
                    deleted_at TEXT DEFAULT ''
                )"""
            )
            user = userDb
            reloadDeleted()
            lastError = ""
        } catch (e: Throwable) {
            lastError = "题库加载失败：${e.message}"
            close()
        }
    }

    @Synchronized
    fun close() {
        try { builtin?.close() } catch (_: Throwable) {}
        try { user?.close() } catch (_: Throwable) {}
        builtin = null
        user = null
    }

    private fun reloadDeleted() {
        val set = mutableSetOf<String>()
        user?.rawQuery("SELECT qid FROM deleted_questions", null)?.use { cursor ->
            while (cursor.moveToNext()) set.add(cursor.getString(0))
        }
        deleted = set
    }

    private fun where(grade: Int, term: String, chapters: List<String>): Pair<String, MutableList<String>> {
        val clauses = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (grade != 0) {
            clauses.add("grade=?")
            args.add(grade.toString())
        }
        if (term.isNotEmpty()) {
            clauses.add("term=?")
            args.add(term)
        }
        if (chapters.isNotEmpty()) {
            clauses.add("chapter IN (${chapters.joinToString(",") { "?" }})")
            args.addAll(chapters)
        }
        return Pair(if (clauses.isEmpty()) "1=1" else clauses.joinToString(" AND "), args)
    }

    private fun notDeletedSql(alias: String = ""): Pair<String, List<String>> {
        if (deleted.isEmpty()) return Pair("1=1", emptyList())
        val prefix = if (alias.isEmpty()) "" else "$alias."
        val placeholders = deleted.joinToString(",") { "?" }
        return Pair("${prefix}id NOT IN ($placeholders)", deleted.toList())
    }

    @Synchronized
    fun setOnlineQuestions(items: List<Question>) {
        online = items
    }

    @Synchronized
    fun onlineCount(): Int = online.size

    private fun onlineMatches(
        grade: Int, term: String, subject: String, chapters: List<String>,
        exclude: Set<String> = emptySet(), keyword: String = ""
    ): List<Question> {
        val like = keyword.trim()
        return online.filter { q ->
            (grade == 0 || q.grade == grade) &&
                (term.isEmpty() || q.term == term) &&
                (subject.isEmpty() || q.subject == subject) &&
                (chapters.isEmpty() || q.chapter in chapters) &&
                q.id !in exclude &&
                (like.isEmpty() || q.text.contains(like, true) ||
                    q.chapter.contains(like, true) || q.topic.contains(like, true))
        }
    }

    @Synchronized
    fun totalCount(): Int {
        var total = online.size
        builtin?.rawQuery("SELECT COUNT(*) FROM questions", null)?.use { if (it.moveToFirst()) total += it.getInt(0) }
        user?.rawQuery("SELECT COUNT(*) FROM custom_questions", null)?.use { if (it.moveToFirst()) total += it.getInt(0) }
        return (total - deleted.size).coerceAtLeast(0)
    }

    @Synchronized
    fun info(grade: Int, term: String): JSONObject {
        val result = JSONObject()
        result.put("total", 0)
        result.put("version", version)
        result.put("updated", updated)
        val subjects = JSONObject()
        val b = builtin
        var total = 0
        if (b != null) {
            val (whereSql, args) = where(grade, term, emptyList())
            val (delSql, delArgs) = notDeletedSql()
            val sql = "SELECT subject, COUNT(*) FROM questions WHERE $whereSql AND $delSql GROUP BY subject"
            b.rawQuery(sql, (args + delArgs).toTypedArray())?.use { cursor ->
                while (cursor.moveToNext()) {
                    val count = cursor.getInt(1)
                    subjects.put(cursor.getString(0), count)
                    total += count
                }
            }
            // 用户题库
            val (userWhere, userArgs) = where(grade, term, emptyList())
            user?.rawQuery(
                "SELECT subject, COUNT(*) FROM custom_questions WHERE $userWhere GROUP BY subject",
                userArgs.toTypedArray()
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val subject = cursor.getString(0)
                    val count = cursor.getInt(1)
                    subjects.put(subject, subjects.optInt(subject, 0) + count)
                    total += count
                }
            }
        }
        // 在线题库
        var onlineTotal = 0
        for (q in onlineMatches(grade, term, "", emptyList())) {
            subjects.put(q.subject, subjects.optInt(q.subject, 0) + 1)
            onlineTotal++
            total++
        }
        result.put("total", total)
        result.put("grade", grade)
        result.put("grade_name", GRADE_NAMES[grade] ?: "三年级")
        result.put("term", term)
        result.put("subjects", subjects)
        result.put("custom", customCount(grade, term))
        result.put("online", onlineTotal)
        return result
    }

    private fun customCount(grade: Int, term: String): Int {
        val (whereSql, args) = where(grade, term, emptyList())
        var count = 0
        user?.rawQuery(
            "SELECT COUNT(*) FROM custom_questions WHERE $whereSql", args.toTypedArray()
        )?.use { if (it.moveToFirst()) count = it.getInt(0) }
        return count
    }

    @Synchronized
    fun units(grade: Int, term: String, subject: String): JSONArray {
        val counts = LinkedHashMap<String, Int>()
        val b = builtin
        if (b != null) {
            val (whereSql, args) = where(grade, term, emptyList())
            val (delSql, delArgs) = notDeletedSql()
            val clauses = mutableListOf(whereSql, delSql, "chapter IS NOT NULL", "chapter<>''")
            val params = (args + delArgs).toMutableList()
            if (subject.isNotEmpty()) {
                clauses.add("subject=?")
                params.add(subject)
            }
            b.rawQuery(
                "SELECT chapter, COUNT(*) FROM questions WHERE ${clauses.joinToString(" AND ")} GROUP BY chapter",
                params.toTypedArray()
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    counts[cursor.getString(0)] = cursor.getInt(1)
                }
            }
        }
        val (userWhere, userArgs) = where(grade, term, emptyList())
        val userClauses = mutableListOf(userWhere, "chapter IS NOT NULL", "chapter<>''")
        val userParams = userArgs.toMutableList()
        if (subject.isNotEmpty()) {
            userClauses.add("subject=?")
            userParams.add(subject)
        }
        user?.rawQuery(
            "SELECT chapter, COUNT(*) FROM custom_questions WHERE ${userClauses.joinToString(" AND ")} GROUP BY chapter",
            userParams.toTypedArray()
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val chapter = cursor.getString(0)
                counts[chapter] = counts.getOrDefault(chapter, 0) + cursor.getInt(1)
            }
        }
        // 在线题库按单元计数
        for (q in onlineMatches(grade, term, subject, emptyList())) {
            if (q.chapter.isNotBlank()) {
                counts[q.chapter] = counts.getOrDefault(q.chapter, 0) + 1
            }
        }
        val items = counts.entries.sortedWith(
            compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key }
        )
        return JSONArray().apply {
            for ((chapter, count) in items) {
                put(JSONObject().put("chapter", chapter).put("count", count))
            }
        }
    }

    /** 按学科配比随机抽一题；优先当前单元，抽不到时自动放宽单元限制。 */
    @Synchronized
    fun pick(grade: Int, term: String, chapters: List<String>, weights: List<Int>, exclude: Set<String>): Question? {
        if (builtin == null && online.isEmpty()) return null
        val usable = mutableListOf<Pair<String, Int>>()
        for ((index, subject) in SUBJECTS.withIndex()) {
            val weight = weights.getOrElse(index) { 1 }
            if (weight <= 0) continue
            if (countSubject(grade, term, chapters, subject, exclude) > 0) {
                usable.add(subject to weight)
            }
        }
        if (usable.isEmpty()) {
            for (subject in SUBJECTS) {
                if (countSubject(grade, term, chapters, subject, exclude) > 0) {
                    usable.add(subject to 1)
                }
            }
        }
        if (usable.isEmpty() && chapters.isNotEmpty()) {
            return pick(grade, term, emptyList(), weights, exclude)
        }
        if (usable.isEmpty()) return null
        val totalWeight = usable.sumOf { it.second }
        var roll = rng.nextInt(totalWeight)
        var subject = usable.last().first
        for ((name, weight) in usable) {
            if (roll < weight) {
                subject = name
                break
            }
            roll -= weight
        }
        return randomRow(grade, term, chapters, subject, exclude)
            ?: randomRow(grade, term, emptyList(), subject, exclude)
    }

    private fun countSubject(grade: Int, term: String, chapters: List<String>, subject: String, exclude: Set<String>): Int {
        val (whereSql, args) = where(grade, term, chapters)
        val (delSql, delArgs) = notDeletedSql()
        val params = (args + listOf(subject) + delArgs + exclude.toList()).toMutableList()
        val excludeSql = if (exclude.isEmpty()) "1=1"
        else "id NOT IN (${exclude.joinToString(",") { "?" }})"
        var count = 0
        builtin?.rawQuery(
            "SELECT COUNT(*) FROM questions WHERE $whereSql AND subject=? AND $delSql AND $excludeSql",
            params.toTypedArray()
        )?.use { if (it.moveToFirst()) count += it.getInt(0) }
        user?.rawQuery(
            "SELECT COUNT(*) FROM custom_questions WHERE $whereSql AND subject=?",
            (args + subject).toTypedArray()
        )?.use { if (it.moveToFirst()) count += it.getInt(0) }
        count += onlineMatches(grade, term, subject, chapters, exclude).size
        return count
    }

    private fun randomRow(grade: Int, term: String, chapters: List<String>, subject: String, exclude: Set<String>): Question? {
        val (whereSql, args) = where(grade, term, chapters)
        val (delSql, delArgs) = notDeletedSql()
        val excludeSql = if (exclude.isEmpty()) "1=1"
        else "id NOT IN (${exclude.joinToString(",") { "?" }})"
        val params = (args + listOf(subject) + delArgs + exclude.toList()).toMutableList()

        var builtinCount = 0
        builtin?.rawQuery(
            "SELECT COUNT(*) FROM questions WHERE $whereSql AND subject=? AND $delSql AND $excludeSql",
            params.toTypedArray()
        )?.use { if (it.moveToFirst()) builtinCount = it.getInt(0) }

        var customCount = 0
        user?.rawQuery(
            "SELECT COUNT(*) FROM custom_questions WHERE $whereSql AND subject=?",
            (args + subject).toTypedArray()
        )?.use { if (it.moveToFirst()) customCount = it.getInt(0) }

        val onlineItems = onlineMatches(grade, term, subject, chapters, exclude)
        val total = builtinCount + customCount + onlineItems.size
        if (total <= 0) return null
        var roll = rng.nextInt(total)
        if (roll < builtinCount) {
            builtin?.rawQuery(
                "SELECT * FROM questions WHERE $whereSql AND subject=? AND $delSql AND $excludeSql ORDER BY RANDOM() LIMIT 1",
                params.toTypedArray()
            )?.use { cursor ->
                if (cursor.moveToFirst()) return rowToQuestion(cursor, "builtin", false)
            }
        } else {
            roll -= builtinCount
            if (roll < customCount) {
                user?.rawQuery(
                    "SELECT * FROM custom_questions WHERE $whereSql AND subject=? ORDER BY RANDOM() LIMIT 1",
                    (args + subject).toTypedArray()
                )?.use { cursor ->
                    if (cursor.moveToFirst()) return rowToQuestion(cursor, "custom", true)
                }
            } else if (onlineItems.isNotEmpty()) {
                return onlineItems[rng.nextInt(onlineItems.size)]
            }
        }
        // 计数与实际查询不一致时兜底，避免抽不到题
        builtin?.rawQuery(
            "SELECT * FROM questions WHERE $whereSql AND subject=? AND $delSql AND $excludeSql ORDER BY RANDOM() LIMIT 1",
            params.toTypedArray()
        )?.use { cursor ->
            if (cursor.moveToFirst()) return rowToQuestion(cursor, "builtin", false)
        }
        user?.rawQuery(
            "SELECT * FROM custom_questions WHERE $whereSql AND subject=? ORDER BY RANDOM() LIMIT 1",
            (args + subject).toTypedArray()
        )?.use { cursor ->
            if (cursor.moveToFirst()) return rowToQuestion(cursor, "custom", true)
        }
        return onlineItems.randomOrNull()
    }

    private fun rowToQuestion(cursor: android.database.Cursor, source: String, custom: Boolean): Question {
        fun text(name: String): String {
            val index = cursor.getColumnIndex(name)
            return if (index >= 0) cursor.getString(index) ?: "" else ""
        }
        fun num(name: String): Int {
            val index = cursor.getColumnIndex(name)
            return if (index >= 0) cursor.getInt(index) else 0
        }
        val rawId = text("id")
        return Question(
            id = if (custom) CUSTOM_PREFIX + rawId else rawId,
            source = source,
            grade = num("grade"),
            gradeLabel = text("grade_label"),
            term = text("term"),
            subject = text("subject"),
            chapter = text("chapter"),
            topic = text("topic"),
            text = text("text"),
            options = listOf(text("opt_a"), text("opt_b"), text("opt_c"), text("opt_d")),
            answerIndex = num("answer_index").coerceIn(0, 3),
            explain = text("explain")
        )
    }

    @Synchronized
    fun findById(id: String): Question? {
        if (id.startsWith("online:")) {
            return online.firstOrNull { it.id == id }
        }
        if (id.startsWith(CUSTOM_PREFIX)) {
            val raw = id.removePrefix(CUSTOM_PREFIX)
            user?.rawQuery("SELECT * FROM custom_questions WHERE id=?", arrayOf(raw))?.use { cursor ->
                if (cursor.moveToFirst()) return rowToQuestion(cursor, "custom", true)
            }
            return null
        }
        builtin?.rawQuery("SELECT * FROM questions WHERE id=?", arrayOf(id))?.use { cursor ->
            if (cursor.moveToFirst()) return rowToQuestion(cursor, "builtin", false)
        }
        return null
    }

    @Synchronized
    fun listQuestions(
        grade: Int, term: String, subject: String, chapters: List<String>,
        keyword: String, limit: Int, offset: Int
    ): JSONObject {
        val safeLimit = limit.coerceIn(1, 200)
        val safeOffset = offset.coerceAtLeast(0)
        val onlineItems = onlineMatches(grade, term, subject, chapters, emptySet(), keyword)
        val customItems = mutableListOf<Question>()
        val builtinItems = mutableListOf<Question>()
        val (whereSql, args) = where(grade, term, chapters)
        val keywordSql = if (keyword.isBlank()) "1=1" else "(text LIKE ? OR chapter LIKE ? OR topic LIKE ?)"
        val keywordArgs = if (keyword.isBlank()) emptyList()
        else { val like = "%$keyword%"; listOf(like, like, like) }

        var customTotal = 0
        user?.rawQuery(
            "SELECT COUNT(*) FROM custom_questions WHERE $whereSql AND $keywordSql",
            (args + keywordArgs).toTypedArray()
        )?.use { if (it.moveToFirst()) customTotal = it.getInt(0) }

        val (delSql, delArgs) = notDeletedSql()
        var builtinTotal = 0
        builtin?.rawQuery(
            "SELECT COUNT(*) FROM questions WHERE $whereSql AND $keywordSql AND $delSql",
            (args + keywordArgs + delArgs).toTypedArray()
        )?.use { if (it.moveToFirst()) builtinTotal = it.getInt(0) }

        val total = onlineItems.size + customTotal + builtinTotal
        var remaining = safeLimit
        val page = mutableListOf<Question>()
        if (remaining > 0 && safeOffset < onlineItems.size) {
            val slice = onlineItems.drop(safeOffset).take(remaining)
            page.addAll(slice)
            remaining -= slice.size
        }
        if (remaining > 0) {
            val customOffset = (safeOffset - onlineItems.size).coerceAtLeast(0)
            user?.rawQuery(
                "SELECT * FROM custom_questions WHERE $whereSql AND $keywordSql ORDER BY id DESC LIMIT ? OFFSET ?",
                (args + keywordArgs + listOf(remaining.toString(), customOffset.toString())).toTypedArray()
            )?.use { cursor ->
                while (cursor.moveToNext() && remaining > 0) {
                    customItems.add(rowToQuestion(cursor, "custom", true))
                    remaining--
                }
            }
        }
        if (remaining > 0) {
            val builtinOffset = (safeOffset - onlineItems.size - customTotal).coerceAtLeast(0)
            builtin?.rawQuery(
                "SELECT * FROM questions WHERE $whereSql AND $keywordSql AND $delSql ORDER BY id DESC LIMIT ? OFFSET ?",
                (args + keywordArgs + delArgs + listOf(remaining.toString(), builtinOffset.toString())).toTypedArray()
            )?.use { cursor ->
                while (cursor.moveToNext() && remaining > 0) {
                    builtinItems.add(rowToQuestion(cursor, "builtin", false))
                    remaining--
                }
            }
        }
        val items = JSONArray()
        for (item in page + customItems + builtinItems) items.put(item.toJson())
        return JSONObject()
            .put("total", total)
            .put("offset", safeOffset)
            .put("limit", safeLimit)
            .put("items", items)
    }

    @Synchronized
    fun addQuestion(payload: JSONObject): String {
        val grade = payload.optInt("grade", 0)
        require(grade in 1..6) { "年级必须是 1-6" }
        val term = payload.optString("term", "").trim()
        require(term in TERMS) { "学期必须是 上 或 下" }
        val subject = payload.optString("subject", "").trim()
        require(subject in SUBJECTS) { "学科必须是 数学/语文/英语" }
        val text = payload.optString("text", "").trim()
        require(text.isNotEmpty()) { "题目内容不能为空" }
        val optionsJson = payload.optJSONArray("options") ?: throw IllegalArgumentException("需要 4 个选项")
        require(optionsJson.length() == 4) { "需要 4 个选项" }
        val options = (0 until 4).map { optionsJson.optString(it, "").trim() }
        require(options.all { it.isNotEmpty() }) { "选项不能为空" }
        val answer = payload.optInt("answer_index", -1)
        require(answer in 0..3) { "正确答案必须是 1-4" }
        val db = user ?: throw IllegalStateException("用户题库不可用")
        val chapter = payload.optString("chapter", "").trim().take(80)
        val topic = payload.optString("topic", "").trim().take(80)
        val explain = payload.optString("explain", "").trim().take(500)
        val now = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault())
            .format(java.util.Date())
        val values = android.content.ContentValues().apply {
            put("grade", grade)
            put("grade_label", GRADE_NAMES[grade] ?: "")
            put("term", term)
            put("subject", subject)
            put("chapter", chapter)
            put("topic", topic)
            put("text", text)
            put("opt_a", options[0])
            put("opt_b", options[1])
            put("opt_c", options[2])
            put("opt_d", options[3])
            put("answer_index", answer)
            put("explain", explain)
            put("created_at", now)
        }
        val id = db.insert("custom_questions", null, values)
        require(id > 0) { "保存题目失败" }
        return CUSTOM_PREFIX + id
    }

    @Synchronized
    fun deleteQuestion(id: String, source: String): Boolean {
        require(id.isNotBlank()) { "缺少题目 ID" }
        val db = user ?: throw IllegalStateException("用户题库不可用")
        if (source == "custom" || id.startsWith(CUSTOM_PREFIX)) {
            val raw = id.removePrefix(CUSTOM_PREFIX)
            val deletedCount = db.delete("custom_questions", "id=?", arrayOf(raw))
            require(deletedCount > 0) { "自定义题目不存在" }
        } else {
            val values = android.content.ContentValues().apply {
                put("qid", id)
                put("deleted_at", java.text.SimpleDateFormat(
                    "yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault()
                ).format(java.util.Date()))
            }
            db.insertWithOnConflict("deleted_questions", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            reloadDeleted()
        }
        return true
    }

    @Synchronized
    fun deleteAllCustom(): Int {
        val db = user ?: return 0
        val count = db.delete("custom_questions", null, null)
        return count
    }
}
