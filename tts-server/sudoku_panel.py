# -*- coding: utf-8 -*-
"""数独棋盘界面（tkinter），操作与 12634 移动版保持一致。

只负责绘制与事件转发，全部规则状态放在 sudoku.SudokuGame 里。
"""

import tkinter as tk

BAR = "#2b3a52"
BAR_STRONG = "#64748b"


class SudokuPanel(tk.Frame):
    # 右侧操作栏宽度、棋盘与操作栏间距
    SIDE_WIDTH = 250
    BOARD_GAP = 26

    def __init__(self, parent, game, colors, on_solved, on_sound,
                 header="数独挑战", progress="", footer=""):
        super().__init__(parent, bg=colors.get("BG", "#0b1220"))
        self.game = game
        self.colors = colors
        self._on_solved = on_solved
        self._on_sound = on_sound
        self._reported = False
        self._job = None

        size = game.size
        screen_w = self.winfo_screenwidth()
        screen_h = self.winfo_screenheight()
        # 初始估算；实际尺寸在布局完成后按可用空间自适应（_fit_board）
        self._cell = max(28, min(
            int((screen_w - 380) / size),
            int((screen_h - 220) / size),
        ))
        board = self._cell * size

        body = tk.Frame(self, bg=self.colors["BG"])
        body.pack(fill="both", expand=True)
        self._body = body

        # 棋盘与操作栏整体居中，避免放大后在宽屏上偏在左侧
        inner = tk.Frame(body, bg=self.colors["BG"])
        inner.pack(expand=True)

        self.canvas = tk.Canvas(
            inner, width=board, height=board, bg=self.colors["CARD"],
            highlightthickness=0, bd=0, cursor="hand2",
        )
        self.canvas.pack(side="left", padx=(0, self.BOARD_GAP))
        self.canvas.bind("<Button-1>", self._click)
        self.canvas.bind("<ButtonRelease-1>", lambda event: self.canvas.focus_set())

        side = tk.Frame(inner, bg=self.colors["BG"], width=self.SIDE_WIDTH)
        side.pack(side="left", fill="y")
        side.pack_propagate(False)

        # 所有文字信息集中到右侧
        tk.Label(
            side, text=header, bg=self.colors["BG"], fg=self.colors["TEXT"],
            font=("Microsoft YaHei", 18, "bold"), anchor="w",
        ).pack(fill="x")
        tk.Label(
            side, text="%s · %s" % (game.size_label(), game.level_label()),
            bg=self.colors["BG"], fg=self.colors["MUTED"],
            font=("Microsoft YaHei", 13), anchor="w",
        ).pack(fill="x", pady=(4, 0))
        if progress:
            tk.Label(
                side, text=progress, bg=self.colors["BG"], fg=self.colors["ACCENT"],
                font=("Microsoft YaHei", 13), anchor="w",
                justify="left", wraplength=self.SIDE_WIDTH - 20,
            ).pack(fill="x", pady=(6, 0))
        self._timer_label = tk.Label(
            side, text="用时 00:00", bg=self.colors["BG"], fg=self.colors["ACCENT"],
            font=("Microsoft YaHei", 15, "bold"), anchor="w",
        )
        self._timer_label.pack(fill="x", pady=(6, 12))
        if footer:
            tk.Label(
                side, text=footer, bg=self.colors["BG"], fg="#64748b",
                font=("Microsoft YaHei", 11), anchor="w",
                justify="left", wraplength=self.SIDE_WIDTH - 20,
            ).pack(side="bottom", fill="x", pady=(8, 6))

        self._pad_buttons = []
        pad = tk.Frame(side, bg=self.colors["BG"])
        pad.pack(fill="x")
        for index in range(size):
            value = index + 1
            btn = tk.Button(
                pad, text=str(value), bg=self.colors["OPTION"], fg=self.colors["TEXT"],
                activebackground=self.colors["OPTION_HOVER"], activeforeground=self.colors["TEXT"],
                relief="flat", bd=0, font=("Microsoft YaHei", 17, "bold"),
                width=4, pady=7, cursor="hand2",
                command=lambda v=value: self.key_digit(v),
            )
            btn.grid(row=index // 3, column=index % 3, padx=3, pady=3, sticky="nsew")
            self._pad_buttons.append(btn)
        for column in range(3):
            pad.grid_columnconfigure(column, weight=1)

        self._notes_btn = tk.Button(
            side, text="笔记：关", bg=self.colors["OPTION"], fg=self.colors["TEXT"],
            activebackground=self.colors["OPTION_HOVER"], activeforeground=self.colors["TEXT"],
            relief="flat", bd=0, font=("Microsoft YaHei", 14), pady=7, cursor="hand2",
            command=self.toggle_notes,
        )
        self._notes_btn.pack(fill="x", pady=(12, 4))

        row = tk.Frame(side, bg=self.colors["BG"])
        row.pack(fill="x", pady=2)
        self._erase_btn = self._action(row, "擦除", self.erase)
        self._erase_btn.pack(side="left", fill="x", expand=True, padx=(0, 3))
        self._undo_btn = self._action(row, "撤销", self.undo)
        self._undo_btn.pack(side="left", fill="x", expand=True, padx=3)
        self._redo_btn = self._action(row, "重做", self.redo)
        self._redo_btn.pack(side="left", fill="x", expand=True, padx=(3, 0))

        row2 = tk.Frame(side, bg=self.colors["BG"])
        row2.pack(fill="x", pady=2)
        self._clear_btn = self._action(row2, "清空", self.clear)
        self._clear_btn.pack(side="left", fill="x", expand=True, padx=(0, 3))
        self._reset_btn = self._action(row2, "重来", self.reset)
        self._reset_btn.pack(side="left", fill="x", expand=True, padx=(3, 0))

        self._message = tk.Label(
            side, text="点击格子，再点数字\nN 切换笔记，冲突会标红",
            bg=self.colors["BG"], fg=self.colors["MUTED"],
            font=("Microsoft YaHei", 11), justify="left", wraplength=230, anchor="w",
        )
        self._message.pack(fill="x", pady=(12, 0))

        body.bind("<Configure>", self._fit_board)
        self.render()
        self._tick()

    def _fit_board(self, event=None):
        """按实际可用空间放大棋盘：高度、宽度取小者，尽可能铺满。"""
        body = getattr(self, "_body", None)
        if body is None:
            return
        try:
            if not body.winfo_exists():
                return
        except Exception:
            return
        if event is not None and event.widget is body:
            width, height = event.width, event.height
        else:
            width, height = body.winfo_width(), body.winfo_height()
        avail = min(width - self.SIDE_WIDTH - self.BOARD_GAP, height)
        if avail <= 0:
            return
        cell = max(20, int(avail // self.game.size))
        if cell == self._cell:
            return
        self._cell = cell
        side = cell * self.game.size
        self.canvas.configure(width=side, height=side)
        self.render()

    def _action(self, parent, text, handler):
        return tk.Button(
            parent, text=text, bg=self.colors["OPTION"], fg=self.colors["TEXT"],
            activebackground=self.colors["OPTION_HOVER"], activeforeground=self.colors["TEXT"],
            relief="flat", bd=0, font=("Microsoft YaHei", 13), pady=6, cursor="hand2",
            command=handler,
        )

    # ---------- 生命周期 ----------
    def destroy(self):
        if self._job is not None:
            try:
                self.after_cancel(self._job)
            except Exception:
                pass
            self._job = None
        super().destroy()

    def _tick(self):
        self._job = None
        if self.game.finished:
            self._timer_label.configure(text="用时 " + self._format(self.game.elapsed()))
            return
        self._timer_label.configure(text="用时 " + self._format(self.game.elapsed()))
        self._job = self.after(500, self._tick)

    @staticmethod
    def _format(seconds):
        seconds = int(max(0, seconds))
        return "%02d:%02d" % (seconds // 60, seconds % 60)

    # ---------- 绘制 ----------
    def render(self):
        game = self.game
        size = game.size
        cell = self._cell
        colors = self.colors
        self.canvas.delete("all")
        conflicts = game.conflict_cells()
        selected = game.selected
        selected_value = 0
        if selected is not None:
            selected_value = game.value(*selected)

        peers = set()
        if selected is not None:
            row, col = selected
            for i in range(size):
                peers.add(row * size + i)
                peers.add(i * size + col)
            box_row = (row // game.box_h) * game.box_h
            box_col = (col // game.box_w) * game.box_w
            for r in range(box_row, box_row + game.box_h):
                for c in range(box_col, box_col + game.box_w):
                    peers.add(r * size + c)
            peers.discard(row * size + col)

        for row in range(size):
            for col in range(size):
                index = row * size + col
                value = game.grid[index]
                x1, y1 = col * cell, row * cell
                x2, y2 = x1 + cell, y1 + cell
                if index in conflicts:
                    fill = colors["RED_DARK"]
                elif selected == (row, col):
                    fill = "#1e40af"
                elif selected_value and value == selected_value:
                    fill = "#16324f"
                elif index in peers:
                    fill = "#16243a"
                elif game.givens[index]:
                    fill = "#16233a"
                else:
                    fill = colors["CARD"]
                self.canvas.create_rectangle(x1, y1, x2, y2, fill=fill, outline="")

                if value:
                    if game.givens[index]:
                        fg = colors["TEXT"]
                        weight = "bold"
                    elif index in game.hinted:
                        fg = "#4ade80"
                        weight = "bold"
                    elif index in conflicts:
                        fg = "#fca5a5"
                        weight = "bold"
                    else:
                        fg = colors["ACCENT"]
                        weight = "bold"
                    self.canvas.create_text(
                        x1 + cell / 2, y1 + cell / 2, text=str(value),
                        fill=fg, font=("Microsoft YaHei", max(12, int(cell * 0.52)), weight),
                    )
                elif game.notes[index]:
                    font = ("Microsoft YaHei", max(7, int(cell * 0.2)))
                    for note in sorted(game.notes[index]):
                        nx = x1 + cell * (0.2 + 0.3 * ((note - 1) % 3))
                        ny = y1 + cell * (0.2 + 0.3 * ((note - 1) // 3))
                        self.canvas.create_text(nx, ny, text=str(note),
                                                fill=colors["MUTED"], font=font)

        # 细线
        for i in range(size + 1):
            width = 3 if i % game.box_w == 0 else 1
            color = BAR_STRONG if width == 3 else BAR
            self.canvas.create_line(i * cell, 0, i * cell, size * cell,
                                    fill=color, width=width)
            width = 3 if i % game.box_h == 0 else 1
            color = BAR_STRONG if width == 3 else BAR
            self.canvas.create_line(0, i * cell, size * cell, i * cell,
                                    fill=color, width=width)

        self._update_controls()

    def _update_controls(self):
        game = self.game
        for index, btn in enumerate(self._pad_buttons):
            remaining = game.remaining(index + 1)
            btn.configure(state="normal" if remaining > 0 and not game.finished else "disabled")
        self._notes_btn.configure(
            text="笔记：开" if game.notes_mode else "笔记：关",
            bg=self.colors["ACCENT"] if game.notes_mode else self.colors["OPTION"],
            fg="#082f49" if game.notes_mode else self.colors["TEXT"],
        )
        self._undo_btn.configure(state="normal" if game.history and not game.finished else "disabled")
        self._redo_btn.configure(state="normal" if game.redo and not game.finished else "disabled")
        if game.finished:
            self._message.configure(text="完成！用时 " + self._format(game.elapsed()),
                                    fg="#4ade80")

    # ---------- 操作 ----------
    def _click(self, event):
        if self.game.finished:
            return
        col = min(self.game.size - 1, max(0, int(event.x / self._cell)))
        row = min(self.game.size - 1, max(0, int(event.y / self._cell)))
        self.game.select(row, col)
        self.render()
        self.canvas.focus_set()

    def _after_change(self, check_conflict=False):
        self.render()
        if check_conflict and self.game.last_conflict:
            self._on_sound(False)
        if self.game.finished and not self._reported:
            self._reported = True
            self._on_solved(self.game.elapsed(), self.game.hints_used)

    def key_digit(self, value):
        if self.game.input(value):
            self._after_change(check_conflict=True)

    def toggle_notes(self):
        self.game.toggle_notes()
        self.render()

    def erase(self):
        if self.game.erase():
            self._after_change()

    def undo(self):
        if self.game.finished:
            return
        if self.game.undo():
            self._after_change()

    def redo(self):
        if self.game.finished:
            return
        if self.game.redo_step():
            self._after_change()

    def clear(self):
        if self.game.clear():
            self._after_change()

    def reset(self):
        self.game.reset()
        self._reported = False
        self._message.configure(text="已重来，计时重新开始", fg=self.colors["MUTED"])
        self.render()
        if self._job is None:
            self._tick()

    # ---------- 键盘 ----------
    def key_move(self, d_row, d_col):
        if self.game.finished:
            return
        row, col = self.game.selected or (0, 0)
        row = min(self.game.size - 1, max(0, row + d_row))
        col = min(self.game.size - 1, max(0, col + d_col))
        self.game.select(row, col)
        self.render()

    def key_erase(self):
        self.erase()

    def key_notes(self):
        self.toggle_notes()

    def key_undo(self):
        self.undo()

    def key_redo(self):
        self.redo()
