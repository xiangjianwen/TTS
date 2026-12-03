package com.tts.client

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import java.util.concurrent.Executors

/**
 * 在线题库编辑器，直连坚果云 WebDAV，不依赖电脑端服务端。
 *
 * 两种模式：
 *  - append：批量添加，粘贴多行题目，保存时追加到文件末尾；
 *  - edit：直接编辑整份 txt，保存时覆盖云端文件。
 *
 * 保存前逐行校验格式，有错误时定位到具体行并且不会写入云端。
 */
class OnlineBankEditorActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_MODE = "mode"
        const val MODE_APPEND = "append"
        const val MODE_EDIT = "edit"
    }

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()

    private var append = false

    private lateinit var tvTitle: TextView
    private lateinit var tvHint: TextView
    private lateinit var tvError: TextView
    private lateinit var etText: EditText
    private lateinit var btnSave: MaterialButton

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_online_editor)

        append = intent.getStringExtra(EXTRA_MODE) == MODE_APPEND

        tvTitle = findViewById(R.id.tvEditorTitle)
        tvHint = findViewById(R.id.tvEditorHint)
        tvError = findViewById(R.id.tvEditorError)
        etText = findViewById(R.id.etBankText)
        btnSave = findViewById(R.id.btnEditorSave)

        tvTitle.setText(
            if (append) R.string.quiz_bank_editor_title_append
            else R.string.quiz_bank_editor_title_edit
        )
        tvHint.setText(
            if (append) R.string.quiz_bank_batch_hint
            else R.string.quiz_bank_edit_hint
        )

        findViewById<View>(R.id.btnEditorCancel).setOnClickListener { finish() }
        btnSave.setOnClickListener { save() }

        if (!append) loadBankText()
    }

    override fun onDestroy() {
        io.shutdown()
        super.onDestroy()
    }

    private fun loadBankText() {
        btnSave.isEnabled = false
        io.execute {
            val result = runCatching { OnlineBankStore.fetchText() }
            main.post {
                btnSave.isEnabled = true
                result.onSuccess { etText.setText(it) }
                    .onFailure { showError(failureText(it)) }
            }
        }
    }

    private fun save() {
        val text = etText.text?.toString().orEmpty()
        val parsed = OnlineBankStore.parse(text)
        if (parsed.errors.isNotEmpty()) {
            showError(formatErrors(parsed.errors))
            Toast.makeText(this, R.string.quiz_bank_format_error, Toast.LENGTH_SHORT).show()
            return
        }
        if (parsed.questions.isEmpty()) {
            showError(getString(R.string.quiz_bank_empty_questions))
            return
        }
        tvError.visibility = View.GONE
        btnSave.isEnabled = false
        io.execute {
            val result = runCatching {
                if (append) {
                    val existing = OnlineBankStore.fetchText()
                    val merged = OnlineBankStore.appendText(existing, text)
                    OnlineBankStore.pushText(merged)
                    OnlineBankStore.parse(merged).questions.size
                } else {
                    OnlineBankStore.pushText(text)
                    parsed.questions.size
                }
            }
            main.post {
                btnSave.isEnabled = true
                result.onSuccess { total ->
                    Toast.makeText(
                        this,
                        getString(R.string.quiz_bank_saved_total, total),
                        Toast.LENGTH_SHORT
                    ).show()
                    setResult(RESULT_OK)
                    finish()
                }.onFailure { showError(failureText(it)) }
            }
        }
    }

    private fun formatErrors(errors: List<OnlineBankStore.LineError>): String {
        val lines = errors.take(5).map {
            getString(R.string.quiz_bank_line_error, it.line, it.message)
        }.toMutableList()
        if (errors.size > 5) {
            lines.add(getString(R.string.quiz_bank_more_errors, errors.size))
        }
        return lines.joinToString("\n")
    }

    private fun failureText(error: Throwable): String =
        getString(R.string.quiz_bank_webdav_failed, error.message ?: error.javaClass.simpleName)

    private fun showError(message: String) {
        tvError.text = message
        tvError.visibility = View.VISIBLE
    }
}
