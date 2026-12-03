"""在线题库：坚果云 WebDAV 上的 txt 题库文件。

格式（UTF-8，一行一题，竖线分隔 12 列，# 开头为注释）：

    年级|学期|学科|单元|知识点|题目|选项A|选项B|选项C|选项D|正确答案|解析

正确答案可写 A/B/C/D 或 1/2/3/4，解析可留空。下载后缓存到本地，
断网也能出题；手机端修改后整份 txt 回传坚果云。
"""

import base64
import logging
import os
import urllib.request

from updater import WEBDAV_URL, WEBDAV_USER, WEBDAV_PASSWORD

log = logging.getLogger("tts")

REMOTE_DIR = "TtsServer"
REMOTE_NAME = "online_bank.txt"
SUBJECTS = ("数学", "语文", "英语")
TERMS = ("上", "下")

HEADER = """# TTS 在线题库（坚果云）
# 一行一题，用竖线 | 分隔 12 列；以 # 开头的行是注释，会被忽略
# 列：年级|学期|学科|单元|知识点|题目|A|B|C|D|正确答案|解析
# 年级填 1-6；学期填 上 或 下；学科填 数学/语文/英语
# 正确答案可写 A/B/C/D 或 1/2/3/4；解析可以留空
# 示例见下方，按同样格式继续添加即可
"""


def remote_url():
    return "%s/%s/%s" % (WEBDAV_URL.rstrip("/"), REMOTE_DIR, REMOTE_NAME)


def _auth_headers():
    token = base64.b64encode(
        ("%s:%s" % (WEBDAV_USER, WEBDAV_PASSWORD)).encode("utf-8")).decode("ascii")
    return {"Authorization": "Basic " + token, "User-Agent": "TtsServer/bank"}


def fetch_text(timeout=30):
    """从坚果云下载题库文本。"""
    request = urllib.request.Request(remote_url(), headers=_auth_headers())
    with urllib.request.urlopen(request, timeout=timeout) as response:
        return response.read().decode("utf-8-sig")


def push_text(text, timeout=30):
    """把题库文本上传到坚果云（覆盖）。"""
    request = urllib.request.Request(
        remote_url(), data=text.encode("utf-8"), method="PUT",
        headers=_auth_headers())
    with urllib.request.urlopen(request, timeout=timeout) as response:
        return response.status


def read_cache(path):
    try:
        with open(path, "r", encoding="utf-8-sig") as fp:
            return fp.read()
    except FileNotFoundError:
        return ""
    except Exception:
        log.exception("读取在线题库缓存失败：%s", path)
        return ""


def write_cache(path, text):
    try:
        tmp = path + ".tmp"
        with open(tmp, "w", encoding="utf-8", newline="\n") as fp:
            fp.write(text)
        os.replace(tmp, path)
        return True
    except Exception:
        log.exception("写入在线题库缓存失败：%s", path)
        return False


def _clean(value):
    """去掉会破坏格式的字符。"""
    return str(value or "").replace("\r", " ").replace("\n", " ").replace("|", "／").strip()


def parse(text):
    """解析题库文本，返回 (题目列表, 错误列表)。

    题目：{grade, term, subject, chapter, topic, text, options[4],
           answer_index, explain, line}
    """
    items, errors = [], []
    for lineno, raw in enumerate(str(text or "").splitlines(), 1):
        line = raw.strip().lstrip("\ufeff")
        if not line or line.startswith("#"):
            continue
        parts = [part.strip() for part in line.split("|")]
        if len(parts) != 12:
            errors.append({
                "line": lineno,
                "error": "应为 12 列，当前 %d 列（字段内的竖线请改成 ／）" % len(parts),
            })
            continue
        grade_text, term, subject, chapter, topic, text_q, *rest = parts
        options = rest[:4]
        answer_text, explain = rest[4], rest[5]
        try:
            grade = int(grade_text)
        except ValueError:
            errors.append({"line": lineno, "error": "年级不是数字：%s" % grade_text})
            continue
        if not 1 <= grade <= 6:
            errors.append({"line": lineno, "error": "年级必须是 1-6"})
            continue
        if term not in TERMS:
            errors.append({"line": lineno, "error": "学期必须是 上 或 下"})
            continue
        if subject not in SUBJECTS:
            errors.append({"line": lineno, "error": "学科必须是 数学/语文/英语"})
            continue
        if not text_q:
            errors.append({"line": lineno, "error": "题目内容为空"})
            continue
        if any(not option for option in options):
            errors.append({"line": lineno, "error": "四个选项不能为空"})
            continue
        answer = _parse_answer(answer_text)
        if answer is None:
            errors.append({"line": lineno, "error": "正确答案必须是 A-D 或 1-4"})
            continue
        items.append({
            "grade": grade, "term": term, "subject": subject,
            "chapter": chapter, "topic": topic, "text": text_q,
            "options": options, "answer_index": answer,
            "explain": explain, "line": lineno,
        })
    return items, errors


def _parse_answer(text):
    text = str(text or "").strip().upper()
    if text in ("A", "B", "C", "D"):
        return "ABCD".index(text)
    if text in ("1", "2", "3", "4"):
        return int(text) - 1
    return None


def _answer_letter(index):
    index = int(index or 0)
    return "ABCD"[index] if 0 <= index <= 3 else "A"


def serialize(items):
    lines = [HEADER.rstrip("\n")]
    for item in items:
        options = list(item.get("options") or ["", "", "", ""])
        options += [""] * (4 - len(options))
        lines.append("|".join([
            str(int(item.get("grade") or 0)),
            _clean(item.get("term")),
            _clean(item.get("subject")),
            _clean(item.get("chapter")),
            _clean(item.get("topic")),
            _clean(item.get("text")),
            *(_clean(option) for option in options[:4]),
            _answer_letter(item.get("answer_index")),
            _clean(item.get("explain")),
        ]))
    return "\n".join(lines) + "\n"


def normalize_item(payload):
    """校验并补全手机端提交的一道题，返回 dict（异常信息用 ValueError 抛）。"""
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
    text = _clean(payload.get("text"))
    if not text:
        raise ValueError("题目内容不能为空")
    options = payload.get("options") or []
    if len(options) != 4:
        raise ValueError("需要 4 个选项")
    options = [_clean(option) for option in options]
    if any(not option for option in options):
        raise ValueError("选项不能为空")
    try:
        answer = int(payload.get("answer_index"))
    except (TypeError, ValueError):
        raise ValueError("正确答案不合法")
    if not 0 <= answer <= 3:
        raise ValueError("正确答案必须是 1-4")
    return {
        "grade": grade, "term": term, "subject": subject,
        "chapter": _clean(payload.get("chapter"))[:80],
        "topic": _clean(payload.get("topic"))[:80],
        "text": text, "options": options, "answer_index": answer,
        "explain": _clean(payload.get("explain"))[:500],
    }
