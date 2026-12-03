# -*- coding: utf-8 -*-
"""把 dist/TtsServer.exe 发布到 webdav_secret.json 配置的 WebDAV，供各机器上的服务端自动更新。

用法（在 server 目录执行）：
    python publish_update.py                      # 版本号取 tts_server.py 里的 VERSION
    python publish_update.py --version 2.1.1 --notes "修复定时提醒"

发布内容：
    TtsServer/version.json
    TtsServer/TtsServer.exe
"""

import argparse
import base64
import hashlib
import json
import os
import re
import sys
import time
import urllib.error
import urllib.request
from urllib.parse import quote

import updater

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
EXE_PATH = os.path.join(BASE_DIR, "dist", "TtsServer.exe")


def load_config():
    with open(os.path.join(BASE_DIR, "config.json"), "r", encoding="utf-8") as fp:
        return json.load(fp)


def read_version():
    with open(os.path.join(BASE_DIR, "tts_server.py"), "r", encoding="utf-8") as fp:
        match = re.search(r'^VERSION\s*=\s*"([^"]+)"', fp.read(), re.M)
    return match.group(1) if match else "0.0.0"


def settings(cfg):
    url, user, password, secret_dir = updater.load_webdav()
    remote_dir = str(cfg.get("update_remote_dir") or secret_dir or "TtsServer").strip().strip("/")
    return url.rstrip("/"), user, password, remote_dir


def send(url, data=None, method=None, user="", password="", timeout=600):
    headers = {"User-Agent": "TtsServer/publisher"}
    if user:
        token = base64.b64encode(("%s:%s" % (user, password)).encode("utf-8")).decode("ascii")
        headers["Authorization"] = "Basic " + token
    if data is not None:
        headers["Content-Length"] = str(len(data))
    request = urllib.request.Request(url, data=data, headers=headers, method=method)
    with urllib.request.urlopen(request, timeout=timeout) as response:
        return response.status, response.read()


def main():
    parser = argparse.ArgumentParser(description="发布服务端更新到 WebDAV")
    parser.add_argument("--version", default="", help="版本号，默认读取 tts_server.py 的 VERSION")
    parser.add_argument("--notes", default="", help="更新说明")
    parser.add_argument("--file", default=EXE_PATH, help="要上传的 exe（默认 dist/TtsServer.exe）")
    args = parser.parse_args()

    version = args.version or read_version()
    exe_path = os.path.abspath(args.file)
    if not os.path.exists(exe_path):
        raise SystemExit("找不到 exe：%s" % exe_path)
    with open(exe_path, "rb") as fp:
        data = fp.read()

    cfg = load_config()
    url, user, password, remote_dir = settings(cfg)
    remote_base = url + "/" + quote(remote_dir)
    exe_url = remote_base + "/TtsServer.exe"
    meta_url = remote_base + "/version.json"

    print("版本：%s" % version)
    print("文件：%s（%d 字节）" % (exe_path, len(data)))

    try:
        status, _ = send(remote_base, method="MKCOL", user=user, password=password, timeout=30)
        print("创建目录：HTTP %s" % status)
    except urllib.error.HTTPError as exc:
        # 405 已存在 / 301 已存在（带斜杠）/ 409 父目录问题
        print("创建目录：HTTP %s（已存在则忽略）" % exc.code)

    started = time.time()
    status, _ = send(exe_url, data=data, method="PUT", user=user, password=password, timeout=1800)
    print("上传 exe：HTTP %s，用时 %.1fs" % (status, time.time() - started))

    meta = {
        "version": version,
        "file": remote_dir + "/TtsServer.exe",
        "sha256": hashlib.sha256(data).hexdigest(),
        "size": len(data),
        "notes": args.notes,
        "published_at": time.strftime("%Y-%m-%d %H:%M:%S"),
    }
    body = json.dumps(meta, ensure_ascii=False, indent=2).encode("utf-8")
    status, _ = send(meta_url, data=body, method="PUT", user=user, password=password, timeout=60)
    print("上传 version.json：HTTP %s" % status)
    print("发布完成：%s" % meta_url)


if __name__ == "__main__":
    sys.exit(main())
