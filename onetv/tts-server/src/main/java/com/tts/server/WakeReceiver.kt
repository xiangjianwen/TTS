package com.tts.server

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 关联唤醒入口：供影视仓/TVBox 等常驻应用定时或启动时发送广播拉起服务。
 * 仅校验固定 key，用户主动停止服务后不会被外部拉起。
 */
class WakeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_WAKE) return
        if (intent.getStringExtra(EXTRA_KEY) != WAKE_KEY) return
        if (!KeepAlive.isEnabled(context)) return
        ServerService.start(context)
    }

    companion object {
        const val ACTION_WAKE = "com.tts.server.WAKE"
        const val EXTRA_KEY = "key"
        const val WAKE_KEY = "tts-wake-2026"
    }
}
