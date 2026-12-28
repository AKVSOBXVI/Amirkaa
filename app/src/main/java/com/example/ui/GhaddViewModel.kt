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
    val videoExportProgress: Int = 0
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
            BlurRenderer.renderGroupedMasks(
                source = original,
                groups = allGroups,
                style = activeSettings.blurStyle,
                intensity = if (masks.any { it.isOverrideLingerieBody }) 1.0f else activeSettings.blurIntensity,
                grayscale = activeSettings.grayscaleBlur,
                renderMode = BlurRenderMode.MEDIATOR_CONTOUR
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

    fun loadAndBlurImage(uri: Uri) {
        videoAnalysisJob?.cancel()
        viewModelScope.launch {
            _studioState.value = _studioState.value.copy(
                isProcessing = true,
                message = null,
                videoUri = null,
                videoTimeline = emptyList(),
                isAnalyzingVideo = false,
                cropPreset = PhotoCropPreset.ORIGINAL
            )
            val decoded = withContext(Dispatchers.IO) { decodeBitmap(getApplication(), uri) }
            if (decoded == null) {
                _studioState.value = _studioState.value.copy(
                    isProcessing = false,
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

    fun loadAndBlurVideoFrame(uri: Uri) {
        videoAnalysisJob?.cancel()
        videoAnalysisJob = viewModelScope.launch {
            val activeSettings = settings.value
            _studioState.value = _studioState.value.copy(
                isProcessing = true,
                isAnalyzingVideo = true,
                videoUri = uri,
                videoTimeline = emptyList(),
                message = "جارٍ تحليل الفيديو وتفعيل تتبع VSYNC بقناع الوسيط..."
            )
            val context = getApplication<Application>()
            val firstFrame = withContext(Dispatchers.IO) { extractVideoFrame(context, uri, 0L) }
            if (firstFrame == null) {
                _studioState.value = _studioState.value.copy(
                    isProcessing = false,
                    isAnalyzingVideo = false,
                    videoUri = null,
                    message = "تعذر استخراج إطارات من الفيديو المختار"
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
            val collected = ArrayList<VideoTrackedKeyframe>()
            val analyzed = withContext(Dispatchers.IO) {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(context, uri)
                    val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                    val maxSamples = 60
                    val stepMs = if (durationMs > 0L) (durationMs / (maxSamples - 1).coerceAtLeast(1)).coerceAtLeast(80L) else 150L
                    val sampleTimes = if (durationMs > 0L) {
                        (0 until maxSamples).map { i -> min(durationMs, i * stepMs) }.distinct()
                    } else {
                        listOf(0L)
                    }
                    detectorEngine.resetTrackingState()
                    val videoCoordinators = HashMap<String, com.aistudio.ghaddalbasar.khfpzm.ai.SingleLayerBlurCoordinator>()
                    for (tMs in sampleTimes) {
                        val raw = retriever.getFrameAtTime(tMs * 1_000L, MediaMetadataRetriever.OPTION_CLOSEST)
                            ?: retriever.getFrameAtTime(tMs * 1_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                            ?: continue
                        val scaled = scaleVideoBitmap(raw, 720)
                        if (scaled !== raw && !raw.isRecycled) raw.recycle()
                        try {
                            val result = detectorEngine.detectMasks(
                                bitmap = scaled,
                                personFilter = activeSettings.personFilter,
                                blurTarget = activeSettings.blurTarget,
                                isStaticFrame = false,
                                nowMs = tMs,
                                femaleAuditThreshold = activeSettings.femaleAuditThreshold,
                                maleAuditThreshold = activeSettings.maleAuditThreshold
                            )
                            val rawGroups = MultiPersonMaskGrouper.groupFocusedMasks(result.masks)
                            val seenIds = HashSet<String>(rawGroups.size)
                            val groups = ArrayList<GroupedBlurRegion>(rawGroups.size)
                            val colorMap = HashMap<String, Int>(rawGroups.size)
                            val bw = scaled.width.toFloat()
                            val bh = scaled.height.toFloat()
                            for (g in rawGroups) {
                                seenIds.add(g.groupId)
                                val coord = videoCoordinators.getOrPut(g.groupId) {
                                    com.aistudio.ghaddalbasar.khfpzm.ai.SingleLayerBlurCoordinator(holdTimeoutMs = 140L)
                                }
                                val stepped = coord.step(
                                    trackId = g.groupId,
                                    detectedBounds = g.bounds,
                                    nowMs = tMs,
                                    isOverrideLingerieBody = g.isOverrideLingerieBody,
                                    rollAngleDeg = g.rollAngleDeg,
                                    yawAngleDeg = g.yawAngleDeg,
                                    contour = g.contour
                                )
                                val smoothed = if (stepped != null) {
                                    g.copy(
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
                                    g
                                }
                                groups.add(smoothed)
                                val gl = (smoothed.bounds.left * bw).roundToInt().coerceIn(0, scaled.width - 1)
                                val gt = (smoothed.bounds.top * bh).roundToInt().coerceIn(0, scaled.height - 1)
                                val gr = (smoothed.bounds.right * bw).roundToInt().coerceIn(gl + 1, scaled.width)
                                val gb = (smoothed.bounds.bottom * bh).roundToInt().coerceIn(gt + 1, scaled.height)
                                colorMap[smoothed.groupId] = BlurRenderer.computeSkinToneHazeColor(
                                    source = scaled,
                                    left = gl,
                                    top = gt,
                                    safeW = gr - gl,
                                    safeH = gb - gt,
                                    grayscale = activeSettings.grayscaleBlur
                                )
                            }
                            videoCoordinators.keys.toList().forEach { id ->
                                if (id !in seenIds) {
                                    val held = videoCoordinators[id]?.step(id, null, tMs)
                                    if (held == null) {
                                        videoCoordinators.remove(id)
                                    } else {
                                        groups.add(
                                            GroupedBlurRegion(
                                                groupId = id,
                                                memberIds = listOf(id),
                                                bounds = held.unifiedBounds,
                                                contour = held.contour,
                                                isOverrideLingerieBody = held.isOverrideLingerieBody,
                                                velocityX = held.velocityX,
                                                velocityY = held.velocityY,
                                                velocityW = held.velocityW,
                                                velocityH = held.velocityH,
                                                rollAngleDeg = held.rollAngleDeg,
                                                yawAngleDeg = held.yawAngleDeg
                                            )
                                        )
                                    }
                                }
                            }
                            collected.add(
                                VideoTrackedKeyframe(
                                    timestampMs = tMs,
                                    groups = groups,
                                    colorsByGroupId = colorMap
                                )
                            )
                            if (collected.size == 1 || collected.size % 3 == 0) {
                                val snapshot = collected.toList()
                                withContext(Dispatchers.Main) {
                                    _studioState.value = _studioState.value.copy(
                                        videoTimeline = snapshot,
                                        isAnalyzingVideo = true
                                    )
                                }
                            }
                        } finally {
                            if (!scaled.isRecycled) scaled.recycle()
                        }
                    }
                    collected.toList()
                } catch (_: Throwable) {
                    collected.toList()
                } finally {
                    runCatching { retriever.release() }
                }
            }
            _studioState.value = _studioState.value.copy(
                videoTimeline = analyzed,
                isAnalyzingVideo = false,
                message = if (analyzed.isNotEmpty()) {
                    "تتبع الفيديو جاهز (${analyzed.size} إطار مرجعي) • تصدير MP4 متواصل بقناع الوسيط"
                } else {
                    "لم يتم رصد وجوه مطابقة للفلتر في الفيديو"
                }
            )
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
            val result = detectorEngine.detectMasks(
                bitmap = original,
                personFilter = activeSettings.personFilter,
                blurTarget = activeSettings.blurTarget,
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
                val pendingJob = videoAnalysisJob
                if (pendingJob?.isActive == true) {
                    _studioState.value = _studioState.value.copy(
                        isProcessing = true,
                        isExportingVideo = true,
                        videoExportProgress = 0,
                        message = "جارٍ استكمال تتبع الإطارات قبل تصدير الفيديو..."
                    )
                    pendingJob.join()
                }
                val latestState = _studioState.value
                val timeline = latestState.videoTimeline
                _studioState.value = latestState.copy(
                    isProcessing = true,
                    isExportingVideo = true,
                    videoExportProgress = 0,
                    message = "جارٍ تصدير وحفظ الفيديو المموّه MP4 (0%)..."
                )
                val savedUri = withContext(Dispatchers.IO) {
                    BlurredVideoExporter.exportAndSaveToGalleryUri(
                        context = getApplication(),
                        sourceUri = activeVideoUri,
                        timeline = timeline,
                        blurStyle = activeSettings.blurStyle,
                        intensity = if (latestState.hasOverride) 1.0f else activeSettings.blurIntensity,
                        grayscale = activeSettings.grayscaleBlur,
                        onProgress = { pct ->
                            _studioState.value = _studioState.value.copy(
                                videoExportProgress = pct,
                                message = "جارٍ تصدير وحفظ الفيديو المموّه MP4 ($pct%)..."
                            )
                        }
                    )
                }
                _studioState.value = _studioState.value.copy(
                    isProcessing = false,
                    isExportingVideo = false,
                    videoExportProgress = if (savedUri != null) 100 else 0,
                    message = if (savedUri != null) {
                        "تم حفظ الفيديو المموّه كاملاً (.mp4) في المعرض (Movies/GhaddAlBasar)"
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
                val pendingJob = videoAnalysisJob
                if (pendingJob?.isActive == true) {
                    _studioState.value = _studioState.value.copy(
                        isProcessing = true,
                        isExportingVideo = true,
                        videoExportProgress = 0,
                        message = "جارٍ استكمال تتبع الفيديو قبل المشاركة..."
                    )
                    pendingJob.join()
                }
                val latestState = _studioState.value
                _studioState.value = latestState.copy(
                    isProcessing = true,
                    isExportingVideo = true,
                    videoExportProgress = 0,
                    message = "جارٍ تجهيز ملف MP4 المموّه للمشاركة (0%)..."
                )
                val sharedUri = withContext(Dispatchers.IO) {
                    runCatching {
                        val dir = File(context.cacheDir, "shared").apply { mkdirs() }
                        val outFile = File(dir, "ghadd_video_share_${System.currentTimeMillis()}.mp4")
                        val ok = BlurredVideoExporter.exportToFile(
                            context = getApplication(),
                            sourceUri = activeVideoUri,
                            outputFile = outFile,
                            timeline = latestState.videoTimeline,
                            blurStyle = activeSettings.blurStyle,
                            intensity = if (latestState.hasOverride) 1.0f else activeSettings.blurIntensity,
                            grayscale = activeSettings.grayscaleBlur,
                            onProgress = { pct ->
                                _studioState.value = _studioState.value.copy(
                                    videoExportProgress = pct,
                                    message = "جارٍ تجهيز ملف MP4 المموّه للمشاركة ($pct%)..."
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
