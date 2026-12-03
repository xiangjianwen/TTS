package com.tts.server

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/** 电视端定时提醒：全屏显示，锁定期间不能关闭，支持遥控器拉回。 */
class ReminderActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_TEXT = "text"
        const val EXTRA_TITLE = "title"
        const val EXTRA_UNTIL = "until"
        const val EXTRA_TOTAL = "total"

        @Volatile
        var isShowing = false

        @Volatile
        var reminderTaskId = -1

        @Volatile
        private var instance: ReminderActivity? = null

        fun dismissStatic() {
            instance?.runOnUiThread {
                try {
                    instance?.finish()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private lateinit var tvTitle: TextView
    private lateinit var tvText: TextView
    private lateinit var tvCountdown: TextView
    private lateinit var tvHint: TextView
    private lateinit var btnClose: Button

    private val handler = Handler(Looper.getMainLooper())
    private val bringBack = Runnable {
        if (remainMillis() > 0 && QuizEngine.instance?.session == null && !isFinishing) {
            ReminderManager.instance?.bringToFront()
        }
    }

    private var text = ""
    private var title = "定时提醒"
    private var until = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
        )
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        setContentView(R.layout.activity_reminder)
        tvTitle = findViewById(R.id.tvReminderTitle)
        tvText = findViewById(R.id.tvReminderText)
        tvCountdown = findViewById(R.id.tvReminderCountdown)
        tvHint = findViewById(R.id.tvReminderHint)
        btnClose = findViewById(R.id.btnReminderClose)
        btnClose.isFocusable = false
        btnClose.setOnClickListener {
            if (remainMillis() <= 0) finish()
        }
        instance = this
        readIntent()
        ReminderManager.instance?.cancelNotification()
        render()
        handler.post(ticker)
    }

    override fun onNewIntent(intent: android.content.Intent?) {
        super.onNewIntent(intent)
        if (intent != null) setIntent(intent)
        readIntent()
        render()
    }

    override fun onResume() {
        super.onResume()
        isShowing = true
        reminderTaskId = taskId
        handler.removeCallbacks(bringBack)
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        isShowing = false
        handler.removeCallbacks(ticker)
        // 锁定期间按主页键/切换应用后拉回；答题时让答题界面优先
        if (remainMillis() > 0 && QuizEngine.instance?.session == null && !isFinishing) {
            handler.postDelayed(bringBack, 500)
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (remainMillis() > 0 && QuizEngine.instance?.session == null) {
            ReminderManager.instance?.bringToFront(force = true)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(bringBack)
        handler.removeCallbacks(ticker)
        isShowing = false
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK ||
            keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
            keyCode == KeyEvent.KEYCODE_ENTER ||
            keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
        ) {
            if (remainMillis() > 0) return true
            finish()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun readIntent() {
        text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
        title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "定时提醒" }
        until = intent.getLongExtra(EXTRA_UNTIL, 0L)
    }

    private val ticker = object : Runnable {
        override fun run() {
            render()
            if (!isFinishing) handler.postDelayed(this, 500)
        }
    }

    private fun render() {
        tvTitle.text = title
        tvText.text = text
        val remain = remainMillis()
        if (remain > 0) {
            val seconds = (remain / 1000).toInt()
            tvCountdown.visibility = View.VISIBLE
            tvCountdown.text = String.format("倒计时 %02d:%02d", seconds / 60, seconds % 60)
            tvHint.text = "倒计时结束后按 OK 或返回键关闭"
            btnClose.visibility = View.GONE
        } else {
            tvCountdown.visibility = View.GONE
            tvHint.text = "按 OK 或返回键关闭"
            btnClose.visibility = View.VISIBLE
        }
    }

    private fun remainMillis(): Long = (until - System.currentTimeMillis()).coerceAtLeast(0)
}
