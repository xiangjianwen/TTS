package com.tts.server

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 开机自启：拉起前台服务，电视盒子重启后自动恢复。 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == "android.intent.action.LOCKED_BOOT_COMPLETED"
        ) {
            ServerService.start(context)
        }
    }
}
