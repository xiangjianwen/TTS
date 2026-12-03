package com.tts.client

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.NestedScrollView
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.ArrayList
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var etAddress: TextInputEditText
    private lateinit var etToken: TextInputEditText
    private lateinit var etText: TextInputEditText
    private lateinit var tvStatus: TextView
    private lateinit var tvLog: TextView
    private lateinit var tvRate: TextView
    private lateinit var tvVolume: TextView
    private lateinit var spVoice: Spinner
    private lateinit var spAddressHistory: Spinner
    private lateinit var sbRate: SeekBar
    private lateinit var sbVolume: SeekBar
    private lateinit var btnTest: MaterialButton
    private lateinit var btnSend: MaterialButton
    private lateinit var btnClear: MaterialButton
    private lateinit var btnStop: MaterialButton
    private lateinit var btnModeSwitch: MaterialButton
    private lateinit var btnHoldSpeak: MaterialButton
    private lateinit var btnHoldVoiceMsg: MaterialButton
    private lateinit var etCommand: TextInputEditText
    private lateinit var spShell: Spinner
    private lateinit var btnExec: MaterialButton
    private lateinit var btnCmdClear: MaterialButton
    private lateinit var btnAdbRestart: MaterialButton
    private lateinit var btnAdbStatus: MaterialButton
    private lateinit var btnUpload: MaterialButton
    private lateinit var btnDownload: MaterialButton
    private lateinit var etReminderText: TextInputEditText
    private lateinit var etReminderLock: TextInputEditText
    private lateinit var spReminderRepeat: Spinner
    private lateinit var btnReminderTime: MaterialButton
    private lateinit var btnReminderDate: MaterialButton
    private lateinit var btnReminderAdd: MaterialButton
    private lateinit var tilText: TextInputLayout
    private lateinit var logScroll: NestedScrollView

    // 弹题守护
    private lateinit var tvQuizStatus: TextView
    private lateinit var swQuizEnabled: SwitchMaterial
    private lateinit var swQuizLock: SwitchMaterial
    private lateinit var swQuizPractice: SwitchMaterial
    private lateinit var swQuizSchedule: SwitchMaterial
    private lateinit var swQuizAppFilter: SwitchMaterial
    private lateinit var swQuizSound: SwitchMaterial
    private lateinit var swQuizHdmi: SwitchMaterial
    private lateinit var etQuizApps: TextInputEditText
    private lateinit var tvQuizForeground: TextView
    private lateinit var sbQuizVolume: android.widget.SeekBar
    private lateinit var tvQuizVolume: TextView
    private lateinit var tvQuizSoundCorrect: TextView
    private lateinit var tvQuizSoundWrong: TextView
    private var pendingSoundKind = ""
    private lateinit var spQuizInterval: Spinner
    private lateinit var spQuizType: Spinner
    private lateinit var spQuizSudokuSize: Spinner
    private lateinit var spQuizSudokuLevel: Spinner
    private lateinit var spQuizSudokuMode: Spinner
    private lateinit var spQuizSudokuInterval: Spinner
    private lateinit var rowQuizSudoku: android.widget.LinearLayout
    private lateinit var rowQuizSudokuMode: android.widget.LinearLayout
    private lateinit var rowQuizSudokuRatio: android.widget.LinearLayout
    private lateinit var tvSudokuRatioHint: TextView
    private lateinit var etSudokuRatioEntry: android.widget.EditText
    private lateinit var etSudokuRatioEasy: android.widget.EditText
    private lateinit var etSudokuRatioMedium: android.widget.EditText
    private lateinit var etSudokuRatioHard: android.widget.EditText
    private lateinit var spQuizGrade: Spinner
    private lateinit var spQuizTerm: Spinner
    private lateinit var spQuizMode: Spinner
    private lateinit var btnQuizChapter: MaterialButton
    private lateinit var etQuizStreak: TextInputEditText
    private lateinit var etQuizGroupSize: TextInputEditText
    private lateinit var etQuizPass: TextInputEditText
    private lateinit var etQuizWeights: TextInputEditText
    private lateinit var etQuizWindows: TextInputEditText
    private lateinit var etQuizOldPin: TextInputEditText
    private lateinit var etQuizNewPin: TextInputEditText
    private lateinit var btnQuizSave: MaterialButton
    private lateinit var btnQuizNow: MaterialButton
    private lateinit var btnQuizSkip: MaterialButton
    private lateinit var btnQuizPinSet: MaterialButton
    private lateinit var btnQuizRefresh: MaterialButton
    private lateinit var btnQuizBank: MaterialButton

    // 间隔 1~30 分钟，步长 1 分钟
    private val quizIntervals = IntArray(30) { (it + 1) * 60 }
    private val quizTypes = arrayOf("bank", "sudoku")
    private val sudokuSizes = intArrayOf(4, 6, 9)
    private val sudokuLevels = arrayOf("entry", "easy", "medium", "hard")
    private val sudokuModes = arrayOf("fixed", "ratio")
    private val sudokuIntervals = IntArray(60) { (it + 1) * 60 }
    private val quizModes = arrayOf("single", "streak", "group")
    private val quizTerms = arrayOf("", "上", "下")
    private var quizChapters = mutableListOf<String>()
    private val selectedChapters = linkedSetOf<String>()
    private var applyingQuiz = false

    private val io = Executors.newSingleThreadExecutor()
    private val execIo = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val voiceNames = mutableListOf<String>()
    private val voiceAdapter by lazy {
        ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            mutableListOf(getString(R.string.default_voice))
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
    }
    private val addressHistory = mutableListOf<String>()
    private val addressHistoryAdapter by lazy {
        ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            mutableListOf<String>()
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
    }
    private val prefs by lazy { getSharedPreferences("client_settings", MODE_PRIVATE) }
    private val timeFormat by lazy { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    private val tempAudioFile by lazy { File(cacheDir, "tts_record.wav") }
    private val VOICE_SAMPLE_RATE = 16000

    private var savedVoice = ""
    private var connected = false
    private var destroyed = false
    private var voiceMode = false
    private var speechRecognizer: SpeechRecognizer? = null
    private var recognitionIntent: Intent? = null
    private var partialText = ""
    private var finalText = ""
    private var isRecording = false
    private var audioRecord: AudioRecord? = null
    private var recordThread: Thread? = null
    private var isRecordingVoiceMsg = false

    // 定时提醒：日期 + 时分 + 重复方式
    private var reminderDate = ""
    private var reminderHour = 0
    private var reminderMinute = 0

    // 休息时段
    private lateinit var etRestText: TextInputEditText
    private lateinit var swRestEnabled: SwitchMaterial
    private lateinit var tvRestStatus: TextView
    private lateinit var llRestDays: android.widget.LinearLayout
    private lateinit var llRestWindows: android.widget.LinearLayout
    private lateinit var btnRestSave: MaterialButton
    private val restDayBoxes = mutableListOf<android.widget.CheckBox>()
    private val restWindows = mutableListOf<Pair<Int, Int>>()
    private var restApplying = false

    private lateinit var etUsageLimit: TextInputEditText
    private lateinit var etUsageText: TextInputEditText
    private lateinit var swUsageEnabled: SwitchMaterial
    private lateinit var swUsageAllowQuiz: SwitchMaterial
    private lateinit var tvUsageStatus: TextView
    private lateinit var tvUsageHistory: TextView
    private lateinit var llUsageDays: android.widget.LinearLayout
    private lateinit var btnUsageSave: MaterialButton
    private val usageDayBoxes = mutableListOf<android.widget.CheckBox>()
    private var usageApplying = false

    private val pollRunnable: Runnable = Runnable { pollStatus() }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            voiceMode = true
            updateModeUI()
            hideKeyboard()
        } else {
            log("需要麦克风权限才能使用语音输入")
            voiceMode = false
            updateModeUI()
        }
    }

    private val hasRecognizer: Boolean by lazy {
        SpeechRecognizer.isRecognitionAvailable(this)
    }

    private var pendingUploadUri: android.net.Uri? = null

    private val pickFileLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            pendingUploadUri = uri
            openServerFileBrowser(true)
        }
    }

    private val pickSoundLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null && pendingSoundKind.isNotEmpty()) {
            uploadQuizSound(uri, pendingSoundKind)
        }
    }

    private fun pollStatus() {
        if (destroyed || !connected) return
        val list = bases()
        if (list.isEmpty()) return
        io.execute {
            var json: JSONObject? = null
            var quizJson: JSONObject? = null
            var restJson: JSONObject? = null
            var usageJson: JSONObject? = null
            for (b in list) {
                val response = runCatching {
                    TtsApi.request(b, "/status", token(), null, 4000)
                }.getOrNull()
                if (response != null && response.ok) {
                    json = runCatching { response.json() }.getOrNull()
                    quizJson = runCatching {
                        TtsApi.request(b, "/quiz/status", token(), null, 4000)
                    }.getOrNull()?.takeIf { it.ok }?.let {
                        runCatching { it.json() }.getOrNull()
                    }
                    restJson = runCatching {
                        TtsApi.request(b, "/reminders", token(), null, 4000)
                    }.getOrNull()?.takeIf { it.ok }?.let {
                        runCatching { it.json() }.getOrNull()
                    }
                    usageJson = runCatching {
                        TtsApi.request(b, "/usage/status", token(), null, 4000)
                    }.getOrNull()?.takeIf { it.ok }?.let {
                        runCatching { it.json() }.getOrNull()
                    }
                    break
                }
            }
            main.post {
                if (!destroyed) {
                    if (json != null) {
                        updateStatus(json)
                        updateQuizStatus(quizJson)
                        updateRestStatus(restJson?.optJSONObject("rest"))
                        updateUsageStatus(usageJson)
                        schedulePoll(3000)
                    } else {
                        connected = false
                        updateStatus(null)
                        updateQuizStatus(null)
                        updateUsageStatus(null)
                    }
                }
            }
        }
    }

    private fun schedulePoll(delayMs: Long) {
        main.removeCallbacks(pollRunnable)
        main.postDelayed(pollRunnable, delayMs)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // 无标题栏全面屏：内容延伸到系统栏下方，并给状态栏、刘海和输入法留出安全边距
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val rootScroll = findViewById<View>(R.id.rootScroll)
        ViewCompat.setOnApplyWindowInsetsListener(rootScroll) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime))
            insets
        }

        etAddress = findViewById(R.id.etAddress)
        etToken = findViewById(R.id.etToken)
        etText = findViewById(R.id.etText)
        tvStatus = findViewById(R.id.tvStatus)
        tvLog = findViewById(R.id.tvLog)
        tvRate = findViewById(R.id.tvRate)
        tvVolume = findViewById(R.id.tvVolume)
        spVoice = findViewById(R.id.spVoice)
        spAddressHistory = findViewById(R.id.spAddressHistory)
        sbRate = findViewById(R.id.sbRate)
        sbVolume = findViewById(R.id.sbVolume)
        btnTest = findViewById(R.id.btnTest)
        btnSend = findViewById(R.id.btnSend)
        btnClear = findViewById(R.id.btnClear)
        btnStop = findViewById(R.id.btnStop)
        btnModeSwitch = findViewById(R.id.btnModeSwitch)
        btnHoldSpeak = findViewById(R.id.btnHoldSpeak)
        btnHoldVoiceMsg = findViewById(R.id.btnHoldVoiceMsg)
        etCommand = findViewById(R.id.etCommand)
        spShell = findViewById(R.id.spShell)
        btnExec = findViewById(R.id.btnExec)
        btnCmdClear = findViewById(R.id.btnCmdClear)
        btnAdbRestart = findViewById(R.id.btnAdbRestart)
        btnAdbStatus = findViewById(R.id.btnAdbStatus)
        btnUpload = findViewById(R.id.btnUpload)
        btnDownload = findViewById(R.id.btnDownload)
        etReminderText = findViewById(R.id.etReminderText)
        etReminderLock = findViewById(R.id.etReminderLock)
        spReminderRepeat = findViewById(R.id.spReminderRepeat)
        btnReminderTime = findViewById(R.id.btnReminderTime)
        btnReminderDate = findViewById(R.id.btnReminderDate)
        btnReminderAdd = findViewById(R.id.btnReminderAdd)
        tilText = findViewById(R.id.tilText)
        logScroll = findViewById(R.id.logScroll)

        tvQuizStatus = findViewById(R.id.tvQuizStatus)
        swQuizEnabled = findViewById(R.id.swQuizEnabled)
        swQuizLock = findViewById(R.id.swQuizLock)
        swQuizPractice = findViewById(R.id.swQuizPractice)
        swQuizSchedule = findViewById(R.id.swQuizSchedule)
        swQuizAppFilter = findViewById(R.id.swQuizAppFilter)
        swQuizSound = findViewById(R.id.swQuizSound)
        swQuizHdmi = findViewById(R.id.swQuizHdmi)
        etQuizApps = findViewById(R.id.etQuizApps)
        tvQuizForeground = findViewById(R.id.tvQuizForeground)
        sbQuizVolume = findViewById(R.id.sbQuizVolume)
        tvQuizVolume = findViewById(R.id.tvQuizVolume)
        tvQuizSoundCorrect = findViewById(R.id.tvQuizSoundCorrect)
        tvQuizSoundWrong = findViewById(R.id.tvQuizSoundWrong)

        sbQuizVolume.setOnSeekBarChangeListener(
            object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    bar: android.widget.SeekBar?, progress: Int, fromUser: Boolean
                ) {
                    tvQuizVolume.text = progress.toString()
                }

                override fun onStartTrackingTouch(bar: android.widget.SeekBar?) {}

                override fun onStopTrackingTouch(bar: android.widget.SeekBar?) {
                    saveQuizVolume(bar?.progress ?: 100)
                }
            }
        )
        findViewById<android.widget.Button>(R.id.btnQuizSoundCorrect)
            .setOnClickListener { chooseSound("correct") }
        findViewById<android.widget.Button>(R.id.btnQuizSoundWrong)
            .setOnClickListener { chooseSound("wrong") }
        findViewById<android.widget.Button>(R.id.btnQuizPreviewCorrect)
            .setOnClickListener { previewQuizSound("correct") }
        findViewById<android.widget.Button>(R.id.btnQuizPreviewWrong)
            .setOnClickListener { previewQuizSound("wrong") }
        findViewById<android.widget.Button>(R.id.btnQuizSoundReset)
            .setOnClickListener { resetQuizSounds() }
        spQuizInterval = findViewById(R.id.spQuizInterval)
        spQuizType = findViewById(R.id.spQuizType)
        spQuizSudokuSize = findViewById(R.id.spQuizSudokuSize)
        spQuizSudokuLevel = findViewById(R.id.spQuizSudokuLevel)
        spQuizSudokuMode = findViewById(R.id.spQuizSudokuMode)
        spQuizSudokuInterval = findViewById(R.id.spQuizSudokuInterval)
        rowQuizSudoku = findViewById(R.id.rowQuizSudoku)
        rowQuizSudokuMode = findViewById(R.id.rowQuizSudokuMode)
        rowQuizSudokuRatio = findViewById(R.id.rowQuizSudokuRatio)
        tvSudokuRatioHint = findViewById(R.id.tvSudokuRatioHint)
        etSudokuRatioEntry = findViewById(R.id.etSudokuRatioEntry)
        etSudokuRatioEasy = findViewById(R.id.etSudokuRatioEasy)
        etSudokuRatioMedium = findViewById(R.id.etSudokuRatioMedium)
        etSudokuRatioHard = findViewById(R.id.etSudokuRatioHard)
        spQuizGrade = findViewById(R.id.spQuizGrade)
        spQuizTerm = findViewById(R.id.spQuizTerm)
        spQuizMode = findViewById(R.id.spQuizMode)
        btnQuizChapter = findViewById(R.id.btnQuizChapter)
        etQuizStreak = findViewById(R.id.etQuizStreak)
        etQuizGroupSize = findViewById(R.id.etQuizGroupSize)
        etQuizPass = findViewById(R.id.etQuizPass)
        etQuizWeights = findViewById(R.id.etQuizWeights)
        etQuizWindows = findViewById(R.id.etQuizWindows)
        etQuizOldPin = findViewById(R.id.etQuizOldPin)
        etQuizNewPin = findViewById(R.id.etQuizNewPin)
        btnQuizSave = findViewById(R.id.btnQuizSave)
        btnQuizNow = findViewById(R.id.btnQuizNow)
        btnQuizSkip = findViewById(R.id.btnQuizSkip)
        btnQuizPinSet = findViewById(R.id.btnQuizPinSet)
        btnQuizRefresh = findViewById(R.id.btnQuizRefresh)
        btnQuizBank = findViewById(R.id.btnQuizBank)

        spVoice.adapter = voiceAdapter
        spAddressHistory.adapter = addressHistoryAdapter
        spShell.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            listOf(getString(R.string.shell_cmd), getString(R.string.shell_powershell))
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        sbRate.max = 20      // -10 ~ +10
        sbVolume.max = 100

        restoreSettings()
        refreshRateLabel()
        refreshVolumeLabel()
        loadAddressHistory()

        spAddressHistory.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (position > 0 && position <= addressHistory.size) {
                    etAddress.setText(addressHistory[position - 1])
                    etAddress.setSelection(etAddress.text?.length ?: 0)
                    spAddressHistory.setSelection(0)
                }
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        btnExec.setOnClickListener { execCommand() }
        btnCmdClear.setOnClickListener {
            etCommand.setText("")
            etCommand.requestFocus()
        }
        btnAdbRestart.setOnClickListener { restartAdb() }
        btnAdbStatus.setOnClickListener { showAdbStatus() }

        btnTest.setOnClickListener { testConnection() }
        findViewById<MaterialButton>(R.id.btnUpdateServer).setOnClickListener { updateServerNow() }
        btnSend.setOnClickListener { sendText() }
        btnClear.setOnClickListener {
            etText.setText("")
            etText.requestFocus()
        }
        btnStop.setOnClickListener { stopPlayback() }
        btnUpload.setOnClickListener { pickFileLauncher.launch("*/*") }
        btnDownload.setOnClickListener { openServerFileBrowser(false) }
        findViewById<android.view.View>(R.id.btnRemote).setOnClickListener { openRemoteDesktop() }
        setupReminders()
        setupRest()
        setupUsage()
        setupQuiz()
        btnModeSwitch.setOnClickListener { toggleVoiceMode() }
        btnHoldSpeak.setOnTouchListener { _, event -> handleHoldSpeak(event) }
        btnHoldVoiceMsg.setOnTouchListener { _, event -> handleHoldVoiceMsg(event) }

        sbRate.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                refreshRateLabel()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        sbVolume.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                refreshVolumeLabel()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        log("填写服务端地址与令牌后点“测试连接”")
    }

    override fun onPause() {
        super.onPause()
        saveSettings()
    }

    override fun onDestroy() {
        destroyed = true
        main.removeCallbacks(pollRunnable)
        speechRecognizer?.destroy()
        speechRecognizer = null
        io.shutdownNow()
        execIo.shutdownNow()
        super.onDestroy()
    }

    // ---------- 操作 ----------

    private fun testConnection() {
        val base = TtsApi.normalizeBase(etAddress.text?.toString().orEmpty())
        if (base.isEmpty()) {
            log("请先填写服务器地址")
            return
        }
        saveSettings()
        btnTest.isEnabled = false
        tvStatus.text = "连接中…"
        io.execute {
            val list = mutableListOf<String>()
            list.add(base)
            var error: String? = null
            var statusJson: JSONObject? = null
            var voicesJson: JSONObject? = null
            for (b in list) {
                try {
                    val health = TtsApi.request(b, "/health", "")
                    if (!health.ok) {
                        error = "连接失败：HTTP ${health.code}"
                        continue
                    }
                    val status = TtsApi.request(b, "/status", token())
                    val json = runCatching { status.json() }.getOrNull()
                    if (!status.ok) {
                        val detail = json?.optString("error").orEmpty()
                        error = "连接失败：" + detail.ifEmpty { "HTTP ${status.code}" }
                        continue
                    }
                    statusJson = json
                    voicesJson = runCatching {
                        TtsApi.request(b, "/voices", token()).json()
                    }.getOrNull()
                    error = null
                    break
                } catch (e: Exception) {
                    error = "连接失败：${e.message ?: e.javaClass.simpleName}"
                }
            }
            main.post {
                if (destroyed) return@post
                btnTest.isEnabled = true
                if (error == null) {
                    connected = true
                    loadVoices(voicesJson)
                    updateStatus(statusJson)
                    log("已连接：$base")
                    loadQuizConfig()
                    loadRestConfig()
                    loadUsageConfig()
                    schedulePoll(3000)
                } else {
                    connected = false
                    updateStatus(null)
                    log(error.orEmpty())
                }
            }
        }
    }

    /** 主动让服务端立即检查并安装更新，不等被动轮询。 */
    private fun updateServerNow() {
        val base = TtsApi.normalizeBase(etAddress.text?.toString().orEmpty())
        if (base.isEmpty()) {
            log("请先填写服务器地址")
            return
        }
        val btn = findViewById<MaterialButton>(R.id.btnUpdateServer)
        val info = findViewById<TextView>(R.id.tvUpdateInfo)
        btn.isEnabled = false
        info.visibility = View.VISIBLE
        info.text = "正在检查更新…"
        io.execute {
            var message: String
            try {
                val check = TtsApi.request(base, "/update/check", token(), "{}", 120000)
                val json = runCatching { check.json() }.getOrNull()
                if (!check.ok) {
                    val detail = json?.optString("error").orEmpty()
                    message = "检查更新失败：" + detail.ifEmpty { "HTTP ${check.code}" }
                } else {
                    val result = json?.optJSONObject("result")
                    val current = json?.optJSONObject("status")?.optString("version").orEmpty()
                    val remote = result?.optString("remote").orEmpty()
                    val available = result?.optBoolean("available") ?: false
                    val downloaded = result?.optBoolean("downloaded") ?: false
                    if (!available) {
                        message = "已是最新版本 $current"
                    } else if (!downloaded) {
                        message = "发现新版本 $remote，但更新包未下载成功"
                    } else {
                        main.post {
                            if (!destroyed) info.text = "已下载 $remote，正在安装并重启…"
                        }
                        val apply = TtsApi.request(base, "/update/apply", token(), "{}", 15000)
                        val applyJson = runCatching { apply.json() }.getOrNull()
                        message = if (apply.ok && applyJson?.optBoolean("ok") == true) {
                            "正在更新到 $remote，服务端重启中，稍等约 30 秒后再连接"
                        } else {
                            val detail = applyJson?.optString("error").orEmpty()
                            "安装失败：" + detail.ifEmpty { "HTTP ${apply.code}" }
                        }
                    }
                }
            } catch (e: Exception) {
                message = "更新失败：${e.message ?: e.javaClass.simpleName}"
            }
            val finalMessage = message
            main.post {
                if (destroyed) return@post
                btn.isEnabled = true
                info.text = finalMessage
                log(finalMessage)
            }
        }
    }

    private fun sendText() {
        val text = etText.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) {
            log("请输入要播放的文字")
            return
        }
        val list = bases()
        if (list.isEmpty()) {
            log("请先填写服务器地址")
            return
        }
        saveSettings()
        val body = JSONObject().apply {
            put("text", text)
            put("rate", rateValue())
            put("volume", volumeValue())
            val voice = selectedVoice()
            if (voice.isNotEmpty()) put("voice", voice)
        }.toString()

        btnSend.isEnabled = false
        io.execute {
            var success = false
            var queued = 0
            var error = ""
            for (b in list) {
                try {
                    val response = TtsApi.request(b, "/speak", token(), body)
                    val json = runCatching { response.json() }.getOrNull()
                    success = response.ok && json != null && json.optBoolean("ok", false)
                    queued = json?.optInt("queued", 0) ?: 0
                    if (success) {
                        break
                    }
                    val detail = json?.optString("error").orEmpty()
                    error = "发送失败：" + detail.ifEmpty { "HTTP ${response.code}" }
                } catch (e: Exception) {
                    error = "发送失败：${e.message ?: e.javaClass.simpleName}"
                }
            }
            main.post {
                if (destroyed) return@post
                btnSend.isEnabled = true
                if (success) {
                    log("已发送，队列 $queued 条")
                    connected = true
                    schedulePoll(1500)
                } else {
                    log(error)
                }
            }
        }
    }

    private fun stopPlayback() {
        val list = bases()
        if (list.isEmpty()) {
            log("请先填写服务器地址")
            return
        }
        btnStop.isEnabled = false
        io.execute {
            var ok = false
            var error = ""
            for (b in list) {
                try {
                    val response = TtsApi.request(b, "/stop", token(), "{}")
                    ok = response.ok
                    if (ok) break
                    error = "停止失败：HTTP ${response.code}"
                } catch (e: Exception) {
                    error = "停止失败：${e.message ?: e.javaClass.simpleName}"
                }
            }
            main.post {
                if (destroyed) return@post
                log(if (ok) "已停止播放" else error)
                schedulePoll(800)
            }
        }
    }

    private fun execCommand() {
        val cmd = etCommand.text?.toString()?.trim().orEmpty()
        if (cmd.isEmpty()) {
            log("请输入要执行的命令")
            return
        }
        val list = bases()
        if (list.isEmpty()) {
            log("请先填写服务器地址")
            return
        }
        saveSettings()
        val shell = if (spShell.selectedItemPosition == 1) "powershell" else "cmd"
        val body = JSONObject().apply {
            put("cmd", cmd)
            put("shell", shell)
            put("timeout", 60)
        }.toString()

        btnExec.isEnabled = false
        log("执行中（$shell）：$cmd")
        execIo.execute {
            var result: JSONObject? = null
            var viaShell = false
            var error = ""
            for (b in list) {
                try {
                    // 服务端最长 60 秒，客户端留出余量
                    val response = TtsApi.request(b, "/exec", token(), body, 70000)
                    val json = runCatching { response.json() }.getOrNull()
                    if (response.ok && json != null && json.optBoolean("ok", false)) {
                        result = json
                        break
                    }
                    if (response.code == 501) {
                        // 电视端没有 /exec，改用 /shell 在本机执行
                        val (shellJson, shellError) = TtsApi.shell(b, token(), cmd)
                        if (shellJson != null) {
                            result = shellJson
                            viaShell = true
                            break
                        }
                        error = "执行失败：${shellError.orEmpty()}"
                        continue
                    }
                    val detail = json?.optString("error").orEmpty()
                    error = "执行失败：" + detail.ifEmpty { "HTTP ${response.code}" }
                } catch (e: Exception) {
                    error = "执行失败：${e.message ?: e.javaClass.simpleName}"
                }
            }
            main.post {
                if (destroyed) return@post
                btnExec.isEnabled = true
                val json = result
                if (json == null) {
                    log(error)
                    return@post
                }
                if (viaShell) {
                    log(if (json.optBoolean("as_root")) "电视端以 root 身份执行" else "电视端以应用身份执行")
                }
                val code = json.optInt("code", 0)
                val duration = json.optDouble("duration", 0.0)
                log("命令结束，退出码 $code，耗时 ${String.format(Locale.US, "%.2f", duration)}s")
                if (json.optBoolean("timed_out", false)) log("命令超时，已被强制结束")
                val stdout = json.optString("stdout").trimEnd()
                val stderr = json.optString("stderr").trimEnd()
                if (stdout.isNotEmpty()) log("--- 输出 ---\n$stdout")
                if (stderr.isNotEmpty()) log("--- 错误输出 ---\n$stderr")
                if (stdout.isEmpty() && stderr.isEmpty()) log("（无输出）")
                if (json.optBoolean("truncated", false)) log("（输出过长，已截断）")
            }
        }
    }

    private fun restartAdb() {
        val list = bases()
        if (list.isEmpty()) {
            log("请先填写服务器地址")
            return
        }
        saveSettings()
        btnAdbRestart.isEnabled = false
        log("正在重启电视端无线 ADB…")
        execIo.execute {
            var result: JSONObject? = null
            var error = ""
            for (b in list) {
                val (json, err) = TtsApi.restartAdb(b, token())
                if (json != null) {
                    result = json
                    break
                }
                error = err.orEmpty()
            }
            main.post {
                if (destroyed) return@post
                btnAdbRestart.isEnabled = true
                val json = result
                if (json == null) {
                    log("重启 ADB 失败：$error")
                    return@post
                }
                val method = if (json.optString("method") == "root") "root" else "系统设置"
                val listening = if (json.optBoolean("listening")) "已监听" else "未监听"
                log("ADB 已重启（$method）：端口 ${json.optInt("port")}，$listening，adbd=${json.optString("adbd")}")
                val output = json.optString("output").trim()
                if (output.isNotEmpty()) log("--- 输出 ---\n$output")
                if (!json.optBoolean("ok")) log("重启命令返回失败；若电视未 root，请确认已授予 WRITE_SECURE_SETTINGS")
            }
        }
    }

    private fun showAdbStatus() {
        val list = bases()
        if (list.isEmpty()) {
            log("请先填写服务器地址")
            return
        }
        saveSettings()
        btnAdbStatus.isEnabled = false
        execIo.execute {
            var result: JSONObject? = null
            var error = ""
            for (b in list) {
                val (json, err) = TtsApi.adbStatus(b, token())
                if (json != null) {
                    result = json
                    break
                }
                error = err.orEmpty()
            }
            main.post {
                if (destroyed) return@post
                btnAdbStatus.isEnabled = true
                val json = result
                if (json == null) {
                    log("查询 ADB 状态失败：$error")
                    return@post
                }
                val listening = if (json.optBoolean("listening")) "已监听" else "未监听"
                val root = if (json.optBoolean("root")) "可用" else "不可用"
                log("ADB 状态：adbd=${json.optString("adbd")}，端口 ${json.optInt("port")}（$listening），" +
                    "adb_enabled=${json.optString("adb_enabled")}，root=$root")
            }
        }
    }

    // ---------- 定时弹窗提醒 ----------

    private fun setupReminders() {
        val calendar = java.util.Calendar.getInstance()
        calendar.add(java.util.Calendar.MINUTE, 1)   // 默认下一个整分钟，方便立即验证
        reminderDate = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).format(calendar.time)
        reminderHour = calendar.get(java.util.Calendar.HOUR_OF_DAY)
        reminderMinute = calendar.get(java.util.Calendar.MINUTE)

        spReminderRepeat.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            listOf(getString(R.string.reminder_repeat_daily), getString(R.string.reminder_repeat_once))
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        spReminderRepeat.setSelection(1)  // 默认仅一次
        spReminderRepeat.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                updateReminderLabels()
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        btnReminderTime.setOnClickListener {
            android.app.TimePickerDialog(this, { _, hour, minute ->
                reminderHour = hour
                reminderMinute = minute
                updateReminderLabels()
            }, reminderHour, reminderMinute, true).show()
        }
        btnReminderDate.setOnClickListener {
            val parts = reminderDate.split("-")
            val year = parts.getOrNull(0)?.toIntOrNull() ?: 2026
            val month = (parts.getOrNull(1)?.toIntOrNull() ?: 1) - 1
            val day = parts.getOrNull(2)?.toIntOrNull() ?: 1
            android.app.DatePickerDialog(this, { _, y, m, d ->
                reminderDate = String.format(Locale.US, "%04d-%02d-%02d", y, m + 1, d)
                updateReminderLabels()
            }, year, month, day).show()
        }
        btnReminderAdd.setOnClickListener { addReminder() }
        findViewById<View>(R.id.btnReminderList).setOnClickListener { showReminderList() }
        findViewById<View>(R.id.btnReminderUnlock).setOnClickListener { confirmUnlockReminder() }
        updateReminderLabels()
    }

    private fun confirmUnlockReminder() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.reminder_unlock)
            .setMessage(R.string.reminder_unlock_confirm)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ -> unlockReminder() }
            .show()
    }

    private fun unlockReminder() {
        val list = bases()
        if (list.isEmpty()) {
            log("请先填写服务器地址")
            return
        }
        io.execute {
            var released = -1
            var error = ""
            for (b in list) {
                try {
                    val response = TtsApi.request(b, "/reminder/unlock", token(), "{}")
                    val json = runCatching { response.json() }.getOrNull()
                    if (response.ok && json != null && json.optBoolean("ok", false)) {
                        released = json.optInt("released", 0)
                        break
                    }
                    val detail = json?.optString("error").orEmpty()
                    error = "解除失败：" + detail.ifEmpty { "HTTP ${response.code}" }
                } catch (e: Exception) {
                    error = "解除失败：${e.message ?: e.javaClass.simpleName}"
                }
            }
            main.post {
                if (destroyed) return@post
                if (released >= 0) {
                    log(if (released > 0) "已解除锁定，提前释放 $released 秒" else "当前没有锁定")
                } else {
                    log(error)
                }
            }
        }
    }

    private fun updateReminderLabels() {
        btnReminderTime.text = getString(
            R.string.reminder_time,
            String.format(Locale.US, "%02d:%02d", reminderHour, reminderMinute)
        )
        val daily = spReminderRepeat.selectedItemPosition == 0
        btnReminderDate.isEnabled = !daily
        btnReminderDate.text = if (daily) getString(R.string.reminder_date_daily)
        else getString(R.string.reminder_date, reminderDate)
    }

    private fun addReminder() {
        val text = etReminderText.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) {
            log("请输入提醒文字")
            return
        }
        val list = bases()
        if (list.isEmpty()) {
            log("请先填写服务器地址")
            return
        }
        saveSettings()
        val daily = spReminderRepeat.selectedItemPosition == 0
        val lockMinutes = etReminderLock.text?.toString()?.trim()?.toIntOrNull() ?: 0
        if (lockMinutes < 0 || lockMinutes > 60) {
            log("锁定时长需在 0~60 分钟之间")
            return
        }
        val body = JSONObject().apply {
            put("text", text)
            put("hour", reminderHour)
            put("minute", reminderMinute)
            put("repeat", if (daily) "daily" else "once")
            if (!daily) put("date", reminderDate)
            put("lock_seconds", lockMinutes * 60)
        }.toString()

        btnReminderAdd.isEnabled = false
        io.execute {
            var ok = false
            var error = ""
            for (b in list) {
                try {
                    val response = TtsApi.request(b, "/reminder/add", token(), body)
                    val json = runCatching { response.json() }.getOrNull()
                    ok = response.ok && json != null && json.optBoolean("ok", false)
                    if (ok) break
                    val detail = json?.optString("error").orEmpty()
                    error = "添加失败：" + detail.ifEmpty { "HTTP ${response.code}" }
                } catch (e: Exception) {
                    error = "添加失败：${e.message ?: e.javaClass.simpleName}"
                }
            }
            main.post {
                if (destroyed) return@post
                btnReminderAdd.isEnabled = true
                if (ok) {
                    log("已添加提醒：" + (if (daily) "每天 " else "$reminderDate ") +
                        String.format(Locale.US, "%02d:%02d", reminderHour, reminderMinute) +
                        (if (lockMinutes > 0) "（锁定 $lockMinutes 分钟）" else ""))
                    etReminderText.setText("")
                } else {
                    log(error)
                }
            }
        }
    }

    private fun showReminderList() {
        val list = bases()
        if (list.isEmpty()) {
            log("请先填写服务器地址")
            return
        }
        io.execute {
            var json: JSONObject? = null
            var error = ""
            for (b in list) {
                try {
                    val response = TtsApi.request(b, "/reminders", token())
                    val body = runCatching { response.json() }.getOrNull()
                    if (response.ok && body != null && body.optBoolean("ok", false)) {
                        json = body
                        break
                    }
                    error = "读取提醒失败：HTTP ${response.code}"
                } catch (e: Exception) {
                    error = "读取提醒失败：${e.message ?: e.javaClass.simpleName}"
                }
            }
            main.post {
                if (destroyed) return@post
                val body = json
                if (body == null) log(error) else showReminderDialog(body)
            }
        }
    }

    private fun showReminderDialog(json: JSONObject) {
        val array = json.optJSONArray("reminders")
        val items = mutableListOf<JSONObject>()
        if (array != null) {
            for (index in 0 until array.length()) {
                array.optJSONObject(index)?.let { items.add(it) }
            }
        }
        if (items.isEmpty()) {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(R.string.reminder_list)
                .setMessage(getString(R.string.reminder_empty) + "\n\n服务端时间：" + json.optString("now"))
                .setPositiveButton("关闭", null)
                .show()
            return
        }
        val labels = items.map { item ->
            val hour = item.optInt("hour")
            val minute = item.optInt("minute")
            val whenText = if (item.optString("repeat") == "daily") {
                "每天 " + String.format(Locale.US, "%02d:%02d", hour, minute)
            } else {
                item.optString("date") + " " + String.format(Locale.US, "%02d:%02d", hour, minute)
            }
            val mark = if (item.optBoolean("enabled", true)) "⏰" else "⏸"
            val lockSeconds = item.optInt("lock_seconds", 0)
            val lockText = if (lockSeconds > 0) "（锁定 ${lockSeconds / 60} 分钟）" else ""
            "$mark $whenText$lockText\n    " + item.optString("text").take(40)
        }.toTypedArray()

        var dialog: androidx.appcompat.app.AlertDialog? = null
        dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("提醒列表（点击启用/停用，长按删除）")
            .setItems(labels) { _, which ->
                dialog?.dismiss()
                toggleReminder(items[which])
            }
            .setNegativeButton("关闭", null)
            .create()
        dialog.show()
        dialog.listView?.setOnItemLongClickListener { _, _, position, _ ->
            dialog?.dismiss()
            confirmDeleteReminder(items[position])
            true
        }
    }

    private fun toggleReminder(item: JSONObject) {
        val list = bases()
        if (list.isEmpty()) return
        val enabled = !item.optBoolean("enabled", true)
        val body = JSONObject().put("id", item.optString("id")).put("enabled", enabled).toString()
        io.execute {
            var ok = false
            for (b in list) {
                try {
                    val response = TtsApi.request(b, "/reminder/toggle", token(), body)
                    val json = runCatching { response.json() }.getOrNull()
                    if (response.ok && json != null && json.optBoolean("ok", false)) {
                        ok = true
                        break
                    }
                } catch (_: Exception) {}
            }
            main.post {
                if (destroyed) return@post
                log(
                    when {
                        !ok -> "操作失败"
                        enabled -> "已启用提醒"
                        else -> "已停用提醒"
                    }
                )
            }
        }
    }

    private fun confirmDeleteReminder(item: JSONObject) {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("删除提醒")
            .setMessage(item.optString("text"))
            .setPositiveButton("删除") { _, _ -> deleteReminder(item.optString("id")) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun deleteReminder(id: String) {
        val list = bases()
        if (list.isEmpty()) return
        val body = JSONObject().put("id", id).toString()
        io.execute {
            var ok = false
            for (b in list) {
                try {
                    val response = TtsApi.request(b, "/reminder/delete", token(), body)
                    val json = runCatching { response.json() }.getOrNull()
                    if (response.ok && json != null && json.optBoolean("ok", false)) {
                        ok = true
                        break
                    }
                } catch (_: Exception) {}
            }
            main.post { if (!destroyed) log(if (ok) "已删除提醒" else "删除失败") }
        }
    }

    // ---------- 休息时段 ----------

    private fun setupRest() {
        etRestText = findViewById(R.id.etRestText)
        swRestEnabled = findViewById(R.id.swRestEnabled)
        tvRestStatus = findViewById(R.id.tvRestStatus)
        llRestDays = findViewById(R.id.llRestDays)
        llRestWindows = findViewById(R.id.llRestWindows)
        btnRestSave = findViewById(R.id.btnRestSave)

        val labels = arrayOf("一", "二", "三", "四", "五", "六", "日")
        for (index in labels.indices) {
            val box = android.widget.CheckBox(this)
            box.text = labels[index]
            box.textSize = 12f
            val params = android.widget.LinearLayout.LayoutParams(
                0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
            llRestDays.addView(box, params)
            restDayBoxes.add(box)
        }

        findViewById<View>(R.id.btnRestDaysAll).setOnClickListener { setRestDays(emptySet()) }
        findViewById<View>(R.id.btnRestDaysWork).setOnClickListener { setRestDays(setOf(1, 2, 3, 4, 5)) }
        findViewById<View>(R.id.btnRestDaysWeekend).setOnClickListener { setRestDays(setOf(6, 7)) }

        findViewById<View>(R.id.btnRestPresetMorning).setOnClickListener { addRestWindow(9 * 60, 12 * 60) }
        findViewById<View>(R.id.btnRestPresetAfternoon).setOnClickListener { addRestWindow(14 * 60, 17 * 60 + 30) }
        findViewById<View>(R.id.btnRestPresetEvening).setOnClickListener { addRestWindow(19 * 60, 21 * 60) }
        findViewById<View>(R.id.btnRestPresetFull).setOnClickListener { addRestWindow(8 * 60, 18 * 60) }
        findViewById<View>(R.id.btnRestAddWindow).setOnClickListener { addRestWindow(9 * 60, 12 * 60) }

        swRestEnabled.setOnCheckedChangeListener { _, _ ->
            if (!restApplying) saveRestConfig()
        }
        btnRestSave.setOnClickListener { saveRestConfig() }

        renderRestWindows()
    }

    private fun setRestDays(days: Set<Int>) {
        for (index in restDayBoxes.indices) {
            restDayBoxes[index].isChecked = days.contains(index + 1)
        }
    }

    private fun addRestWindow(start: Int, end: Int) {
        restWindows.add(start to end)
        renderRestWindows()
    }

    private fun renderRestWindows() {
        llRestWindows.removeAllViews()
        if (restWindows.isEmpty()) {
            val empty = TextView(this)
            empty.text = getString(R.string.rest_windows_empty)
            empty.textSize = 12f
            llRestWindows.addView(empty)
            return
        }
        for (index in restWindows.indices) {
            val item = restWindows[index]
            val position = index
            val row = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.HORIZONTAL }
            val startButton = MaterialButton(this).apply {
                text = formatRestClock(item.first)
                textSize = 13f
            }
            startButton.setOnClickListener {
                android.app.TimePickerDialog(this, { _, hour, minute ->
                    restWindows[position] = (hour * 60 + minute) to restWindows[position].second
                    renderRestWindows()
                }, item.first / 60, item.first % 60, true).show()
            }
            val dash = TextView(this).apply {
                text = "—"
                textSize = 13f
                setPadding(8, 0, 8, 0)
            }
            val endButton = MaterialButton(this).apply {
                text = formatRestClock(item.second)
                textSize = 13f
            }
            endButton.setOnClickListener {
                android.app.TimePickerDialog(this, { _, hour, minute ->
                    restWindows[position] = restWindows[position].first to (hour * 60 + minute)
                    renderRestWindows()
                }, item.second / 60, item.second % 60, true).show()
            }
            val deleteButton = MaterialButton(this).apply {
                text = getString(R.string.rest_window_delete)
                textSize = 12f
            }
            deleteButton.setOnClickListener {
                restWindows.removeAt(position)
                renderRestWindows()
            }
            row.addView(startButton, android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(dash, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT))
            row.addView(endButton, android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val deleteParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            )
            deleteParams.marginStart = 6
            row.addView(deleteButton, deleteParams)
            llRestWindows.addView(row)
        }
    }

    private fun saveRestConfig() {
        val list = bases()
        if (list.isEmpty()) {
            log("请先填写服务器地址")
            return
        }
        if (swRestEnabled.isChecked && restWindows.isEmpty()) {
            log("请先添加休息时段")
            restApplying = true
            swRestEnabled.isChecked = false
            restApplying = false
            return
        }
        val days = JSONArray()
        for (index in restDayBoxes.indices) {
            if (restDayBoxes[index].isChecked) days.put(index + 1)
        }
        val windows = JSONArray()
        for ((start, end) in restWindows) {
            windows.put(JSONObject().put("start", formatRestClock(start)).put("end", formatRestClock(end)))
        }
        val body = JSONObject().apply {
            put("enabled", swRestEnabled.isChecked)
            put("text", etRestText.text?.toString()?.trim().orEmpty())
            put("days", days)
            put("windows", windows)
        }.toString()

        btnRestSave.isEnabled = false
        io.execute {
            var rest: JSONObject? = null
            var error = ""
            for (b in list) {
                try {
                    val response = TtsApi.request(b, "/rest/save", token(), body)
                    val json = runCatching { response.json() }.getOrNull()
                    if (response.ok && json != null && json.optBoolean("ok", false)) {
                        rest = json.optJSONObject("rest")
                        break
                    }
                    val detail = json?.optString("error").orEmpty()
                    error = "保存休息设置失败：" + detail.ifEmpty { "HTTP ${response.code}" }
                } catch (e: Exception) {
                    error = "保存休息设置失败：${e.message ?: e.javaClass.simpleName}"
                }
            }
            val result = rest
            main.post {
                if (destroyed) return@post
                btnRestSave.isEnabled = true
                if (result != null) {
                    log("休息设置已保存")
                    applyRestConfig(result)
                } else {
                    log(error)
                }
            }
        }
    }

    private fun loadRestConfig() {
        val list = bases()
        if (list.isEmpty()) return
        io.execute {
            var rest: JSONObject? = null
            for (b in list) {
                try {
                    val response = TtsApi.request(b, "/reminders", token())
                    val json = runCatching { response.json() }.getOrNull()
                    if (response.ok && json != null && json.optBoolean("ok", false)) {
                        rest = json.optJSONObject("rest")
                        break
                    }
                } catch (_: Exception) {
                }
            }
            val result = rest
            main.post { if (!destroyed && result != null) applyRestConfig(result) }
        }
    }

    private fun applyRestConfig(rest: JSONObject) {
        restApplying = true
        swRestEnabled.isChecked = rest.optBoolean("enabled", false)
        restApplying = false
        val text = rest.optString("text")
        if (text.isNotEmpty()) etRestText.setText(text)

        val selected = mutableSetOf<Int>()
        rest.optJSONArray("days")?.let { array ->
            for (index in 0 until array.length()) selected.add(array.optInt(index))
        }
        for (index in restDayBoxes.indices) {
            restDayBoxes[index].isChecked = selected.contains(index + 1)
        }

        restWindows.clear()
        rest.optJSONArray("windows")?.let { array ->
            for (index in 0 until array.length()) {
                val window = array.optJSONObject(index) ?: continue
                val start = parseRestClock(window.optString("start"))
                val end = parseRestClock(window.optString("end"))
                if (start != null && end != null) restWindows.add(start to end)
            }
        }
        renderRestWindows()
        updateRestStatus(rest)
    }

    private fun updateRestStatus(rest: JSONObject?) {
        if (rest == null || !rest.optBoolean("enabled", false)) {
            tvRestStatus.text = getString(R.string.rest_status_off)
            return
        }
        if (rest.optBoolean("active", false)) {
            val remain = rest.optInt("remain_seconds", 0)
            tvRestStatus.text = String.format(Locale.US, "休息中，剩余 %02d:%02d", remain / 60, remain % 60)
            return
        }
        if (rest.optBoolean("released", false)) {
            tvRestStatus.text = "本时段已提前结束，时段结束后恢复"
            return
        }
        val next = nextRestStart(rest)
        tvRestStatus.text = if (next == null) "已启用，请检查休息时段" else "下次休息：$next"
    }

    private fun nextRestStart(rest: JSONObject): String? {
        val windows = rest.optJSONArray("windows") ?: return null
        if (windows.length() == 0) return null
        val calendar = java.util.Calendar.getInstance()
        val nowMinute = calendar.get(java.util.Calendar.HOUR_OF_DAY) * 60 +
            calendar.get(java.util.Calendar.MINUTE)
        val dow = calendar.get(java.util.Calendar.DAY_OF_WEEK)
        val today = if (dow == java.util.Calendar.SUNDAY) 7 else dow - 1
        val days = rest.optJSONArray("days")
        fun dayAllowed(day: Int): Boolean {
            if (days == null || days.length() == 0) return true
            for (index in 0 until days.length()) if (days.optInt(index) == day) return true
            return false
        }
        var todayNext: Int? = null
        for (index in 0 until windows.length()) {
            val window = windows.optJSONObject(index) ?: continue
            val start = parseRestClock(window.optString("start")) ?: continue
            if (dayAllowed(today) && start > nowMinute) {
                if (todayNext == null || start < todayNext!!) todayNext = start
            }
        }
        if (todayNext != null) return "今天 " + formatRestClock(todayNext!!)
        for (offset in 1..7) {
            val day = ((today - 1 + offset) % 7) + 1
            if (!dayAllowed(day)) continue
            var first: Int? = null
            for (index in 0 until windows.length()) {
                val window = windows.optJSONObject(index) ?: continue
                val start = parseRestClock(window.optString("start")) ?: continue
                if (first == null || start < first!!) first = start
            }
            if (first != null) {
                val label = if (offset == 1) "明天" else "周" + "一二三四五六日"[day - 1]
                return "$label " + formatRestClock(first!!)
            }
        }
        return null
    }

    private fun parseRestClock(text: String): Int? {
        val parts = text.trim().split(":")
        if (parts.size != 2) return null
        val hour = parts[0].toIntOrNull() ?: return null
        val minute = parts[1].toIntOrNull() ?: return null
        if (hour !in 0..23 || minute !in 0..59) return null
        return hour * 60 + minute
    }

    private fun formatRestClock(minutes: Int): String =
        String.format(Locale.US, "%02d:%02d", minutes / 60, minutes % 60)

    // ---------- 使用时长限制 ----------

    private fun setupUsage() {
        etUsageLimit = findViewById(R.id.etUsageLimit)
        etUsageText = findViewById(R.id.etUsageText)
        swUsageEnabled = findViewById(R.id.swUsageEnabled)
        swUsageAllowQuiz = findViewById(R.id.swUsageAllowQuiz)
        tvUsageStatus = findViewById(R.id.tvUsageStatus)
        tvUsageHistory = findViewById(R.id.tvUsageHistory)
        llUsageDays = findViewById(R.id.llUsageDays)
        btnUsageSave = findViewById(R.id.btnUsageSave)

        val labels = arrayOf("一", "二", "三", "四", "五", "六", "日")
        for (index in labels.indices) {
            val box = android.widget.CheckBox(this)
            box.text = labels[index]
            box.textSize = 12f
            llUsageDays.addView(
                box,
                android.widget.LinearLayout.LayoutParams(
                    0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                )
            )
            usageDayBoxes.add(box)
        }

        findViewById<View>(R.id.btnUsageDaysAll).setOnClickListener { setUsageDays(emptySet()) }
        findViewById<View>(R.id.btnUsageDaysWork).setOnClickListener { setUsageDays(setOf(1, 2, 3, 4, 5)) }
        findViewById<View>(R.id.btnUsageDaysWeekend).setOnClickListener { setUsageDays(setOf(6, 7)) }
        swUsageEnabled.setOnCheckedChangeListener { _, _ ->
            if (!usageApplying) saveUsageConfig()
        }
        btnUsageSave.setOnClickListener { saveUsageConfig() }
        findViewById<View>(R.id.btnUsageExtend15).setOnClickListener {
            usageAction("/usage/extend", JSONObject().put("minutes", 15))
        }
        findViewById<View>(R.id.btnUsageExtend30).setOnClickListener {
            usageAction("/usage/extend", JSONObject().put("minutes", 30))
        }
        findViewById<View>(R.id.btnUsageReset).setOnClickListener {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("今日重置")
                .setMessage("将今日已用时长清零并解除锁定，确定？")
                .setPositiveButton("确定") { _, _ -> usageAction("/usage/reset", JSONObject()) }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun setUsageDays(days: Set<Int>) {
        for (index in usageDayBoxes.indices) {
            usageDayBoxes[index].isChecked = days.contains(index + 1)
        }
    }

    private fun saveUsageConfig() {
        val list = bases()
        if (list.isEmpty()) {
            log("请先填写服务器地址")
            return
        }
        val limit = etUsageLimit.text?.toString()?.trim()?.toIntOrNull() ?: 120
        if (limit !in 0..1440) {
            log("每日额度需在 0~1440 分钟之间")
            return
        }
        val days = JSONArray()
        for (index in usageDayBoxes.indices) {
            if (usageDayBoxes[index].isChecked) days.put(index + 1)
        }
        val body = JSONObject().apply {
            put("enabled", swUsageEnabled.isChecked)
            put("limit_minutes", limit)
            put("text", etUsageText.text?.toString()?.trim().orEmpty())
            put("days", days)
            put("allow_quiz", swUsageAllowQuiz.isChecked)
        }.toString()

        btnUsageSave.isEnabled = false
        io.execute {
            var status: JSONObject? = null
            var error = ""
            for (b in list) {
                try {
                    val response = TtsApi.request(b, "/usage/save", token(), body)
                    val json = runCatching { response.json() }.getOrNull()
                    if (response.ok && json != null && json.optBoolean("ok", false)) {
                        status = json
                        break
                    }
                    val detail = json?.optString("error").orEmpty()
                    error = "保存使用时长设置失败：" + detail.ifEmpty { "HTTP ${response.code}" }
                } catch (e: Exception) {
                    error = "保存使用时长设置失败：${e.message ?: e.javaClass.simpleName}"
                }
            }
            val result = status
            main.post {
                if (destroyed) return@post
                btnUsageSave.isEnabled = true
                if (result != null) {
                    log("使用时长设置已保存")
                    applyUsageConfig(result)
                } else {
                    log(error)
                }
            }
        }
    }

    private fun loadUsageConfig() {
        val list = bases()
        if (list.isEmpty()) return
        io.execute {
            var status: JSONObject? = null
            for (b in list) {
                try {
                    val response = TtsApi.request(b, "/usage/status", token())
                    val json = runCatching { response.json() }.getOrNull()
                    if (response.ok && json != null && json.optBoolean("ok", false)) {
                        status = json
                        break
                    }
                } catch (_: Exception) {
                }
            }
            val result = status
            main.post { if (!destroyed && result != null) applyUsageConfig(result) }
        }
    }

    private fun applyUsageConfig(status: JSONObject) {
        usageApplying = true
        swUsageEnabled.isChecked = status.optBoolean("enabled", false)
        swUsageAllowQuiz.isChecked = status.optBoolean("allow_quiz", false)
        usageApplying = false
        etUsageLimit.setText(status.optInt("limit_minutes", 120).toString())
        val text = status.optString("text")
        if (text.isNotEmpty()) etUsageText.setText(text)

        val selected = mutableSetOf<Int>()
        status.optJSONArray("days")?.let { array ->
            for (index in 0 until array.length()) selected.add(array.optInt(index))
        }
        for (index in usageDayBoxes.indices) {
            usageDayBoxes[index].isChecked = selected.contains(index + 1)
        }
        updateUsageStatus(status)
    }

    private fun updateUsageStatus(status: JSONObject?) {
        if (status == null || !status.optBoolean("ok", false)) {
            tvUsageStatus.text = "未连接"
            tvUsageHistory.text = ""
            return
        }
        renderUsageHistory(status.optJSONObject("history"), status.optString("date"))
        if (!status.optBoolean("enabled", false)) {
            tvUsageStatus.text = getString(R.string.usage_status_off)
            return
        }
        val used = status.optInt("total_used_seconds", status.optInt("used_seconds", 0))
        val limit = status.optInt("limit_seconds", 0)
        if (limit <= 0) {
            tvUsageStatus.text = "未设置额度（不限时）"
            return
        }
        tvUsageStatus.text = if (status.optBoolean("locked", false)) {
            "已锁定，今日合计已用 " + formatUsageTime(used) + "，可通过加时或今日重置解除"
        } else {
            "今日合计已用 " + formatUsageTime(used) + " · 剩余 " +
                formatUsageTime(status.optInt("remaining_seconds", 0))
        }
    }

    private fun renderUsageHistory(history: JSONObject?, date: String) {
        if (history == null || history.length() == 0) {
            tvUsageHistory.text = ""
            return
        }
        val keys = history.keys().asSequence().toList().sorted().takeLast(7)
        val parts = keys.map { key ->
            val label = if (key.length >= 5) key.takeLast(5) else key
            "$label " + formatUsageTime(history.optLong(key, 0L).toInt())
        }
        tvUsageHistory.text = "近 7 天合计：" + parts.joinToString("  ")
    }

    private fun usageAction(path: String, body: JSONObject?) {
        val list = bases()
        if (list.isEmpty()) {
            log("请先填写服务器地址")
            return
        }
        io.execute {
            var status: JSONObject? = null
            var error = ""
            for (b in list) {
                try {
                    val response = TtsApi.request(b, path, token(), body?.toString())
                    val json = runCatching { response.json() }.getOrNull()
                    if (response.ok && json != null && json.optBoolean("ok", false)) {
                        status = json
                        break
                    }
                    error = json?.optString("error").orEmpty().ifEmpty { "HTTP ${response.code}" }
                } catch (e: Exception) {
                    error = e.message ?: e.javaClass.simpleName
                }
            }
            val result = status
            main.post {
                if (destroyed) return@post
                if (result != null) {
                    log(if (path.endsWith("reset")) "今日已用时长已重置" else "已加时")
                    applyUsageConfig(result)
                } else {
                    log("操作失败：$error")
                }
            }
        }
    }

    private fun ratioValue(view: android.widget.EditText, fallback: Int): Int =
        view.text?.toString()?.trim()?.toIntOrNull()?.coerceIn(0, 100) ?: fallback

    private fun formatUsageTime(seconds: Int): String {
        val total = seconds.coerceAtLeast(0)
        val hours = total / 3600
        val minutes = (total % 3600) / 60
        return when {
            hours > 0 -> String.format(Locale.US, "%d 小时 %02d 分", hours, minutes)
            total >= 60 -> "${minutes} 分钟"
            else -> "${total} 秒"
        }
    }

    // ---------- 界面辅助 ----------

    private fun loadVoices(json: JSONObject?) {
        val names = mutableListOf<String>()
        val array = json?.optJSONArray("voices")
        if (array != null) {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val name = item.optString("name")
                if (name.isNotEmpty()) names.add(name)
            }
        }
        voiceNames.clear()
        voiceNames.addAll(names)

        voiceAdapter.clear()
        voiceAdapter.add(getString(R.string.default_voice))
        voiceAdapter.addAll(names)
        voiceAdapter.notifyDataSetChanged()

        val restoreIndex = names.indexOf(savedVoice)
        if (restoreIndex >= 0) spVoice.setSelection(restoreIndex + 1)

        if (names.isNotEmpty()) log("已加载 ${names.size} 个语音")
    }

    // ---------- 弹题守护 ----------

    private fun setupQuiz() {
        spQuizInterval.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            quizIntervals.map { "${it / 60} 分钟" }
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        spQuizGrade.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            (1..6).map { "$it 年级" }
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        spQuizTerm.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            listOf("全部学期", "上学期", "下学期")
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        spQuizMode.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            listOf("单题", "连续答对", "按组")
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        spQuizType.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            listOf("题库答题", "数独")
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        spQuizSudokuSize.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            listOf("四宫格", "六宫格", "九宫格")
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        spQuizSudokuLevel.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            listOf("入门", "初级", "中级", "高级")
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        spQuizSudokuMode.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            listOf("固定难度", "按比例随机")
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        spQuizSudokuInterval.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            sudokuIntervals.map { "${it / 60} 分钟" }
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        spQuizInterval.setSelection(9)   // 默认 10 分钟
        spQuizType.setSelection(0)
        spQuizSudokuSize.setSelection(2)       // 默认九宫格
        spQuizSudokuLevel.setSelection(2)      // 默认中级
        spQuizSudokuMode.setSelection(0)       // 默认固定难度
        spQuizSudokuInterval.setSelection(14)  // 默认 15 分钟
        spQuizSudokuMode.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                updateSudokuVisibility()
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
        spQuizType.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                updateSudokuVisibility()
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
        updateSudokuVisibility()
        spQuizGrade.setSelection(2)      // 默认三年级
        spQuizTerm.setSelection(1)       // 默认上学期
        spQuizMode.setSelection(0)
        updateChapterButton()

        val unitReloader = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!applyingQuiz) loadQuizChapters()
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
        spQuizGrade.onItemSelectedListener = unitReloader
        spQuizTerm.onItemSelectedListener = unitReloader

        btnQuizChapter.setOnClickListener { showChapterDialog() }
        btnQuizSave.setOnClickListener { saveQuizConfig() }
        btnQuizNow.setOnClickListener { triggerQuiz() }
        btnQuizSkip.setOnClickListener { skipQuiz() }
        btnQuizPinSet.setOnClickListener { setQuizPin() }
        btnQuizRefresh.setOnClickListener {
            loadQuizConfig()
            refreshQuizStatus()
        }
        btnQuizBank.setOnClickListener { openQuestionBank() }
    }

    private fun updateSudokuVisibility() {
        val sudoku = spQuizType.selectedItemPosition == 1
        rowQuizSudoku.visibility = if (sudoku) View.VISIBLE else View.GONE
        rowQuizSudokuMode.visibility = if (sudoku) View.VISIBLE else View.GONE
        val ratio = sudoku && spQuizSudokuMode.selectedItemPosition == 1
        rowQuizSudokuRatio.visibility = if (ratio) View.VISIBLE else View.GONE
        tvSudokuRatioHint.visibility = if (ratio) View.VISIBLE else View.GONE
        spQuizSudokuLevel.visibility = if (sudoku && !ratio) View.VISIBLE else View.GONE
    }

    private fun updateChapterButton() {
        val state = if (selectedChapters.isEmpty()) {
            getString(R.string.quiz_chapter_all)
        } else {
            getString(R.string.quiz_chapter_selected, selectedChapters.size)
        }
        btnQuizChapter.text = getString(R.string.quiz_label_chapter_value, state)
    }

    private fun showChapterDialog() {
        if (quizChapters.isEmpty()) {
            log("没有可选单元，请先连接服务端并刷新")
            return
        }
        val values = quizChapters.toTypedArray()
        val checked = BooleanArray(values.size) { selectedChapters.contains(values[it]) }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.quiz_chapter_pick)
            .setMultiChoiceItems(values, checked) { _, which, isChecked ->
                if (isChecked) selectedChapters.add(values[which])
                else selectedChapters.remove(values[which])
            }
            .setNeutralButton(R.string.quiz_chapter_all) { _, _ ->
                selectedChapters.clear()
                updateChapterButton()
            }
            .setNegativeButton(R.string.quiz_bank_cancel, null)
            .setPositiveButton(R.string.quiz_bank_save) { _, _ -> updateChapterButton() }
            .show()
    }

    /** 从服务端拉取当前年级/学期下的单元列表。 */
    private fun loadQuizChapters() {
        val list = bases()
        if (list.isEmpty()) return
        val grade = spQuizGrade.selectedItemPosition + 1
        val term = quizTerms[spQuizTerm.selectedItemPosition]
        io.execute {
            val chapters = mutableListOf<String>()
            for (b in list) {
                try {
                    val query = "?grade=$grade&term=" +
                        java.net.URLEncoder.encode(term, "UTF-8")
                    val response = TtsApi.request(b, "/quiz/units$query", token(), null, 6000)
                    val body = runCatching { response.json() }.getOrNull()
                    val items = body?.optJSONArray("items")
                    if (response.ok && body != null && body.optBoolean("ok") && items != null) {
                        for (i in 0 until items.length()) {
                            val chapter = items.optJSONObject(i)?.optString("chapter").orEmpty()
                            if (chapter.isNotEmpty() && !chapters.contains(chapter)) {
                                chapters.add(chapter)
                            }
                        }
                        break
                    }
                } catch (e: Exception) {
                    // 换下一个地址重试
                }
            }
            main.post {
                if (destroyed) return@post
                quizChapters = mutableListOf<String>().apply { addAll(chapters) }
                selectedChapters.retainAll(quizChapters.toSet())
                updateChapterButton()
            }
        }
    }

    private fun openQuestionBank() {
        val base = bases().firstOrNull()
        if (base == null) {
            log("请先填写服务器地址")
            return
        }
        val intent = android.content.Intent(this, QuestionBankActivity::class.java)
        intent.putExtra("address", base)
        intent.putExtra("token", token())
        startActivity(intent)
    }

    private fun loadQuizConfig() {
        val list = bases()
        if (list.isEmpty()) {
            log("请先填写服务器地址")
            return
        }
        io.execute {
            var json: JSONObject? = null
            var error = ""
            for (b in list) {
                try {
                    val response = TtsApi.request(b, "/quiz/config", token(), null, 6000)
                    val body = runCatching { response.json() }.getOrNull()
                    if (response.ok && body != null && body.optBoolean("ok")) {
                        json = body
                        break
                    }
                    error = body?.optString("error").orEmpty().ifEmpty { "HTTP ${response.code}" }
                } catch (e: Exception) {
                    error = e.message ?: e.javaClass.simpleName
                }
            }
            main.post {
                if (destroyed) return@post
                if (json != null) {
                    applyQuizConfig(json)
                } else {
                    log("读取弹题配置失败：$error")
                }
            }
        }
    }

    private fun applyQuizConfig(json: JSONObject?) {
        val cfg = json?.optJSONObject("config") ?: return
        applyingQuiz = true
        swQuizEnabled.isChecked = cfg.optBoolean("enabled")
        swQuizLock.isChecked = cfg.optBoolean("lock_input", true)
        swQuizPractice.isChecked = cfg.optBoolean("practice")
        swQuizSchedule.isChecked = cfg.optBoolean("schedule_enabled")
        swQuizAppFilter.isChecked = cfg.optBoolean("app_filter_enabled")
        swQuizSound.isChecked = cfg.optBoolean("sound_enabled", true)
        swQuizHdmi.isChecked = cfg.optBoolean("hdmi_pause", true)
        val volume = cfg.optInt("sound_volume", 100).coerceIn(0, 100)
        sbQuizVolume.progress = volume
        tvQuizVolume.text = volume.toString()

        val appRules = cfg.optJSONArray("app_rules")
        val ruleList = mutableListOf<String>()
        if (appRules != null) {
            for (i in 0 until appRules.length()) {
                val text = appRules.optString(i).trim()
                if (text.isNotEmpty()) ruleList.add(text)
            }
        }
        etQuizApps.setText(ruleList.joinToString(","))

        val interval = cfg.optInt("interval", 600)
        val intervalIndex = quizIntervals.indexOfFirst { it == interval }
        spQuizInterval.setSelection(
            if (intervalIndex >= 0) intervalIndex
            else ((interval / 60) - 1).coerceIn(0, quizIntervals.size - 1)
        )
        spQuizGrade.setSelection((cfg.optInt("grade", 3) - 1).coerceIn(0, 5))
        spQuizType.setSelection(if (cfg.optString("question_type") == "sudoku") 1 else 0)
        val sudokuSizeIndex = sudokuSizes.indexOf(cfg.optInt("sudoku_size", 9))
        spQuizSudokuSize.setSelection(if (sudokuSizeIndex >= 0) sudokuSizeIndex else 2)
        val sudokuLevelIndex = sudokuLevels.indexOf(cfg.optString("sudoku_level", "medium"))
        spQuizSudokuLevel.setSelection(if (sudokuLevelIndex >= 0) sudokuLevelIndex else 2)
        val sudokuModeIndex = sudokuModes.indexOf(cfg.optString("sudoku_level_mode", "fixed"))
        spQuizSudokuMode.setSelection(if (sudokuModeIndex >= 0) sudokuModeIndex else 0)
        val ratios = cfg.optJSONObject("sudoku_ratios")
        etSudokuRatioEntry.setText((ratios?.optInt("entry", 10) ?: 10).toString())
        etSudokuRatioEasy.setText((ratios?.optInt("easy", 30) ?: 30).toString())
        etSudokuRatioMedium.setText((ratios?.optInt("medium", 40) ?: 40).toString())
        etSudokuRatioHard.setText((ratios?.optInt("hard", 20) ?: 20).toString())
        val sudokuInterval = cfg.optInt("sudoku_interval", 900)
        spQuizSudokuInterval.setSelection(
            ((sudokuInterval / 60) - 1).coerceIn(0, sudokuIntervals.size - 1)
        )
        updateSudokuVisibility()
        spQuizTerm.setSelection(quizTerms.indexOf(cfg.optString("term", "上")).let {
            if (it >= 0) it else 1
        })
        spQuizMode.setSelection(when (cfg.optString("mode")) {
            "streak" -> 1
            "group" -> 2
            else -> 0
        })

        etQuizStreak.setText(cfg.optInt("streak", 3).toString())
        etQuizGroupSize.setText(cfg.optInt("group_size", 5).toString())
        etQuizPass.setText(cfg.optInt("pass_percent", 60).toString())

        val weights = cfg.optJSONArray("weights")
        etQuizWeights.setText(
            if (weights != null && weights.length() == 3) {
                "${weights.optInt(0)},${weights.optInt(1)},${weights.optInt(2)}"
            } else {
                "5,3,2"
            }
        )

        val windows = cfg.optJSONArray("windows")
        val windowList = mutableListOf<String>()
        if (windows != null) {
            for (i in 0 until windows.length()) {
                val text = windows.optString(i).trim()
                if (text.isNotEmpty()) windowList.add(text)
            }
        }
        etQuizWindows.setText(windowList.joinToString(","))

        val savedChapters = mutableListOf<String>()
        val chapterArray = cfg.optJSONArray("chapters")
        if (chapterArray != null) {
            for (i in 0 until chapterArray.length()) {
                val name = chapterArray.optString(i).trim()
                if (name.isNotEmpty() && !savedChapters.contains(name)) savedChapters.add(name)
            }
        }
        val singleChapter = cfg.optString("chapter", "").trim()
        if (savedChapters.isEmpty() && singleChapter.isNotEmpty()) savedChapters.add(singleChapter)
        quizChapters = mutableListOf<String>().apply { addAll(savedChapters) }
        selectedChapters.clear()
        selectedChapters.addAll(savedChapters)
        updateChapterButton()
        applyingQuiz = false
        loadQuizChapters()
    }

    private fun saveQuizConfig() {
        val list = bases()
        if (list.isEmpty()) {
            log("请先填写服务器地址")
            return
        }
        val weights = etQuizWeights.text?.toString().orEmpty()
            .split(",", "，")
            .mapNotNull { it.trim().toIntOrNull() }
            .take(3)
        if (weights.size != 3) {
            log("学科配比格式应为 5,3,2")
            return
        }
        val windows = etQuizWindows.text?.toString().orEmpty()
            .split(",", "，")
            .map { it.trim() }
            .filter { it.matches(Regex("""\d{1,2}:\d{2}-\d{1,2}:\d{2}""")) }
        val appRules = etQuizApps.text?.toString().orEmpty()
            .split(",", "，", ";", "；")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (swQuizAppFilter.isChecked && appRules.isEmpty()) {
            log("已开启指定软件出题，请先填写软件关键字，或关闭该开关")
            return
        }

        // 设置了生效时段却忘记打开总开关是常见误操作，保存时自动补上
        if (swQuizSchedule.isChecked && windows.isNotEmpty() && !swQuizEnabled.isChecked) {
            swQuizEnabled.isChecked = true
            log("已设置生效时段，同时启用弹题守护")
        }

        val payload = JSONObject()
            .put("enabled", swQuizEnabled.isChecked)
            .put("interval", quizIntervals[spQuizInterval.selectedItemPosition])
            .put("grade", spQuizGrade.selectedItemPosition + 1)
            .put("term", quizTerms[spQuizTerm.selectedItemPosition])
            .put("chapter", if (selectedChapters.size == 1) selectedChapters.first() else "")
            .put("chapters", org.json.JSONArray(selectedChapters.toList()))
            .put("weights", org.json.JSONArray(weights))
            .put("mode", quizModes[spQuizMode.selectedItemPosition])
            .put("streak", etQuizStreak.text?.toString()?.toIntOrNull() ?: 3)
            .put("group_size", etQuizGroupSize.text?.toString()?.toIntOrNull() ?: 5)
            .put("pass_percent", etQuizPass.text?.toString()?.toIntOrNull() ?: 60)
            .put("lock_input", swQuizLock.isChecked)
            .put("practice", swQuizPractice.isChecked)
            .put("schedule_enabled", swQuizSchedule.isChecked)
            .put("windows", org.json.JSONArray(windows))
            .put("app_filter_enabled", swQuizAppFilter.isChecked)
            .put("app_rules", org.json.JSONArray(appRules))
            .put("sound_enabled", swQuizSound.isChecked)
            .put("hdmi_pause", swQuizHdmi.isChecked)
            .put("sound_volume", sbQuizVolume.progress)
            .put("question_type", quizTypes[spQuizType.selectedItemPosition])
            .put("sudoku_size", sudokuSizes[spQuizSudokuSize.selectedItemPosition])
            .put("sudoku_level", sudokuLevels[spQuizSudokuLevel.selectedItemPosition])
            .put("sudoku_level_mode", sudokuModes[spQuizSudokuMode.selectedItemPosition])
            .put("sudoku_ratios", JSONObject()
                .put("entry", ratioValue(etSudokuRatioEntry, 10))
                .put("easy", ratioValue(etSudokuRatioEasy, 30))
                .put("medium", ratioValue(etSudokuRatioMedium, 40))
                .put("hard", ratioValue(etSudokuRatioHard, 20)))
            .put("sudoku_interval", sudokuIntervals[spQuizSudokuInterval.selectedItemPosition])
        val pin = etQuizOldPin.text?.toString()?.trim().orEmpty()
        if (pin.isNotEmpty()) payload.put("pin", pin)

        io.execute {
            var ok = false
            var message = ""
            var statusJson: JSONObject? = null
            for (b in list) {
                try {
                    val response = TtsApi.request(b, "/quiz/config", token(), payload.toString(), 8000)
                    val body = runCatching { response.json() }.getOrNull()
                    if (response.ok && body != null && body.optBoolean("ok")) {
                        ok = true
                        statusJson = body.optJSONObject("status")
                        break
                    }
                    message = body?.optString("error").orEmpty().ifEmpty { "HTTP ${response.code}" }
                } catch (e: Exception) {
                    message = e.message ?: e.javaClass.simpleName
                }
            }
            main.post {
                if (destroyed) return@post
                if (ok) {
                    log("弹题配置已保存")
                    applyQuizConfig(statusJson)
                    updateQuizStatus(statusJson)
                } else {
                    log("保存失败：$message")
                }
            }
        }
    }

    private fun triggerQuiz() {
        val list = bases()
        if (list.isEmpty()) {
            log("请先填写服务器地址")
            return
        }
        io.execute {
            var ok = false
            var message = ""
            for (b in list) {
                try {
                    val response = TtsApi.request(b, "/quiz/now", token(), "{}", 8000)
                    val body = runCatching { response.json() }.getOrNull()
                    if (response.ok && body != null && body.optBoolean("ok")) {
                        ok = true
                        break
                    }
                    message = body?.optString("error").orEmpty().ifEmpty { "HTTP ${response.code}" }
                } catch (e: Exception) {
                    message = e.message ?: e.javaClass.simpleName
                }
            }
            main.post {
                if (destroyed) return@post
                if (ok) {
                    log("已通知服务端立即出题")
                    refreshQuizStatus()
                } else {
                    log("出题失败：$message")
                }
            }
        }
    }

    private fun skipQuiz() {
        val pin = etQuizOldPin.text?.toString()?.trim().orEmpty()
        if (pin.isEmpty()) {
            promptPin { skipQuizWithPin(it) }
        } else {
            skipQuizWithPin(pin)
        }
    }

    private fun skipQuizWithPin(pin: String) {
        val list = bases()
        if (list.isEmpty()) {
            log("请先填写服务器地址")
            return
        }
        io.execute {
            var ok = false
            var message = ""
            for (b in list) {
                try {
                    val payload = JSONObject().put("pin", pin).toString()
                    val response = TtsApi.request(b, "/quiz/skip", token(), payload, 8000)
                    val body = runCatching { response.json() }.getOrNull()
                    if (response.ok && body != null && body.optBoolean("ok")) {
                        ok = true
                        message = body.optString("message")
                        break
                    }
                    message = body?.optString("error").orEmpty().ifEmpty { "HTTP ${response.code}" }
                } catch (e: Exception) {
                    message = e.message ?: e.javaClass.simpleName
                }
            }
            main.post {
                if (destroyed) return@post
                log(if (ok) message.ifEmpty { "已跳过本次答题" } else "跳过失败：$message")
                if (ok) refreshQuizStatus()
            }
        }
    }

    private fun setQuizPin() {
        val newPin = etQuizNewPin.text?.toString()?.trim().orEmpty()
        if (newPin.isEmpty()) {
            log("请输入新家长密码（4-8 位数字）")
            return
        }
        val list = bases()
        if (list.isEmpty()) {
            log("请先填写服务器地址")
            return
        }
        val oldPin = etQuizOldPin.text?.toString()?.trim().orEmpty()
        io.execute {
            var ok = false
            var message = ""
            for (b in list) {
                try {
                    val payload = JSONObject()
                        .put("pin", oldPin)
                        .put("new_pin", newPin)
                        .toString()
                    val response = TtsApi.request(b, "/quiz/pin", token(), payload, 8000)
                    val body = runCatching { response.json() }.getOrNull()
                    if (response.ok && body != null && body.optBoolean("ok")) {
                        ok = true
                        break
                    }
                    message = body?.optString("error").orEmpty().ifEmpty { "HTTP ${response.code}" }
                } catch (e: Exception) {
                    message = e.message ?: e.javaClass.simpleName
                }
            }
            main.post {
                if (destroyed) return@post
                if (ok) {
                    log("家长密码已设置")
                    etQuizOldPin.setText(newPin)
                    etQuizNewPin.setText("")
                    refreshQuizStatus()
                } else {
                    log("设置密码失败：$message")
                }
            }
        }
    }

    private fun refreshQuizStatus() {
        val list = bases()
        if (list.isEmpty()) return
        io.execute {
            var json: JSONObject? = null
            for (b in list) {
                val response = runCatching {
                    TtsApi.request(b, "/quiz/status", token(), null, 5000)
                }.getOrNull()
                if (response != null && response.ok) {
                    json = runCatching { response.json() }.getOrNull()
                    break
                }
            }
            main.post {
                if (!destroyed) updateQuizStatus(json)
            }
        }
    }

    private fun updateQuizStatus(json: JSONObject?) {
        if (json == null) {
            tvQuizStatus.text = "状态：未连接"
            tvQuizForeground.text = getString(R.string.quiz_foreground_none)
            updateSoundLabels(null)
            return
        }
        val builder = StringBuilder()
        when (json.optString("state")) {
            "asking" -> {
                builder.append("正在答题 · ")
                    .append(json.optString("progress").ifEmpty { "等待作答" })
                val sudoku = json.optJSONObject("sudoku")
                if (sudoku != null) {
                    builder.append(" · 用时 ").append(formatSeconds(sudoku.optInt("elapsed")))
                    if (sudoku.has("hints_left")) {
                        builder.append(" · 提示剩余 ").append(sudoku.optInt("hints_left"))
                    }
                }
            }
            "pending" -> builder.append("守护中 · 下次 ")
                .append(formatSeconds(json.optInt("seconds_left")))
            else -> builder.append(if (json.optBoolean("enabled")) "等待出题" else "未启用")
        }
        val today = json.optJSONObject("today")
        builder.append(" · 今日 ")
            .append(today?.optInt("correct") ?: 0)
            .append("/")
            .append(today?.optInt("total") ?: 0)
            .append(" 正确")
        builder.append(if (json.optBoolean("pin_set")) " · 已设密码" else " · 未设密码")
        val bank = json.optJSONObject("bank")
        val bankTotal = bank?.optInt("total") ?: 0
        if (bankTotal > 0) builder.append(" · 题库 ").append(bankTotal)
        tvQuizStatus.text = builder.toString()

        val foreground = json.optJSONObject("foreground")
        val process = foreground?.optString("process").orEmpty()
        if (process.isEmpty()) {
            tvQuizForeground.text = getString(R.string.quiz_foreground_none)
        } else {
            val title = foreground?.optString("title").orEmpty()
            val name = if (title.isNotEmpty() && title != process) {
                "$process · ${title.take(40)}"
            } else {
                process
            }
            val filterOn = json.optJSONObject("config")?.optBoolean("app_filter_enabled") == true
            val suffix = if (!filterOn) {
                ""
            } else if (foreground?.optBoolean("matched") == true) {
                getString(R.string.quiz_foreground_matched)
            } else {
                getString(R.string.quiz_foreground_unmatched)
            }
            tvQuizForeground.text = getString(R.string.quiz_foreground, name + suffix)
        }
        updateSoundLabels(json.optJSONObject("sound"))
    }

    private fun updateSoundLabels(sound: JSONObject?) {
        tvQuizSoundCorrect.text = soundLabel(R.string.quiz_sound_correct, "correct", sound)
        tvQuizSoundWrong.text = soundLabel(R.string.quiz_sound_wrong, "wrong", sound)
    }

    private fun soundLabel(titleRes: Int, kind: String, sound: JSONObject?): String {
        val title = getString(titleRes)
        val item = sound?.optJSONObject(kind)
        return if (item?.optBoolean("custom") == true) {
            val size = item.optInt("size")
            "$title：" + getString(R.string.quiz_sound_custom, "${size / 1024} KB")
        } else {
            "$title：" + getString(R.string.quiz_sound_default)
        }
    }

    private fun chooseSound(kind: String) {
        pendingSoundKind = kind
        pickSoundLauncher.launch("audio/*")
    }

    private fun uploadQuizSound(uri: android.net.Uri, kind: String) {
        val list = bases()
        if (list.isEmpty()) {
            log("请先填写服务器地址")
            return
        }
        io.execute {
            val bytes = try {
                contentResolver.openInputStream(uri)?.use { it.readBytes() }
            } catch (e: Exception) {
                null
            }
            if (bytes == null) {
                main.post { if (!destroyed) log("读取音频失败") }
                return@execute
            }
            if (bytes.size > 2 * 1024 * 1024) {
                main.post { if (!destroyed) log("音效文件不能超过 2MB") }
                return@execute
            }
            val name = queryDisplayName(uri).ifEmpty { "$kind.mp3" }
            var ok = false
            var message = ""
            for (b in list) {
                val (success, error) = TtsApi.saveQuizSound(b, token(), kind, name, bytes)
                if (success) {
                    ok = true
                    break
                }
                message = error
            }
            main.post {
                if (destroyed) return@post
                if (ok) {
                    log("已上传${if (kind == "correct") "答对" else "答错"}音效")
                    refreshQuizStatus()
                } else {
                    log("上传失败：$message")
                }
            }
        }
    }

    private fun previewQuizSound(kind: String) {
        val list = bases()
        if (list.isEmpty()) {
            log("请先填写服务器地址")
            return
        }
        io.execute {
            var ok = false
            var message = ""
            for (b in list) {
                val (success, error) = TtsApi.testQuizSound(b, token(), kind)
                if (success) {
                    ok = true
                    break
                }
                message = error
            }
            main.post {
                if (destroyed) return@post
                log(if (ok) "已在电脑上试听" else "试听失败：$message")
            }
        }
    }

    private fun resetQuizSounds() {
        val list = bases()
        if (list.isEmpty()) {
            log("请先填写服务器地址")
            return
        }
        io.execute {
            var ok = false
            var message = ""
            for (b in list) {
                val correct = TtsApi.resetQuizSound(b, token(), "correct")
                val wrong = TtsApi.resetQuizSound(b, token(), "wrong")
                if (correct.first && wrong.first) {
                    ok = true
                    break
                }
                message = correct.second.ifEmpty { wrong.second }
            }
            main.post {
                if (destroyed) return@post
                if (ok) {
                    log("已恢复默认音效")
                    refreshQuizStatus()
                } else {
                    log("恢复失败：$message")
                }
            }
        }
    }

    private fun saveQuizVolume(volume: Int) {
        val list = bases()
        if (list.isEmpty()) return
        val payload = JSONObject().put("sound_volume", volume)
        io.execute {
            var ok = false
            var message = ""
            for (b in list) {
                try {
                    val response = TtsApi.request(b, "/quiz/config", token(), payload.toString(), 8000)
                    val body = runCatching { response.json() }.getOrNull()
                    if (response.ok && body?.optBoolean("ok") == true) {
                        ok = true
                        break
                    }
                    message = body?.optString("error").orEmpty().ifEmpty { "HTTP ${response.code}" }
                } catch (e: Exception) {
                    message = e.message ?: "保存失败"
                }
            }
            main.post {
                if (destroyed) return@post
                if (!ok) log("音量保存失败：$message")
            }
        }
    }

    private fun formatSeconds(seconds: Int): String {
        if (seconds <= 0) return "即将出题"
        return if (seconds >= 60) {
            "${seconds / 60} 分 ${seconds % 60} 秒后"
        } else {
            "$seconds 秒后"
        }
    }

    private fun promptPin(onOk: (String) -> Unit) {
        val input = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                    android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "家长密码"
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("输入家长密码")
            .setView(input)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                onOk(input.text.toString().trim())
            }
            .show()
    }

    private fun updateStatus(json: JSONObject?) {
        if (json == null) {
            tvStatus.text = getString(R.string.status_not_connected)
            btnStop.isEnabled = false
            return
        }
        val speaking = json.optBoolean("speaking")
        val queued = json.optInt("queued")
        val voice = json.optString("voice")
        val current = json.optString("current_text")

        val builder = StringBuilder(if (speaking) "播报中" else "已连接 · 空闲")
        if (queued > 0) builder.append(" · 队列 ").append(queued)
        if (voice.isNotEmpty()) {
            builder.append(" · ").append(voice.replace("Microsoft ", "").replace(" Desktop", ""))
        }
        if (speaking && current.isNotEmpty()) builder.append("\n").append(current.take(60))
        tvStatus.text = builder.toString()
        btnStop.isEnabled = speaking || queued > 0
    }

    // ---------- 文件传输 ----------

    private fun queryDisplayName(uri: android.net.Uri): String {
        var name = "file"
        runCatching {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (c.moveToFirst() && idx >= 0) {
                    c.getString(idx)?.let { name = it }
                }
            }
        }
        return name.substringAfterLast('/').substringAfterLast('\\')
    }

    private fun uploadFile(uri: android.net.Uri, dir: String) {
        val list = bases()
        if (list.isEmpty()) {
            log("请先填写服务器地址")
            return
        }
        val name = queryDisplayName(uri)
        log("读取文件：$name")
        io.execute {
            val bytes = runCatching {
                contentResolver.openInputStream(uri)?.use { it.readBytes() }
            }.getOrNull()
            if (bytes == null) {
                main.post { log("读取文件失败：$name") }
                return@execute
            }
            if (bytes.size > 50 * 1024 * 1024) {
                main.post { log("文件超过 50MB 限制（%.1f MB）".format(bytes.size / 1024.0 / 1024.0)) }
                return@execute
            }
            main.post { log("上传中：$name → /$dir（%.1f KB）".format(bytes.size / 1024.0)) }
            var ok = false
            var message = ""
            for (b in list) {
                val (o, m) = TtsApi.upload(b, token(), name, bytes, dir)
                message = m
                if (o) { ok = true; break }
            }
            main.post { log(if (ok) message else "上传失败：$message") }
        }
    }

    /** 服务端文件管理器对话框。pickDirForUpload=true 时为上传选目标目录；
     *  false 时点文件即下载。 */
    private fun openServerFileBrowser(pickDirForUpload: Boolean) {
        val list = bases()
        if (list.isEmpty()) {
            log("请先填写服务器地址")
            return
        }
        val dp = resources.displayMetrics.density
        val pathView = TextView(this).apply {
            setPadding((16 * dp).toInt(), (12 * dp).toInt(), (16 * dp).toInt(), (4 * dp).toInt())
            textSize = 13f
        }
        val listView = android.widget.ListView(this)
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(pathView)
            addView(listView, android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, (380 * dp).toInt()))
        }
        val builder = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(if (pickDirForUpload) "选择上传到哪个目录" else "服务端文件（点击文件下载）")
            .setView(container)
            .setNegativeButton("取消", null)
        if (pickDirForUpload) {
            builder.setPositiveButton("上传到当前目录", null)
        }
        val dialog = builder.create()
        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, mutableListOf<String>())
        listView.adapter = adapter

        var currentPath = ""
        var parentPath = ""
        var dirs = listOf<String>()
        var files = listOf<Pair<String, Long>>()

        fun refreshList() {
            pathView.text = "位置：/" + currentPath
            val items = mutableListOf<String>()
            if (currentPath.isNotEmpty()) items.add("⬆ 上级目录")
            dirs.forEach { items.add("📁 $it") }
            files.forEach { (n, s) -> items.add("📄 %s（%.1f KB）".format(n, s / 1024.0)) }
            if (items.isEmpty()) items.add("（空目录）")
            adapter.clear()
            adapter.addAll(items)
            adapter.notifyDataSetChanged()
        }

        fun load(path: String) {
            io.execute {
                var json: JSONObject? = null
                var err: String? = null
                for (b in list) {
                    val (j, e) = TtsApi.browse(b, token(), path)
                    if (j != null) { json = j; break }
                    err = e
                }
                main.post {
                    if (json == null) {
                        log("读取目录失败：${err ?: "未知错误"}")
                        return@post
                    }
                    currentPath = json.optString("path")
                    parentPath = json.optString("parent")
                    val dArr = json.optJSONArray("dirs")
                    dirs = (0 until (dArr?.length() ?: 0)).map { dArr!!.getString(it) }
                    val fArr = json.optJSONArray("files")
                    files = (0 until (fArr?.length() ?: 0)).map {
                        val o = fArr!!.getJSONObject(it)
                        o.optString("name") to o.optLong("size")
                    }
                    refreshList()
                }
            }
        }

        listView.setOnItemClickListener { _, _, position, _ ->
            var idx = position
            if (currentPath.isNotEmpty()) {
                if (idx == 0) {
                    load(parentPath)
                    return@setOnItemClickListener
                }
                idx--
            }
            if (idx < dirs.size) {
                load(if (currentPath.isEmpty()) dirs[idx] else "$currentPath/${dirs[idx]}")
            } else {
                val fi = idx - dirs.size
                if (fi < files.size && !pickDirForUpload) {
                    dialog.dismiss()
                    downloadFile(files[fi].first, currentPath)
                }
            }
        }

        dialog.setOnShowListener {
            if (pickDirForUpload) {
                dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
                    .setOnClickListener {
                        val uri = pendingUploadUri
                        dialog.dismiss()
                        pendingUploadUri = null
                        if (uri != null) uploadFile(uri, currentPath)
                    }
            }
        }
        dialog.show()
        load("")
    }

    private fun downloadFile(name: String, dir: String = "") {
        val list = bases()
        if (list.isEmpty()) return
        log("下载中：$name")
        io.execute {
            var bytes: ByteArray? = null
            var lastErr: Exception? = null
            for (b in list) {
                try {
                    bytes = TtsApi.downloadBytes(b, token(), name, dir)
                    break
                } catch (e: Exception) {
                    lastErr = e
                }
            }
            val data = bytes
            main.post {
                if (data == null) {
                    log("下载失败：${lastErr?.message}")
                } else {
                    try {
                        val saved = saveDownload(name, data)
                        log("已下载（%.1f KB）→ %s".format(data.size / 1024.0, saved))
                    } catch (e: Exception) {
                        log("保存失败：${e.message}")
                    }
                }
            }
        }
    }

    private fun saveDownload(name: String, bytes: ByteArray): String {
        return if (Build.VERSION.SDK_INT >= 29) {
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
                put(android.provider.MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
            }
            val uri = contentResolver.insert(
                android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
            ) ?: throw java.io.IOException("无法创建下载文件")
            contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                ?: throw java.io.IOException("写入失败")
            "系统下载目录/$name"
        } else {
            val dir = getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS) ?: filesDir
            val out = java.io.File(dir, name)
            out.writeBytes(bytes)
            out.absolutePath
        }
    }

    private fun log(message: String) {
        tvLog.append("[${timeFormat.format(Date())}] $message\n")
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun token(): String = etToken.text?.toString()?.trim().orEmpty()

    private fun rateValue(): Int = sbRate.progress - 10

    private fun volumeValue(): Int = sbVolume.progress

    private fun selectedVoice(): String {
        val position = spVoice.selectedItemPosition
        return if (position >= 1 && position - 1 < voiceNames.size) voiceNames[position - 1] else ""
    }

    private fun refreshRateLabel() {
        tvRate.text = "语速 ${rateValue()}"
    }

    private fun refreshVolumeLabel() {
        tvVolume.text = "音量 ${volumeValue()}"
    }

    private fun loadAddressHistory() {
        val raw = prefs.getString("address_history", "") ?: ""
        addressHistory.clear()
        if (raw.isNotEmpty()) {
            raw.split("\n").filter { it.isNotBlank() }.forEach { addressHistory.add(it) }
        }
        addressHistoryAdapter.clear()
        addressHistoryAdapter.add(getString(R.string.select_address_hint))
        addressHistoryAdapter.addAll(addressHistory)
        addressHistoryAdapter.notifyDataSetChanged()
        spAddressHistory.setSelection(0)
    }

    private fun saveAddressToHistory(address: String) {
        val addr = address.trim()
        if (addr.isEmpty()) return
        addressHistory.remove(addr)
        addressHistory.add(0, addr)
        while (addressHistory.size > 10) {
            addressHistory.removeAt(addressHistory.size - 1)
        }
        prefs.edit().putString("address_history", addressHistory.joinToString("\n")).apply()
        loadAddressHistory()
    }

    private fun saveSettings() {
        prefs.edit()
            .putString("address", etAddress.text?.toString().orEmpty())
            .putString("token", token())
            .putString("voice", selectedVoice())
            .putInt("rate", rateValue())
            .putInt("volume", volumeValue())
            .putInt("shell", spShell.selectedItemPosition)
            .apply()
        saveAddressToHistory(etAddress.text?.toString().orEmpty())
    }

    private fun restoreSettings() {
        etAddress.setText(prefs.getString("address", "") ?: "")
        etToken.setText(prefs.getString("token", "change-me") ?: "")
        savedVoice = prefs.getString("voice", "") ?: ""
        sbRate.progress = (prefs.getInt("rate", 0) + 10).coerceIn(0, 20)
        sbVolume.progress = (prefs.getInt("volume", 100)).coerceIn(0, 100)
        spShell.setSelection((prefs.getInt("shell", 0)).coerceIn(0, 1))
    }

    /** 打开远程桌面（端口 8766，地址沿用当前服务器设置）。 */
    private fun openRemoteDesktop() {
        val address = etAddress.text?.toString().orEmpty().trim()
        if (address.isEmpty()) {
            log("请先填写服务器地址")
            return
        }
        saveSettings()
        val intent = android.content.Intent(this, RemoteActivity::class.java)
        intent.putExtra("address", address)
        intent.putExtra("token", token())
        startActivity(intent)
    }

    /** 返回候选服务器地址列表（当前仅主地址）。 */
    private fun bases(): List<String> {
        val primary = TtsApi.normalizeBase(etAddress.text?.toString().orEmpty())
        return if (primary.isEmpty()) emptyList() else listOf(primary)
    }

    // ---------- 语音输入 ----------

    private fun toggleVoiceMode() {
        if (voiceMode) {
            voiceMode = false
            updateModeUI()
        } else {
            val granted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (granted) {
                voiceMode = true
                updateModeUI()
                hideKeyboard()
            } else {
                permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    private fun updateModeUI() {
        if (voiceMode) {
            btnModeSwitch.visibility = View.VISIBLE
            btnModeSwitch.text = getString(R.string.switch_to_keyboard)
            tilText.visibility = View.GONE
            btnHoldSpeak.visibility = if (hasRecognizer) View.VISIBLE else View.GONE
            btnHoldVoiceMsg.visibility = View.VISIBLE
            if (!hasRecognizer) {
                log("提示：当前设备不支持语音识别，但录音发送可用（绿色按钮）")
            }
        } else {
            btnModeSwitch.visibility = View.VISIBLE
            btnModeSwitch.text = getString(R.string.switch_to_voice)
            tilText.visibility = View.VISIBLE
            btnHoldSpeak.visibility = View.GONE
            btnHoldVoiceMsg.visibility = View.GONE
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(etText.windowToken, 0)
    }

    private fun handleHoldSpeak(event: MotionEvent): Boolean {
        return when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                startRecording()
                true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_OUTSIDE -> {
                stopRecording()
                true
            }
            else -> false
        }
    }

    private fun ensureRecognizer() {
        if (speechRecognizer != null) return
        if (!hasRecognizer) return
        try {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
            speechRecognizer?.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    main.post {
                        btnHoldSpeak.text = getString(R.string.release_to_send)
                    }
                }

                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}

                override fun onError(error: Int) {
                    main.post {
                        isRecording = false
                        btnHoldSpeak.text = getString(R.string.hold_to_speak)
                        when (error) {
                            SpeechRecognizer.ERROR_NO_MATCH -> {
                                log("未识别到语音内容")
                            }
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                                log("录音超时，请再试一次")
                            }
                            SpeechRecognizer.ERROR_NETWORK,
                            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> {
                                log("语音识别需要网络连接")
                            }
                            SpeechRecognizer.ERROR_AUDIO -> {
                                log("录音出错")
                            }
                            else -> {
                                log("语音识别错误 $error")
                            }
                        }
                    }
                }

                override fun onResults(results: Bundle?) {
                    main.post {
                        isRecording = false
                        btnHoldSpeak.text = getString(R.string.hold_to_speak)
                        finalText = ""
                        partialText = ""
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        if (!matches.isNullOrEmpty()) {
                            finalText = matches[0]
                            if (finalText.isNotEmpty()) {
                                val existing = etText.text?.toString().orEmpty()
                                val combined = if (existing.isEmpty()) finalText else "$existing$finalText"
                                etText.setText(combined)
                                log("识别：$finalText")
                            }
                        }
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    main.post {
                        val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        if (!matches.isNullOrEmpty()) {
                            val newPartial = matches[0]
                            if (newPartial != partialText) {
                                // 更新显示中的临时文字（不最终提交到输入框，等 onResults）
                                partialText = newPartial
                            }
                        }
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            recognitionIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.CHINESE.toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
        } catch (e: Exception) {
            log("初始化语音识别失败：${e.message}")
        }
    }

    private fun startRecording() {
        if (isRecording) return
        ensureRecognizer()
        val sr = speechRecognizer
        val intent = recognitionIntent
        if (sr == null || intent == null) {
            log(getString(R.string.no_voice_recognizer))
            return
        }
        isRecording = true
        partialText = ""
        finalText = ""
        btnHoldSpeak.text = getString(R.string.release_to_send)
        try {
            sr.startListening(intent)
        } catch (e: Exception) {
            isRecording = false
            btnHoldSpeak.text = getString(R.string.hold_to_speak)
            log("启动录音失败：${e.message}")
        }
    }

    private fun stopRecording() {
        if (!isRecording) {
            btnHoldSpeak.text = getString(R.string.hold_to_speak)
            return
        }
        isRecording = false
        btnHoldSpeak.text = getString(R.string.hold_to_speak)
        try {
            speechRecognizer?.stopListening()
        } catch (_: Exception) {}
    }

    // ---------- 发送语音（录音上传） ----------

    private fun handleHoldVoiceMsg(event: MotionEvent): Boolean {
        return when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                startVoiceMsgRecording()
                true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_OUTSIDE -> {
                stopVoiceMsgRecording()
                true
            }
            else -> false
        }
    }

    /** 16bit 单声道 WAV 头（服务端只用系统解码器，必须发 wav）。 */
    private fun wavHeader(dataLength: Int): ByteArray {
        val channels = 1
        val bitsPerSample = 16
        val byteRate = VOICE_SAMPLE_RATE * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val header = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray())
        header.putInt(36 + dataLength)
        header.put("WAVE".toByteArray())
        header.put("fmt ".toByteArray())
        header.putInt(16)
        header.putShort(1)
        header.putShort(channels.toShort())
        header.putInt(VOICE_SAMPLE_RATE)
        header.putInt(byteRate)
        header.putShort(blockAlign.toShort())
        header.putShort(bitsPerSample.toShort())
        header.put("data".toByteArray())
        header.putInt(dataLength)
        return header.array()
    }

    private fun startVoiceMsgRecording() {
        if (isRecordingVoiceMsg) return
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        tempAudioFile.delete()
        val minBuffer = AudioRecord.getMinBufferSize(
            VOICE_SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) {
            log("启动录音失败：设备不支持当前采样参数")
            return
        }
        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                VOICE_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer * 2, 8192)
            )
        } catch (e: Exception) {
            log("启动录音失败：${e.message}")
            return
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            log("启动录音失败：麦克风不可用")
            return
        }
        audioRecord = recorder
        isRecordingVoiceMsg = true
        btnHoldVoiceMsg.text = getString(R.string.release_to_send_voice)
        log("开始录音…")

        val file = tempAudioFile
        recorder.startRecording()
        recordThread = Thread {
            val buffer = ByteArray(4096)
            var total = 0
            try {
                file.outputStream().use { out ->
                    // 先写占位头，录完回填真实长度
                    out.write(wavHeader(0))
                    while (isRecordingVoiceMsg) {
                        val read = recorder.read(buffer, 0, buffer.size)
                        if (read > 0) {
                            out.write(buffer, 0, read)
                            total += read
                        }
                    }
                    out.flush()
                }
                RandomAccessFile(file, "rw").use { raf ->
                    raf.seek(0)
                    raf.write(wavHeader(total))
                }
            } catch (e: Exception) {
                main.post { if (!destroyed) log("录音失败：${e.message}") }
            }
        }.apply { start() }
    }

    private fun stopVoiceMsgRecording() {
        if (!isRecordingVoiceMsg) {
            btnHoldVoiceMsg.text = getString(R.string.hold_to_record)
            return
        }
        isRecordingVoiceMsg = false
        btnHoldVoiceMsg.text = getString(R.string.hold_to_record)

        val recorder = audioRecord
        audioRecord = null
        try {
            recorder?.stop()
        } catch (_: Exception) {}
        try {
            recorder?.release()
        } catch (_: Exception) {}
        recordThread?.join(1500)
        recordThread = null

        if (!tempAudioFile.exists() || tempAudioFile.length() < 1024) {
            log("录音太短，已取消")
            tempAudioFile.delete()
            return
        }

        log("录音完成，正在发送…")
        io.execute {
            var error = ""
            var queued = 0
            try {
                val audioBytes = tempAudioFile.readBytes()
                if (audioBytes.size > 5 * 1024 * 1024) {
                    error = "录音文件超过 5MB，请缩短"
                } else {
                    val b64 = Base64.getEncoder().encodeToString(audioBytes)
                    val body = JSONObject().apply {
                        put("audio", b64)
                        put("format", "wav")
                    }.toString()

                    var ok = false
                    for (b in bases()) {
                        try {
                            val response = TtsApi.request(b, "/speak-audio", token(), body)
                            val json = runCatching { response.json() }.getOrNull()
                            if (response.ok && json != null && json.optBoolean("ok", false)) {
                                ok = true
                                queued = json.optInt("queued", 0)
                                break
                            } else {
                                val detail = json?.optString("error").orEmpty()
                                error = "发送失败：" + detail.ifEmpty { "HTTP ${response.code}" }
                            }
                        } catch (e: Exception) {
                            error = "发送失败：${e.message ?: e.javaClass.simpleName}"
                        }
                    }
                    if (ok) {
                        main.post {
                            if (destroyed) return@post
                            log("语音已发送，队列 $queued 条（%.1f KB）".format(audioBytes.size / 1024.0))
                            connected = true
                            schedulePoll(1500)
                        }
                    }
                }
            } catch (e: Exception) {
                error = "发送失败：${e.message ?: e.javaClass.simpleName}"
            } finally {
                tempAudioFile.delete()
            }
            if (error.isNotEmpty()) {
                main.post { if (!destroyed) log(error) }
            }
        }
    }
}
