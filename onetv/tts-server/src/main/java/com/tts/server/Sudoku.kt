package com.tts.server

import java.io.Serializable
import java.util.Random

/**
 * 数独生成与游戏状态（纯逻辑，不依赖 Android）。
 * 由 server/sudoku.py 移植：4（2x2 宫）、6（2 行 x 3 列宫）、9（3x3 宫），
 * 题目保证唯一解，难度由提示数区间控制。
 */
object SudokuMeta {
    val SIZES = mapOf(4 to Pair(2, 2), 6 to Pair(2, 3), 9 to Pair(3, 3))
    val SIZE_LABELS = mapOf(4 to "四宫格", 6 to "六宫格", 9 to "九宫格")
    val LEVELS = listOf("entry", "easy", "medium", "hard")
    val LEVEL_LABELS = mapOf(
        "entry" to "入门", "easy" to "初级", "medium" to "中级", "hard" to "高级"
    )

    // 每种规格、每档难度允许的提示数区间
    val CLUES: Map<Int, Map<String, IntRange>> = mapOf(
        4 to mapOf(
            "entry" to 9..10, "easy" to 7..8, "medium" to 6..6, "hard" to 4..5
        ),
        6 to mapOf(
            "entry" to 22..24, "easy" to 18..21, "medium" to 14..17, "hard" to 10..13
        ),
        9 to mapOf(
            "entry" to 38..42, "easy" to 32..36, "medium" to 26..31, "hard" to 22..25
        )
    )
}

const val SUDOKU_MAX_HISTORY = 200

private fun boxIndex(row: Int, col: Int, size: Int, boxH: Int, boxW: Int): Int =
    (row / boxH) * (size / boxW) + col / boxW

/** 统计解的个数，最多数到 limit。 */
fun countSolutions(grid: IntArray, size: Int, limit: Int = 2): Int {
    val (boxH, boxW) = SudokuMeta.SIZES[size] ?: return 0
    val full = (1 shl size) - 1
    val rows = IntArray(size)
    val cols = IntArray(size)
    val boxes = IntArray(size)
    for (row in 0 until size) {
        for (col in 0 until size) {
            val value = grid[row * size + col]
            if (value == 0) continue
            val bit = 1 shl (value - 1)
            val box = boxIndex(row, col, size, boxH, boxW)
            if (rows[row] and bit != 0 || cols[col] and bit != 0 || boxes[box] and bit != 0) return 0
            rows[row] = rows[row] or bit
            cols[col] = cols[col] or bit
            boxes[box] = boxes[box] or bit
        }
    }

    fun search(found: Int): Int {
        var best = -1
        var bestMask = 0
        var bestCount = size + 1
        for (row in 0 until size) {
            for (col in 0 until size) {
                val index = row * size + col
                if (grid[index] != 0) continue
                val box = boxIndex(row, col, size, boxH, boxW)
                val mask = full and (rows[row] or cols[col] or boxes[box]).inv()
                val count = Integer.bitCount(mask)
                if (count == 0) return found
                if (count < bestCount) {
                    bestCount = count
                    best = index
                    bestMask = mask
                    if (count == 1) break
                }
            }
            if (bestCount == 1) break
        }
        if (best < 0) return found + 1
        val row = best / size
        val col = best % size
        val box = boxIndex(row, col, size, boxH, boxW)
        var mask = bestMask
        var total = found
        while (mask != 0) {
            val bit = mask and (-mask)
            mask -= bit
            val value = Integer.numberOfTrailingZeros(bit) + 1
            grid[best] = value
            rows[row] = rows[row] or bit
            cols[col] = cols[col] or bit
            boxes[box] = boxes[box] or bit
            total = search(total)
            rows[row] = rows[row] and bit.inv()
            cols[col] = cols[col] and bit.inv()
            boxes[box] = boxes[box] and bit.inv()
            grid[best] = 0
            if (total >= limit) return total
        }
        return total
    }

    return search(0)
}

private fun fillSolution(size: Int, boxH: Int, boxW: Int, rng: Random): IntArray {
    val full = (1 shl size) - 1
    val rows = IntArray(size)
    val cols = IntArray(size)
    val boxes = IntArray(size)
    val grid = IntArray(size * size)

    fun fill(position: Int): Boolean {
        if (position >= size * size) return true
        val row = position / size
        val col = position % size
        val box = boxIndex(row, col, size, boxH, boxW)
        val mask = full and (rows[row] or cols[col] or boxes[box]).inv()
        val candidates = (1..size).filter { mask and (1 shl (it - 1)) != 0 }.toMutableList()
        shuffle(candidates, rng)
        for (value in candidates) {
            val bit = 1 shl (value - 1)
            grid[position] = value
            rows[row] = rows[row] or bit
            cols[col] = cols[col] or bit
            boxes[box] = boxes[box] or bit
            if (fill(position + 1)) return true
            rows[row] = rows[row] and bit.inv()
            cols[col] = cols[col] and bit.inv()
            boxes[box] = boxes[box] and bit.inv()
            grid[position] = 0
        }
        return false
    }

    fill(0)
    return grid
}

private fun <T> shuffle(list: MutableList<T>, rng: Random) {
    for (i in list.size - 1 downTo 1) {
        val j = rng.nextInt(i + 1)
        val tmp = list[i]
        list[i] = list[j]
        list[j] = tmp
    }
}

/** 返回 (题面, 答案)，0 表示空格。 */
fun generateSudoku(size: Int = 9, level: String = "medium", rng: Random = Random()): Pair<IntArray, IntArray> {
    require(SudokuMeta.SIZES.containsKey(size)) { "宫格只能是 4、6、9" }
    val actualLevel = if (level in SudokuMeta.LEVELS) level else "medium"
    val range = SudokuMeta.CLUES.getValue(size).getValue(actualLevel)
    val (boxH, boxW) = SudokuMeta.SIZES.getValue(size)
    var best: Triple<Int, IntArray, IntArray>? = null

    repeat(12) {
        val solution = fillSolution(size, boxH, boxW, rng)
        val puzzle = solution.copyOf()
        var clues = size * size
        val cells = ArrayList<Int>(size * size)
        for (row in 0 until size) for (col in 0 until size) cells.add(row * size + col)
        shuffle(cells, rng)
        for (index in cells) {
            if (clues <= range.first) break
            if (puzzle[index] == 0) continue
            val row = index / size
            val col = index % size
            val mirrorRow = size - 1 - row
            val mirrorCol = size - 1 - col
            var pair = mutableListOf(index)
            val mirrorIndex = mirrorRow * size + mirrorCol
            if (mirrorIndex != index && puzzle[mirrorIndex] != 0) pair.add(mirrorIndex)
            if (clues - pair.size < range.first) {
                pair = mutableListOf(index)
                if (clues - 1 < range.first) continue
            }
            val backup = pair.map { it to puzzle[it] }
            for (i in pair) puzzle[i] = 0
            if (countSolutions(puzzle, size, 2) == 1) {
                clues -= pair.size
            } else {
                for ((i, value) in backup) puzzle[i] = value
                // 对称两格一起挖会破坏唯一性时，退而只挖当前格
                if (pair.size == 2 && clues - 1 >= range.first) {
                    puzzle[index] = 0
                    if (countSolutions(puzzle, size, 2) == 1) clues -= 1 else puzzle[index] = solution[index]
                }
            }
        }
        if (clues in range) return Pair(puzzle, solution)
        if (best == null || clues < best!!.first) best = Triple(clues, puzzle, solution)
    }
    best?.let { return Pair(it.second, it.third) }
    error("数独生成失败")
}

class SudokuGame(
    val size: Int = 9,
    val level: String = "medium",
    val hintsLimit: Int = 3,
    rng: Random = Random()
) {
    val boxH: Int
    val boxW: Int
    val puzzle: IntArray
    val solution: IntArray
    var grid: IntArray
    val givens: BooleanArray
    var notes: Array<BooleanArray>
    val hinted = mutableSetOf<Int>()
    var selected: Int? = null
    var notesMode = false
    var hintsUsed = 0
    var mistakes = 0
    var lastConflict = false
    private val history = ArrayDeque<Snapshot>()
    private val redoStack = ArrayDeque<Snapshot>()
    private var started = System.currentTimeMillis()
    var finished = false
    var finishedElapsed = 0.0
    private val rng = rng

    val sizeLabel: String get() = SudokuMeta.SIZE_LABELS[size] ?: "${size}x$size"
    val levelLabel: String get() = SudokuMeta.LEVEL_LABELS[level] ?: level
    val hintsLeft: Int get() = (hintsLimit - hintsUsed).coerceAtLeast(0)
    val selectedRow: Int get() = (selected ?: 0) / size
    val selectedCol: Int get() = (selected ?: 0) % size

    init {
        require(SudokuMeta.SIZES.containsKey(size)) { "宫格只能是 4、6、9" }
        val actualLevel = if (level in SudokuMeta.LEVELS) level else "medium"
        val (h, w) = SudokuMeta.SIZES.getValue(size)
        boxH = h
        boxW = w
        val generated = generateSudoku(size, actualLevel, rng)
        puzzle = generated.first
        solution = generated.second
        grid = puzzle.copyOf()
        givens = BooleanArray(size * size) { puzzle[it] != 0 }
        notes = Array(size * size) { BooleanArray(size + 1) }
    }

    private data class Snapshot(val grid: IntArray, val notes: Array<BooleanArray>) : Serializable

    fun value(row: Int, col: Int): Int = grid[row * size + col]
    fun isGiven(row: Int, col: Int): Boolean = givens[row * size + col]

    fun select(row: Int, col: Int) {
        if (row in 0 until size && col in 0 until size) selected = row * size + col
    }

    fun selectIndex(index: Int) {
        if (index in 0 until size * size) selected = index
    }

    fun elapsed(): Double = if (finished) finishedElapsed else
        ((System.currentTimeMillis() - started).coerceAtLeast(0L)) / 1000.0

    private fun snapshot(): Snapshot = Snapshot(
        grid.copyOf(),
        Array(notes.size) { notes[it].copyOf() }
    )

    private fun push() {
        history.addLast(snapshot())
        if (history.size > SUDOKU_MAX_HISTORY) history.removeFirst()
        redoStack.clear()
    }

    private fun restore(state: Snapshot) {
        grid = state.grid.copyOf()
        notes = Array(state.notes.size) { state.notes[it].copyOf() }
    }

    fun peers(index: Int): Set<Int> {
        val row = index / size
        val col = index % size
        val result = mutableSetOf<Int>()
        for (i in 0 until size) {
            result.add(row * size + i)
            result.add(i * size + col)
        }
        val boxRow = (row / boxH) * boxH
        val boxCol = (col / boxW) * boxW
        for (r in boxRow until boxRow + boxH) {
            for (c in boxCol until boxCol + boxW) result.add(r * size + c)
        }
        result.remove(index)
        return result
    }

    private fun hasConflict(index: Int): Boolean {
        val value = grid[index]
        if (value == 0) return false
        return peers(index).any { grid[it] == value }
    }

    fun conflictCells(): Set<Int> {
        val result = mutableSetOf<Int>()
        for (index in grid.indices) {
            if (grid[index] != 0 && hasConflict(index)) result.add(index)
        }
        return result
    }

    fun remaining(value: Int): Int = size - grid.count { it == value }

    private fun checkFinished(): Boolean {
        if (finished) return true
        if (grid.any { it == 0 }) return false
        if (!grid.contentEquals(solution)) return false
        finished = true
        finishedElapsed = ((System.currentTimeMillis() - started).coerceAtLeast(0L)) / 1000.0
        return true
    }

    fun toggleNotes(): Boolean {
        notesMode = !notesMode
        return notesMode
    }

    fun input(value: Int): Boolean {
        if (finished) return false
        val index = selected ?: return false
        if (value !in 1..size) return false
        if (givens[index]) return false
        push()
        if (notesMode) {
            grid[index] = 0
            notes[index][value] = !notes[index][value]
            lastConflict = false
        } else {
            grid[index] = value
            notes[index].fill(false)
            lastConflict = hasConflict(index)
            if (lastConflict) mistakes++
            checkFinished()
        }
        return true
    }

    fun erase(): Boolean {
        if (finished) return false
        val index = selected ?: return false
        if (givens[index] || (grid[index] == 0 && notes[index].none { it })) return false
        push()
        grid[index] = 0
        notes[index].fill(false)
        lastConflict = false
        return true
    }

    /** 返回提示填中的格下标；次数用尽或已无可提示返回 null。 */
    fun hint(): Int? {
        if (finished || hintsUsed >= hintsLimit) return null
        val candidates = grid.indices.filter { !givens[it] && grid[it] != solution[it] }
        if (candidates.isEmpty()) return null
        val index = candidates[rng.nextInt(candidates.size)]
        push()
        grid[index] = solution[index]
        notes[index].fill(false)
        hinted.add(index)
        hintsUsed++
        selected = index
        lastConflict = false
        checkFinished()
        return index
    }

    fun clear(): Boolean {
        if (finished) return false
        push()
        grid = puzzle.copyOf()
        notes = Array(size * size) { BooleanArray(size + 1) }
        hinted.clear()
        lastConflict = false
        return true
    }

    fun reset() {
        grid = puzzle.copyOf()
        notes = Array(size * size) { BooleanArray(size + 1) }
        hinted.clear()
        history.clear()
        redoStack.clear()
        hintsUsed = 0
        mistakes = 0
        lastConflict = false
        selected = null
        started = System.currentTimeMillis()
        finished = false
        finishedElapsed = 0.0
    }

    fun undo(): Boolean {
        if (finished || history.isEmpty()) return false
        redoStack.addLast(snapshot())
        restore(history.removeLast())
        lastConflict = false
        return true
    }

    fun redoStep(): Boolean {
        if (finished || redoStack.isEmpty()) return false
        history.addLast(snapshot())
        restore(redoStack.removeLast())
        lastConflict = false
        return true
    }
}
