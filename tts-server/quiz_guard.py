# -*- coding: utf-8 -*-
"""弹题守护（3.0 新增）

到点全屏弹出四选一题目，答对才解除键鼠锁定；题库来自 PoHW（MIT）内置 quiz.db。
本模块不依赖 tts_server，定时器/弹窗/HTTP 由服务端注入（InputLocker 由调用方传入）。

运行数据都放在 exe/脚本同目录：
  quiz.json        守护配置（间隔、年级、模式、时段、家长密码哈希等）
  quiz_state.json  运行状态（下次出题时间、重启前是否正在答题）
  quiz_stats.json  答题统计（累计、今日、最佳连对）
  quiz_wrong.json  错题本
"""

import ctypes
import ctypes.wintypes
import hashlib
import hmac
import json
import logging
import os
import queue
import random
import sqlite3
import sys
import threading
import time
from datetime import datetime
from pathlib import Path

import audio_mute
import online_bank
import sudoku
import sudoku_panel

log = logging.getLogger("tts")

if getattr(sys, "frozen", False):
    BASE_DIR = os.path.dirname(os.path.abspath(sys.executable))
else:
    BASE_DIR = os.path.dirname(os.path.abspath(__file__))

if getattr(sys, "frozen", False):
    # onefile 解包目录里带着 quiz.db
    DB_PATH = os.path.join(getattr(sys, "_MEIPASS", BASE_DIR), "quiz.db")
else:
    DB_PATH = os.path.join(BASE_DIR, "quiz.db")

CONFIG_PATH = os.path.join(BASE_DIR, "quiz.json")
STATE_PATH = os.path.join(BASE_DIR, "quiz_state.json")
STATS_PATH = os.path.join(BASE_DIR, "quiz_stats.json")
WRONG_PATH = os.path.join(BASE_DIR, "quiz_wrong.json")
# 用户题库：存放手机端新增的题目和“删除内置题”的标记，可写
USER_DB_PATH = os.path.join(BASE_DIR, "quiz_user.db")
# 在线题库缓存（坚果云 txt 的本地副本，断网也能出题）
ONLINE_BANK_PATH = os.path.join(BASE_DIR, "online_bank.txt")

SUBJECTS = ("数学", "语文", "英语")
GRADE_NAMES = {1: "一年级", 2: "二年级", 3: "三年级", 4: "四年级", 5: "五年级", 6: "六年级"}
GRADE_NAMES[0] = "不限年级"
TERMS = ("上", "下")

DEFAULT_CONFIG = {
    "enabled": False,
    "interval": 600,          # 答对后多少秒再次出题
    "grade": 3,               # 1-6，0 表示不限年级
    "term": "上",             # "" 全部学期 | "上" 上学期 | "下" 下学期
    "chapter": "",            # 兼容旧配置：仅选一个单元时写入，否则为空
    "chapters": [],           # 指定单元（可多选），空表示全部单元
    "weights": [5, 3, 2],     # 数学 / 语文 / 英语 抽题配比
    "mode": "single",         # single 单题 | streak 连续答对 | group 按组
    "streak": 3,              # streak 模式需要连续答对几题
    "group_size": 5,          # group 模式每组题数
    "pass_percent": 60,       # group 模式通过百分比
    "lock_input": True,       # 答题时锁定键盘鼠标
    "practice": False,        # 练习模式：只弹题，不锁定，答错也放行
    "schedule_enabled": False,
    "windows": [],            # ["08:00-12:00", "14:00-18:00"]，空表示全天
    "app_filter_enabled": False,  # 仅当前台软件命中 app_rules 时自动出题
    "app_rules": [],          # 进程名/窗口标题关键字，如 ["chrome", "原神"]
    "sound_enabled": True,    # 答对/答错音效
    "sound_volume": 100,      # 音效音量 0-100
    "question_type": "bank",  # bank 题库答题 | sudoku 数独
    "sudoku_size": 9,         # 4 四宫格 | 6 六宫格 | 9 九宫格
    "sudoku_level": "medium", # entry / easy / medium / hard
    "sudoku_level_mode": "fixed",  # fixed 固定难度 | ratio 按比例随机
    "sudoku_ratios": {"entry": 10, "easy": 30, "medium": 40, "hard": 20},
    "sudoku_interval": 900,   # 数独模式下两次出题的间隔（秒）
    "pin_hash": "",
}

DEFAULT_SUDOKU_RATIOS = {"entry": 10, "easy": 30, "medium": 40, "hard": 20}

MAX_WRONG = 300
MAX_SOUND_BYTES = 2 * 1024 * 1024
SOUND_FILES = {
    "correct": os.path.join(BASE_DIR, "quiz_sound_correct.mp3"),
    "wrong": os.path.join(BASE_DIR, "quiz_sound_wrong.mp3"),
}
# 前台软件不匹配时，隔多少秒再检查一次
APP_RETRY_SECONDS = 10

_PROCESS_QUERY_LIMITED_INFORMATION = 0x1000


def foreground_app():
    """返回前台窗口的 (进程名, 窗口标题)，读取失败返回 ("", "")。"""
    if os.name != "nt":
        return "", ""
    try:
        user32 = ctypes.windll.user32
        kernel32 = ctypes.windll.kernel32
        user32.GetForegroundWindow.restype = ctypes.wintypes.HWND
        user32.GetWindowThreadProcessId.argtypes = [
            ctypes.wintypes.HWND, ctypes.POINTER(ctypes.wintypes.DWORD)]
        user32.GetWindowTextLengthW.argtypes = [ctypes.wintypes.HWND]
        user32.GetWindowTextW.argtypes = [
            ctypes.wintypes.HWND, ctypes.wintypes.LPWSTR, ctypes.c_int]
        kernel32.OpenProcess.restype = ctypes.c_void_p
        kernel32.OpenProcess.argtypes = [
            ctypes.wintypes.DWORD, ctypes.wintypes.BOOL, ctypes.wintypes.DWORD]
        kernel32.QueryFullProcessImageNameW.argtypes = [
            ctypes.c_void_p, ctypes.wintypes.DWORD,
            ctypes.wintypes.LPWSTR, ctypes.POINTER(ctypes.wintypes.DWORD)]
        kernel32.CloseHandle.argtypes = [ctypes.c_void_p]

        hwnd = user32.GetForegroundWindow()
        if not hwnd:
            return "", ""
        pid = ctypes.wintypes.DWORD()
        user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
        length = user32.GetWindowTextLengthW(hwnd)
        title_buf = ctypes.create_unicode_buffer(length + 1)
        user32.GetWindowTextW(hwnd, title_buf, length + 1)

        process = ""
        if pid.value:
            handle = kernel32.OpenProcess(
                _PROCESS_QUERY_LIMITED_INFORMATION, False, pid.value)
            if handle:
                try:
                    size = ctypes.wintypes.DWORD(1024)
                    path_buf = ctypes.create_unicode_buffer(size.value)
                    if kernel32.QueryFullProcessImageNameW(
                            handle, 0, path_buf, ctypes.byref(size)):
                        process = os.path.basename(path_buf.value)
                finally:
                    kernel32.CloseHandle(handle)
        return process, title_buf.value
    except Exception:
        log.exception("读取前台窗口失败")
        return "", ""


def _as_app_rules(value):
    """把字符串或列表统一成去重后的关键字列表。"""
    if value is None:
        return []
    items = value if isinstance(value, (list, tuple)) else [value]
    rules = []
    for item in items:
        text = str(item or "").replace("，", ",").replace("；", ";")
        for part in text.replace(";", ",").split(","):
            keyword = part.strip()[:64]
            if keyword and keyword.lower() not in [r.lower() for r in rules]:
                rules.append(keyword)
    return rules[:20]


def _clamp(value, low, high):
    return max(low, min(high, value))


def _as_chapters(value):
    """把单值/列表统一成单元名列表。"""
    if value is None:
        return []
    if isinstance(value, str):
        return [value] if value else []
    return [str(item) for item in value if str(item or "").strip()]


def _read_json(path, default):
    try:
        with open(path, "r", encoding="utf-8-sig") as fp:
            return json.load(fp)
    except FileNotFoundError:
        return default
    except Exception:
        log.exception("读取 %s 失败，使用默认值", os.path.basename(path))
        return default


def _write_json(path, data):
    tmp = path + ".tmp"
    try:
        with open(tmp, "w", encoding="utf-8") as fp:
            json.dump(data, fp, ensure_ascii=False, indent=2)
        os.replace(tmp, path)
    except Exception:
        log.exception("写入 %s 失败", os.path.basename(path))


def _pin_hash(pin):
    return hashlib.sha256(str(pin).encode("utf-8")).hexdigest()


CUSTOM_ID_PREFIX = "custom:"


class QuizBank:
    """内置题库（只读）+ 用户题库（可写），支持年级/学期/学科/单元筛选。"""

    def __init__(self, db_path, user_db_path=None, online_path=None):
        self.db_path = db_path
        self.user_db_path = user_db_path or USER_DB_PATH
        self.online_path = online_path or ONLINE_BANK_PATH
        self._lock = threading.RLock()
        self._conn = None
        self._user = None
        self._counts = {}
        self._builtin_counts = {}
        self._custom_counts = {}
        self._online_counts = {}
        self._online = []
        self._online_errors = []
        self._online_text = ""
        self._deleted = set()
        self.version = ""
        self.editon = ""
        self._open()
        self._open_user()
        self.reload()

    def _open(self):
        if not os.path.exists(self.db_path):
            raise FileNotFoundError("题库文件不存在：%s" % self.db_path)
        uri = Path(self.db_path).as_uri() + "?mode=ro"
        conn = sqlite3.connect(uri, uri=True, check_same_thread=False)
        conn.row_factory = sqlite3.Row
        meta = {}
        try:
            for row in conn.execute("SELECT k, v FROM meta"):
                meta[str(row["k"])] = str(row["v"])
        except Exception:
            pass
        self.version = meta.get("version", "")
        self.editon = meta.get("updatedAt", "")
        self._conn = conn

    def _open_user(self):
        try:
            conn = sqlite3.connect(self.user_db_path, check_same_thread=False)
            conn.row_factory = sqlite3.Row
            conn.executescript("""
                CREATE TABLE IF NOT EXISTS custom_questions (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    grade INTEGER NOT NULL,
                    grade_label TEXT DEFAULT '',
                    term TEXT NOT NULL DEFAULT '上',
                    subject TEXT NOT NULL DEFAULT '数学',
                    chapter TEXT DEFAULT '',
                    topic TEXT DEFAULT '',
                    text TEXT NOT NULL,
                    opt_a TEXT NOT NULL,
                    opt_b TEXT NOT NULL,
                    opt_c TEXT NOT NULL,
                    opt_d TEXT NOT NULL,
                    answer_index INTEGER NOT NULL DEFAULT 0,
                    explain TEXT DEFAULT '',
                    created_at TEXT DEFAULT ''
                );
                CREATE TABLE IF NOT EXISTS deleted_questions (
                    qid TEXT PRIMARY KEY,
                    deleted_at TEXT DEFAULT ''
                );
            """)
            conn.commit()
            self._user = conn
            log.info("用户题库已就绪：%s", os.path.basename(self.user_db_path))
        except Exception:
            log.exception("打开用户题库失败：%s", self.user_db_path)
            self._user = None

    def reload(self):
        """重新统计内置题库与用户题库的题目数量（删除内置题后减掉对应计数）。"""
        with self._lock:
            builtin = {}
            for row in self._conn.execute(
                    "SELECT grade, term, subject, chapter, COUNT(*) AS n FROM questions "
                    "GROUP BY grade, term, subject, chapter"):
                key = (int(row["grade"]), str(row["term"] or ""),
                       str(row["subject"]), str(row["chapter"] or ""))
                builtin[key] = int(row["n"])

            deleted = set()
            custom = {}
            if self._user is not None:
                deleted = {str(row["qid"]) for row in
                           self._user.execute("SELECT qid FROM deleted_questions")}
                for chunk in self._chunks(list(deleted)):
                    marks = ",".join("?" * len(chunk))
                    for row in self._conn.execute(
                            "SELECT id, grade, term, subject, chapter FROM questions "
                            "WHERE id IN (%s)" % marks, tuple(chunk)):
                        key = (int(row["grade"]), str(row["term"] or ""),
                               str(row["subject"]), str(row["chapter"] or ""))
                        if key in builtin:
                            builtin[key] = max(0, builtin[key] - 1)
                for row in self._user.execute(
                        "SELECT grade, term, subject, chapter, COUNT(*) AS n "
                        "FROM custom_questions GROUP BY grade, term, subject, chapter"):
                    key = (int(row["grade"]), str(row["term"] or ""),
                           str(row["subject"]), str(row["chapter"] or ""))
                    custom[key] = int(row["n"])

            self._builtin_counts = builtin
            self._custom_counts = custom
            self._deleted = deleted
            online = {}
            self._online_text = online_bank.read_cache(self.online_path)
            self._online, self._online_errors = online_bank.parse(self._online_text)
            for item in self._online:
                key = (int(item["grade"]), str(item["term"] or ""),
                       str(item["subject"]), str(item["chapter"] or ""))
                online[key] = online.get(key, 0) + 1
            self._online_counts = online
            merged = dict(builtin)
            for source in (custom, online):
                for key, count in source.items():
                    merged[key] = merged.get(key, 0) + count
            self._counts = {key: count for key, count in merged.items() if count > 0}
            log.info("题库已加载：内置 %d 题，自定义 %d 题，在线 %d 题，已删除 %d 题",
                     sum(builtin.values()), sum(custom.values()),
                     len(self._online), len(deleted))
            if self._online_errors:
                log.warning("在线题库有 %d 行格式错误：%s", len(self._online_errors),
                            self._online_errors[:3])

    @staticmethod
    def _chunks(items, size=300):
        for i in range(0, len(items), size):
            yield items[i:i + size]

    def total(self):
        return sum(self._counts.values())

    def info(self, grade=None, term=""):
        term = str(term or "")
        by_grade = {}
        for (g, t, s, _chapter), n in self._counts.items():
            if term and t != term:
                continue
            by_grade.setdefault(g, {})[s] = by_grade.setdefault(g, {}).get(s, 0) + n
        if grade is None:
            return {
                "total": self.total(),
                "version": self.version,
                "updated": self.editon,
                "grades": {str(g): v for g, v in sorted(by_grade.items())},
            }
        picked = by_grade.get(int(grade), {}) if int(grade) != 0 else {}
        if int(grade) == 0:
            for _g, subjects in by_grade.items():
                for s, n in subjects.items():
                    picked[s] = picked.get(s, 0) + n
        return {
            "total": sum(picked.values()),
            "grade": int(grade),
            "grade_name": GRADE_NAMES.get(int(grade), "三年级"),
            "term": term,
            "subjects": picked,
            "custom": sum(self._custom_counts.values()) + len(self._online),
            "online": len(self._online),
            "version": self.version,
        }

    def units(self, grade=0, term="", subject=""):
        """列出可选单元及题数（用于客户端“按单元出题”）。"""
        grade = int(grade or 0)
        term = str(term or "")
        subject = str(subject or "")
        buckets = {}
        for (g, t, s, chapter), n in self._counts.items():
            if grade and g != grade:
                continue
            if term and t != term:
                continue
            if subject and s != subject:
                continue
            if not chapter:
                continue
            buckets[chapter] = buckets.get(chapter, 0) + n
        items = [{"chapter": chapter, "count": count}
                 for chapter, count in buckets.items()]
        items.sort(key=lambda item: (-item["count"], item["chapter"]))
        return items

    def _count_source(self, counts, grade, term, subject, chapter):
        grade = int(grade or 0)
        term = str(term or "")
        subject = str(subject or "")
        chapters = _as_chapters(chapter)
        return sum(n for (g, t, s, c), n in counts.items()
                   if (grade == 0 or g == grade) and (not term or t == term)
                   and (not subject or s == subject)
                   and (not chapters or c in chapters))

    def _pick_subject(self, grade, term, chapter, weights):
        candidates = []
        for subject, weight in zip(SUBJECTS, weights):
            count = self._count_source(self._counts, grade, term, subject, chapter)
            if count > 0 and weight > 0:
                candidates.append((subject, weight, count))
        if not candidates:
            for subject in SUBJECTS:
                count = self._count_source(self._counts, grade, term, subject, chapter)
                if count > 0:
                    candidates.append((subject, 1, count))
        if not candidates:
            raise ValueError("该年级/学期/单元暂无可抽的题目")
        total_weight = sum(item[1] for item in candidates)
        roll = random.uniform(0, total_weight)
        upto = 0
        for subject, weight, count in candidates:
            upto += weight
            if roll <= upto:
                return subject, count
        subject, _, count = candidates[-1]
        return subject, count

    @staticmethod
    def _where(grade, term, subject, chapter):
        clauses, params = [], []
        if int(grade or 0) > 0:
            clauses.append("grade=?")
            params.append(int(grade))
        if term:
            clauses.append("term=?")
            params.append(term)
        if subject:
            clauses.append("subject=?")
            params.append(subject)
        chapters = _as_chapters(chapter)
        if len(chapters) == 1:
            clauses.append("chapter=?")
            params.append(chapters[0])
        elif chapters:
            clauses.append("chapter IN (%s)" % ",".join("?" * len(chapters)))
            params.extend(chapters)
        return clauses, params

    def _deleted_clause(self):
        clauses, params = [], []
        for chunk in self._chunks(list(self._deleted)):
            clauses.append("id NOT IN (%s)" % ",".join("?" * len(chunk)))
            params.extend(chunk)
        return clauses, params

    def get_by_id(self, qid, expected_text=""):
        """按 ID 取完整题目；在线题额外核对题干，防止缓存重排后串题。"""
        qid = str(qid or "").strip()
        if not qid:
            return None
        with self._lock:
            if qid in self._deleted:
                return None
            if qid.startswith(CUSTOM_ID_PREFIX):
                if self._user is None:
                    return None
                raw = qid[len(CUSTOM_ID_PREFIX):]
                if not raw.isdigit():
                    return None
                row = self._user.execute(
                    "SELECT * FROM custom_questions WHERE id=?", (int(raw),)).fetchone()
                return self._to_dict(row, "custom", True) if row is not None else None
            if qid.startswith("online:"):
                raw = qid[len("online:"):]
                if not raw.isdigit():
                    return None
                index = int(raw)
                if not 0 <= index < len(self._online):
                    return None
                item = self._online[index]
                if expected_text and item["text"] != expected_text:
                    return None
                return self._online_to_dict(item, index)
            # 内置题 ID 是文本（如 CC05416），直接按字符串查询
            row = self._conn.execute(
                "SELECT * FROM questions WHERE id=?", (qid,)).fetchone()
            return self._to_dict(row, "builtin", False) if row is not None else None

    def pick(self, grade, term, chapter, weights, exclude_ids=None):
        exclude = set(exclude_ids or set())
        grade = int(grade or 0)
        term = str(term or "")
        chapters = _as_chapters(chapter)
        for _ in range(12):
            subject, _count = self._pick_subject(grade, term, chapters, weights)
            bcount = self._count_source(self._builtin_counts, grade, term, subject, chapters)
            ccount = self._count_source(self._custom_counts, grade, term, subject, chapters)
            ocount = self._count_source(self._online_counts, grade, term, subject, chapters)
            total = bcount + ccount + ocount
            if total <= 0:
                continue
            roll = random.random() * total
            if roll < bcount:
                question = self._pick_builtin(grade, term, subject, chapters, bcount)
            elif roll < bcount + ccount:
                question = self._pick_custom(grade, term, subject, chapters, ccount)
            else:
                question = self._pick_online(grade, term, subject, chapters)
            if question is None:
                continue
            if question["id"] in exclude:
                continue
            return question
        raise ValueError("抽题失败，请检查题库")

    def _pick_builtin(self, grade, term, subject, chapters, count):
        clauses, params = self._where(grade, term, subject, chapters)
        extra, extra_params = self._deleted_clause()
        clauses += extra
        params += extra_params
        where = " AND ".join(clauses) if clauses else "1=1"
        sql = "SELECT * FROM questions WHERE %s ORDER BY id LIMIT 1 OFFSET ?" % where
        with self._lock:
            row = self._conn.execute(
                sql, tuple(params + [random.randrange(count)])).fetchone()
        return self._to_dict(row, "builtin", False) if row is not None else None

    def _pick_custom(self, grade, term, subject, chapters, count):
        if self._user is None:
            return None
        clauses, params = self._where(grade, term, subject, chapters)
        where = " AND ".join(clauses) if clauses else "1=1"
        sql = "SELECT * FROM custom_questions WHERE %s ORDER BY id LIMIT 1 OFFSET ?" % where
        with self._lock:
            row = self._user.execute(
                sql, tuple(params + [random.randrange(count)])).fetchone()
        return self._to_dict(row, "custom", True) if row is not None else None

    def _pick_online(self, grade, term, subject, chapters):
        candidates = [(index, item) for index, item in enumerate(self._online)
                      if self._online_matches(item, grade, term, subject, chapters)]
        if not candidates:
            return None
        index, item = random.choice(candidates)
        return self._online_to_dict(item, index)

    def pick_many(self, grade, term, chapter, weights, size, exclude_ids=None):
        seen = set(exclude_ids or set())
        items = []
        for _ in range(size):
            question = self.pick(grade, term, chapter, weights, seen)
            items.append(question)
            seen.add(question["id"])
        return items

    def list_questions(self, grade=0, term="", subject="", chapter="",
                       keyword="", limit=50, offset=0):
        """题目管理列表：在线题在前，其次自定义题，最后内置题。"""
        limit = _clamp(int(limit or 50), 1, 200)
        offset = max(0, int(offset or 0))
        chapters = _as_chapters(chapter)
        clauses, params = self._where(grade, term, subject, chapters)
        keyword = str(keyword or "").strip()
        if keyword:
            like = "%" + keyword + "%"
            clauses.append("(text LIKE ? OR chapter LIKE ? OR topic LIKE ?)")
            params.extend([like, like, like])

        with self._lock:
            online_items = []
            for index, item in enumerate(self._online):
                if not self._online_matches(item, grade, term, subject, chapters):
                    continue
                if keyword and keyword not in (
                        item["text"] + item["chapter"] + item["topic"] + item["explain"]):
                    continue
                online_items.append(self._online_to_dict(item, index))

            custom_total = 0
            custom_where = " AND ".join(clauses) if clauses else "1=1"
            if self._user is not None:
                custom_total = int(self._user.execute(
                    "SELECT COUNT(*) FROM custom_questions WHERE %s" % custom_where,
                    tuple(params)).fetchone()[0])
            extra, extra_params = self._deleted_clause()
            builtin_clauses = clauses + extra
            builtin_params = params + extra_params
            builtin_where = " AND ".join(builtin_clauses) if builtin_clauses else "1=1"
            builtin_total = int(self._conn.execute(
                "SELECT COUNT(*) FROM questions WHERE %s" % builtin_where,
                tuple(builtin_params)).fetchone()[0])

            total = len(online_items) + custom_total + builtin_total
            items = []
            if offset < len(online_items):
                items.extend(online_items[offset:offset + limit])
            remain = limit - len(items)
            custom_offset = max(0, offset - len(online_items))
            if remain > 0 and self._user is not None and custom_offset < custom_total:
                rows = self._user.execute(
                    "SELECT * FROM custom_questions WHERE %s ORDER BY id DESC LIMIT ? OFFSET ?"
                    % custom_where, tuple(params + [remain, custom_offset])).fetchall()
                items.extend(self._to_dict(row, "custom", True) for row in rows)
            remain = limit - len(items)
            if remain > 0:
                builtin_offset = max(0, offset - len(online_items) - custom_total)
                rows = self._conn.execute(
                    "SELECT * FROM questions WHERE %s ORDER BY id DESC LIMIT ? OFFSET ?"
                    % builtin_where,
                    tuple(builtin_params + [remain, builtin_offset])).fetchall()
                items.extend(self._to_dict(row, "builtin", False) for row in rows)
        return {"total": total, "offset": offset, "limit": limit, "items": items}

    def matches(self, item, grade, term="", subject="", chapter=""):
        """统一筛选完整题对象，供在线抽题与错题重练共用。"""
        chapters = _as_chapters(chapter)
        if int(grade or 0) and int(item["grade"]) != int(grade):
            return False
        if term and item["term"] != term:
            return False
        if subject and item["subject"] != subject:
            return False
        if chapters and item["chapter"] not in chapters:
            return False
        return True

    def _online_matches(self, item, grade, term, subject, chapters):
        return self.matches(item, grade, term, subject, chapters)

    def _online_to_dict(self, item, index):
        return {
            "id": "online:%d" % index,
            "source": "online",
            "grade": int(item["grade"]),
            "grade_name": GRADE_NAMES.get(int(item["grade"]), ""),
            "term": item["term"],
            "subject": item["subject"],
            "chapter": item["chapter"],
            "topic": item["topic"],
            "text": item["text"],
            "options": list(item["options"]),
            "answer_index": int(item["answer_index"]),
            "answer": "ABCD"[int(item["answer_index"])],
            "explain": item["explain"],
        }

    def online_public(self):
        """在线题库列表（带行号，方便定位格式问题）。"""
        with self._lock:
            return [dict(self._online_to_dict(item, index), line=item["line"])
                    for index, item in enumerate(self._online)]

    def online_items_raw(self):
        with self._lock:
            return [dict(item) for item in self._online]

    def online_errors(self):
        with self._lock:
            return list(self._online_errors)

    def online_text(self):
        with self._lock:
            return self._online_text

    def add_question(self, payload):
        if not isinstance(payload, dict):
            raise ValueError("请求内容不合法")
        try:
            grade = int(payload.get("grade") or 0)
        except (TypeError, ValueError):
            raise ValueError("年级不合法")
        if not 1 <= grade <= 6:
            raise ValueError("年级必须是 1-6")
        term = str(payload.get("term") or "").strip()
        if term not in TERMS:
            raise ValueError("学期必须是 上 或 下")
        subject = str(payload.get("subject") or "").strip()
        if subject not in SUBJECTS:
            raise ValueError("学科必须是 数学/语文/英语")
        text = str(payload.get("text") or "").strip()
        if not text:
            raise ValueError("题目内容不能为空")
        options = payload.get("options") or []
        if len(options) != 4:
            raise ValueError("需要 4 个选项")
        options = [str(item or "").strip() for item in options]
        if any(not item for item in options):
            raise ValueError("选项不能为空")
        try:
            answer = int(payload.get("answer_index"))
        except (TypeError, ValueError):
            raise ValueError("正确答案不合法")
        if not 0 <= answer <= 3:
            raise ValueError("正确答案必须是 1-4")
        chapter = str(payload.get("chapter") or "").strip()[:80]
        topic = str(payload.get("topic") or "").strip()[:80]
        explain = str(payload.get("explain") or "").strip()[:500]
        if self._user is None:
            raise ValueError("用户题库不可用")
        with self._lock:
            cursor = self._user.execute(
                "INSERT INTO custom_questions(grade, grade_label, term, subject, chapter, "
                "topic, text, opt_a, opt_b, opt_c, opt_d, answer_index, explain, created_at) "
                "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                (grade, GRADE_NAMES.get(grade, ""), term, subject, chapter, topic, text,
                 options[0], options[1], options[2], options[3], answer, explain,
                 datetime.now().strftime("%Y-%m-%d %H:%M:%S")))
            self._user.commit()
            new_id = cursor.lastrowid
        self.reload()
        return CUSTOM_ID_PREFIX + str(new_id)

    def delete_question(self, qid, source=""):
        qid = str(qid or "").strip()
        if not qid:
            raise ValueError("缺少题目 ID")
        if self._user is None:
            raise ValueError("用户题库不可用")
        with self._lock:
            if source == "custom" or qid.startswith(CUSTOM_ID_PREFIX):
                raw = qid[len(CUSTOM_ID_PREFIX):] if qid.startswith(CUSTOM_ID_PREFIX) else qid
                cursor = self._user.execute("DELETE FROM custom_questions WHERE id=?", (raw,))
                if cursor.rowcount <= 0:
                    raise ValueError("自定义题目不存在")
            else:
                self._user.execute(
                    "INSERT OR REPLACE INTO deleted_questions(qid, deleted_at) VALUES(?,?)",
                    (qid, datetime.now().strftime("%Y-%m-%d %H:%M:%S")))
            self._user.commit()
        self.reload()
        return True

    @staticmethod
    def _to_dict(row, source="builtin", custom=False):
        options = [str(row["opt_a"] or ""), str(row["opt_b"] or ""),
                   str(row["opt_c"] or ""), str(row["opt_d"] or "")]
        answer = int(row["answer_index"] or 0)
        answer = _clamp(answer, 0, 3)
        keys = row.keys()
        return {
            "id": (CUSTOM_ID_PREFIX + str(row["id"])) if custom else str(row["id"]),
            "source": source,
            "grade": int(row["grade"]),
            "grade_label": str(row["grade_label"] or GRADE_NAMES.get(int(row["grade"]), "")),
            "term": str(row["term"] or ""),
            "subject": str(row["subject"] or ""),
            "chapter": str(row["chapter"] or ""),
            "topic": str(row["topic"] or "") if "topic" in keys else "",
            "text": str(row["text"] or ""),
            "options": options,
            "answer_index": answer,
            "explain": str(row["explain"] or ""),
        }


class QuizWindow(threading.Thread):
    """全屏置顶答题窗口（tkinter 独立线程）。"""

    BG = "#0b1220"
    CARD = "#111c2e"
    OPTION = "#1e293b"
    OPTION_HOVER = "#334155"
    TEXT = "#e2e8f0"
    MUTED = "#94a3b8"
    ACCENT = "#38bdf8"
    GREEN = "#16a34a"
    GREEN_DARK = "#14532d"
    RED = "#dc2626"
    RED_DARK = "#7f1d1d"

    def __init__(self, on_answer, on_sudoku_solved=None, on_sudoku_sound=None):
        super().__init__(daemon=True, name="quiz-window")
        self._on_answer = on_answer
        self._on_sudoku_solved = on_sudoku_solved
        self._on_sudoku_sound = on_sudoku_sound
        self._cmds = queue.Queue()
        self.ready = threading.Event()
        self.failed = ""
        self._w = None
        self._tk = None
        self._header = None
        self._buttons = []
        self._feedback = None
        self._question_label = None
        self._progress_label = None
        self._footer = None
        self._options_frame = None
        self._sudoku_frame = None
        self._sudoku_panel = None
        self._question = None
        self._buttons_locked = False
        self.visible = False
        self.exited = False      # 主循环是否已退出（异常或收到 quit）
        self.error = ""          # 异常退出原因，便于守护线程诊断

    # ---------- 线程安全接口 ----------
    def show_question(self, question, progress, footer):
        self._cmds.put(("question", question, progress, footer))

    def show_sudoku(self, game, progress, footer):
        self._cmds.put(("sudoku", game, progress, footer))

    def wrong(self, index, explain):
        self._cmds.put(("wrong", index, explain))

    def correct(self, index, explain):
        self._cmds.put(("correct", index, explain))

    def notice(self, title, message):
        self._cmds.put(("notice", title, message))

    def close(self):
        self._cmds.put(("close",))

    def shutdown(self):
        self._cmds.put(("quit",))

    def _answer(self, index):
        if self._buttons_locked:
            return
        self._buttons_locked = True
        self._on_answer(index)

    def _digit(self, value):
        if self._sudoku_panel is not None:
            self._sudoku_panel.key_digit(value)
            return "break"
        if 1 <= value <= 4:
            self._answer(value - 1)
        return "break"

    def _sudoku_key(self, action):
        panel = self._sudoku_panel
        if panel is None:
            return "break"
        if action == "erase":
            panel.key_erase()
        elif action == "notes":
            panel.key_notes()
        elif action == "undo":
            panel.key_undo()
        elif action == "redo":
            panel.key_redo()
        elif action == "left":
            panel.key_move(0, -1)
        elif action == "right":
            panel.key_move(0, 1)
        elif action == "up":
            panel.key_move(-1, 0)
        elif action == "down":
            panel.key_move(1, 0)
        return "break"

    # ---------- tk 主循环 ----------
    def run(self):
        try:
            self._run()
        except Exception as exc:
            self.error = str(exc) or exc.__class__.__name__
            self.failed = self.failed or ("答题窗口异常：%s" % self.error)
            log.exception("答题窗口异常退出")
        finally:
            self.exited = True
            self.ready.set()
            log.info("答题窗口线程已退出")

    def _run(self):
        try:
            import tkinter as tk
        except Exception as exc:
            self.failed = "tkinter 不可用：%s" % exc
            self.ready.set()
            log.warning("答题窗口不可用：%s", self.failed)
            return

        root = tk.Tk()
        root.withdraw()
        self._tk = tk
        w = tk.Toplevel(root)
        w.withdraw()
        w.title("专注答题")
        w.configure(bg=self.BG)
        w.protocol("WM_DELETE_WINDOW", lambda: None)
        w.attributes("-topmost", True)

        self._header = tk.Label(w, text="专注答题", bg=self.BG, fg=self.MUTED,
                                font=("Microsoft YaHei", 18))
        self._header.pack(pady=(28, 4))

        self._progress_label = tk.Label(w, text="", bg=self.BG, fg=self.ACCENT,
                                        font=("Microsoft YaHei", 15))
        self._progress_label.pack(pady=(0, 10))

        self._question_label = tk.Label(
            w, text="", bg=self.BG, fg=self.TEXT, wraplength=1100,
            justify="left", anchor="w", font=("Microsoft YaHei", 26, "bold"),
            padx=24, pady=10,
        )
        self._question_label.pack(fill="x", padx=60, pady=(4, 12))

        self._options_frame = tk.Frame(w, bg=self.BG)
        self._options_frame.pack(fill="x", padx=70)
        for i in range(4):
            btn = tk.Button(
                self._options_frame, text="", anchor="w", justify="left",
                bg=self.OPTION, fg=self.TEXT, activebackground=self.OPTION_HOVER,
                activeforeground=self.TEXT, relief="flat", bd=0,
                font=("Microsoft YaHei", 19), padx=22, pady=14,
                wraplength=1050, cursor="hand2",
                command=lambda i=i: self._answer(i),
            )
            btn.pack(fill="x", pady=6)
            self._buttons.append(btn)

        self._feedback = tk.Label(w, text="", bg=self.BG, fg=self.MUTED,
                                  font=("Microsoft YaHei", 15), justify="left",
                                  wraplength=1080, anchor="w")
        self._feedback.pack(fill="x", padx=70, pady=(10, 0))

        self._footer = tk.Label(w, text="", bg=self.BG, fg="#64748b",
                                font=("Microsoft YaHei", 12))
        self._footer.pack(side="bottom", pady=18)

        # 窗口宽度随屏幕缩放变化，wraplength 必须动态计算，否则高 DPI 下右侧会被截断
        w.bind("<Configure>", self._fit_width)
        w.after(100, self._fit_width)

        for value in range(1, 10):
            for prefix in ("Key-", "Key-KP_"):
                w.bind("<%s%d>" % (prefix, value),
                       lambda event, v=value: self._digit(v))
        w.bind("<BackSpace>", lambda event: self._sudoku_key("erase"))
        w.bind("<Delete>", lambda event: self._sudoku_key("erase"))
        w.bind("<Left>", lambda event: self._sudoku_key("left"))
        w.bind("<Right>", lambda event: self._sudoku_key("right"))
        w.bind("<Up>", lambda event: self._sudoku_key("up"))
        w.bind("<Down>", lambda event: self._sudoku_key("down"))
        w.bind("<Key-n>", lambda event: self._sudoku_key("notes"))
        w.bind("<Key-N>", lambda event: self._sudoku_key("notes"))
        w.bind("<Control-z>", lambda event: self._sudoku_key("undo"))
        w.bind("<Control-Z>", lambda event: self._sudoku_key("undo"))
        w.bind("<Control-y>", lambda event: self._sudoku_key("redo"))
        w.bind("<Control-Y>", lambda event: self._sudoku_key("redo"))
        w.bind("<Escape>", lambda event: "break")
        w.bind("<Alt-F4>", lambda event: "break")

        self._w = w
        self.ready.set()

        def pump():
            while True:
                try:
                    cmd, *args = self._cmds.get_nowait()
                except queue.Empty:
                    break
                try:
                    if cmd == "question":
                        self._render_question(*args)
                    elif cmd == "sudoku":
                        self._render_sudoku(*args)
                    elif cmd == "wrong":
                        self._render_wrong(*args)
                    elif cmd == "correct":
                        self._render_correct(*args)
                    elif cmd == "notice":
                        self._render_notice(*args)
                    elif cmd == "close":
                        self._hide()
                    elif cmd == "quit":
                        root.destroy()
                        return
                except Exception:
                    log.exception("答题窗口处理 %s 失败", cmd)
            root.after(80, pump)

        root.after(80, pump)
        root.mainloop()

    # ---------- 渲染 ----------
    def _fit_width(self, event=None):
        """按当前窗口宽度重算换行宽度，避免题目右侧被截断。"""
        w = self._w
        if w is None:
            return
        width = w.winfo_width()
        if width <= 200:
            return
        self._question_label.configure(wraplength=max(320, width - 180))
        for btn in self._buttons:
            btn.configure(wraplength=max(280, width - 250))
        self._feedback.configure(wraplength=max(280, width - 180))

    def _show(self):
        w = self._w
        if w is None:
            return
        try:
            w.deiconify()
        except Exception:
            log.exception("显示答题窗口失败")
            return
        self.visible = True
        # 全屏/置顶/焦点任何一步失败都不应阻断题目显示
        for action in (
            lambda: w.attributes("-fullscreen", True),
            lambda: w.lift(),
            lambda: w.attributes("-topmost", True),
        ):
            try:
                action()
            except Exception:
                pass
        w.after(50, self._fit_width)
        w.after(300, self._fit_width)
        try:
            w.focus_force()
        except Exception:
            pass

    def _hide(self):
        self.visible = False
        self._destroy_sudoku()
        if self._w is None:
            return
        try:
            self._w.attributes("-fullscreen", False)
        except Exception:
            pass
        self._w.withdraw()

    def _reset_buttons(self):
        self._buttons_locked = False
        for btn in self._buttons:
            btn.configure(state="normal", bg=self.OPTION, fg=self.TEXT,
                          activebackground=self.OPTION_HOVER)
            btn.pack(fill="x", pady=6)

    def _render_question(self, question, progress, footer):
        self._destroy_sudoku()
        self._show_bank_widgets()
        self._question = question
        self._reset_buttons()
        self._question_label.configure(text=question["text"])
        self._progress_label.configure(text=progress)
        self._feedback.configure(text="", fg=self.MUTED)
        self._footer.configure(text=footer)
        for i, btn in enumerate(self._buttons):
            btn.configure(text="%d. %s" % (i + 1, question["options"][i]))
        self._show()

    def _render_wrong(self, index, explain):
        self._buttons_locked = False
        if 0 <= index < len(self._buttons):
            self._buttons[index].configure(bg=self.RED_DARK, fg="#fca5a5",
                                           state="disabled")
        text = "答错了，再想一想。"
        if explain:
            text += "\n" + explain
        self._feedback.configure(text=text, fg="#f87171")

    def _render_correct(self, index, explain):
        self._buttons_locked = True
        for btn in self._buttons:
            btn.configure(state="disabled")
        if 0 <= index < len(self._buttons):
            self._buttons[index].configure(bg=self.GREEN_DARK, fg="#bbf7d0")
        text = "回答正确！"
        if explain:
            text += "\n" + explain
        self._feedback.configure(text=text, fg="#4ade80")

    def _render_notice(self, title, message):
        self._destroy_sudoku()
        self._show_bank_widgets()
        self._buttons_locked = True
        self._question = None
        for btn in self._buttons:
            btn.pack_forget()
        self._question_label.configure(text=title)
        self._progress_label.configure(text="")
        self._feedback.configure(text=message, fg=self.MUTED)
        self._show()

    def _show_bank_widgets(self):
        if self._w is None:
            return
        self._header.configure(text="专注答题")
        # 数独模式下顶部/底部文字被收起，这里恢复
        if not self._footer.winfo_manager():
            self._footer.pack(side="bottom", pady=18)
        if not self._header.winfo_manager():
            if self._progress_label.winfo_manager():
                self._header.pack(pady=(28, 4), before=self._progress_label)
            else:
                self._header.pack(pady=(28, 4))
        if not self._progress_label.winfo_manager():
            self._progress_label.pack(pady=(0, 10))
        if not self._question_label.winfo_manager():
            self._question_label.pack(fill="x", padx=60, pady=(4, 12), before=self._footer)
        if not self._options_frame.winfo_manager():
            self._options_frame.pack(fill="x", padx=70, before=self._footer)
        if not self._feedback.winfo_manager():
            self._feedback.pack(fill="x", padx=70, pady=(10, 0), before=self._footer)

    def _render_sudoku(self, game, progress, footer):
        self._question = None
        self._buttons_locked = True
        for btn in self._buttons:
            btn.pack_forget()
        self._question_label.pack_forget()
        self._options_frame.pack_forget()
        self._feedback.pack_forget()
        self._destroy_sudoku()
        # 数独模式下收起顶部/底部文字，棋盘占满整屏，信息统一放到右侧栏
        self._header.pack_forget()
        self._progress_label.pack_forget()
        self._footer.pack_forget()
        frame = self._tk.Frame(self._w, bg=self.BG)
        frame.pack(fill="both", expand=True)
        panel = sudoku_panel.SudokuPanel(
            frame, game,
            {
                "BG": self.BG, "CARD": self.CARD, "OPTION": self.OPTION,
                "OPTION_HOVER": self.OPTION_HOVER, "TEXT": self.TEXT,
                "MUTED": self.MUTED, "ACCENT": self.ACCENT, "GREEN": self.GREEN,
                "GREEN_DARK": self.GREEN_DARK, "RED": self.RED,
                "RED_DARK": self.RED_DARK,
            },
            self._sudoku_solved, self._sudoku_sound,
            header="数独挑战", progress=progress, footer=footer,
        )
        panel.pack(fill="both", expand=True)
        self._sudoku_frame = frame
        self._sudoku_panel = panel
        self._show()
        panel.canvas.focus_set()

    def _destroy_sudoku(self):
        panel = self._sudoku_panel
        frame = self._sudoku_frame
        self._sudoku_panel = None
        self._sudoku_frame = None
        if panel is not None:
            try:
                panel.destroy()
            except Exception:
                pass
        if frame is not None:
            try:
                frame.destroy()
            except Exception:
                pass

    def _sudoku_solved(self, elapsed, hints):
        if self._on_sudoku_solved is None:
            return
        try:
            self._on_sudoku_solved(elapsed, hints)
        except Exception:
            log.exception("数独完成回调失败")

    def _sudoku_sound(self, correct):
        if self._on_sudoku_sound is None:
            return
        try:
            self._on_sudoku_sound(correct)
        except Exception:
            log.exception("数独音效回调失败")


class QuizGuard(threading.Thread):
    """弹题守护主线程：调度、判题、锁定、统计。"""

    def __init__(self, locker, blocked_by=None, gate=None, before_lock=None):
        super().__init__(daemon=True, name="quiz-guard")
        self.locker = locker
        self.blocked_by = blocked_by   # 返回 True 时暂缓出题（如定时提醒倒计时锁定中）
        self._before_lock = before_lock  # 弹题前钩子（如暂停前台正在播放的视频）
        self._gate = gate or threading.Lock()
        self.config = self._load_config()
        self._lock = threading.RLock()
        self._cmds = queue.Queue()
        self._stop_event = threading.Event()
        self._session = None
        self._pending = None
        self._next_due = 0.0
        self._close_at = 0.0
        self._lock_held = False
        self._last_conflict_sound = 0.0
        self._last_render = 0.0          # 上次补渲染时间，避免窗口异常隐藏后无限重发
        self._render_attempts = 0        # 连续补渲染失败次数
        self._window_retry_at = 0.0      # 窗口重建失败后的退避时间点
        self._window_unusable = False    # 窗口线程还在但已无法显示，需要重建
        self._window_failures = 0        # 连续重建失败次数
        self._bank = None
        self._bank_error = ""
        try:
            self._bank = QuizBank(DB_PATH)
        except Exception as exc:
            self._bank_error = str(exc)
            log.error("题库加载失败：%s", exc)
        self._stats = self._load_stats()
        self._wrong = self._load_wrong()
        self._load_state()
        self.window = QuizWindow(self.answer, self._on_sudoku_solved, self._on_sudoku_sound)

    # ---------- 持久化 ----------
    def _load_config(self):
        raw = _read_json(CONFIG_PATH, {})
        config = dict(DEFAULT_CONFIG)
        if isinstance(raw, dict):
            for key, value in raw.items():
                if key in DEFAULT_CONFIG:
                    config[key] = value
        try:
            return self._normalize(config)
        except (TypeError, ValueError):
            log.exception("quiz.json 内容不合法，已回退默认配置")
            return dict(DEFAULT_CONFIG)

    def _normalize(self, data):
        config = dict(DEFAULT_CONFIG)
        config.update({k: v for k, v in data.items() if k in DEFAULT_CONFIG})
        config["enabled"] = bool(config.get("enabled"))
        config["practice"] = bool(config.get("practice"))
        config["lock_input"] = bool(config.get("lock_input"))
        config["schedule_enabled"] = bool(config.get("schedule_enabled"))
        config["interval"] = _clamp(int(config.get("interval") or 600), 15, 86400)
        config["grade"] = _clamp(int(config.get("grade") or 0), 0, 6)
        term = str(config.get("term") or "").strip()
        config["term"] = term if term in TERMS else ""
        config["chapter"] = str(config.get("chapter") or "").strip()[:80]
        chapters = config.get("chapters")
        if isinstance(chapters, str):
            chapters = [chapters]
        cleaned = []
        if isinstance(chapters, list):
            for item in chapters:
                text = str(item or "").strip()[:80]
                if text and text not in cleaned:
                    cleaned.append(text)
        if not cleaned and config["chapter"]:
            cleaned = [config["chapter"]]
        config["chapters"] = cleaned
        config["chapter"] = cleaned[0] if len(cleaned) == 1 else ""
        weights = config.get("weights")
        if not isinstance(weights, list) or len(weights) != 3:
            weights = [5, 3, 2]
        weights = [_clamp(int(w or 0), 0, 9) for w in weights]
        if sum(weights) <= 0:
            weights = [5, 3, 2]
        config["weights"] = weights
        mode = str(config.get("mode") or "single")
        config["mode"] = mode if mode in ("single", "streak", "group") else "single"
        config["streak"] = _clamp(int(config.get("streak") or 3), 1, 20)
        config["group_size"] = _clamp(int(config.get("group_size") or 5), 1, 20)
        config["pass_percent"] = _clamp(int(config.get("pass_percent") or 60), 1, 100)
        windows = config.get("windows")
        cleaned = []
        if isinstance(windows, list):
            for item in windows:
                text = str(item or "").strip()
                if self._parse_window(text):
                    cleaned.append(text)
        config["windows"] = cleaned
        config["app_filter_enabled"] = bool(config.get("app_filter_enabled"))
        config["app_rules"] = _as_app_rules(config.get("app_rules"))
        config["sound_enabled"] = bool(config.get("sound_enabled"))
        try:
            volume = int(config.get("sound_volume", 100))
        except (TypeError, ValueError):
            volume = 100
        config["sound_volume"] = _clamp(volume, 0, 100)
        config["question_type"] = (
            "sudoku" if str(config.get("question_type") or "") == "sudoku" else "bank")
        try:
            size = int(config.get("sudoku_size") or 9)
        except (TypeError, ValueError):
            size = 9
        config["sudoku_size"] = size if size in sudoku.SIZES else 9
        level = str(config.get("sudoku_level") or "medium")
        config["sudoku_level"] = level if level in sudoku.LEVELS else "medium"
        mode = str(config.get("sudoku_level_mode") or "fixed")
        config["sudoku_level_mode"] = mode if mode in ("fixed", "ratio") else "fixed"
        ratio_source = config.get("sudoku_ratios")
        if not isinstance(ratio_source, dict):
            ratio_source = {}
        ratios = {}
        ratio_total = 0
        for level_key in sudoku.LEVELS:
            try:
                value = int(ratio_source.get(level_key, DEFAULT_SUDOKU_RATIOS[level_key]))
            except (TypeError, ValueError):
                value = DEFAULT_SUDOKU_RATIOS[level_key]
            value = _clamp(value, 0, 100)
            ratios[level_key] = value
            ratio_total += value
        if config["sudoku_level_mode"] == "ratio" and ratio_total <= 0:
            ratios = dict(DEFAULT_SUDOKU_RATIOS)
        config["sudoku_ratios"] = ratios
        try:
            sudoku_interval = int(config.get("sudoku_interval") or 900)
        except (TypeError, ValueError):
            sudoku_interval = 900
        config["sudoku_interval"] = _clamp(sudoku_interval, 15, 86400)
        config["pin_hash"] = str(config.get("pin_hash") or "")
        return config

    def _save_config(self):
        _write_json(CONFIG_PATH, self.config)

    def _load_state(self):
        state = _read_json(STATE_PATH, {})
        try:
            self._next_due = float(state.get("next_due") or 0)
        except (TypeError, ValueError):
            self._next_due = 0.0
        self._active_before = bool(state.get("active"))

    def _save_state(self):
        _write_json(STATE_PATH, {
            "next_due": int(self._next_due or 0),
            "active": bool(self._session),
            "lock_held": self._lock_held,
        })

    def _load_stats(self):
        data = _read_json(STATS_PATH, {})
        if not isinstance(data, dict):
            data = {}
        return {
            "total": int(data.get("total") or 0),
            "correct": int(data.get("correct") or 0),
            "best_streak": int(data.get("best_streak") or 0),
            "days": data.get("days") if isinstance(data.get("days"), dict) else {},
            "last_unlock": float(data.get("last_unlock") or 0),
            "sudoku": data.get("sudoku") if isinstance(data.get("sudoku"), dict)
                      else {"solved": 0, "best": {}},
        }

    def _load_wrong(self):
        data = _read_json(WRONG_PATH, [])
        if not isinstance(data, list):
            return []
        items = []
        for item in data:
            if not isinstance(item, dict):
                continue
            entry = dict(item)
            try:
                entry["review_streak"] = max(0, int(entry.get("review_streak") or 0))
            except (TypeError, ValueError):
                entry["review_streak"] = 0
            items.append(entry)
        return items

    def _save_stats(self):
        _write_json(STATS_PATH, self._stats)

    # ---------- 线程 ----------
    def run(self):
        self.window.start()
        if not self.window.ready.wait(8):
            log.warning("答题窗口初始化超时，弹题守护不会锁定输入")
        if self.window.failed:
            self._bank_error = self.window.failed
        log.info("弹题守护已启动（enabled=%s，间隔 %d 秒）",
                 self.config["enabled"], self.config["interval"])
        if self._active_before:
            # 上次退出时正在答题：立即重新出题
            self._next_due = time.time()
        threading.Thread(target=self._initial_online_sync, daemon=True,
                         name="online-bank-sync").start()
        while not self._stop_event.wait(0.25):
            try:
                self._drain()
                self._tick()
            except Exception:
                log.exception("弹题守护循环异常")
        self._abort("服务端停止")
        self.window.shutdown()

    def shutdown(self):
        self._stop_event.set()

    def _drain(self):
        while True:
            try:
                cmd, *args = self._cmds.get_nowait()
            except queue.Empty:
                return
            try:
                if cmd == "answer":
                    self._handle_answer(args[0])
                elif cmd == "trigger":
                    self._start_session(manual=True)
            except Exception:
                log.exception("处理弹题指令 %s 失败", cmd)

    def _tick(self):
        now = time.time()
        self._watch_window()
        if self._close_at and now >= self._close_at:
            self._close_at = 0.0
            self.window.close()

        if self._pending and now >= self._pending.get("at", 0):
            pending = self._pending
            self._pending = None
            action = pending.get("action")
            if action == "next":
                self._advance_question()
            elif action == "regroup":
                self._regroup()
            elif action == "swap":
                self._swap_question()

        # 已判定答对但后续流程丢失（例如回调异常），避免会话永久卡住
        session = self._session
        if session and session.get("solved") and not self._pending and self._close_at <= 0:
            if not session.get("solved_at"):
                session["solved_at"] = now
            elif now - session["solved_at"] > 8:
                log.warning("答题流程未正常结束，自动解锁")
                self._abort("答题流程异常")
                return

        if not self.config["enabled"]:
            # 未启用时只允许“立即出题”的手动预览继续，正常调度一律停止
            if self._session and not self._session.get("manual"):
                self._abort("守护已关闭")
            return
        if self.config["schedule_enabled"] and not self._in_schedule(datetime.now()):
            if self._session:
                self._abort("不在生效时段")
            return
        if self._session or self._pending:
            return
        with self._gate:
            if self.blocked_by is not None and self.blocked_by():
                # 定时提醒倒计时锁定中，先不弹题，几秒后再试
                if self._next_due <= 0:
                    self._next_due = now + 5
                return
            if self._next_due <= 0:
                self._next_due = now + self._interval()
                self._save_state()
            if now >= self._next_due:
                if not self._app_filter_ok():
                    # 到点但前台软件不符合要求：保持已到点状态，稍后再试
                    self._next_due = now + APP_RETRY_SECONDS
                    return
                self._start_session()

    # ---------- 答题窗口自愈 ----------
    def _window_ready(self):
        win = self.window
        return (win is not None and not win.failed and not win.exited
                and not self._window_unusable)

    def _watch_window(self):
        win = self.window
        if win is not None and not win.exited and not self._window_unusable:
            self._check_session_visible()
            return
        if time.time() < self._window_retry_at:
            return
        self._restart_window()

    def _check_session_visible(self):
        session = self._session
        if not session or session.get("solved"):
            return
        if self.window.visible:
            self._render_attempts = 0
            return
        # 刚弹出的窗口需要一点时间完成渲染，避免误判
        if time.time() - session.get("started", 0) < 3:
            return
        now = time.time()
        if now - self._last_render < 5:
            return
        self._last_render = now
        self._render_attempts += 1
        if self._render_attempts >= 4:
            self._render_attempts = 0
            log.error("答题窗口连续多次无法显示，结束本次答题并重建窗口")
            self._abort("答题窗口无法显示")
            try:
                self.window.shutdown()
            except Exception:
                pass
            self._window_unusable = True
            self._window_failures += 1
            self._window_retry_at = time.time() + min(600, 60 * self._window_failures)
            self._next_due = time.time() + 60
            self._save_state()
            return
        log.warning("答题窗口未显示，重新渲染当前题目")
        self._render_session()

    def _render_session(self):
        session = self._session
        win = self.window
        if not session or win is None:
            return
        if session["mode"] == "sudoku":
            win.show_sudoku(session["game"], self._progress_text(session), self._footer_text())
        else:
            win.show_question(session["current"], self._progress_text(session),
                              self._footer_text())

    def _restart_window(self):
        old = self.window
        log.warning("答题窗口已退出，正在重建：%s", old.error if old else "")
        new = QuizWindow(self.answer, self._on_sudoku_solved, self._on_sudoku_sound)
        ok = False
        try:
            new.start()
            ok = new.ready.wait(8) and not new.failed
        except Exception:
            log.exception("重建答题窗口失败")
        if not ok:
            self._window_failures += 1
            self.window = new
            self._window_unusable = True
            delay = min(600, 60 * self._window_failures)
            self._window_retry_at = time.time() + delay
            log.error("答题窗口重建失败（连续 %d 次，%d 秒后重试）：%s",
                      self._window_failures, delay, new.failed)
            if self._session:
                self._abort("答题窗口异常退出")
                self._next_due = time.time() + delay
                self._save_state()
            return
        self._window_failures = 0
        self._window_retry_at = 0.0
        self._window_unusable = False
        self.window = new
        log.info("答题窗口已重建")
        if self._session:
            self._render_session()
        else:
            new.close()

    # ---------- 前台软件 ----------
    def _app_filter_ok(self):
        """定时触发出题前的检查：未启用或未配置规则时不限制。"""
        if not self.config["app_filter_enabled"]:
            return True
        rules = self.config["app_rules"]
        if not rules:
            return True
        process, title = foreground_app()
        if not process:
            return False
        haystack = (process + " " + title).lower()
        return any(rule.lower() in haystack for rule in rules)

    def foreground_status(self):
        process, title = foreground_app()
        rules = self.config["app_rules"]
        matched = True
        if self.config["app_filter_enabled"] and rules:
            haystack = (process + " " + title).lower()
            matched = bool(process) and any(
                rule.lower() in haystack for rule in rules)
        return {"process": process, "title": title[:120], "matched": matched}

    # ---------- 时段 ----------
    @staticmethod
    def _parse_window(text):
        try:
            start, end = str(text).split("-", 1)
            sh, sm = [int(x) for x in start.strip().split(":")]
            eh, em = [int(x) for x in end.strip().split(":")]
            if not (0 <= sh <= 23 and 0 <= sm <= 59 and 0 <= eh <= 23 and 0 <= em <= 59):
                return None
            return (sh * 60 + sm, eh * 60 + em)
        except (ValueError, AttributeError):
            return None

    def _in_schedule(self, now):
        windows = self.config.get("windows") or []
        if not windows:
            return True
        minute = now.hour * 60 + now.minute
        for text in windows:
            parsed = self._parse_window(text)
            if not parsed:
                continue
            start, end = parsed
            if start == end:
                continue
            if start < end:
                if start <= minute < end:
                    return True
            else:  # 跨夜
                if minute >= start or minute < end:
                    return True
        return False

    # ---------- 答题流程 ----------
    def _wrong_candidates(self, entries, seen_ids):
        """取当前筛选条件下仍可安全重练的错题。"""
        config = self.config
        candidates = []
        for entry in entries:
            qid = str(entry.get("id") or "")
            if not qid or qid in seen_ids:
                continue
            question = self._bank.get_by_id(qid, str(entry.get("text") or ""))
            if question is None:
                continue
            if self._bank.matches(question, config["grade"], config["term"],
                                  chapter=config["chapters"]):
                candidates.append(question)
        return candidates

    def _pick_weighted_wrong(self, candidates):
        """错题内部仍按当前学科配比抽题。"""
        weighted = []
        for subject, weight in zip(SUBJECTS, self.config["weights"]):
            items = [q for q in candidates if q["subject"] == subject]
            if items and weight > 0:
                weighted.append((subject, weight, items))
        if not weighted:
            for subject in SUBJECTS:
                items = [q for q in candidates if q["subject"] == subject]
                if items:
                    weighted.append((subject, 1, items))
        roll = random.uniform(0, sum(item[1] for item in weighted))
        upto = 0
        selected = weighted[-1][2]
        for _subject, weight, items in weighted:
            upto += weight
            if roll <= upto:
                selected = items
                break
        return random.choice(selected)

    def _pick_mixed(self, seen_ids):
        """有可用错题时每题 50% 优先错题，否则抽新题；单侧失败自动兜底。"""
        seen_ids = set(seen_ids or ())
        with self._lock:
            entries = [dict(item) for item in self._wrong if isinstance(item, dict)]
        wrong_ids = {str(item.get("id") or "") for item in entries}
        wrong_ids.discard("")
        candidates = self._wrong_candidates(entries, seen_ids)
        if candidates and random.random() < 0.5:
            return self._pick_weighted_wrong(candidates)
        try:
            return self._bank.pick(
                self.config["grade"], self.config["term"], self.config["chapters"],
                self.config["weights"], seen_ids | wrong_ids)
        except Exception:
            if candidates:
                return self._pick_weighted_wrong(candidates)
            raise

    def _pick_sudoku_level(self):
        """固定难度，或按手机端配置的权重随机。"""
        if self.config.get("sudoku_level_mode") != "ratio":
            return self.config.get("sudoku_level") or "medium"
        ratios = self.config.get("sudoku_ratios") or {}
        weighted = []
        for level in sudoku.LEVELS:
            try:
                weight = max(0, int(ratios.get(level, 0)))
            except (TypeError, ValueError):
                weight = 0
            weighted.append((level, weight))
        total = sum(weight for _, weight in weighted)
        if total <= 0:
            return "medium"
        roll = random.randint(1, total)
        for level, weight in weighted:
            roll -= weight
            if roll <= 0:
                return level
        return "medium"

    def _new_session(self, manual=False):
        config = self.config
        if config["question_type"] == "sudoku":
            game = sudoku.SudokuGame(
                config["sudoku_size"], self._pick_sudoku_level(), 0)
            session = {
                "mode": "sudoku",
                "game": game,
                "counted": False,
                "solved": False,
                "started": time.time(),
                "manual": manual,
            }
            label = "%s %s" % (game.size_label(), game.level_label())
        else:
            mode = config["mode"]
            size = config["group_size"] if mode == "group" else 1
            questions = []
            seen_ids = set()
            for _ in range(size):
                question = self._pick_mixed(seen_ids)
                questions.append(question)
                seen_ids.add(question["id"])
            session = {
                "mode": mode,
                "questions": questions,
                "seen_ids": seen_ids,
                "idx": 0,
                "current": questions[0],
                "wrong_on_current": 0,
                "streak": 0,
                "correct": 0,
                "counted": False,
                "solved": False,
                "started": time.time(),
                "manual": manual,
                "target": config["streak"],
            }
            label = "%s，%d 题" % (mode, len(questions))
        self._session = session
        self._pending = None
        self._close_at = 0.0  # 取消上一轮"解锁成功"提示的自动关闭
        lock = config["lock_input"] and not config["practice"]
        if manual and not config["enabled"]:
            lock = False  # 未启用时的手动预览不锁键鼠
        if self._before_lock is not None and not self.window.visible:
            # 只有窗口从隐藏变显示时才发空格；换题/重开一组时窗口已可见，
            # 再发会变成"恢复播放"
            try:
                self._before_lock()
            except Exception:
                log.exception("弹题前暂停视频失败")
        if lock and not self.window.failed:
            self.locker.lock_forever()
            self._lock_held = True
        audio_mute.mute()   # 做题期间关掉系统声音（视频/游戏/音乐），答完恢复
        self._save_state()
        log.info("开始答题（%s，锁定=%s）", label, lock)
        if session["mode"] == "sudoku":
            self.window.show_sudoku(session["game"], self._progress_text(session),
                                    self._footer_text())
        else:
            self.window.show_question(session["current"], self._progress_text(session),
                                      self._footer_text())
        return session

    def _interval(self):
        """当前题型的出题间隔（秒）。数独可单独设置。"""
        if self.config.get("question_type") == "sudoku":
            return int(self.config.get("sudoku_interval") or 900)
        return int(self.config.get("interval") or 600)

    def _start_session(self, manual=False):
        if self._session:
            return False
        if not self._window_ready():
            log.warning("答题窗口不可用，跳过本次出题：%s",
                        self.window.failed if self.window else "")
            self._next_due = time.time() + 60
            return False
        if self.config["question_type"] != "sudoku" and self._bank is None:
            log.warning("题库不可用，跳过本次出题：%s", self._bank_error)
            self._next_due = time.time() + max(60, self._interval())
            return False
        try:
            self._new_session(manual=manual)
        except Exception as exc:
            log.exception("出题失败")
            self._bank_error = str(exc)
            self._next_due = time.time() + max(60, self._interval())
            return False
        return True

    def _progress_text(self, session):
        if session["mode"] == "sudoku":
            game = session["game"]
            return "数独 · %s · %s" % (
                game.size_label(), game.level_label())
        if session["mode"] == "single":
            return "单题模式 · 答对本题即可解锁"
        if session["mode"] == "streak":
            return "连续答对 %d/%d 题" % (session["streak"], session["target"])
        return "第 %d/%d 题 · 已答对 %d 题 · 通过线 %d%%" % (
            session["idx"] + 1, len(session["questions"]),
            session["correct"], self.config["pass_percent"])

    def _footer_text(self):
        if self.config["question_type"] == "sudoku":
            base = "鼠标点格子 + 数字键 · N 笔记 · Ctrl+Z 撤销"
            if self.config["practice"] or (not self.config["enabled"]):
                return "练习模式：不锁定键鼠 · " + base
            return base
        if self.config["practice"] or (not self.config["enabled"]):
            return "练习模式：不锁定键鼠 · 键盘 1-4 选择答案"
        return "键盘 1-4 选择答案 · 答错锁定该选项 · 连错 2 次换一题"

    def answer(self, index):
        """供窗口与 HTTP 调用，异步交给守护线程处理。"""
        try:
            index = int(index)
        except (TypeError, ValueError):
            return False
        if not 0 <= index <= 3:
            return False
        self._cmds.put(("answer", index))
        return True

    def _handle_answer(self, index):
        session = self._session
        if not session or session.get("solved") or session.get("mode") == "sudoku":
            return
        question = session["current"]
        if index == question["answer_index"]:
            session["solved"] = True
            if not session["counted"]:
                self._record_answer(True)
                session["counted"] = True
                if session["wrong_on_current"] == 0:
                    self._record_review_correct(question)
            session["streak"] += 1
            if session["mode"] == "group":
                session["correct"] += 1
            self._play_sound(True)
            self.window.correct(index, question["explain"])
            self._after_correct(session)
            return

        self._play_sound(False)
        self.window.wrong(index, question["explain"])
        if session["wrong_on_current"] == 0:
            session["streak"] = 0
            if not session["counted"]:
                self._record_answer(False)
                session["counted"] = True
                self._record_wrong(question)
        session["wrong_on_current"] += 1
        if session["wrong_on_current"] >= 2:
            self._pending = {"at": time.time() + 0.9, "action": "swap"}

    def _after_correct(self, session):
        mode = session["mode"]
        if mode == "single":
            self._finish(True)
        elif mode == "streak":
            if session["streak"] >= session["target"]:
                self._finish(True)
            else:
                self._pending = {"at": time.time() + 0.7, "action": "next"}
        else:
            session["idx"] += 1
            if session["idx"] >= len(session["questions"]):
                needed = (len(session["questions"]) * self.config["pass_percent"] + 99) // 100
                passed = session["correct"] >= needed
                if passed:
                    self._finish(True)
                elif self.config["practice"]:
                    self._finish(False, "本组答对 %d/%d，未达到 %d%%，练习结束" % (
                        session["correct"], len(session["questions"]),
                        self.config["pass_percent"]))
                else:
                    self.window.notice(
                        "本组未通过",
                        "答对 %d/%d，通过线 %d%%。即将重新开始一组。" % (
                            session["correct"], len(session["questions"]),
                            self.config["pass_percent"]),
                    )
                    self._pending = {"at": time.time() + 2.0, "action": "regroup"}
            else:
                self._pending = {"at": time.time() + 0.7, "action": "next"}

    def _advance_question(self):
        session = self._session
        if not session:
            return
        if session["mode"] == "group":
            # 组模式消费预抽题，不能重新抽取覆盖混合结果
            question = session["questions"][session["idx"]]
        else:
            try:
                question = self._pick_mixed(session["seen_ids"])
            except Exception:
                log.exception("换题失败")
                self._finish(True)
                return
        session["seen_ids"].add(question["id"])
        session["current"] = question
        session["wrong_on_current"] = 0
        session["counted"] = False
        session["solved"] = False
        self.window.show_question(question, self._progress_text(session), self._footer_text())

    def _swap_question(self):
        """连错 2 次：换一道题，但当前这一格已算作答错。"""
        session = self._session
        if not session:
            return
        try:
            question = self._pick_mixed(session["seen_ids"])
        except Exception:
            log.exception("换题失败")
            return
        session["seen_ids"].add(question["id"])
        session["current"] = question
        if session["mode"] == "group":
            session["questions"][session["idx"]] = question
        session["wrong_on_current"] = 0
        session["counted"] = False
        session["solved"] = False
        self.window.show_question(question, self._progress_text(session), self._footer_text())

    def _regroup(self):
        if not self._session:
            return
        keep_lock = self._lock_held
        try:
            self._new_session()
        except Exception:
            log.exception("重开一组失败")
            self._finish(True)
            return
        if keep_lock and not self._lock_held:
            self.locker.lock_forever()
            self._lock_held = True

    def _finish(self, ok, message=""):
        session = self._session
        self._session = None
        self._pending = None
        if session and ok and session["mode"] == "streak":
            self._stats["best_streak"] = max(self._stats["best_streak"], session["streak"])
        self._stats["last_unlock"] = time.time()
        self._save_stats()
        self._unlock()
        self._next_due = time.time() + self._interval() if self.config["enabled"] else 0
        self._save_state()
        if ok:
            title = "解锁成功"
            text = message or "答对啦，电脑已解锁。"
            text += "\n下次出题：%s 分钟后。" % max(1, self._interval() // 60)
            if not self.config["enabled"]:
                text = message or "练习完成。"
        else:
            title = "练习结束"
            text = message or "本轮练习结束。"
        self.window.notice(title, text)
        self._close_at = time.time() + (3.5 if ok else 4.0)

    def _abort(self, reason=""):
        if self._session:
            log.info("结束答题：%s", reason)
        self._session = None
        self._pending = None
        self._close_at = 0.0
        self._unlock()
        self.window.close()
        self._save_state()

    def _unlock(self):
        audio_mute.restore()
        if self._lock_held:
            try:
                self.locker.release()
            except Exception:
                log.exception("解除键鼠锁定失败")
            self._lock_held = False

    # ---------- 统计 / 错题 ----------
    @staticmethod
    def _format_elapsed(seconds):
        seconds = int(max(0, seconds))
        return "%02d:%02d" % (seconds // 60, seconds % 60)

    def _on_sudoku_solved(self, elapsed, hints):
        self._handle_sudoku_done(elapsed, hints)

    def _on_sudoku_sound(self, correct):
        if correct or not self.config["sound_enabled"]:
            return
        now = time.time()
        if now - self._last_conflict_sound < 1.0:
            return
        self._last_conflict_sound = now
        self._play_sound(False)

    def _handle_sudoku_done(self, elapsed, hints):
        session = self._session
        if not session or session.get("mode") != "sudoku" or session.get("solved"):
            return
        session["solved"] = True
        game = session["game"]
        stats = self._stats.get("sudoku")
        if not isinstance(stats, dict):
            stats = {"solved": 0, "best": {}}
        best = stats.get("best")
        if not isinstance(best, dict):
            best = {}
        key = "%dx%d-%s" % (game.size, game.size, game.level)
        seconds = int(max(0, elapsed))
        previous = best.get(key)
        if previous is None or seconds < int(previous):
            best[key] = seconds
        stats["solved"] = int(stats.get("solved") or 0) + 1
        stats["best"] = best
        self._stats["sudoku"] = stats
        self._save_stats()
        self._play_sound(True)
        self._finish(True, "数独完成，用时 %s。" % self._format_elapsed(elapsed))

    def _play_sound(self, correct):
        if not self.config["sound_enabled"]:
            return
        kind = "correct" if correct else "wrong"
        path = SOUND_FILES[kind]
        audio_mute.play_effect(
            path if os.path.exists(path) else "",
            "SystemAsterisk" if correct else "SystemHand",
            self.config["sound_volume"],
        )

    @staticmethod
    def _is_mp3(data):
        if len(data) < 4:
            return False
        if data[:3] == b"ID3":
            return True
        # MPEG 帧头同步字：11 位全 1
        return data[0] == 0xFF and (data[1] & 0xE0) == 0xE0

    def save_sound(self, kind, data, filename=""):
        """保存客户端上传的 MP3 音效，替换同类型的旧文件。"""
        kind = str(kind or "").strip().lower()
        if kind not in SOUND_FILES:
            raise ValueError("音效类型必须是 correct 或 wrong")
        if not data:
            raise ValueError("音频内容为空")
        if len(data) > MAX_SOUND_BYTES:
            raise ValueError("音效文件不能超过 2MB")
        if not self._is_mp3(data):
            raise ValueError("只支持 MP3 格式的音频")
        path = SOUND_FILES[kind]
        tmp = path + ".tmp"
        with self._lock:
            with open(tmp, "wb") as fp:
                fp.write(data)
            os.replace(tmp, path)
        log.info("已保存%s音效：%s（%.1f KB）", "答对" if kind == "correct" else "答错",
                 filename or os.path.basename(path), len(data) / 1024.0)
        return self.sound_status()

    def reset_sound(self, kind):
        kind = str(kind or "").strip().lower()
        if kind not in SOUND_FILES:
            raise ValueError("音效类型必须是 correct 或 wrong")
        with self._lock:
            try:
                os.remove(SOUND_FILES[kind])
            except FileNotFoundError:
                pass
        log.info("已恢复默认%s音效", "答对" if kind == "correct" else "答错")
        return self.sound_status()

    def preview_sound(self, kind):
        """试听：不受 sound_enabled 开关限制，按当前音量播放。"""
        kind = str(kind or "").strip().lower()
        if kind not in SOUND_FILES:
            raise ValueError("音效类型必须是 correct 或 wrong")
        path = SOUND_FILES[kind]
        audio_mute.play_effect(
            path if os.path.exists(path) else "",
            "SystemAsterisk" if kind == "correct" else "SystemHand",
            self.config["sound_volume"],
        )

    def sound_status(self):
        result = {}
        for kind, path in SOUND_FILES.items():
            try:
                size = os.path.getsize(path)
            except OSError:
                size = 0
            result[kind] = {"custom": size > 0, "size": size}
        result["volume"] = int(self.config["sound_volume"])
        return result

    def _record_answer(self, correct):
        self._stats["total"] += 1
        if correct:
            self._stats["correct"] += 1
        day = datetime.now().strftime("%Y-%m-%d")
        bucket = self._stats["days"].get(day) or {"total": 0, "correct": 0}
        bucket["total"] += 1
        if correct:
            bucket["correct"] += 1
        self._stats["days"][day] = bucket
        days = sorted(self._stats["days"])[-60:]
        self._stats["days"] = {d: self._stats["days"][d] for d in days}
        self._save_stats()

    def _record_review_correct(self, question):
        """错题在不同轮次首次作答正确两次后移出；新题答对不创建记录。"""
        qid = str(question["id"])
        with self._lock:
            for entry in self._wrong:
                if str(entry.get("id") or "") != qid:
                    continue
                streak = int(entry.get("review_streak") or 0) + 1
                if streak >= 2:
                    self._wrong.remove(entry)
                else:
                    entry["review_streak"] = streak
                _write_json(WRONG_PATH, self._wrong)
                return

    def _record_wrong(self, question):
        with self._lock:
            entry = None
            for item in self._wrong:
                if item.get("id") == question["id"]:
                    entry = item
                    break
            if entry is None:
                entry = {
                    "id": question["id"],
                    "grade": question["grade"],
                    "subject": question["subject"],
                    "text": question["text"],
                    "options": question["options"],
                    "answer_index": question["answer_index"],
                    "explain": question["explain"],
                    "count": 0,
                    "review_streak": 0,
                }
                self._wrong.insert(0, entry)
            entry["count"] = int(entry.get("count") or 0) + 1
            entry["review_streak"] = 0
            entry["last"] = datetime.now().strftime("%Y-%m-%d %H:%M")
            self._wrong = self._wrong[:MAX_WRONG]
            _write_json(WRONG_PATH, self._wrong)

    # ---------- 对外接口 ----------
    def set_config(self, data):
        if not isinstance(data, dict):
            return False, "请求体必须是 JSON 对象"
        merged = dict(self.config)
        for key in DEFAULT_CONFIG:
            if key in data:
                merged[key] = data[key]
        try:
            merged = self._normalize(merged)
        except (TypeError, ValueError) as exc:
            return False, "参数不合法：%s" % exc
        if data.get("new_pin") is not None and str(data.get("new_pin")).strip():
            new_pin = str(data.get("new_pin")).strip()
            if not (new_pin.isdigit() and 4 <= len(new_pin) <= 8):
                return False, "家长密码需为 4-8 位数字"
            if self.config["pin_hash"]:
                if not self.check_pin(data.get("pin")):
                    return False, "家长密码不正确"
            merged["pin_hash"] = _pin_hash(new_pin)
        with self._lock:
            before = self.config
            self.config = merged
            self._save_config()
            interval_changed = (before["interval"] != merged["interval"]
                                or before.get("sudoku_interval") != merged.get("sudoku_interval")
                                or before.get("question_type") != merged.get("question_type")
                                or before["mode"] != merged["mode"]
                                or before["schedule_enabled"] != merged["schedule_enabled"]
                                or before["windows"] != merged["windows"])
            if not merged["enabled"] and self._session:
                self._abort("守护已关闭")
            if merged["enabled"] and not before["enabled"]:
                self._next_due = time.time() + self._interval()
                self._save_state()
            elif interval_changed and not self._session:
                self._next_due = time.time() + self._interval()
                self._save_state()
        log.info("弹题配置已更新：enabled=%s interval=%s grade=%s mode=%s",
                 merged["enabled"], merged["interval"], merged["grade"], merged["mode"])
        if merged["schedule_enabled"] and merged["windows"] and not merged["enabled"]:
            log.warning("已设置生效时段但守护总开关未启用，时段内不会自动弹题")
        return True, ""

    def check_pin(self, pin):
        stored = str(self.config.get("pin_hash") or "")
        if not stored:
            return True
        if pin is None:
            return False
        return hmac.compare_digest(stored, _pin_hash(str(pin)))

    def pin_set(self):
        return bool(self.config.get("pin_hash"))

    def clear_pin(self, pin):
        if not self.check_pin(pin):
            return False, "家长密码不正确"
        with self._lock:
            self.config["pin_hash"] = ""
            self._save_config()
        return True, ""

    def set_pin(self, old_pin, new_pin):
        new_pin = str(new_pin or "").strip()
        if not (new_pin.isdigit() and 4 <= len(new_pin) <= 8):
            return False, "新密码需为 4-8 位数字"
        if self.pin_set() and not self.check_pin(old_pin):
            return False, "家长密码不正确"
        with self._lock:
            self.config["pin_hash"] = _pin_hash(new_pin)
            self._save_config()
        return True, ""

    def is_busy(self):
        """是否正在答题（定时提醒据此顺延，避免两个窗口叠加）。"""
        return self._session is not None

    def is_window_visible(self):
        """答题窗口是否正显示（提醒锁定据此临时放行本进程输入）。"""
        return bool(self.window.visible)

    def trigger_now(self):
        if self.config["question_type"] != "sudoku" and self._bank is None:
            return False, "题库不可用：%s" % self._bank_error
        if self._session:
            return False, "正在答题中"
        with self._gate:
            if self.blocked_by is not None and self.blocked_by():
                return False, "当前处于锁定状态，请稍后再出题"
            ok = self._start_session(manual=True)
        return (True, "") if ok else (False, "出题失败，请查看服务端日志")

    def skip(self, pin):
        if self.pin_set() and not self.check_pin(pin):
            return False, "家长密码不正确"
        if not self._session and not self._pending:
            self._next_due = time.time() + self._interval() if self.config["enabled"] else 0
            self._save_state()
            return True, "当前没有答题"
        self._abort("家长跳过")
        self._next_due = time.time() + self._interval() if self.config["enabled"] else 0
        self._save_state()
        return True, "已跳过本次答题"

    def status(self):
        now = time.time()
        with self._lock:
            session = self._session
            day = datetime.now().strftime("%Y-%m-%d")
            today = self._stats["days"].get(day) or {"total": 0, "correct": 0}
            state = "asking" if session else ("pending" if self.config["enabled"] else "off")
            remaining = 0
            if not session and self.config["enabled"] and self._next_due > 0:
                remaining = max(0, int(self._next_due - now))
            progress = self._progress_text(session) if session else ""
            current = None
            sudoku_info = None
            if session:
                if session["mode"] == "sudoku":
                    game = session["game"]
                    sudoku_info = {
                        "size": game.size,
                        "level": game.level,
                        "elapsed": int(game.elapsed()),
                        "mistakes": game.mistakes,
                        "finished": game.finished,
                    }
                else:
                    q = session["current"]
                    current = {
                        "id": q["id"], "text": q["text"], "options": q["options"],
                        "subject": q["subject"], "grade": q["grade"],
                        "progress": progress,
                    }
            config = {k: v for k, v in self.config.items() if k != "pin_hash"}
            return {
                "ok": True,
                "state": state,
                "enabled": self.config["enabled"],
                "next_due": int(self._next_due) if self._next_due else 0,
                "seconds_left": remaining,
                "progress": progress,
                "current": current,
                "sudoku": sudoku_info,
                "today": today,
                "stats": {
                    "total": self._stats["total"],
                    "correct": self._stats["correct"],
                    "best_streak": self._stats["best_streak"],
                    "last_unlock": int(self._stats["last_unlock"]),
                    "sudoku": self._stats.get("sudoku") or {"solved": 0, "best": {}},
                },
                "wrong_count": len(self._wrong),
                "pin_set": self.pin_set(),
                "foreground": self.foreground_status(),
                "sound": self.sound_status(),
                "config": config,
                "bank": self._bank.info(self.config["grade"], self.config["term"]) if self._bank else {},
                "bank_error": self._bank_error,
            }

    def stats_snapshot(self):
        with self._lock:
            days = []
            for day in sorted(self._stats["days"])[-14:]:
                bucket = self._stats["days"][day]
                days.append({
                    "date": day,
                    "total": bucket.get("total", 0),
                    "correct": bucket.get("correct", 0),
                })
            return {
                "ok": True,
                "total": self._stats["total"],
                "correct": self._stats["correct"],
                "best_streak": self._stats["best_streak"],
                "days": days,
                "wrong_count": len(self._wrong),
            }

    def wrong_list(self, limit=100):
        with self._lock:
            items = [dict(item) for item in self._wrong[:max(1, int(limit))]]
        return {"ok": True, "count": len(self._wrong), "items": items}

    def clear_wrong(self, pin):
        if self.pin_set() and not self.check_pin(pin):
            return False, "家长密码不正确"
        with self._lock:
            self._wrong = []
            _write_json(WRONG_PATH, self._wrong)
        return True, ""

    # ---------- 题库管理 ----------
    def units(self, grade=0, term="", subject=""):
        return {"ok": True, "items": self._bank.units(grade, term, subject)}

    def questions(self, grade=0, term="", subject="", chapter="", keyword="",
                  limit=50, offset=0):
        data = self._bank.list_questions(grade, term, subject, chapter,
                                         keyword, limit, offset)
        data["ok"] = True
        return data

    # ---------- 在线题库（坚果云 txt） ----------
    def _initial_online_sync(self):
        """本地还没有缓存时，启动后从坚果云拉一次。"""
        if self._bank is None or self._bank.online_text().strip():
            return
        self._pull_online()

    def _pull_online(self):
        try:
            text = online_bank.fetch_text()
        except Exception as exc:
            log.warning("拉取在线题库失败：%s", exc)
            return False, "拉取在线题库失败：%s" % exc
        online_bank.write_cache(self._bank.online_path, text)
        self._bank.reload()
        log.info("在线题库已更新：%d 题", len(self._bank.online_public()))
        return True, ""

    def online_bank(self, refresh=False):
        if self._bank is None:
            return False, "题库不可用：%s" % self._bank_error, None
        message = ""
        if refresh:
            ok, message = self._pull_online()
            if not ok:
                return False, message, None
        items = self._bank.online_public()
        return True, message, {
            "items": items,
            "errors": self._bank.online_errors(),
            "total": len(items),
            "text": self._bank.online_text(),
        }

    def _push_online(self, items):
        text = online_bank.serialize(items)
        try:
            online_bank.push_text(text)
        except Exception as exc:
            log.warning("上传在线题库失败：%s", exc)
            return False, "保存到坚果云失败：%s" % exc
        online_bank.write_cache(self._bank.online_path, text)
        self._bank.reload()
        log.info("在线题库已保存：%d 题", len(items))
        return True, ""

    def save_online_item(self, payload):
        if self._bank is None:
            return False, "题库不可用：%s" % self._bank_error
        try:
            item = online_bank.normalize_item(payload)
        except ValueError as exc:
            return False, str(exc)
        try:
            index = int(payload.get("index", -1))
        except (TypeError, ValueError):
            index = -1
        items = self._bank.online_items_raw()
        if 0 <= index < len(items):
            items[index] = item
        else:
            items.append(item)
            index = len(items) - 1
        ok, message = self._push_online(items)
        return (True, index) if ok else (False, message)

    def _push_online_text(self, text):
        """把整份文本原样回传坚果云（保留用户自己写的注释与排版）。"""
        if not text.endswith("\n"):
            text += "\n"
        try:
            online_bank.push_text(text)
        except Exception as exc:
            log.warning("上传在线题库失败：%s", exc)
            return False, "保存到坚果云失败：%s" % exc
        online_bank.write_cache(self._bank.online_path, text)
        self._bank.reload()
        log.info("在线题库已保存：%d 题", len(self._bank.online_public()))
        return True, ""

    def save_online_text(self, text, append=False):
        """整份保存或批量追加在线题库文本，保存前逐行校验格式。"""
        if self._bank is None:
            return False, {"error": "题库不可用：%s" % self._bank_error, "errors": []}
        text = str(text or "").replace("\r\n", "\n").replace("\r", "\n")
        items, errors = online_bank.parse(text)
        if errors:
            first = errors[0]
            return False, {
                "error": "第 %d 行：%s" % (first["line"], first["error"]),
                "errors": errors,
            }
        if not items:
            return False, {"error": "没有解析到题目（空行和 # 注释会被忽略）", "errors": []}
        if append:
            existing = self._bank.online_text().rstrip("\n")
            text = (existing + "\n" if existing else "") + text.strip("\n") + "\n"
            items, errors = online_bank.parse(text)
            if errors:
                return False, {"error": "与现有题库合并后格式错误", "errors": errors}
        ok, message = self._push_online_text(text)
        if not ok:
            return False, {"error": message, "errors": []}
        return True, {"total": len(items), "errors": []}

    def delete_online_item(self, index):
        if self._bank is None:
            return False, "题库不可用：%s" % self._bank_error
        try:
            index = int(index)
        except (TypeError, ValueError):
            return False, "题目编号不合法"
        items = self._bank.online_items_raw()
        if not 0 <= index < len(items):
            return False, "题目不存在，请刷新后重试"
        items.pop(index)
        return self._push_online(items)

    def add_question(self, payload):
        try:
            qid = self._bank.add_question(payload)
        except ValueError as exc:
            return False, str(exc)
        except Exception:
            log.exception("新增题目失败")
            return False, "新增题目失败"
        return True, qid

    def delete_question(self, qid, source=""):
        try:
            self._bank.delete_question(qid, source)
        except ValueError as exc:
            return False, str(exc)
        except Exception:
            log.exception("删除题目失败")
            return False, "删除题目失败"
        return True, ""
