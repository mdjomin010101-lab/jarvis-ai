package com.example.voice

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
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Android Foreground Service (`foregroundServiceType="microphone"`) that keeps JARVIS AI voice
 * conversation, microphone capture, speech playback, and live WebSocket alive while the user
 * minimizes the app or uses other apps. Only stops when the user turns voice off or taps Stop.
 */
class JarvisVoiceForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_VOICE -> {
                _stopRequested.tryEmit(Unit)
                stopForegroundAndSelf()
                return START_NOT_STICKY
            }
            else -> {
                val statusText = intent?.getStringExtra(EXTRA_STATUS_TEXT)
                    ?: DEFAULT_STATUS_TEXT
                acquireWakeLockIfNeeded()
                val notification = buildVoiceNotification(this, statusText)
                val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else {
                    0
                }
                val started = runCatching {
                    ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
                }.isSuccess
                if (started) {
                    _isServiceRunning.value = true
                    return START_STICKY
                } else {
                    stopForegroundAndSelf()
                    return START_NOT_STICKY
                }
            }
        }
    }

    override fun onDestroy() {
        _isServiceRunning.value = false
        releaseWakeLock()
        super.onDestroy()
    }

    private fun stopForegroundAndSelf() {
        _isServiceRunning.value = false
        releaseWakeLock()
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    private fun acquireWakeLockIfNeeded() {
        if (wakeLock?.isHeld == true) return
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire(4 * 60 * 60 * 1000L) // Safety 4-hour cap, renewed while active
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        }
        wakeLock = null
    }

    companion object {
        const val CHANNEL_ID = "jarvis_voice_bg_channel"
        const val NOTIFICATION_ID = 7001
        const val ACTION_START_OR_UPDATE = "com.example.voice.ACTION_START_OR_UPDATE"
        const val ACTION_STOP_VOICE = "com.example.voice.ACTION_STOP_VOICE"
        const val EXTRA_STATUS_TEXT = "extra_status_text"
        const val DEFAULT_STATUS_TEXT = "Listening & guiding in background — tap Stop to turn off"
        private const val WAKE_LOCK_TAG = "JarvisAI:BackgroundVoiceWakeLock"

        private val _stopRequested = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        val stopRequested: SharedFlow<Unit> = _stopRequested.asSharedFlow()

        private val _isServiceRunning = MutableStateFlow(false)
        val isServiceRunning: StateFlow<Boolean> = _isServiceRunning.asStateFlow()

        fun startOrUpdate(context: Context, statusText: String = DEFAULT_STATUS_TEXT) {
            val appCtx = context.applicationContext
            ensureNotificationChannel(appCtx)
            val intent = Intent(appCtx, JarvisVoiceForegroundService::class.java).apply {
                action = ACTION_START_OR_UPDATE
                putExtra(EXTRA_STATUS_TEXT, statusText)
            }
            runCatching {
                ContextCompat.startForegroundService(appCtx, intent)
            }
        }

        fun stopService(context: Context) {
            val appCtx = context.applicationContext
            _isServiceRunning.value = false
            runCatching {
                appCtx.stopService(Intent(appCtx, JarvisVoiceForegroundService::class.java))
            }
        }

        fun ensureNotificationChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    ?: return
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    val channel = NotificationChannel(
                        CHANNEL_ID,
                        context.getString(R.string.voice_service_channel_name),
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        description = "Keeps JARVIS AI voice active while you use other apps"
                        setShowBadge(false)
                        setSound(null, null)
                        enableVibration(false)
                    }
                    nm.createNotificationChannel(channel)
                }
            }
        }

        fun buildVoiceNotification(context: Context, statusText: String): Notification {
            ensureNotificationChannel(context)

            val openAppIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openPendingIntent = PendingIntent.getActivity(
                context,
                101,
                openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val stopIntent = Intent(context, JarvisVoiceForegroundService::class.java).apply {
                action = ACTION_STOP_VOICE
            }
            val stopPendingIntent = PendingIntent.getService(
                context,
                102,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher_round)
                .setContentTitle(context.getString(R.string.voice_service_notification_title))
                .setContentText(statusText)
                .setStyle(NotificationCompat.BigTextStyle().bigText(statusText))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setContentIntent(openPendingIntent)
                .addAction(
                    android.R.drawable.ic_media_pause,
                    context.getString(R.string.voice_service_stop_action),
                    stopPendingIntent
                )
                .build()
        }
    }
}
