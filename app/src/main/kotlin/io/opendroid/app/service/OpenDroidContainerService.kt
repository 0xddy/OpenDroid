package io.opendroid.app.service

import android.annotation.SuppressLint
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
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.opendroid.app.MainActivity

class OpenDroidContainerService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_STOP) {
            if (stopSelfResult(startId)) {
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
            }
            return START_NOT_STICKY
        }
        val title = intent.getStringExtra(EXTRA_TITLE) ?: "OpenDroid 容器正在运行"
        val subtitle = intent.getStringExtra(EXTRA_SUBTITLE) ?: "点击返回容器画面，停止容器后将保留全部数据"
        val keepAwake = intent.getBooleanExtra(EXTRA_KEEP_AWAKE, false)
        updateWakeLock(keepAwake)

        val notification = buildNotification(title, subtitle)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    @SuppressLint("WakelockTimeout")
    private fun updateWakeLock(keepAwake: Boolean) {
        if (keepAwake) {
            val current = wakeLock
            if (current != null && current.isHeld) return
            val pm = getSystemService(PowerManager::class.java) ?: return
            runCatching {
                val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OpenDroid:ScreenOffContainer")
                wl.setReferenceCounted(false)
                wl.acquire()
                wakeLock = wl
            }
        } else {
            releaseWakeLock()
        }
    }

    private fun releaseWakeLock() {
        val current = wakeLock
        wakeLock = null
        if (current != null && current.isHeld) {
            runCatching { current.release() }
        }
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "OpenDroid 容器运行状态",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "保持本地 Android 容器在前台服务中稳定运行"
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(title: String, subtitle: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.sym_def_app_icon)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "opendroid_container_runtime"
        private const val NOTIFICATION_ID = 1001
        const val ACTION_START = "io.opendroid.app.action.START_CONTAINER_SERVICE"
        const val ACTION_STOP = "io.opendroid.app.action.STOP_CONTAINER_SERVICE"
        const val EXTRA_TITLE = "title"
        const val EXTRA_SUBTITLE = "subtitle"
        const val EXTRA_KEEP_AWAKE = "keep_awake"

        fun start(context: Context, title: String, subtitle: String, keepAwake: Boolean = false): Result<Unit> {
            val intent = Intent(context, OpenDroidContainerService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_SUBTITLE, subtitle)
                putExtra(EXTRA_KEEP_AWAKE, keepAwake)
            }
            return runCatching {
                ContextCompat.startForegroundService(context, intent)
                Unit
            }
        }

        fun stop(context: Context) {
            // Queue STOP behind any pending START. A direct stopService() can tear down
            // the service before it has called startForeground() on a fast boot failure.
            val intent = Intent(context, OpenDroidContainerService::class.java).setAction(ACTION_STOP)
            runCatching { context.startService(intent) }
        }
    }
}
