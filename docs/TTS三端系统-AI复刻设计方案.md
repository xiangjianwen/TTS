# TTS 三端系统设计方案（AI 复刻版）

- 文档版本：2026-11-28
- 对应产物版本：
  - 电视服务端 OneTV：`1.9.11`（versionCode 93）
  - 电脑服务端 TtsServer：`3.4.3`
  - 手机客户端 TtsClient：`3.3.5`（versionCode 335）
- 目标：让 AI 或新开发者仅凭本文档即可复刻出功能等价的三端系统，并知道每个文件、接口、数据格式和构建发布方式。

---

## 1. 系统总览

### 1.1 角色

| 角色 | 运行环境 | 职责 |
| --- | --- | --- |
| 手机客户端 | Android 手机 | 远程控制、文字播报、语音输入、定时提醒/休息时段设置、弹题配置、题库管理、远程桌面、远程命令 |
| 电视服务端 | Android TV / 电视盒子 | 接收手机指令，本地 TTS 播报、弹题守护、定时提醒与休息时段、在线题库同步、ADB/Shell 能力、ZeroTier 组网 |
| 电脑服务端 | Windows 10/11 | 同电视服务端的能力子集/超集（Windows SAPI 播报、键鼠锁定、远程桌面、文件传输、自动更新） |
| 云端 | WebDAV（Teracloud / 坚果云） | 电脑服务端更新包、在线题库 txt |

### 1.2 拓扑

```
手机客户端 ──HTTP/JSON(:8765)──> 电视服务端（Android）
     │                              │
     │                              ├─ assets/quiz.db 内置题库
     │                              └─ ZeroTier 虚拟网（远程访问）
     │
     └────────HTTP/JSON(:8765)──> 电脑服务端（Windows）
                                    │
                                    ├─ 本地 SAPI 语音 / tkinter 弹窗 / 键鼠钩子
                                    ├─ quiz.db + quiz_user.db
                                    └─ WebDAV 自动更新（version.json + TtsServer.exe）
```

### 1.3 设计原则

1. **协议统一**：电视与电脑使用同一套 HTTP+JSON 接口，手机端无需区分平台；平台不支持的接口返回 `501`，客户端据此降级。
2. **服务端权威**：定时提醒、休息时段、弹题调度、题库与统计全部在服务端计算和持久化，手机端只做配置与展示。
3. **故障可恢复**：提醒/休息锁定写入 `lock_state.json`，进程重启后按剩余时间恢复；电脑更新失败可回滚旧 exe。
4. **隐蔽常驻**：电视端以系统服务/开机自启方式常驻；电脑端可用 pythonw/托盘/开机启动脚本常驻。

---

## 2. 统一协议约定

### 2.1 基础

- 传输：HTTP/1.1，JSON UTF-8。
- 默认端口：`8765`（电视端与电脑端一致）。
- 地址示例：`http://192.168.1.5:8765`、`http://10.147.x.x:8765`（ZeroTier）。
- 鉴权：请求头 `X-Token: <token>`；也接受查询参数 `?token=<token>`。
- 默认 token：`change-me`（部署时务必修改）。
- 时间：
  - 日期 `YYYY-MM-DD`；
  - 时刻 `HH:mm`；
  - 服务端时间展示 `yyyy-MM-dd HH:mm`；
  - 锁定/剩余时间使用秒。

### 2.2 响应约定

```json
{ "ok": true, ... }
{ "ok": false, "error": "说明" }
```

| 状态码 | 含义 |
| --- | --- |
| 200 | 成功 |
| 400 | 参数错误 |
| 401 | token 无效 |
| 403 | 密码/权限错误 |
| 404 | 未知接口或对象不存在 |
| 405 | 方法不允许 |
| 413 | 内容超限 |
| 501 | 当前平台不支持该接口 |
| 500 | 服务端异常 |

### 2.3 平台能力矩阵

| 能力 | 电视端 | 电脑端 |
| --- | --- | --- |
| TTS 播报 `/speak`、`/speak-audio` | 支持（Android TTS） | 支持（Windows SAPI） |
| 文件传输 `/upload`、`/browse`、`/files`、`/download` | 不支持（501） | 支持 |
| 远程桌面 `/rc/*` | 不支持（501） | 支持 |
| 远程命令 | `/shell`（电视本机执行） | `/exec`（Windows 执行）；`/shell` 不提供 |
| ADB 管理 | `/adb/status`、`/adb/restart` | 不支持 |
| 定时提醒、休息时段 | 支持 | 支持 |
| 弹题守护 | 支持 | 支持 |
| 在线题库 | 支持（WebDAV 拉取） | 支持（WebDAV 拉取） |
| 自动更新 | APK 侧独立更新 | `/update/*` + WebDAV |
| 键鼠/遥控锁定 | 全屏 Activity 接管 | Win32 键盘鼠标钩子 |

---

## 3. 数据模型与持久化

### 3.1 定时提醒 `reminders.json`（数组）

```json
{
  "id": "a1b2c3d4e5",
  "text": "该喝水了",
  "hour": 21,
  "minute": 30,
  "repeat": "once",
  "date": "2026-11-28",
  "lock_seconds": 300,
  "enabled": true,
  "last_fired": "2026-11-28 21:30"
}
```

规则：

- `repeat`：`once` 触发后自动 `enabled=false`；`daily` 每天同一时刻触发。
- `last_fired` 防止同一分钟重复触发。
- 服务端启动时对 30 分钟宽限期内未触发的提醒补触发（按计划结束时间计算剩余锁定）。
- `lock_seconds` 范围 `0..3600`，`0` 表示只弹窗不锁定。

### 3.2 休息时段 `rest.json`（对象）

```json
{
  "enabled": true,
  "text": "现在是休息时间，请让眼睛休息一下。",
  "days": [1, 2, 3, 4, 5],
  "windows": [
    { "start": "09:00", "end": "12:00" },
    { "start": "14:00", "end": "17:30" },
    { "start": "22:00", "end": "06:00" }
  ]
}
```

规则：

- `days`：ISO 星期，`1=周一 … 7=周日`；空数组表示每天。
- `windows`：`start < end` 表示当天时段；`end < start` 表示跨零点到次日；`start == end` 视为无效并忽略。
- 文案全局一份，所有时段共用；空文案回退默认文案。
- 进入时段：全屏弹窗 + 锁输入，直到时段结束；时段结束自动关闭并解锁。
- 休息期间允许答题；答题窗口显示时收起休息弹窗，答完若仍在时段内自动恢复并继续锁到结束。
- 提前结束：`/reminder/unlock` 在休息进行中记录 `releasedUntil = 当前时段结束时间`，本时段内不再弹窗。

### 3.3 锁定恢复 `lock_state.json`（对象）

```json
{
  "until": 1790000000.0,
  "text": "现在是休息时间……",
  "total": 3600,
  "kind": "rest",
  "title": "休息时间"
}
```

- `kind`：`legacy`（普通提醒）或 `rest`（休息时段）。
- 电视端使用毫秒时间戳，电脑端使用秒时间戳。
- 进程启动时恢复：只剩 `remain` 秒，重新弹窗并锁定；若已过期则删除。

### 3.4 弹题配置 `quiz.json`（两端字段一致）

```json
{
  "enabled": false,
  "interval": 600,
  "grade": 3,
  "term": "上",
  "chapter": "",
  "chapters": [],
  "weights": [5, 3, 2],
  "mode": "single",
  "streak": 3,
  "group_size": 5,
  "pass_percent": 60,
  "lock_input": false,
  "practice": false,
  "schedule_enabled": false,
  "windows": ["08:00-12:00"],
  "app_filter_enabled": false,
  "app_rules": [],
  "sound_enabled": true,
  "sound_volume": 100,
  "hdmi_pause": true,
  "question_type": "bank",
  "sudoku_size": 9,
  "sudoku_level": "medium",
  "sudoku_hints": 3,
  "sudoku_interval": 900,
  "pin_hash": ""
}
```

- `mode`：`single`（单题）/ `streak`（连续答对 N 题）/ `group`（每组 N 题）。
- `question_type`：`bank`（题库）/ `sudoku`（数独）。
- `pin_hash`：家长密码哈希，禁止下发到客户端（`/quiz/config` 返回时移除）。
- `windows`：时刻字符串 `HH:mm-HH:mm`，支持跨零点。

### 3.5 统计与错题

- `quiz_stats.json`：`total / correct / streak / best_streak / last_unlock / days{日期:{total,correct}} / sudoku{solved,best{...}}`。
- `quiz_wrong.json`：错题数组，含题目快照与答错次数。
- 电脑端另有 `quiz.db`（内置题库，SQLite）、`quiz_user.db`（用户题库/删除标记）、`online_bank.txt`（在线题库缓存）。

### 3.6 各端持久化位置

| 数据 | 电视端 | 电脑端 |
| --- | --- | --- |
| 提醒 | `filesDir/reminders.json` | `BASE_DIR/reminders.json` |
| 休息 | `filesDir/rest.json` | `BASE_DIR/rest.json` |
| 锁定恢复 | `filesDir/reminder_lock.json` | `BASE_DIR/lock_state.json` |
| 弹题配置 | `filesDir/quiz.json` | `BASE_DIR/quiz.json` |
| 统计/错题 | `filesDir/quiz_stats.json`、`quiz_wrong.json` | 同名文件 |
| 题库 | `filesDir/quiz.db`（首次从 assets 拷贝） | `quiz.db`、`quiz_user.db` |
| 服务设置 | `SharedPreferences("server_settings")`：`port`、`token`、`engine`、`rate`、`volume` | `config.json` |

---

## 4. 核心状态机

### 4.1 通用"锁定"状态

```
IDLE ──普通提醒到点 / 进入休息时段──> LOCKED
LOCKED ──倒计时结束 / 时段结束 / 提前结束──> IDLE
LOCKED ──答题窗口出现──> LOCKED_HIDDEN（弹窗收起，输入按平台放行）
LOCKED_HIDDEN ──答题结束且仍在锁定窗口内──> LOCKED（弹窗恢复并重新锁定）
```

要点：

- 电视端 `activeKind` 区分 `legacy` 与 `rest`；`blocksQuiz()` 只在 `legacy` 时返回真。
- 电脑端答题不因普通提醒锁定而被阻止（既有行为），休息时段同样允许答题。

### 4.2 休息时段判定（核心算法）

对当前时间 `now` 遍历所有窗口：

```
minute = now.hour * 60 + now.minute
for window in windows:
    start, end = parse(window.start), parse(window.end)
    if start == end: continue
    if start < end:                      # 当天时段
        if day_allowed(now) and start <= minute < end:
            return 当天 end 时间戳
    else:                                # 跨零点
        if day_allowed(now) and minute >= start:
            return 次日 end 时间戳
        if minute < end and day_allowed(now - 1 天):
            return 当天 end 时间戳
return None
```

`day_allowed(d)`：`days` 为空返回真，否则 `d.isoweekday() in days`。

### 4.3 休息引擎每秒循环

```
每秒：
  cleanup(releasedUntil 已过期则清零)
  endAt = enabled && releasedUntil <= now ? rest_window_end(now) : None
  if endAt:
      if 未激活: 激活；写 lock_state；弹窗；锁定
      elif endAt 变化: 更新 lock_state/锁定/倒计时
  else if 已激活:
      结束休息：释放输入、清除 lock_state、隐藏弹窗
```

### 4.4 提前结束

```
release_lock():
    remain = lock_until - now
    if rest_active and remain > 0:
        released_until = lock_until
        rest_active = False
    释放输入；清除 lock_state；隐藏弹窗
    return remain
```

### 4.5 弹题守护

- 电视端：`QuizEngine` 每秒检查 `enabled && 当前无会话 && 在生效时段 && 到达 nextDue`，满足则启动全屏 `QuizActivity`；锁定期间若 `blocksQuiz()` 为真则暂缓。
- 电脑端：`QuizGuard` 线程同理；提醒与答题共用一个 `gate` 锁：答题进行中到点的提醒进入 `_deferred`，答完后补弹。
- 答题结束后：`nextDue` 重置，统计与错题写盘。

### 4.6 电脑端自动更新

```
每 interval 秒：
  拉取 WebDAV/TtsServer/version.json
  比较版本（逐段数字元组）
  有新版本：分段 Range 并发下载 exe → sha256 校验 → 写 TtsServer.new.exe
  自动安装：生成 update.ps1 → 等待旧进程退出 → 备份旧 exe → 替换 → 启动 → 健康检查 → 失败回滚
```

---

## 5. API 契约

> 所有接口均在 `/health` 与鉴权之外需要 token；下表中 `TV`/`PC` 表示支持方。

### 5.1 通用与播报

| 方法 | 路径 | 平台 | 说明 |
| --- | --- | --- | --- |
| GET | `/health` | TV/PC | 健康检查，无需 token |
| GET | `/status` | TV/PC | 服务状态、版本、当前语音/队列 |
| GET | `/voices` | TV/PC | 可用语音列表 |
| POST | `/speak` | TV/PC | `{text, voice?, rate?, volume?}`，`rate -10..10`，`volume 0..100` |
| POST | `/speak-audio` | TV/PC | `{data(base64), filename(.wav/.mp3)}`，上限约 8 MB |
| POST | `/stop` | TV/PC | 停止播放 |
| POST | `/clear` | TV/PC | 清空队列 |

### 5.2 文件、命令与远程桌面

| 方法 | 路径 | 平台 | 说明 |
| --- | --- | --- | --- |
| POST | `/exec` | PC | `{cmd, shell, timeout}` 执行命令 |
| POST | `/upload` | PC | base64 上传文件 |
| GET | `/browse?path=` | PC | 浏览目录 |
| GET | `/files` | PC | 文件列表 |
| GET | `/download?path=` | PC | 下载文件 |
| POST | `/shell` | TV | `{cmd, timeout_s, root}` 电视本机执行 |
| GET | `/adb/status` | TV | adbd 状态 |
| POST | `/adb/restart` | TV | 重启无线 ADB |
| GET | `/rc/info` | PC | 屏幕信息 |
| GET | `/rc/screen` | PC | 屏幕截图（JPEG） |
| POST | `/rc/input` | PC | 鼠标/键盘事件 |
| POST | `/rc/text` | PC | 输入文本 |
| POST | `/rc/key` | PC | 按键 |

### 5.3 定时提醒与休息时段

| 方法 | 路径 | 平台 | 请求 | 响应 |
| --- | --- | --- | --- | --- |
| GET | `/reminders` | TV/PC | - | `{now, reminders[], rest{}}` |
| POST | `/reminder/add` | TV/PC | `{text,hour,minute,repeat,date?,lock_seconds}` | `{reminder}` |
| POST | `/reminder/delete` | TV/PC | `{id}` | `{ok}` |
| POST | `/reminder/toggle` | TV/PC | `{id,enabled}` | `{reminder}` |
| POST | `/reminder/unlock` | TV/PC | `{}` | `{released}`；休息中即提前结束 |
| POST | `/rest/save` | TV/PC | `{enabled,text,days,windows}` | `{rest}` |
| POST | `/rest/toggle` | TV/PC | `{enabled}` | `{rest}` |

`rest` 对象：

```json
{
  "enabled": true,
  "text": "……",
  "days": [1,2,3,4,5],
  "windows": [{"start":"09:00","end":"12:00"}],
  "active": true,
  "remain_seconds": 1234,
  "released": false
}
```

### 5.4 弹题守护

| 方法 | 路径 | 平台 | 说明 |
| --- | --- | --- | --- |
| GET | `/quiz/status` | TV/PC | 当前会话/剩余/下次出题 |
| GET | `/quiz/config` | TV/PC | 配置 + 题库信息 + 今日/累计统计 |
| POST | `/quiz/config` | TV/PC | 保存配置（不含 `pin_hash`） |
| GET | `/quiz/stats` | TV/PC | 统计快照 |
| GET | `/quiz/wrong?limit=` | TV/PC | 错题列表 |
| GET | `/quiz/units?grade&term&subject` | TV/PC | 单元列表 |
| GET | `/quiz/questions?grade&term&subject&chapter&keyword&limit&offset` | TV/PC | 题库查询 |
| GET | `/quiz/bank` | TV/PC | 题库概况 |
| POST | `/quiz/now` | TV/PC | 立即出题；电视端普通提醒锁定中返回 400，休息锁定中允许 |
| POST | `/quiz/answer` | TV/PC | `{index}` |
| POST | `/quiz/skip` | TV/PC | `{pin}` |
| POST | `/quiz/pin` | TV/PC | `{pin,new_pin}` |
| POST | `/quiz/wrong/clear` | TV/PC | `{pin}` |
| POST | `/quiz/custom/add` | TV/PC | 新增题目 |
| POST | `/quiz/custom/delete` | TV/PC | `{id,source}` |
| POST | `/quiz/sound/save` | PC | 上传答题音效 |
| POST | `/quiz/sound/reset` | PC | 恢复默认音效 |
| POST | `/quiz/sound/test` | PC | 试听 |

### 5.5 在线题库

| 方法 | 路径 | 平台 | 说明 |
| --- | --- | --- | --- |
| GET | `/bank/online?refresh=1` | TV/PC | 读取/刷新在线题库 |
| POST | `/bank/online/item/save` | TV/PC | 保存单题到 WebDAV txt |
| POST | `/bank/online/item/delete` | TV/PC | `{index}` |
| POST | `/bank/online/text/save` | TV/PC | `{text,append}` |

### 5.6 更新

| 方法 | 路径 | 平台 | 说明 |
| --- | --- | --- | --- |
| GET | `/update/status` | PC | 当前版本/上次检查/包是否就绪 |
| POST | `/update/check` | PC | 立即检查，可下载 |
| POST | `/update/apply` | PC | 应用已下载更新并重启 |

---

## 6. 三端模块设计

### 6.1 电视端（OneTV 1.9.11）

工程结构：

```
OneTV-1.9/
├── app/                  # 电视主界面（播放器、桌面、设置页），com.tvbridge.app
├── tts-server/           # 服务端库，com.tts.server（HTTP、TTS、弹题、提醒）
├── ztcore/               # ZeroTier JNI 封装
├── zerotier/             # ZeroTier 业务与 UI
└── settings.gradle       # :app :tts-server :ztcore :zerotier
```

`tts-server` 关键类：

| 文件 | 职责 |
| --- | --- |
| `ServerService.kt` | 前台服务；读取 `server_settings`（port/token/engine/rate/volume），创建并启动各模块 |
| `TtsHttpServer.kt` | NanoHTTPD 路由与鉴权；平台不支持接口返回 501 |
| `SpeechEngine.kt` | Android TextToSpeech 队列播报、音频播放 |
| `QuizEngine.kt` | 弹题调度、会话、判题、统计；`blocksQuiz()` 控制普通提醒锁定 |
| `QuizActivity.kt` | 全屏答题界面 |
| `QuizRepository.kt` | `quiz.json`/统计/错题持久化 |
| `BankRepository.kt` | 内置 `assets/quiz.db` + 用户题库 + 删除标记 |
| `OnlineBankRepository.kt` | WebDAV `online_bank.txt` 拉取/保存/缓存 |
| `ReminderManager.kt` | 定时提醒 + 休息时段引擎；锁定、恢复、提前结束 |
| `ReminderActivity.kt` | 全屏提醒/休息弹窗，倒计时与按键拦截 |
| `ForegroundTracker.kt` | 前台应用判定（调试界面除外） |
| `HdmiState.kt` | 外接 HDMI 时暂停弹题 |
| `AdbWatchdog.kt` / `ShellRunner.kt` | 无线 ADB 守护与命令执行 |
| `BootReceiver.kt` / `KeepAlive.kt` | 开机自启、被划掉后拉起 |
| `assets/remote.html` | 内置网页遥控页 |

关键行为：

- 开机后启动前台服务与提醒线程；提醒/休息状态每秒检查。
- 普通提醒锁定时阻止出题；休息锁定不阻止出题。
- 答题期间提醒弹窗不抢焦点；答完自动恢复。
- 设置页提供"远程界面命令"等说明（命令启动更隐蔽），不增加桌面磁贴。

### 6.2 电脑端（TtsServer 3.4.3）

```
server/
├── tts_server.py      # 核心：HTTP、SAPI、弹窗、锁定、提醒/休息、题库、远程桌面
├── tray_server.py     # 托盘入口，复用 tts_server 的模块
├── quiz_guard.py      # 弹题守护（Windows）
├── rc_control.py      # 远程桌面截图/输入、暂停前台媒体
├── audio_mute.py      # 音频控制
├── online_bank.py     # 在线题库（WebDAV）
├── sudoku.py / sudoku_panel.py
├── updater.py         # WebDAV 自动更新
├── publish_update.py  # 发布 exe 到 WebDAV
├── config.json        # 端口/token/更新配置
├── webdav_secret.json # WebDAV 账号（构建时打入 exe，不入库）
├── quiz.db / quiz_user.db
├── TtsServer.spec     # PyInstaller onefile 配置
└── install_autostart.ps1 / uninstall_autostart.ps1
```

关键实现：

- `PopupManager`：独立线程运行 tkinter，置顶居中窗口，倒计时文字每 100 ms 刷新。
- `InputLocker`：低级键盘/鼠标钩子拦截输入；`allow_own_when` 在答题窗口可见时临时放行本进程。
- `ReminderManager`：与电视端同构的提醒/休息引擎；`_sync_popup` 负责答题时收起、答完恢复。
- `QuizGuard`：弹题调度；与提醒共用 `gate`，答题期间提醒顺延。
- `Updater`：检查/下载/校验/替换/回滚；`publish_update.py` 上传 exe 与 version.json。
- `BASE_DIR`：源码运行取脚本目录，PyInstaller 运行取 exe 目录。

### 6.3 手机客户端（TtsClient 3.3.5）

```
android-client/app/src/main/java/com/tts/client/
├── MainActivity.kt          # 主界面：连接、播报、语音、命令、提醒、休息、弹题配置
├── TtsApi.kt                # HTTP 封装、地址规范化、上传/音效/ADB/文件
├── RemoteApi.kt             # 远程桌面接口
├── RemoteActivity.kt        # 远程桌面画面与输入
├── QuestionBankActivity.kt  # 题库管理
├── OnlineBankEditorActivity.kt
└── OnlineBankStore.kt
```

主要交互：

- 连接：`/health` → `/status` → `/voices`，成功后每 3 秒轮询 `/status`、`/quiz/status`、`/reminders`。
- 休息时段区块：启用开关、全局文案、星期快捷（每天/工作日/周末）+ 7 个复选框、多个时段行（时间选择器、删除）、快捷添加（上午/下午/晚上/全天）、保存。
- 状态展示：休息中剩余时间、已提前结束、下次休息时间。
- 解除锁定按钮：调用 `/reminder/unlock`，休息中即为提前结束。
- 弹题配置：读取 `/quiz/config`，保存时提交完整配置；支持立即出题、跳过、改密码、题库管理、音效设置。
- 语音输入：系统 `SpeechRecognizer`；长按录音上传走 `/speak-audio`。

---

## 7. 关键技术细节

### 7.1 提醒锁定的时间基准

- 电视端：`activeUntil` 毫秒时间戳；`isLocking() = activeUntil > now`。
- 电脑端：`_lock_info.until` 秒时间戳。
- 两者都必须持久化，保证进程被杀后重启可续锁。

### 7.2 休息与普通提醒的优先级

- 休息时段优先：进入休息时覆盖当前普通提醒文案与结束时间；休息期间不再触发普通提醒。
- 被跳过的普通提醒：宽限期 30 分钟内、休息结束后补触发；超过宽限期则丢弃。
- 提前结束后：本时段剩余时间不再弹休息，但普通提醒恢复正常触发。

### 7.3 答题与休息

- 答题窗口出现：休息弹窗隐藏，输入放行（电脑端通过 `allow_own_when`）。
- 答题结束：
  - 仍在休息时段：恢复弹窗、重新锁定、倒计时到时段结束；
  - 已过时段：不恢复。
- 电视端答题结束后由每秒 tick 的 `bringToFront` 自动拉回；电脑端由 `_sync_popup` 恢复。

### 7.4 刷新与幂等

- `rest/save`、`reminder/add` 等写接口在服务端校验并立即落盘；电视端下一次 tick（≤1 秒）应用，电脑端同样 ≤1 秒。
- 重复 `POST /rest/save` 结果一致；`windows` 去重。
- `last_fired` 与 `releasedUntil` 保证同一分钟/同一时段不重复动作。

### 7.5 远程访问与稳定性

- 电视端内置 ZeroTier：开机自愈（接口未建立时自动重试/重建），手机可通过虚拟 IP 访问 `:8765`。
- 电视端 `KeepAlive`：从最近任务划掉后延迟拉起；`AdbWatchdog` 维护无线 ADB。
- 电脑端可用 `install_autostart.ps1` 注册开机启动；托盘版 `tray_server.py` 常驻。

### 7.6 更新与回滚（电脑端）

- 版本号比较：按 `.` 分段取数字元组比较（`3.4.10 > 3.4.9`）。
- 下载：8 线程 Range 并发；失败回退单线程；下载后 sha256 校验。
- 应用：PowerShell 脚本等待旧进程退出 → 备份 → 复制替换 → 启动 → 端口探测；失败回滚旧 exe。
- 发布：`publish_update.py` 先 MKCOL 目录，再 PUT exe，最后 PUT `version.json`。

---

## 8. 构建与发布

### 8.1 电视端

- 工具链：JDK 17、Gradle 8.9、compileSdk 35、minSdk 19、targetSdk 35、Kotlin 2.0.21。
- ABI：`armeabi-v7a`、`arm64-v8a`，并生成 universal。
- 命令：

```powershell
$env:JAVA_HOME='C:\Program Files\Java\jdk-17.0.2'
& "<gradle-8.9>\bin\gradle.bat" -p "<OneTV-1.9>" --no-daemon `
  "-Dkotlin.compiler.execution.strategy=in-process" :app:assembleDebug --console=plain
```

- 产物：`app/build/outputs/apk/debug/app-armeabi-v7a-debug.apk`、`app-arm64-v8a-debug.apk`、`app-universal-debug.apk`。
- 命名建议：`OneTV-<version>-zt-<abi>-debug.apk`。
- 注意：增量打包偶发产生异常膨胀的 APK；发布前执行 `:app:clean` 再构建，并校验条目数正常。

### 8.2 手机客户端

- 工具链：AGP 7.4.2、Kotlin 1.8.22、Gradle 7.5.1、compileSdk 33、minSdk 24、targetSdk 33、JDK 17。
- 命令：

```powershell
$env:JAVA_HOME='C:\Program Files\Java\jdk-17.0.2'
& "<android-client>\gradlew.bat" -p "<android-client>" --no-daemon clean assembleDebug --console=plain
```

- 产物：`app/build/outputs/apk/debug/app-debug.apk`，命名 `TtsClient-<version>-debug.apk`。
- 发布前同样建议先 `clean`，避免增量打包产生冗余条目。

### 8.3 电脑端

- 环境：Python 3.11，依赖 `pywin32`、`pystray`、`pillow`；PyInstaller 6.x。
- 打包：

```powershell
python -m PyInstaller --noconfirm --distpath dist_rest --workpath build_rest TtsServer.spec
```

- 产物：`TtsServer.exe`（onefile、无控制台、含托盘图标与 `webdav_secret.json`）。
- 发布到云端：

```powershell
cd server
python publish_update.py --version 3.4.3 --notes "更新说明"
```

- 远端结构：

```
TtsServer/version.json
TtsServer/TtsServer.exe
```

`version.json` 字段：`version`、`file`、`sha256`、`size`、`notes`、`published_at`。

### 8.4 版本号维护

| 端 | 位置 |
| --- | --- |
| 电视端 | `app/build.gradle`：`versionCode`/`versionName` |
| 手机端 | `app/build.gradle.kts`：`versionCode`/`versionName` |
| 电脑端 | `tts_server.py`：`VERSION` |

---

## 9. 部署与运维

### 9.1 电视端

1. 安装 APK（按 ABI 选择，未知则 universal）。
2. 首次启动授予存储/通知/电池优化白名单权限。
3. 在服务设置中确认端口 `8765` 与 token（默认 `change-me`，务必修改）。
4. 开机自启由 `BootReceiver` + 前台服务保证。
5. 远程访问：启用 ZeroTier 并加入同一网络，手机使用虚拟 IP。

### 9.2 电脑端

1. 将 `TtsServer.exe`、`config.json` 放同一目录。
2. `config.json` 修改 `token`、`port`；如需在线题库/更新，配置 `update_remote_dir` 与 WebDAV。
3. 运行 `install_autostart.ps1` 注册开机启动（可选）。
4. 更新：默认每 1800 秒检查，`update_enabled=true` 时自动下载，`update_auto_install=true` 时自动替换重启。
5. 日志：`logs/server.log`、`update.log`。

### 9.3 手机端

1. 填写服务器地址（`IP:端口`）与 token，点“测试连接”。
2. 连接成功后自动读取弹题配置与休息配置。
3. 所有写操作走服务端，手机端不缓存业务数据。

---

## 10. 验证清单

### 10.1 基础

- [ ] `/health` 无需 token 返回 `ok`；错误 token 返回 401。
- [ ] 发送文字能播报；`/stop` 能立即停止；语音/语速/音量生效。
- [ ] 手机端连接后可看到版本与状态轮询。

### 10.2 定时提醒

- [ ] 添加“1 分钟后 / 仅一次 / 锁定 1 分钟”的提醒，到点全屏弹出并锁定。
- [ ] 锁定结束自动可关闭；重启服务端后剩余锁定能恢复。
- [ ] 答题期间到点的提醒在答完后补弹。

### 10.3 休息时段

- [ ] 添加当前时间内的时段并启用，立即全屏弹窗并锁定。
- [ ] 时段结束自动关闭并解锁。
- [ ] 多时段、跨零点（如 22:00-06:00）判定正确。
- [ ] 工作日/周末/自定义星期生效正确。
- [ ] 休息中出题可正常答题；答完仍在时段内，弹窗恢复且继续锁定。
- [ ] 手机“解除锁定”提前结束后，本时段不再弹；下个时段恢复。
- [ ] 服务重启时若仍在时段内，恢复剩余时间。
- [ ] 全局文案修改后，下个时段使用新文案。

### 10.4 弹题与题库

- [ ] 配置生效时段、间隔、模式（单题/连对/分组）、年级/学期/单元、学科配比。
- [ ] 立即出题、跳过（家长密码）、改密码、错题清除。
- [ ] 统计与错题正确累计；数独模式可生成并记录。
- [ ] 在线题库刷新/新增/删除/批量保存到 WebDAV。

### 10.5 平台差异

- [ ] 电视端调用 `/exec`、`/upload`、`/rc/*` 返回 501，客户端自动降级（如 `/shell`）。
- [ ] 电脑端 `/shell` 与 `/adb/*` 返回 404/501，客户端不误用。
- [ ] 更新：电脑端检查到新版本能下载、校验、替换、重启；失败能回滚。

---

## 11. AI 复刻步骤（建议顺序）

1. **先定协议**：实现 `/health`、`/status`、`/speak`、`/stop`，打通手机端连接与播报。
2. **再做持久化骨架**：`reminders.json`、`rest.json`、`lock_state.json`、`quiz.json` 的读写与默认值。
3. **提醒引擎**：每秒 tick、到点弹窗、锁定、`last_fired`、宽限期补触发、重启恢复。
4. **休息引擎**：窗口解析（含跨零点/星期）、进入/结束、与提醒互斥、提前结束、答题恢复。
5. **弹题守护**：配置、调度、全屏答题、判题、统计/错题、家长密码。
6. **题库**：内置 `quiz.db`、用户题库、在线题库 WebDAV 同步。
7. **平台能力**：电视端 `/shell`、ADB、ZeroTier；电脑端 `/exec`、文件、远程桌面、键鼠钩子。
8. **手机端 UI**：连接、播报、语音、命令、提醒、休息、弹题、题库、远程桌面。
9. **锁定与更新**：两端锁定状态持久化；电脑端 updater + 发布脚本。
10. **回归**：按第 10 节逐项验证，锁定版本号并产出安装包。

### 11.1 可直接复用的关键文件

- 协议与路由：`tts-server/src/main/java/com/tts/server/TtsHttpServer.kt`、`server/tts_server.py`
- 提醒/休息：`ReminderManager.kt`、`ReminderActivity.kt`、`tts_server.py` 的 `ReminderManager`
- 弹题：`QuizEngine.kt`、`QuizActivity.kt`、`quiz_guard.py`
- 客户端：`android-client/.../MainActivity.kt`、`TtsApi.kt`、`RemoteActivity.kt`
- 更新：`updater.py`、`publish_update.py`、`TtsServer.spec`

---

## 12. 风险与边界

1. **Android 后台限制**：电视端依赖前台服务 + 开机自启 + 电池白名单；不同厂商 ROM 可能杀进程，需要 `KeepAlive` 兜底。
2. **电脑端键鼠钩子**：需要与杀毒软件共存；被拦截时锁定可能失效，需保留 `lock_state.json` 与手动 `/reminder/unlock`。
3. **两端行为差异**：电脑端允许在普通提醒锁定期间答题（弹窗收起），电视端普通提醒锁定会阻止出题；复刻时不要误合并这两套规则。
4. **WebDAV 凭证**：`webdav_secret.json` 与内置兜底账号属于敏感信息，仓库与文档中不得明文出现；部署时使用独立账号并限制目录权限。
5. **时间与时区**：休息/提醒按设备本地时区计算；跨零点窗口不处理夏令时，国内环境可忽略。
6. **增量打包异常**：Android 增量构建可能出现 APK 条目异常膨胀，发布前必须 `clean` 并校验。

---

## 13. 变更记录

| 日期 | 端 | 版本 | 内容 |
| --- | --- | --- | --- |
| 2026-11-28 | 电视端 | 1.9.11 | 新增休息时段（多时段/跨零点/星期/答题恢复/提前结束） |
| 2026-11-28 | 电脑端 | 3.4.3 | 同步休息时段；更新包已发布到 WebDAV |
| 2026-11-28 | 手机端 | 3.3.5 | 新增休息时段配置与状态展示 |
| 2026-11-28 | 电视端 | 1.9.10 | 设置页增加远程命令说明（历史） |
| 2026-11-28 | 电视端 | 1.9.8 | ZeroTier 开机自愈（历史） |
