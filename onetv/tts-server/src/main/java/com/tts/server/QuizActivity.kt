package com.tts.server

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/** 电视端全屏弹题：题库四选一或数独，遥控器即可完成。 */
class QuizActivity : AppCompatActivity(), QuizEngine.UiListener {

    private lateinit var engine: QuizEngine
    private lateinit var bankPanel: LinearLayout
    private lateinit var sudokuPanel: LinearLayout
    private lateinit var tvTitle: TextView
    private lateinit var tvProgress: TextView
    private lateinit var tvQuestion: TextView
    private lateinit var tvMessage: TextView
    private lateinit var sudokuView: SudokuView
    private lateinit var numberBar: SudokuNumberBar
    private lateinit var tvSudokuInfo: TextView
    private lateinit var tvTimer: TextView
    private lateinit var tvSudokuMessage: TextView
    private lateinit var btnNotes: Button
    private lateinit var btnHint: Button
    private lateinit var btnUndo: Button
    private lateinit var btnRedo: Button
    private val options = mutableListOf<Button>()
    private var closing = false
    private val handler = Handler(Looper.getMainLooper())
    private val bringBack = Runnable {
        if (!closing && QuizEngine.instance?.session != null) {
            QuizEngine.instance?.bringQuizToFront()
        }
    }
    private val ticker = object : Runnable {
        override fun run() {
            updateTimer()
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
        setContentView(R.layout.activity_quiz)

        engine = QuizEngine.instance ?: run {
            finish()
            return
        }
        engine.cancelQuizNotification()

        bankPanel = findViewById(R.id.bankPanel)
        sudokuPanel = findViewById(R.id.sudokuPanel)
        tvTitle = findViewById(R.id.tvTitle)
        tvProgress = findViewById(R.id.tvProgress)
        tvQuestion = findViewById(R.id.tvQuestion)
        tvMessage = findViewById(R.id.tvMessage)
        sudokuView = findViewById(R.id.sudokuView)
        numberBar = findViewById(R.id.sudokuNumberBar)
        tvSudokuInfo = findViewById(R.id.tvSudokuInfo)
        tvTimer = findViewById(R.id.tvTimer)
        tvSudokuMessage = findViewById(R.id.tvSudokuMessage)
        btnNotes = findViewById(R.id.btnNotes)
        btnHint = findViewById(R.id.btnHint)
        btnUndo = findViewById(R.id.btnUndo)
        btnRedo = findViewById(R.id.btnRedo)

        options.add(findViewById(R.id.option0))
        options.add(findViewById(R.id.option1))
        options.add(findViewById(R.id.option2))
        options.add(findViewById(R.id.option3))
        options.forEachIndexed { index, button ->
            button.setOnClickListener { engine.answer(index) }
        }

        sudokuView.onSelectionChanged = { updateSudokuInfo() }
        sudokuView.onConfirm = { openNumberBar() }
        sudokuView.onExitRight = { btnNotes.requestFocus() }
        numberBar.onPick = { applyNumberItem(it) }
        btnNotes.setOnClickListener {
            engine.sudokuNotes()
            currentSession()?.game?.let { if (numberBar.isOpen) numberBar.updateNotes(it.notesMode) }
        }
        findViewById<Button>(R.id.btnErase).setOnClickListener { engine.sudokuErase() }
        btnUndo.setOnClickListener { engine.sudokuUndo() }
        btnRedo.setOnClickListener { engine.sudokuRedo() }
        btnHint.setOnClickListener { engine.sudokuHint() }
        findViewById<Button>(R.id.btnClear).setOnClickListener { engine.sudokuClear() }
        findViewById<Button>(R.id.btnReset).setOnClickListener { engine.sudokuReset() }

        // 电视端焦点提示：放大并提亮当前按钮
        val controls = listOf(
            btnNotes,
            findViewById<Button>(R.id.btnErase),
            btnUndo,
            btnRedo,
            btnHint,
            findViewById<Button>(R.id.btnClear),
            findViewById<Button>(R.id.btnReset)
        )
        for (control in controls) {
            control.setOnFocusChangeListener { view, hasFocus ->
                view.animate()
                    .scaleX(if (hasFocus) 1.08f else 1f)
                    .scaleY(if (hasFocus) 1.08f else 1f)
                    .setDuration(120)
                    .start()
                view.alpha = if (hasFocus) 1f else 0.82f
            }
        }

        render()
    }

    override fun onResume() {
        super.onResume()
        if (!::engine.isInitialized) return
        isShowing = true
        quizTaskId = taskId
        handler.removeCallbacks(bringBack)
        engine.uiListener = this
        handler.removeCallbacks(ticker)
        handler.post(ticker)
        render()
    }

    override fun onPause() {
        super.onPause()
        isShowing = false
        numberBar.hide()
        if (::engine.isInitialized && engine.uiListener === this) {
            engine.uiListener = null
        }
        handler.removeCallbacks(ticker)
        // 按主页键/切换应用后延迟拉回；切到 HDMI 信号源时不拉回
        if (!closing && QuizEngine.instance?.session != null) {
            engine.notifyQuizPaused()
            handler.postDelayed(bringBack, 2200)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(bringBack)
        handler.removeCallbacks(ticker)
        isShowing = false
        super.onDestroy()
    }

    override fun onNewIntent(intent: android.content.Intent?) {
        super.onNewIntent(intent)
        render()
    }

    private fun currentSession(): QuizEngine.Session? = engine.session

    private fun render() {
        val session = currentSession() ?: run {
            finish()
            return
        }
        if (session.mode == "sudoku") {
            bankPanel.visibility = View.GONE
            sudokuPanel.visibility = View.VISIBLE
            renderSudoku(session)
        } else {
            bankPanel.visibility = View.VISIBLE
            sudokuPanel.visibility = View.GONE
            renderBank(session)
        }
    }

    private fun renderBank(session: QuizEngine.Session) {
        tvTitle.text = if (session.manual) "练习弹题" else "弹题时间到"
        tvProgress.text = engine.progressText(session)
        val question = session.current ?: run {
            finish()
            return
        }
        tvQuestion.text = question.text
        for ((index, button) in options.withIndex()) {
            val text = question.options.getOrElse(index) { "" }
            button.text = text.ifBlank { "（无选项）" }
            button.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
            button.isEnabled = !session.solved && index !in session.disabledOptions
            button.alpha = if (button.isEnabled) 1f else 0.45f
        }
        val message = when {
            session.solved -> "回答正确！"
            session.message.isNotEmpty() -> session.message
            else -> ""
        }
        tvMessage.text = message
        tvMessage.setTextColor(
            if (session.solved) 0xFF34D399.toInt() else 0xFF38BDF8.toInt()
        )
        if (session.solved) {
            options.forEach { it.isEnabled = false }
        }
        // 初始焦点落在第一个可用选项，便于遥控器直接作答
        if (window.currentFocus == null) {
            options.firstOrNull { it.isEnabled && it.visibility == View.VISIBLE }?.requestFocus()
        }
    }

    private fun renderSudoku(session: QuizEngine.Session) {
        val game = session.game ?: run {
            finish()
            return
        }
        tvTitle.text = "数独时间"
        sudokuView.bind(game)
        updateSudokuInfo()
        updateTimer()
        btnNotes.text = if (game.notesMode) "笔记:开" else "笔记"
        btnNotes.setTextColor(if (game.notesMode) 0xFFF59E0B.toInt() else 0xFFE2E8F0.toInt())
        btnHint.text = "提示 ${game.hintsLeft}"
        btnHint.isEnabled = !game.finished
        btnUndo.isEnabled = !game.finished
        btnRedo.isEnabled = !game.finished
        tvSudokuMessage.text = when {
            game.finished -> "完成！"
            game.lastConflict -> "有重复数字，请检查"
            else -> "OK 选数字 · 右键进按钮 · 返回 撤销 · 0 擦除"
        }
        tvSudokuMessage.setTextColor(
            if (game.lastConflict) 0xFFF87171.toInt() else 0xFF94A3B8.toInt()
        )
        if (game.finished) numberBar.hide()
        if (window.currentFocus == null) sudokuView.requestFocus()
    }

    private fun openNumberBar() {
        val game = currentSession()?.game ?: return
        if (game.finished) return
        val index = game.selected
        val value = if (index != null) game.grid.getOrElse(index) { 0 } else 0
        numberBar.show(game.size, game.notesMode, value)
    }

    private fun applyNumberItem(item: SudokuNumberBar.Item) {
        when (item.kind) {
            SudokuNumberBar.KIND_NUMBER -> {
                engine.sudokuInput(item.value)
                numberBar.hide()
            }
            SudokuNumberBar.KIND_ERASE -> {
                engine.sudokuErase()
                numberBar.hide()
            }
            SudokuNumberBar.KIND_NOTES -> {
                engine.sudokuNotes()
                val notesMode = currentSession()?.game?.notesMode ?: false
                numberBar.updateNotes(notesMode)
            }
        }
        sudokuView.requestFocus()
    }

    private fun updateSudokuInfo() {
        val game = currentSession()?.game ?: return
        tvSudokuInfo.text =
            "${game.sizeLabel} · ${game.levelLabel} · 提示 ${game.hintsLeft}/${game.hintsLimit} · 错误 ${game.mistakes}"
        if (numberBar.isOpen) numberBar.updateNotes(game.notesMode)
        sudokuView.refresh()
    }

    private fun updateTimer() {
        val session = currentSession() ?: return
        if (session.mode != "sudoku") return
        val elapsed = session.game?.elapsed()?.toInt() ?: 0
        tvTimer.text = String.format("%02d:%02d", elapsed / 60, elapsed % 60)
    }

    override fun onStateChanged() {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) render()
        }
    }

    override fun onFinished(message: String, success: Boolean) {
        runOnUiThread {
            if (isFinishing || isDestroyed || closing) return@runOnUiThread
            closing = true
            tvMessage.text = message
            tvMessage.setTextColor(
                if (success) 0xFF34D399.toInt() else 0xFFF87171.toInt()
            )
            tvSudokuMessage.text = message
            handler.postDelayed({ if (!isFinishing) finish() }, 1000)
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val session = currentSession()
        if (session?.mode == "sudoku" && numberBar.isOpen && event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    numberBar.move(-1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    numberBar.move(1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    // 上下键关闭浮条，交还棋盘移动光标
                    numberBar.hide()
                    return super.dispatchKeyEvent(event)
                }
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (event.repeatCount == 0) {
                        numberBar.current()?.let { applyNumberItem(it) }
                    }
                    return true
                }
                KeyEvent.KEYCODE_BACK -> {
                    numberBar.hide()
                    return true
                }
                KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_NUMPAD_0 -> {
                    engine.sudokuErase()
                    numberBar.hide()
                    return true
                }
                else -> {
                    val size = session.game?.size ?: 9
                    val value = when (event.keyCode) {
                        in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_9 ->
                            event.keyCode - KeyEvent.KEYCODE_0
                        in KeyEvent.KEYCODE_NUMPAD_1..KeyEvent.KEYCODE_NUMPAD_9 ->
                            event.keyCode - KeyEvent.KEYCODE_NUMPAD_0
                        else -> -1
                    }
                    if (value in 1..size) {
                        engine.sudokuInput(value)
                        numberBar.hide()
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val session = currentSession()
        if (session?.mode == "sudoku") {
            val size = session.game?.size ?: 9
            val value = when (keyCode) {
                in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> keyCode - KeyEvent.KEYCODE_0
                in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> keyCode - KeyEvent.KEYCODE_NUMPAD_0
                else -> -1
            }
            if (value == 0) {
                engine.sudokuErase()
                return true
            }
            if (value in 1..size) {
                engine.sudokuInput(value)
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_MENU) {
                engine.sudokuHint()
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                engine.sudokuUndo()
                return true
            }
        }
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            // 题库题不允许直接退出，避免绕过弹题
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val session = currentSession()
        if (session?.mode == "sudoku") engine.sudokuUndo()
    }

    companion object {
        /** 当前弹题界面是否在前台，供守护逻辑判断是否需要拉回。 */
        @Volatile var isShowing = false
        /** 弹题界面所在任务，按主页键后用于 moveTaskToFront。 */
        @Volatile var quizTaskId = -1
    }
}
