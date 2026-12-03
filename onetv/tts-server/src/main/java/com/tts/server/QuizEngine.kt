package com.tts.server

import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Random

/**
 * 电视端弹题调度：定时创建会话、拉起全屏 QuizActivity、处理答题与统计。
 * 字段与 Windows 端 quiz_guard.py 的 HTTP 契约保持一致。
 */
class QuizEngine(
    private val context: Context,
    private val repo: QuizRepository,
    private val bank: BankRepository
) {

    companion object {
        private const val QUIZ_CHANNEL_ID = "quiz_alert"
        private const val QUIZ_NOTIFICATION_ID = 2

        @Volatile
        var instance: QuizEngine? = null
    }

    interface UiListener {
        fun onStateChanged()
        fun onFinished(message: String, success: Boolean)
    }

    inner class Session(var mode: String) {
        var questions = mutableListOf<Question>()
        var current: Question? = null
        var idx = 0
        var correct = 0
        var streak = 0
        var target = 1
        var wrongOnCurrent = 0
        var solved = false
        var counted = false
        var manual = false
        var game: SudokuGame? = null
        var startedAt = System.currentTimeMillis()
        var message = ""
        val disabledOptions = mutableSetOf<Int>()

        fun elapsedSec(): Double =
            ((System.currentTimeMillis() - startedAt).coerceAtLeast(0L)) / 1000.0
    }

    @Volatile
    var session: Session? = null
        private set

    @Volatile
    private var nextDue: Long = 0L

    /** 上次把弹题拉回前台的时间，避免每秒重复拉起。 */
    @Volatile
    private var lastBringBackAt: Long = 0L

    /** 弹题界面被切走的时间。切信号源后属性更新有延迟，给一点宽限再拉回。 */
    @Volatile
    private var quizPausedAt: Long = 0L

    @Volatile
    private var running = true

    @Volatile
    var uiListener: UiListener? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val rng = Random()
    private val ticker = Thread({ tickLoop() }, "quiz-ticker")

    private var toneCorrect: ToneGenerator? = null
    private var toneWrong: ToneGenerator? = null

    init {
        instance = this
        createChannel()
        ticker.start()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                QUIZ_CHANNEL_ID, "弹题提醒", NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "到点弹出答题界面"
                setSound(null, null)
                enableVibration(true)
            }
            manager.createNotificationChannel(channel)
        } catch (_: Throwable) {
        }
    }

    fun close() {
        running = false
        instance = null
        try { toneCorrect?.release() } catch (_: Throwable) {}
        try { toneWrong?.release() } catch (_: Throwable) {}
        toneCorrect = null
        toneWrong = null
    }

    private fun tickLoop() {
        while (running) {
            try {
                val config = repo.configSnapshot()
                val reminderLocked = ReminderManager.instance?.blocksQuiz() == true
                val usageLocked = UsageManager.instance?.blocksQuiz() == true
                val current = session
                val adminForeground = ForegroundTracker.isAdminActivity()
                val dueNow = !reminderLocked && !usageLocked && config.optBoolean("enabled") && current == null &&
                    inSchedule(config) && nextDue > 0 && System.currentTimeMillis() >= nextDue
                // 答题中被主页键/切换应用打断时拉回；用户主动打开的调试界面（ZeroTier、仪表盘）除外
                val needPull = current != null && !QuizActivity.isShowing && !adminForeground &&
                    !usageLocked && System.currentTimeMillis() - quizPausedAt >= 2000
                if (dueNow || needPull) {
                    // 外接信号源（HDMI）期间暂停出题和拉回，切回安卓界面后由下一轮循环自动继续。
                    // 这里强制实时读取属性，避免用切换前的缓存把电视抢回安卓端。
                    val hdmiPaused = config.optBoolean("hdmi_pause", true) &&
                        HdmiState.isExternalInput(fresh = true)
                    if (dueNow && !hdmiPaused && !adminForeground) startSession(manual = false)
                    if (needPull && !hdmiPaused) bringQuizToFront()
                }
            } catch (_: Throwable) {
            }
            try {
                Thread.sleep(1000)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    /** 开启守护后重新计算下次出题时间；停用则清零。 */
    @Synchronized
    fun refreshSchedule(previousEnabled: Boolean? = null) {
        val config = repo.configSnapshot()
        if (!config.optBoolean("enabled")) {
            nextDue = 0
        } else if (previousEnabled != true) {
            nextDue = System.currentTimeMillis() + intervalMs(config) * 1000
        } else if (session == null) {
            nextDue = System.currentTimeMillis() + intervalMs(config) * 1000
        }
    }

    private fun intervalMs(config: JSONObject): Long {
        val seconds = if (config.optString("question_type") == "sudoku") {
            config.optLong("sudoku_interval", 900L)
        } else {
            config.optLong("interval", 600L)
        }
        return seconds.coerceIn(15L, 86400L)
    }

    private fun inSchedule(config: JSONObject): Boolean {
        if (!config.optBoolean("schedule_enabled")) return true
        val windows = config.optJSONArray("windows") ?: return true
        if (windows.length() == 0) return true
        val calendar = java.util.Calendar.getInstance()
        val now = calendar.get(java.util.Calendar.HOUR_OF_DAY) * 60 + calendar.get(java.util.Calendar.MINUTE)
        for (index in 0 until windows.length()) {
            val text = windows.optString(index)
            val parts = text.split("-")
            if (parts.size != 2) continue
            val start = parseClock(parts[0]) ?: continue
            val end = parseClock(parts[1]) ?: continue
            if (if (start <= end) now in start..end else (now >= start || now <= end)) return true
        }
        return false
    }

    private fun parseClock(text: String): Int? {
        val parts = text.trim().split(":")
        if (parts.size != 2) return null
        val hour = parts[0].toIntOrNull() ?: return null
        val minute = parts[1].toIntOrNull() ?: return null
        if (hour !in 0..23 || minute !in 0..59) return null
        return hour * 60 + minute
    }

    // ---------- 会话 ----------
    @Synchronized
    private fun pickSudokuLevel(config: JSONObject): String {
        if (config.optString("sudoku_level_mode", "fixed") != "ratio") {
            val fixed = config.optString("sudoku_level", "medium")
            return if (fixed in SudokuMeta.LEVELS) fixed else "medium"
        }
        val ratios = config.optJSONObject("sudoku_ratios")
        val weights = SudokuMeta.LEVELS.map { (ratios?.optInt(it, 0) ?: 0).coerceAtLeast(0) }
        val total = weights.sum()
        if (total <= 0) return "medium"
        var roll = java.util.Random().nextInt(total)
        for (index in weights.indices) {
            roll -= weights[index]
            if (roll < 0) return SudokuMeta.LEVELS[index]
        }
        return "medium"
    }

    fun startSession(manual: Boolean): Pair<Boolean, String> {
        if (UsageManager.instance?.blocksQuiz() == true) {
            return Pair(false, "今天的使用时间已用完")
        }
        if (session != null) {
            launchQuizActivity(ignoreHdmi = manual)
            return Pair(true, "")
        }
        val config = repo.configSnapshot()
        val session = Session(if (config.optString("question_type") == "sudoku") "sudoku" else config.optString("mode"))
        session.manual = manual
        if (session.mode == "sudoku") {
            try {
                session.game = SudokuGame(
                    config.optInt("sudoku_size", 9),
                    pickSudokuLevel(config),
                    config.optInt("sudoku_hints", 3)
                )
            } catch (e: Throwable) {
                return Pair(false, "数独生成失败：${e.message}")
            }
        } else {
            session.target = config.optInt("streak", 3)
            val count = if (session.mode == "group") config.optInt("group_size", 5) else 1
            val questions = mutableListOf<Question>()
            val seen = mutableSetOf<String>()
            for (i in 0 until count) {
                val question = pickQuestion(config, seen)
                if (question == null) break
                questions.add(question)
                seen.add(question.id)
            }
            if (questions.isEmpty()) {
                return Pair(false, "该年级/学期/单元暂无可出的题目")
            }
            session.questions = questions
            session.current = questions.first()
        }
        this.session = session
        nextDue = 0
        lastBringBackAt = System.currentTimeMillis()
        launchQuizActivity(ignoreHdmi = manual)
        notifyState()
        return Pair(true, "")
    }

    private fun pickQuestion(config: JSONObject, seen: MutableSet<String>): Question? {
        val wrongPool = repo.wrongQuestions(50).filter { it.id !in seen }
        if (wrongPool.isNotEmpty() && rng.nextInt(100) < 50) {
            return wrongPool[rng.nextInt(wrongPool.size)]
        }
        val chapters = config.optJSONArray("chapters")?.let { arr ->
            (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
        } ?: emptyList()
        val weights = config.optJSONArray("weights")?.let { arr ->
            (0 until minOf(3, arr.length())).map { arr.optInt(it, 1) }
        } ?: listOf(5, 3, 2)
        val question = bank.pick(
            config.optInt("grade", 3),
            config.optString("term", ""),
            chapters,
            weights,
            seen
        )
        if (question != null) return question
        return wrongPool.firstOrNull()
    }

    /** 弹题界面被切到后台（主页键、切换应用、切 HDMI）时调用。 */
    fun notifyQuizPaused() {
        quizPausedAt = System.currentTimeMillis()
    }

    /**
     * 把弹题界面拉回前台。force 用于主页键场景立即执行，
     * 普通场景在界面已显示时跳过。
     */
    @Synchronized
    fun bringQuizToFront(force: Boolean = false) {
        if (session == null) return
        // HDMI 暂停开启时，外接信号源期间不抢信号源，等用户切回安卓界面
        if (repo.configSnapshot().optBoolean("hdmi_pause", true) &&
            HdmiState.isExternalInput(fresh = true)
        ) return
        // 用户主动打开调试界面（ZeroTier / 仪表盘）时不打扰，避免 am start 被秒覆盖
        if (ForegroundTracker.isAdminActivity()) return
        if (!force && QuizActivity.isShowing) return
        val now = System.currentTimeMillis()
        if (now - lastBringBackAt < 1200) return
        lastBringBackAt = now
        launchQuizActivity(forceFront = true)
    }

    private fun launchQuizActivity(forceFront: Boolean = false, ignoreHdmi: Boolean = false) {
        mainHandler.post {
            try {
                // 外接信号源期间不启动界面、也不发全屏通知，避免把电视切回安卓
                if (!ignoreHdmi && repo.configSnapshot().optBoolean("hdmi_pause", true) &&
                    HdmiState.isExternalInput(fresh = true)
                ) return@post
                val intent = Intent(context, QuizActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    )
                }
                if (!forceFront) {
                    // 全屏通知：Android 10+ 限制后台启动 Activity，全屏 Intent 可正常拉起
                    val pending = PendingIntent.getActivity(
                        context, 2, intent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    val notification = NotificationCompat.Builder(context, QUIZ_CHANNEL_ID)
                        .setSmallIcon(R.drawable.ic_banner_logo)
                        .setContentTitle("该做题啦")
                        .setContentText("按确定键开始答题")
                        .setPriority(NotificationCompat.PRIORITY_HIGH)
                        .setCategory(NotificationCompat.CATEGORY_ALARM)
                        .setAutoCancel(true)
                        .setContentIntent(pending)
                        .setFullScreenIntent(pending, true)
                        .build()
                    val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    manager.notify(QUIZ_NOTIFICATION_ID, notification)
                }
                // 应用在前台时直接启动；后台被拦截时由全屏通知兜底
                try {
                    context.startActivity(intent)
                } catch (_: Throwable) {
                }
                // 被主页键切走后，把弹题所在任务重新提到最前
                if (forceFront) {
                    val task = QuizActivity.quizTaskId
                    if (task > 0) {
                        try {
                            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                            am.moveTaskToFront(task, ActivityManager.MOVE_TASK_NO_USER_ACTION)
                        } catch (_: Throwable) {
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun cancelQuizNotification() {
        try {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.cancel(QUIZ_NOTIFICATION_ID)
        } catch (_: Throwable) {
        }
    }

    private fun notifyState() {
        mainHandler.post { uiListener?.onStateChanged() }
    }

    private fun finishSession(success: Boolean, message: String) {
        val config = repo.configSnapshot()
        session = null
        nextDue = System.currentTimeMillis() + intervalMs(config) * 1000
        cancelQuizNotification()
        if (success) playTone(true) else playTone(false)
        mainHandler.post { uiListener?.onFinished(message, success) }
    }

    @Synchronized
    fun abort(reason: String): Boolean {
        if (session == null) return false
        finishSession(false, reason)
        return true
    }

    // ---------- 题库答题 ----------
    @Synchronized
    fun answer(index: Int): Pair<Boolean, String> {
        val current = session ?: return Pair(false, "当前没有题目")
        if (current.mode == "sudoku") return Pair(false, "数独请在电视上完成")
        if (current.solved) return Pair(true, "")
        if (index !in 0..3) return Pair(false, "答案序号不合法")
        val question = current.current ?: return Pair(false, "当前没有题目")
        val config = repo.configSnapshot()
        if (index == question.answerIndex) {
            if (!current.counted) {
                repo.recordAnswer(true)
                current.counted = true
            }
            current.solved = true
            if (current.mode == "single") {
                finishSession(true, "回答正确，已解锁")
                return Pair(true, "")
            }
            if (current.mode == "streak") {
                current.streak++
                if (current.streak >= current.target) {
                    finishSession(true, "连续答对 ${current.target} 题，已解锁")
                    return Pair(true, "")
                }
                loadNextQuestion(current, config)
                notifyState()
                return Pair(true, "")
            }
            // group
            current.correct++
            if (current.idx + 1 < current.questions.size) {
                current.idx++
                current.current = current.questions[current.idx]
                current.wrongOnCurrent = 0
                current.solved = false
                current.counted = false
                current.disabledOptions.clear()
                notifyState()
                return Pair(true, "")
            }
            val percent = if (current.questions.isEmpty()) 0
            else current.correct * 100 / current.questions.size
            if (percent >= config.optInt("pass_percent", 60)) {
                finishSession(true, "本组答对 $percent%，已通过")
            } else {
                finishSession(false, "本组答对 $percent%，未达到通过线")
            }
            return Pair(true, "")
        }

        // 答错
        if (!current.counted) {
            repo.recordAnswer(false)
            current.counted = true
            repo.addWrong(question)
        }
        current.wrongOnCurrent++
        current.disabledOptions.add(index)
        current.solved = false
        current.message = "答错了，再想一想"
        playTone(false)
        if (current.mode == "streak") current.streak = 0
        if (current.wrongOnCurrent >= 2) {
            if (current.mode == "group" && current.idx + 1 < current.questions.size) {
                current.idx++
                current.current = current.questions[current.idx]
                current.wrongOnCurrent = 0
                current.counted = false
                current.disabledOptions.clear()
            } else if (current.mode == "group") {
                val percent = if (current.questions.isEmpty()) 0
                else current.correct * 100 / current.questions.size
                finishSession(percent >= config.optInt("pass_percent", 60), "本组答对 $percent%")
                return Pair(true, "")
            } else {
                loadNextQuestion(current, config)
            }
        }
        notifyState()
        return Pair(true, "")
    }

    private fun loadNextQuestion(current: Session, config: JSONObject) {
        val seen = current.questions.map { it.id }.toMutableSet()
        val next = pickQuestion(config, seen)
        if (next != null) {
            if (current.mode == "streak") current.questions.add(next)
            current.current = next
            current.wrongOnCurrent = 0
            current.solved = false
            current.counted = false
            current.disabledOptions.clear()
            current.message = ""
        } else {
            finishSession(true, "没有更多题目，已结束")
        }
    }

    // ---------- 数独 ----------
    @Synchronized
    fun sudokuSelect(index: Int) {
        session?.game?.selectIndex(index)
        notifyState()
    }

    @Synchronized
    fun sudokuInput(value: Int) {
        val game = session?.game ?: return
        game.input(value)
        afterSudokuChange(game)
    }

    @Synchronized
    fun sudokuNotes(): Boolean = session?.game?.toggleNotes()?.also { notifyState() } ?: false

    @Synchronized
    fun sudokuErase() {
        val game = session?.game ?: return
        game.erase()
        notifyState()
    }

    @Synchronized
    fun sudokuUndo() {
        val game = session?.game ?: return
        game.undo()
        notifyState()
    }

    @Synchronized
    fun sudokuRedo() {
        val game = session?.game ?: return
        game.redoStep()
        notifyState()
    }

    @Synchronized
    fun sudokuHint() {
        val game = session?.game ?: return
        game.hint()
        afterSudokuChange(game)
    }

    @Synchronized
    fun sudokuClear() {
        val game = session?.game ?: return
        game.clear()
        notifyState()
    }

    @Synchronized
    fun sudokuReset() {
        val game = session?.game ?: return
        game.reset()
        notifyState()
    }

    private fun afterSudokuChange(game: SudokuGame) {
        if (game.finished) {
            val elapsed = game.elapsed().toInt()
            repo.recordSudoku(game.size, game.level, elapsed)
            notifyState()
            finishSession(true, "数独完成，用时 ${formatElapsed(elapsed)}")
        } else {
            notifyState()
        }
    }

    // ---------- 声音 ----------
    private fun playTone(correct: Boolean) {
        val config = repo.configSnapshot()
        if (!config.optBoolean("sound_enabled")) return
        try {
            val volume = (config.optInt("sound_volume", 100) * 0.8).toInt().coerceIn(0, 100)
            if (volume <= 0) return
            val tone = if (correct) {
                toneCorrect ?: ToneGenerator(AudioManager.STREAM_MUSIC, volume).also { toneCorrect = it }
            } else {
                toneWrong ?: ToneGenerator(AudioManager.STREAM_MUSIC, volume).also { toneWrong = it }
            }
            tone.startTone(
                if (correct) ToneGenerator.TONE_PROP_ACK else ToneGenerator.TONE_PROP_NACK,
                220
            )
        } catch (_: Throwable) {
        }
    }

    // ---------- 对外状态 ----------
    fun statusJson(): JSONObject {
        val config = repo.configSnapshot()
        val current = session
        val now = System.currentTimeMillis()
        val state = when {
            current != null -> "asking"
            config.optBoolean("enabled") -> "pending"
            else -> "off"
        }
        val remaining = if (current == null && config.optBoolean("enabled") && nextDue > 0) {
            ((nextDue - now) / 1000).coerceAtLeast(0).toInt()
        } else 0
        val progress = progressText(current)
        val currentJson = current?.current?.let { question ->
            JSONObject().apply {
                put("id", question.id)
                put("text", question.text)
                put("options", JSONArray(question.options))
                put("subject", question.subject)
                put("grade", question.grade)
                put("progress", progress)
            }
        }
        val sudokuJson = current?.game?.let { game ->
            JSONObject().apply {
                put("size", game.size)
                put("level", game.level)
                put("elapsed", game.elapsed().toInt())
                put("hints_left", game.hintsLeft)
                put("mistakes", game.mistakes)
                put("finished", game.finished)
            }
        }
        val safeConfig = JSONObject(config.toString()).also { it.remove("pin_hash") }
        return JSONObject().apply {
            put("ok", true)
            put("state", state)
            put("enabled", config.optBoolean("enabled"))
            put("next_due", if (nextDue > 0) nextDue / 1000 else 0)
            put("seconds_left", remaining)
            put("progress", progress)
            put("current", currentJson ?: JSONObject.NULL)
            put("sudoku", sudokuJson ?: JSONObject.NULL)
            put("today", repo.todayStats())
            put("stats", JSONObject().apply {
                put("total", repo.statsObject().optInt("total"))
                put("correct", repo.statsObject().optInt("correct"))
                put("best_streak", repo.bestStreak())
                put("last_unlock", repo.lastUnlock())
                put("sudoku", repo.statsObject().optJSONObject("sudoku") ?: JSONObject())
            })
            put("wrong_count", repo.wrongCount())
            put("pin_set", repo.pinSet())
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
            put("config", safeConfig)
            put("bank", safeBankInfo(config))
            put("bank_error", bank.lastError)
        }
    }

    private fun safeBankInfo(config: JSONObject): JSONObject = try {
        bank.info(config.optInt("grade", 3), config.optString("term", ""))
    } catch (_: Throwable) {
        JSONObject()
    }

    fun progressText(current: Session?): String {
        if (current == null) return ""
        if (current.mode == "sudoku") {
            val game = current.game ?: return ""
            return "数独 · ${game.sizeLabel} · ${game.levelLabel} · 提示剩余 ${game.hintsLeft}"
        }
        return when (current.mode) {
            "single" -> "单题模式 · 答对本题即可解锁"
            "streak" -> "连续答对 ${current.streak}/${current.target} 题"
            else -> "第 ${current.idx + 1}/${current.questions.size} 题 · 已答对 ${current.correct} 题 · 通过线 ${repo.configSnapshot().optInt("pass_percent", 60)}%"
        }
    }

    fun bankInfo(): JSONObject = safeBankInfo(repo.configSnapshot())

    fun setConfigAndRefresh(data: JSONObject): Pair<Boolean, String> {
        val before = repo.configSnapshot()
        val result = repo.updateConfig(data)
        if (!result.first) return result
        val after = repo.configSnapshot()
        if (!after.optBoolean("enabled") && session != null) {
            abort("弹题已关闭")
        }
        refreshSchedule(if (before.optBoolean("enabled")) true else null)
        return Pair(true, "")
    }

    fun skip(pin: String): Pair<Boolean, String> {
        if (repo.pinSet() && !repo.checkPin(pin)) return Pair(false, "家长密码不正确")
        if (session == null) return Pair(false, "当前没有题目")
        abort("已跳过本次弹题")
        return Pair(true, "")
    }

    fun clearWrong(pin: String): Pair<Boolean, String> {
        if (repo.pinSet() && !repo.checkPin(pin)) return Pair(false, "家长密码不正确")
        repo.clearWrong()
        return Pair(true, "")
    }

    fun formatElapsed(seconds: Int): String {
        val m = seconds / 60
        val s = seconds % 60
        return if (m > 0) "${m}分${s}秒" else "${s}秒"
    }

    fun todayLabel(): String =
        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date())
}
