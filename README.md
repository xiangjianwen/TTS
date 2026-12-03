# TTS 家庭使用管理三端系统

一套以「电视 + 电脑 + 手机」协同的家庭使用管理方案：手机推送文字到电视/电脑播报，配套答题解锁休息、数独专注训练、每日使用时长统计与跨设备同步。

> 本目录是从开发工作区整理出的可公开源码（已移除账号、令牌、构建产物与第三方参考源码）。

## 目录结构

| 目录 | 说明 |
| --- | --- |
| `onetv/` | Android TV 应用（基于 OneTV 1.9 二次开发，GPL-3.0）。含内置 TTS 服务模块 `tts-server`、ZeroTier 相关模块 `ztcore` / `zerotier`、以及 FFmpeg 等 `externals` 与 `native`。 |
| `tts-server/` | Windows 桌面 TTS 服务端（Python）。托盘程序、HTTP 接口、屏幕控制、题库与数独、使用时长统计、WebDAV 自动更新。 |
| `android-client/` | Android 手机控制端。配置设备地址与令牌、推送播报、设置休息/数独/使用时长。 |
| `docs/` | 系统设计方案（AI 复刻参考）。 |

## 功能概览

- 文字转语音播报：电视与电脑各自内置 HTTP 服务，手机端统一推送。
- 休息时间：手机端设定时段；电视/电脑全屏休息页；答题通过可临时解锁，休息时段内答题结束仍保持休息。
- 数独专注训练：电视/电脑出题；难度支持「固定难度」与「按比例随机」两种模式（比例可手机端配置）。
- 每日使用时长：电视与电脑分别统计，云端同步后按合计时长判定；超时全屏提示，提示文案可配置；手机端可加时/重置。
- 跨设备同步：各设备写入自己的云端文件并读取对端文件，避免并发覆盖。
- 自动更新：电脑端从 WebDAV 检查并静默更新。

## 构建

### 电视端（`onetv/`）

- JDK 17、Android SDK 35、Build-Tools 35.0.0、Gradle 8.9（使用 wrapper）
- NDK `27.0.12077973`、CMake `3.22.1`（`ztcore` 会从 `externals/core-upstream` 源码编译 ZeroTier 核心，仅 `armeabi-v7a` / `arm64-v8a`）
- 先在 `onetv/` 下创建 `local.properties` 指向本机 SDK，然后：

```bash
cd onetv
./gradlew :app:assembleDebug
```

产物在 `app/build/outputs/apk/`。

**注意：release 版本默认不签名。** 若通过环境变量 `ONE_KEYSTORE_*` 启用 Gradle 签名，`app/build.gradle` 会校验签名证书的 SHA-256 指纹，只接受原作者 OneTV 的密钥；使用你自己的密钥会构建失败。两种做法：删除该指纹校验后用自己的 keystore 签名，或先构建未签名 release 包再用 `apksigner` 手动签名。

### 电脑服务端（`tts-server/`）

- Python 3.9+，依赖见 `requirements.txt`（`pywin32`、`Pillow`、`pystray`）
- `quiz.db` 为随包题库（来源 PoHW，MIT），`TtsServer.spec` 会将其打入 exe
- 首次运行前复制示例配置：

```bash
cd tts-server
copy config.example.json config.json
copy remote_config.example.json remote_config.json
copy webdav_secret.example.json webdav_secret.json
```

填入自己的令牌与 WebDAV 信息后运行：

```bash
python tts_server.py
```

打包为单文件 exe（需 PyInstaller）：

```bash
pyinstaller TtsServer.spec
```

### 手机端（`android-client/`）

- JDK 11+、Android SDK 33、Gradle 7.5.1（使用 wrapper）
- 创建 `local.properties` 指向 SDK 后：

```bash
cd android-client
./gradlew :app:assembleDebug
```

## 配置与安全

- 所有示例配置中的 `token` 均为 `change-me`，部署时务必替换为强随机值。
- 真实 WebDAV 地址、账号、密码仅放在本地 `config.json` / `remote_config.json` / `webdav_secret.json`（已被 `.gitignore` 忽略）。
- 电视端的同步账号在 `tts-server/src/main/java/com/tts/server/UsageManager.kt` 与 `OnlineBankRepository.kt` 中留空，请通过本地配置或构建注入。
- 若曾把真实凭据提交到任何仓库，请先轮换再发布，参见 `SECRETS-TO-ROTATE.md`。

## 许可与归属

- `onetv/` 基于 [OneTV](https://github.com/MrJelly/OneTV) 二次开发，整体按 **GPL-3.0** 发布，须保留 `LICENSE`、`COPYING`、`SOURCE.md` 及上游版权声明。
- `onetv/externals/core-upstream` 为 ZeroTier 核心，许可证为 **BSL 1.1**；ZeroTier Android 客户端为 **GPLv2**。公开分发前请确认二者与 GPL-3.0 的组合合规性。
- `tts-server/` 与 `android-client/` 为项目自有代码；与 `onetv/` 合并分发时同样受 GPL-3.0 约束。
- 本仓库不包含 FongMi / TVBoxOS 等参考源码与任何构建产物。

## 免责声明

本项目仅用于家庭自用的设备使用管理与语音播报，请遵守当地法律法规及各第三方服务的许可条款。
