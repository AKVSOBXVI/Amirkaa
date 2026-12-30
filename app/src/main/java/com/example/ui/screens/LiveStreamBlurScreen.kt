package com.example.ui.screens

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Choreographer
import android.view.Surface
import android.view.TextureView
import android.view.View
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Cameraswitch
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aistudio.ghaddalbasar.khfpzm.ai.BlurRenderMode
import com.aistudio.ghaddalbasar.khfpzm.ai.GroupedBlurRegion
import com.aistudio.ghaddalbasar.khfpzm.ai.MultiPersonMaskGrouper
import com.aistudio.ghaddalbasar.khfpzm.ai.SingleLayerBlurCoordinator
import com.example.ai.BlurRenderer
import com.example.ai.PersonDetectorEngine
import com.example.domain.model.AppSettings
import com.example.service.LiveStreamAppOption
import com.example.service.LiveStreamBlurService
import com.example.shared.AdaptiveResolutionController
import com.example.ui.components.ChipWrapRow
import com.example.ui.components.EmeraldChoiceChip
import com.example.ui.components.GhaddScreenHeader
import com.example.ui.components.GhaddSegmentedTabs
import com.example.ui.theme.ActiveShieldRed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Live tracked facial mask payload drawn on VSYNC over the Camera2 preview.
 */
private data class LiveMaskState(
    val groups: List<GroupedBlurRegion> = emptyList(),
    val colorsByGroupId: Map<String, Int> = emptyMap(),
    val renderMode: BlurRenderMode = BlurRenderMode.MEDIATOR_CONTOUR,
    val blurEnabled: Boolean = true,
    val showSmartLockChrome: Boolean = true
)

/**
 * VSYNC-aligned overlay drawing either:
 * - [BlurRenderMode.MEDIATOR_CONTOUR]: live skin-tone-sampled feathered organic/oval facial mask
 * - [BlurRenderMode.SHIELD_BOX]: wide feathered hazy box with subtle green tracking corners & "قفل ذكي" badge
 */
private class LiveBlurOverlayView(context: Context) : View(context) {
    private var state: LiveMaskState = LiveMaskState()
    private var running = false
    private val ovalPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val contourPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val contourPath = Path()
    private val rectPx = RectF()
    private val choreographer: Choreographer? = runCatching { Choreographer.getInstance() }.getOrNull()

    private val callback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            invalidate()
            choreographer?.postFrameCallback(this)
        }
    }

    fun updateState(newState: LiveMaskState) {
        state = newState
        invalidate()
    }

    fun startSync() {
        if (running) return
        running = true
        choreographer?.postFrameCallback(callback)
    }

    fun stopSync() {
        running = false
        choreographer?.removeFrameCallback(callback)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val snap = state
        if (!snap.blurEnabled || snap.groups.isEmpty() || width <= 1 || height <= 1) return

        val vw = width.toFloat()
        val vh = height.toFloat()
        val fallbackColor = BlurRenderer.computeUniformBrownGrayColor(null, 0, 0, 0, 0)

        for (group in snap.groups) {
            val b = group.bounds
            val l = (b.left * vw).coerceIn(0f, vw)
            val t = (b.top * vh).coerceIn(0f, vh)
            val r = (b.right * vw).coerceIn(l, vw)
            val bt = (b.bottom * vh).coerceIn(t, vh)
            rectPx.set(l, t, r, bt)
            if (rectPx.width() <= 2f || rectPx.height() <= 2f) continue

            val rgb = snap.colorsByGroupId[group.groupId] ?: fallbackColor
            val tilt = group.rollAngleDeg.coerceIn(-45f, 45f)

            if (snap.renderMode == BlurRenderMode.SHIELD_BOX || group.isMergedGroup || group.isFullBody || group.isOverrideLingerieBody) {
                val boxRect = if (group.isFullBody || group.isOverrideLingerieBody) {
                    BlurRenderer.computeShieldFullBodyBox(
                        bodyRect = rectPx,
                        maxWidth = vw,
                        maxHeight = vh
                    )
                } else {
                    BlurRenderer.computeShieldFaceAndHairBox(
                        faceRect = rectPx,
                        maxWidth = vw,
                        maxHeight = vh,
                        isMergedGroup = group.isMergedGroup
                    )
                }
                val featherPx = (min(boxRect.width(), boxRect.height()) * 0.15f).coerceIn(6f, 38f)
                val corner = (min(boxRect.width(), boxRect.height()) * 0.20f).coerceIn(12f, 44f)
                boxPaint.color = Color.argb(242, Color.red(rgb), Color.green(rgb), Color.blue(rgb))
                runCatching { boxPaint.maskFilter = BlurMaskFilter(featherPx, BlurMaskFilter.Blur.NORMAL) }
                if (abs(tilt) >= 1.5f && !group.isMergedGroup) {
                    canvas.save()
                    canvas.rotate(tilt, boxRect.centerX(), boxRect.centerY())
                    canvas.drawRoundRect(boxRect, corner, corner, boxPaint)
                    canvas.restore()
                } else {
                    canvas.drawRoundRect(boxRect, corner, corner, boxPaint)
                }
                if (snap.showSmartLockChrome) {
                    BlurRenderer.drawSmartLockChrome(canvas, boxRect, if (group.isMergedGroup) 0f else tilt)
                }
            } else {
                val oval = BlurRenderer.computeForeheadToChinOvalRect(rectPx, vw, vh, group.excludeBeard)
                val yaw = group.yawAngleDeg.coerceIn(-60f, 60f)
                BlurRenderer.drawUniformHazyOval(canvas, oval, tilt, rgb, ovalPaint, yawAngleDeg = yaw)
                if (group.contour.size >= 6) {
                    val pxPoints = group.contour.mapNotNull { pt ->
                        if (!pt.x.isFinite() || !pt.y.isFinite()) null
                        else PointF(
                            (pt.x * vw).coerceIn(oval.left, oval.right),
                            (pt.y * vh).coerceIn(oval.top, oval.bottom)
                        )
                    }
                    if (pxPoints.size >= 6) {
                        val minX = pxPoints.minOf { it.x }
                        val maxX = pxPoints.maxOf { it.x }
                        val minY = pxPoints.minOf { it.y }
                        val maxY = pxPoints.maxOf { it.y }
                        if ((maxX - minX) >= oval.width() * 0.55f && (maxY - minY) >= oval.height() * 0.55f) {
                            val featherPx = (min(oval.width(), oval.height()) * 0.19f).coerceIn(7f, 42f)
                            BlurRenderer.buildSmoothClosedContourPath(
                                points = pxPoints,
                                centerX = oval.centerX(),
                                centerY = oval.centerY(),
                                scaleX = 0.96f,
                                scaleY = 0.98f,
                                outPath = contourPath
                            )
                            contourPaint.color = Color.argb(235, Color.red(rgb), Color.green(rgb), Color.blue(rgb))
                            runCatching {
                                contourPaint.maskFilter = BlurMaskFilter(featherPx, BlurMaskFilter.Blur.NORMAL)
                            }
                            canvas.drawPath(contourPath, contourPaint)
                        }
                    }
                }
            }
        }
    }

    override fun onDetachedFromWindow() {
        stopSync()
        super.onDetachedFromWindow()
    }
}

/**
 * Lightweight Camera2 session controller supporting front/rear switching without external deps.
 */
private class LiveCamera2Controller(
    private val context: Context,
    private val textureView: TextureView
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var activeFront: Boolean? = null

    @SuppressLint("MissingPermission")
    fun open(front: Boolean, onError: (String) -> Unit) {
        val manager = cameraManager ?: run {
            onError("خدمة الكاميرا غير متوفرة على هذا الجهاز")
            return
        }
        val surfaceTexture = textureView.surfaceTexture ?: return
        if (activeFront == front && cameraDevice != null) return
        close()
        activeFront = front

        val thread = HandlerThread("GhaddLiveCamera").apply { start() }
        val handler = Handler(thread.looper)
        cameraThread = thread
        cameraHandler = handler

        val targetFacing = if (front) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        val cameraId = runCatching {
            manager.cameraIdList.firstOrNull { id ->
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == targetFacing
            } ?: manager.cameraIdList.firstOrNull()
        }.getOrNull()

        if (cameraId == null) {
            onError("تعذر العثور على كاميرا متاحة")
            close()
            return
        }

        val chars = runCatching { manager.getCameraCharacteristics(cameraId) }.getOrNull()
        val map = chars?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val previewSize = map?.getOutputSizes(SurfaceTexture::class.java)
            ?.filter { it.width <= 1280 && it.height <= 960 }
            ?.maxByOrNull { it.width * it.height }

        if (previewSize != null) {
            surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height)
        } else {
            surfaceTexture.setDefaultBufferSize(640, 480)
        }

        runCatching {
            manager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        cameraDevice = camera
                        startPreviewSession(camera, surfaceTexture, handler, onError)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        runCatching { camera.close() }
                        if (cameraDevice === camera) cameraDevice = null
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        runCatching { camera.close() }
                        if (cameraDevice === camera) cameraDevice = null
                        onError("تعذر تشغيل معاينة الكاميرا (رمز $error)")
                    }
                },
                handler
            )
        }.onFailure {
            onError("تعذر فتح الكاميرا: تأكد من صلاحيات الكاميرا")
            close()
        }
    }

    private fun startPreviewSession(
        camera: CameraDevice,
        surfaceTexture: SurfaceTexture,
        handler: Handler,
        onError: (String) -> Unit
    ) {
        val surface = Surface(surfaceTexture)
        runCatching {
            val requestBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            }
            @Suppress("DEPRECATION")
            camera.createCaptureSession(
                listOf(surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (cameraDevice !== camera) return
                        captureSession = session
                        runCatching {
                            session.setRepeatingRequest(requestBuilder.build(), null, handler)
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        onError("تعذر تهيئة جلسة الكاميرا المباشرة")
                    }
                },
                handler
            )
        }.onFailure {
            onError("تعذر بدء بث الكاميرا الداخلي")
        }
    }

    fun close() {
        activeFront = null
        runCatching { captureSession?.stopRepeating() }
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { cameraThread?.quitSafely() }
        cameraThread = null
        cameraHandler = null
    }
}

@Composable
fun LiveStreamBlurScreen(
    settings: AppSettings,
    onSetLiveAppPermission: (String, Boolean) -> Unit = { _, _ -> },
    onNotifyMessage: (String) -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isStreaming by LiveStreamBlurService.isStreamingFlow.collectAsStateWithLifecycle()
    val isFrontCamera by LiveStreamBlurService.isFrontCameraFlow.collectAsStateWithLifecycle()
    val renderMode by LiveStreamBlurService.renderModeFlow.collectAsStateWithLifecycle()
    val faceBlurEnabled by LiveStreamBlurService.faceBlurEnabledFlow.collectAsStateWithLifecycle()
    val activeLiveApp by LiveStreamBlurService.activeLiveAppFlow.collectAsStateWithLifecycle()

    LaunchedEffect(settings.liveStreamPermittedApps) {
        LiveStreamBlurService.syncPermittedApps(settings.liveStreamPermittedApps)
    }

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var trackedFaceCount by remember { mutableIntStateOf(0) }
    var showStreamGuideDialog by remember { mutableStateOf(false) }
    var pendingPermissionApp by remember { mutableStateOf<LiveStreamAppOption?>(null) }
    var showStreamBlurChoiceDialog by remember { mutableStateOf(false) }
    var pendingBlurChoiceOnGrant by remember { mutableStateOf(true) }

    var textureViewRef by remember { mutableStateOf<TextureView?>(null) }
    var overlayViewRef by remember { mutableStateOf<LiveBlurOverlayView?>(null) }
    var cameraController by remember { mutableStateOf<LiveCamera2Controller?>(null) }

    val detectorEngine = remember { PersonDetectorEngine(context.applicationContext) }
    val coordinatorMap = remember { HashMap<String, SingleLayerBlurCoordinator>() }
    val adaptiveRes = remember { AdaptiveResolutionController(baseWidth = 480, minWidth = 288) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
        if (granted) {
            LiveStreamBlurService.start(
                context = context,
                mode = renderMode,
                faceBlurEnabled = pendingBlurChoiceOnGrant,
                appId = activeLiveApp
            )
            statusMessage = if (pendingBlurChoiceOnGrant) {
                "بدأ البث/المعاينة مع تمويه الوجه"
            } else {
                "بدأ البث/المعاينة بدون تمويه الوجه"
            }
        } else {
            statusMessage = "يرجى منح إذن الكاميرا لتشغيل معاينة البث المباشر المموهة"
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            overlayViewRef?.stopSync()
            cameraController?.close()
            detectorEngine.close()
        }
    }

    // Open/switch/close Camera2 whenever streaming state, permission, or lens changes.
    LaunchedEffect(isStreaming, hasCameraPermission, isFrontCamera, textureViewRef) {
        val tv = textureViewRef ?: return@LaunchedEffect
        if (isStreaming && hasCameraPermission) {
            val ctrl = cameraController ?: LiveCamera2Controller(context, tv).also { cameraController = it }
            if (tv.isAvailable) {
                ctrl.open(front = isFrontCamera) { err -> statusMessage = err }
                overlayViewRef?.startSync()
            }
        } else {
            cameraController?.close()
            overlayViewRef?.stopSync()
            overlayViewRef?.updateState(LiveMaskState(renderMode = renderMode))
            coordinatorMap.clear()
            trackedFaceCount = 0
        }
    }

    // Real-time off-UI detection & temporal VSYNC smoothing loop.
    LaunchedEffect(
        isStreaming,
        hasCameraPermission,
        faceBlurEnabled,
        renderMode,
        settings.personFilter,
        settings.blurTarget,
        settings.femaleAuditThreshold,
        settings.maleAuditThreshold,
        settings.grayscaleBlur
    ) {
        if (!isStreaming || !hasCameraPermission) return@LaunchedEffect
        if (!faceBlurEnabled) {
            overlayViewRef?.updateState(
                LiveMaskState(groups = emptyList(), renderMode = renderMode, blurEnabled = false)
            )
            coordinatorMap.clear()
            trackedFaceCount = 0
            return@LaunchedEffect
        }
        detectorEngine.resetTrackingState()
        val opticalFlow = com.aistudio.ghaddalbasar.khfpzm.ai.OpticalFlowFaceTracker()
        val auditCadence = com.example.shared.ScreenReadAuditCadenceController()
        val holdLockAbsence = com.example.shared.HoldLockAbsenceController()
        var cachedGroups: List<GroupedBlurRegion> = emptyList()
        var cachedColors: Map<String, Int> = emptyMap()
        while (isActive) {
            val tv = textureViewRef
            if (tv == null || !tv.isAvailable || tv.width < 16 || tv.height < 16) {
                delay(60L)
                continue
            }
            val aspect = tv.height.toFloat() / tv.width.toFloat().coerceAtLeast(1f)
            val detW = adaptiveRes.currentWidth.coerceIn(240, 480)
            val detH = (detW * aspect).roundToInt().coerceIn(180, 640)
            val frameBmp = runCatching { tv.getBitmap(detW, detH) }.getOrNull()
            if (frameBmp == null) {
                delay(45L)
                continue
            }
            val startMs = SystemClock.elapsedRealtime()
            val liveState = withContext(Dispatchers.Default) {
                try {
                    val lumaInfo = opticalFlow.captureLumaFrame(frameBmp)
                    val activeIds = cachedGroups.map { it.groupId }
                    val needsDeepAudit = cachedGroups.isEmpty() || auditCadence.shouldRunDeepAudit(startMs, activeIds)

                    val finalGroups: List<GroupedBlurRegion>
                    val finalColors: Map<String, Int>
                    var maxSpeed = 0f

                    if (needsDeepAudit) {
                        val result = detectorEngine.detectMasks(
                            bitmap = frameBmp,
                            personFilter = settings.personFilter,
                            blurTarget = settings.blurTarget,
                            isStaticFrame = false,
                            nowMs = startMs,
                            femaleAuditThreshold = settings.femaleAuditThreshold,
                            maleAuditThreshold = settings.maleAuditThreshold
                        )
                        val groups = MultiPersonMaskGrouper.groupFocusedMasks(result.masks)
                        val seenIds = HashSet<String>(groups.size)
                        val smoothedGroups = ArrayList<GroupedBlurRegion>(groups.size)
                        val colors = HashMap<String, Int>(groups.size)

                        val bw = frameBmp.width.toFloat()
                        val bh = frameBmp.height.toFloat()
                        for (g in groups) {
                            seenIds.add(g.groupId)
                            val coord = coordinatorMap.getOrPut(g.groupId) { SingleLayerBlurCoordinator() }
                            val stepped = coord.step(
                                trackId = g.groupId,
                                detectedBounds = g.bounds,
                                nowMs = startMs,
                                isOverrideLingerieBody = g.isOverrideLingerieBody,
                                rollAngleDeg = g.rollAngleDeg,
                                yawAngleDeg = g.yawAngleDeg,
                                contour = g.contour
                            )
                            val finalBounds = stepped?.unifiedBounds ?: g.bounds
                            val finalContour = stepped?.contour ?: g.contour
                            maxSpeed = max(maxSpeed, abs(stepped?.velocityX ?: 0f) + abs(stepped?.velocityY ?: 0f))
                            smoothedGroups.add(
                                g.copy(
                                    bounds = finalBounds,
                                    contour = finalContour,
                                    velocityX = stepped?.velocityX ?: 0f,
                                    velocityY = stepped?.velocityY ?: 0f
                                )
                            )

                            val gl = (finalBounds.left * bw).roundToInt().coerceIn(0, frameBmp.width - 1)
                            val gt = (finalBounds.top * bh).roundToInt().coerceIn(0, frameBmp.height - 1)
                            val gr = (finalBounds.right * bw).roundToInt().coerceIn(gl + 1, frameBmp.width)
                            val gb = (finalBounds.bottom * bh).roundToInt().coerceIn(gt + 1, frameBmp.height)
                            colors[g.groupId] = if (renderMode == BlurRenderMode.MEDIATOR_CONTOUR) {
                                BlurRenderer.computeSkinToneHazeColor(
                                    source = frameBmp,
                                    left = gl,
                                    top = gt,
                                    safeW = gr - gl,
                                    safeH = gb - gt,
                                    grayscale = settings.grayscaleBlur
                                )
                            } else {
                                BlurRenderer.computeShieldSilverGrayColor(
                                    source = frameBmp,
                                    left = gl,
                                    top = gt,
                                    safeW = gr - gl,
                                    safeH = gb - gt,
                                    grayscale = settings.grayscaleBlur
                                )
                            }
                        }

                        val freshIds = seenIds.toSet()
                        val prevById = cachedGroups.associateBy { it.groupId }
                        val retainedIds = holdLockAbsence.resolveRetainedIds(
                            freshlySeenIds = freshIds,
                            previouslyHeldIds = prevById.keys
                        )
                        // Keep brief Hold-Lock predictions across transient single-audit misses; purge only after confirmed absence.
                        val staleKeys = ArrayList<String>()
                        for ((key, coord) in coordinatorMap) {
                            if (key in seenIds) continue
                            if (key in retainedIds) {
                                val held = coord.step(trackId = key, detectedBounds = null, nowMs = startMs)
                                val fallback = prevById[key]
                                if (held != null) {
                                    smoothedGroups.add(
                                        GroupedBlurRegion(
                                            groupId = key,
                                            memberIds = listOf(key),
                                            bounds = held.unifiedBounds,
                                            contour = held.contour,
                                            isOverrideLingerieBody = held.isOverrideLingerieBody,
                                            rollAngleDeg = held.rollAngleDeg,
                                            yawAngleDeg = held.yawAngleDeg,
                                            isFullBody = fallback?.isFullBody == true || held.isOverrideLingerieBody
                                        )
                                    )
                                } else if (fallback != null) {
                                    smoothedGroups.add(fallback)
                                }
                            } else {
                                staleKeys.add(key)
                            }
                        }
                        staleKeys.forEach { coordinatorMap.remove(it) }
                        auditCadence.pruneMissingTracks(retainedIds)
                        auditCadence.recordDeepAudit(startMs, retainedIds)
                        finalGroups = smoothedGroups
                        finalColors = colors.toMutableMap().apply {
                            for (id in retainedIds) {
                                if (id !in this) cachedColors[id]?.let { this[id] = it }
                            }
                        }
                    } else {
                        val shifted = ArrayList<GroupedBlurRegion>(cachedGroups.size)
                        for (g in cachedGroups) {
                            val disp = if (lumaInfo != null) {
                                opticalFlow.trackDisplacement(lumaInfo.first, lumaInfo.second.first, lumaInfo.second.second, g.bounds)
                            } else {
                                com.aistudio.ghaddalbasar.khfpzm.ai.OpticalFlowFaceTracker.FrameDisplacement(0f, 0f, 0f)
                            }
                            val movedBounds = opticalFlow.shiftRect(g.bounds, disp)
                            val coord = coordinatorMap.getOrPut(g.groupId) { SingleLayerBlurCoordinator() }
                            val stepped = coord.step(
                                trackId = g.groupId,
                                detectedBounds = movedBounds,
                                nowMs = startMs,
                                isOverrideLingerieBody = g.isOverrideLingerieBody,
                                rollAngleDeg = g.rollAngleDeg,
                                yawAngleDeg = g.yawAngleDeg,
                                contour = SingleLayerBlurCoordinator.transformContour(g.contour, g.bounds, movedBounds)
                            )
                            val fb = stepped?.unifiedBounds ?: movedBounds
                            maxSpeed = max(maxSpeed, abs(stepped?.velocityX ?: 0f) + abs(stepped?.velocityY ?: 0f))
                            shifted.add(
                                g.copy(
                                    bounds = fb,
                                    contour = stepped?.contour ?: SingleLayerBlurCoordinator.transformContour(g.contour, g.bounds, fb),
                                    velocityX = stepped?.velocityX ?: g.velocityX,
                                    velocityY = stepped?.velocityY ?: g.velocityY
                                )
                            )
                        }
                        finalGroups = shifted
                        finalColors = cachedColors
                    }
                    lumaInfo?.let { opticalFlow.updateReferenceLuma(it.first, it.second.first, it.second.second) }
                    cachedGroups = finalGroups
                    cachedColors = finalColors

                    val inferenceMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
                    adaptiveRes.recommendWidth(lastInferenceMs = inferenceMs, motionSpeedNorm = maxSpeed)
                    LiveMaskState(
                        groups = finalGroups,
                        colorsByGroupId = finalColors,
                        renderMode = renderMode,
                        showSmartLockChrome = settings.showSmartLockChrome
                    )
                } finally {
                    if (!frameBmp.isRecycled) frameBmp.recycle()
                }
            }
            overlayViewRef?.updateState(liveState)
            trackedFaceCount = liveState.groups.size
            delay(33L)
        }
    }

    fun shareBlurredSnapshot() {
        val tv = textureViewRef
        val ov = overlayViewRef
        if (!isStreaming || tv == null || !tv.isAvailable) {
            showStreamGuideDialog = true
            return
        }
        scope.launch {
            val snap = runCatching { tv.getBitmap(tv.width.coerceAtMost(720), tv.height.coerceAtMost(1280)) }.getOrNull()
            if (snap == null) {
                statusMessage = "تعذر التقاط إطار المعاينة الحالية"
                return@launch
            }
            val sharedUri = withContext(Dispatchers.IO) {
                val composed = snap.copy(Bitmap.Config.ARGB_8888, true)
                val canvas = Canvas(composed)
                ov?.draw(canvas)
                val dir = File(context.cacheDir, "shared").apply { mkdirs() }
                val file = File(dir, "ghadd_live_${System.currentTimeMillis()}.jpg")
                FileOutputStream(file).use { out ->
                    composed.compress(Bitmap.CompressFormat.JPEG, 92, out)
                }
                if (!composed.isRecycled) composed.recycle()
                if (!snap.isRecycled) snap.recycle()
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            }
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "image/jpeg"
                putExtra(Intent.EXTRA_STREAM, sharedUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            runCatching {
                context.startActivity(Intent.createChooser(shareIntent, "مشاركة لقطة البث المموهة"))
            }.onFailure {
                onNotifyMessage("تعذر فتح نافذة المشاركة")
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        GhaddScreenHeader(
            title = "البث المباشر المموه",
            subtitle = "كاميرا داخلية محلية بتتبع VSYNC لحظي"
        )

        // Prominent platform limitation notice (TikTok & Instagram external overlay constraint).
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("live_platform_notice"),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Row(
                modifier = Modifier.padding(14.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top
            ) {
                Icon(
                    imageVector = Icons.Outlined.Info,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(20.dp)
                )
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "تنبيه مهم حول منصات البث",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                    Text(
                        text = "تطبيقات TikTok وInstagram الرسمية غالباً تحجب طبقات التمويه الخارجية عن الظهور للمشاهدين. يوفّر هذا القسم كاميرا ومعاينة مموهة داخلية جاهزة للتصدير أو الربط مع أدوات البث المدعومة (مثل التقاط الشاشة أو الكاميرا الافتراضية).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
            }
        }

        // Per-app explicit consent selector for Live Stream Guard.
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("live_per_app_card"),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "اختيار تطبيق البث (بإذن صريح)",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    text = if (activeLiveApp != null) {
                        "التطبيق المحدد حالياً: ${LiveStreamBlurService.resolveAppLabel(activeLiveApp)} • بإذن مفعّل"
                    } else {
                        "اختر تطبيقاً لطلب الإذن الصريح قبل تفعيل وضع البث لهذا التطبيق"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    LiveStreamBlurService.LIVE_STREAM_APP_CATALOG.forEach { option ->
                        val isPermitted = option.id in settings.liveStreamPermittedApps
                        val isSelected = activeLiveApp == option.id
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable(enabled = true) {
                                    if (isPermitted) {
                                        LiveStreamBlurService.setActiveLiveApp(option.id)
                                        statusMessage = "تم اختيار ${option.labelAr} للبث المباشر"
                                    } else {
                                        pendingPermissionApp = option
                                    }
                                }
                                .padding(horizontal = 4.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(end = 8.dp)
                            ) {
                                Text(
                                    text = option.labelAr,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onBackground
                                )
                                Text(
                                    text = when {
                                        isSelected && isPermitted -> "نشط للبث • بإذن صريح"
                                        isPermitted -> "مسموح له • اضغط لاختياره"
                                        else -> "غير مفعّل • يتطلب إذن صريح"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = isPermitted,
                                onCheckedChange = { enable ->
                                    if (enable) {
                                        pendingPermissionApp = option
                                    } else {
                                        onSetLiveAppPermission(option.id, false)
                                        statusMessage = "تم إلغاء تفعيل وضع البث لتطبيق ${option.labelAr}"
                                    }
                                },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                                    checkedTrackColor = MaterialTheme.colorScheme.primary,
                                    uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    uncheckedTrackColor = MaterialTheme.colorScheme.surface,
                                    uncheckedBorderColor = MaterialTheme.colorScheme.outline
                                ),
                                modifier = Modifier.testTag("live_app_toggle_${option.id}")
                            )
                        }
                    }
                }
            }
        }

        GhaddSegmentedTabs(
            labels = listOf("الوسيط (لون البشرة)", "الدرع (قفل ذكي)"),
            selectedIndex = if (renderMode == BlurRenderMode.MEDIATOR_CONTOUR) 0 else 1,
            onSelect = { idx ->
                val mode = if (idx == 0) BlurRenderMode.MEDIATOR_CONTOUR else BlurRenderMode.SHIELD_BOX
                LiveStreamBlurService.setRenderMode(mode)
            },
            testTagPrefix = "live_mode_tab"
        )

        // Live Camera2 preview + VSYNC blur overlay surface.
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .height(340.dp)
                .clip(RoundedCornerShape(22.dp))
                .border(
                    width = 1.dp,
                    color = if (isStreaming) ActiveShieldRed.copy(alpha = 0.65f) else MaterialTheme.colorScheme.outline,
                    shape = RoundedCornerShape(22.dp)
                ),
            color = MaterialTheme.colorScheme.surfaceVariant
        ) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                AndroidView(
                    factory = { ctx ->
                        TextureView(ctx).apply {
                            textureViewRef = this
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                    if (isStreaming && hasCameraPermission) {
                                        val ctrl = cameraController ?: LiveCamera2Controller(context, this@apply).also {
                                            cameraController = it
                                        }
                                        ctrl.open(front = isFrontCamera) { err -> statusMessage = err }
                                        overlayViewRef?.startSync()
                                    }
                                }

                                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = Unit
                                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                    cameraController?.close()
                                    return true
                                }

                                override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                            }
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )

                AndroidView(
                    factory = { ctx ->
                        LiveBlurOverlayView(ctx).apply {
                            overlayViewRef = this
                            if (isStreaming) startSync()
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )

                if (!isStreaming) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background.copy(alpha = 0.78f))
                            .padding(24.dp)
                    ) {
                        Spacer(modifier = Modifier.weight(1f))
                        Icon(
                            imageVector = Icons.Outlined.Videocam,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(48.dp)
                        )
                        Text(
                            text = "اضغط «تشغيل البث / معاينة البث» لبدء الكاميرا المموهة محلياً",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
                // Top-right (RTL TopStart) quick blur/unblur pill inside the supported preview path.
                Surface(
                    onClick = {
                        val nextBlur = !faceBlurEnabled
                        LiveStreamBlurService.setFaceBlurEnabled(nextBlur)
                        statusMessage = if (nextBlur) {
                            "تم تفعيل تمويه الوجه للبث"
                        } else {
                            "تم إيقاف تمويه الوجه مؤقتاً"
                        }
                    },
                    shape = RoundedCornerShape(50.dp),
                    color = if (faceBlurEnabled) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.94f)
                    } else {
                        MaterialTheme.colorScheme.surface.copy(alpha = 0.94f)
                    },
                    border = BorderStroke(
                        1.dp,
                        if (faceBlurEnabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                    ),
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(8.dp)
                        .minimumInteractiveComponentSize()
                        .testTag("live_top_right_blur_toggle")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(
                                    if (faceBlurEnabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                        )
                        Text(
                            text = if (faceBlurEnabled) "تمويه الوجه" else "بدون تمويه",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = if (faceBlurEnabled) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            maxLines = 1
                        )
                    }
                }

                if (isStreaming) {
                    Surface(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(12.dp),
                        shape = RoundedCornerShape(50.dp),
                        color = MaterialTheme.colorScheme.background.copy(alpha = 0.85f),
                        border = BorderStroke(1.dp, ActiveShieldRed.copy(alpha = 0.6f))
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(ActiveShieldRed)
                            )
                            Text(
                                text = if (faceBlurEnabled) {
                                    "$trackedFaceCount وجه"
                                } else {
                                    "مباشر"
                                },
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onBackground,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }

        statusMessage?.let { msg ->
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                )
            }
        }

        Button(
            onClick = {
                if (isStreaming) {
                    LiveStreamBlurService.stop(context)
                    statusMessage = "تم إيقاف معاينة البث المباشر"
                } else {
                    // Always present quick pre-stream choice: تمويه الوجه vs بدون تمويه الوجه.
                    showStreamBlurChoiceDialog = true
                }
            },
            shape = RoundedCornerShape(50.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isStreaming) ActiveShieldRed else MaterialTheme.colorScheme.primary,
                contentColor = if (isStreaming) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.onPrimary
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
                .testTag("live_toggle_stream_btn")
        ) {
            Icon(
                imageVector = if (isStreaming) Icons.Outlined.Stop else Icons.Outlined.Videocam,
                contentDescription = null,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = if (isStreaming) "إيقاف البث والمعاينة" else "تشغيل البث / معاينة البث",
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = {
                    LiveStreamBlurService.toggleCamera()
                    statusMessage = if (isFrontCamera) "تم التبديل إلى الكاميرا الخلفية" else "تم التبديل إلى الكاميرا الأمامية"
                },
                shape = RoundedCornerShape(50.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("live_flip_camera_btn")
            ) {
                Icon(Icons.Outlined.Cameraswitch, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = if (isFrontCamera) "خلفية" else "أمامية",
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1
                )
            }
            OutlinedButton(
                onClick = ::shareBlurredSnapshot,
                shape = RoundedCornerShape(50.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("live_share_bridge_btn")
            ) {
                Icon(Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "تصدير / ربط بث",
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1
                )
            }
        }

        OutlinedButton(
            onClick = { showStreamGuideDialog = true },
            shape = RoundedCornerShape(50.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .testTag("live_stream_guide_btn")
        ) {
            Icon(Icons.Outlined.Info, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = "دليل الربط مع أدوات البث المدعومة",
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1
            )
        }
    }

    pendingPermissionApp?.let { app ->
        AlertDialog(
            onDismissRequest = { pendingPermissionApp = null },
            title = { Text("إذن تفعيل وضع البث لـ ${app.labelAr}") },
            text = {
                Text(
                    "هل تأذن صراحةً بتفعيل وضع البث المباشر لتطبيق ${app.labelAr}؟\n" +
                        "ملاحظة: التطبيقات الرسمية مثل TikTok وInstagram قد تحجب طبقات التراكب الخارجية عن الظهور للمشاهدين."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onSetLiveAppPermission(app.id, true)
                        LiveStreamBlurService.setActiveLiveApp(app.id)
                        statusMessage = "تم منح الإذن لتطبيق ${app.labelAr}"
                        pendingPermissionApp = null
                        showStreamBlurChoiceDialog = true
                    },
                    modifier = Modifier.testTag("live_permission_allow_btn")
                ) {
                    Text("السماح وتفعيل")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingPermissionApp = null }) {
                    Text("إلغاء")
                }
            }
        )
    }

    if (showStreamBlurChoiceDialog) {
        AlertDialog(
            onDismissRequest = { showStreamBlurChoiceDialog = false },
            title = { Text("خيار البث (${LiveStreamBlurService.resolveAppLabel(activeLiveApp)})") },
            text = {
                Text("اختر حالة تمويه الوجه لهذا البث قبل التشغيل:")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showStreamBlurChoiceDialog = false
                        pendingBlurChoiceOnGrant = true
                        if (hasCameraPermission) {
                            LiveStreamBlurService.start(context, renderMode, faceBlurEnabled = true, appId = activeLiveApp)
                            statusMessage = "بدأ البث/المعاينة مع تمويه الوجه"
                        } else {
                            permissionLauncher.launch(Manifest.permission.CAMERA)
                        }
                    },
                    modifier = Modifier.testTag("live_choice_blur_on_btn")
                ) {
                    Text("تمويه الوجه")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showStreamBlurChoiceDialog = false
                        pendingBlurChoiceOnGrant = false
                        if (hasCameraPermission) {
                            LiveStreamBlurService.start(context, renderMode, faceBlurEnabled = false, appId = activeLiveApp)
                            statusMessage = "بدأ البث/المعاينة بدون تمويه الوجه"
                        } else {
                            permissionLauncher.launch(Manifest.permission.CAMERA)
                        }
                    },
                    modifier = Modifier.testTag("live_choice_blur_off_btn")
                ) {
                    Text("بدون تمويه الوجه")
                }
            }
        )
    }

    if (showStreamGuideDialog) {
        AlertDialog(
            onDismissRequest = { showStreamGuideDialog = false },
            title = { Text("ربط الكاميرا المموهة بأدوات البث") },
            text = {
                Text(
                    "لضمان وصول التمويه إلى المشاهدين:\n" +
                        "1. استخدم ميزة التقاط/مشاركة الشاشة في أدوات البث المدعومة (مثل OBS أو Streamlabs أو YouTube Live Screen).\n" +
                        "2. ملاحظة تقنية: تطبيقا TikTok وInstagram الرسميان يحجبان طبقات التراكب الخارجية من الظهور داخل الكاميرا الرسمية، لذا ننصح بمعاينة البث المموه داخل هذه الشاشة أو تسجيل فيديو مموه بالكامل من تبويب الوسائط ثم نشره."
                )
            },
            confirmButton = {
                TextButton(onClick = { showStreamGuideDialog = false }) {
                    Text("حسناً")
                }
            }
        )
    }
}
