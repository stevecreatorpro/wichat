package com.wichat.live

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.wichat.MainActivity
import com.wichat.R
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Keeps a broadcast running (and visible as a notification) when the app isn't on screen. */
@AndroidEntryPoint
class LiveService : LifecycleService() {
    enum class Role { BROADCAST, WATCH }

    @Inject lateinit var live: LiveController

    private var watching: Job? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_END) {
            live.stop()
            return START_NOT_STICKY
        }
        val broadcasting = intent?.getStringExtra(EXTRA_ROLE) == Role.BROADCAST.name
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Live video", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val end = PendingIntent.getService(this, 1, Intent(this, LiveService::class.java).setAction(ACTION_END), PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle(if (broadcasting) "You are live" else "Watching live video")
            .setContentText(if (broadcasting) "Your camera and microphone are on." else "Tap to go back to the video.")
            .setContentIntent(open)
            .addAction(0, if (broadcasting) "End broadcast" else "Stop watching", end)
            .setOngoing(true)
            .build()
        val types = when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.R -> ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            broadcasting -> ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            else -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        }
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, types)
        } catch (e: Exception) {
            Log.w("LiveService", "Can't keep the broadcast running in the background", e)
        }
        // Stops itself, and only after going to the foreground: Android crashes apps whose service
        // is stopped from outside before it got that far.
        watching?.cancel()
        watching = lifecycleScope.launch {
            live.state.first { !it.active }
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        live.stop()
    }

    companion object {
        private const val CHANNEL = "live"
        private const val NOTIFICATION_ID = 77
        private const val EXTRA_ROLE = "role"
        private const val ACTION_END = "com.wichat.LIVE_END"

        fun start(context: Context, role: Role) =
            ContextCompat.startForegroundService(context, Intent(context, LiveService::class.java).putExtra(EXTRA_ROLE, role.name))
    }
}
