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

data class StudioUiState(
    val originalBitmap: Bitmap? = null,
    val blurredBitmap: Bitmap? = null,
    val isProcessing: Boolean = false,
    val detectedCount: Int = 0,
    val hasOverride: Boolean = false,
    val message: String? = null,
    val detectedMasks: List<FocusedBlurMask> = emptyList(),
    val smartLockedTrackId: Int? = null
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

    fun loadAndBlurImage(uri: Uri) {
        viewModelScope.launch {
            _studioState.value = _studioState.value.copy(isProcessing = true, message = null)
            val decoded = withContext(Dispatchers.IO) { decodeBitmap(getApplication(), uri) }
            if (decoded == null) {
                _studioState.value = _studioState.value.copy(
                    isProcessing = false,
                    message = "تعذر قراءة الصورة المختارة"
                )
                return@launch
            }
            processBitmap(decoded, settings.value, incrementStats = true)
        }
    }

    fun loadAndBlurVideoFrame(uri: Uri) {
        viewModelScope.launch {
            _studioState.value = _studioState.value.copy(isProcessing = true, message = null)
            val frame = withContext(Dispatchers.IO) { extractVideoFrame(getApplication(), uri) }
            if (frame == null) {
                _studioState.value = _studioState.value.copy(
                    isProcessing = false,
                    message = "تعذر استخراج إطار من الفيديو المختار"
                )
                return@launch
            }
            processBitmap(frame, settings.value, incrementStats = false, isVideoFrame = true)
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
        isVideoFrame: Boolean = false
    ) {
        _studioState.value = _studioState.value.copy(originalBitmap = original, isProcessing = true, message = null)
        val outcome = withContext(Dispatchers.Default) {
            detectorEngine.resetTrackingState()
            val result = detectorEngine.detectMasks(
                bitmap = original,
                personFilter = activeSettings.personFilter,
                blurTarget = activeSettings.blurTarget,
                isStaticFrame = true,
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
            isVideoFrame -> "تم تمويه إطار الفيديو (${result.blurredCount} هدف) • جاهز للحفظ المحلي"
            else -> "تم تمويه ${result.blurredCount} هدف • اضغط على وجه لقفل «قفل ذكي»"
        }
        _studioState.value = StudioUiState(
            originalBitmap = original,
            blurredBitmap = blurred,
            isProcessing = false,
            detectedCount = result.blurredCount,
            hasOverride = result.hasOverride,
            message = msg,
            detectedMasks = result.masks,
            smartLockedTrackId = lockedId
        )
    }

    fun saveBlurredToGallery() {
        val bmp = _studioState.value.blurredBitmap ?: return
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
        val bmp = _studioState.value.blurredBitmap ?: return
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

    private fun extractVideoFrame(context: Context, uri: Uri): Bitmap? = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            val raw = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return null
            val maxDim = 1280
            val scaled = if (maxOf(raw.width, raw.height) > maxDim) {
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
            if (scaled !== raw && !raw.isRecycled) raw.recycle()
            scaled
        } finally {
            runCatching { retriever.release() }
        }
    }.getOrNull()

    override fun onCleared() {
        detectorEngine.close()
        super.onCleared()
    }
}
