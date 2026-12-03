package com.tts.server

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * 定时提醒：与电脑端行为一致。
 * - once：指定日期时刻触发一次后自动停用
 * - daily：每天该时刻触发
 * - lock_seconds：触发后全屏显示并锁定，倒计时结束后才能关闭
 * - 答题期间到点的提醒顺延，答完补弹
 */
class ReminderManager(private val context: Context) {

    companion object {
        @Volatile
        var instance: ReminderManager? = null
            private set

        private const val REMINDER_FILE = "reminders.json"
        private const val LOCK_FILE = "reminder_lock.json"
        private const val REST_FILE = "rest.json"
        private const val GRACE_MS = 30 * 60 * 1000L
        private const val CHANNEL_ID = "reminder_channel"
        private const val NOTIFICATION_ID = 2001
        private const val TAG = "ReminderManager"
        private const val DEFAULT_REST_TEXT = "现在是休息时间，请放下遥控器，让眼睛休息一下。"
    }

    private val itemsFile = File(context.filesDir, REMINDER_FILE)
    private val lockFile = File(context.filesDir, LOCK_FILE)
    private val restFile = File(context.filesDir, REST_FILE)
    private val restLock = Any()
    private var restConfig = JSONObject()
        .put("enabled", false)
        .put("text", DEFAULT_REST_TEXT)
        .put("days", JSONArray())
        .put("windows", JSONArray())
    private val items = mutableListOf<JSONObject>()
    private val deferred = mutableListOf<Pair<String, Int>>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    @Volatile
    private var activeUntil = 0L

    @Volatile
    private var activeText = ""

    @Volatile
    private var activeTitle = "定时提醒"

    @Volatile
    private var activeTotal = 0

    @Volatile
    private var activeKind = "legacy"

    @Volatile
    private var restActive = false

    @Volatile
    private var restEndAt = 0L

    @Volatile
    private var releasedUntil = 0L

    @Volatile
    private var running = false

    @Volatile
    private var lastBringAt = 0L

    /** 使用时长锁定期间暂停提醒/休息弹窗。 */
    @Volatile
    private var usageSuspended = false

    private var worker: Thread? = null

    init {
        instance = this
        load()
        loadRest()
    }

    fun start() {
        if (running) return
        running = true
        updateRest(System.currentTimeMillis())
        resumeLock()
        catchUp()
        worker = Thread({ loop() }, "reminder-worker").apply {
            isDaemon = true
            start()
        }
    }

    fun shutdown() {
        running = false
        worker?.interrupt()
        worker = null
        if (instance === this) instance = null
    }

    fun isLocking(): Boolean = activeUntil > System.currentTimeMillis()

    /** 只有普通定时提醒会阻止做题；休息时段允许做题。 */
    fun blocksQuiz(): Boolean =
        activeUntil > System.currentTimeMillis() && activeKind != "rest"

    fun listJson(): JSONArray {
        synchronized(lock) {
            val array = JSONArray()
            for (item in items) array.put(JSONObject(item.toString()))
            return array
        }
    }

    fun nowText(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())

    fun add(data: JSONObject): JSONObject {
        val item = parse(data)
        synchronized(lock) {
            items.add(item)
            items.sortWith(compareBy({ it.optInt("hour") }, { it.optInt("minute") }))
            saveItemsLocked()
        }
        return JSONObject(item.toString())
    }

    fun delete(id: String): Boolean {
        synchronized(lock) {
            val before = items.size
            items.removeAll { it.optString("id") == id }
            if (items.size == before) return false
            saveItemsLocked()
            return true
        }
    }

    fun setEnabled(id: String, enabled: Boolean): JSONObject? {
        synchronized(lock) {
            for (item in items) {
                if (item.optString("id") == id) {
                    item.put("enabled", enabled)
                    saveItemsLocked()
                    return JSONObject(item.toString())
                }
            }
        }
        return null
    }

    fun restJson(): JSONObject {
        val now = System.currentTimeMillis()
        val config = synchronized(restLock) { JSONObject(restConfig.toString()) }
        val active = restActive && activeUntil > now
        return JSONObject().apply {
            put("enabled", config.optBoolean("enabled", false))
            put("text", config.optString("text"))
            put("days", config.optJSONArray("days") ?: JSONArray())
            put("windows", config.optJSONArray("windows") ?: JSONArray())
            put("active", active)
            put("remain_seconds", if (active) ((activeUntil - now) / 1000L).toInt() else 0)
            put("released", releasedUntil > now)
        }
    }

    fun saveRest(data: JSONObject): JSONObject {
        val text = data.optString("text", "").trim().ifEmpty { DEFAULT_REST_TEXT }
        require(text.length <= 500) { "text 最多 500 字" }
        val days = JSONArray()
        data.optJSONArray("days")?.let { array ->
            val used = mutableSetOf<Int>()
            for (index in 0 until array.length()) {
                val day = array.optInt(index, 0)
                if (day in 1..7 && used.add(day)) days.put(day)
            }
        }
        val windows = JSONArray()
        data.optJSONArray("windows")?.let { array ->
            for (index in 0 until array.length()) {
                val raw = array.opt(index)
                val startText: String
                val endText: String
                if (raw is JSONObject) {
                    startText = raw.optString("start")
                    endText = raw.optString("end")
                } else {
                    val parts = raw?.toString().orEmpty().split("-")
                    if (parts.size != 2) continue
                    startText = parts[0]
                    endText = parts[1]
                }
                val start = parseClock(startText) ?: throw IllegalArgumentException("开始时间需要 HH:mm")
                val end = parseClock(endText) ?: throw IllegalArgumentException("结束时间需要 HH:mm")
                if (start == end) continue
                windows.put(JSONObject().put("start", formatClock(start)).put("end", formatClock(end)))
            }
        }
        synchronized(restLock) {
            restConfig = JSONObject()
                .put("enabled", data.optBoolean("enabled", restConfig.optBoolean("enabled", false)))
                .put("text", text)
                .put("days", days)
                .put("windows", windows)
            saveRestLocked()
        }
        return restJson()
    }

    fun setRestEnabled(enabled: Boolean): JSONObject {
        synchronized(restLock) {
            restConfig.put("enabled", enabled)
            saveRestLocked()
        }
        return restJson()
    }

    /** 使用限制锁定/解除时暂停或恢复提醒与休息弹窗。 */
    fun setUsageSuspended(value: Boolean) {
        usageSuspended = value
        if (value) {
            restActive = false
            restEndAt = 0L
            clearLockState()
            ReminderActivity.dismissStatic()
            cancelNotification()
            deferred.clear()
        }
    }

    /** 手机端提前结束当前锁定/休息，返回提前释放的秒数。 */
    fun releaseLock(): Int {
        val now = System.currentTimeMillis()
        val remain = remainSeconds()
        if (restActive && activeUntil > now) {
            // 提前结束休息：本时段不再弹窗，直到时段结束
            releasedUntil = activeUntil
            restActive = false
        }
        clearLockState()
        ReminderActivity.dismissStatic()
        cancelNotification()
        return remain
    }

    /** 按主页键/切换应用后把提醒拉回前台，答题期间不抢焦点。 */
    fun bringToFront(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (activeUntil <= now) return
        if (QuizEngine.instance?.session != null) return
        if (!force && now - lastBringAt < 1500) return
        lastBringAt = now
        mainHandler.post {
            try {
                context.startActivity(buildIntent())
            } catch (_: Throwable) {
            }
            val task = ReminderActivity.reminderTaskId
            if (task > 0) {
                try {
                    val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
                    am.moveTaskToFront(task, android.app.ActivityManager.MOVE_TASK_NO_USER_ACTION)
                } catch (_: Throwable) {
                }
            }
        }
    }

    // ---------- 内部实现 ----------

    private fun loop() {
        while (running) {
            try {
                tick()
            } catch (_: Throwable) {
            }
            try {
                Thread.sleep(1000)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private fun tick() {
        if (usageSuspended) return
        val now = System.currentTimeMillis()
        updateRest(now)
        val restHolding = restActive && activeUntil > now
        val due = mutableListOf<Pair<String, Int>>()
        if (!restHolding) {
            synchronized(lock) {
                var changed = false
                for (item in items) {
                    if (!item.optBoolean("enabled", true)) continue
                    val scheduled = scheduledAt(item) ?: continue
                    val delta = now - scheduled
                    if (delta < 0 || delta > GRACE_MS) continue
                    val key = minuteKey(scheduled)
                    if (item.optString("last_fired") == key) continue
                    item.put("last_fired", key)
                    if (item.optString("repeat") == "once") item.put("enabled", false)
                    changed = true
                    due.add(item.optString("text") to item.optInt("lock_seconds", 0))
                }
                if (changed) saveItemsLocked()
            }
            for ((text, lockSeconds) in due) {
                if (QuizEngine.instance?.session != null) {
                    deferred.add(text to lockSeconds)
                } else {
                    fire(text, lockSeconds)
                }
            }
            if (deferred.isNotEmpty() && QuizEngine.instance?.session == null) {
                val pending = deferred.toList()
                deferred.clear()
                for ((text, lockSeconds) in pending) {
                    fire(text, lockSeconds, title = "定时提醒（答题后顺延）")
                }
            }
        }
        if (activeUntil > 0 && activeUntil <= now) {
            clearLockState()
            if (restActive) restActive = false
        }
        // 锁定期间被系统或主页键切走，自动拉回；答题时不抢
        if (activeUntil > now && !ReminderActivity.isShowing) {
            bringToFront()
        }
    }

    private fun fire(text: String, lockSeconds: Int, title: String = "定时提醒") {
        val now = System.currentTimeMillis()
        // 已有锁定尚未结束时，新提醒沿用较长的锁定时间
        val until = if (lockSeconds > 0) {
            maxOf(now + lockSeconds * 1000L, activeUntil)
        } else {
            activeUntil
        }
        activeText = text
        activeTitle = title
        activeTotal = if (until > now) ((until - now) / 1000L).toInt() else 0
        activeUntil = until
        if (until > now) saveLockState(text, title, until)
        else clearLockFile()
        pauseForegroundMedia()
        postNotification(text, title)
        mainHandler.post {
            try {
                context.startActivity(buildIntent())
            } catch (_: Throwable) {
            }
            val task = ReminderActivity.reminderTaskId
            if (task > 0) {
                try {
                    val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
                    am.moveTaskToFront(task, android.app.ActivityManager.MOVE_TASK_NO_USER_ACTION)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun buildIntent(): Intent {
        val intent = Intent(context, ReminderActivity::class.java)
        intent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        )
        intent.putExtra(ReminderActivity.EXTRA_TEXT, activeText)
        intent.putExtra(ReminderActivity.EXTRA_TITLE, activeTitle)
        intent.putExtra(ReminderActivity.EXTRA_UNTIL, activeUntil)
        intent.putExtra(ReminderActivity.EXTRA_TOTAL, activeTotal)
        return intent
    }

    private fun remainSeconds(): Int {
        val remain = activeUntil - System.currentTimeMillis()
        return if (remain <= 0) 0 else (remain / 1000).toInt()
    }

    private fun parse(data: JSONObject): JSONObject {
        val text = data.optString("text").trim()
        require(text.isNotEmpty()) { "text 不能为空" }
        require(text.length <= 500) { "text 最多 500 字" }
        val repeat = data.optString("repeat", "once").ifBlank { "once" }.lowercase(Locale.ROOT)
        require(repeat == "once" || repeat == "daily") { "repeat 只能是 once 或 daily" }
        val hour = data.optInt("hour", -1)
        val minute = data.optInt("minute", -1)
        require(hour in 0..23 && minute in 0..59) { "时间超出范围" }
        var date = ""
        if (repeat == "once") {
            date = data.optString("date").trim()
            val scheduled = parseDate(date, hour, minute) ?: throw IllegalArgumentException("date 需要是 YYYY-MM-DD")
            require(scheduled >= System.currentTimeMillis() - 59_000) { "该时间已经过去" }
        }
        val lockSeconds = data.optInt("lock_seconds", 0)
        require(lockSeconds in 0..3600) { "锁定时间需在 0~3600 秒之间" }
        return JSONObject().apply {
            put("id", UUID.randomUUID().toString().replace("-", "").take(10))
            put("text", text)
            put("hour", hour)
            put("minute", minute)
            put("repeat", repeat)
            put("date", date)
            put("lock_seconds", lockSeconds)
            put("enabled", true)
            put("last_fired", "")
        }
    }

    private fun scheduledAt(item: JSONObject): Long? {
        val hour = item.optInt("hour", -1)
        val minute = item.optInt("minute", -1)
        if (hour !in 0..23 || minute !in 0..59) return null
        return if (item.optString("repeat") == "once") {
            parseDate(item.optString("date"), hour, minute)
        } else {
            val calendar = Calendar.getInstance()
            calendar.set(Calendar.HOUR_OF_DAY, hour)
            calendar.set(Calendar.MINUTE, minute)
            calendar.set(Calendar.SECOND, 0)
            calendar.set(Calendar.MILLISECOND, 0)
            calendar.timeInMillis
        }
    }

    private fun parseDate(date: String, hour: Int, minute: Int): Long? {
        if (date.isBlank()) return null
        return try {
            val format = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
                isLenient = false
                timeZone = TimeZone.getDefault()
            }
            val parsed = format.parse(date) ?: return null
            val calendar = Calendar.getInstance()
            calendar.time = parsed
            calendar.set(Calendar.HOUR_OF_DAY, hour)
            calendar.set(Calendar.MINUTE, minute)
            calendar.set(Calendar.SECOND, 0)
            calendar.set(Calendar.MILLISECOND, 0)
            calendar.timeInMillis
        } catch (_: Throwable) {
            null
        }
    }

    private fun minuteKey(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(millis))

    private fun catchUp() {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            var changed = false
            for (item in items) {
                if (!item.optBoolean("enabled", true)) continue
                val scheduled = scheduledAt(item) ?: continue
                val delta = now - scheduled
                if (delta < 0 || delta > GRACE_MS) continue
                val key = minuteKey(scheduled)
                if (item.optString("last_fired") == key) continue
                item.put("last_fired", key)
                if (item.optString("repeat") == "once") item.put("enabled", false)
                changed = true
                val lockSeconds = item.optInt("lock_seconds", 0)
                val remain = if (lockSeconds > 0) {
                    ((scheduled + lockSeconds * 1000L - now) / 1000L).toInt().coerceAtLeast(0)
                } else {
                    0
                }
                deferred.add(item.optString("text") to remain)
            }
            if (changed) saveItemsLocked()
        }
        val pending = deferred.toList()
        deferred.clear()
        val restHolding = restActive && activeUntil > now
        for ((text, lockSeconds) in pending) {
            if (restHolding || QuizEngine.instance?.session != null) {
                deferred.add(text to lockSeconds)
            } else {
                fire(text, lockSeconds, title = "定时提醒（补触发）")
            }
        }
    }

    private fun resumeLock() {
        if (restActive && activeUntil > System.currentTimeMillis()) return
        if (!lockFile.exists()) return
        try {
            val data = JSONObject(lockFile.readText(Charsets.UTF_8))
            val until = data.optLong("until", 0L)
            val remain = until - System.currentTimeMillis()
            if (remain <= 0) {
                clearLockFile()
                return
            }
            activeUntil = until
            activeText = data.optString("text")
            activeTitle = data.optString("title", "定时提醒")
            activeTotal = (remain / 1000).toInt()
            activeKind = if (data.optString("kind", "legacy") == "rest") "rest" else "legacy"
            if (activeKind == "rest") {
                restActive = true
                restEndAt = until
            }
            postNotification(activeText, if (activeKind == "rest") "休息时间（重启恢复）" else "定时提醒（重启恢复）")
            mainHandler.post { context.startActivity(buildIntent()) }
        } catch (_: Throwable) {
            clearLockFile()
        }
    }

    private fun saveItemsLocked() {
        try {
            val array = JSONArray()
            for (item in items) array.put(item)
            val tmp = File(context.filesDir, "$REMINDER_FILE.tmp")
            tmp.writeText(array.toString(2), Charsets.UTF_8)
            if (itemsFile.exists()) itemsFile.delete()
            tmp.renameTo(itemsFile)
        } catch (_: Throwable) {
        }
    }

    private fun saveLockState(text: String, title: String, until: Long) {
        try {
            val data = JSONObject()
                .put("until", until)
                .put("text", text)
                .put("title", title)
                .put("kind", activeKind)
                .put("total", activeTotal)
            val tmp = File(context.filesDir, "$LOCK_FILE.tmp")
            tmp.writeText(data.toString(), Charsets.UTF_8)
            if (lockFile.exists()) lockFile.delete()
            tmp.renameTo(lockFile)
        } catch (_: Throwable) {
        }
    }

    private fun clearLockState() {
        activeUntil = 0L
        activeTotal = 0
        activeKind = "legacy"
        clearLockFile()
        cancelNotification()
    }

    private fun clearLockFile() {
        try {
            if (lockFile.exists()) lockFile.delete()
        } catch (_: Throwable) {
        }
    }

    private fun load() {
        if (!itemsFile.exists()) return
        try {
            val raw = itemsFile.readText(Charsets.UTF_8)
            val array = JSONArray(raw)
            for (index in 0 until array.length()) {
                array.optJSONObject(index)?.let { items.add(it) }
            }
        } catch (_: Throwable) {
        }
    }

    // ---------- 休息时段 ----------

    private fun loadRest() {
        if (!restFile.exists()) return
        try {
            val saved = JSONObject(restFile.readText(Charsets.UTF_8))
            synchronized(restLock) {
                restConfig = JSONObject()
                    .put("enabled", saved.optBoolean("enabled", false))
                    .put("text", saved.optString("text").ifBlank { DEFAULT_REST_TEXT })
                    .put("days", saved.optJSONArray("days") ?: JSONArray())
                    .put("windows", saved.optJSONArray("windows") ?: JSONArray())
            }
        } catch (_: Throwable) {
        }
    }

    private fun saveRestLocked() {
        try {
            val tmp = File(context.filesDir, "$REST_FILE.tmp")
            tmp.writeText(restConfig.toString(2), Charsets.UTF_8)
            if (restFile.exists()) restFile.delete()
            tmp.renameTo(restFile)
        } catch (_: Throwable) {
        }
    }

    /** 每秒计算一次当前是否处于休息时段，进入/离开时自动弹窗、解锁。 */
    private fun updateRest(now: Long) {
        if (releasedUntil > 0 && now >= releasedUntil) releasedUntil = 0
        val config = synchronized(restLock) { JSONObject(restConfig.toString()) }
        val enabled = config.optBoolean("enabled", false)
        val endAt = if (enabled && releasedUntil <= now) restWindowEndAt(now, config) else null
        if (endAt != null) {
            if (!restActive) {
                restActive = true
                restEndAt = endAt
                startRest(now, endAt, config.optString("text").ifBlank { DEFAULT_REST_TEXT })
            } else if (endAt != restEndAt) {
                restEndAt = endAt
                activeUntil = endAt
                activeTotal = ((endAt - now) / 1000L).toInt().coerceAtLeast(0)
                saveLockState(activeText, activeTitle, activeUntil)
            }
        } else if (restActive) {
            endRest()
        }
    }

    private fun startRest(now: Long, endAt: Long, text: String) {
        activeKind = "rest"
        activeText = text
        activeTitle = "休息时间"
        activeUntil = endAt
        activeTotal = ((endAt - now) / 1000L).toInt().coerceAtLeast(0)
        saveLockState(activeText, activeTitle, activeUntil)
        // 正在答题时不抢占界面，答完后由 tick 自动拉回休息弹窗
        if (QuizEngine.instance?.session != null) return
        pauseForegroundMedia()
        postNotification(activeText, activeTitle)
        mainHandler.post {
            try {
                context.startActivity(buildIntent())
            } catch (_: Throwable) {
            }
            val task = ReminderActivity.reminderTaskId
            if (task > 0) {
                try {
                    val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
                    am.moveTaskToFront(task, android.app.ActivityManager.MOVE_TASK_NO_USER_ACTION)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun endRest() {
        restActive = false
        restEndAt = 0L
        if (activeKind == "rest") {
            clearLockState()
            ReminderActivity.dismissStatic()
            cancelNotification()
        }
    }

    /** 返回当前时刻所在休息时段的结束时间；不在时段内返回 null。 */
    private fun restWindowEndAt(now: Long, config: JSONObject): Long? {
        val windows = config.optJSONArray("windows") ?: return null
        if (windows.length() == 0) return null
        val calendar = Calendar.getInstance().apply { timeInMillis = now }
        val minute = calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)
        val days = config.optJSONArray("days")
        for (index in 0 until windows.length()) {
            val window = windows.optJSONObject(index) ?: continue
            val start = parseClock(window.optString("start")) ?: continue
            val end = parseClock(window.optString("end")) ?: continue
            if (start == end) continue
            if (start < end) {
                if (dayAllowed(calendar, days) && minute in start until end) {
                    return dayEnd(calendar, end)
                }
            } else {
                if (dayAllowed(calendar, days) && minute >= start) {
                    return dayEnd(calendar, end) + 24 * 60 * 60 * 1000L
                }
                if (minute < end) {
                    val yesterday = Calendar.getInstance().apply {
                        timeInMillis = now
                        add(Calendar.DAY_OF_YEAR, -1)
                    }
                    if (dayAllowed(yesterday, days)) return dayEnd(calendar, end)
                }
            }
        }
        return null
    }

    /** days 为空表示每天；1=周一 … 7=周日。 */
    private fun dayAllowed(calendar: Calendar, days: JSONArray?): Boolean {
        if (days == null || days.length() == 0) return true
        val dow = calendar.get(Calendar.DAY_OF_WEEK)
        val iso = if (dow == Calendar.SUNDAY) 7 else dow - 1
        for (index in 0 until days.length()) {
            if (days.optInt(index) == iso) return true
        }
        return false
    }

    private fun dayEnd(calendar: Calendar, minutes: Int): Long {
        val target = Calendar.getInstance().apply { timeInMillis = calendar.timeInMillis }
        target.set(Calendar.HOUR_OF_DAY, minutes / 60)
        target.set(Calendar.MINUTE, minutes % 60)
        target.set(Calendar.SECOND, 0)
        target.set(Calendar.MILLISECOND, 0)
        return target.timeInMillis
    }

    private fun parseClock(text: String): Int? {
        val parts = text.trim().split(":")
        if (parts.size != 2) return null
        val hour = parts[0].toIntOrNull() ?: return null
        val minute = parts[1].toIntOrNull() ?: return null
        if (hour !in 0..23 || minute !in 0..59) return null
        return hour * 60 + minute
    }

    private fun formatClock(minutes: Int): String =
        String.format(Locale.US, "%02d:%02d", minutes / 60, minutes % 60)

    private fun postNotification(text: String, title: String) {
        try {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                    manager.createNotificationChannel(
                        NotificationChannel(CHANNEL_ID, "定时提醒", NotificationManager.IMPORTANCE_HIGH)
                    )
                }
            }
            val intent = buildIntent()
            val pending = PendingIntent.getActivity(
                context, 3, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_banner_logo)
                .setContentTitle(title)
                .setContentText(text.take(80))
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setAutoCancel(true)
                .setContentIntent(pending)
                .setFullScreenIntent(pending, true)
                .build()
            manager.notify(NOTIFICATION_ID, notification)
        } catch (_: Throwable) {
        }
    }

    fun cancelNotification() {
        try {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.cancel(NOTIFICATION_ID)
        } catch (_: Throwable) {
        }
    }

    /** 提醒弹出时暂停正在播放的视频，与电脑端一致。 */
    private fun pauseForegroundMedia() {
        try {
            val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE))
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE))
        } catch (_: Throwable) {
        }
    }
}
