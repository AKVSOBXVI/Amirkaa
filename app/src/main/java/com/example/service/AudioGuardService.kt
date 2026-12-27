package com.example.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.aistudio.ghaddalbasar.khfpzm.audio.AudioAlertLevel
import com.aistudio.ghaddalbasar.khfpzm.audio.AudioContentAnalyzer
import com.example.MainActivity
import com.example.R
import com.example.data.SettingsRepository
import com.example.domain.model.AppSettings
import com.example.domain.model.AudioActionMode
import com.example.domain.model.AudioGuardAlert
import com.example.domain.model.AudioGuardStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Optional strictly-local foreground audio monitoring service (Sound Guard):
 * - Processes short PCM 16-bit buffers purely in RAM via [AudioContentAnalyzer].
 * - Zero audio recording to disk, zero network upload.
 * - Triggers vibration, alert notification, or reversible media mute/pause when enabled.
 */
class AudioGuardService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var settingsRepository: SettingsRepository
    private val analyzer = AudioContentAnalyzer()
    private var settings: AppSettings = AppSettings()
    private var settingsJob: Job? = null
    private var listenJob: Job? = null

    @Volatile
    private var isPaused = false
    private var audioRecord: AudioRecord? = null
    private var previousMediaVolume: Int? = null

    override fun onCreate() {
        super.onCreate()
        settingsRepository = SettingsRepository(applicationContext)
        createNotificationChannel()
        settingsJob = scope.launch {
            settingsRepository.settingsFlow.collect { updated ->
                settings = updated
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopGuard()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_PAUSE -> {
                isPaused = !isPaused
                _statusFlow.value = if (isPaused) AudioGuardStatus.PAUSED else AudioGuardStatus.LISTENING
                if (isPaused) _liveLevelFlow.value = 0f
                updateNotification()
                return START_STICKY
            }
            ACTION_TOGGLE_MUTE -> {
                if (_isMediaMutedFlow.value) {
                    restoreMediaVolume()
                } else {
                    muteMediaStream()
                }
                updateNotification()
                return START_STICKY
            }
            else -> {
                val hasMic = ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (!hasMic) {
                    _statusFlow.value = AudioGuardStatus.ERROR
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForegroundCompat()
                isPaused = false
                _statusFlow.value = AudioGuardStatus.LISTENING
                startListeningLoop()
                updateNotification()
            }
        }
        return START_STICKY
    }

    private fun startForegroundCompat() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startListeningLoop() {
        listenJob?.cancel()
        analyzer.reset()
        listenJob = scope.launch {
            val sampleRate = AudioContentAnalyzer.DEFAULT_SAMPLE_RATE_HZ
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) {
                _statusFlow.value = AudioGuardStatus.ERROR
                updateNotification()
                return@launch
            }
            val frameSamples = (sampleRate / 10).coerceAtLeast(1024) // 100ms local window
            val bufferSize = maxOf(minBuf, frameSamples * 2)

            val recorder = try {
                AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize
                )
            } catch (_: Throwable) {
                _statusFlow.value = AudioGuardStatus.ERROR
                updateNotification()
                return@launch
            }

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { recorder.release() }
                _statusFlow.value = AudioGuardStatus.ERROR
                updateNotification()
                return@launch
            }

            audioRecord = recorder
            val pcm = ShortArray(frameSamples)
            val audioMgr = getSystemService(AudioManager::class.java)

            try {
                recorder.startRecording()
                while (isActive) {
                    if (isPaused) {
                        delay(150L)
                        continue
                    }
                    val read = recorder.read(pcm, 0, pcm.size)
                    if (read <= 0) {
                        delay(40L)
                        continue
                    }
                    val now = SystemClock.elapsedRealtime()
                    val mediaActive = runCatching { audioMgr?.isMusicActive == true }.getOrDefault(false)
                    val res = analyzer.analyzeFrame(
                        pcmSamples = pcm,
                        sampleCount = read,
                        sensitivity = settings.audioSensitivity,
                        nowMs = now,
                        isMediaPlaying = mediaActive
                    )
                    _liveLevelFlow.value = res.normalizedLevel
                    _liveReasonFlow.value = res.reasonAr

                    if (res.shouldTriggerAction) {
                        _statusFlow.value = AudioGuardStatus.ALERTING
                        val actionDesc = performAlertAction(res.reasonAr, mediaActive)
                        _lastAlertFlow.value = AudioGuardAlert(
                            timestampMs = now,
                            rmsDb = res.rmsDb,
                            reasonAr = res.reasonAr,
                            actionTakenAr = actionDesc
                        )
                        updateNotification(alertText = "${res.reasonAr} • $actionDesc")
                    } else if (res.alertLevel != AudioAlertLevel.ALERT && _statusFlow.value == AudioGuardStatus.ALERTING) {
                        _statusFlow.value = AudioGuardStatus.LISTENING
                        updateNotification()
                    }
                }
            } catch (_: Throwable) {
                _statusFlow.value = AudioGuardStatus.ERROR
            } finally {
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
                if (audioRecord === recorder) audioRecord = null
            }
        }
    }

    private fun performAlertAction(reasonAr: String, mediaActive: Boolean): String {
        val actions = ArrayList<String>(2)
        if (settings.audioVibrateOnAlert) {
            triggerAlertVibration()
            actions.add("اهتزاز وتنبيه")
        }
        when (settings.audioActionMode) {
            AudioActionMode.ALERT_ONLY -> if (actions.isEmpty()) actions.add("تنبيه")
            AudioActionMode.MUTE_MEDIA -> {
                if (muteMediaStream()) actions.add("تم كتم الوسائط")
            }
            AudioActionMode.MUTE_AND_PAUSE -> {
                if (muteMediaStream()) actions.add("كتم")
                if (mediaActive && sendMediaPauseKey()) actions.add("إيقاف مؤقت للوسائط")
            }
        }
        return if (actions.isEmpty()) reasonAr else actions.joinToString(" + ")
    }

    private fun muteMediaStream(): Boolean = runCatching {
        val am = getSystemService(AudioManager::class.java) ?: return false
        val current = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (current > 0 && previousMediaVolume == null) {
            previousMediaVolume = current
        }
        am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
        _isMediaMutedFlow.value = true
        true
    }.getOrDefault(false)

    private fun restoreMediaVolume() {
        runCatching {
            val am = getSystemService(AudioManager::class.java) ?: return
            val target = previousMediaVolume ?: (am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) / 2).coerceAtLeast(1)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        }
        previousMediaVolume = null
        _isMediaMutedFlow.value = false
    }

    private fun sendMediaPauseKey(): Boolean = runCatching {
        val am = getSystemService(AudioManager::class.java) ?: return false
        val now = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
        true
    }.getOrDefault(false)

    private fun triggerAlertVibration() {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Vibrator::class.java)
            } ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(220L, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(220L)
            }
        }
    }

    private fun stopGuard() {
        listenJob?.cancel()
        listenJob = null
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
        if (_isMediaMutedFlow.value) {
            restoreMediaVolume()
        }
        _liveLevelFlow.value = 0f
        _liveReasonFlow.value = "متوقف"
        _statusFlow.value = AudioGuardStatus.STOPPED
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        settingsJob?.cancel()
        listenJob?.cancel()
        scope.cancel()
        runCatching { audioRecord?.release() }
        audioRecord = null
        if (_isMediaMutedFlow.value) restoreMediaVolume()
        _liveLevelFlow.value = 0f
        _statusFlow.value = AudioGuardStatus.STOPPED
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.audio_notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.audio_notif_channel_desc)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(alertText: String? = null): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val pauseIntent = PendingIntent.getService(
            this,
            11,
            Intent(this, AudioGuardService::class.java).setAction(ACTION_TOGGLE_PAUSE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val muteIntent = PendingIntent.getService(
            this,
            12,
            Intent(this, AudioGuardService::class.java).setAction(ACTION_TOGGLE_MUTE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            13,
            Intent(this, AudioGuardService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val contentText = alertText ?: getString(
            if (isPaused) R.string.audio_notif_paused else R.string.audio_notif_text
        )
        val muteLabel = getString(
            if (_isMediaMutedFlow.value) R.string.audio_notif_unmute else R.string.audio_notif_mute
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.audio_notif_title))
            .setContentText(contentText)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .addAction(0, getString(if (isPaused) R.string.shield_notif_resume else R.string.shield_notif_pause), pauseIntent)
            .addAction(0, muteLabel, muteIntent)
            .addAction(0, getString(R.string.audio_notif_stop), stopIntent)
            .build()
    }

    private fun updateNotification(alertText: String? = null) {
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification(alertText))
    }

    companion object {
        const val ACTION_START = "com.example.service.ACTION_START_AUDIO_GUARD"
        const val ACTION_STOP = "com.example.service.ACTION_STOP_AUDIO_GUARD"
        const val ACTION_TOGGLE_PAUSE = "com.example.service.ACTION_TOGGLE_AUDIO_PAUSE"
        const val ACTION_TOGGLE_MUTE = "com.example.service.ACTION_TOGGLE_AUDIO_MUTE"
        private const val CHANNEL_ID = "ghadd_audio_guard_channel"
        private const val NOTIFICATION_ID = 4402

        private val _statusFlow = MutableStateFlow(AudioGuardStatus.STOPPED)
        val statusFlow: StateFlow<AudioGuardStatus> = _statusFlow.asStateFlow()

        private val _liveLevelFlow = MutableStateFlow(0f)
        val liveLevelFlow: StateFlow<Float> = _liveLevelFlow.asStateFlow()

        private val _liveReasonFlow = MutableStateFlow("متوقف")
        val liveReasonFlow: StateFlow<String> = _liveReasonFlow.asStateFlow()

        private val _lastAlertFlow = MutableStateFlow<AudioGuardAlert?>(null)
        val lastAlertFlow: StateFlow<AudioGuardAlert?> = _lastAlertFlow.asStateFlow()

        private val _isMediaMutedFlow = MutableStateFlow(false)
        val isMediaMutedFlow: StateFlow<Boolean> = _isMediaMutedFlow.asStateFlow()
    }
}
