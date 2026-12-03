package com.tts.server

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock

/**
 * 服务保活：闹钟定时自检 + JobScheduler 兜底 + 任务被划掉后立即重启。
 * 用户主动停止服务后不再拉起；重启电视后由开机广播恢复。
 */
object KeepAlive {
    const val ACTION_REVIVE = "com.tts.server.REVIVE"
    private const val ALARM_ID = 7302
    private const val RESTART_ID = 7303
    private const val JOB_ID = 7301
    private const val PERIOD_MS = 60_000L
    private const val JOB_PERIOD_MS = 15 * 60_000L
    const val PREFS = "server_settings"
    const val KEY_AUTO = "auto_restart"

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_AUTO, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_AUTO, enabled).apply()
    }

    fun schedule(context: Context) {
        if (!isEnabled(context)) return
        scheduleNext(context, PERIOD_MS)
        scheduleJob(context)
    }

    /**
     * 单次闹钟自续约：优先精确闹钟，尽量穿透 Doze；失败自动降级。
     * 接收器触发后会再次调用本方法，形成 60 秒一次的自检链。
     */
    fun scheduleNext(context: Context, delayMs: Long) {
        if (!isEnabled(context)) return
        try {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val trigger = SystemClock.elapsedRealtime() + delayMs
            val pending = alarmIntent(context)
            when {
                Build.VERSION.SDK_INT >= 31 -> {
                    if (am.canScheduleExactAlarms()) {
                        am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, trigger, pending)
                    } else {
                        am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, trigger, pending)
                    }
                }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.M -> {
                    am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, trigger, pending)
                }
                else -> {
                    am.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, trigger, pending)
                }
            }
        } catch (_: Throwable) {
            // Android 12+ 未授予精确闹钟权限时降级为允许待机的非精确闹钟
            try {
                val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        SystemClock.elapsedRealtime() + delayMs,
                        alarmIntent(context)
                    )
                } else {
                    am.set(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        SystemClock.elapsedRealtime() + delayMs,
                        alarmIntent(context)
                    )
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun cancel(context: Context) {
        try {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.cancel(alarmIntent(context))
        } catch (_: Throwable) {
        }
        try {
            val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            js.cancel(JOB_ID)
        } catch (_: Throwable) {
        }
    }

    /** 进程被清理或任务被划掉后，延时拉起服务。 */
    fun restartSoon(context: Context, delayMs: Long) {
        if (!isEnabled(context)) return
        try {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, KeepAliveReceiver::class.java).setAction(ACTION_REVIVE)
            am.set(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + delayMs,
                PendingIntent.getBroadcast(context, RESTART_ID, intent, flags())
            )
        } catch (_: Throwable) {
        }
    }

    private fun alarmIntent(context: Context): PendingIntent {
        val intent = Intent(context, KeepAliveReceiver::class.java).setAction(ACTION_REVIVE)
        return PendingIntent.getBroadcast(context, ALARM_ID, intent, flags())
    }

    private fun scheduleJob(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return
        try {
            val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            for (job in js.allPendingJobs) if (job.id == JOB_ID) return
            val info = JobInfo.Builder(
                JOB_ID, ComponentName(context, KeepAliveJobService::class.java)
            ).setPeriodic(JOB_PERIOD_MS).setPersisted(true).build()
            js.schedule(info)
        } catch (_: Throwable) {
        }
    }

    private fun flags(): Int =
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
}

/** 闹钟到点：先续约下一次自检，再拉起服务。 */
class KeepAliveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (!KeepAlive.isEnabled(context)) return
        KeepAlive.scheduleNext(context, 60_000L)
        ServerService.start(context)
    }
}

/** JobScheduler 兜底：部分盒子会清理闹钟，但保留持久化 Job。 */
class KeepAliveJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        if (KeepAlive.isEnabled(this)) ServerService.start(this)
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}
