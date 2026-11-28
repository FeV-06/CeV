package com.fev.cev.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.fev.cev.MainActivity
import com.fev.cev.R
import com.fev.cev.nativecore.NativeCore
import java.util.concurrent.atomic.AtomicBoolean

class CeVKeepAliveService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var lastHostLabel: String = "Desktop"
    private var lastTransport: String = ""

    private val idleDisconnectRunnable = Runnable {
        idleDisconnectedByService.set(true)
        NativeCore.nativeReleaseAll()
        NativeCore.nativeDisconnectIdle()
        NativeCore.nativeWakeEventPoller()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                handler.removeCallbacks(idleDisconnectRunnable)
                manualDisconnectRequested.set(true)
                idleDisconnectedByService.set(false)
                NativeCore.nativeReleaseAll()
                NativeCore.nativeDisconnect()
                NativeCore.nativeWakeEventPoller()
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                handler.removeCallbacks(idleDisconnectRunnable)
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_ENTER_BACKGROUND_GRACE -> {
                val idleSecs = intent.getIntExtra(EXTRA_IDLE_SECS, 30)
                handler.removeCallbacks(idleDisconnectRunnable)
                if (idleSecs > 0) {
                    val notif = buildNotification(
                        hostLabel = lastHostLabel,
                        statusText = "Idle disconnect in ${idleSecs}s",
                    )
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    nm?.notify(NOTIF_ID, notif)
                    handler.postDelayed(idleDisconnectRunnable, idleSecs * 1000L)
                }
                return START_NOT_STICKY
            }
            ACTION_CANCEL_BACKGROUND_GRACE -> {
                handler.removeCallbacks(idleDisconnectRunnable)
                val notif = buildNotification(
                    hostLabel = lastHostLabel,
                    statusText = if (lastTransport.isNotBlank()) "$lastTransport link active" else "Remote link active",
                )
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.notify(NOTIF_ID, notif)
                return START_NOT_STICKY
            }
        }

        handler.removeCallbacks(idleDisconnectRunnable)
        lastHostLabel = intent?.getStringExtra(EXTRA_HOST_LABEL)?.takeIf { it.isNotBlank() } ?: "Desktop"
        lastTransport = intent?.getStringExtra(EXTRA_TRANSPORT).orEmpty()

        val notif = buildNotification(
            hostLabel = lastHostLabel,
            statusText = if (lastTransport.isNotBlank()) "$lastTransport link active" else "Remote link active",
        )

        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIF_ID, notif, fgsType)
        return START_NOT_STICKY
    }

    private fun buildNotification(hostLabel: String, statusText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val openPi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val disconnectIntent = Intent(this, CeVKeepAliveService::class.java).apply {
            action = ACTION_DISCONNECT
        }
        val disconnectPi = PendingIntent.getService(
            this,
            1,
            disconnectIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("CeV · $hostLabel")
            .setContentText(statusText)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPi)
            .addAction(0, "Disconnect", disconnectPi)
            .build()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        handler.removeCallbacks(idleDisconnectRunnable)
        NativeCore.nativeReleaseAll()
        NativeCore.nativeDisconnect()
        NativeCore.nativeWakeEventPoller()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(idleDisconnectRunnable)
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "CeV Background Link",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "Keeps CeV connected briefly when switching apps"
                    setShowBadge(false)
                }
                nm.createNotificationChannel(ch)
            }
        }
    }

    companion object {
        private const val CHANNEL_ID = "cev_keepalive"
        private const val NOTIF_ID = 49152
        private const val ACTION_START = "com.fev.cev.action.KEEPALIVE_START"
        private const val ACTION_STOP = "com.fev.cev.action.KEEPALIVE_STOP"
        private const val ACTION_DISCONNECT = "com.fev.cev.action.KEEPALIVE_DISCONNECT"
        private const val ACTION_ENTER_BACKGROUND_GRACE = "com.fev.cev.action.ENTER_BG_GRACE"
        private const val ACTION_CANCEL_BACKGROUND_GRACE = "com.fev.cev.action.CANCEL_BG_GRACE"
        private const val EXTRA_HOST_LABEL = "host_label"
        private const val EXTRA_TRANSPORT = "transport"
        private const val EXTRA_IDLE_SECS = "idle_secs"

        val manualDisconnectRequested = AtomicBoolean(false)
        val idleDisconnectedByService = AtomicBoolean(false)

        fun start(context: Context, hostLabel: String, transport: String) {
            manualDisconnectRequested.set(false)
            idleDisconnectedByService.set(false)
            val intent = Intent(context, CeVKeepAliveService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_HOST_LABEL, hostLabel)
                putExtra(EXTRA_TRANSPORT, transport)
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }
        }

        fun enterBackgroundGrace(context: Context, idleSecs: Int) {
            val intent = Intent(context, CeVKeepAliveService::class.java).apply {
                action = ACTION_ENTER_BACKGROUND_GRACE
                putExtra(EXTRA_IDLE_SECS, idleSecs)
            }
            runCatching {
                context.startService(intent)
            }
        }

        fun cancelBackgroundGrace(context: Context) {
            val intent = Intent(context, CeVKeepAliveService::class.java).apply {
                action = ACTION_CANCEL_BACKGROUND_GRACE
            }
            runCatching {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, CeVKeepAliveService::class.java))
            }
        }
    }
}
