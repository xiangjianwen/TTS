package com.tts.server

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 每日使用时长限制：
 * - 仅统计"屏幕点亮、非休息弹窗、非答题"的时间；
 * - 达到额度后全屏锁定，直到次日 0 点或手机端加时/重置；
 * - 状态持久化到 usage.json，重启后恢复。
 */
class UsageManager(private val context: Context) {

    companion object {
        @Volatile
        var instance: UsageManager? = null
            private set

        private const val FILE = "usage.json"
        private const val DEFAULT_TEXT = "今天的使用时间已用完，请休息。"
        private const val TICK_MS = 1000L
        private const val SAVE_EVERY_MS = 30_000L
        private const val HISTORY_KEEP = 30

        // 与电脑端共用的云端同步文件（WebDAV）
        private const val SYNC_SELF_URL =
            "https://your-webdav.example.com/dav/TtsServer/usage_tv.json"
        private const val SYNC_PEER_URL =
            "https://your-webdav.example.com/dav/TtsServer/usage_pc.json"
        // 同步账号请通过本地配置或构建参数注入，勿提交真实凭据
        private const val SYNC_USER = ""
        private const val SYNC_PASSWORD = ""
        private const val SYNC_INTERVAL_MS = 20_000L
    }

    private val file = File(context.filesDir, FILE)
    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val state = JSONObject()
        .put("enabled", false)
        .put("limit_minutes", 120)
        .put("text", DEFAULT_TEXT)
        .put("days", JSONArray())
        .put("allow_quiz", false)
        .put("date", "")
        .put("used_seconds", 0)
        .put("extra_seconds", 0)
        .put("locked", false)
        .put("peer_seconds", 0)
        .put("peer_date", "")
        .put("config_updated_at", 0)
        .put("reset_at", 0)
        .put("history", JSONObject())

    @Volatile
    private var running = false

    @Volatile
    private var lastSaveAt = 0L

    @Volatile
    private var lastBringAt = 0L

    private var worker: Thread? = null
    private var syncWorker: Thread? = null

    init {
        instance = this
        load()
    }

    fun start() {
        if (running) return
        running = true
        normalizeDay()
        if (isLocking()) {
            ReminderManager.instance?.setUsageSuspended(true)
            mainHandler.postDelayed({ showLock(force = true) }, 1500)
        }
        worker = Thread({ loop() }, "usage-worker").apply {
            isDaemon = true
            start()
        }
        syncWorker = Thread({ syncLoop() }, "usage-sync").apply {
            isDaemon = true
            start()
        }
    }

    fun shutdown() {
        running = false
        worker?.interrupt()
        worker = null
        syncWorker?.interrupt()
        syncWorker = null
        if (instance === this) instance = null
    }

    fun isLocking(): Boolean = synchronized(lock) { state.optBoolean("locked", false) }

    /** 使用限制锁定且不允许答题时，禁止出题。 */
    fun blocksQuiz(): Boolean = synchronized(lock) {
        state.optBoolean("locked", false) && !state.optBoolean("allow_quiz", false)
    }

    fun statusJson(): JSONObject {
        normalizeDay()
        val snapshot = synchronized(lock) { JSONObject(state.toString()) }
        val used = snapshot.optLong("used_seconds", 0L)
        val peer = peerSeconds(snapshot)
        val total = used + peer
        val limit = limitSeconds(snapshot)
        val history = JSONObject(
            (snapshot.optJSONObject("history") ?: JSONObject()).toString()
        )
        history.put(snapshot.optString("date").ifBlank { todayText() }, total)
        return JSONObject().apply {
            put("ok", true)
            put("enabled", snapshot.optBoolean("enabled", false))
            put("limit_minutes", snapshot.optInt("limit_minutes", 120))
            put("extra_seconds", snapshot.optLong("extra_seconds", 0L))
            put("text", snapshot.optString("text"))
            put("days", snapshot.optJSONArray("days") ?: JSONArray())
            put("allow_quiz", snapshot.optBoolean("allow_quiz", false))
            put("date", snapshot.optString("date"))
            put("used_seconds", used)
            put("peer_seconds", peer)
            put("total_used_seconds", total)
            put("limit_seconds", limit)
            put("remaining_seconds", (limit - total).coerceAtLeast(0L))
            put("locked", snapshot.optBoolean("locked", false))
            put("history", history)
        }
    }

    fun save(data: JSONObject): JSONObject {
        val limit = data.optInt("limit_minutes", 120).coerceIn(0, 1440)
        val text = data.optString("text", "").trim().ifEmpty { DEFAULT_TEXT }
            .take(500)
        val days = JSONArray()
        data.optJSONArray("days")?.let { array ->
            val used = mutableSetOf<Int>()
            for (index in 0 until array.length()) {
                val day = array.optInt(index, 0)
                if (day in 1..7 && used.add(day)) days.put(day)
            }
        }
        val enabled = data.optBoolean("enabled", false)
        val allowQuiz = data.optBoolean("allow_quiz", false)
        synchronized(lock) {
            state.put("enabled", enabled)
            state.put("limit_minutes", limit)
            state.put("text", text)
            state.put("days", days)
            state.put("allow_quiz", allowQuiz)
            state.put("config_updated_at", System.currentTimeMillis())
            saveLocked()
        }
        normalizeDay()
        applyLimitChange()
        return statusJson()
    }

    /** 手机端加时，返回加时后的状态。 */
    fun extend(minutes: Int): JSONObject {
        val add = minutes.coerceIn(1, 720)
        synchronized(lock) {
            val extra = state.optLong("extra_seconds", 0L) + add * 60L
            state.put("extra_seconds", extra)
            state.put("config_updated_at", System.currentTimeMillis())
            saveLocked()
        }
        applyLimitChange()
        return statusJson()
    }

    /** 今日已用清零并解锁。 */
    fun resetToday(): JSONObject {
        val today = todayText()
        synchronized(lock) {
            state.put("date", today)
            state.put("used_seconds", 0L)
            state.put("extra_seconds", 0L)
            state.put("locked", false)
            state.put("reset_at", System.currentTimeMillis())
            val history = state.optJSONObject("history") ?: JSONObject()
            history.put(today, 0L)
            pruneHistory(history)
            state.put("history", history)
            saveLocked()
        }
        UsageLockActivity.dismissStatic()
        ReminderManager.instance?.setUsageSuspended(false)
        return statusJson()
    }

    fun bringToFront() {
        showLock(force = true)
    }

    // ---------- 内部实现 ----------

    private fun loop() {
        while (running) {
            try {
                tick()
            } catch (_: Throwable) {
            }
            try {
                Thread.sleep(TICK_MS)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private fun tick() {
        normalizeDay()
        val snapshot = synchronized(lock) { JSONObject(state.toString()) }
        val enabled = snapshot.optBoolean("enabled", false)
        val allowed = dayAllowed(snapshot.optJSONArray("days"))
        val locked = snapshot.optBoolean("locked", false)
        val used = snapshot.optLong("used_seconds", 0L)
        val peer = peerSeconds(snapshot)
        val total = used + peer
        val limit = limitSeconds(snapshot)

        if (locked) {
            if (!enabled || !allowed || total < limit) {
                unlock()
                return
            }
            if (QuizEngine.instance?.session == null && !UsageLockActivity.isShowing) {
                showLock()
            }
            return
        }

        if (!enabled || !allowed || limit <= 0) return
        if (!screenActive()) return
        // 答题时间不计入使用时长
        if (QuizEngine.instance?.session != null) return
        // 休息/提醒弹窗期间不计时
        if (ReminderManager.instance?.isLocking() == true) return
        if (ReminderActivity.isShowing) return

        val nextUsed = used + TICK_MS / 1000L
        val nextTotal = nextUsed + peer
        val today = todayText()
        synchronized(lock) {
            state.put("used_seconds", nextUsed)
            val history = state.optJSONObject("history") ?: JSONObject()
            history.put(today, nextTotal)
            state.put("history", history)
        }
        if (nextTotal >= limit) {
            lockNow()
        } else {
            val now = System.currentTimeMillis()
            if (now - lastSaveAt >= SAVE_EVERY_MS) {
                lastSaveAt = now
                save()
            }
        }
    }

    private fun applyLimitChange() {
        val snapshot = synchronized(lock) { JSONObject(state.toString()) }
        val enabled = snapshot.optBoolean("enabled", false)
        val allowed = dayAllowed(snapshot.optJSONArray("days"))
        val used = snapshot.optLong("used_seconds", 0L)
        val total = used + peerSeconds(snapshot)
        val limit = limitSeconds(snapshot)
        if (snapshot.optBoolean("locked", false)) {
            if (!enabled || !allowed || total < limit) unlock()
        } else if (enabled && allowed && limit > 0 && total >= limit) {
            lockNow()
        }
    }

    private fun lockNow() {
        synchronized(lock) {
            state.put("locked", true)
            saveLocked()
        }
        ReminderManager.instance?.setUsageSuspended(true)
        showLock(force = true)
    }

    private fun unlock() {
        val wasLocked = isLocking()
        synchronized(lock) {
            state.put("locked", false)
            saveLocked()
        }
        if (!wasLocked) return
        UsageLockActivity.dismissStatic()
        ReminderManager.instance?.setUsageSuspended(false)
    }

    private fun showLock(force: Boolean = false) {
        if (!isLocking()) return
        // 允许答题时，把界面让给答题，答完由 tick 重新拉回
        if (QuizEngine.instance?.session != null && !blocksQuiz()) return
        val now = System.currentTimeMillis()
        if (!force && now - lastBringAt < 2000) return
        lastBringAt = now
        val snapshot = synchronized(lock) { JSONObject(state.toString()) }
        val text = snapshot.optString("text").ifBlank { DEFAULT_TEXT }
        val used = snapshot.optLong("used_seconds", 0L) + peerSeconds(snapshot)
        val limit = limitSeconds(snapshot)
        val intent = Intent(context, UsageLockActivity::class.java)
        intent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        )
        intent.putExtra(UsageLockActivity.EXTRA_TEXT, text)
        intent.putExtra(UsageLockActivity.EXTRA_USED, used)
        intent.putExtra(UsageLockActivity.EXTRA_LIMIT, limit)
        mainHandler.post {
            try {
                context.startActivity(intent)
            } catch (_: Throwable) {
            }
            val task = UsageLockActivity.lockTaskId
            if (task > 0) {
                try {
                    val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
                    am.moveTaskToFront(task, android.app.ActivityManager.MOVE_TASK_NO_USER_ACTION)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun normalizeDay() {
        val today = todayText()
        var changed = false
        var unlockedNow = false
        synchronized(lock) {
            val old = state.optString("date")
            if (old != today) {
                if (old.isNotBlank()) {
                    val history = state.optJSONObject("history") ?: JSONObject()
                    history.put(old, state.optLong("used_seconds", 0L))
                    pruneHistory(history)
                    state.put("history", history)
                }
                state.put("date", today)
                state.put("used_seconds", 0L)
                state.put("extra_seconds", 0L)
                state.put("peer_seconds", 0L)
                state.put("peer_date", today)
                state.put("reset_at", 0L)
                if (state.optBoolean("locked", false)) unlockedNow = true
                state.put("locked", false)
                saveLocked()
                changed = true
            }
            val history = state.optJSONObject("history") ?: JSONObject()
            val todayTotal = state.optLong("used_seconds", 0L) + peerSeconds(state)
            if (history.optLong(today, -1L) != todayTotal) {
                history.put(today, todayTotal)
                state.put("history", history)
            }
        }
        if (changed && unlockedNow) {
            UsageLockActivity.dismissStatic()
            ReminderManager.instance?.setUsageSuspended(false)
        }
    }

    private fun screenActive(): Boolean {
        return try {
            val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            power.isInteractive
        } catch (_: Throwable) {
            true
        }
    }

    private fun limitSeconds(snapshot: JSONObject): Long =
        snapshot.optInt("limit_minutes", 0).coerceAtLeast(0) * 60L +
            snapshot.optLong("extra_seconds", 0L)

    private fun peerSeconds(snapshot: JSONObject): Long {
        if (snapshot.optString("peer_date") != todayText()) return 0L
        return snapshot.optLong("peer_seconds", 0L).coerceAtLeast(0L)
    }

    // ---------- 云端同步 ----------

    private fun syncLoop() {
        try {
            Thread.sleep(5000)
        } catch (_: InterruptedException) {
            return
        }
        while (running) {
            try {
                val peerText = http("GET", SYNC_PEER_URL)
                if (!peerText.isNullOrBlank() && peerText.length < 65536) {
                    runCatching { JSONObject(peerText) }.getOrNull()?.let { applyPeer(it) }
                }
                http("PUT", SYNC_SELF_URL, syncSnapshot())
            } catch (_: Throwable) {
            }
            try {
                Thread.sleep(SYNC_INTERVAL_MS)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private fun applyPeer(data: JSONObject) {
        val today = todayText()
        val peerUsed = if (data.optString("date") == today) {
            data.optLong("used_seconds", 0L).coerceAtLeast(0L)
        } else {
            0L
        }
        val peerReset = data.optLong("reset_at", 0L)
        val peerConfigAt = data.optLong("config_updated_at", 0L)
        var resetApplied = false
        synchronized(lock) {
            state.put("peer_seconds", peerUsed)
            state.put("peer_date", today)
            if (peerReset > state.optLong("reset_at", 0L)) {
                state.put("reset_at", peerReset)
                state.put("used_seconds", 0L)
                state.put("extra_seconds", 0L)
                state.put("locked", false)
                resetApplied = true
            }
            if (peerConfigAt > state.optLong("config_updated_at", 0L)) {
                if (data.has("enabled")) state.put("enabled", data.optBoolean("enabled"))
                if (data.has("limit_minutes")) {
                    state.put("limit_minutes", data.optInt("limit_minutes", 120).coerceIn(0, 1440))
                }
                if (data.has("text")) {
                    state.put("text", data.optString("text").ifBlank { DEFAULT_TEXT }.take(500))
                }
                if (data.has("days")) state.put("days", data.optJSONArray("days") ?: JSONArray())
                if (data.has("allow_quiz")) state.put("allow_quiz", data.optBoolean("allow_quiz"))
                if (data.has("extra_seconds")) {
                    state.put("extra_seconds", data.optLong("extra_seconds", 0L).coerceAtLeast(0L))
                }
                state.put("config_updated_at", peerConfigAt)
            }
            saveLocked()
        }
        if (resetApplied) {
            UsageLockActivity.dismissStatic()
            ReminderManager.instance?.setUsageSuspended(false)
        }
        applyLimitChange()
    }

    private fun syncSnapshot(): String {
        normalizeDay()
        val snapshot = synchronized(lock) { JSONObject(state.toString()) }
        return JSONObject().apply {
            put("device", "tv")
            put("date", snapshot.optString("date"))
            put("used_seconds", snapshot.optLong("used_seconds", 0L))
            put("updated_at", System.currentTimeMillis())
            put("reset_at", snapshot.optLong("reset_at", 0L))
            put("config_updated_at", snapshot.optLong("config_updated_at", 0L))
            put("enabled", snapshot.optBoolean("enabled", false))
            put("limit_minutes", snapshot.optInt("limit_minutes", 120))
            put("extra_seconds", snapshot.optLong("extra_seconds", 0L))
            put("text", snapshot.optString("text"))
            put("days", snapshot.optJSONArray("days") ?: JSONArray())
            put("allow_quiz", snapshot.optBoolean("allow_quiz", false))
        }.toString()
    }

    private fun http(method: String, url: String, body: String? = null): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = method
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            val auth = Base64.encodeToString(
                "$SYNC_USER:$SYNC_PASSWORD".toByteArray(Charsets.UTF_8),
                Base64.NO_WRAP
            )
            conn.setRequestProperty("Authorization", "Basic $auth")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            if (code in 200..299) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun dayAllowed(days: JSONArray?): Boolean {
        if (days == null || days.length() == 0) return true
        val calendar = Calendar.getInstance()
        val dow = calendar.get(Calendar.DAY_OF_WEEK)
        val iso = if (dow == Calendar.SUNDAY) 7 else dow - 1
        for (index in 0 until days.length()) {
            if (days.optInt(index) == iso) return true
        }
        return false
    }

    private fun todayText(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    private fun pruneHistory(history: JSONObject) {
        val keys = history.keys().asSequence().toList().sorted()
        if (keys.size <= HISTORY_KEEP) return
        for (key in keys.take(keys.size - HISTORY_KEEP)) history.remove(key)
    }

    private fun save() {
        synchronized(lock) { saveLocked() }
    }

    private fun saveLocked() {
        try {
            val tmp = File(context.filesDir, "$FILE.tmp")
            tmp.writeText(state.toString(2), Charsets.UTF_8)
            if (file.exists()) file.delete()
            tmp.renameTo(file)
            lastSaveAt = System.currentTimeMillis()
        } catch (_: Throwable) {
        }
    }

    private fun load() {
        state.put("date", todayText())
        if (!file.exists()) return
        try {
            val saved = JSONObject(file.readText(Charsets.UTF_8))
            synchronized(lock) {
                state.put("enabled", saved.optBoolean("enabled", false))
                state.put("limit_minutes", saved.optInt("limit_minutes", 120))
                state.put("text", saved.optString("text").ifBlank { DEFAULT_TEXT })
                state.put("days", saved.optJSONArray("days") ?: JSONArray())
                state.put("allow_quiz", saved.optBoolean("allow_quiz", false))
                state.put("date", saved.optString("date").ifBlank { todayText() })
                state.put("used_seconds", saved.optLong("used_seconds", 0L))
                state.put("extra_seconds", saved.optLong("extra_seconds", 0L))
                state.put("locked", saved.optBoolean("locked", false))
                state.put("peer_seconds", saved.optLong("peer_seconds", 0L))
                state.put("peer_date", saved.optString("peer_date"))
                state.put("config_updated_at", saved.optLong("config_updated_at", 0L))
                state.put("reset_at", saved.optLong("reset_at", 0L))
                state.put("history", saved.optJSONObject("history") ?: JSONObject())
            }
        } catch (_: Throwable) {
        }
    }
}
