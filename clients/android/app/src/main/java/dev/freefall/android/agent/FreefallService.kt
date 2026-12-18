package dev.freefall.android.agent

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import dev.freefall.android.FreefallApp
import dev.freefall.android.R
import dev.freefall.android.ui.MainActivity

/**
 * Keeps Freefall running while you use other apps: the brain, the session and
 * screen capture live as long as this foreground service, which always shows
 * a notification with Quit.
 */
class FreefallService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    /** The foreground types this service runs with now. */
    private var types = 0

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_QUIT -> {
                FreefallApp.get().controller.stop()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_MIC -> {
                // Microphone allowed after Start, and the app is in front now: add the type,
                // or Android gives the mic only silence while another app is in front.
                if (types and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE == 0 &&
                    checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    try {
                        foreground(types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                        types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    } catch (_: Exception) {
                    }
                }
                micType = types and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0
            }
            else -> {
                val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
                @Suppress("DEPRECATION")
                val data: Intent? = intent?.getParcelableExtra(EXTRA_DATA)
                // specialUse exists from Android 14; before it a service needs no type.
                types = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
                if (data != null) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
                try {
                    foreground(types)
                } catch (e: Exception) {
                    // Without the microphone type (started while not in front): try without it.
                    types = types and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE.inv()
                    foreground(types)
                }
                micType = types and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0
                var projection: MediaProjection? = null
                if (data != null) {
                    projection = try {
                        getSystemService(MediaProjectionManager::class.java).getMediaProjection(code, data)
                    } catch (e: Exception) {
                        null
                    }
                }
                FreefallApp.get().controller.start(projection)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        micType = false
        FreefallApp.get().controller.let { if (it.active) it.stop() }
        super.onDestroy()
    }

    private fun foreground(types: Int) {
        if (types == 0) startForeground(NOTIFICATION_ID, notification())
        else startForeground(NOTIFICATION_ID, notification(), types)
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Freefall running", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while Freefall can see the screen"
            })
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getBroadcast(this, 1, Intent(this, StopReceiver::class.java).setAction(StopReceiver.ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val quit = PendingIntent.getService(this, 2, Intent(this, FreefallService::class.java).setAction(ACTION_QUIT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_freefall)
            .setContentTitle("Freefall is running")
            .setContentText("It can see your screen. Volume down twice stops it.")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .addAction(Notification.Action.Builder(null, "Quit", quit).build())
            .apply { if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE) }
            .build()
    }

    companion object {
        const val ACTION_QUIT = "dev.freefall.android.QUIT"
        const val ACTION_MIC = "dev.freefall.android.MIC"
        /** The running service may use the microphone while other apps are in front. */
        @Volatile var micType = false
            private set
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val CHANNEL = "running"
        private const val NOTIFICATION_ID = 1

        fun start(ctx: Context, code: Int, data: Intent?) {
            val i = Intent(ctx, FreefallService::class.java).putExtra(EXTRA_CODE, code)
            if (data != null) i.putExtra(EXTRA_DATA, data)
            ctx.startForegroundService(i)
        }

        /** Call while the app is in front, after the microphone was allowed. */
        fun refreshMic(ctx: Context) {
            if (micType || !FreefallApp.get().controller.active) return
            ctx.startService(Intent(ctx, FreefallService::class.java).setAction(ACTION_MIC))
        }

        fun quit(ctx: Context) {
            ctx.startService(Intent(ctx, FreefallService::class.java).setAction(ACTION_QUIT))
        }
    }
}
