package be.oo2.kvmdroid

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Keeps a two-way audio session alive in the background and shows it like a voice call
 * (ongoing CallStyle notification with Hang up and Return).
 */
class CallService : Service() {
    private var since = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_HANGUP -> { Sessions.current?.hangUp(); stopSelf(); return START_NOT_STICKY }
            ACTION_MUTE -> Sessions.current?.let { it.setMicMuted(!it.micMuted.value) }
        }
        if (Sessions.current == null) { stopSelf(); return START_NOT_STICKY }
        if (since == 0L) since = System.currentTimeMillis()
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, notification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
        )
        running = true
        return START_NOT_STICKY
    }

    /** Swiping the app away ends the call, like messengers do. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        Sessions.current?.hangUp()
        stopSelf()
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }

    private fun notification(): android.app.Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Ongoing audio session", NotificationManager.IMPORTANCE_DEFAULT).apply {
            setSound(null, null)
            enableVibration(false)
        })
        val session = Sessions.current
        val name = session?.device?.value?.displayName ?: "NanoKVM"
        val muted = session?.micMuted?.value == true
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val person = Person.Builder().setName(name).setImportant(true).build()
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_call)
            .setContentTitle(name)
            .setContentText(when (session?.audio?.value) {
                AudioState.On -> if (muted) "Remote audio · microphone muted" else "Remote audio · microphone on"
                AudioState.Starting -> "Connecting remote audio…"
                else -> "Remote audio unavailable"
            })
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setUsesChronometer(true)
            .setWhen(since)
            .setStyle(NotificationCompat.CallStyle.forOngoingCall(person, action(ACTION_HANGUP, 1)))
            .addAction(0, "Return", open)
            .addAction(0, if (muted) "Unmute" else "Mute", action(ACTION_MUTE, 2))
            .build()
    }

    private fun action(name: String, code: Int) = PendingIntent.getService(
        this, code, Intent(this, CallService::class.java).setAction(name), PendingIntent.FLAG_IMMUTABLE,
    )

    companion object {
        private const val CHANNEL = "call"
        private const val NOTIFICATION_ID = 7
        private const val ACTION_HANGUP = "hangup"
        private const val ACTION_MUTE = "mute"
        @Volatile private var running = false

        /** Must be called while the app is in the foreground (microphone FGS rule). */
        fun start(ctx: Context) {
            if (running) return refresh(ctx)
            ContextCompat.startForegroundService(ctx, Intent(ctx, CallService::class.java))
        }

        /** Rebuilds the notification (mute state) of a running call. */
        fun refresh(ctx: Context) {
            if (running) ctx.startService(Intent(ctx, CallService::class.java))
        }

        fun stop(ctx: Context) {
            if (running) ctx.stopService(Intent(ctx, CallService::class.java))
            running = false
        }
    }
}
