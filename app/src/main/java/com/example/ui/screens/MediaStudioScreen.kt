package com.example.ui.screens

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.SaveAlt
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.R
import com.example.domain.model.AppSettings
import com.example.domain.model.PersonFilter
import com.example.ui.PhotoCropPreset
import com.example.ui.StudioUiState
import com.example.ui.components.ChipWrapRow
import com.example.ui.components.EmeraldChoiceChip
import com.example.ui.components.GhaddScreenHeader
import com.example.ui.components.GhaddSegmentedTabs
import com.example.ui.components.VideoMaskPreviewPlayer

@Composable
fun MediaStudioScreen(
    settings: AppSettings,
    state: StudioUiState,
    onPickPhotoUri: (Uri) -> Unit,
    onPickVideoUri: (Uri) -> Unit = onPickPhotoUri,
    onCreateCameraUri: (Context) -> Uri? = { null },
    onCreateVideoUri: (Context) -> Uri? = { null },
    onCropPreset: (PhotoCropPreset) -> Unit = {},
    onNotifyMessage: (String) -> Unit = {},
    onFilterChange: (PersonFilter) -> Unit,
    onToggleSmartLockAt: (Float, Float) -> Unit = { _, _ -> },
    onClearSmartLock: () -> Unit = {},
    onSave: () -> Unit,
    onShare: (Context) -> Unit,
    onPhotoCapturedUri: (Uri) -> Unit = onPickPhotoUri,
    onVideoCapturedUri: (Uri) -> Unit = onPickVideoUri,
    onDiscardCapture: () -> Unit = {},
    onContinueCapture: () -> Unit = {}
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        GhaddScreenHeader(
            title = "معالج الوسائط",
            subtitle = "قناع عضوي ناعم • التقاط وحفظ محلي"
        )
        MediaStudioPanel(
            settings = settings,
            state = state,
            onPickPhotoUri = onPickPhotoUri,
            onPickVideoUri = onPickVideoUri,
            onCreateCameraUri = onCreateCameraUri,
            onCreateVideoUri = onCreateVideoUri,
            onCropPreset = onCropPreset,
            onNotifyMessage = onNotifyMessage,
            onFilterChange = onFilterChange,
            onToggleSmartLockAt = onToggleSmartLockAt,
            onClearSmartLock = onClearSmartLock,
            onSave = onSave,
            onShare = onShare,
            onPhotoCapturedUri = onPhotoCapturedUri,
            onVideoCapturedUri = onVideoCapturedUri,
            onDiscardCapture = onDiscardCapture,
            onContinueCapture = onContinueCapture
        )
    }
}

@Composable
fun MediaStudioPanel(
    settings: AppSettings,
    state: StudioUiState,
    onPickPhotoUri: (Uri) -> Unit,
    onPickVideoUri: (Uri) -> Unit,
    onCreateCameraUri: (Context) -> Uri?,
    onCreateVideoUri: (Context) -> Uri? = { null },
    onCropPreset: (PhotoCropPreset) -> Unit = {},
    onNotifyMessage: (String) -> Unit,
    onFilterChange: (PersonFilter) -> Unit,
    onToggleSmartLockAt: (Float, Float) -> Unit = { _, _ -> },
    onClearSmartLock: () -> Unit = {},
    onSave: () -> Unit,
    onShare: (Context) -> Unit,
    onPhotoCapturedUri: (Uri) -> Unit = onPickPhotoUri,
    onVideoCapturedUri: (Uri) -> Unit = onPickVideoUri,
    onDiscardCapture: () -> Unit = {},
    onContinueCapture: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var showingOriginal by remember { mutableStateOf(false) }
    var previewBoxSize by remember { mutableStateOf(IntSize.Zero) }
    // 0 = الصور, 1 = الفيديو
    var mediaTabIndex by rememberSaveable { mutableIntStateOf(0) }
    var pendingCaptureUri by remember { mutableStateOf<Uri?>(null) }

    val imagePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) onPickPhotoUri(uri)
    }

    val videoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()?.lowercase()
            val pathLower = uri.toString().lowercase()
            val isVideo = (mime != null && mime.startsWith("video/")) ||
                pathLower.endsWith(".mp4") ||
                pathLower.endsWith(".mkv") ||
                pathLower.endsWith(".webm") ||
                pathLower.endsWith(".mov") ||
                pathLower.endsWith(".3gp")
            if (isVideo) {
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
                onPickVideoUri(uri)
            } else {
                onNotifyMessage("الملف المختار ليس فيديو — يرجى اختيار ملف MP4 أو MKV")
            }
        }
    }

    val cameraCaptureLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture()
    ) { success ->
        val uri = pendingCaptureUri
        if (success && uri != null) {
            onPhotoCapturedUri(uri)
        } else if (!success) {
            onNotifyMessage("تم إلغاء التقاط الصورة")
        }
    }

    var pendingVideoUri by remember { mutableStateOf<Uri?>(null) }
    var pendingCaptureMode by remember { mutableStateOf(0) } // 0 = photo, 1 = video

    val videoCaptureLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CaptureVideo()
    ) { success ->
        val uri = pendingVideoUri
        if (success && uri != null) {
            onVideoCapturedUri(uri)
        } else if (!success) {
            onNotifyMessage("تم إلغاء تصوير الفيديو")
        }
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            if (pendingCaptureMode == 1) {
                val uri = onCreateVideoUri(context)
                if (uri != null) {
                    pendingVideoUri = uri
                    videoCaptureLauncher.launch(uri)
                } else {
                    onNotifyMessage("تعذر تجهيز ملف حفظ الفيديو")
                }
            } else {
                val uri = onCreateCameraUri(context)
                if (uri != null) {
                    pendingCaptureUri = uri
                    cameraCaptureLauncher.launch(uri)
                } else {
                    onNotifyMessage("تعذر تجهيز ملف حفظ الصورة الملتقطة")
                }
            }
        } else {
            onNotifyMessage("يرجى منح إذن الكاميرا لاستخدام ميزة التصوير")
        }
    }

    fun launchCameraCapture() {
        pendingCaptureMode = 0
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            val uri = onCreateCameraUri(context)
            if (uri != null) {
                pendingCaptureUri = uri
                cameraCaptureLauncher.launch(uri)
            } else {
                onNotifyMessage("تعذر تجهيز ملف حفظ الصورة الملتقطة")
            }
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    fun launchVideoCapture() {
        pendingCaptureMode = 1
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            val uri = onCreateVideoUri(context)
            if (uri != null) {
                pendingVideoUri = uri
                videoCaptureLauncher.launch(uri)
            } else {
                onNotifyMessage("تعذر تجهيز ملف حفظ الفيديو")
            }
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        GhaddSegmentedTabs(
            labels = listOf("الصور", "الفيديو"),
            selectedIndex = mediaTabIndex,
            onSelect = { mediaTabIndex = it },
            testTagPrefix = "studio_media_tab"
        )

        ChipWrapRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalSpacing = 8.dp,
            verticalSpacing = 8.dp
        ) {
            PersonFilter.entries.forEach { filter ->
                EmeraldChoiceChip(
                    selected = settings.personFilter == filter,
                    label = filter.displayNameAr,
                    onClick = { onFilterChange(filter) },
                    modifier = Modifier.testTag("studio_filter_${filter.name.lowercase()}")
                )
            }
        }

        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .height(310.dp)
                .clip(RoundedCornerShape(22.dp))
                .border(
                    width = 1.dp,
                    color = if (state.blurredBitmap != null) {
                        MaterialTheme.colorScheme.outlineVariant
                    } else {
                        MaterialTheme.colorScheme.outline
                    },
                    shape = RoundedCornerShape(22.dp)
                )
                .onSizeChanged { previewBoxSize = it }
                .pointerInput(state.originalBitmap, state.blurredBitmap, state.detectedMasks, previewBoxSize) {
                    detectTapGestures(
                        onTap = { offset ->
                            val bmp = state.originalBitmap ?: return@detectTapGestures
                            val bw = previewBoxSize.width.toFloat()
                            val bh = previewBoxSize.height.toFloat()
                            if (bw <= 1f || bh <= 1f || bmp.width <= 0 || bmp.height <= 0) return@detectTapGestures
                            val scale = minOf(bw / bmp.width.toFloat(), bh / bmp.height.toFloat())
                            val drawW = bmp.width * scale
                            val drawH = bmp.height * scale
                            val left = (bw - drawW) * 0.5f
                            val top = (bh - drawH) * 0.5f
                            val nx = (offset.x - left) / drawW
                            val ny = (offset.y - top) / drawH
                            if (nx in 0f..1f && ny in 0f..1f) {
                                onToggleSmartLockAt(nx, ny)
                            }
                        },
                        onLongPress = {
                            if (state.originalBitmap != null) {
                                showingOriginal = true
                            }
                        },
                        onPress = {
                            tryAwaitRelease()
                            showingOriginal = false
                        }
                    )
                },
            color = MaterialTheme.colorScheme.surfaceVariant
        ) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                val activeVideoUri = state.videoUri
                val activeBitmap = if (showingOriginal) {
                    state.originalBitmap
                } else {
                    state.blurredBitmap ?: state.originalBitmap
                }
                if (activeVideoUri != null && !showingOriginal) {
                    VideoMaskPreviewPlayer(
                        videoUri = activeVideoUri,
                        timeline = state.videoTimeline,
                        isAnalyzing = state.isAnalyzingVideo,
                        settings = settings.copy(
                            defaultRenderMode = com.aistudio.ghaddalbasar.khfpzm.ai.BlurRenderMode.MEDIATOR_CONTOUR
                        ),
                        modifier = Modifier.fillMaxSize()
                    )
                } else if (activeBitmap != null) {
                    Image(
                        bitmap = activeBitmap.asImageBitmap(),
                        contentDescription = stringResource(R.string.studio_title),
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize()
                    )
                    if (state.smartLockedTrackId != null) {
                        Surface(
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(10.dp),
                            shape = RoundedCornerShape(50.dp),
                            color = MaterialTheme.colorScheme.background.copy(alpha = 0.86f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                        ) {
                            Text(
                                text = "قفل ذكي نشط",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onBackground,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                                maxLines = 1
                            )
                        }
                    }
                    Surface(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(10.dp),
                        shape = RoundedCornerShape(50.dp),
                        color = MaterialTheme.colorScheme.background.copy(alpha = 0.82f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Text(
                            text = if (showingOriginal) {
                                "الأصل"
                            } else if (state.detectedMasks.isNotEmpty()) {
                                "اضغط على وجه لـ «قفل ذكي» • مطولاً للمقارنة"
                            } else {
                                "اضغط مطولاً للمقارنة"
                            },
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onBackground,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                            maxLines = 1
                        )
                    }
                } else {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.padding(24.dp)
                    ) {
                        Icon(
                            imageVector = if (mediaTabIndex == 0) Icons.Outlined.PhotoLibrary else Icons.Outlined.Videocam,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(46.dp)
                        )
                        Text(
                            text = if (mediaTabIndex == 0) {
                                "اختر صورة أو التقطها بالكاميرا للتمويه والقص والحفظ المحلي"
                            } else {
                                "سجّل فيديو كاملاً متواصلاً أو اختر مقطعاً محفوظاً لتتبعه وحفظه مموّهاً بالكامل"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (state.isProcessing) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                }
            }
        }

        if (state.smartLockedTrackId != null) {
            OutlinedButton(
                onClick = onClearSmartLock,
                shape = RoundedCornerShape(50.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("studio_unlock_smart_lock_btn")
            ) {
                Text(
                    text = "إلغاء القفل الذكي والعودة للقناع العضوي",
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1
                )
            }
        }

        if (state.isExportingVideo) {
            LinearProgressIndicator(
                progress = { (state.videoExportProgress / 100f).coerceIn(0f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(50.dp))
                    .testTag("studio_video_export_progress"),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceVariant
            )
        }

        state.message?.let { msg ->
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.primaryContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                shape = RoundedCornerShape(14.dp)
            ) {
                Text(
                    text = msg,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
        }

        if (state.videoUri == null && state.originalBitmap != null) {
            ChipWrapRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalSpacing = 8.dp,
                verticalSpacing = 8.dp
            ) {
                PhotoCropPreset.entries.forEach { preset ->
                    EmeraldChoiceChip(
                        selected = state.cropPreset == preset,
                        label = preset.labelAr,
                        onClick = { onCropPreset(preset) },
                        modifier = Modifier.testTag("studio_crop_${preset.name.lowercase()}")
                    )
                }
            }
        }

        if (mediaTabIndex == 0) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = {
                        imagePicker.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                        )
                    },
                    shape = RoundedCornerShape(50.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .height(50.dp)
                        .testTag("pick_photo_button")
                ) {
                    Icon(Icons.Outlined.PhotoLibrary, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "اختيار صورة",
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                OutlinedButton(
                    onClick = ::launchCameraCapture,
                    shape = RoundedCornerShape(50.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .weight(1f)
                        .height(50.dp)
                        .testTag("capture_photo_button")
                ) {
                    Icon(Icons.Outlined.CameraAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "التقاط صور",
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = {
                        videoPicker.launch(
                            arrayOf("video/mp4", "video/x-matroska", "video/webm", "video/*")
                        )
                    },
                    shape = RoundedCornerShape(50.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .height(50.dp)
                        .testTag("pick_video_button")
                ) {
                    Icon(Icons.Outlined.Videocam, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "فيديو MP4/MKV",
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                OutlinedButton(
                    onClick = ::launchVideoCapture,
                    shape = RoundedCornerShape(50.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .weight(1f)
                        .height(50.dp)
                        .testTag("capture_video_button")
                ) {
                    Icon(Icons.Outlined.CameraAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "تصوير فيديو",
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
        ) {
            Text(
                text = "التقاط وحفظ محلي • إمكانية حفظ الصور والملفات المموهة",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
            )
        }

        if (state.pendingCaptureReview && (state.blurredBitmap != null || state.videoUri != null)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedButton(
                    onClick = onDiscardCapture,
                    shape = RoundedCornerShape(50.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("capture_discard_btn")
                ) {
                    Text(
                        text = "تجاهل",
                        color = MaterialTheme.colorScheme.onBackground,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1
                    )
                }
                Button(
                    onClick = onContinueCapture,
                    shape = RoundedCornerShape(50.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("capture_continue_btn")
                ) {
                    Text(
                        text = "متابعة",
                        fontWeight = FontWeight.Bold,
                        maxLines = 1
                    )
                }
            }
        } else if (state.blurredBitmap != null || state.videoUri != null) {
            var showSaveConfirmDialog by remember { mutableStateOf(false) }

            if (showSaveConfirmDialog) {
                val isVideo = state.videoUri != null
                AlertDialog(
                    onDismissRequest = { showSaveConfirmDialog = false },
                    containerColor = MaterialTheme.colorScheme.surface,
                    titleContentColor = MaterialTheme.colorScheme.onBackground,
                    textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    title = {
                        Text(
                            text = if (isVideo) "تأكيد حفظ الفيديو المموّه" else "تأكيد حفظ الصورة المموّهة",
                            fontWeight = FontWeight.Bold
                        )
                    },
                    text = {
                        Text(
                            text = if (isVideo) {
                                "هل ترغب في تصدير وحفظ الفيديو المموّه (MP4) في المعرض الآن؟ تتم المعاينة في الذاكرة فقط دون أي حفظ تلقائي."
                            } else {
                                "هل ترغب في حفظ الصورة المموّهة في المعرض الآن؟ تتم المعاينة في الذاكرة فقط دون أي حفظ تلقائي."
                            }
                        )
                    },
                    confirmButton = {
                        Button(
                            onClick = {
                                showSaveConfirmDialog = false
                                onSave()
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            ),
                            modifier = Modifier.testTag("confirm_save_dialog_btn")
                        ) {
                            Text(text = if (isVideo) "تصدير وحفظ" else "حفظ الآن", fontWeight = FontWeight.Bold)
                        }
                    },
                    dismissButton = {
                        TextButton(
                            onClick = { showSaveConfirmDialog = false },
                            modifier = Modifier.testTag("cancel_save_dialog_btn")
                        ) {
                            Text(text = "إلغاء", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedButton(
                    onClick = { showSaveConfirmDialog = true },
                    enabled = !state.isExportingVideo,
                    shape = RoundedCornerShape(50.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("save_photo_button")
                ) {
                    Icon(Icons.Outlined.SaveAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (state.videoUri != null) "حفظ MP4 كامل" else stringResource(R.string.save_result_btn),
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                OutlinedButton(
                    onClick = { onShare(context) },
                    enabled = !state.isExportingVideo,
                    shape = RoundedCornerShape(50.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("share_photo_button")
                ) {
                    Icon(Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (state.videoUri != null) "مشاركة MP4" else stringResource(R.string.share_result_btn),
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}
