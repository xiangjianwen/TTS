package com.tts.client

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ListView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.Executors

/**
 * 题库管理：按年级/学期/学科/单元筛选，支持手机端新增与删除题目。
 * 在线题目直连坚果云 WebDAV 编辑，不依赖服务端在线；
 * 自定义题目写入服务端 quiz_user.db，删除内置题只在服务端做标记。
 */
class QuestionBankActivity : AppCompatActivity() {

    private lateinit var spGrade: Spinner
    private lateinit var spTerm: Spinner
    private lateinit var spSubject: Spinner
    private lateinit var spChapter: Spinner
    private lateinit var etSearch: EditText
    private lateinit var tvTotal: TextView
    private lateinit var lvQuestions: ListView

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()

    private val grades = arrayOf(0, 1, 2, 3, 4, 5, 6)
    private val terms = arrayOf("", "上", "下")
    private val subjects = arrayOf("", "数学", "语文", "英语")
    private val chapters = mutableListOf("")
    private val items = mutableListOf<QuestionItem>()

    private var base = ""
    private var token = ""
    private var initializing = true
    private lateinit var adapter: QuestionAdapter

    private val editorLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            // 题目已直传坚果云，服务端能连上时顺带同步一下本地缓存
            syncQuietly()
        }
    }

    private data class QuestionItem(
        val id: String,
        val index: Int,
        val source: String,
        val text: String,
        val meta: String,
        val answer: String,
        val options: List<String>,
        val grade: Int,
        val term: String,
        val subject: String,
        val chapter: String,
        val topic: String,
        val explain: String,
        val answerIndex: Int
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_question_bank)
        supportActionBar?.title = getString(R.string.quiz_bank_title)

        base = intent.getStringExtra("address").orEmpty()
        token = intent.getStringExtra("token").orEmpty()

        spGrade = findViewById(R.id.spBankGrade)
        spTerm = findViewById(R.id.spBankTerm)
        spSubject = findViewById(R.id.spBankSubject)
        spChapter = findViewById(R.id.spBankChapter)
        etSearch = findViewById(R.id.etBankSearch)
        tvTotal = findViewById(R.id.tvBankTotal)
        lvQuestions = findViewById(R.id.lvQuestions)

        spGrade.adapter = spinnerAdapter(
            grades.map { if (it == 0) getString(R.string.quiz_bank_filter_all_grade) else "$it 年级" })
        spTerm.adapter = spinnerAdapter(listOf(
            getString(R.string.quiz_bank_filter_all_term), "上学期", "下学期"))
        spSubject.adapter = spinnerAdapter(listOf(
            getString(R.string.quiz_bank_filter_all_subject), "数学", "语文", "英语"))
        spGrade.setSelection(3)
        spTerm.setSelection(1)
        spSubject.setSelection(0)
        rebuildChapterAdapter()

        adapter = QuestionAdapter()
        lvQuestions.adapter = adapter

        val reloader = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (initializing) return
                loadUnits()
                refresh()
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
        spGrade.onItemSelectedListener = reloader
        spTerm.onItemSelectedListener = reloader
        spSubject.onItemSelectedListener = reloader
        spChapter.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!initializing) refresh()
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        findViewById<View>(R.id.btnBankQuery).setOnClickListener { refresh() }
        findViewById<View>(R.id.btnBankReload).setOnClickListener { refreshOnline() }
        findViewById<View>(R.id.btnBankBatchAdd).setOnClickListener { openEditor(true) }
        findViewById<View>(R.id.btnBankEditText).setOnClickListener { openEditor(false) }
        etSearch.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER)
            ) {
                refresh()
                true
            } else {
                false
            }
        }

        initializing = false
        loadUnits()
        refresh()
    }

    override fun onDestroy() {
        io.shutdownNow()
        super.onDestroy()
    }

    private fun spinnerAdapter(values: List<String>): ArrayAdapter<String> =
        ArrayAdapter(this, android.R.layout.simple_spinner_item, values)
            .apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }

    private fun rebuildChapterAdapter() {
        val display = chapters.map {
            if (it.isEmpty()) getString(R.string.quiz_chapter_all) else it
        }
        val current = chapters.getOrElse(spChapter.selectedItemPosition) { "" }
        spChapter.adapter = spinnerAdapter(display)
        val index = chapters.indexOf(current)
        spChapter.setSelection(if (index >= 0) index else 0)
    }

    private fun query(path: String): String {
        val grade = grades[spGrade.selectedItemPosition]
        val term = terms[spTerm.selectedItemPosition]
        val subject = subjects[spSubject.selectedItemPosition]
        val chapter = chapters.getOrElse(spChapter.selectedItemPosition) { "" }
        val keyword = etSearch.text?.toString()?.trim().orEmpty()
        val sb = StringBuilder(path).append("?grade=").append(grade)
        sb.append("&term=").append(URLEncoder.encode(term, "UTF-8"))
        sb.append("&subject=").append(URLEncoder.encode(subject, "UTF-8"))
        if (chapter.isNotEmpty()) {
            sb.append("&chapter=").append(URLEncoder.encode(chapter, "UTF-8"))
        }
        if (keyword.isNotEmpty()) {
            sb.append("&q=").append(URLEncoder.encode(keyword, "UTF-8"))
        }
        return sb.toString()
    }

    private fun loadUnits() {
        val grade = grades[spGrade.selectedItemPosition]
        val term = terms[spTerm.selectedItemPosition]
        val subject = subjects[spSubject.selectedItemPosition]
        val path = "/quiz/units?grade=$grade&term=" + URLEncoder.encode(term, "UTF-8") +
            "&subject=" + URLEncoder.encode(subject, "UTF-8")
        io.execute {
            val result = runCatching { TtsApi.request(base, path, token, null, 8000) }.getOrNull()
            val body = result?.let { runCatching { it.json() }.getOrNull() }
            val array = body?.optJSONArray("items")
            if (result?.ok == true && body?.optBoolean("ok") == true && array != null) {
                val list = mutableListOf<String>()
                for (i in 0 until array.length()) {
                    val chapter = array.optJSONObject(i)?.optString("chapter").orEmpty()
                    if (chapter.isNotEmpty() && !list.contains(chapter)) list.add(chapter)
                }
                main.post {
                    val current = chapters.getOrElse(spChapter.selectedItemPosition) { "" }
                    chapters.clear()
                    chapters.add("")
                    chapters.addAll(list)
                    rebuildChapterAdapter()
                    val index = chapters.indexOf(current)
                    spChapter.setSelection(if (index >= 0) index else 0)
                }
            }
        }
    }

    private fun refresh() {
        if (base.isEmpty()) {
            Toast.makeText(this, R.string.quiz_bank_need_connection, Toast.LENGTH_SHORT).show()
            return
        }
        val path = query("/quiz/questions") + "&limit=150&offset=0"
        io.execute {
            val result = runCatching { TtsApi.request(base, path, token, null, 10000) }.getOrNull()
            val body = result?.let { runCatching { it.json() }.getOrNull() }
            val array = body?.optJSONArray("items")
            main.post {
                if (result?.ok == true && body?.optBoolean("ok") == true && array != null) {
                    items.clear()
                    for (i in 0 until array.length()) {
                        val obj = array.optJSONObject(i) ?: continue
                        items.add(toItem(obj))
                    }
                    adapter.notifyDataSetChanged()
                    tvTotal.text = getString(R.string.quiz_bank_total, body.optInt("total"))
                    if (items.isEmpty()) {
                        tvTotal.text = getString(R.string.quiz_bank_empty)
                    }
                } else {
                    val error = body?.optString("error").orEmpty().ifEmpty {
                        "HTTP ${result?.code ?: 0}"
                    }
                    Toast.makeText(this, error, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun toItem(obj: JSONObject): QuestionItem {
        val options = obj.optJSONArray("options")
        val list = mutableListOf<String>()
        if (options != null) {
            for (i in 0 until options.length()) list.add(options.optString(i))
        }
        val answerIndex = obj.optInt("answer_index", 0).coerceIn(0, 3)
        val letter = listOf("A", "B", "C", "D")[answerIndex]
        val answer = getString(
            R.string.quiz_bank_answer,
            "$letter. " + (list.getOrElse(answerIndex) { "" })
        )
        val source = obj.optString("source")
        val sourceLabel = when (source) {
            "online" -> getString(R.string.quiz_bank_online)
            "custom" -> getString(R.string.quiz_bank_custom)
            else -> getString(R.string.quiz_bank_builtin)
        }
        val gradeLabel = obj.optString("grade_label").ifBlank { obj.optString("grade_name") }
        val meta = listOf(
            gradeLabel,
            obj.optString("term") + "学期",
            obj.optString("subject"),
            obj.optString("chapter"),
            sourceLabel
        ).filter { it.isNotBlank() }.joinToString(" · ")
        val id = obj.optString("id")
        val index = if (source == "online" && id.startsWith("online:")) {
            id.removePrefix("online:").toIntOrNull() ?: -1
        } else {
            -1
        }
        return QuestionItem(
            id = id,
            index = index,
            source = source,
            text = obj.optString("text"),
            meta = meta,
            answer = answer,
            options = list,
            grade = obj.optInt("grade", 3),
            term = obj.optString("term", "上"),
            subject = obj.optString("subject", "数学"),
            chapter = obj.optString("chapter"),
            topic = obj.optString("topic"),
            explain = obj.optString("explain"),
            answerIndex = answerIndex
        )
    }

    private inner class QuestionAdapter : BaseAdapter() {
        private val inflater = LayoutInflater.from(this@QuestionBankActivity)

        override fun getCount(): Int = items.size

        override fun getItem(position: Int): QuestionItem = items[position]

        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val view = convertView ?: inflater.inflate(R.layout.item_question, parent, false)
            val item = items[position]
            view.findViewById<TextView>(R.id.tvQuestionText).text = item.text
            view.findViewById<TextView>(R.id.tvQuestionMeta).text = item.meta
            view.findViewById<TextView>(R.id.tvQuestionAnswer).text = item.answer
            val editBtn = view.findViewById<View>(R.id.btnQuestionEdit)
            editBtn.visibility = if (item.source == "online") View.VISIBLE else View.GONE
            editBtn.setOnClickListener { showOnlineEditor(item) }
            view.findViewById<View>(R.id.btnQuestionDelete).setOnClickListener {
                confirmDelete(item)
            }
            return view
        }
    }

    private fun confirmDelete(item: QuestionItem) {
        val message = when (item.source) {
            "online" -> getString(R.string.quiz_bank_delete_online)
            "custom" -> getString(R.string.quiz_bank_delete_confirm)
            else -> getString(R.string.quiz_bank_delete_builtin)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.quiz_bank_delete)
            .setMessage(message)
            .setNegativeButton(R.string.quiz_bank_cancel, null)
            .setPositiveButton(R.string.quiz_bank_delete) { _, _ -> deleteQuestion(item) }
            .show()
    }

    private fun deleteQuestion(item: QuestionItem) {
        val online = item.source == "online"
        if (online) {
            deleteOnlineQuestion(item)
            return
        }
        val path = "/quiz/custom/delete"
        val payload = JSONObject().put("id", item.id).put("source", item.source)
        io.execute {
            val result = runCatching {
                TtsApi.request(base, path, token, payload.toString(), 30000)
            }.getOrNull()
            val body = result?.let { runCatching { it.json() }.getOrNull() }
            main.post {
                if (result?.ok == true && body?.optBoolean("ok") == true) {
                    Toast.makeText(this, R.string.quiz_bank_deleted, Toast.LENGTH_SHORT).show()
                    loadUnits()
                    refresh()
                } else {
                    val error = body?.optString("error").orEmpty().ifEmpty {
                        "HTTP ${result?.code ?: 0}"
                    }
                    Toast.makeText(this, error, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /** 打开在线题库编辑器：append=true 批量追加，false 直接改整份 txt。 */
    private fun openEditor(append: Boolean) {
        val intent = Intent(this, OnlineBankEditorActivity::class.java)
            .putExtra(
                OnlineBankEditorActivity.EXTRA_MODE,
                if (append) OnlineBankEditorActivity.MODE_APPEND
                else OnlineBankEditorActivity.MODE_EDIT
            )
        editorLauncher.launch(intent)
    }

    /** 服务端在线时把坚果云最新题库同步到它的本地缓存，失败则忽略。 */
    private fun syncQuietly() {
        if (base.isEmpty()) return
        io.execute {
            runCatching { TtsApi.request(base, "/bank/online?refresh=1", token, null, 20000) }
            main.post {
                loadUnits()
                refresh()
            }
        }
    }

    /** 在线题直接改坚果云文件：整份取出、改一行、再传回去。 */
    private fun deleteOnlineQuestion(item: QuestionItem) {
        if (item.index < 0) {
            Toast.makeText(this, R.string.quiz_bank_stale, Toast.LENGTH_SHORT).show()
            return
        }
        io.execute {
            try {
                val text = OnlineBankStore.fetchText()
                val parsed = OnlineBankStore.parse(text)
                val question = parsed.questions.getOrNull(item.index)
                if (question == null || question.text != item.text) {
                    main.post {
                        Toast.makeText(this, R.string.quiz_bank_stale, Toast.LENGTH_SHORT).show()
                    }
                    return@execute
                }
                OnlineBankStore.pushText(OnlineBankStore.removeLine(text, question.line))
                main.post {
                    Toast.makeText(this, R.string.quiz_bank_deleted, Toast.LENGTH_SHORT).show()
                    items.remove(item)
                    adapter.notifyDataSetChanged()
                    syncQuietly()
                }
            } catch (e: Exception) {
                main.post {
                    Toast.makeText(
                        this,
                        getString(R.string.quiz_bank_webdav_failed, e.message ?: ""),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    /** 从坚果云重新拉取在线题库（断网时保留本地缓存）。 */
    private fun refreshOnline() {
        if (base.isEmpty()) {
            Toast.makeText(this, R.string.quiz_bank_need_connection, Toast.LENGTH_SHORT).show()
            return
        }
        io.execute {
            val result = runCatching {
                TtsApi.request(base, "/bank/online?refresh=1", token, null, 40000)
            }.getOrNull()
            val body = result?.let { runCatching { it.json() }.getOrNull() }
            main.post {
                if (result?.ok == true && body?.optBoolean("ok") == true) {
                    Toast.makeText(
                        this,
                        getString(R.string.quiz_bank_online_synced, body.optInt("total")),
                        Toast.LENGTH_SHORT
                    ).show()
                    loadUnits()
                    refresh()
                } else {
                    val error = body?.optString("error").orEmpty().ifEmpty {
                        "HTTP ${result?.code ?: 0}"
                    }
                    Toast.makeText(this, error, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /**
     * 在线题库编辑器：新增（item 为 null）或修改一道题，
     * 保存后由服务端把整份 txt 覆盖回坚果云。
     */
    private fun showOnlineEditor(item: QuestionItem?) {
        if (base.isEmpty()) {
            Toast.makeText(this, R.string.quiz_bank_need_connection, Toast.LENGTH_SHORT).show()
            return
        }
        val view = layoutInflater.inflate(R.layout.dialog_add_question, null)
        val spAddGrade = view.findViewById<Spinner>(R.id.spAddGrade)
        val spAddTerm = view.findViewById<Spinner>(R.id.spAddTerm)
        val spAddSubject = view.findViewById<Spinner>(R.id.spAddSubject)
        val spAddAnswer = view.findViewById<Spinner>(R.id.spAddAnswer)
        val etChapter = view.findViewById<EditText>(R.id.etAddChapter)
        val etTopic = view.findViewById<EditText>(R.id.etAddTopic)
        val etText = view.findViewById<EditText>(R.id.etAddText)
        val etA = view.findViewById<EditText>(R.id.etAddA)
        val etB = view.findViewById<EditText>(R.id.etAddB)
        val etC = view.findViewById<EditText>(R.id.etAddC)
        val etD = view.findViewById<EditText>(R.id.etAddD)
        val etExplain = view.findViewById<EditText>(R.id.etAddExplain)

        spAddGrade.adapter = spinnerAdapter((1..6).map { "$it 年级" })
        spAddTerm.adapter = spinnerAdapter(listOf("上学期", "下学期"))
        spAddSubject.adapter = spinnerAdapter(listOf("数学", "语文", "英语"))
        spAddAnswer.adapter = spinnerAdapter(listOf("A", "B", "C", "D"))

        if (item != null) {
            spAddGrade.setSelection((item.grade - 1).coerceIn(0, 5))
            spAddTerm.setSelection(if (item.term == "下") 1 else 0)
            spAddSubject.setSelection(
                subjects.indexOf(item.subject).let { if (it > 0) it - 1 else 0 }
            )
            spAddAnswer.setSelection(item.answerIndex.coerceIn(0, 3))
            etChapter.setText(item.chapter)
            etTopic.setText(item.topic)
            etText.setText(item.text)
            listOf(etA, etB, etC, etD).forEachIndexed { index, field ->
                field.setText(item.options.getOrElse(index) { "" })
            }
            etExplain.setText(item.explain)
        } else {
            val currentGrade = grades[spGrade.selectedItemPosition]
            spAddGrade.setSelection(if (currentGrade in 1..6) currentGrade - 1 else 2)
            spAddTerm.setSelection(if (terms[spTerm.selectedItemPosition] == "下") 1 else 0)
            val currentSubject = subjects[spSubject.selectedItemPosition]
            spAddSubject.setSelection(
                if (currentSubject.isNotEmpty() && currentSubject in subjects) {
                    subjects.indexOf(currentSubject) - 1
                } else {
                    0
                }
            )
            etChapter.setText(chapters.getOrElse(spChapter.selectedItemPosition) { "" })
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(
                if (item == null) R.string.quiz_bank_add_online_title
                else R.string.quiz_bank_edit_online_title
            )
            .setView(view)
            .setNegativeButton(R.string.quiz_bank_cancel, null)
            .setPositiveButton(R.string.quiz_bank_save, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val text = etText.text?.toString()?.trim().orEmpty()
                val options = listOf(etA, etB, etC, etD).map {
                    it.text?.toString()?.trim().orEmpty()
                }
                if (text.isEmpty()) {
                    etText.error = getString(R.string.quiz_bank_text)
                    return@setOnClickListener
                }
                if (options.any { it.isEmpty() }) {
                    Toast.makeText(this, R.string.quiz_bank_options_required, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val question = OnlineBankStore.Question(
                    grade = spAddGrade.selectedItemPosition + 1,
                    term = if (spAddTerm.selectedItemPosition == 1) "下" else "上",
                    subject = subjects[spAddSubject.selectedItemPosition + 1],
                    chapter = etChapter.text?.toString()?.trim().orEmpty(),
                    topic = etTopic.text?.toString()?.trim().orEmpty(),
                    text = text,
                    options = options,
                    answerIndex = spAddAnswer.selectedItemPosition,
                    explain = etExplain.text?.toString()?.trim().orEmpty()
                )
                val saveButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                saveButton.isEnabled = false
                io.execute {
                    try {
                        val current = OnlineBankStore.fetchText()
                        val newText = if (item == null) {
                            OnlineBankStore.appendText(current, OnlineBankStore.formatLine(question))
                        } else {
                            val old = OnlineBankStore.parse(current).questions.getOrNull(item.index)
                            if (old == null || old.text != item.text) {
                                main.post {
                                    saveButton.isEnabled = true
                                    Toast.makeText(this, R.string.quiz_bank_stale, Toast.LENGTH_SHORT).show()
                                }
                                return@execute
                            }
                            OnlineBankStore.replaceLine(current, old.line, question)
                        }
                        OnlineBankStore.pushText(newText)
                        main.post {
                            saveButton.isEnabled = true
                            dialog.dismiss()
                            Toast.makeText(this, R.string.quiz_bank_online_saved, Toast.LENGTH_SHORT).show()
                            syncQuietly()
                        }
                    } catch (e: Exception) {
                        main.post {
                            saveButton.isEnabled = true
                            Toast.makeText(
                                this,
                                getString(R.string.quiz_bank_webdav_failed, e.message ?: ""),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            }
        }
        dialog.show()
    }
}
