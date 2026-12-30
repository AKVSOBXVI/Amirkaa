package com.example.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Choreographer
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.aistudio.ghaddalbasar.khfpzm.ai.BlurRenderMode
import com.aistudio.ghaddalbasar.khfpzm.ai.FocusedBlurMask
import com.aistudio.ghaddalbasar.khfpzm.ai.GroupedBlurRegion
import com.aistudio.ghaddalbasar.khfpzm.ai.MultiPersonMaskGrouper
import com.aistudio.ghaddalbasar.khfpzm.ai.SingleLayerBlurCoordinator
import com.aistudio.ghaddalbasar.khfpzm.ai.SingleLayerFrame
import com.aistudio.ghaddalbasar.khfpzm.ai.SmartLockState
import com.aistudio.ghaddalbasar.khfpzm.ai.SmartLockTracker
import com.aistudio.ghaddalbasar.khfpzm.guard.AiFaceGuard
import com.aistudio.ghaddalbasar.khfpzm.guard.AiFaceGuardAction
import com.aistudio.ghaddalbasar.khfpzm.guard.AiFaceGuardSnapshot
import com.aistudio.ghaddalbasar.khfpzm.guard.FaceGuardObservation
import com.example.MainActivity
import com.example.R
import com.example.ai.BlurRenderer
import com.example.ai.PersonDetectorEngine
import com.example.data.SettingsRepository
import com.example.domain.model.AppSettings
import com.example.domain.model.BlurStyle
import com.example.domain.model.ScreenShieldStatus
import com.example.shared.AdaptiveResolutionController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Single-command live Screen Shield overlay service:
 * - Captures screen frames via MediaProjection off the render thread.
 * - Detects and filters targets via [PersonDetectorEngine] + [FocusedGenderBlurEngine]
 *   with isolated Female/Male auditors and OVERRIDE_LINGERIE_BODY priority.
 * - Renders soft feathered Gaussian masks on ONE layer (`LAYER_A`) synchronized via
 *   a ~100 Hz VSYNC-aligned loop with dead-zone freeze, reversal snap, and zero ghost masks.
 */
class ScreenShieldService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var settingsRepository: SettingsRepository
    private var detector: PersonDetectorEngine? = null
    private var settings: AppSettings = AppSettings()
    private var settingsJob: Job? = null

    private var windowManager: WindowManager? = null
    private var overlayView: SingleLayerBlurOverlayView? = null
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private val isProcessingFrame = AtomicBoolean(false)
    private var isPaused = false

    private val coordinators = ConcurrentHashMap<String, SingleLayerBlurCoordinator>()
    private val activeOverrideById = ConcurrentHashMap<String, Boolean>()
    private val smartLockTracker = SmartLockTracker()
    private val aiFaceGuard = AiFaceGuard()
    private val opticalFlow = com.aistudio.ghaddalbasar.khfpzm.ai.OpticalFlowFaceTracker()
    private val auditCadence = com.example.shared.ScreenReadAuditCadenceController()
    private val holdLockAbsence = com.example.shared.HoldLockAbsenceController()
    private val activeFullBodyById = ConcurrentHashMap<String, Boolean>()
    @Volatile
    private var lastVerifiedMasks: List<FocusedBlurMask> = emptyList()
    private val adaptiveResolution = AdaptiveResolutionController(baseWidth = 960, minWidth = 384)
    @Volatile
    private var lastInferenceMs: Long = 0L
    @Volatile
    private var lastMotionSpeedNorm: Float = 0f
    @Volatile
    private var smartLockManuallyDisabled: Boolean = false

    override fun onCreate() {
        super.onCreate()
        settingsRepository = SettingsRepository(applicationContext)
        detector = PersonDetectorEngine(applicationContext)
        windowManager = getSystemService(WindowManager::class.java)
        createNotificationChannel()

        settingsJob = scope.launch {
            settingsRepository.settingsFlow.collect { updated ->
                val wasLockedSetting = settings.smartLockEnabled
                settings = updated
                if (updated.smartLockEnabled && !wasLockedSetting && !smartLockTracker.isLocked && smartLockTracker.currentState == SmartLockState.UNLOCKED) {
                    smartLockTracker.lock()
                    _smartLockStateFlow.value = smartLockTracker.currentState
                } else if (!updated.smartLockEnabled && wasLockedSetting) {
                    smartLockTracker.unlock()
                    _lockedTrackIdFlow.value = null
                    _smartLockStateFlow.value = SmartLockState.UNLOCKED
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopShield()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_PAUSE -> {
                isPaused = !isPaused
                _statusFlow.value = if (isPaused) ScreenShieldStatus.PAUSED else ScreenShieldStatus.RUNNING
                if (isPaused) {
                    coordinators.clear()
                    activeFullBodyById.clear()
                    holdLockAbsence.reset()
                    lastVerifiedMasks = emptyList()
                    mainHandler.post { overlayView?.clearMasks() }
                }
                updateNotification()
                return START_STICKY
            }
            ACTION_SWITCH_RENDER_MODE -> {
                val requestedModeName = intent.getStringExtra(EXTRA_RENDER_MODE)
                val requestedMode = requestedModeName?.let { name ->
                    runCatching { BlurRenderMode.valueOf(name) }.getOrNull()
                }
                val nextMode = requestedMode ?: if (_renderModeFlow.value == BlurRenderMode.SHIELD_BOX) {
                    BlurRenderMode.MEDIATOR_CONTOUR
                } else {
                    BlurRenderMode.SHIELD_BOX
                }
                _renderModeFlow.value = nextMode
                mainHandler.post { overlayView?.setRenderMode(nextMode) }
                updateNotification()
                return START_STICKY
            }
            ACTION_TOGGLE_SMART_LOCK -> {
                if (smartLockTracker.currentState == SmartLockState.UNLOCKED) {
                    smartLockManuallyDisabled = false
                    smartLockTracker.lock()
                } else {
                    smartLockManuallyDisabled = true
                    smartLockTracker.unlock()
                    _lockedTrackIdFlow.value = null
                }
                _smartLockStateFlow.value = smartLockTracker.currentState
                updateNotification()
                return START_STICKY
            }
            ACTION_UNLOCK_SMART_LOCK -> {
                smartLockManuallyDisabled = true
                smartLockTracker.unlock()
                _lockedTrackIdFlow.value = null
                _smartLockStateFlow.value = SmartLockState.UNLOCKED
                updateNotification()
                return START_STICKY
            }
            else -> {
                startForegroundCompat()
                val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
                val dataIntent: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent?.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                val launchPkg = intent?.getStringExtra(EXTRA_LAUNCH_PACKAGE)
                if (resultCode == Activity.RESULT_OK && dataIntent != null) {
                    attachOverlayIfNeeded()
                    overlayView?.setRenderMode(_renderModeFlow.value)
                    startProjection(resultCode, dataIntent)
                    isPaused = false
                    _statusFlow.value = ScreenShieldStatus.RUNNING
                    updateNotification()
                    if (!launchPkg.isNullOrBlank()) {
                        mainHandler.postDelayed({
                            runCatching {
                                packageManager.getLaunchIntentForPackage(launchPkg)?.apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    startActivity(this)
                                }
                            }
                        }, 250L)
                    }
                } else {
                    _statusFlow.value = ScreenShieldStatus.ERROR
                    stopShield()
                }
            }
        }
        return START_STICKY
    }

    private fun startForegroundCompat() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun attachOverlayIfNeeded() {
        if (overlayView != null) return
        val wm = windowManager ?: return
        val view = SingleLayerBlurOverlayView(this)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
        runCatching {
            wm.addView(view, params)
            overlayView = view
        }
    }

    private fun startProjection(resultCode: Int, data: Intent) {
        stopProjection()
        val mgr = getSystemService(MediaProjectionManager::class.java) ?: return
        val projection = mgr.getMediaProjection(resultCode, data) ?: return
        mediaProjection = projection
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                mainHandler.post { stopShield() }
            }
        }, mainHandler)

        val dm = getSystemService(DisplayManager::class.java)
        val display = dm?.getDisplay(android.view.Display.DEFAULT_DISPLAY)
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display?.getRealMetrics(metrics)
        val w = metrics.widthPixels.coerceAtLeast(360)
        val h = metrics.heightPixels.coerceAtLeast(640)
        val density = metrics.densityDpi.coerceAtLeast(160)

        // Downscale capture slightly for crisp real-time ML throughput while keeping overlay full-screen.
        val scale = if (max(w, h) > 960) 960f / max(w, h).toFloat() else 1f
        val capW = max(180, (w * scale).roundToInt())
        val capH = max(320, (h * scale).roundToInt())

        val reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 3)
        imageReader = reader
        reader.setOnImageAvailableListener({ ir ->
            val image = runCatching { ir.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            if (isPaused || !isProcessingFrame.compareAndSet(false, true)) {
                image.close()
                return@setOnImageAvailableListener
            }
            val bitmap = try {
                val plane = image.planes[0]
                val rowStride = plane.rowStride
                val pixelStride = plane.pixelStride
                val rowPadding = rowStride - pixelStride * image.width
                val raw = Bitmap.createBitmap(
                    image.width + rowPadding / pixelStride,
                    image.height,
                    Bitmap.Config.ARGB_8888
                )
                raw.copyPixelsFromBuffer(plane.buffer)
                if (rowPadding > 0) {
                    val cropped = Bitmap.createBitmap(raw, 0, 0, image.width, image.height)
                    if (cropped !== raw) raw.recycle()
                    cropped
                } else {
                    raw
                }
            } catch (_: Throwable) {
                null
            } finally {
                image.close()
            }

            if (bitmap == null) {
                isProcessingFrame.set(false)
                return@setOnImageAvailableListener
            }

            val currentSettings = settings
            scope.launch {
                var detectBitmap: Bitmap? = null
                try {
                    val engine = detector ?: return@launch
                    val startMs = SystemClock.elapsedRealtime()
                    val targetDetW = adaptiveResolution.currentWidth.coerceIn(320, bitmap.width)
                    detectBitmap = if (targetDetW < bitmap.width) {
                        val s = targetDetW.toFloat() / bitmap.width.toFloat()
                        val detH = max(160, (bitmap.height * s).roundToInt())
                        runCatching { Bitmap.createScaledBitmap(bitmap, targetDetW, detH, true) }.getOrNull() ?: bitmap
                    } else {
                        bitmap
                    }
                    val lumaInfo = opticalFlow.captureLumaFrame(bitmap)
                    val activeTrackKeys = lastVerifiedMasks.map { it.trackingId.toString() }
                    val needsDeepAudit = lastVerifiedMasks.isEmpty() ||
                        auditCadence.shouldRunDeepAudit(startMs, activeTrackKeys)

                    val effectiveMasks: List<FocusedBlurMask> = if (needsDeepAudit) {
                        val result = runCatching {
                            engine.detectMasks(
                                bitmap = detectBitmap,
                                personFilter = currentSettings.personFilter,
                                blurTarget = currentSettings.blurTarget,
                                isStaticFrame = false,
                                nowMs = startMs,
                                femaleAuditThreshold = currentSettings.femaleAuditThreshold,
                                maleAuditThreshold = currentSettings.maleAuditThreshold
                            )
                        }.getOrNull() ?: return@launch
                        val freshMasks = result.masks
                        val freshlySeenIds = freshMasks.map { it.trackingId.toString() }.toSet()
                        val previousById = lastVerifiedMasks.associateBy { it.trackingId.toString() }
                        val retainedIds = holdLockAbsence.resolveRetainedIds(
                            freshlySeenIds = freshlySeenIds,
                            previouslyHeldIds = previousById.keys
                        )
                        val mergedMasks = ArrayList<FocusedBlurMask>(retainedIds.size)
                        mergedMasks.addAll(freshMasks)
                        for (heldId in retainedIds) {
                            if (heldId !in freshlySeenIds) {
                                previousById[heldId]?.let { mergedMasks.add(it) }
                            }
                        }
                        auditCadence.pruneMissingTracks(retainedIds)
                        auditCadence.recordDeepAudit(startMs, retainedIds)
                        lastVerifiedMasks = mergedMasks
                        mergedMasks
                    } else {
                        // Fast zero-delay optical-flow shift between 1800ms background deep audits.
                        val shifted = lastVerifiedMasks.map { m ->
                            val disp = if (lumaInfo != null) {
                                opticalFlow.trackDisplacement(lumaInfo.first, lumaInfo.second.first, lumaInfo.second.second, m.targetNormBounds)
                            } else {
                                com.aistudio.ghaddalbasar.khfpzm.ai.OpticalFlowFaceTracker.FrameDisplacement(0f, 0f, 0f)
                            }
                            val moved = opticalFlow.shiftRect(m.targetNormBounds, disp)
                            m.copy(
                                targetNormBounds = moved,
                                targetNormContour = SingleLayerBlurCoordinator.transformContour(m.targetNormContour, m.targetNormBounds, moved)
                            )
                        }
                        lastVerifiedMasks = shifted
                        shifted
                    }
                    lumaInfo?.let { opticalFlow.updateReferenceLuma(it.first, it.second.first, it.second.second) }

                    val elapsedMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
                    lastInferenceMs = elapsedMs
                    val frameMaxSpeed = effectiveMasks.maxOfOrNull {
                        kotlin.math.hypot(it.velocityX.toDouble(), it.velocityY.toDouble()).toFloat()
                    } ?: lastMotionSpeedNorm * 0.5f
                    lastMotionSpeedNorm = frameMaxSpeed
                    adaptiveResolution.recommendWidth(elapsedMs, frameMaxSpeed)
                    applyDetectedMasks(effectiveMasks, currentSettings, bitmap)
                } finally {
                    val det = detectBitmap
                    if (det != null && det !== bitmap && !det.isRecycled) det.recycle()
                    if (!bitmap.isRecycled) bitmap.recycle()
                    isProcessingFrame.set(false)
                }
            }
        }, mainHandler)

        virtualDisplay = projection.createVirtualDisplay(
            "GhaddScreenShield",
            capW,
            capH,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            mainHandler
        )
    }

    private fun applyDetectedMasks(
        masks: List<FocusedBlurMask>,
        currentSettings: AppSettings,
        sourceBitmap: Bitmap
    ) {
        val nowMs = SystemClock.elapsedRealtime()
        val freshById = LinkedHashMap<String, FocusedBlurMask>(masks.size)
        for (mask in masks) {
            val tid = mask.trackingId
            if (!SingleLayerBlurCoordinator.isRealTrackId(tid.toString())) continue
            if (!SingleLayerBlurCoordinator.isValidFiniteNonEmptyRect(mask.targetNormBounds)) continue
            freshById[tid.toString()] = mask
        }

        val activeFrames = ArrayList<SingleLayerFrame>(freshById.size + coordinators.size)
        val guardObservations = ArrayList<FaceGuardObservation>(freshById.size)
        for ((tid, mask) in freshById) {
            guardObservations.add(
                FaceGuardObservation(
                    trackId = mask.trackingId,
                    normBounds = mask.targetNormBounds,
                    gender = mask.gender,
                    confidence = mask.appearanceConfidence,
                    isRevealingOverride = mask.isOverrideLingerieBody,
                    beardMustacheScore = mask.beardMustacheScore
                )
            )
            val coord = coordinators.getOrPut(tid) {
                SingleLayerBlurCoordinator(holdTimeoutMs = HOLD_LOCK_TIMEOUT_MS)
            }
            activeOverrideById[tid] = mask.isOverrideLingerieBody
            activeFullBodyById[tid] = mask.isOverrideLingerieBody ||
                mask.blurMode == com.aistudio.ghaddalbasar.khfpzm.audit.BlurMode.BODY
            val frame = coord.step(
                trackId = tid,
                detectedBounds = mask.targetNormBounds,
                nowMs = nowMs,
                isStaticFrame = mask.isStaticFrozen,
                isOverrideLingerieBody = mask.isOverrideLingerieBody,
                rollAngleDeg = mask.headEulerAngleZ,
                yawAngleDeg = mask.headEulerAngleY,
                contour = mask.targetNormContour
            )
            if (frame != null) activeFrames.add(frame)
        }

        val it = coordinators.entries.iterator()
        while (it.hasNext()) {
            val (tid, coord) = it.next()
            if (tid in freshById) continue
            val frame = coord.step(
                trackId = tid,
                detectedBounds = null,
                nowMs = nowMs,
                isOverrideLingerieBody = activeOverrideById[tid] == true
            )
            if (frame != null) {
                activeFrames.add(frame)
            } else {
                it.remove()
                activeOverrideById.remove(tid)
                activeFullBodyById.remove(tid)
            }
        }

        // Independent second auditing AI (single-layer mode; zero A/B switching).
        val activeIds = activeFrames.mapNotNull { it.trackId.toIntOrNull() }
        val activeBounds = activeFrames.mapNotNull { frame ->
            frame.trackId.toIntOrNull()?.let { it to frame.unifiedBounds }
        }.toMap()
        val guardCommands = aiFaceGuard.evaluate(
            AiFaceGuardSnapshot(
                timestampMs = nowMs,
                personFilter = currentSettings.personFilter,
                observations = guardObservations,
                activeTrackIds = activeIds,
                activeBounds = activeBounds,
                isStaticFrame = false
            )
        )
        val repairedFrames = applyGuardCommands(activeFrames, guardCommands)
        val activeRenderMode = _renderModeFlow.value
        val lockActive = settings.smartLockEnabled ||
            smartLockTracker.currentState != SmartLockState.UNLOCKED ||
            (activeRenderMode == BlurRenderMode.SHIELD_BOX && !smartLockManuallyDisabled)
        val groupedRegions: List<GroupedBlurRegion>
        if (lockActive) {
            if (smartLockTracker.currentState == SmartLockState.UNLOCKED) {
                smartLockTracker.lock()
            }
            val lockOutput = smartLockTracker.step(
                frames = repairedFrames,
                nowMs = nowMs,
                blurOthers = currentSettings.smartLockBlurOthers
            )
            _lockedTrackIdFlow.value = lockOutput.lockedTrackId
            _smartLockStateFlow.value = lockOutput.state
            val otherGroups = MultiPersonMaskGrouper.groupSingleLayerFrames(lockOutput.otherFrames)
            val lockedFrame = lockOutput.lockedFrame
            groupedRegions = if (lockedFrame != null) {
                val lockedGroup = GroupedBlurRegion(
                    groupId = "smart_lock_${lockedFrame.trackId}",
                    memberIds = listOf(lockedFrame.trackId),
                    bounds = RectF(lockedFrame.unifiedBounds),
                    contour = lockedFrame.contour,
                    isMergedGroup = false,
                    isOverrideLingerieBody = lockedFrame.isOverrideLingerieBody,
                    requiredIntensity = if (lockedFrame.isOverrideLingerieBody) 1.0f else currentSettings.blurIntensity,
                    isStaticFrozen = lockedFrame.isStaticFrozen,
                    velocityX = lockedFrame.velocityX,
                    velocityY = lockedFrame.velocityY,
                    rollAngleDeg = lockedFrame.rollAngleDeg,
                    yawAngleDeg = lockedFrame.yawAngleDeg,
                    velocityW = lockedFrame.velocityW,
                    velocityH = lockedFrame.velocityH,
                    isSmartLocked = true,
                    isFullBody = lockedFrame.isOverrideLingerieBody || activeFullBodyById[lockedFrame.trackId] == true
                )
                otherGroups.map { g ->
                    g.copy(isFullBody = g.isFullBody || g.memberIds.any { activeFullBodyById[it] == true })
                } + lockedGroup
            } else {
                otherGroups.map { g ->
                    g.copy(isFullBody = g.isFullBody || g.memberIds.any { activeFullBodyById[it] == true })
                }
            }
        } else {
            _lockedTrackIdFlow.value = null
            _smartLockStateFlow.value = SmartLockState.UNLOCKED
            groupedRegions = MultiPersonMaskGrouper.groupSingleLayerFrames(repairedFrames).map { g ->
                g.copy(isFullBody = g.isFullBody || g.memberIds.any { activeFullBodyById[it] == true })
            }
        }

        // Compute natural feathered hazy box bitmaps (for Shield Mode / Smart Lock) & uniform color off the UI thread.
        val colorMap = HashMap<String, Int>(groupedRegions.size)
        val patchMap = HashMap<String, Bitmap>(groupedRegions.size)
        val hasSource = !sourceBitmap.isRecycled && sourceBitmap.width > 2 && sourceBitmap.height > 2
        val bw = sourceBitmap.width.toFloat()
        val bh = sourceBitmap.height.toFloat()
        for (group in groupedRegions) {
            val b = group.bounds
            val left = if (hasSource) (b.left * bw).roundToInt().coerceIn(0, sourceBitmap.width - 1) else 0
            val top = if (hasSource) (b.top * bh).roundToInt().coerceIn(0, sourceBitmap.height - 1) else 0
            val right = if (hasSource) (b.right * bw).roundToInt().coerceIn(left + 1, sourceBitmap.width) else 1
            val bottom = if (hasSource) (b.bottom * bh).roundToInt().coerceIn(top + 1, sourceBitmap.height) else 1
            val rw = right - left
            val rh = bottom - top
            colorMap[group.groupId] = if (activeRenderMode == BlurRenderMode.MEDIATOR_CONTOUR && !group.isSmartLocked && !group.isFullBody && !group.isOverrideLingerieBody) {
                BlurRenderer.computeSkinToneHazeColor(
                    source = if (hasSource) sourceBitmap else null,
                    left = left,
                    top = top,
                    safeW = rw,
                    safeH = rh,
                    grayscale = currentSettings.grayscaleBlur
                )
            } else {
                BlurRenderer.computeUniformBrownGrayColor(
                    source = if (hasSource) sourceBitmap else null,
                    left = left,
                    top = top,
                    safeW = rw,
                    safeH = rh,
                    grayscale = currentSettings.grayscaleBlur
                )
            }
            val needsBoxPatch = hasSource && (group.isSmartLocked || activeRenderMode == BlurRenderMode.SHIELD_BOX || group.isMergedGroup || group.isFullBody || group.isOverrideLingerieBody)
            if (needsBoxPatch && currentSettings.blurStyle != BlurStyle.SOLID_BLACK && currentSettings.blurStyle != BlurStyle.SOLID_GRAY) {
                val expanded = if (group.isFullBody || group.isOverrideLingerieBody) {
                    BlurRenderer.computeShieldFullBodyBox(
                        bodyRect = RectF(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat()),
                        maxWidth = sourceBitmap.width.toFloat(),
                        maxHeight = sourceBitmap.height.toFloat()
                    )
                } else {
                    BlurRenderer.computeShieldFaceAndHairBox(
                        faceRect = RectF(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat()),
                        maxWidth = sourceBitmap.width.toFloat(),
                        maxHeight = sourceBitmap.height.toFloat(),
                        isMergedGroup = group.isMergedGroup
                    )
                }
                val pl = expanded.left.roundToInt().coerceIn(0, sourceBitmap.width - 1)
                val pt = expanded.top.roundToInt().coerceIn(0, sourceBitmap.height - 1)
                val pw = expanded.width().roundToInt().coerceAtLeast(2).coerceAtMost(sourceBitmap.width - pl)
                val ph = expanded.height().roundToInt().coerceAtLeast(2).coerceAtMost(sourceBitmap.height - pt)
                BlurRenderer.createNaturalFeatheredBoxBitmap(
                    source = sourceBitmap,
                    left = pl,
                    top = pt,
                    safeW = pw,
                    safeH = ph,
                    intensity = if (group.isOverrideLingerieBody) 1.0f else currentSettings.blurIntensity,
                    grayscale = currentSettings.grayscaleBlur,
                    rollAngleDeg = group.rollAngleDeg,
                    isMergedGroup = group.isMergedGroup
                )?.let { patchMap[group.groupId] = it }
            }
        }

        mainHandler.post {
            overlayView?.updateMasks(
                groups = groupedRegions,
                maskColors = colorMap,
                boxPatches = patchMap,
                style = currentSettings.blurStyle,
                intensity = currentSettings.blurIntensity,
                renderMode = activeRenderMode,
                showSmartLockChrome = currentSettings.showSmartLockChrome
            )
        }
    }

    private fun applyGuardCommands(
        frames: List<SingleLayerFrame>,
        commands: List<com.aistudio.ghaddalbasar.khfpzm.guard.AiFaceGuardCommand>
    ): List<SingleLayerFrame> {
        if (commands.isEmpty()) return frames
        val byId = LinkedHashMap<String, SingleLayerFrame>(frames.size)
        for (f in frames) byId[f.trackId] = f
        for (cmd in commands) {
            val key = cmd.trackId.toString()
            when (cmd.action) {
                AiFaceGuardAction.REMOVE_NON_SELECTED_MASK -> {
                    byId.remove(key)
                    coordinators.remove(key)
                    activeOverrideById.remove(key)
                }
                AiFaceGuardAction.REBLUR_SELECTED_FACE,
                AiFaceGuardAction.UPDATE_MASK_POSITION,
                AiFaceGuardAction.RESIZE_MASK_TO_FACE,
                AiFaceGuardAction.REASSIGN_TRACK_MASK -> {
                    val target = cmd.targetBounds ?: continue
                    if (cmd.trackId >= 0 && SingleLayerBlurCoordinator.isValidFiniteNonEmptyRect(target)) {
                        val existing = byId[key]
                        byId[key] = (existing ?: SingleLayerFrame(trackId = key, unifiedBounds = RectF(target)))
                            .copy(
                                unifiedBounds = RectF(target),
                                isOverrideLingerieBody = existing?.isOverrideLingerieBody == true ||
                                    activeOverrideById[key] == true
                            )
                    }
                }
                AiFaceGuardAction.FREEZE_STATIC_MASK -> {
                    val existing = byId[key] ?: continue
                    byId[key] = existing.copy(
                        velocityX = 0f,
                        velocityY = 0f,
                        velocityW = 0f,
                        velocityH = 0f,
                        isStaticFrozen = true
                    )
                }
                AiFaceGuardAction.HOLD_ACTIVE_LAYER,
                AiFaceGuardAction.TRIGGER_REACQUISITION -> Unit
            }
        }
        return byId.values.toList()
    }

    private fun stopProjection() {
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
    }

    private fun stopShield() {
        stopProjection()
        coordinators.clear()
        activeOverrideById.clear()
        activeFullBodyById.clear()
        aiFaceGuard.reset()
        opticalFlow.reset()
        auditCadence.reset()
        holdLockAbsence.reset()
        lastVerifiedMasks = emptyList()
        adaptiveResolution.reset()
        detector?.resetTrackingState()
        overlayView?.let { v ->
            v.clearMasks()
            runCatching { windowManager?.removeView(v) }
        }
        overlayView = null
        _statusFlow.value = ScreenShieldStatus.STOPPED
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        settingsJob?.cancel()
        scope.cancel()
        stopProjection()
        overlayView?.let { v -> runCatching { windowManager?.removeView(v) } }
        overlayView = null
        runCatching { detector?.close() }
        detector = null
        _statusFlow.value = ScreenShieldStatus.STOPPED
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.shield_notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.shield_notif_channel_desc)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val pauseIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenShieldService::class.java).setAction(ACTION_TOGGLE_PAUSE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val modeIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, ScreenShieldService::class.java).setAction(ACTION_SWITCH_RENDER_MODE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, ScreenShieldService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val isShieldMode = _renderModeFlow.value == BlurRenderMode.SHIELD_BOX
        val modeLabel = getString(if (isShieldMode) R.string.shield_notif_mode_shield else R.string.shield_notif_mode_mediator)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.shield_notif_title))
            .setContentText("${getString(R.string.shield_notif_text)} • $modeLabel")
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .addAction(0, getString(if (isPaused) R.string.shield_notif_resume else R.string.shield_notif_pause), pauseIntent)
            .addAction(0, modeLabel, modeIntent)
            .addAction(0, getString(R.string.shield_notif_stop), stopIntent)
            .build()
    }

    private fun updateNotification() {
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification())
    }

    companion object {
        const val ACTION_START = "com.example.service.ACTION_START_SHIELD"
        const val ACTION_STOP = "com.example.service.ACTION_STOP_SHIELD"
        const val ACTION_TOGGLE_PAUSE = "com.example.service.ACTION_TOGGLE_PAUSE"
        const val ACTION_SWITCH_RENDER_MODE = "com.example.service.ACTION_SWITCH_RENDER_MODE"
        const val ACTION_TOGGLE_SMART_LOCK = "com.example.service.ACTION_TOGGLE_SMART_LOCK"
        const val ACTION_UNLOCK_SMART_LOCK = "com.example.service.ACTION_UNLOCK_SMART_LOCK"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_LAUNCH_PACKAGE = "extra_launch_package"
        const val EXTRA_RENDER_MODE = "extra_render_mode"
        private const val CHANNEL_ID = "ghadd_shield_channel"
        private const val NOTIFICATION_ID = 4401
        private const val HOLD_LOCK_TIMEOUT_MS = 2100L

        private val _statusFlow = MutableStateFlow(ScreenShieldStatus.STOPPED)
        val statusFlow: StateFlow<ScreenShieldStatus> = _statusFlow.asStateFlow()

        private val _renderModeFlow = MutableStateFlow(BlurRenderMode.SHIELD_BOX)
        val renderModeFlow: StateFlow<BlurRenderMode> = _renderModeFlow.asStateFlow()

        private val _lockedTrackIdFlow = MutableStateFlow<Int?>(null)
        val lockedTrackIdFlow: StateFlow<Int?> = _lockedTrackIdFlow.asStateFlow()

        private val _smartLockStateFlow = MutableStateFlow(SmartLockState.UNLOCKED)
        val smartLockStateFlow: StateFlow<SmartLockState> = _smartLockStateFlow.asStateFlow()

        fun setRenderMode(mode: BlurRenderMode) {
            _renderModeFlow.value = mode
        }
    }
}

/**
 * Single-layer (`LAYER_A` only) Shield overlay View synchronized via Choreographer (~100Hz-144Hz adaptive).
 * Renders soft-edged rounded rectangular/square Shield Box Blur using natural-color Gaussian-blurred
 * patches captured from the underlying frame (never flat opaque solid color blocks unless user picks SOLID_*).
 */
private class SingleLayerBlurOverlayView(context: Context) : View(context) {
    private var groups: List<GroupedBlurRegion> = emptyList()
    private var maskColors: Map<String, Int> = emptyMap()
    private var boxPatches: Map<String, Bitmap> = emptyMap()
    private var blurStyle: BlurStyle = BlurStyle.GAUSSIAN
    private var blurIntensity: Float = 0.85f
    private var renderMode: BlurRenderMode = BlurRenderMode.SHIELD_BOX
    private var showSmartLockChrome: Boolean = true
    private var lastUpdateUptimeMs: Long = 0L
    private var lastDrawUptimeMs: Long = 0L
    private var vsyncActive = false
    private val ovalPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val patchPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var lastBoxFeatherPx = -1f
    private val drawRect = RectF()
    private val faceRectPx = RectF()
    private val choreographer: Choreographer? = runCatching { Choreographer.getInstance() }.getOrNull()
    private val syncIntervalMs: Long = run {
        val dm = context.getSystemService(DisplayManager::class.java)
        val refreshRate = dm?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.refreshRate ?: 100f
        SingleLayerBlurCoordinator.effectiveSyncIntervalMs(refreshRate)
    }

    init {
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    private val vsyncCallback = Choreographer.FrameCallback {
        vsyncActive = false
        if (groups.isEmpty()) return@FrameCallback
        val now = SystemClock.uptimeMillis()
        val elapsed = (now - lastUpdateUptimeMs).coerceAtLeast(0L)
        if (elapsed > OVERLAY_TTL_MS) {
            clearMasks()
            return@FrameCallback
        }
        if ((now - lastDrawUptimeMs) >= syncIntervalMs) {
            lastDrawUptimeMs = now
            invalidate()
        }
        if (groups.any { !it.isStaticFrozen }) {
            scheduleFrame()
        }
    }

    fun setRenderMode(mode: BlurRenderMode) {
        if (this.renderMode != mode) {
            this.renderMode = mode
            invalidate()
        }
    }

    fun updateMasks(
        groups: List<GroupedBlurRegion>,
        maskColors: Map<String, Int>,
        boxPatches: Map<String, Bitmap> = emptyMap(),
        style: BlurStyle,
        intensity: Float,
        renderMode: BlurRenderMode,
        showSmartLockChrome: Boolean = true
    ) {
        val prevPatches = this.boxPatches
        this.groups = groups.filter {
            it.groupId.isNotBlank() && SingleLayerBlurCoordinator.isValidFiniteNonEmptyRect(it.bounds)
        }
        this.maskColors = maskColors
        this.boxPatches = boxPatches
        this.blurStyle = style
        this.blurIntensity = intensity.coerceIn(0.25f, 1.0f)
        this.renderMode = renderMode
        this.showSmartLockChrome = showSmartLockChrome
        val now = SystemClock.uptimeMillis()
        this.lastUpdateUptimeMs = if (this.groups.isEmpty()) 0L else now
        this.lastDrawUptimeMs = now
        invalidate()
        prevPatches.values.forEach { old ->
            if (!boxPatches.values.contains(old) && !old.isRecycled) old.recycle()
        }
        if (this.groups.isNotEmpty() && this.groups.any { !it.isStaticFrozen }) {
            scheduleFrame()
        }
    }

    fun clearMasks() {
        val prevPatches = boxPatches
        groups = emptyList()
        maskColors = emptyMap()
        boxPatches = emptyMap()
        prevPatches.values.forEach { if (!it.isRecycled) it.recycle() }
        lastUpdateUptimeMs = 0L
        lastDrawUptimeMs = 0L
        vsyncActive = false
        choreographer?.removeFrameCallback(vsyncCallback)
        invalidate()
    }

    private fun scheduleFrame() {
        if (vsyncActive) return
        vsyncActive = true
        val ch = choreographer
        if (ch != null) {
            ch.postFrameCallback(vsyncCallback)
        } else {
            postInvalidateDelayed(syncIntervalMs)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val snapshot = groups
        if (snapshot.isEmpty()) return
        val elapsed = (SystemClock.uptimeMillis() - lastUpdateUptimeMs).coerceAtLeast(0L)
        if (lastUpdateUptimeMs > 0L && elapsed > OVERLAY_TTL_MS) return

        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 1f || vh <= 1f) return

        val dtSec = (elapsed.coerceAtMost(120L)) / 1000f
        val activeColors = maskColors
        val defaultColor = BlurRenderer.computeUniformBrownGrayColor(null, 0, 0, 0, 0)
        for (group in snapshot) {
            val b = group.bounds
            // Direct Screen-Read Lock: never drift or extrapolate a stationary/held mask freely across the screen.
            val shiftX = 0f
            val shiftY = 0f
            val deltaW = 0f
            val deltaH = 0f
            val predCx = b.centerX() + shiftX
            val predCy = b.centerY() + shiftY
            val halfW = (b.width() + deltaW).coerceAtLeast(0.004f) * 0.5f
            val halfH = (b.height() + deltaH).coerceAtLeast(0.004f) * 0.5f
            val fl = ((predCx - halfW) * vw).coerceIn(0f, vw)
            val ft = ((predCy - halfH) * vh).coerceIn(0f, vh)
            val fr = ((predCx + halfW) * vw).coerceIn(fl, vw)
            val fb = ((predCy + halfH) * vh).coerceIn(ft, vh)
            faceRectPx.set(fl, ft, fr, fb)
            if (faceRectPx.width() <= 2f || faceRectPx.height() <= 2f) continue

            val rgbColor = when (blurStyle) {
                BlurStyle.SOLID_BLACK -> Color.rgb(12, 12, 14)
                BlurStyle.SOLID_GRAY -> Color.rgb(104, 112, 118)
                else -> activeColors[group.groupId] ?: defaultColor
            }
            val tiltDeg = group.rollAngleDeg.coerceIn(-45f, 45f)
            val applyTilt = !group.isMergedGroup && kotlin.math.abs(tiltDeg) >= 0.8f

            if (!group.isSmartLocked && renderMode == BlurRenderMode.MEDIATOR_CONTOUR && !group.isMergedGroup && !group.isFullBody && !group.isOverrideLingerieBody) {
                // Media Mode (@media_face_mask): smooth feathered organic skin-tone oval covering facial features only.
                val oval = BlurRenderer.computeForeheadToChinOvalRect(faceRectPx, vw, vh, group.excludeBeard)
                BlurRenderer.drawUniformHazyOval(canvas, oval, tiltDeg, rgbColor, ovalPaint, yawAngleDeg = group.yawAngleDeg)
            } else {
                val expandedBox = if (group.isFullBody || group.isOverrideLingerieBody) {
                    BlurRenderer.computeShieldFullBodyBox(
                        bodyRect = faceRectPx,
                        maxWidth = vw,
                        maxHeight = vh
                    )
                } else {
                    BlurRenderer.computeShieldFaceAndHairBox(
                        faceRect = faceRectPx,
                        maxWidth = vw,
                        maxHeight = vh,
                        isMergedGroup = group.isMergedGroup
                    )
                }
                drawRect.set(expandedBox)
                val corner = (minOf(drawRect.width(), drawRect.height()) * BlurRenderer.SHIELD_CORNER_RADIUS_RATIO).coerceIn(14f, 54f)
                val featherPx = (minOf(drawRect.width(), drawRect.height()) * BlurRenderer.SHIELD_FEATHER_RADIUS_RATIO).coerceIn(7f, 44f)
                val inset = featherPx * 0.85f
                val patch = boxPatches[group.groupId]
                if (patch != null && !patch.isRecycled) {
                    // Patch already carries silky DST_IN feathered alpha edges & vertical gradient gray from BlurRenderer.
                    canvas.drawBitmap(patch, null, drawRect, patchPaint)
                } else {
                    if (kotlin.math.abs(featherPx - lastBoxFeatherPx) > 1.5f) {
                        lastBoxFeatherPx = featherPx
                        runCatching {
                            boxPaint.maskFilter = BlurMaskFilter(featherPx, BlurMaskFilter.Blur.NORMAL)
                        }
                    }
                    if (blurStyle == BlurStyle.SOLID_BLACK || blurStyle == BlurStyle.SOLID_GRAY) {
                        boxPaint.shader = null
                        boxPaint.color = Color.argb(235, Color.red(rgbColor), Color.green(rgbColor), Color.blue(rgbColor))
                    } else {
                        val (topRgb, midRgb, botRgb) = BlurRenderer.computeShieldGradientGrayColors(rgbColor)
                        boxPaint.shader = android.graphics.LinearGradient(
                            drawRect.left, drawRect.top + inset, drawRect.left, drawRect.bottom - inset,
                            intArrayOf(
                                Color.argb(218, Color.red(topRgb), Color.green(topRgb), Color.blue(topRgb)),
                                Color.argb(232, Color.red(midRgb), Color.green(midRgb), Color.blue(midRgb)),
                                Color.argb(242, Color.red(botRgb), Color.green(botRgb), Color.blue(botRgb))
                            ),
                            floatArrayOf(0f, 0.50f, 1f),
                            android.graphics.Shader.TileMode.CLAMP
                        )
                    }
                    if (applyTilt) {
                        canvas.save()
                        canvas.rotate(tiltDeg, drawRect.centerX(), drawRect.centerY())
                    }
                    canvas.drawRoundRect(
                        drawRect.left + inset,
                        drawRect.top + inset,
                        drawRect.right - inset,
                        drawRect.bottom - inset,
                        corner,
                        corner,
                        boxPaint
                    )
                    boxPaint.shader = null
                    if (applyTilt) {
                        canvas.restore()
                    }
                }
                if (showSmartLockChrome && (group.isSmartLocked || (renderMode == BlurRenderMode.SHIELD_BOX && !group.isMergedGroup))) {
                    val chromeRect = RectF(
                        drawRect.left + inset,
                        drawRect.top + inset,
                        drawRect.right - inset,
                        drawRect.bottom - inset
                    )
                    BlurRenderer.drawSmartLockChrome(canvas, chromeRect, tiltDeg)
                }
            }
        }
    }

    override fun onDetachedFromWindow() {
        clearMasks()
        super.onDetachedFromWindow()
    }

    companion object {
        // Must exceed the 1800ms deep-audit cadence so Hold-Lock masks never blink between reads.
        private const val OVERLAY_TTL_MS = 2400L
    }
}
