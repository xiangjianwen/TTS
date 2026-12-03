# 已暴露凭据清单（发布前必须处理）

本导出目录中的凭据已全部替换为占位值。但开发工作区（未导出）中仍存在真实凭据，且历史副本可能已外泄。**在公开仓库前，请先到对应服务商处轮换以下凭据**，再确认导出内容无残留。

## 需要轮换

| 服务 | 类型 | 原工作区位置 |
| --- | --- | --- |
| Teracloud WebDAV（跨设备使用时长同步） | 账号 / 应用密码 | `_ref/onetv-src/OneTV-1.9/tts-server/src/main/java/com/tts/server/UsageManager.kt`；`server/webdav_secret.json`；`server/updater.py` |
| 坚果云 WebDAV（在线题库 / 自动更新） | 账号 / 应用密码 | `server/updater.py`；`_ref/onetv-src/OneTV-1.9/tts-server/src/main/java/com/tts/server/OnlineBankRepository.kt`；`android-client/app/src/main/java/com/tts/client/OnlineBankStore.kt` |
| TTS 服务访问令牌 | 默认令牌 | `server/config.json`、`server/remote_config.json`、`server/remote_server.py`、`android-server/.../ServerService.kt`、`android-client/.../MainActivity.kt`、`client/client_settings.json`、`win-client/client_settings.json` |

## 导出目录中的处理方式

- WebDAV 地址统一替换为 `https://your-webdav.example.com/dav/`。
- 账号与密码全部置空（`""`）。
- 令牌统一替换为 `change-me`。
- 运行时配置文件（`config.json`、`remote_config.json`、`webdav_secret.json` 等）不纳入导出，仅提供 `.example.json`。

## 轮换后自查

1. 在导出目录执行关键字搜索，确认无真实域名、账号、密码、令牌。
2. 确认 `.gitignore` 已忽略所有运行时配置与构建产物。
3. 用新凭据重新生成电脑端 exe，不要复用旧包。
4. 若旧凭据曾推送到任何公开仓库，删除历史提交或直接改用新凭据（凭据轮换优先）。
