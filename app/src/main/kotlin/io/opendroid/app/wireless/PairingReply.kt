package io.opendroid.app.wireless

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.core.content.ContextCompat
import java.util.UUID

/** Active only for a user-requested, two-minute pairing prompt. */
internal class PairingReply(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private var receiver: BroadcastReceiver? = null
    private var intent: PendingIntent? = null
    private val channel = "wireless_pairing"

    fun post(port: Int?, submit: (String, () -> Unit) -> Unit): Boolean {
        if (!manager.areNotificationsEnabled()) return false
        manager.createNotificationChannel(NotificationChannel(channel, "无线调试配对", NotificationManager.IMPORTANCE_DEFAULT))
        if (manager.getNotificationChannel(channel).importance == NotificationManager.IMPORTANCE_NONE) return false

        val action = "${context.packageName}.pair.${UUID.randomUUID()}"
        val handler = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != action || receiver !== this) return
                val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence("reply")?.takeIf { it.length <= 32 }?.toString().orEmpty()
                val pending = goAsync()
                submit(text) { pending.finish() }
            }
        }
        ContextCompat.registerReceiver(context, handler, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        receiver = handler
        // Only RemoteInput may fill in the reply. No action or endpoint from
        // this intent is ever used for changing a host setting.
        val flags = PendingIntent.FLAG_ONE_SHOT or
            if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val reply = PendingIntent.getBroadcast(context, 0, Intent(action).setPackage(context.packageName), flags)
        intent = reply
        update(port)
        return true
    }

    @SuppressLint("MissingPermission") // Checked when creating this user-requested notification.
    fun update(port: Int?) {
        val reply = intent ?: return
        val input = RemoteInput.Builder("reply").setLabel("六位配对码").build()
        val button = Notification.Action.Builder(null, "输入配对码", reply)
            .addRemoteInput(input).setAllowGeneratedReplies(false).build()
        val text = if (port != null) "已自动识别本次端口 $port。保持弹窗打开，只回复六位配对码。"
            else "请打开「使用配对码配对设备」。若未自动识别，回复本次端口、空格和六位配对码。"
        manager.notify(ID, Notification.Builder(context, channel)
            .setSmallIcon(io.opendroid.app.R.drawable.ic_wireless_pairing)
            .setOnlyAlertOnce(true)
            .setContentTitle(if (port != null) "已发现本机配对服务" else "正在等待配对弹窗")
            .setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
            .setVisibility(Notification.VISIBILITY_SECRET).setTimeoutAfter(120_000)
            .setAllowSystemGeneratedContextualActions(false).addAction(button).build())
    }

    fun cancel() {
        intent?.cancel()
        receiver?.let { context.unregisterReceiver(it) }
        receiver = null
        manager.cancel(ID)
    }

    private companion object {
        const val ID = 14036
    }
}
