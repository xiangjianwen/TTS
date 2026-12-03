# TTS 远程播报系统 · 软件设计方案（可复用版）

> 本文档把本项目历次开发需求整理成一份可直接复用的设计方案。
> 后续要做同类"内网/远程控制 + 语音播报"工具时，按章节照抄结构、替换业务即可。
> 最后更新：2026-11-17　当前版本：3.0.1

---

## 1. 项目定位

一套运行在 Windows 电脑上的**常驻托盘服务端**，配合 Android / Windows 客户端，实现：

| 能力 | 说明 |
| --- | --- |
| 远程语音播报 | 手机发文字，电脑用系统 TTS 播报并弹窗提示 |
| 远程桌面 | 手机看电脑屏幕、触控模拟鼠标（左键/右键/拖动）、发键盘指令 |
| 文件互传 | 手机上传文件到电脑、从电脑下载文件、浏览任意目录 |
| 远程命令 | 受控执行 cmd / PowerShell 命令并回传输出 |
| 定时提醒 | 客户端设定时间，服务端到点弹窗；可设置"倒计时锁定"，期间锁定电脑键鼠 |
| 自动更新 | 服务端从坚果云 WebDAV 拉新版本，自动替换并重启，失败自动回滚 |

设计目标：**单文件部署、零依赖运行、断网可用（ZeroTier/内网）、不打断用户操作**。

---

## 2. 需求演进（历史需求清单）

复用时可直接把这张表当作需求模板。

| 阶段 | 需求 | 落地要点 |
| --- | --- | --- |
| v1 | 文字转语音播报 | HTTP + JSON，SAPI 异步播报，播报队列 |
| v1 | 弹窗提示不自动关闭 | tkinter 独立线程 + 队列传参，用户手动关闭 |
| v1 | 服务端无窗口常驻 | PyInstaller `--noconsole` + pystray 托盘 |
| v1 | 隐藏托盘图标选项 | 配置 `show_tray_icon`，再启动时提示恢复 |
| v1 | 客户端地址历史 | SharedPreferences 存最近地址，下拉可选 |
| v1 | 输入法遮挡发送按钮 | 文本输入置顶 + 滚动容器 + `adjustResize` |
| v1 | 双向文件传输 | multipart 上传、流式下载、保存到手机 Download |
| v1 | 全盘文件浏览 | 服务端目录列表接口，客户端仿文件管理器 UI |
| v1 | 手机 4G 访问 | ZeroTier 组网（Magisk 模块），去掉备用地址方案 |
| v2 | 远程桌面（类向日葵） | 屏幕 JPEG 流 + SendInput 注入 + 触控映射 |
| v2 | 与 v1 合并为单进程 | 一个 `TtsServer.exe:8765` 同时提供全部接口 |
| v2 | 触控：点击左键、长按右键 | 12dp 移动阈值、500ms 长按、震动反馈 |
| v2 | 定时弹窗提醒 | 服务端 ReminderManager + JSON 持久化 + 1s tick |
| v2 | 服务端自动更新 | 坚果云 WebDAV + 版本比对 + sha256 + 脚本替换重启 |
| v2 | 倒计时锁定键鼠 | 弹窗倒计时 + 低级键盘/鼠标钩子 |
| v2 | 配置安全 | 坚果云账号内置进 exe，config.json 不存明文 |
| v3 | 到点弹题守护（参考 PoHW，MIT） | 内置 9544 题 SQLite 题库，全屏四选一，答对才解锁 |
| v3 | 锁定键鼠但允许答题窗口 | 低级钩子放行"前台窗口属于本进程"的输入，否则题目窗口自己也点不动 |
| v3 | 多种答题模式 | 单题 / 连续答对 N 题 / 每组 N 题按通过率 |
| v3 | 家长控制 | 家长密码（SHA-256）关闭守护、跳过本次；错题本 + 答题统计 |
| v3 | 生效时段 / 练习模式 | `HH:MM-HH:MM` 多段（支持跨夜）；练习模式只弹题不锁键鼠 |
| v3.0.1 | 按学期出题 | 题库按 `term`（上/下）筛选，避免上学期弹出下学期未学内容；客户端可选全部/上/下 |
| v3.0.2 | 按单元出题 + 手机题库管理 | 抽题支持 `chapter` 单元过滤；双题库（内置只读 + 用户可写），手机端可筛选/新增/删除题目 |
| v3.0.3 | 生效时段联动总开关 | 手机端保存时若填了生效时段但未开「启用守护」，自动打开总开关；服务端对「只设时段未启用」写警告日志 |
| v3.0.4 | 定时提醒与弹题互斥 | 答题期间到点的提醒顺延到答完再弹；提醒倒计时锁定期间不自动出题，手动出题返回「定时提醒倒计时中」 |
| v3.0.5 | 答题静音 | 弹题出现时静音系统声音（视频/游戏/音乐/TTS 全部静音），答完自动恢复静音前状态；ctypes 直接调 Core Audio，无额外依赖 |
| v3.1.0 | 在线题库 + 多单元 | 题库改为「内置 + 自定义 + 坚果云在线 txt」三来源加权抽题；单元支持多选（`chapters`）；手机端可新增/编辑/删除在线题目并同步坚果云；出题间隔改为 1~30 分钟步长 1 分钟 |
| v3.1.1 | 题库批量导入 + 全文编辑 | 手机端「批量添加」一次粘贴多行题目追加到坚果云；「编辑 txt」直接改整份题库文件；保存前逐行校验（12 列/年级/学期/学科/选项/答案），有错误定位到行且不覆盖云端 |
| v3.1.3 | 远程点击真修复 | 根因是 `/rc/input` 在 HTTP 工作线程里调用 `SendInput`，普通后台线程没有用户消息队列，按键/点击注入返回 0（指针移动和滚轮不受影响）。在注入前先 `PeekMessage` 建立消息队列后，实测后台线程注入的点击能被窗口收到 |
| v3.1.4 | 远程桌面双指缩放 | `RemoteActivity` 改用 `ImageView.ScaleType.MATRIX` 维护缩放矩阵；两指捏合缩放（1×~5×）+ 平移，缩放后单指拖动改为平移画面，回到 1× 时单指拖动恢复为远程鼠标拖拽；`mapPoint` 按当前矩阵反算桌面坐标，缩放后点击仍命中正确位置 |
| v3.1.5 | 远程桌面全屏 | 进入远程桌面后默认隐藏工具栏与状态信息，画面铺满屏幕并延伸到刘海区域；仅保留右上角悬浮按钮，需要时点开展开工具栏，点“隐藏”恢复全屏 |
| v3.1.6 | 提醒锁定时机修复 | 定时提醒改为**先装好键鼠钩子再弹窗**（`InputLocker` 用 `Event` 等钩子就绪后才返回，实测约 1ms），彻底消除弹窗后 1~2 秒内可关闭窗口的间隙；提醒锁定的 `InputLocker(allow_own=False)` 不再放行本进程窗口输入，弹窗即使获得焦点也点不动「关闭」 |
| v3.1.7 | 每组题数上限放宽 | group 模式每组题数上限由 10 题放宽到 20 题（`group_size` 1~20）；服务端 `_clamp` 上限调整，手机端输入框 `maxLength=2` 本身支持两位数，无需改动 |
| v3.1.8 | 客户端主动更新服务端 | 手机端"测试连接"下新增「立即更新服务端」按钮：依次调用已有的 `POST /update/check`（检查+下载，超时 120s）与 `POST /update/apply`（安装重启），无需等待被动轮询；按钮下方显示当前/远端版本与结果 |
| v3.1.9 | 更新可靠性加固 | 更新脚本等旧进程超时后强制结束再替换，杜绝留下无 `TtsServer.exe` 的中间态（连不上+自启失效的根因）；成功后自动删除 `TtsServer.old.exe`/`.tmp` 并刷新开机自启注册表；新增 `heal_after_update()` 启动自愈：自启路径不一致则重写，当前 exe 不旧于残留包则清理 new/old（实测启动后旧备份被自动清除） |
| v3.2.0 | 连续答对题数上限放宽 | streak 模式"连续答对几题"上限由 10 放宽到 20（`streak` 1~20），服务端 `_clamp` 上限调整；手机端输入框 `maxLength=2` 本身支持两位数，无需改动 |
| v3.2.1 | 推送更新失败根治 | 实测复现：旧 exe 改名 old 成功、但 `Move-Item new → exe` 连续 120 次"对路径的访问被拒绝"，目录失去 `TtsServer.exe`，服务停止、自启失效。根因是新下载的 exe 被安全软件以"可读但禁止重命名/删除"锁定，Move 需要 delete 权限而 Copy 只需读权限。更新脚本替换/备份/回滚全部改用 `Copy-Item`，`Remove-Item new` 失败则由启动自愈清理；桌面实例实测完整推送更新成功 |
| v3.2.2 | 弹窗暂停视频 + 倒计时答题窗口可操作 | 提醒倒计时、补触发、重启恢复、出题前调用 `rc_control.pause_foreground_media()`：前台是浏览器（按窗口标题识别，排除 VS Code/Trae 等同类名编辑器）或常见播放器时发空格暂停视频；`InputLocker` 新增 `allow_own_when` 动态放行，答题窗口显示期间临时放行本进程输入，窗口隐藏后立即恢复全锁（实测 0/1/0 命中） |
| v3.2.3 | 托盘版接线修复 | 根因：exe 入口是 `tray_server.py`，它自己 new 了 `ReminderManager` / `QuizGuard`，`tts_server.main()` 里的 `blocked_by`、`set_quiz_busy`、`before_lock`、`allow_own_when` 全部是对源码运行生效、对托盘版无效。现已把互斥 gate、答题状态、暂停视频钩子接到托盘版；暂停视频对未识别的窗口改用系统多媒体暂停键兜底 |
| v3.2.4 | 答题时收起倒计时弹窗 | 倒计时弹窗与答题窗口都是置顶全屏，弹窗会盖住题目中部，表现为"点不动"。`_tick` 每秒检查答题窗口可见性：可见即 `withdraw` 弹窗，答完按剩余时间重新弹出并继续锁定 |
| v3.1.2 | 手机直连坚果云 + 远程点击修复 | 手机端在线题库改题/批量添加/全文编辑全部直连坚果云 WebDAV，不再依赖电脑端服务端在线；服务端在线时自动回同步本地缓存；单题编辑/删除按行修改，保留手写注释。修复远程桌面「鼠标能移动但点击/滚轮/键盘无效」：`INPUT` 结构里的 `ULONG_PTR` 由 4 字节改为指针宽度（64 位为 8 字节），`SendInput` 的 `cbSize` 变为 40 后调用成功 |

---

## 3. 总体架构

```
┌──────────────┐        HTTP/JSON + X-Token        ┌───────────────────────────┐
│ Android 客户端 │ ────────────────────────────────► │  TtsServer.exe (端口 8765) │
│ (Kotlin)      │ ◄──────── JPEG / 文件流 ───────── │  ├ 托盘 TrayApp            │
└──────────────┘                                   │  ├ SpeechEngine (SAPI)     │
┌──────────────┐                                   │  ├ PopupManager (tkinter)  │
│ Win10 客户端   │ ────────────────────────────────► │  ├ ReminderManager         │
│ (桌面)        │                                   │  ├ QuizGuard (弹题守护)     │
└──────────────┘                                   │  ├ InputLocker (钩子)      │
                                                   │  ├ rc_control (远控)       │
                                                   │  └ Updater (WebDAV)        │
                                                   └───────────────────────────┘
                                                     内置 quiz.db（9544 题）
```

- **传输**：纯 HTTP/1.1，无 WebSocket；远控画面用轮询 `GET /rc/screen` 取 JPEG。
- **鉴权**：`X-Token` 请求头，兼容 `?token=` 查询参数（方便浏览器/`<img>` 直接访问）。
- **线程模型**：`ThreadingHTTPServer` 每请求一线程；耗时任务（截图、下载、更新）内部加锁。
- **目录约定**：打包后 `BASE_DIR` 必须取 `sys.executable` 所在目录，否则配置/日志会写进 PyInstaller 临时解包目录。

---

## 4. 服务端设计

### 4.1 运行形态

| 项 | 方案 |
| --- | --- |
| 进程 | `pythonw` / 打包 exe，无控制台窗口 |
| 单实例 | 命名互斥体 `TtsServerTrayIcon`，已存在则退出 |
| 托盘 | pystray 动态菜单：状态、地址选择/复制、弹窗开关、开机启动、隐藏托盘、远程命令、日志、更新、退出 |
| 开机启动 | 写 `HKCU\Software\Microsoft\Windows\CurrentVersion\Run` |
| 地址发现 | `GetAdaptersAddresses` 枚举网卡 IPv4，按 Tailscale/内网优先排序 |
| 日志 | `RotatingFileHandler`（2MB × 3），打包版写 `BASE_DIR/logs/server.log` |

### 4.2 HTTP 接口一览

统一返回 JSON（文件流除外），失败返回对应状态码 + `{"ok": false, "error": "..."}`。

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/health` | 存活探测，返回 `{ok, service, version}` |
| GET | `/status` | 语音引擎状态、队列长度、当前音色 |
| GET | `/voices` | 可用 SAPI 音色列表 |
| POST | `/speak` | 播报文字，body：`text/voice/rate/volume/popup` |
| POST | `/speak-audio` | 合成音频返回（客户端本地播放） |
| POST | `/stop` / `/clear` | 停止播报 / 清空队列 |
| POST | `/upload` | multipart 上传 |
| GET | `/browse` | 目录列表（文件管理器） |
| GET | `/files` | 文件列表（兼容旧接口） |
| GET | `/download` | 流式下载（支持 Range 更好） |
| POST | `/exec` | 执行命令，body：`command/shell/timeout` |
| GET | `/rc/info` | 分辨率、缩放、屏幕数量 |
| GET | `/rc/screen` | 屏幕 JPEG（`quality/width` 可调） |
| POST | `/rc/input` | 鼠标事件：`move/click/scroll/drag` |
| POST | `/rc/text` | 键盘输入文本 |
| POST | `/rc/key` | 组合键 / 功能键 |
| GET | `/reminders` | 提醒列表 |
| POST | `/reminder/add` | 新增提醒，body：`text/hour/minute/repeat/date/lock_seconds` |
| POST | `/reminder/toggle` | 启停提醒 |
| POST | `/reminder/delete` | 删除提醒 |
| GET | `/quiz/config` | 弹题配置 + 题库信息 |
| POST | `/quiz/config` | 保存弹题配置（关闭守护需家长密码） |
| GET | `/quiz/status` | 守护状态、下次倒计时、当前题目（不含答案）、今日正确率 |
| POST | `/quiz/now` | 立即出题（未启用时为不锁键鼠的预览） |
| POST | `/quiz/answer` | 提交选项 `{index:0-3}`（家长可用手机远程作答） |
| POST | `/quiz/skip` | 家长密码跳过本次 |
| POST | `/quiz/pin` | 设置/清除家长密码 |
| GET | `/quiz/stats` | 答题统计（累计、近 14 天、最佳连对） |
| GET | `/quiz/wrong` | 错题本 |
| POST | `/quiz/wrong/clear` | 清空错题本（需家长密码） |
| GET | `/quiz/units` | 单元列表，参数 `grade/term/subject`，返回 `[{chapter, count}]` 按题数降序 |
| GET | `/quiz/questions` | 题库浏览，参数 `grade/term/subject/chapter/q/limit/offset`，在线题 → 自定义题 → 内置题，返回 `{total, items}` |
| POST | `/quiz/custom/add` | 新增自定义题，body：`grade/term/subject/chapter/topic/text/options/answer_index/explain` |
| POST | `/quiz/custom/delete` | 删除题目，body：`{id, source}`；内置题只写删除标记，不改原库 |
| GET | `/bank/online` | 在线题库列表（含 `line` 行号、`errors` 格式错误），`refresh=1` 时先从坚果云拉取；返回 `{items, errors, total, text}`。v3.1.2 起手机端只用于同步缓存与排查 |
| POST | `/bank/online/item/save` | 新增/修改在线题，body：`grade/term/subject/chapter/topic/text/options/answer_index/explain`，修改时带 `index`；保存后整份 txt 回传坚果云 |
| POST | `/bank/online/item/delete` | 删除在线题，body：`{index}`；同样回传坚果云 |
| POST | `/bank/online/text/save` | 保存整份/追加文本，body：`{text, append}`；先逐行校验，错误返回 400 + `errors:[{line,error}]`，校验通过才写入坚果云（append 时保留原注释与排版） |
| GET | `/update/status` | 更新器状态 |
| POST | `/update/check` | 检查（可带下载），body：`download=true` |
| POST | `/update/apply` | 安装并重启 |

### 4.3 语音引擎

- 使用 `SAPI.SpVoice` + `SVSFlagsAsync | SVSFPurgeBeforeSpeak`。
- 每条播报在独立线程 `pythoncom.CoInitialize()`，避免 COM 跨线程报错。
- 队列 + 串行消费，支持 `/stop`（Purge）与 `/clear`。
- 播报同时可触发弹窗（`show_popup` 配置开关）。

### 4.4 弹窗模块（PopupManager）

线程模型：**tkinter 只能在主线程操作**，因此：

```
业务线程 --show(text,title,countdown)--> queue.Queue --100ms pump--> Tk 主循环
```

- 窗口属性：置顶、居中、暗色、字号 34、可换行；点击「关闭」仅 `withdraw()`。
- **不自动关闭**：满足"弹窗必须用户确认"的需求。
- **倒计时**：`show(text, title, countdown=秒)` 时每 100ms 刷新 `倒计时 mm:ss`，到 0 恢复原文。
- 复用要点：所有 UI 更新都通过队列 + `root.after` 泵，绝不在业务线程碰 Tk 对象。

### 4.5 定时提醒（ReminderManager）

数据模型（`reminders.json`，列表）：

```json
{
  "id": "e0686e5324",
  "text": "开会",
  "hour": 9, "minute": 30,
  "repeat": "daily",            // daily | once
  "date": "2026-11-13",         // repeat=once 时有效
  "lock_seconds": 300,          // 0 表示不锁定
  "enabled": true,
  "last_fired": "2026-11-13 09:30"
}
```

- 后台线程 1s tick，比较 `hour/minute`；`last_fired` 去重，保证同一分钟只触发一次。
- `once` 触发后自动置 `enabled=false`。
- 触发动作：`popup.show(text, "定时提醒", countdown=lock_seconds)` + `locker.lock_for(lock_seconds)`。
- **锁定状态持久化**（`lock_state.json`）：触发时写入 `{until: 时间戳, text, total}`，倒计时结束或已过期时删除；服务端启动时读取，若 `now < until` 则按剩余秒数重新弹窗并续锁，因此重启/断电后倒计时不会中断。文件用 `utf-8-sig` 读取以兼容带 BOM 的手工编辑。
- **宽限期补触发**：服务端启动时（`_catch_up`）检查当天已过点但未触发的提醒，若距计划时间不超过 `REMINDER_GRACE_SECONDS`（默认 1800s），立即补弹窗；锁定剩余时长 = `计划时间 + lock_seconds - 当前时间`，即补锁到原定结束时刻，而不是重新锁满。补触发同样写入 `last_fired`，once 类型随即停用，避免重复。
- **远程解锁**：`POST /reminder/unlock` → `ReminderManager.release_lock()`，把 `InputLocker._until` 置 0（线程退出并卸载钩子）、清除 `lock_state.json`、隐藏弹窗，返回提前释放的秒数。客户端在提醒区提供「解除锁定」按钮（带二次确认）。

### 4.6 输入锁定（InputLocker）

- 采用**低级钩子**：`SetWindowsHookExW(WH_KEYBOARD_LL=13)`、`(WH_MOUSE_LL=14)`，回调直接 `return 1` 吞掉事件。
- 钩子回调依赖安装线程的消息循环，因此锁线程必须持续 `PeekMessage` 泵消息（间隔 20ms）。
- `ctypes` 必须显式声明 `argtypes/restype`（HHOOK、HMODULE 是 64 位句柄，默认 `c_int` 会被截断导致安装失败）。
- `lock_for(秒)` 可重入：多次调用取"最晚结束时间"，不会重复开线程。
- 结束/异常统一 `UnhookWindowsHookEx`；进程退出钩子随之失效，不会把系统永久锁死。
- 限制：`Ctrl+Alt+Del`、UAC 安全桌面无法屏蔽（系统级限制，需在文档中告知用户）。

### 4.7 远程桌面（rc_control）

| 模块 | 实现 |
| --- | --- |
| 截屏 | `PIL.ImageGrab`，按 `rc_max_width` 缩放，JPEG `rc_jpeg_quality` |
| 限帧 | `rc_fps_limit` 控制两次采集的最小间隔 |
| 鼠标 | `SendInput` 注入 `MOUSEEVENTF_*`，坐标按屏幕缩放换算 |
| 键盘 | `SendInput` 注入 `KEYBDINPUT`，含 Unicode 文本输入 |
| 组合键 | 客户端发 `ctrl+shift+esc` 这类字符串，服务端解析按下/抬起 |

客户端触控映射（Android `RemoteActivity`）：

- 单指移动 > 12dp → 拖动（`drag`）
- 抬起时未超阈值且时长 < 500ms → 左键单击
- 按住 ≥ 500ms → 震动 + 右键单击
- 双指滚动 → 滚轮

### 4.8 文件传输与浏览

- 上传：multipart 写 `upload_dir`（默认 `BASE_DIR/uploads`），限制 `max_file_mb`。
- 浏览：`/browse?path=` 返回 `{name,is_dir,size,mtime}`，配合 `file_root` 限制根目录（`*` 表示整盘）。
- 下载：流式读取，设置 `Content-Disposition` 文件名（中文需 RFC 5987 `filename*`）。
- 安全：所有路径 `realpath` 后必须位于 `file_root` 之下，防止 `..` 穿越。

### 4.9 自动更新（Updater）

**远端结构（坚果云 WebDAV）**

```
TtsServer/
├── TtsServer.exe      # 新版本可执行文件
└── version.json       # {"version":"2.1.9","file":"TtsServer.exe","sha256":"...","size":60490439,"notes":"..."}
```

**流程**

```
启动 20s 后首次检查 → 之后每 update_check_interval(默认 1800s) 检查
  ↓ GET version.json
语义比较版本号（逐段取数字比较）→ 无更新则结束
  ↓ GET TtsServer.exe → 写 TtsServer.new.exe → sha256 校验
  ↓ auto_install=true 时 apply()
生成 update.ps1（UTF-8 with BOM！）→ 隐藏 PowerShell 启动
  ↓ 旧进程 os._exit(0)
脚本：等旧进程退出 → 备份 TtsServer.exe → TtsServer.old.exe
     → 新文件改名 TtsServer.exe → WMI 启动 → 轮询 8765 端口
     → 60s 内未监听则重试一次 → 仍失败则回滚旧版本并重启
```

**关键实现细节**

| 坑 | 对策 |
| --- | --- |
| PS 5.1 按 GBK 解析无 BOM 的 UTF-8 脚本 → 语法错误 | 脚本内容纯 ASCII，`encoding="utf-8-sig"` 写入 |
| `DETACHED_PROCESS` + `-WindowStyle Hidden` 启动脚本无效 | 用 `CREATE_NO_WINDOW \| CREATE_NEW_PROCESS_GROUP`，stdout/stderr 重定向到 `update.log` |
| 隐藏会话里 `Start-Process` 拉起 onefile exe 偶发卡死 | 改用 WMI `Win32_Process.Create`（脱离会话，已验证稳定），失败再回退 `Start-Process` |
| 新版本启动失败导致服务长时间不可用 | 端口探测 + 二次重试 + 自动回滚 `TtsServer.old.exe` |
| 明文账号存在 config.json | 账号内置在 `updater.py` 常量里，启动时清理配置中的 `*_webdav_*` 键 |

**发布脚本 `publish_update.py`**：读 `tts_server.py` 的 `VERSION` → 计算 sha256 → `MKCOL` 目录（幂等）→ `PUT` exe 与 version.json（约 60MB / 8s）。

### 4.10 配置项（config.json）

| 键 | 默认 | 说明 |
| --- | --- | --- |
| host / port | 0.0.0.0 / 8765 | 监听地址 |
| token | - | 访问令牌 |
| voice / rate / volume | 空 / 0 / 100 | 语音参数 |
| max_text_length | 5000 | 单条播报上限 |
| show_popup / show_tray_icon | true / true | 弹窗、托盘显示 |
| enable_exec / exec_timeout / exec_output_limit | true / 60 / 20000 | 远程命令 |
| upload_dir / file_root / max_file_mb | "" / "" / 50 | 文件功能 |
| rc_enabled / rc_jpeg_quality / rc_max_width / rc_fps_limit | true / 60 / 1600 / 15 | 远控 |
| update_enabled / update_auto_install | - | 更新开关 |
| update_remote_dir / update_check_interval | TtsServer / 1800 | 更新位置与频率 |

> 敏感项（坚果云地址/账号/密码）不落配置文件，写在 `updater.py` 常量中。

### 4.11 弹题守护（QuizGuard，v3 新增）

参考开源项目 PoHW（Android TV 答题守护，MIT）的核心交互移植到 Windows 桌面。

**模块划分（`server/quiz_guard.py`）**

| 类 | 职责 |
| --- | --- |
| `QuizBank` | 双题库：只读内置 `quiz.db`（`file:...?mode=ro`）+ 可写用户库 `quiz_user.db`；按年级/学期/单元/学科配比抽题，支持浏览与增删 |
| `QuizWindow` | 独立线程运行 tkinter，全屏置顶、四选一、键盘 1-4 与鼠标点击 |
| `QuizGuard` | 守护主线程：调度、判题、锁定/解锁、统计、错题本、HTTP 回调 |

**题库**：PoHW `app/assets/quiz.db`，9,544 题（1-6 年级数学/语文/英语；1-2 年级与 6 年级无英语，抽题时自动跳过空学科）。打包进 exe，运行时从 `sys._MEIPASS` 读取。题库带 `term` 字段（`上` 5073 题 / `下` 4471 题）与 `chapter` 单元字段，抽题时按配置的学期/单元过滤，默认上学期。
> 题库版权不随 MIT 代码授权，个人自用可以；对外分发需自行确认授权。

**三来源题库**：内置库始终只读（`mode=ro`）；用户新增的题目写入 exe 同目录的 `quiz_user.db`（`custom_questions` 表，ID 前缀 `custom:`，避免与内置 ID 冲突）；在线题来自坚果云 txt（ID 前缀 `online:<序号>`）。删除内置题只写 `deleted_questions` 标记表，不改动原库；删除自定义题直接删行。`reload()` 统一重算计数：内置计数减去已删标记，再合并自定义与在线题计数，抽题与单元列表都走这套计数。

**在线题库（v3.1.0）**：以坚果云 WebDAV 上的 `TtsServer/online_bank.txt` 为源，服务端启动时若本地没有缓存会先拉一次；每次抽题都用本地缓存 `online_bank.txt`（断网可用）。txt 为 UTF-8、一行一题、竖线分隔 12 列，`#` 开头为注释：

```
年级|学期|学科|单元|知识点|题目|选项A|选项B|选项C|选项D|正确答案|解析
3|上|数学|万以内的加法和减法|三位数加法|356+287=？|643|533|643 余|633|A|个位 6+7=13，进 1
```

- 年级 1-6；学期 `上`/`下`；学科 `数学`/`语文`/`英语`；正确答案可写 `A-D` 或 `1-4`。
- 必须正好 12 列；解析可留空；字段内不能出现 `|`（写成全角 `／`）。
- 格式错误的行不会中断加载，会通过 `GET /bank/online` 的 `errors` 返回（含行号），手机端提示。
- 手机端直连坚果云 WebDAV（v3.1.2）：「批量添加」把粘贴的多行文本追加到文件末尾；「编辑 txt」直接改整份文件；单题编辑/删除按行号替换或删除，保留手写注释。保存前都在手机上逐行校验，有错误定位到行且不写入云端。
- 坚果云账号内置在 App（`OnlineBankStore`），因此手机不需要电脑端服务端在线；服务端在线时，题库页会自动调用 `/bank/online?refresh=1` 把云端最新内容同步到它的本地缓存。
- 服务端的 `/bank/online/item/save|delete`、`/bank/online/text/save` 接口保留，供 PC 或调试工具使用，手机端已不再调用。

**抽题**：先按 `(grade, term, subject, chapters)` 计数，学科权重默认 `[5,3,2]`（数/语/英），再按内置/自定义/在线题数比例决定来源，`ORDER BY id LIMIT 1 OFFSET abs(random()) % count`；换题时排除刚才出现过的题目 ID。`term` 为空、`chapters` 为空表示不过滤；`chapters` 可多选，服务端以 `chapter IN (...)` 过滤。单元列表由 `units()` 聚合，题数降序。

**题库管理（v3.1.2）**：手机端「题库管理」页可按年级/学期/学科/单元/关键词筛选，分页浏览（默认 150 条）。列表按在线 → 自定义 → 内置排序并标注来源；在线题带「编辑」按钮，可改题目/选项/答案/单元/知识点/解析；底部「批量添加」粘贴多行题目、多行一起校验后追加，「编辑 txt」直接编辑整份题库文件，保存前逐行校验并定位错误行，校验不通过不会覆盖云端。在线题的查看、编辑、删除、批量添加、全文编辑全部直连坚果云 WebDAV，电脑端服务端不在线也能改题；服务端在线时自动回同步缓存。删除内置题仍只写标记。主界面单元改为多选按钮（不选 = 全部单元），出题间隔 1~30 分钟、步长 1 分钟。

**判题规则**
- 答错：该选项变红并禁用（可继续选其他项），显示解析。
- 同一题连错 2 次：自动换一道同年级新题，当前题已计入错题。
- 单题模式答对即解锁；连续模式需连续答对 N 题（答错清零）；按组模式每组 N 题，通过线 `ceil(N * pass%/100)`，未通过自动重开一组。

**配置（`quiz.json`）**

| 键 | 默认 | 说明 |
| --- | --- | --- |
| enabled | false | 总开关 |
| interval | 600 | 答对后再次出题的间隔（秒，15-86400；手机端提供 1~30 分钟、步长 1 分钟） |
| grade | 3 | 1-6；0 表示不限年级 |
| term | "上" | `""` 全部学期 / `"上"` 上学期 / `"下"` 下学期 |
| chapters | [] | 单元名列表，可多选；空表示全部单元（由 `/quiz/units` 提供候选） |
| chapter | "" | 兼容旧配置：仅选一个单元时写入该单元名，否则为空 |
| weights | [5,3,2] | 数学/语文/英语抽题配比 |
| mode | single | single / streak / group |
| streak / group_size / pass_percent | 3 / 5 / 60 | 连续题数 / 每组题数 / 通过率 |
| lock_input | true | 答题时锁定键鼠 |
| practice | false | 练习模式：不锁定，答错也放行 |
| schedule_enabled / windows | false / [] | 生效时段，如 `["08:00-12:00","14:00-18:00"]`，支持跨夜，空表示全天 |
| pin_hash | "" | 家长密码 SHA-256；未设置时不需要密码 |

**运行数据**：`quiz_state.json`（下次出题时间、退出时是否在答题）、`quiz_stats.json`（累计/今日/最佳连对）、`quiz_wrong.json`（错题本，按题目 ID 去重，最多 300 条）。

**锁定**：答题开始时 `InputLocker.lock_forever()`，答对/跳过/关闭守护时 `release()`。钩子回调判断 `GetForegroundWindow` 的进程 PID：等于本进程则 `CallNextHookEx` 放行，否则吞掉事件——这样题目窗口的键盘/鼠标可用，其他程序全部锁死。`Ctrl+Alt+Del` 无法屏蔽（系统限制）。

**时段与重启**：`_tick` 每 250ms 检查；离开生效时段且正在答题时中止并解锁。启动时若上次正在答题，立即重新出题（重新抽题，避免记住答案）。

**家长控制**：关闭守护（`enabled=false`）、跳过本次、清空错题本需要家长密码；`POST /quiz/answer` 走 token 鉴权，家长可在手机上直接替孩子作答解锁。未启用时点「立即出题」只做不锁键鼠的预览。

**与定时提醒互斥（v3.0.4）**：定时提醒和弹题守护共用一把 `activity_gate` 锁，避免两个全屏窗口叠在一起、倒计时锁定让题目点不了：
- 答题期间到点的提醒不弹，记入 `_deferred`，答完（或家长跳过）后立即补弹，标题显示「定时提醒（答题后顺延）」
- 提醒倒计时锁定期间不出题（`is_locking()`），自动出题推迟到解锁后；手动「立即出题」返回「定时提醒倒计时中，请稍后再出题」
- 两个方向都保留原有的锁行为：答题锁、提醒倒计时锁互不覆盖

**窗口显示（截断修复）**：全屏题目窗口在 150% 缩放的 1920×1080 屏幕上，固定的 `wraplength=1100` 会超过实际可用宽度，导致题目文字右侧被裁掉。改为绑定窗口 `<Configure>` 事件，在 `_fit_width()` 中按 `winfo_width()` 动态设置：题目 `width-180`、选项 `width-250`、反馈 `width-180`，并在 `_show()` 全屏后 50ms/300ms 各校正一次。长题目（100+ 字）实测自动换行 3 行，右侧无截断，选项不再被裁切。

---

## 5. 客户端设计

### 5.1 Android（Kotlin，单 Activity + RemoteActivity）

页面自上而下：

1. **服务器地址**：输入框 + 历史记录下拉（SharedPreferences，去重、最多 10 条）+ 连接状态。
2. **播报文字**：多行输入置顶（避免输入法遮挡），发送 / 停止。
3. **文件**：上传（系统文件选择）、下载、服务端目录浏览（仿文件管理器，可进入上级）。
4. **远程命令**：命令输入 + shell 选择 + 输出展示。
5. **定时提醒**：时间选择、单次/每天、锁定时长（分钟）、提醒列表（点击启停 / 长按删除）。
6. **远程桌面**：进入 `RemoteActivity` 全屏画面 + 触控映射。
7. **弹题守护（v3）**：启停、间隔（1~30 分钟，步长 1 分钟）/年级/学期/单元（多选，不选=全部）/模式、连续题数/每组题数/通过率、学科配比、锁键鼠/练习模式、生效时段、家长密码设置、保存配置/立即出题/跳过本次/刷新；状态行实时显示"正在答题 / 下次倒计时 / 今日正确率 / 是否已设密码"。
8. **题库管理（v3.1.1，`QuestionBankActivity` + `OnlineBankEditorActivity`）**：从弹题守护区「题库管理」按钮进入，按年级/学期/学科/单元筛选 + 关键词搜索，列表按在线 → 自定义 → 内置展示题干/知识点/答案/来源；在线题可「编辑」；底部「批量添加」粘贴多行题目追加，「编辑 txt」直接编辑整份题库文件，保存前逐行校验并定位错误行，「刷新」从坚果云重新拉取；删除在线题会从 txt 移除，删除内置题提示"仅从出题中移除"。

实现要点：
- `adjustResize` + 输入区置顶，彻底解决键盘遮挡按钮。
- 所有网络请求走统一 `ApiClient`（OkHttp + 超时 + token 头）。
- 远控画面用 `ImageView` 轮询刷新，注意复用 Bitmap 防内存抖动。

### 5.2 Win10 客户端

- 托盘 + 单窗口：地址、文字、发送；保留 v1 交互习惯。
- 与 Android 共用同一套 HTTP 接口。

---

## 6. 关键流程时序

### 6.1 播报

```
客户端 POST /speak → 校验 token/长度 → SpeechEngine 入队
→ 后台线程 SAPI 异步播报 → （可选）PopupManager 弹窗 → 客户端收到 {ok, queue}
```

### 6.2 定时提醒 + 倒计时锁定

```
ReminderManager.tick(1s) → 命中且未触发 → 标记 last_fired
→ popup.show(text, countdown=N) → InputLocker.lock_for(N)
→ 弹窗每秒刷新倒计时 / 钩子吞掉键鼠事件 → N 秒后 Unhook，恢复操作
```

### 6.3 自动更新

见 4.9 流程；升级窗口通常 10~20 秒，期间 8765 不可用，客户端重试即可。

---

## 7. 构建与发布

### 7.1 服务端

```bash
cd server
# 改 tts_server.py 里的 VERSION
python -m PyInstaller --noconfirm TtsServer.spec     # 产出 dist/TtsServer.exe
python publish_update.py --notes "本次改动"            # 上传坚果云，各机器自动升级
```

`TtsServer.spec` 需包含隐藏导入：`PIL.ImageDraw`、`PIL.ImageGrab`、`PIL.Image`、`rc_control`、`updater`、`quiz_guard`，并把题库打进包：`datas = [('quiz.db', '.')]`（运行时从 `sys._MEIPASS` 读取）。

### 7.2 Android

```bash
cd android-client
set JAVA_HOME=C:\Program Files\Java\jdk-17.0.2
gradlew.bat assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

---

## 8. 已知约束与踩坑汇总

| 问题 | 结论 / 对策 |
| --- | --- |
| 打包后配置丢 | `BASE_DIR` 用 `sys.executable` 目录 |
| 手机 4G 连不上 | ZeroTier 组网；Magisk 模块解决安卓端；不要做公网端口映射 |
| PowerShell 中文乱码/语法错 | 脚本纯 ASCII + BOM |
| 隐藏进程拉起 exe 卡死 | WMI `Win32_Process.Create` |
| tkinter 跨线程崩溃 | 队列 + `root.after` 单线程泵 |
| 低级钩子安装失败 | `ctypes` 声明 `restype/argtypes`，并保持消息泵 |
| 弹窗锁死后无法关闭 | 锁定时长上限 3600s，倒计时结束自动解锁 |
| 中文文件名下载乱码 | `Content-Disposition: filename*=UTF-8''...` |
| 重启后内存态丢失（如锁定倒计时） | 关键状态落盘（`lock_state.json`），启动时按"结束时间戳"续期 |
| 手工编辑的 JSON 带 BOM 读不出来 | 一律用 `encoding="utf-8-sig"` 读取 |
| 打包体积过大（60MB） | 音频播放改用系统 MCI（`mciSendStringW`），去掉 PyAV/FFmpeg、numpy、sounddevice；spec 里 `excludes` + 过滤 `PIL._avif`、pywin32 无用扩展 → 14.5MB |
| 剔除 av 视频编码 DLL 后 `import av` 报缺模块 | avcodec 的导入表硬依赖 x264/x265/aom/dav1d/vpx，不能单独裁剪，只能整体去掉 |
| 安卓编译 `compileDebugJavaWithJavac` 报 StackOverflowError | 改用 JDK 17.0.2（`JAVA_HOME=C:\Program Files\Java\jdk-17.0.2`），17.0.8 下会触发 |
| 大文件上传占内存 | 分块读写，限制 `max_file_mb` |
| POST 接口忽略 body 后 keep-alive 请求错位（报 `Unsupported method ('{}GET')`） | 不需要请求体的 POST（`/stop`、`/quiz/now`、`/reminder/unlock` 等）也要 `_drain_body()` 读完 Content-Length |
| 手机轮询断开时日志刷 `ConnectionResetError` traceback | 覆盖 `ThreadingHTTPServer.handle_error`，忽略 ConnectionReset/BrokenPipe |
| 答题窗口点不动 | 低级钩子必须放行"前台窗口 PID == 本进程"的事件（`CallNextHookEx`），否则自己的窗口也被吞 |
| 1-2 年级没有英语题，按权重抽题抽空 | 先按 `grade+subject` 计数，权重为 0 或无题的学科自动跳过；全无题时回退到有题学科 |
| 未启用守护时点「立即出题」窗口一闪就被关闭 | 手动预览会话加 `manual` 标记，`_tick` 在 `enabled=false` 时不中止手动会话，且不锁键鼠 |
| 打包版读不到题库 | `quiz.db` 必须写进 spec 的 `datas`，frozen 时从 `sys._MEIPASS` 取；源码运行取脚本目录 |
| 打开远程桌面闪退（`findViewById(R.id.ivScreen)` NPE） | 增量构建的 APK 里 `R.id` 与布局资源不匹配，`clean` 后重新 `assembleDebug` 即恢复；发布前用新 APK 在模拟器实测 |
| 全屏题目文字右侧被截断 | `wraplength` 写死 1100 在 150% 缩放屏（1920×1080 逻辑 1536）下超过可用宽度；改为 `<Configure>` 事件里按 `winfo_width()` 动态计算。截图排查时 PowerShell 进程需 `SetProcessDPIAware()`，否则只截到左上 1536×864 导致误判"仍被截断" |
| 内置 `quiz.db` 不能直接增删题 | 只读打开（`mode=ro`）+ 独立 `quiz_user.db`；删除内置题写 `deleted_questions` 标记，抽题时 `id NOT IN (...)` 排除 |
| 模拟器输入测试时输入框残留旧地址（拼成 `876510.0.2.2:8765`） | 测试前 `adb shell pm clear com.tts.client`，或先清空输入框再输入 |
| 两个 tkinter 实例（弹窗 + 答题窗）各自线程运行 | Windows 的 Tcl 是 threaded 版本，各自 `Tk()` + 独立 mainloop 可行；退出阶段可能报 `Tcl_AsyncDelete`，服务端退出用 `os._exit` 规避 |

---

## 9. 复用到新项目的步骤

1. 抽掉业务层（`SpeechEngine` / `rc_control`），保留 `TtsRequestHandler` 的鉴权、路由、JSON 响应模板。
2. 保留 `PopupManager` + `InputLocker` + `ReminderManager` 组合，可直接做"强制提醒/限时锁屏"类工具。
3. 保留 `Updater` + `publish_update.py`，可给任何单 exe 桌面程序加"WebDAV 自动更新 + 回滚"。
4. 客户端复用 `ApiClient` + 地址历史 + 文件浏览三个模块即可快速起一个配套 App。
