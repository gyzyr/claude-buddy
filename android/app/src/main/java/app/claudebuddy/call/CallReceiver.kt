package app.claudebuddy.call

import android.app.Notification
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import app.claudebuddy.data.CallInfo

/** Кнопки уведомлений: «Отклонить» входящий и «Завершить» идущий звонок. */
class CallReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val id = intent.getStringExtra("id") ?: return
        when (intent.action) {
            ACTION_DECLINE -> CallManager.ringing.value?.takeIf { it.id == id }?.let { CallManager.decline(ctx, it, "declined") }
            ACTION_HANGUP -> CallManager.hangup.tryEmit(id)
        }
    }

    companion object {
        const val ACTION_DECLINE = "app.claudebuddy.call.DECLINE"
        const val ACTION_HANGUP = "app.claudebuddy.call.HANGUP"
    }
}

/**
 * Служба на время разговора: микрофон продолжает работать, даже если экран погас,
 * и в шторке видно «Звонок с Claude» с кнопкой «Завершить». Микрофон — только пока идёт звонок.
 */
class CallService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val call = intent?.let {
            CallInfo(it.getStringExtra("id") ?: "", it.getStringExtra("reason") ?: "", "", it.getStringExtra("project"), it.getStringExtra("from") ?: "user")
        }
        if (call == null || call.id.isBlank()) { stopSelf(); return START_NOT_STICKY }
        val n: Notification = CallManager.ongoingNotification(this, call)
        try { startForeground(CallManager.NOTIF_ONGOING, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) }
        catch (e: Exception) { stopSelf() } // нет разрешения на микрофон — без службы, разговор идёт, пока экран открыт
        return START_NOT_STICKY
    }

    companion object {
        fun start(ctx: Context, call: CallInfo) = runCatching {
            ctx.startForegroundService(Intent(ctx, CallService::class.java).putExtra("id", call.id).putExtra("reason", call.reason)
                .putExtra("project", call.project).putExtra("from", call.from))
        }
        fun stop(ctx: Context) = runCatching { ctx.stopService(Intent(ctx, CallService::class.java)) }
    }
}
