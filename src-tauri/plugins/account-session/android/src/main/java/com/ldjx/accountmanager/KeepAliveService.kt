package com.ldjx.accountmanager

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicInteger

/**
 * 后台保活前台服务：账号聊天页存在期间常驻，避免切到后台后进程被系统
 * 冻结/杀掉、sing-box 代理与聊天连接断开，回来页面没网要重新加载。
 *
 * 通过 [acquire]/[release] 引用计数启停：可能同时存在多个
 * AccountWebActivity 实例（切账号、activity 重建时新旧交叠），
 * 只有计数归零才真正停服务，避免一个页面销毁把另一个还在用的保活停掉。
 */
class KeepAliveService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        runCatching { startForegroundWithNotification() }
            .onFailure { Log.w(TAG, "startForeground failed", it) }
        runCatching { acquireWakeLock() }
            .onFailure { Log.w(TAG, "acquire wake lock failed", it) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 服务已在运行时重复 start 也要确保前台通知还在（幂等）。
        runCatching { startForegroundWithNotification() }
            .onFailure { Log.w(TAG, "startForeground failed", it) }
        return START_STICKY
    }

    override fun onDestroy() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
        runCatching {
            wakeLock?.let { if (it.isHeld) it.release() }
        }
        wakeLock = null
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        val lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:keepalive")
        lock.setReferenceCounted(false)
        // 给一个足够长的超时兜底，正常路径在 onDestroy 时 release。
        lock.acquire(WAKE_LOCK_TIMEOUT_MS)
        wakeLock = lock
    }

    private fun startForegroundWithNotification() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "后台保活",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "保持账号聊天连接在后台不断开"
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }
        }

        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(this, AccountWebActivity::class.java)
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        // 插件是 library 模块，引用不到应用模块的 R；运行时按名字找应用图标，
        // 找不到就用系统默认应用图标兜底，绝不能引用不存在的资源。
        val appIcon = resources.getIdentifier("ic_launcher", "mipmap", packageName)
            .takeIf { it != 0 } ?: android.R.drawable.sym_def_app_icon

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(appIcon)
            .setContentTitle("Muse管家")
            .setContentText("正在后台保持账号连接")
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    companion object {
        private const val TAG = "KeepAliveService"
        private const val CHANNEL_ID = "maam_keepalive"
        private const val NOTIFICATION_ID = 0x4D41 // "MA"
        private const val WAKE_LOCK_TIMEOUT_MS = 12L * 60L * 60L * 1000L

        private val refCount = AtomicInteger(0)

        /** 聊天页创建时调用；计数 0→1 时真正启动服务。重复调用安全。 */
        fun acquire(context: Context) {
            if (refCount.incrementAndGet() == 1) {
                start(context)
            }
        }

        /** 聊天页销毁时调用；计数归零才真正停服务。重复调用安全。 */
        fun release(context: Context) {
            val remaining = refCount.updateAndGet { if (it > 0) it - 1 else 0 }
            if (remaining == 0) {
                stop(context)
            }
        }

        fun start(context: Context) {
            runCatching {
                val intent = Intent(context, KeepAliveService::class.java)
                ContextCompat.startForegroundService(context, intent)
            }.onFailure {
                // Android 12+ 后台启动 FGS 受限、通知权限被拒等都不能让应用崩。
                Log.w(TAG, "start keep-alive service failed", it)
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, KeepAliveService::class.java))
            }.onFailure {
                Log.w(TAG, "stop keep-alive service failed", it)
            }
        }
    }
}
