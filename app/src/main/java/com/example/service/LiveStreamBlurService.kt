package com.example.service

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
import androidx.core.app.NotificationCompat
import com.aistudio.ghaddalbasar.khfpzm.ai.BlurRenderMode
import com.example.MainActivity
import com.example.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class LiveStreamAppOption(
    val id: String,
    val labelAr: String,
    val packageName: String? = null
)

/**
 * Foreground service keeping local on-device Live Stream Blur Camera status visible
 * with one-tap stop control, per-app explicit permission tracking, and instant
 * face-blur on/off selection. Performs zero network upload or remote streaming.
 */
class LiveStreamBlurService : Service() {

    companion object {
        const val CHANNEL_ID = "live_stream_blur_channel"
        const val NOTIFICATION_ID = 3009
        const val ACTION_START = "com.example.action.LIVE_STREAM_START"
        const val ACTION_STOP = "com.example.action.LIVE_STREAM_STOP"
        const val ACTION_SWITCH_CAMERA = "com.example.action.LIVE_STREAM_SWITCH_CAMERA"
        const val ACTION_SET_MODE = "com.example.action.LIVE_STREAM_SET_MODE"
        const val EXTRA_RENDER_MODE = "extra_render_mode"
        const val EXTRA_FACE_BLUR_ENABLED = "extra_face_blur_enabled"
        const val EXTRA_APP_ID = "extra_app_id"

        val LIVE_STREAM_APP_CATALOG: List<LiveStreamAppOption> = listOf(
            LiveStreamAppOption("tiktok", "TikTok", "com.zhiliaoapp.musically"),
            LiveStreamAppOption("instagram", "Instagram", "com.instagram.android"),
            LiveStreamAppOption("youtube", "YouTube", "com.google.android.youtube"),
            LiveStreamAppOption("facebook", "Facebook", "com.facebook.katana"),
            LiveStreamAppOption("snapchat", "Snapchat", "com.snapchat.android"),
            LiveStreamAppOption("other", "تطبيق بث آخر", null)
        )

        private val _isStreamingFlow = MutableStateFlow(false)
        val isStreamingFlow: StateFlow<Boolean> = _isStreamingFlow.asStateFlow()

        private val _isFrontCameraFlow = MutableStateFlow(true)
        val isFrontCameraFlow: StateFlow<Boolean> = _isFrontCameraFlow.asStateFlow()

        private val _renderModeFlow = MutableStateFlow(BlurRenderMode.MEDIATOR_CONTOUR)
        val renderModeFlow: StateFlow<BlurRenderMode> = _renderModeFlow.asStateFlow()

        private val _faceBlurEnabledFlow = MutableStateFlow(true)
        val faceBlurEnabledFlow: StateFlow<Boolean> = _faceBlurEnabledFlow.asStateFlow()

        private val _activeLiveAppFlow = MutableStateFlow<String?>(null)
        val activeLiveAppFlow: StateFlow<String?> = _activeLiveAppFlow.asStateFlow()

        private val _permittedLiveAppsFlow = MutableStateFlow<Set<String>>(emptySet())
        val permittedLiveAppsFlow: StateFlow<Set<String>> = _permittedLiveAppsFlow.asStateFlow()

        fun start(
            context: Context,
            mode: BlurRenderMode = _renderModeFlow.value,
            faceBlurEnabled: Boolean = _faceBlurEnabledFlow.value,
            appId: String? = _activeLiveAppFlow.value
        ) {
            _faceBlurEnabledFlow.value = faceBlurEnabled
            _activeLiveAppFlow.value = appId
            val intent = Intent(context, LiveStreamBlurService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RENDER_MODE, mode.name)
                putExtra(EXTRA_FACE_BLUR_ENABLED, faceBlurEnabled)
                if (appId != null) putExtra(EXTRA_APP_ID, appId)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, LiveStreamBlurService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun toggleCamera() {
            _isFrontCameraFlow.value = !_isFrontCameraFlow.value
        }

        fun setRenderMode(mode: BlurRenderMode) {
            _renderModeFlow.value = mode
        }

        fun setFaceBlurEnabled(enabled: Boolean) {
            _faceBlurEnabledFlow.value = enabled
        }

        fun setActiveLiveApp(appId: String?) {
            _activeLiveAppFlow.value = appId
        }

        fun syncPermittedApps(apps: Set<String>) {
            _permittedLiveAppsFlow.value = apps
            val active = _activeLiveAppFlow.value
            if (active != null && active !in apps) {
                _activeLiveAppFlow.value = null
            }
        }

        fun resolveAppLabel(appId: String?): String =
            LIVE_STREAM_APP_CATALOG.firstOrNull { it.id == appId }?.labelAr ?: "معاينة داخلية"
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                _isStreamingFlow.value = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SWITCH_CAMERA -> {
                _isFrontCameraFlow.value = !_isFrontCameraFlow.value
            }
            ACTION_SET_MODE -> {
                val modeName = intent.getStringExtra(EXTRA_RENDER_MODE)
                val parsed = runCatching { BlurRenderMode.valueOf(modeName ?: "") }.getOrNull()
                if (parsed != null) _renderModeFlow.value = parsed
            }
            ACTION_START, null -> {
                val modeName = intent?.getStringExtra(EXTRA_RENDER_MODE)
                val parsed = runCatching { BlurRenderMode.valueOf(modeName ?: "") }.getOrNull()
                if (parsed != null) _renderModeFlow.value = parsed
                if (intent != null && intent.hasExtra(EXTRA_FACE_BLUR_ENABLED)) {
                    _faceBlurEnabledFlow.value = intent.getBooleanExtra(EXTRA_FACE_BLUR_ENABLED, true)
                }
                if (intent != null && intent.hasExtra(EXTRA_APP_ID)) {
                    _activeLiveAppFlow.value = intent.getStringExtra(EXTRA_APP_ID)
                }
                _isStreamingFlow.value = true
                startAsForeground()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        _isStreamingFlow.value = false
        super.onDestroy()
    }

    private fun startAsForeground() {
        val notification = buildNotification()
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }.onFailure {
            runCatching { startForeground(NOTIFICATION_ID, notification) }
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, LiveStreamBlurService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.live_notif_title))
            .setContentText(getString(R.string.live_notif_text))
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.live_notif_stop), stopIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.live_notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.live_notif_channel_desc)
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }
}
