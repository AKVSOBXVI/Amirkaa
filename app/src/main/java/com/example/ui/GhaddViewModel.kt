package com.example.ui

import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.aistudio.ghaddalbasar.khfpzm.ai.BlurRenderMode
import com.aistudio.ghaddalbasar.khfpzm.ai.FocusedBlurMask
import com.aistudio.ghaddalbasar.khfpzm.ai.GroupedBlurRegion
import com.aistudio.ghaddalbasar.khfpzm.ai.MultiPersonMaskGrouper
import com.aistudio.ghaddalbasar.khfpzm.ai.SmartLockState
import com.example.ai.BlurRenderer
import com.example.ai.PersonDetectorEngine
import com.example.data.SettingsRepository
import com.example.media.BlurredVideoExporter
import com.example.domain.model.AppSettings
import com.example.domain.model.AudioActionMode
import com.example.domain.model.AudioGuardStatus
import com.example.domain.model.AudioSensitivity
import com.example.domain.model.BlurStyle
import com.example.domain.model.BlurTarget
import com.example.domain.model.ClonedAppTemplate
import com.example.domain.model.PersonFilter
import com.example.domain.model.PowerProfile
import com.example.domain.model.ScreenShieldStatus
import com.example.service.AudioGuardService
import com.example.service.ScreenShieldService
import com.example.ui.components.VideoTrackedKeyframe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import kotlin.math.min
import kotlin.math.roundToInt

enum class PhotoCropPreset(val labelAr: String) {
    ORIGINAL("الأصل"),
    SQUARE_1_1("قص 1:1"),
    PORTRAIT_4_5("قص 4:5")
}

data class StudioUiState(
    val originalBitmap: Bitmap? = null,
    val uncroppedBitmap: Bitmap? = null,
    val cropPreset: PhotoCropPreset = PhotoCropPreset.ORIGINAL,
    val blurredBitmap: Bitmap? = null,
    val isProcessing: Boolean = false,
    val detectedCount: Int = 0,
    val hasOverride: Boolean = false,
    val message: String? = null,
    val detectedMasks: List<FocusedBlurMask> = emptyList(),
    val smartLockedTrackId: Int? = null,
    val videoUri: Uri? = null,
    val videoTimeline: List<VideoTrackedKeyframe> = emptyList(),
    val isAnalyzingVideo: Boolean = false,
    val isExportingVideo: Boolean = false,
    val videoExportProgress: Int = 0,
    val pendingCaptureReview: Boolean = false
)

class GhaddViewModel(application: Application) : AndroidViewModel(application) {
    private val settingsRepository = SettingsRepository(application)
    private val detectorEngine = PersonDetectorEngine(application)

    val settings: StateFlow<AppSettings> = settingsRepository.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AppSettings())

    val shieldStatus: StateFlow<ScreenShieldStatus> = ScreenShieldService.statusFlow
    val lockedTrackId: StateFlow<Int?> = ScreenShieldService.lockedTrackIdFlow
    val smartLockState: StateFlow<SmartLockState> = ScreenShieldService.smartLockStateFlow
    val audioGuardStatus: StateFlow<AudioGuardStatus> = AudioGuardService.statusFlow

    private val _studioState = MutableStateFlow(StudioUiState())
    val studioState: StateFlow<StudioUiState> = _studioState.asStateFlow()
    private var reprocessJob: Job? = null
    private var videoAnalysisJob: Job? = null

    fun setPersonFilter(filter: PersonFilter) {
        viewModelScope.launch {
            settingsRepository.updatePersonFilter(filter)
            reprocessCurrentBitmapIfAny(filter = filter)
        }
    }

    fun setBlurTarget(target: BlurTarget) {
        viewModelScope.launch {
            settingsRepository.updateBlurTarget(target)
            reprocessCurrentBitmapIfAny(target = target)
        }
    }

    fun setBlurStyle(style: BlurStyle) {
        viewModelScope.launch {
            settingsRepository.updateBlurStyle(style)
            reprocessCurrentBitmapIfAny(style = style)
        }
    }

    fun setBlurIntensity(intensity: Float) {
        viewModelScope.launch {
            settingsRepository.updateBlurIntensity(intensity)
            reprocessCurrentBitmapIfAny(intensity = intensity)
        }
    }

    fun setPowerProfile(profile: PowerProfile) {
        viewModelScope.launch { settingsRepository.updatePowerProfile(profile) }
    }

    fun setGrayscale(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.updateGrayscale(enabled)
            reprocessCurrentBitmapIfAny(grayscale = enabled)
        }
    }

    fun setTrackingIndicator(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.updateTrackingIndicator(enabled) }
    }

    fun setAutoShield(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.updateAutoShield(enabled) }
    }

    fun setSmartLockEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.updateSmartLockEnabled(enabled)
            if (!enabled) {
                clearStudioSmartLock()
            } else {
                val cur = _studioState.value
                if (cur.smartLockedTrackId == null && cur.detectedMasks.isNotEmpty()) {
                    val primary = cur.detectedMasks.maxByOrNull { it.targetNormBounds.width() * it.targetNormBounds.height() }
                    if (primary != null) {
                        rerenderStudioMasks(lockedId = primary.trackingId, activeSettings = settings.value.copy(smartLockEnabled = true))
                    }
                }
            }
        }
    }

    fun setSmartLockBlurOthers(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.updateSmartLockBlurOthers(enabled)
            val cur = _studioState.value
            if (cur.smartLockedTrackId != null && cur.originalBitmap != null) {
                rerenderStudioMasks(lockedId = cur.smartLockedTrackId, activeSettings = settings.value.copy(smartLockBlurOthers = enabled))
            }
        }
    }

    fun setShowSmartLockChrome(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.updateShowSmartLockChrome(enabled)
            val cur = _studioState.value
            if (cur.originalBitmap != null && cur.detectedMasks.isNotEmpty()) {
                rerenderStudioMasks(lockedId = cur.smartLockedTrackId, activeSettings = settings.value.copy(showSmartLockChrome = enabled))
            }
        }
    }

    fun setDefaultRenderMode(mode: BlurRenderMode) {
        viewModelScope.launch {
            settingsRepository.updateDefaultRenderMode(mode)
            // Switch active services in place so no tracked face mask is dropped or reset.
            ScreenShieldService.setRenderMode(mode)
            com.example.service.LiveStreamBlurService.setRenderMode(mode)
            val cur = _studioState.value
            if (cur.originalBitmap != null && cur.detectedMasks.isNotEmpty()) {
                rerenderStudioMasks(
                    lockedId = cur.smartLockedTrackId,
                    activeSettings = settings.value.copy(defaultRenderMode = mode)
                )
            }
        }
    }

    fun setAudioSensitivity(sensitivity: AudioSensitivity) {
        viewModelScope.launch { settingsRepository.updateAudioSensitivity(sensitivity) }
    }

    fun setAudioActionMode(mode: AudioActionMode) {
        viewModelScope.launch { settingsRepository.updateAudioActionMode(mode) }
    }

    fun setAudioVibrate(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.updateAudioVibrate(enabled) }
    }

    fun setFemaleAuditThreshold(threshold: Float) {
        val clamped = threshold.coerceIn(0.35f, 0.75f)
        viewModelScope.launch {
            settingsRepository.updateFemaleAuditThreshold(clamped)
            reprocessCurrentBitmapIfAny(femaleThreshold = clamped)
        }
    }

    fun setMaleAuditThreshold(threshold: Float) {
        val clamped = threshold.coerceIn(0.35f, 0.75f)
        viewModelScope.launch {
            settingsRepository.updateMaleAuditThreshold(clamped)
            reprocessCurrentBitmapIfAny(maleThreshold = clamped)
        }
    }

    fun setLiveStreamAppPermission(appId: String, granted: Boolean) {
        viewModelScope.launch {
            settingsRepository.setLiveStreamAppPermission(appId, granted)
            val updated = settings.value.liveStreamPermittedApps.toMutableSet().apply {
                if (granted) add(appId) else remove(appId)
            }
            com.example.service.LiveStreamBlurService.syncPermittedApps(updated)
            if (granted) {
                com.example.service.LiveStreamBlurService.setActiveLiveApp(appId)
            }
        }
    }

    fun exportSettingsProfileToUri(uri: Uri, onStatus: (String) -> Unit) {
        val context = getApplication<Application>()
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val profile = com.example.data.GhaddSettingsProfile.fromAppSettings(
                        settings = settings.value,
                        appVersionName = com.example.BuildConfig.VERSION_NAME,
                        liveFaceBlurEnabled = com.example.service.LiveStreamBlurService.faceBlurEnabledFlow.value,
                        liveRenderMode = settings.value.defaultRenderMode
                    )
                    val encoded = com.example.data.SettingsBackupManager.encodeProfile(profile)
                    val stream = context.contentResolver.openOutputStream(uri)
                        ?: error("تعذر فتح ملف التصدير")
                    stream.use { out ->
                        out.write(encoded.toByteArray(Charsets.UTF_8))
                        out.flush()
                    }
                }
            }
            onStatus(
                if (result.isSuccess) {
                    "تم تصدير ملف الإعدادات (JSON) بنجاح"
                } else {
                    "تعذر تصدير الإعدادات: ${result.exceptionOrNull()?.message ?: "خطأ غير معروف"}"
                }
            )
        }
    }

    fun importSettingsProfileFromUri(uri: Uri, onStatus: (String) -> Unit) {
        val context = getApplication<Application>()
        viewModelScope.launch {
            val parsedResult = withContext(Dispatchers.IO) {
                runCatching {
                    val stream = context.contentResolver.openInputStream(uri)
                        ?: error("تعذر قراءة ملف الإعدادات")
                    val raw = stream.use { it.readBytes().toString(Charsets.UTF_8) }
                    com.example.data.SettingsBackupManager.decodeProfile(raw).getOrThrow()
                }
            }
            val profile = parsedResult.getOrNull()
            if (profile == null) {
                onStatus("تعذر استيراد الملف: ${parsedResult.exceptionOrNull()?.message ?: "صيغة غير صالحة"}")
                return@launch
            }
            settingsRepository.applyImportedProfile(profile)
            com.example.service.LiveStreamBlurService.syncPermittedApps(profile.liveStreamPermittedApps)
            com.example.service.LiveStreamBlurService.setFaceBlurEnabled(profile.liveFaceBlurEnabled)
            com.example.service.LiveStreamBlurService.setRenderMode(profile.liveRenderMode)
            ScreenShieldService.setRenderMode(profile.liveRenderMode)
            val cur = _studioState.value
            if (cur.originalBitmap != null && cur.detectedMasks.isNotEmpty()) {
                rerenderStudioMasks(
                    lockedId = cur.smartLockedTrackId,
                    activeSettings = settings.value.copy(
                        defaultRenderMode = profile.liveRenderMode,
                        showSmartLockChrome = profile.showSmartLockChrome
                    )
                )
            }
            onStatus(
                "تم استيراد الإعدادات بنجاح (${profile.protectedPackages.size} تطبيق محمي • ${profile.liveStreamPermittedApps.size} تطبيق بث)"
            )
        }
    }

    fun toggleStudioSmartLockAt(normX: Float, normY: Float) {
        val cur = _studioState.value
        val masks = cur.detectedMasks
        if (masks.isEmpty() || cur.originalBitmap == null) return
        val hit = masks.firstOrNull { mask ->
            mask.targetNormBounds.contains(normX, normY) || mask.fullFaceNormBounds.contains(normX, normY)
        }
        if (hit == null) return
        val nextLockedId = if (cur.smartLockedTrackId == hit.trackingId) null else hit.trackingId
        rerenderStudioMasks(lockedId = nextLockedId, activeSettings = settings.value)
    }

    fun clearStudioSmartLock() {
        val cur = _studioState.value
        if (cur.smartLockedTrackId == null) return
        rerenderStudioMasks(lockedId = null, activeSettings = settings.value)
    }

    private fun rerenderStudioMasks(lockedId: Int?, activeSettings: AppSettings) {
        val cur = _studioState.value
        val original = cur.originalBitmap ?: return
        val masks = cur.detectedMasks
        viewModelScope.launch {
            val blurred = withContext(Dispatchers.Default) {
                renderStudioBitmap(original, masks, lockedId, activeSettings)
            }
            val msg = if (lockedId != null) {
                "تم تفعيل «قفل ذكي» على الوجه المحدد"
            } else {
                "تم إلغاء القفل الذكي • عودة للتمويه العضوي"
            }
            _studioState.value = cur.copy(
                blurredBitmap = blurred,
                smartLockedTrackId = lockedId,
                message = msg
            )
        }
    }

    private fun renderStudioBitmap(
        original: Bitmap,
        masks: List<FocusedBlurMask>,
        lockedId: Int?,
        activeSettings: AppSettings
    ): Bitmap {
        if (masks.isEmpty()) return original.copy(Bitmap.Config.ARGB_8888, false)
        val lockedMask = if (lockedId != null) masks.firstOrNull { it.trackingId == lockedId } else null
        val others = if (lockedMask != null) {
            if (activeSettings.smartLockBlurOthers) masks.filter { it.trackingId != lockedId } else emptyList()
        } else {
            masks
        }
        val otherGroups = MultiPersonMaskGrouper.groupFocusedMasks(others)
        val allGroups: List<GroupedBlurRegion> = if (lockedMask != null) {
            val lockedGroup = GroupedBlurRegion(
                groupId = "smart_lock_${lockedMask.trackingId}",
                memberIds = listOf(lockedMask.trackingId.toString()),
                bounds = android.graphics.RectF(lockedMask.targetNormBounds),
                contour = lockedMask.targetNormContour,
                isMergedGroup = false,
                isOverrideLingerieBody = lockedMask.isOverrideLingerieBody,
                requiredIntensity = if (lockedMask.isOverrideLingerieBody) 1.0f else activeSettings.blurIntensity,
                rollAngleDeg = lockedMask.headEulerAngleZ,
                yawAngleDeg = lockedMask.headEulerAngleY,
                isSmartLocked = true,
                excludeBeard = lockedMask.beardMustacheScore > 0.12f
            )
            otherGroups + lockedGroup
        } else {
            otherGroups
        }
        return if (allGroups.isNotEmpty()) {
            // Media Studio («الوسائط») ALWAYS uses the warm brownish-gray feathered oval mask (never Shield box).
            BlurRenderer.renderGroupedMasks(
                source = original,
                groups = allGroups,
                style = activeSettings.blurStyle,
                intensity = if (masks.any { it.isOverrideLingerieBody }) 1.0f else activeSettings.blurIntensity,
                grayscale = activeSettings.grayscaleBlur,
                renderMode = BlurRenderMode.MEDIATOR_CONTOUR,
                showSmartLockChrome = activeSettings.showSmartLockChrome
            )
        } else {
            original.copy(Bitmap.Config.ARGB_8888, false)
        }
    }

    fun toggleClonedApp(template: ClonedAppTemplate) {
        viewModelScope.launch {
            settingsRepository.toggleClonedApp(template.id, template.packageName)
        }
    }

    fun toggleProtectedPackage(packageName: String) {
        viewModelScope.launch {
            settingsRepository.toggleProtectedPackage(packageName)
        }
    }

    fun createCameraCaptureUri(context: Context): Uri? = runCatching {
        val dir = File(context.cacheDir, "camera").apply { mkdirs() }
        val file = File(dir, "ghadd_capture_${System.currentTimeMillis()}.jpg")
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }.getOrNull()

    fun createVideoCaptureUri(context: Context): Uri? = runCatching {
        val dir = File(context.cacheDir, "camera").apply { mkdirs() }
        val file = File(dir, "ghadd_video_${System.currentTimeMillis()}.mp4")
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }.getOrNull()

    fun cropStudioPhoto(preset: PhotoCropPreset) {
        val cur = _studioState.value
        val base = cur.uncroppedBitmap ?: cur.originalBitmap ?: return
        val cropped = applyCropPreset(base, preset)
        _studioState.value = cur.copy(
            uncroppedBitmap = base,
            cropPreset = preset,
            originalBitmap = cropped,
            videoUri = null,
            videoTimeline = emptyList(),
            isAnalyzingVideo = false
        )
        reprocessJob?.cancel()
        reprocessJob = viewModelScope.launch {
            processBitmap(
                original = cropped,
                activeSettings = settings.value,
                incrementStats = false,
                uncroppedSource = base,
                cropPreset = preset
            )
        }
    }

    private fun applyCropPreset(source: Bitmap, preset: PhotoCropPreset): Bitmap {
        val w = source.width
        val h = source.height
        if (w <= 4 || h <= 4 || preset == PhotoCropPreset.ORIGINAL) return source
        val targetRatio = when (preset) {
            PhotoCropPreset.SQUARE_1_1 -> 1f
            PhotoCropPreset.PORTRAIT_4_5 -> 0.8f
            PhotoCropPreset.ORIGINAL -> return source
        }
        val currentRatio = w.toFloat() / h.toFloat()
        val cropW: Int
        val cropH: Int
        if (currentRatio > targetRatio) {
            cropH = h
            cropW = (h * targetRatio).roundToInt().coerceIn(4, w)
        } else {
            cropW = w
            cropH = (w / targetRatio).roundToInt().coerceIn(4, h)
        }
        val x = ((w - cropW) / 2).coerceAtLeast(0)
        val y = ((h - cropH) / 2).coerceAtLeast(0)
        return runCatching { Bitmap.createBitmap(source, x, y, cropW, cropH) }.getOrDefault(source)
    }

    fun loadAndBlurImage(uri: Uri, isFromCapture: Boolean = false) {
        videoAnalysisJob?.cancel()
        viewModelScope.launch {
            _studioState.value = _studioState.value.copy(
                isProcessing = true,
                message = null,
                videoUri = null,
                videoTimeline = emptyList(),
                isAnalyzingVideo = false,
                cropPreset = PhotoCropPreset.ORIGINAL,
                pendingCaptureReview = isFromCapture
            )
            val decoded = withContext(Dispatchers.IO) { decodeBitmap(getApplication(), uri) }
            if (decoded == null) {
                _studioState.value = _studioState.value.copy(
                    isProcessing = false,
                    pendingCaptureReview = false,
                    message = "تعذر قراءة الصورة المختارة"
                )
                return@launch
            }
            processBitmap(
                original = decoded,
                activeSettings = settings.value,
                incrementStats = true,
                uncroppedSource = decoded,
                cropPreset = PhotoCropPreset.ORIGINAL
            )
        }
    }

    fun loadAndBlurVideoFrame(uri: Uri, isFromCapture: Boolean = false) {
        videoAnalysisJob?.cancel()
        videoAnalysisJob = viewModelScope.launch {
            val activeSettings = settings.value
            _studioState.value = _studioState.value.copy(
                isProcessing = false,
                isAnalyzingVideo = false,
                videoUri = uri,
                videoTimeline = emptyList(),
                pendingCaptureReview = isFromCapture,
                message = "تتبع فيديو لحظي على الملامح فقط • قناع الوسيط الناعم"
            )
            val context = getApplication<Application>()
            val firstFrame = withContext(Dispatchers.IO) { extractVideoFrame(context, uri, 0L) }
            if (firstFrame == null) {
                _studioState.value = _studioState.value.copy(
                    isProcessing = false,
                    isAnalyzingVideo = false,
                    videoUri = null,
                    pendingCaptureReview = false,
                    message = "تعذر قراءة إطارات الفيديو المختار"
                )
                return@launch
            }
            processBitmap(
                original = firstFrame,
                activeSettings = activeSettings,
                incrementStats = false,
                isVideoFrame = true,
                uncroppedSource = firstFrame,
                videoUri = uri
            )
            _studioState.value = _studioState.value.copy(
                isProcessing = false,
                isAnalyzingVideo = false,
                videoUri = uri,
                pendingCaptureReview = isFromCapture,
                message = "تشغيل وتتبع لحظي مستمر • تدقيق خلفي كل 1000ms"
            )
        }
    }

    /**
     * Confirms keeping the captured photo/video result and moves to Save/Share actions.
     */
    fun confirmCaptureResult() {
        _studioState.value = _studioState.value.copy(pendingCaptureReview = false)
    }

    /**
     * Discards the current processed result WITHOUT deleting the original captured photo/video file.
     */
    fun discardCaptureResult() {
        videoAnalysisJob?.cancel()
        reprocessJob?.cancel()
        detectorEngine.resetTrackingState()
        _studioState.value = StudioUiState(
            message = "تم تجاهل التعديل — لم يتم حذف الملف الأصلي"
        )
    }

    /**
     * Builds a single-pass zero-rewind per-frame tracker used directly inside
     * [BlurredVideoExporter]: tracks every frame ONCE in forward order using sparse
     * SAD optical flow + Kalman smoothing while refreshing heavy gender/appearance
     * auditing on the 1000ms background cadence (and immediately for unseen faces).
     */
    private fun buildSinglePassVideoTracker(
        activeSettings: AppSettings
    ): (Bitmap, Long) -> List<GroupedBlurRegion> {
        val opticalFlow = com.aistudio.ghaddalbasar.khfpzm.ai.OpticalFlowFaceTracker()
        val coordinators = HashMap<String, com.aistudio.ghaddalbasar.khfpzm.ai.SingleLayerBlurCoordinator>()
        val auditCadence = com.example.shared.ScreenReadAuditCadenceController(auditIntervalMs = 1000L)
        val aiFaceGuard = com.aistudio.ghaddalbasar.khfpzm.guard.AiFaceGuard(holdGraceMs = 180L)
        var cachedGroups: List<GroupedBlurRegion> = emptyList()
        val idMatcher = com.aistudio.ghaddalbasar.khfpzm.ai.MultiFaceTrackMatcher(expireAfterMs = 110L)
        var lastPoseRefreshMs = 0L
        val poseRefreshIntervalMs = when (activeSettings.powerProfile) {
            PowerProfile.MAX_SPEED -> 100L
            PowerProfile.BALANCED -> 140L
            PowerProfile.BATTERY_SAVER -> 240L
        }
        val effectiveVideoTarget = if (activeSettings.defaultRenderMode == com.aistudio.ghaddalbasar.khfpzm.ai.BlurRenderMode.MEDIATOR_CONTOUR) {
            BlurTarget.EYES_ONLY
        } else {
            activeSettings.blurTarget
        }
        detectorEngine.resetTrackingState()

        return { frameBmp, tMs ->
            val lumaInfo = opticalFlow.captureLumaFrame(frameBmp)
            val activeIds = cachedGroups.map { it.groupId }
            val runDeepAudit = cachedGroups.isEmpty() || auditCadence.shouldRunDeepAudit(tMs, activeIds)
            val runFastPoseRefresh = !runDeepAudit && (tMs - lastPoseRefreshMs) >= poseRefreshIntervalMs

            if (runDeepAudit || runFastPoseRefresh) {
                lastPoseRefreshMs = tMs
                val result = kotlinx.coroutines.runBlocking {
                    detectorEngine.detectMasks(
                        bitmap = frameBmp,
                        personFilter = activeSettings.personFilter,
                        blurTarget = effectiveVideoTarget,
                        isStaticFrame = false,
                        nowMs = tMs,
                        femaleAuditThreshold = activeSettings.femaleAuditThreshold,
                        maleAuditThreshold = activeSettings.maleAuditThreshold
                    )
                }
                val rawGroups = MultiPersonMaskGrouper.groupFocusedMasks(result.masks)
                val matched = idMatcher.update(rawGroups.map { it.bounds }, tMs)
                val seenIds = HashSet<String>(matched.size)
                val outGroups = ArrayList<GroupedBlurRegion>(matched.size)
                for (m in matched) {
                    if (m.isHeldStationary) {
                        // Hold exact last reliable bounds stationary (zero guessing) until expiry.
                        val held = coordinators[m.trackId]?.step(m.trackId, null, tMs)
                        if (held != null) {
                            outGroups.add(
                                GroupedBlurRegion(
                                    groupId = m.trackId,
                                    memberIds = listOf(m.trackId),
                                    bounds = held.unifiedBounds,
                                    contour = held.contour,
                                    isOverrideLingerieBody = held.isOverrideLingerieBody,
                                    velocityX = 0f,
                                    velocityY = 0f,
                                    rollAngleDeg = held.rollAngleDeg,
                                    yawAngleDeg = held.yawAngleDeg
                                )
                            )
                            seenIds.add(m.trackId)
                        }
                        continue
                    }
                    val g = rawGroups.minByOrNull {
                        kotlin.math.abs(it.bounds.centerX() - m.bounds.centerX()) +
                            kotlin.math.abs(it.bounds.centerY() - m.bounds.centerY())
                    } ?: continue
                    seenIds.add(m.trackId)
                    val coord = coordinators.getOrPut(m.trackId) {
                        com.aistudio.ghaddalbasar.khfpzm.ai.SingleLayerBlurCoordinator(holdTimeoutMs = 110L)
                    }
                    val stepped = coord.step(
                        trackId = m.trackId,
                        detectedBounds = m.bounds,
                        nowMs = tMs,
                        isOverrideLingerieBody = g.isOverrideLingerieBody,
                        rollAngleDeg = g.rollAngleDeg,
                        yawAngleDeg = g.yawAngleDeg,
                        contour = g.contour
                    )
                    outGroups.add(
                        if (stepped != null) {
                            g.copy(
                                groupId = m.trackId,
                                memberIds = listOf(m.trackId),
                                bounds = stepped.unifiedBounds,
                                contour = stepped.contour,
                                velocityX = stepped.velocityX,
                                velocityY = stepped.velocityY,
                                velocityW = stepped.velocityW,
                                velocityH = stepped.velocityH,
                                rollAngleDeg = stepped.rollAngleDeg,
                                yawAngleDeg = stepped.yawAngleDeg
                            )
                        } else {
                            g.copy(groupId = m.trackId, memberIds = listOf(m.trackId))
                        }
                    )
                }
                coordinators.keys.toList().forEach { id ->
                    if (id !in seenIds) {
                        coordinators.remove(id)
                    }
                }
                val guardObs = ArrayList<com.aistudio.ghaddalbasar.khfpzm.guard.FaceGuardObservation>(result.masks.size)
                val activeNumIds = ArrayList<Int>(outGroups.size)
                val activeBoundsMap = HashMap<Int, android.graphics.RectF>(outGroups.size)
                val groupIdByRawIndex = HashMap<Int, Int>(outGroups.size)
                for (g in outGroups) {
                    val numId = g.groupId.substringAfter("face_").toIntOrNull() ?: continue
                    activeNumIds.add(numId)
                    activeBoundsMap[numId] = g.bounds
                    val nearestIdx = result.masks.indices.minByOrNull { idx ->
                        val rm = result.masks[idx].targetNormBounds
                        kotlin.math.abs(rm.centerX() - g.bounds.centerX()) +
                            kotlin.math.abs(rm.centerY() - g.bounds.centerY())
                    }
                    if (nearestIdx != null) groupIdByRawIndex[nearestIdx] = numId
                }
                result.masks.forEachIndexed { idx, m ->
                    val alignedId = groupIdByRawIndex[idx] ?: m.trackingId
                    guardObs.add(
                        com.aistudio.ghaddalbasar.khfpzm.guard.FaceGuardObservation(
                            trackId = alignedId,
                            normBounds = m.targetNormBounds,
                            gender = m.gender,
                            confidence = m.appearanceConfidence,
                            isRevealingOverride = m.isOverrideLingerieBody,
                            beardMustacheScore = m.beardMustacheScore
                        )
                    )
                }
                val guardCmds = aiFaceGuard.evaluate(
                    com.aistudio.ghaddalbasar.khfpzm.guard.AiFaceGuardSnapshot(
                        timestampMs = tMs,
                        personFilter = activeSettings.personFilter,
                        observations = guardObs,
                        activeTrackIds = activeNumIds,
                        activeBounds = activeBoundsMap,
                        isStaticFrame = false
                    )
                )
                for (cmd in guardCmds) {
                    when (cmd.action) {
                        com.aistudio.ghaddalbasar.khfpzm.guard.AiFaceGuardAction.UPDATE_MASK_POSITION,
                        com.aistudio.ghaddalbasar.khfpzm.guard.AiFaceGuardAction.RESIZE_MASK_TO_FACE,
                        com.aistudio.ghaddalbasar.khfpzm.guard.AiFaceGuardAction.REASSIGN_TRACK_MASK -> {
                            val target = cmd.targetBounds ?: continue
                            val targetGroupId = "face_${cmd.trackId}"
                            val i = outGroups.indexOfFirst { it.groupId == targetGroupId }
                            if (i >= 0) outGroups[i] = outGroups[i].copy(bounds = target)
                        }
                        com.aistudio.ghaddalbasar.khfpzm.guard.AiFaceGuardAction.REMOVE_NON_SELECTED_MASK -> {
                            val targetGroupId = "face_${cmd.trackId}"
                            outGroups.removeAll { it.groupId == targetGroupId }
                        }
                        else -> Unit
                    }
                }
                auditCadence.pruneMissingTracks(seenIds)
                if (runDeepAudit) {
                    auditCadence.recordDeepAudit(tMs, seenIds)
                }
                lumaInfo?.let { opticalFlow.updateReferenceLuma(it.first, it.second.first, it.second.second) }
                cachedGroups = outGroups
                outGroups
            } else {
                val shifted = ArrayList<GroupedBlurRegion>(cachedGroups.size)
                for (g in cachedGroups) {
                    val disp = if (lumaInfo != null) {
                        opticalFlow.trackDisplacement(lumaInfo.first, lumaInfo.second.first, lumaInfo.second.second, g.bounds)
                    } else {
                        com.aistudio.ghaddalbasar.khfpzm.ai.OpticalFlowFaceTracker.FrameDisplacement(0f, 0f, 0f)
                    }
                    val movedBounds = if (disp.confidence >= com.aistudio.ghaddalbasar.khfpzm.ai.OpticalFlowFaceTracker.MIN_RELIABLE_CONFIDENCE) {
                        opticalFlow.shiftRect(g.bounds, disp)
                    } else {
                        android.graphics.RectF(g.bounds)
                    }
                    val coord = coordinators.getOrPut(g.groupId) {
                        com.aistudio.ghaddalbasar.khfpzm.ai.SingleLayerBlurCoordinator(holdTimeoutMs = 110L)
                    }
                    val stepped = coord.step(
                        trackId = g.groupId,
                        detectedBounds = movedBounds,
                        nowMs = tMs,
                        isOverrideLingerieBody = g.isOverrideLingerieBody,
                        rollAngleDeg = g.rollAngleDeg,
                        yawAngleDeg = g.yawAngleDeg,
                        contour = com.aistudio.ghaddalbasar.khfpzm.ai.SingleLayerBlurCoordinator.transformContour(
                            g.contour, g.bounds, movedBounds
                        )
                    )
                    val finalBounds = stepped?.unifiedBounds ?: movedBounds
                    shifted.add(
                        g.copy(
                            bounds = finalBounds,
                            contour = stepped?.contour ?: com.aistudio.ghaddalbasar.khfpzm.ai.SingleLayerBlurCoordinator.transformContour(
                                g.contour, g.bounds, finalBounds
                            ),
                            velocityX = stepped?.velocityX ?: g.velocityX,
                            velocityY = stepped?.velocityY ?: g.velocityY
                        )
                    )
                }
                lumaInfo?.let { opticalFlow.updateReferenceLuma(it.first, it.second.first, it.second.second) }
                cachedGroups = shifted
                shifted
            }
        }
    }

    fun processAndSaveSnapshot(bitmap: Bitmap) {
        viewModelScope.launch {
            processBitmap(bitmap, settings.value, incrementStats = true)
            saveBlurredToGallery()
        }
    }

    fun notifyStudioMessage(message: String) {
        _studioState.value = _studioState.value.copy(message = message)
    }

    private fun reprocessCurrentBitmapIfAny(
        filter: PersonFilter = settings.value.personFilter,
        target: BlurTarget = settings.value.blurTarget,
        style: BlurStyle = settings.value.blurStyle,
        intensity: Float = settings.value.blurIntensity,
        grayscale: Boolean = settings.value.grayscaleBlur,
        femaleThreshold: Float = settings.value.femaleAuditThreshold,
        maleThreshold: Float = settings.value.maleAuditThreshold
    ) {
        val activeVideoUri = _studioState.value.videoUri
        if (activeVideoUri != null) {
            loadAndBlurVideoFrame(activeVideoUri)
            return
        }
        val original = _studioState.value.originalBitmap ?: return
        val overrideSettings = settings.value.copy(
            personFilter = filter,
            blurTarget = target,
            blurStyle = style,
            blurIntensity = intensity,
            grayscaleBlur = grayscale,
            femaleAuditThreshold = femaleThreshold,
            maleAuditThreshold = maleThreshold
        )
        reprocessJob?.cancel()
        reprocessJob = viewModelScope.launch {
            processBitmap(original, overrideSettings, incrementStats = false)
        }
    }

    private suspend fun processBitmap(
        original: Bitmap,
        activeSettings: AppSettings,
        incrementStats: Boolean,
        isVideoFrame: Boolean = false,
        uncroppedSource: Bitmap = _studioState.value.uncroppedBitmap ?: original,
        cropPreset: PhotoCropPreset = _studioState.value.cropPreset,
        videoUri: Uri? = _studioState.value.videoUri
    ) {
        _studioState.value = _studioState.value.copy(originalBitmap = original, isProcessing = true, message = null)
        val outcome = withContext(Dispatchers.Default) {
            detectorEngine.resetTrackingState()
            val effectiveTarget = if (activeSettings.defaultRenderMode == com.aistudio.ghaddalbasar.khfpzm.ai.BlurRenderMode.MEDIATOR_CONTOUR) {
                BlurTarget.EYES_ONLY
            } else {
                activeSettings.blurTarget
            }
            val result = detectorEngine.detectMasks(
                bitmap = original,
                personFilter = activeSettings.personFilter,
                blurTarget = effectiveTarget,
                isStaticFrame = !isVideoFrame,
                femaleAuditThreshold = activeSettings.femaleAuditThreshold,
                maleAuditThreshold = activeSettings.maleAuditThreshold
            )
            val autoLockId = if (activeSettings.smartLockEnabled) {
                result.masks.maxByOrNull { it.targetNormBounds.width() * it.targetNormBounds.height() }?.trackingId
            } else {
                null
            }
            val blurred = renderStudioBitmap(original, result.masks, autoLockId, activeSettings)
            Triple(result, blurred, autoLockId)
        }
        val (result, blurred, lockedId) = outcome
        if (isVideoFrame) {
            settingsRepository.incrementProtectedVideo(result.blurredCount)
        } else if (incrementStats) {
            settingsRepository.incrementProtectedPhoto(result.blurredCount)
        }
        val msg = when {
            result.hasOverride -> "تم تطبيق تمويه الجسم الكامل الإجباري (OVERRIDE)"
            result.blurredCount == 0 -> "لم يتم رصد وجوه مطابقة للفلتر المختار"
            lockedId != null -> "تم تطبيق «قفل ذكي» على الوجه المحدد • ${result.blurredCount} هدف"
            isVideoFrame -> "جارٍ تتبع الفيديو (${result.blurredCount} هدف) • قناع الوسيط الموحّد"
            else -> "تم تمويه ${result.blurredCount} هدف • اضغط على وجه لقفل «قفل ذكي»"
        }
        _studioState.value = _studioState.value.copy(
            originalBitmap = original,
            uncroppedBitmap = uncroppedSource,
            cropPreset = cropPreset,
            blurredBitmap = blurred,
            isProcessing = false,
            detectedCount = result.blurredCount,
            hasOverride = result.hasOverride,
            message = msg,
            detectedMasks = result.masks,
            smartLockedTrackId = lockedId,
            videoUri = if (isVideoFrame) videoUri else null,
            videoTimeline = if (isVideoFrame) _studioState.value.videoTimeline else emptyList(),
            isAnalyzingVideo = if (isVideoFrame) _studioState.value.isAnalyzingVideo else false
        )
    }

    fun saveBlurredToGallery() {
        val state = _studioState.value
        val activeVideoUri = state.videoUri
        if (activeVideoUri != null) {
            val activeSettings = settings.value
            viewModelScope.launch {
                val latestState = _studioState.value
                _studioState.value = latestState.copy(
                    isProcessing = true,
                    isExportingVideo = true,
                    videoExportProgress = 0,
                    message = "جارٍ التصدير بمرور واحد إلى MP4 (0%)..."
                )
                val singlePassTracker = buildSinglePassVideoTracker(activeSettings)
                val savedUri = withContext(Dispatchers.IO) {
                    BlurredVideoExporter.exportAndSaveToGalleryUri(
                        context = getApplication(),
                        sourceUri = activeVideoUri,
                        timeline = emptyList(),
                        blurStyle = activeSettings.blurStyle,
                        intensity = if (latestState.hasOverride) 1.0f else activeSettings.blurIntensity,
                        grayscale = activeSettings.grayscaleBlur,
                        renderMode = BlurRenderMode.MEDIATOR_CONTOUR,
                        showSmartLockChrome = activeSettings.showSmartLockChrome,
                        liveFrameTracker = singlePassTracker,
                        onProgress = { pct ->
                            _studioState.value = _studioState.value.copy(
                                videoExportProgress = pct,
                                message = "جارٍ التصدير بمرور واحد إلى MP4 ($pct%)..."
                            )
                        }
                    )
                }
                _studioState.value = _studioState.value.copy(
                    isProcessing = false,
                    isExportingVideo = false,
                    videoExportProgress = if (savedUri != null) 100 else 0,
                    message = if (savedUri != null) {
                        "تم حفظ الفيديو المموّه كاملاً (.mp4) بمرور واحد في المعرض"
                    } else {
                        "تعذر تصدير الفيديو المموّه على هذا الجهاز"
                    }
                )
            }
            return
        }

        val bmp = state.blurredBitmap ?: return
        viewModelScope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    val context = getApplication<Application>()
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, "ghadd_${System.currentTimeMillis()}.jpg")
                        put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/GhaddAlBasar")
                        }
                    }
                    val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                        ?: return@runCatching false
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        bmp.compress(Bitmap.CompressFormat.JPEG, 92, out)
                    } ?: false
                }.getOrDefault(false)
            }
            _studioState.value = _studioState.value.copy(
                message = if (saved) "تم حفظ الصورة في المعرض" else "تعذر حفظ الصورة"
            )
        }
    }

    fun shareBlurredImage(context: Context) {
        val state = _studioState.value
        val activeVideoUri = state.videoUri
        if (activeVideoUri != null) {
            val activeSettings = settings.value
            viewModelScope.launch {
                val latestState = _studioState.value
                _studioState.value = latestState.copy(
                    isProcessing = true,
                    isExportingVideo = true,
                    videoExportProgress = 0,
                    message = "جارٍ تجهيز ملف MP4 بمرور واحد للمشاركة (0%)..."
                )
                val singlePassTracker = buildSinglePassVideoTracker(activeSettings)
                val sharedUri = withContext(Dispatchers.IO) {
                    runCatching {
                        val dir = File(context.cacheDir, "shared").apply { mkdirs() }
                        val outFile = File(dir, "ghadd_video_share_${System.currentTimeMillis()}.mp4")
                        val ok = BlurredVideoExporter.exportToFile(
                            context = getApplication(),
                            sourceUri = activeVideoUri,
                            outputFile = outFile,
                            timeline = emptyList(),
                            blurStyle = activeSettings.blurStyle,
                            intensity = if (latestState.hasOverride) 1.0f else activeSettings.blurIntensity,
                            grayscale = activeSettings.grayscaleBlur,
                            renderMode = BlurRenderMode.MEDIATOR_CONTOUR,
                            showSmartLockChrome = activeSettings.showSmartLockChrome,
                            liveFrameTracker = singlePassTracker,
                            onProgress = { pct ->
                                _studioState.value = _studioState.value.copy(
                                    videoExportProgress = pct,
                                    message = "جارٍ تجهيز ملف MP4 بمرور واحد للمشاركة ($pct%)..."
                                )
                            }
                        )
                        if (ok && outFile.exists() && outFile.length() > 0L) {
                            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
                        } else {
                            null
                        }
                    }.getOrNull()
                }
                _studioState.value = _studioState.value.copy(
                    isProcessing = false,
                    isExportingVideo = false,
                    videoExportProgress = if (sharedUri != null) 100 else 0,
                    message = if (sharedUri != null) "تم تجهيز ملف الفيديو (.mp4) للمشاركة" else "تعذر تصدير الفيديو للمشاركة"
                )
                if (sharedUri != null) {
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "video/mp4"
                        putExtra(Intent.EXTRA_STREAM, sharedUri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    runCatching {
                        context.startActivity(Intent.createChooser(intent, "مشاركة الفيديو المموّه (MP4)"))
                    }.onFailure {
                        _studioState.value = _studioState.value.copy(message = "لا يوجد تطبيق متاح لمشاركة الفيديو")
                    }
                }
            }
            return
        }

        val bmp = state.blurredBitmap ?: return
        viewModelScope.launch {
            val uri = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File(context.cacheDir, "shared").apply { mkdirs() }
                    val file = File(dir, "ghadd_share_${System.currentTimeMillis()}.jpg")
                    FileOutputStream(file).use { out ->
                        bmp.compress(Bitmap.CompressFormat.JPEG, 92, out)
                    }
                    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                }.getOrNull()
            } ?: return@launch

            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "image/jpeg"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            runCatching {
                context.startActivity(Intent.createChooser(intent, "مشاركة الصورة المموّهة"))
            }.onFailure {
                _studioState.value = _studioState.value.copy(message = "لا يوجد تطبيق متاح للمشاركة")
            }
        }
    }

    private fun decodeBitmap(context: Context, uri: Uri): Bitmap? = runCatching {
        val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, _, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.isMutableRequired = true
            }
        } else {
            @Suppress("DEPRECATION")
            MediaStore.Images.Media.getBitmap(context.contentResolver, uri)
        }
        val maxDim = 1440
        val processed = if (maxOf(raw.width, raw.height) > maxDim) {
            val scale = maxDim.toFloat() / maxOf(raw.width, raw.height).toFloat()
            Bitmap.createScaledBitmap(raw, (raw.width * scale).toInt().coerceAtLeast(1), (raw.height * scale).toInt().coerceAtLeast(1), true)
        } else {
            raw.copy(Bitmap.Config.ARGB_8888, true)
        }
        if (processed !== raw && !raw.isRecycled) raw.recycle()
        processed
    }.getOrNull()

    private fun scaleVideoBitmap(raw: Bitmap, maxDim: Int): Bitmap {
        return if (maxOf(raw.width, raw.height) > maxDim) {
            val scale = maxDim.toFloat() / maxOf(raw.width, raw.height).toFloat()
            Bitmap.createScaledBitmap(
                raw,
                (raw.width * scale).toInt().coerceAtLeast(1),
                (raw.height * scale).toInt().coerceAtLeast(1),
                true
            )
        } else {
            raw.copy(Bitmap.Config.ARGB_8888, true)
        }
    }

    private fun extractVideoFrame(context: Context, uri: Uri, timeMs: Long = 0L): Bitmap? = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            val raw = retriever.getFrameAtTime(timeMs * 1_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return null
            val scaled = scaleVideoBitmap(raw, 1280)
            if (scaled !== raw && !raw.isRecycled) raw.recycle()
            scaled
        } finally {
            runCatching { retriever.release() }
        }
    }.getOrNull()

    override fun onCleared() {
        videoAnalysisJob?.cancel()
        detectorEngine.close()
        super.onCleared()
    }
}
