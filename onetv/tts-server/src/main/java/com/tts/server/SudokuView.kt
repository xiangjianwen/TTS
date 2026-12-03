package com.tts.server

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View

/** 电视端数独棋盘：自绘格子，支持遥控方向键选中与触摸点击。 */
class SudokuView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var game: SudokuGame? = null
    var onSelectionChanged: (() -> Unit)? = null
    var onConfirm: (() -> Unit)? = null
    var onExitRight: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.DEFAULT_BOLD
    }
    private val notePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        setBackgroundColor(Color.TRANSPARENT)
    }

    fun bind(newGame: SudokuGame) {
        game = newGame
        if (newGame.selected == null) {
            val index = newGame.grid.indexOfFirst { it == 0 }
            if (index >= 0) newGame.selectIndex(index)
        }
        invalidate()
    }

    fun refresh() = invalidate()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val sudoku = game ?: return
        val size = sudoku.size
        val cell = minOf(width, height).toFloat() / size
        val board = cell * size
        val left = (width - board) / 2f
        val top = (height - board) / 2f

        fillPaint.color = Color.parseColor("#111c2e")
        canvas.drawRoundRect(RectF(left, top, left + board, top + board), 12f * density, 12f * density, fillPaint)

        val selected = sudoku.selected
        val selectedValue = if (selected != null) sudoku.grid[selected] else 0
        val peers = if (selected != null) sudoku.peers(selected) else emptySet()
        val conflicts = sudoku.conflictCells()

        for (index in 0 until size * size) {
            val row = index / size
            val col = index % size
            val x = left + col * cell
            val y = top + row * cell
            var color = 0
            if (index in conflicts) color = Color.parseColor("#7f1d1d")
            else if (index == selected) color = Color.parseColor("#1e3a8a")
            else if (selectedValue != 0 && sudoku.grid[index] == selectedValue) color = Color.parseColor("#164e63")
            else if (index in peers) color = Color.parseColor("#16233a")
            if (color != 0) {
                fillPaint.color = color
                canvas.drawRect(x, y, x + cell, y + cell, fillPaint)
            }
            val value = sudoku.grid[index]
            if (value != 0) {
                textPaint.color = when {
                    index in conflicts -> Color.parseColor("#f87171")
                    index in sudoku.hinted -> Color.parseColor("#34d399")
                    sudoku.givens[index] -> Color.parseColor("#e2e8f0")
                    else -> Color.parseColor("#38bdf8")
                }
                textPaint.textSize = cell * 0.48f
                val baseline = y + cell / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
                canvas.drawText(value.toString(), x + cell / 2f, baseline, textPaint)
            } else if (sudoku.notes[index].any { it }) {
                notePaint.color = Color.parseColor("#94a3b8")
                notePaint.textSize = if (size <= 6) cell * 0.18f else cell * 0.2f
                val cols = if (size == 4) 2 else 3
                for (note in 1..size) {
                    if (!sudoku.notes[index][note]) continue
                    val slot = note - 1
                    val nx = x + cell * ((slot % cols) + 0.5f) / cols
                    val ny = y + cell * ((slot / cols) + 0.5f) / cols -
                        (notePaint.descent() + notePaint.ascent()) / 2f
                    canvas.drawText(note.toString(), nx, ny, notePaint)
                }
            }
        }

        for (i in 0..size) {
            val edge = i == 0 || i == size
            val vThick = edge || i % sudoku.boxW == 0
            val hThick = edge || i % sudoku.boxH == 0
            val x = left + i * cell
            linePaint.strokeWidth = (if (vThick) 2.4f else 0.8f) * density
            linePaint.color = Color.parseColor(if (vThick) "#64748b" else "#334155")
            canvas.drawLine(x, top, x, top + board, linePaint)
            val y = top + i * cell
            linePaint.strokeWidth = (if (hThick) 2.4f else 0.8f) * density
            linePaint.color = Color.parseColor(if (hThick) "#64748b" else "#334155")
            canvas.drawLine(left, y, left + board, y, linePaint)
        }
        if (isFocused) {
            linePaint.strokeWidth = 3f * density
            linePaint.color = Color.parseColor("#38bdf8")
            canvas.drawRoundRect(
                RectF(left, top, left + board, top + board),
                12f * density, 12f * density, linePaint
            )
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val sudoku = game ?: return super.onKeyDown(keyCode, event)
        val size = sudoku.size
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                var index = sudoku.selected ?: 0
                var row = index / size
                var col = index % size
                if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && col == size - 1) {
                    // 右侧边缘再按右键，进入右侧操作按钮
                    onExitRight?.invoke()
                    return true
                }
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> row = (row - 1 + size) % size
                    KeyEvent.KEYCODE_DPAD_DOWN -> row = (row + 1) % size
                    KeyEvent.KEYCODE_DPAD_LEFT -> col = (col - 1 + size) % size
                    KeyEvent.KEYCODE_DPAD_RIGHT -> col = (col + 1) % size
                }
                sudoku.select(row, col)
                invalidate()
                onSelectionChanged?.invoke()
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                onConfirm?.invoke()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val sudoku = game ?: return super.onTouchEvent(event)
        if (event.action == MotionEvent.ACTION_DOWN) {
            val size = sudoku.size
            val cell = minOf(width, height).toFloat() / size
            val board = cell * size
            val left = (width - board) / 2f
            val top = (height - board) / 2f
            val col = ((event.x - left) / cell).toInt()
            val row = ((event.y - top) / cell).toInt()
            if (col in 0 until size && row in 0 until size) {
                sudoku.select(row, col)
                invalidate()
                onSelectionChanged?.invoke()
                performClick()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
