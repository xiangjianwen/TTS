package com.tts.client

import android.util.Base64
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * 在线题库直连 WebDAV。
 *
 * 手机不经过电脑端服务端，直接读写 TtsServer/online_bank.txt，
 * 这样服务端不在线时也能添加、修改题目。
 */
object OnlineBankStore {

    private const val URL_TEXT = "https://your-webdav.example.com/dav/TtsServer/online_bank.txt"
    private const val USER = ""
    private const val PASSWORD = ""

    private const val HEADER =
        "# TTS 在线题库（坚果云）\n" +
        "# 列：年级|学期|学科|单元|知识点|题目|A|B|C|D|正确答案|解析\n"

    data class Question(
        val grade: Int,
        val term: String,
        val subject: String,
        val chapter: String,
        val topic: String,
        val text: String,
        val options: List<String>,
        val answerIndex: Int,
        val explain: String,
        val line: Int = 0
    )

    data class LineError(val line: Int, val message: String)

    data class ParseResult(val questions: List<Question>, val errors: List<LineError>)

    fun fetchText(timeoutMs: Int = 40000): String {
        val conn = open("GET", timeoutMs)
        try {
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_NOT_FOUND) return ""
            if (code !in 200..299) throw IOException("HTTP $code")
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                .removePrefix("\uFEFF")
        } finally {
            conn.disconnect()
        }
    }

    fun pushText(text: String, timeoutMs: Int = 60000) {
        val body = (if (text.endsWith("\n")) text else "$text\n").toByteArray(Charsets.UTF_8)
        val conn = open("PUT", timeoutMs)
        try {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "text/plain; charset=utf-8")
            conn.setFixedLengthStreamingMode(body.size)
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
        } finally {
            conn.disconnect()
        }
    }

    private fun open(method: String, timeoutMs: Int): HttpURLConnection {
        val conn = URL(URL_TEXT).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 15000
        conn.readTimeout = timeoutMs
        val auth = Base64.encodeToString("$USER:$PASSWORD".toByteArray(), Base64.NO_WRAP)
        conn.setRequestProperty("Authorization", "Basic $auth")
        conn.setRequestProperty("User-Agent", "TtsClient")
        return conn
    }

    /** 与服务端同一套规则逐行解析，错误带行号。 */
    fun parse(text: String): ParseResult {
        val questions = mutableListOf<Question>()
        val errors = mutableListOf<LineError>()
        text.replace("\r\n", "\n").split("\n").forEachIndexed { index, raw ->
            val line = raw.trim().removePrefix("\uFEFF")
            if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
            val lineNo = index + 1
            fun fail(message: String) {
                errors.add(LineError(lineNo, message))
            }

            val parts = line.split("|").map { it.trim() }
            if (parts.size != 12) {
                fail("应为 12 列，当前 ${parts.size} 列（字段内的竖线请改成 ／）")
                return@forEachIndexed
            }
            val grade = parts[0].toIntOrNull()
            if (grade == null || grade !in 1..6) {
                fail("年级必须是 1-6")
                return@forEachIndexed
            }
            if (parts[1] != "上" && parts[1] != "下") {
                fail("学期必须是 上 或 下")
                return@forEachIndexed
            }
            if (parts[2] != "数学" && parts[2] != "语文" && parts[2] != "英语") {
                fail("学科必须是 数学/语文/英语")
                return@forEachIndexed
            }
            if (parts[5].isEmpty()) {
                fail("题目内容不能为空")
                return@forEachIndexed
            }
            val options = parts.subList(6, 10)
            if (options.any { it.isEmpty() }) {
                fail("四个选项不能为空")
                return@forEachIndexed
            }
            val answerIndex = when (parts[10].uppercase()) {
                "A", "1" -> 0
                "B", "2" -> 1
                "C", "3" -> 2
                "D", "4" -> 3
                else -> {
                    fail("正确答案必须是 A-D 或 1-4")
                    return@forEachIndexed
                }
            }
            questions.add(
                Question(
                    grade = grade,
                    term = parts[1],
                    subject = parts[2],
                    chapter = parts[3],
                    topic = parts[4],
                    text = parts[5],
                    options = options,
                    answerIndex = answerIndex,
                    explain = parts[11],
                    line = lineNo
                )
            )
        }
        return ParseResult(questions, errors)
    }

    /** 把一道题格式化成一行；字段里的竖线和换行会替换掉，避免破坏列结构。 */
    fun formatLine(question: Question): String {
        fun clean(value: String): String =
            value.replace("|", "／").replace("\r", "").replace("\n", " ").trim()

        return listOf(
            question.grade.toString(),
            clean(question.term),
            clean(question.subject),
            clean(question.chapter),
            clean(question.topic),
            clean(question.text),
            clean(question.options[0]),
            clean(question.options[1]),
            clean(question.options[2]),
            clean(question.options[3]),
            "ABCD"[question.answerIndex.coerceIn(0, 3)].toString(),
            clean(question.explain)
        ).joinToString("|")
    }

    /** 替换指定行，保留文件里其它内容和注释。 */
    fun replaceLine(text: String, lineNo: Int, question: Question): String {
        val lines = text.replace("\r\n", "\n").split("\n").toMutableList()
        if (lineNo - 1 !in lines.indices) return text
        lines[lineNo - 1] = formatLine(question)
        return lines.joinToString("\n")
    }

    /** 删除指定行，保留其它内容和注释。 */
    fun removeLine(text: String, lineNo: Int): String {
        val lines = text.replace("\r\n", "\n").split("\n").toMutableList()
        if (lineNo - 1 !in lines.indices) return text
        lines.removeAt(lineNo - 1)
        return lines.joinToString("\n")
    }

    /** 追加一段文本到题库末尾。 */
    fun appendText(existing: String, block: String): String {
        val head = existing.replace("\r\n", "\n").trimEnd('\n')
        val tail = block.replace("\r\n", "\n").trim('\n')
        return when {
            head.isEmpty() -> HEADER + tail + "\n"
            tail.isEmpty() -> head + "\n"
            else -> head + "\n" + tail + "\n"
        }
    }
}
