package com.tts.client

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 远程桌面：轮询服务端 JPEG 画面，触摸映射为鼠标事件，工具栏提供键盘与常用快捷键。
 */
class RemoteActivity : AppCompatActivity() {

    private lateinit var ivScreen: ImageView
    private lateinit var tvStatus: TextView
    private lateinit var etKeyboard: EditText
    private lateinit var barScroll: View
    private lateinit var btnShowBar: View
    private lateinit var btnQuality: View

    private val main = Handler(Looper.getMainLooper())
    private val frameExec = Executors.newSingleThreadExecutor()
    private val inputExec = Executors.newSingleThreadExecutor()
    private val running = AtomicBoolean(true)

    private var base = ""
    private var token = ""
    private var quality = 60
    private var maxWidth = 1280
    private var targetFps = 12

    private var screenW = 0
    private var screenH = 0
    private var latencyMs = 0L

    // ---------- 画面缩放与平移 ----------
    private val minScale = 1f
    private val maxScale = 5f
    private var baseScale = 1f            // 适应屏幕的基础缩放
    private var baseOffsetX = 0f          // 基础居中偏移
    private var baseOffsetY = 0f
    private var userScale = 1f            // 用户捏合缩放
    private var userTransX = 0f           // 用户平移
    private var userTransY = 0f
    private val drawMatrix = Matrix()

    private companion object {
        private const val MODE_NONE = 0
        private const val MODE_SINGLE = 1
        private const val MODE_ZOOM = 2
    }

    // ---------- 触摸状态 ----------
    private var mode = MODE_NONE
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var dragging = false
    private var longPressed = false
    private var movedFar = false
    private var lastMoveSentAt = 0L
    /** 超过该距离即视为拖动，同时取消长按判定。 */
    private val dragThresholdPx by lazy { 12 * resources.displayMetrics.density }

    // 双指缩放基准
    private var zoomStartDist = 0f
    private var zoomStartScale = 1f
    private var zoomStartMidX = 0f
    private var zoomStartMidY = 0f
    private var zoomStartTransX = 0f
    private var zoomStartTransY = 0f

    /** 长按判定：超过 500ms 未移动则视为右键单击。 */
    private val longPress = Runnable {
        if (movedFar || dragging) return@Runnable
        val point = mapPoint(downX, downY)
        if (point != null) {
            longPressed = true
            ivScreen.performHapticFeedback(
                android.view.HapticFeedbackConstants.LONG_PRESS
            )
            sendInput("click", point.first, point.second, "right")
        }
    }

    // 键盘增量发送
    private var lastSentText = ""
    private val flushText = Runnable { flushKeyboardText() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_remote)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enterImmersive()

        base = RemoteApi.normalizeBase(intent.getStringExtra("address").orEmpty())
        token = intent.getStringExtra("token").orEmpty()
        if (base.isEmpty()) {
            finish()
            return
        }

        bindViews()
        setupTouch()
        setupKeyboard()
        updateStatus()
        startPreview()
    }

    private fun bindViews() {
        ivScreen = findViewById(R.id.ivScreen)
        ivScreen.scaleType = ImageView.ScaleType.MATRIX
        ivScreen.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            computeBase()
            applyMatrix()
        }
        tvStatus = findViewById(R.id.tvRemoteStatus)
        etKeyboard = findViewById(R.id.etKeyboard)
        barScroll = findViewById(R.id.barScroll)
        btnShowBar = findViewById(R.id.btnShowBar)
        btnQuality = findViewById(R.id.btnQuality)

        findViewById<View>(R.id.btnKeyboard).setOnClickListener { openKeyboard() }
        findViewById<View>(R.id.btnRightClick).setOnClickListener {
            val point = mapPoint(lastX, lastY) ?: mapPoint(ivScreen.width / 2f, ivScreen.height / 2f)
            if (point != null) sendInput("click", point.first, point.second, "right")
        }
        findViewById<View>(R.id.btnWheelUp).setOnClickListener { sendInput("scroll", null, null, null, 420) }
        findViewById<View>(R.id.btnWheelDown).setOnClickListener { sendInput("scroll", null, null, null, -420) }
        findViewById<View>(R.id.btnEsc).setOnClickListener { sendKey("esc") }
        findViewById<View>(R.id.btnEnter).setOnClickListener { sendKey("enter") }
        findViewById<View>(R.id.btnWin).setOnClickListener { sendKey("win") }
        findViewById<View>(R.id.btnAltTab).setOnClickListener { sendKeys("alt", "tab") }
        btnQuality.setOnClickListener { cycleQuality() }
        findViewById<View>(R.id.btnHideBar).setOnClickListener {
            barScroll.visibility = View.GONE
            tvStatus.visibility = View.GONE
            btnShowBar.visibility = View.VISIBLE
        }
        btnShowBar.setOnClickListener {
            barScroll.visibility = View.VISIBLE
            tvStatus.visibility = View.VISIBLE
            btnShowBar.visibility = View.GONE
        }
        findViewById<View>(R.id.btnClose).setOnClickListener { finish() }
    }

    private fun enterImmersive() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    // ---------- 画面 ----------

    private fun startPreview() {
        frameExec.execute {
            while (running.get()) {
                val started = System.currentTimeMillis()
                val result = runCatching {
                    RemoteApi.fetchFrame(base, token, quality, maxWidth, 6000)
                }
                val frame = result.getOrNull()
                if (frame == null) {
                    val reason = result.exceptionOrNull()?.let {
                        it.message ?: it.javaClass.simpleName
                    }
                    main.post {
                        updateStatus(
                            if (reason.isNullOrBlank()) "连接中断，重试中…"
                            else "连接中断（$reason），重试中…"
                        )
                    }
                    sleepQuietly(700)
                    continue
                }
                val bitmap = runCatching {
                    BitmapFactory.decodeByteArray(frame.bytes, 0, frame.bytes.size)
                }.getOrNull()
                latencyMs = System.currentTimeMillis() - started
                if (bitmap != null) {
                    main.post {
                        if (!running.get()) return@post
                        val dimsChanged = screenW != bitmap.width || screenH != bitmap.height
                        screenW = bitmap.width
                        screenH = bitmap.height
                        ivScreen.setImageBitmap(bitmap)
                        computeBase()
                        if (dimsChanged) {
                            // 画面尺寸变化时回到适应屏幕，避免错位
                            userScale = 1f
                            userTransX = 0f
                            userTransY = 0f
                        }
                        clampTranslate()
                        applyMatrix()
                        updateStatus("$base · ${bitmap.width}×${bitmap.height} · " +
                            "约 ${1000 / maxOf(16L, latencyMs + 16)} fps · ${latencyMs}ms")
                    }
                }
                val delay = 1000L / targetFps - (System.currentTimeMillis() - started)
                sleepQuietly(if (delay > 0) delay else 16)
            }
        }
    }

    private fun updateStatus(fallback: String? = null) {
        if (fallback != null) {
            tvStatus.text = fallback
            return
        }
        val resolution = if (screenW > 0) "${screenW}×${screenH}" else "等待画面"
        tvStatus.text = "$base · $resolution"
    }

    // ---------- 画面矩阵 ----------

    private fun computeBase() {
        val viewW = ivScreen.width
        val viewH = ivScreen.height
        if (viewW > 0 && viewH > 0 && screenW > 0 && screenH > 0) {
            baseScale = minOf(viewW.toFloat() / screenW, viewH.toFloat() / screenH)
            baseOffsetX = (viewW - screenW * baseScale) / 2f
            baseOffsetY = (viewH - screenH * baseScale) / 2f
        } else {
            baseScale = 1f
            baseOffsetX = 0f
            baseOffsetY = 0f
        }
    }

    private fun applyMatrix() {
        val s = baseScale * userScale
        drawMatrix.reset()
        drawMatrix.setScale(s, s)
        drawMatrix.postTranslate(baseOffsetX + userTransX, baseOffsetY + userTransY)
        ivScreen.imageMatrix = drawMatrix
    }

    private fun clampTranslate() {
        val viewW = ivScreen.width
        val viewH = ivScreen.height
        val imgW = screenW * baseScale * userScale
        val imgH = screenH * baseScale * userScale
        if (imgW <= viewW) {
            userTransX = (viewW - imgW) / 2f - baseOffsetX
        } else {
            val lo = viewW - imgW - baseOffsetX
            val hi = -baseOffsetX
            if (userTransX < lo) userTransX = lo else if (userTransX > hi) userTransX = hi
        }
        if (imgH <= viewH) {
            userTransY = (viewH - imgH) / 2f - baseOffsetY
        } else {
            val lo = viewH - imgH - baseOffsetY
            val hi = -baseOffsetY
            if (userTransY < lo) userTransY = lo else if (userTransY > hi) userTransY = hi
        }
    }

    // ---------- 触摸 ----------

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouch() {
        ivScreen.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    mode = MODE_SINGLE
                    downX = event.x
                    downY = event.y
                    lastX = event.x
                    lastY = event.y
                    dragging = false
                    longPressed = false
                    movedFar = false
                    main.postDelayed(longPress, 500)
                    true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    // 第二根手指按下：进入缩放模式
                    if (event.pointerCount >= 2) {
                        mode = MODE_ZOOM
                        main.removeCallbacks(longPress)
                        dragging = false
                        movedFar = false
                        zoomStartDist = pointerDistance(event)
                        zoomStartScale = userScale
                        zoomStartMidX = (event.getX(0) + event.getX(1)) / 2f
                        zoomStartMidY = (event.getY(0) + event.getY(1)) / 2f
                        zoomStartTransX = userTransX
                        zoomStartTransY = userTransY
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (mode == MODE_ZOOM && event.pointerCount >= 2) {
                        val dist = pointerDistance(event)
                        if (zoomStartDist > 0f) {
                            userScale = (zoomStartScale * dist / zoomStartDist)
                                .coerceIn(minScale, maxScale)
                        }
                        val midX = (event.getX(0) + event.getX(1)) / 2f
                        val midY = (event.getY(0) + event.getY(1)) / 2f
                        userTransX = zoomStartTransX + (midX - zoomStartMidX)
                        userTransY = zoomStartTransY + (midY - zoomStartMidY)
                        clampTranslate()
                        applyMatrix()
                    } else if (mode == MODE_SINGLE) {
                        // 单指：以按下点为基准判断是否拖动
                        if (!movedFar && !longPressed &&
                            Math.hypot(
                                (event.x - downX).toDouble(),
                                (event.y - downY).toDouble()
                            ) > dragThresholdPx
                        ) {
                            movedFar = true
                            main.removeCallbacks(longPress)
                        }
                        if (movedFar && !longPressed) {
                            if (userScale > 1.01f) {
                                // 已放大：单指拖动平移画面
                                userTransX += event.x - lastX
                                userTransY += event.y - lastY
                                clampTranslate()
                                applyMatrix()
                            } else {
                                // 适应屏幕：单指拖动映射为远程鼠标拖动
                                val point = mapPoint(event.x, event.y)
                                    ?: run { lastX = event.x; lastY = event.y; return@setOnTouchListener true }
                                val now = System.currentTimeMillis()
                                if (!dragging) {
                                    dragging = true
                                    lastMoveSentAt = now
                                    sendInput("down", point.first, point.second, "left")
                                } else if (now - lastMoveSentAt >= 45) {
                                    lastMoveSentAt = now
                                    sendInput("move", point.first, point.second, null)
                                }
                            }
                        }
                        lastX = event.x
                        lastY = event.y
                    }
                    true
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    // 一根手指抬起，回到单指模式，用剩余手指重置基准
                    val remaining = if (event.actionIndex == 0) 1 else 0
                    if (remaining < event.pointerCount) {
                        downX = event.getX(remaining)
                        downY = event.getY(remaining)
                        lastX = downX
                        lastY = downY
                    }
                    mode = MODE_SINGLE
                    dragging = false
                    longPressed = false
                    movedFar = false
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    main.removeCallbacks(longPress)
                    if (mode == MODE_SINGLE) {
                        if (dragging) {
                            val point = mapPoint(event.x, event.y)
                            if (point != null) {
                                sendInput("up", point.first, point.second, "left")
                            } else {
                                sendInput("up", null, null, "left")
                            }
                            dragging = false
                        } else if (!longPressed && !movedFar) {
                            // 短按：在按下位置发送左键单击
                            val point = mapPoint(downX, downY)
                            if (point != null) sendInput("click", point.first, point.second, "left")
                        }
                    }
                    mode = MODE_NONE
                    true
                }
                else -> false
            }
        }
    }

    private fun pointerDistance(event: MotionEvent): Float {
        if (event.pointerCount < 2) return 0f
        val dx = event.getX(0) - event.getX(1)
        val dy = event.getY(0) - event.getY(1)
        return Math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
    }

    /** 视图坐标 → 归一化桌面坐标；落在画面外返回 null。已考虑缩放和平移。 */
    private fun mapPoint(x: Float, y: Float): Pair<Float, Float>? {
        if (screenW <= 0 || screenH <= 0) return null
        val left = baseOffsetX + userTransX
        val top = baseOffsetY + userTransY
        val scale = baseScale * userScale
        val imgW = screenW * scale
        val imgH = screenH * scale
        if (x < left || x > left + imgW || y < top || y > top + imgH) return null
        val bx = (x - left) / scale
        val by = (y - top) / scale
        return (bx / screenW).coerceIn(0f, 1f) to (by / screenH).coerceIn(0f, 1f)
    }

    // ---------- 输入发送 ----------

    private fun sendInput(
        type: String,
        x: Float?,
        y: Float?,
        button: String?,
        delta: Int? = null
    ) {
        val json = JSONObject().put("type", type)
        if (x != null && y != null) {
            json.put("x", x.toDouble())
            json.put("y", y.toDouble())
        }
        if (button != null) json.put("button", button)
        if (delta != null) json.put("delta", delta)
        val body = json.toString()
        inputExec.execute { runCatching { RemoteApi.post(base, "/rc/input", token, body) } }
    }

    private fun sendKey(name: String) {
        inputExec.execute { runCatching { RemoteApi.sendKey(base, token, 1, name) } }
    }

    private fun sendKeys(vararg names: String) {
        inputExec.execute { runCatching { RemoteApi.sendKey(base, token, 1, *names) } }
    }

    private fun cycleQuality() {
        quality = when (quality) {
            40 -> 60
            60 -> 80
            else -> 40
        }
        (btnQuality as? android.widget.Button)?.text = "${getString(R.string.remote_quality)} $quality"
        updateStatus()
    }

    // ---------- 键盘 ----------

    private fun setupKeyboard() {
        etKeyboard.setText("")
        etKeyboard.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                main.removeCallbacks(flushText)
                main.postDelayed(flushText, 350)
            }
        })
    }

    private fun openKeyboard() {
        etKeyboard.requestFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(etKeyboard, InputMethodManager.SHOW_IMPLICIT)
    }

    /** 把输入框变化折算成“退格 N 次 + 追加文本”，避免整段重复输入。 */
    private fun flushKeyboardText() {
        val current = etKeyboard.text?.toString().orEmpty()
        if (current == lastSentText) return
        val previous = lastSentText
        var common = 0
        val limit = minOf(current.length, previous.length)
        while (common < limit && current[common] == previous[common]) common++
        val backspaces = previous.length - common
        val addition = current.substring(common)
        lastSentText = current
        inputExec.execute {
            if (backspaces > 0) {
                runCatching { RemoteApi.sendKey(base, token, backspaces, "backspace") }
            }
            if (addition.isNotEmpty()) {
                runCatching { RemoteApi.sendText(base, token, addition) }
            }
        }
    }

    // ---------- 生命周期 ----------

    override fun onDestroy() {
        running.set(false)
        main.removeCallbacks(longPress)
        main.removeCallbacks(flushText)
        frameExec.shutdownNow()
        inputExec.shutdownNow()
        super.onDestroy()
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }
}
