package com.openminis.app.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.openminis.app.R
import java.io.Closeable

/** A token, not a chat id: draft promotion and overlapping sends cannot steal one another's hold. */
internal class SendPreparationHolds(
    driver: FgsStartGate.Driver,
    private val schedule: (Long, () -> Unit) -> Unit,
) {
    private val gate = FgsStartGate(driver)
    private val stops = mutableMapOf<Any, () -> Unit>()

    fun active() = gate.locked { stops.isNotEmpty() }

    fun begin(onStop: () -> Unit): Closeable = gate.locked {
        val token = Any()
        val lease = Closeable { release(token) }
        stops[token] = onStop
        try {
            // Dispatch in the tap's stack. No timer, IO hop or frame before this.
            if (gate.update(::active) == FgsStartGate.Outcome.REFUSED) {
                release(token)
            } else {
                // Never retain a VM in the timer. Expiry drops protection, not the user's work.
                schedule(WakeLockProgressCap.IDLE_GRACE_MS) { release(token) }
            }
        } catch (e: Exception) {
            release(token)
            Log.w("SendPreparation", "Protection unavailable: ${e.javaClass.simpleName}")
        }
        lease
    }

    private fun release(token: Any) = gate.locked {
        if (stops.remove(token) != null && stops.isEmpty()) gate.stop()
        Unit
    }

    fun answered(publish: () -> Unit = {}) = gate.locked {
        publish()
        gate.onStartAnswered(!active(), ::active)
    }
    fun refused() = gate.locked {
        gate.onStartUnanswerable()
        if (gate.pendingStarts == 0) stops.clear()
    }

    fun expireAll() = gate.locked { stops.clear(); gate.stop() }

    fun stopByUser() {
        val snapshot = gate.locked { stops.values.toList().also { expireAll() } }
        snapshot.forEach { cancel -> runCatching { cancel() } }
    }
}

/** Finite user-initiated file processing / upload preparation. Never use a playback type. */
internal class SendPreparationService : Service() {
    @Volatile private var answeredId = 0

    companion object : FgsStartGate.Driver {
        private const val CHANNEL = "agent_status"
        private const val ID = 9003
        private const val STOP = "com.openminis.app.STOP_SEND_PREPARATION"
        private var app: Context? = null
        @Volatile private var live: SendPreparationService? = null
        private val holds = SendPreparationHolds(this) { ms, block ->
            check(Handler(Looper.getMainLooper()).postDelayed({ block() }, ms))
        }

        internal fun begin(context: Context, onStop: () -> Unit): Closeable {
            app = context.applicationContext
            return holds.begin(onStop)
        }

        internal fun stopByUser() = holds.stopByUser()

        override fun dispatchStart(): Boolean {
            val context = app ?: return false
            return context.startForegroundService(Intent(context, SendPreparationService::class.java)) != null
        }
        override fun hasLive() = live != null
        override fun isLivePromoted() = live != null
        override fun refreshLive() = Unit
        override fun stopLiveIfNoStartInFlight(): Boolean {
            val instance = live ?: return false
            if (!runCatching { instance.stopSelfResult(instance.answeredId) }.getOrDefault(false)) return false
            if (live === instance) live = null
            return true
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            holds.stopByUser()
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        // Even an already-cancelled send must answer the accepted foreground start.
        try {
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(CHANNEL, getString(R.string.bg_service_channel_name), NotificationManager.IMPORTANCE_LOW)
                    .apply { setShowBadge(false) },
            )
            val stop = PendingIntent.getService(this, ID,
                Intent(this, SendPreparationService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
            val notification = NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle(getString(R.string.bg_service_notification_title))
                .setContentText(getString(R.string.backup_notif_running_text))
                .setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.bg_service_stop_action), stop)
                .build()
            ServiceCompat.startForeground(this, ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (e: Exception) {
            Log.w("SendPreparation", "Promotion refused: ${e.javaClass.simpleName}")
            holds.refused()
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        holds.answered {
            answeredId = startId
            live = this
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        holds.expireAll()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelfResult(startId)
    }

    @Deprecated("Use the typed timeout on API 35")
    override fun onTimeout(startId: Int) = onTimeout(startId, 0)

    override fun onDestroy() {
        if (live === this) live = null
        super.onDestroy()
    }
}
