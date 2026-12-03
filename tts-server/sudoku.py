# -*- coding: utf-8 -*-
"""数独生成与游戏状态（纯逻辑，不依赖界面）。

支持 4x4（2x2 宫）、6x6（2 行 x 3 列宫）、9x9（3x3 宫）。
生成的题目保证唯一解，难度由保留的提示数控制。
"""

import random
import time

SIZES = {4: (2, 2), 6: (2, 3), 9: (3, 3)}
SIZE_LABELS = {4: "四宫格", 6: "六宫格", 9: "九宫格"}
LEVELS = ("entry", "easy", "medium", "hard")
LEVEL_LABELS = {"entry": "入门", "easy": "初级", "medium": "中级", "hard": "高级"}

# 每种规格、每档难度允许的提示数区间（下限, 上限）
CLUES = {
    4: {"entry": (9, 10), "easy": (7, 8), "medium": (6, 6), "hard": (4, 5)},
    6: {"entry": (22, 24), "easy": (18, 21), "medium": (14, 17), "hard": (10, 13)},
    9: {"entry": (38, 42), "easy": (32, 36), "medium": (26, 31), "hard": (22, 25)},
}

MAX_HISTORY = 200


def _box_index(row, col, size, box_h, box_w):
    return (row // box_h) * (size // box_w) + col // box_w


def count_solutions(grid, size, limit=2):
    """统计解的个数，最多数到 limit；grid 会被临时修改后还原。"""
    box_h, box_w = SIZES[size]
    full = (1 << size) - 1
    rows = [0] * size
    cols = [0] * size
    boxes = [0] * size
    for row in range(size):
        for col in range(size):
            value = grid[row * size + col]
            if not value:
                continue
            bit = 1 << (value - 1)
            box = _box_index(row, col, size, box_h, box_w)
            if rows[row] & bit or cols[col] & bit or boxes[box] & bit:
                return 0
            rows[row] |= bit
            cols[col] |= bit
            boxes[box] |= bit

    def search(found):
        best = -1
        best_mask = 0
        best_count = size + 1
        for row in range(size):
            for col in range(size):
                index = row * size + col
                if grid[index]:
                    continue
                box = _box_index(row, col, size, box_h, box_w)
                mask = full & ~(rows[row] | cols[col] | boxes[box])
                count = bin(mask).count("1")
                if count == 0:
                    return found
                if count < best_count:
                    best_count = count
                    best = index
                    best_mask = mask
                    if count == 1:
                        break
            if best_count == 1:
                break
        if best < 0:
            return found + 1
        row, col = divmod(best, size)
        box = _box_index(row, col, size, box_h, box_w)
        mask = best_mask
        total = found
        while mask:
            bit = mask & -mask
            mask -= bit
            value = bit.bit_length()
            grid[best] = value
            rows[row] |= bit
            cols[col] |= bit
            boxes[box] |= bit
            total = search(total)
            rows[row] &= ~bit
            cols[col] &= ~bit
            boxes[box] &= ~bit
            grid[best] = 0
            if total >= limit:
                return total
        return total

    return search(0)


def _fill_solution(size, box_h, box_w, rng):
    full = (1 << size) - 1
    rows = [0] * size
    cols = [0] * size
    boxes = [0] * size
    grid = [0] * (size * size)

    def fill(position):
        if position >= size * size:
            return True
        row, col = divmod(position, size)
        box = _box_index(row, col, size, box_h, box_w)
        mask = full & ~(rows[row] | cols[col] | boxes[box])
        candidates = [value + 1 for value in range(size) if mask >> value & 1]
        rng.shuffle(candidates)
        for value in candidates:
            bit = 1 << (value - 1)
            grid[position] = value
            rows[row] |= bit
            cols[col] |= bit
            boxes[box] |= bit
            if fill(position + 1):
                return True
            rows[row] &= ~bit
            cols[col] &= ~bit
            boxes[box] &= ~bit
            grid[position] = 0
        return False

    fill(0)
    return grid


def generate(size=9, level="medium", rng=None):
    """返回 (题面, 答案)，均为长度 size*size 的列表，0 表示空格。"""
    if size not in SIZES:
        raise ValueError("宫格只能是 4、6、9")
    if level not in LEVELS:
        level = "medium"
    rng = rng or random.Random()
    low, high = CLUES[size][level]
    best = None
    for _ in range(12):
        solution = _fill_solution(size, SIZES[size][0], SIZES[size][1], rng)
        puzzle = list(solution)
        clues = size * size
        cells = [(row, col) for row in range(size) for col in range(size)]
        rng.shuffle(cells)
        for row, col in cells:
            if clues <= low:
                break
            index = row * size + col
            if not puzzle[index]:
                continue
            mir_row, mir_col = size - 1 - row, size - 1 - col
            pair = [(row, col)]
            if (mir_row, mir_col) != (row, col) and puzzle[mir_row * size + mir_col]:
                pair.append((mir_row, mir_col))
            if clues - len(pair) < low:
                pair = [(row, col)]
                if clues - 1 < low:
                    continue
            backup = [(r * size + c, puzzle[r * size + c]) for r, c in pair]
            for r, c in pair:
                puzzle[r * size + c] = 0
            if count_solutions(puzzle, size, 2) == 1:
                clues -= len(pair)
            else:
                for i, value in backup:
                    puzzle[i] = value
                # 对称两格一起挖会破坏唯一性时，退而只挖当前格
                if len(pair) == 2 and clues - 1 >= low:
                    puzzle[index] = 0
                    if count_solutions(puzzle, size, 2) == 1:
                        clues -= 1
                    else:
                        puzzle[index] = solution[index]
        if low <= clues <= high:
            return puzzle, solution
        if best is None or clues < best[0]:
            best = (clues, puzzle, solution)
    if best is not None:
        return best[1], best[2]
    raise RuntimeError("数独生成失败")


class SudokuGame:
    """一局数独的交互状态，UI 只负责把操作转给这里并重绘。"""

    def __init__(self, size=9, level="medium", hints=3, rng=None):
        if size not in SIZES:
            raise ValueError("宫格只能是 4、6、9")
        if level not in LEVELS:
            level = "medium"
        self.size = size
        self.level = level
        self.box_h, self.box_w = SIZES[size]
        self.puzzle, self.solution = generate(size, level, rng)
        self.grid = list(self.puzzle)
        self.givens = [value != 0 for value in self.puzzle]
        self.notes = [set() for _ in range(size * size)]
        self.hinted = set()
        self.selected = None
        self.notes_mode = False
        self.hints_limit = max(0, int(hints))
        self.hints_used = 0
        self.mistakes = 0
        self.last_conflict = False
        self.history = []
        self.redo = []
        self.started = time.time()
        self.finished = False
        self.finished_elapsed = 0.0

    # ---------- 辅助 ----------
    def size_label(self):
        return SIZE_LABELS.get(self.size, "%dx%d" % (self.size, self.size))

    def level_label(self):
        return LEVEL_LABELS.get(self.level, self.level)

    def value(self, row, col):
        return self.grid[row * self.size + col]

    def is_given(self, row, col):
        return self.givens[row * self.size + col]

    def select(self, row, col):
        if 0 <= row < self.size and 0 <= col < self.size:
            self.selected = (row, col)

    def elapsed(self):
        if self.finished:
            return self.finished_elapsed
        return max(0.0, time.time() - self.started)

    def snapshot(self):
        return (list(self.grid), [set(item) for item in self.notes])

    def _push(self):
        self.history.append(self.snapshot())
        if len(self.history) > MAX_HISTORY:
            self.history.pop(0)
        self.redo.clear()

    def _restore(self, state):
        self.grid, self.notes = state

    def _peers(self, row, col):
        size = self.size
        peers = set()
        for i in range(size):
            peers.add(row * size + i)
            peers.add(i * size + col)
        box_row = (row // self.box_h) * self.box_h
        box_col = (col // self.box_w) * self.box_w
        for r in range(box_row, box_row + self.box_h):
            for c in range(box_col, box_col + self.box_w):
                peers.add(r * size + c)
        peers.discard(row * size + col)
        return peers

    def _has_conflict(self, index):
        value = self.grid[index]
        if not value:
            return False
        row, col = divmod(index, self.size)
        for peer in self._peers(row, col):
            if self.grid[peer] == value:
                return True
        return False

    def conflict_cells(self):
        result = set()
        for index, value in enumerate(self.grid):
            if value and self._has_conflict(index):
                result.add(index)
        return result

    def remaining(self, value):
        return self.size - self.grid.count(value)

    def _check_finished(self):
        if self.finished:
            return True
        if any(value == 0 for value in self.grid):
            return False
        if self.grid != self.solution:
            return False
        self.finished = True
        self.finished_elapsed = max(0.0, time.time() - self.started)
        return True

    # ---------- 操作 ----------
    def toggle_notes(self):
        self.notes_mode = not self.notes_mode
        return self.notes_mode

    def input(self, value):
        if self.finished or self.selected is None:
            return False
        if not 1 <= value <= self.size:
            return False
        row, col = self.selected
        index = row * self.size + col
        if self.givens[index]:
            return False
        self._push()
        if self.notes_mode:
            self.grid[index] = 0
            if value in self.notes[index]:
                self.notes[index].remove(value)
            else:
                self.notes[index].add(value)
            self.last_conflict = False
        else:
            self.grid[index] = value
            self.notes[index].clear()
            self.last_conflict = self._has_conflict(index)
            if self.last_conflict:
                self.mistakes += 1
            self._check_finished()
        return True

    def erase(self):
        if self.finished or self.selected is None:
            return False
        row, col = self.selected
        index = row * self.size + col
        if self.givens[index] or (not self.grid[index] and not self.notes[index]):
            return False
        self._push()
        self.grid[index] = 0
        self.notes[index].clear()
        self.last_conflict = False
        return True

    def hint(self):
        if self.finished or self.hints_used >= self.hints_limit:
            return None
        candidates = [
            index for index in range(self.size * self.size)
            if not self.givens[index] and self.grid[index] != self.solution[index]
        ]
        if not candidates:
            return None
        index = random.choice(candidates)
        self._push()
        self.grid[index] = self.solution[index]
        self.notes[index].clear()
        self.hinted.add(index)
        self.hints_used += 1
        self.selected = divmod(index, self.size)
        self.last_conflict = False
        self._check_finished()
        return self.selected

    def clear(self):
        if self.finished:
            return False
        self._push()
        self.grid = list(self.puzzle)
        self.notes = [set() for _ in range(self.size * self.size)]
        self.hinted.clear()
        self.last_conflict = False
        return True

    def reset(self):
        self.grid = list(self.puzzle)
        self.notes = [set() for _ in range(self.size * self.size)]
        self.hinted.clear()
        self.history.clear()
        self.redo.clear()
        self.hints_used = 0
        self.mistakes = 0
        self.last_conflict = False
        self.started = time.time()
        self.finished = False
        self.finished_elapsed = 0.0

    def undo(self):
        if not self.history:
            return False
        self.redo.append(self.snapshot())
        self._restore(self.history.pop())
        self.last_conflict = False
        return True

    def redo_step(self):
        if not self.redo:
            return False
        self.history.append(self.snapshot())
        self._restore(self.redo.pop())
        self.last_conflict = False
        return True
