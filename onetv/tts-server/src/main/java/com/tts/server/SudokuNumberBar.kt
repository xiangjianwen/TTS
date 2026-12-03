package com.tts.server

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/**
 * 遥控器数字选择浮条：棋盘保持焦点，左右键选择，OK 填入。
 * 不参与焦点系统，避免电视盒子方向键焦点乱跳。
 */
class SudokuNumberBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    data class Item(val kind: Int, val value: Int, val label: String)

    var onPick: ((Item) -> Unit)? = null

    private var items: List<Item> = emptyList()
    private var selectedIndex = 0

    private val density = resources.displayMetrics.density
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val itemPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }

    init {
        isFocusable = false
        isFocusableInTouchMode = false
        visibility = GONE
    }

    val isOpen: Boolean get() = visibility == VISIBLE

    fun show(size: Int, notesMode: Boolean, currentValue: Int) {
        val list = mutableListOf<Item>()
        for (value in 1..size) list.add(Item(KIND_NUMBER, value, value.toString()))
        list.add(Item(KIND_ERASE, 0, "擦除"))
        list.add(Item(KIND_NOTES, 0, if (notesMode) "笔记开" else "笔记"))
        items = list
        selectedIndex = if (currentValue in 1..size) currentValue - 1 else 0
        visibility = VISIBLE
        invalidate()
    }

    /** 笔记开关变化后刷新文案，不关闭浮条。 */
    fun updateNotes(notesMode: Boolean) {
        if (!isOpen) return
        items = items.map {
            if (it.kind == KIND_NOTES) it.copy(label = if (notesMode) "笔记开" else "笔记") else it
        }
        invalidate()
    }

    fun hide() {
        visibility = GONE
    }

    fun move(delta: Int): Boolean {
        if (items.isEmpty()) return false
        val next = (selectedIndex + delta).coerceIn(0, items.lastIndex)
        if (next == selectedIndex) return false
        selectedIndex = next
        invalidate()
        return true
    }

    fun current(): Item? = items.getOrNull(selectedIndex)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (items.isEmpty()) return
        val pad = 6f * density
        val rect = RectF(pad, pad, width - pad, height - pad)
        val radius = 14f * density
        bgPaint.color = Color.parseColor("#E60F172A")
        canvas.drawRoundRect(rect, radius, radius, bgPaint)
        borderPaint.strokeWidth = 2f * density
        borderPaint.color = Color.parseColor("#38BDF8")
        canvas.drawRoundRect(rect, radius, radius, borderPaint)

        val slot = (width - 2 * pad) / items.size
        val gap = 4f * density
        textPaint.textSize = minOf(height * 0.4f, slot * 0.42f)
        for ((index, item) in items.withIndex()) {
            val left = pad + index * slot + gap
            val right = pad + (index + 1) * slot - gap
            val itemRect = RectF(left, pad + 8f * density, right, height - pad - 8f * density)
            val selected = index == selectedIndex
            itemPaint.color = when {
                selected -> Color.parseColor("#38BDF8")
                item.kind == KIND_ERASE -> Color.parseColor("#7F1D1D")
                item.kind == KIND_NOTES -> Color.parseColor("#78350F")
                else -> Color.parseColor("#1E293B")
            }
            canvas.drawRoundRect(itemRect, 10f * density, 10f * density, itemPaint)
            textPaint.color = if (selected) Color.parseColor("#0B1220") else Color.parseColor("#F8FAFC")
            val size = if (item.label.length > 1) textPaint.textSize * 0.62f else textPaint.textSize
            textPaint.textSize = size
            val baseline = itemRect.centerY() - (textPaint.descent() + textPaint.ascent()) / 2f
            canvas.drawText(item.label, itemRect.centerX(), baseline, textPaint)
            textPaint.textSize = minOf(height * 0.4f, slot * 0.42f)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_DOWN && items.isNotEmpty()) {
            val pad = 6f * density
            val slot = (width - 2 * pad) / items.size
            val index = ((event.x - pad) / slot).toInt().coerceIn(0, items.lastIndex)
            selectedIndex = index
            invalidate()
            onPick?.invoke(items[index])
            performClick()
            return true
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    companion object {
        const val KIND_NUMBER = 0
        const val KIND_ERASE = 1
        const val KIND_NOTES = 2
    }
}
