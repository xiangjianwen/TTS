package com.tts.server

import android.app.Activity
import android.app.Application
import android.os.Bundle

/**
 * 记录当前处于前台的界面。
 *
 * 弹题守护会每秒把 QuizActivity 拉回前台，这会顺便吞掉用户从 ADB 打开的
 * 调试界面（ZeroTier 网络列表、TTS 仪表盘等），表现为“命令没反应”。
 * 这里跟踪本进程内的前台 Activity，命中白名单时暂停拉回。
 */
object ForegroundTracker {

    /** 允许在弹题期间停留的调试界面（非答题界面）。 */
    private val adminPrefixes = listOf(
        "net.kaaass.zerotierfix.",
        "com.tts.server.MainActivity"
    )

    @Volatile
    private var resumed: String? = null

    @Volatile
    private var installed = false

    fun install(app: Application) {
        if (installed) return
        installed = true
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                resumed = activity.javaClass.name
            }

            override fun onActivityPaused(activity: Activity) {
                if (resumed == activity.javaClass.name) resumed = null
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    /** 当前前台是否是允许绕过弹题拉回的调试界面。 */
    fun isAdminActivity(): Boolean {
        val name = resumed ?: return false
        return adminPrefixes.any { name.startsWith(it) }
    }
}
