package com.tts.server

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.util.Locale

/** 使用时长用完后的全屏锁定页，手机端加时/次日 0 点后自动解除。 */
class UsageLockActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_TEXT = "text"
        const val EXTRA_USED = "used"
        const val EXTRA_LIMIT = "limit"

        @Volatile
        var isShowing = false

        @Volatile
        var lockTaskId = -1

        @Volatile
        private var instance: UsageLockActivity? = null

        fun dismissStatic() {
            instance?.runOnUiThread {
                try {
                    instance?.finish()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val bringBack = Runnable {
        if (UsageManager.instance?.isLocking() == true &&
            QuizEngine.instance?.session == null && !isFinishing
        ) {
            UsageManager.instance?.bringToFront()
        }
    }

    private lateinit var tvText: TextView
    private lateinit var tvUsed: TextView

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

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(96, 64, 96, 64)
            setBackgroundColor(Color.parseColor("#0F172A"))
        }
        val tvTitle = TextView(this).apply {
            text = "使用时间已用完"
            setTextColor(Color.WHITE)
            setTextSize(34f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        tvText = TextView(this).apply {
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(22f)
            gravity = Gravity.CENTER
            setPadding(0, 32, 0, 0)
        }
        tvUsed = TextView(this).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(18f)
            gravity = Gravity.CENTER
            setPadding(0, 24, 0, 0)
        }
        val tvHint = TextView(this).apply {
            text = "明天 0 点自动恢复，或让家长在手机端加时。"
            setTextColor(Color.parseColor("#64748B"))
            setTextSize(16f)
            gravity = Gravity.CENTER
            setPadding(0, 40, 0, 0)
        }
        root.addView(tvTitle)
        root.addView(tvText)
        root.addView(tvUsed)
        root.addView(tvHint)
        setContentView(root)
        instance = this
        readIntent()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) setIntent(intent)
        readIntent()
    }

    override fun onResume() {
        super.onResume()
        isShowing = true
        lockTaskId = taskId
        handler.removeCallbacks(bringBack)
    }

    override fun onPause() {
        super.onPause()
        isShowing = false
        if (UsageManager.instance?.isLocking() == true &&
            QuizEngine.instance?.session == null && !isFinishing
        ) {
            handler.postDelayed(bringBack, 500)
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (UsageManager.instance?.isLocking() == true) {
            UsageManager.instance?.bringToFront()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(bringBack)
        isShowing = false
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_VOLUME_MUTE -> return super.onKeyDown(keyCode, event)
        }
        return true
    }

    private fun readIntent() {
        val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
            .ifBlank { "今天的使用时间已用完，请休息。" }
        val used = intent.getLongExtra(EXTRA_USED, 0L)
        val limit = intent.getLongExtra(EXTRA_LIMIT, 0L)
        tvText.text = text
        tvUsed.text = String.format(
            Locale.US, "今日已用 %s · 额度 %s",
            formatSeconds(used), formatSeconds(limit)
        )
    }

    private fun formatSeconds(seconds: Long): String {
        val total = seconds.coerceAtLeast(0L)
        val hours = total / 3600
        val minutes = (total % 3600) / 60
        return if (hours > 0) {
            String.format(Locale.US, "%d 小时 %02d 分", hours, minutes)
        } else {
            String.format(Locale.US, "%d 分钟", minutes)
        }
    }
}
