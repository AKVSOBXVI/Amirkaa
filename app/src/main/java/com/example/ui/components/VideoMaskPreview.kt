package com.example.ui.components

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.net.Uri
import android.view.Choreographer
import android.view.View
import android.widget.VideoView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.aistudio.ghaddalbasar.khfpzm.ai.GroupedBlurRegion
import com.aistudio.ghaddalbasar.khfpzm.ai.SingleLayerBlurCoordinator
import com.example.ai.BlurRenderer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Concise, non-intrusive AI status labels displayed in a small corner pill during video playback.
 */
enum class VideoAiPipelineStatus(val labelAr: String) {
    DETECTING_FACES("جارٍ اكتشاف الوجوه"),
    TRACKING_FACES("جارٍ تتبع الوجوه"),
    BLUR_ACTIVE("التمويه يعمل"),
    VERIFYING_COVERAGE("جارٍ التحقق من التغطية")
}

/**
 * Analyzed video keyframe holding grouped Media Mode masks and their warm earthy hazy colors.
 */
data class VideoTrackedKeyframe(
    val timestampMs: Long,
    val groups: List<GroupedBlurRegion>,
    val colorsByGroupId: Map<String, Int> = emptyMap()
)

/**
 * Pure interpolation helper for smooth VSYNC-aligned video playback tracking between analyzed keyframes.
 * Keeps identity-matched masks interpolated smoothly in center-size & tilt space without jumps or merging
 * separated people.
 */
fun interpolateVideoMasks(
    timeline: List<VideoTrackedKeyframe>,
    positionMs: Long
): Pair<List<GroupedBlurRegion>, Map<String, Int>> {
    if (timeline.isEmpty()) return emptyList<GroupedBlurRegion>() to emptyMap()
    val sorted = if (timeline.size == 1) timeline else timeline.sortedBy { it.timestampMs }
    if (positionMs <= sorted.first().timestampMs) {
        return sorted.first().groups to sorted.first().colorsByGroupId
    }
    if (positionMs >= sorted.last().timestampMs) {
        return sorted.last().groups to sorted.last().colorsByGroupId
    }

    var prev = sorted.first()
    var next = sorted.last()
    for (i in 0 until sorted.lastIndex) {
        val a = sorted[i]
        val b = sorted[i + 1]
        if (positionMs in a.timestampMs..b.timestampMs) {
            prev = a
            next = b
            break
        }
    }
    val span = (next.timestampMs - prev.timestampMs).coerceAtLeast(1L)
    val t = ((positionMs - prev.timestampMs).toFloat() / span.toFloat()).coerceIn(0f, 1f)
    if (t <= 0.01f) return prev.groups to prev.colorsByGroupId
    if (t >= 0.99f) return next.groups to next.colorsByGroupId

    val nextById = next.groups.associateBy { it.groupId }
    val outGroups = ArrayList<GroupedBlurRegion>(prev.groups.size + next.groups.size)
    val outColors = HashMap<String, Int>(prev.groups.size + next.groups.size)
    val consumed = HashSet<String>(next.groups.size)

    for (pg in prev.groups) {
        val ng = nextById[pg.groupId]
        val color = prev.colorsByGroupId[pg.groupId]
            ?: next.colorsByGroupId[pg.groupId]
            ?: BlurRenderer.computeUniformBrownGrayColor(null, 0, 0, 0, 0)
        if (ng != null) {
            consumed.add(ng.groupId)
            val spanSec = span / 1000f
            val h00 = (2f * t * t * t) - (3f * t * t) + 1f
            val h10 = (t * t * t) - (2f * t * t) + t
            val h01 = (-2f * t * t * t) + (3f * t * t)
            val h11 = (t * t * t) - (t * t)
            val hasVel = abs(pg.velocityX) > 1e-4f || abs(ng.velocityX) > 1e-4f ||
                abs(pg.velocityY) > 1e-4f || abs(ng.velocityY) > 1e-4f
            val cx = if (hasVel) {
                (h00 * pg.bounds.centerX() + h10 * spanSec * pg.velocityX * 0.55f +
                    h01 * ng.bounds.centerX() + h11 * spanSec * ng.velocityX * 0.55f).coerceIn(0f, 1f)
            } else {
                pg.bounds.centerX() + (ng.bounds.centerX() - pg.bounds.centerX()) * t
            }
            val cy = if (hasVel) {
                (h00 * pg.bounds.centerY() + h10 * spanSec * pg.velocityY * 0.55f +
                    h01 * ng.bounds.centerY() + h11 * spanSec * ng.velocityY * 0.55f).coerceIn(0f, 1f)
            } else {
                pg.bounds.centerY() + (ng.bounds.centerY() - pg.bounds.centerY()) * t
            }
            val w = (pg.bounds.width() + (ng.bounds.width() - pg.bounds.width()) * t).coerceIn(0.004f, 1f)
            val h = (pg.bounds.height() + (ng.bounds.height() - pg.bounds.height()) * t).coerceIn(0.004f, 1f)
            val rect = RectF(
                (cx - w * 0.5f).coerceIn(0f, 1f),
                (cy - h * 0.5f).coerceIn(0f, 1f),
                (cx + w * 0.5f).coerceIn(0f, 1f),
                (cy + h * 0.5f).coerceIn(0f, 1f)
            )
            val roll = pg.rollAngleDeg + (ng.rollAngleDeg - pg.rollAngleDeg) * t
            val yaw = pg.yawAngleDeg + (ng.yawAngleDeg - pg.yawAngleDeg) * t
            val contour = if (pg.contour.size >= 3 && pg.contour.size == ng.contour.size) {
                pg.contour.indices.map { idx ->
                    val a = pg.contour[idx]
                    val b = ng.contour[idx]
                    PointF(
                        (a.x + (b.x - a.x) * t).coerceIn(0f, 1f),
                        (a.y + (b.y - a.y) * t).coerceIn(0f, 1f)
                    )
                }
            } else if (pg.contour.size >= 3) {
                SingleLayerBlurCoordinator.transformContour(pg.contour, pg.bounds, rect)
            } else {
                emptyList()
            }
            outGroups.add(
                pg.copy(
                    bounds = rect,
                    contour = contour,
                    rollAngleDeg = roll,
                    yawAngleDeg = yaw,
                    isOverrideLingerieBody = pg.isOverrideLingerieBody || ng.isOverrideLingerieBody,
                    requiredIntensity = max(pg.requiredIntensity, ng.requiredIntensity)
                )
            )
            outColors[pg.groupId] = blendRgb(
                prev.colorsByGroupId[pg.groupId] ?: color,
                next.colorsByGroupId[pg.groupId] ?: color,
                t
            )
        } else {
            // Temporary miss: pin mask strictly stationary at its last reliable bounds (ZERO speculative drift/guessing)
            // then remove cleanly once the brief hold window elapses.
            if (t < 0.35f) {
                outGroups.add(
                    pg.copy(
                        bounds = RectF(pg.bounds),
                        contour = pg.contour,
                        velocityX = 0f,
                        velocityY = 0f,
                        velocityW = 0f,
                        velocityH = 0f
                    )
                )
                outColors[pg.groupId] = color
            }
        }
    }

    for (ng in next.groups) {
        if (ng.groupId in consumed) continue
        if (t > 0.35f) {
            outGroups.add(ng)
            outColors[ng.groupId] = next.colorsByGroupId[ng.groupId]
                ?: BlurRenderer.computeUniformBrownGrayColor(null, 0, 0, 0, 0)
        }
    }
    return outGroups to outColors
}

private fun blendRgb(a: Int, b: Int, t: Float): Int {
    val inv = 1f - t
    val r = (Color.red(a) * inv + Color.red(b) * t).toInt().coerceIn(0, 255)
    val g = (Color.green(a) * inv + Color.green(b) * t).toInt().coerceIn(0, 255)
    val bl = (Color.blue(a) * inv + Color.blue(b) * t).toInt().coerceIn(0, 255)
    return Color.rgb(r, g, bl)
}

/**
 * VSYNC-aligned overlay drawing the unified Media Mode warm earthy brownish-gray feathered
 * organic facial mask smoothly over a playing [VideoView].
 */
class TrackedVideoMaskOverlayView(context: Context) : View(context) {
    private var timeline: List<VideoTrackedKeyframe> = emptyList()
    private var videoViewRef: VideoView? = null
    private var videoWidthPx: Int = 0
    private var videoHeightPx: Int = 0
    private var running = false
    private val ovalPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val contourPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val contourPath = Path()
    private val faceRectPx = RectF()
    private val choreographer: Choreographer? = runCatching { Choreographer.getInstance() }.getOrNull()

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            invalidate()
            choreographer?.postFrameCallback(this)
        }
    }

    fun attachVideo(videoView: VideoView, widthPx: Int, heightPx: Int) {
        videoViewRef = videoView
        videoWidthPx = widthPx.coerceAtLeast(0)
        videoHeightPx = heightPx.coerceAtLeast(0)
        invalidate()
    }

    fun updateTimeline(newTimeline: List<VideoTrackedKeyframe>) {
        timeline = newTimeline
        invalidate()
    }

    fun startSync() {
        if (running) return
        running = true
        choreographer?.postFrameCallback(frameCallback)
    }

    fun stopSync() {
        running = false
        choreographer?.removeFrameCallback(frameCallback)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val frames = timeline
        if (frames.isEmpty() || width <= 1 || height <= 1) return

        val posMs = runCatching { videoViewRef?.currentPosition?.toLong() ?: 0L }.getOrDefault(0L)
        val (groups, colors) = interpolateVideoMasks(frames, posMs)
        if (groups.isEmpty()) return

        // Map normalized [0..1] video coordinates onto actual Fit-centered video rect inside the view.
        val vw = width.toFloat()
        val vh = height.toFloat()
        val srcW = if (videoWidthPx > 0) videoWidthPx.toFloat() else vw
        val srcH = if (videoHeightPx > 0) videoHeightPx.toFloat() else vh
        val scale = min(vw / srcW, vh / srcH)
        val drawW = srcW * scale
        val drawH = srcH * scale
        val offsetX = (vw - drawW) * 0.5f
        val offsetY = (vh - drawH) * 0.5f
        val defaultColor = BlurRenderer.computeUniformBrownGrayColor(null, 0, 0, 0, 0)

        for (group in groups) {
            val b = group.bounds
            val l = (offsetX + b.left * drawW).coerceIn(0f, vw)
            val t = (offsetY + b.top * drawH).coerceIn(0f, vh)
            val r = (offsetX + b.right * drawW).coerceIn(l, vw)
            val bt = (offsetY + b.bottom * drawH).coerceIn(t, vh)
            faceRectPx.set(l, t, r, bt)
            if (faceRectPx.width() <= 2f || faceRectPx.height() <= 2f) continue

            val rgb = colors[group.groupId] ?: defaultColor
            val oval = if (group.isFeaturesOnly) {
                BlurRenderer.computeFeaturesOnlyOvalRect(faceRectPx, vw, vh)
            } else {
                BlurRenderer.computeForeheadToChinOvalRect(faceRectPx, vw, vh, group.excludeBeard)
            }
            val tilt = group.rollAngleDeg.coerceIn(-45f, 45f)

            if (!group.isMergedGroup && group.contour.size >= 3) {
                val pxPoints = group.contour.mapNotNull { pt ->
                    if (!pt.x.isFinite() || !pt.y.isFinite()) null
                    else PointF(
                        (offsetX + pt.x * drawW).coerceIn(oval.left, oval.right),
                        (offsetY + pt.y * drawH).coerceIn(oval.top, oval.bottom)
                    )
                }
                if (pxPoints.size >= 3) {
                    val featherPx = (min(oval.width(), oval.height()) * 0.18f).coerceIn(7f, 40f)
                    BlurRenderer.buildSmoothClosedContourPath(
                        points = pxPoints,
                        centerX = oval.centerX(),
                        centerY = oval.centerY(),
                        scaleX = 0.94f,
                        scaleY = 0.96f,
                        outPath = contourPath
                    )
                    contourPaint.color = Color.argb(255, Color.red(rgb), Color.green(rgb), Color.blue(rgb))
                    runCatching {
                        contourPaint.maskFilter = BlurMaskFilter(featherPx, BlurMaskFilter.Blur.NORMAL)
                    }
                    canvas.drawPath(contourPath, contourPaint)
                    continue
                }
            }
            BlurRenderer.drawUniformHazyOval(canvas, oval, tilt, rgb, ovalPaint)
        }
    }

    override fun onDetachedFromWindow() {
        stopSync()
        super.onDetachedFromWindow()
    }
}

@Composable
fun VideoMaskPreviewPlayer(
    videoUri: Uri,
    timeline: List<VideoTrackedKeyframe>,
    isAnalyzing: Boolean,
    settings: com.example.domain.model.AppSettings = com.example.domain.model.AppSettings(),
    modifier: Modifier = Modifier
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var isPlaying by remember(videoUri) { mutableStateOf(true) }
    var textureViewState by remember(videoUri) { mutableStateOf<android.view.TextureView?>(null) }
    var mediaPlayerState by remember(videoUri) { mutableStateOf<android.media.MediaPlayer?>(null) }
    var overlayViewState by remember(videoUri) { mutableStateOf<LiveVideoMaskOverlayView?>(null) }
    var videoDims by remember(videoUri) { mutableStateOf(0 to 0) }
    var activeCount by remember(videoUri) { mutableStateOf(0) }
    var pipelineStatus by remember(videoUri) { mutableStateOf(VideoAiPipelineStatus.DETECTING_FACES) }

    val detectorEngine = remember(videoUri) { com.example.ai.PersonDetectorEngine(context.applicationContext) }
    val opticalFlow = remember(videoUri) { com.aistudio.ghaddalbasar.khfpzm.ai.OpticalFlowFaceTracker() }
    val idMatcher = remember(videoUri) { com.aistudio.ghaddalbasar.khfpzm.ai.MultiFaceTrackMatcher(expireAfterMs = 110L) }
    val aiFaceGuard = remember(videoUri) { com.aistudio.ghaddalbasar.khfpzm.guard.AiFaceGuard(holdGraceMs = 180L) }
    val coordinators = remember(videoUri) { HashMap<String, SingleLayerBlurCoordinator>() }
    val auditCadence = remember(videoUri) { com.example.shared.ScreenReadAuditCadenceController(auditIntervalMs = 1000L) }

    DisposableEffect(videoUri) {
        onDispose {
            overlayViewState?.stopSync()
            runCatching {
                mediaPlayerState?.stop()
                mediaPlayerState?.release()
            }
            mediaPlayerState = null
            detectorEngine.close()
            opticalFlow.reset()
            idMatcher.reset()
            aiFaceGuard.reset()
            coordinators.clear()
            auditCadence.reset()
        }
    }

    // Single-pass real-time optical-flow + landmark + Kalman tracking directly on playing frames (zero rewind).
    androidx.compose.runtime.LaunchedEffect(
        videoUri,
        isPlaying,
        textureViewState,
        settings.personFilter,
        settings.blurTarget,
        settings.femaleAuditThreshold,
        settings.maleAuditThreshold,
        settings.grayscaleBlur,
        settings.blurIntensity,
        settings.defaultRenderMode,
        settings.showSmartLockChrome,
        settings.powerProfile
    ) {
        if (!isPlaying) return@LaunchedEffect
        var cachedGroups: List<GroupedBlurRegion> = emptyList()
        var cachedColors: Map<String, Int> = emptyMap()
        var lastTimestampMs = 0L
        var lastPoseRefreshMs = 0L
        var reusableFrameBmp: android.graphics.Bitmap? = null
        val poseRefreshIntervalMs = when (settings.powerProfile) {
            com.example.domain.model.PowerProfile.MAX_SPEED -> 100L
            com.example.domain.model.PowerProfile.BALANCED -> 140L
            com.example.domain.model.PowerProfile.BATTERY_SAVER -> 240L
        }
        val targetFrameIntervalMs = when (settings.powerProfile) {
            com.example.domain.model.PowerProfile.MAX_SPEED -> 16L
            com.example.domain.model.PowerProfile.BALANCED -> 24L
            com.example.domain.model.PowerProfile.BATTERY_SAVER -> 33L
        }
        val maxDetWidth = when (settings.powerProfile) {
            com.example.domain.model.PowerProfile.MAX_SPEED -> 840
            com.example.domain.model.PowerProfile.BALANCED -> 640
            com.example.domain.model.PowerProfile.BATTERY_SAVER -> 480
        }
        val effectiveVideoBlurTarget = if (settings.defaultRenderMode == com.aistudio.ghaddalbasar.khfpzm.ai.BlurRenderMode.MEDIATOR_CONTOUR) {
            com.example.domain.model.BlurTarget.EYES_ONLY
        } else {
            settings.blurTarget
        }
        try {
        while (kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.isActive == true) {
            val loopStartMs = android.os.SystemClock.elapsedRealtime()
            val tv = textureViewState
            val mp = mediaPlayerState
            if (tv == null || !tv.isAvailable || tv.width < 16 || tv.height < 16 || mp == null) {
                kotlinx.coroutines.delay(45L)
                continue
            }
            val nowMs = runCatching { mp.currentPosition.toLong() }.getOrDefault(lastTimestampMs + 33L)
                .coerceAtLeast(0L)
            lastTimestampMs = nowMs
            val detW = tv.width.coerceIn(240, maxDetWidth)
            val detH = (tv.height * (detW.toFloat() / tv.width.toFloat().coerceAtLeast(1f))).toInt().coerceIn(160, 1080)
            // Reuse a single ARGB_8888 buffer across frames to prevent GC pauses every 3–5s.
            val buffer = reusableFrameBmp?.takeIf { !it.isRecycled && it.width == detW && it.height == detH }
                ?: run {
                    reusableFrameBmp?.let { if (!it.isRecycled) it.recycle() }
                    runCatching { android.graphics.Bitmap.createBitmap(detW, detH, android.graphics.Bitmap.Config.ARGB_8888) }.getOrNull()
                }
            reusableFrameBmp = buffer
            val frameBmp = if (buffer != null) {
                runCatching { tv.getBitmap(buffer) }.getOrNull()
            } else {
                null
            }
            if (frameBmp == null) {
                kotlinx.coroutines.delay(24L)
                continue
            }

            val updated = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                run {
                    val lumaInfo = opticalFlow.captureLumaFrame(frameBmp)
                    val activeIds = cachedGroups.map { it.groupId }
                    val runDeepAudit = cachedGroups.isEmpty() || auditCadence.shouldRunDeepAudit(nowMs, activeIds)
                    val runFastPoseRefresh = !runDeepAudit && (nowMs - lastPoseRefreshMs) >= poseRefreshIntervalMs

                    if (runDeepAudit || runFastPoseRefresh) {
                        pipelineStatus = if (runDeepAudit && cachedGroups.isNotEmpty()) {
                            VideoAiPipelineStatus.VERIFYING_COVERAGE
                        } else {
                            VideoAiPipelineStatus.DETECTING_FACES
                        }
                        val result = detectorEngine.detectMasks(
                            bitmap = frameBmp,
                            personFilter = settings.personFilter,
                            blurTarget = effectiveVideoBlurTarget,
                            isStaticFrame = false,
                            nowMs = nowMs,
                            femaleAuditThreshold = settings.femaleAuditThreshold,
                            maleAuditThreshold = settings.maleAuditThreshold
                        )
                        lastPoseRefreshMs = nowMs
                        val rawGroups = com.aistudio.ghaddalbasar.khfpzm.ai.MultiPersonMaskGrouper.groupFocusedMasks(result.masks)
                        val matchedTracks = idMatcher.update(rawGroups.map { it.bounds }, nowMs)
                        val seenIds = HashSet<String>(matchedTracks.size)
                        val outGroups = ArrayList<GroupedBlurRegion>(matchedTracks.size)
                        val outColors = HashMap<String, Int>(matchedTracks.size)
                        val bw = frameBmp.width.toFloat()
                        val bh = frameBmp.height.toFloat()
                        for (m in matchedTracks) {
                            if (m.isHeldStationary) {
                                val held = coordinators[m.trackId]?.step(m.trackId, null, nowMs)
                                if (held != null) {
                                    seenIds.add(m.trackId)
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
                                    cachedColors[m.trackId]?.let { outColors[m.trackId] = it }
                                }
                                continue
                            }
                            val g = rawGroups.minByOrNull {
                                abs(it.bounds.centerX() - m.bounds.centerX()) +
                                    abs(it.bounds.centerY() - m.bounds.centerY())
                            } ?: continue
                            seenIds.add(m.trackId)
                            val coord = coordinators.getOrPut(m.trackId) { SingleLayerBlurCoordinator(holdTimeoutMs = 110L) }
                            val stepped = coord.step(
                                trackId = m.trackId,
                                detectedBounds = m.bounds,
                                nowMs = nowMs,
                                isOverrideLingerieBody = g.isOverrideLingerieBody,
                                rollAngleDeg = g.rollAngleDeg,
                                yawAngleDeg = g.yawAngleDeg,
                                contour = g.contour
                            )
                            val b = stepped?.unifiedBounds ?: m.bounds
                            val smoothed = g.copy(
                                groupId = m.trackId,
                                memberIds = listOf(m.trackId),
                                bounds = b,
                                contour = stepped?.contour ?: g.contour,
                                velocityX = stepped?.velocityX ?: 0f,
                                velocityY = stepped?.velocityY ?: 0f,
                                rollAngleDeg = stepped?.rollAngleDeg ?: g.rollAngleDeg,
                                yawAngleDeg = stepped?.yawAngleDeg ?: g.yawAngleDeg
                            )
                            outGroups.add(smoothed)
                            val gl = (b.left * bw).toInt().coerceIn(0, frameBmp.width - 1)
                            val gt = (b.top * bh).toInt().coerceIn(0, frameBmp.height - 1)
                            val gr = (b.right * bw).toInt().coerceIn(gl + 1, frameBmp.width)
                            val gb = (b.bottom * bh).toInt().coerceIn(gt + 1, frameBmp.height)
                            outColors[m.trackId] = if (
                                settings.defaultRenderMode == com.aistudio.ghaddalbasar.khfpzm.ai.BlurRenderMode.SHIELD_BOX ||
                                g.isSmartLocked ||
                                g.isMergedGroup ||
                                g.isFullBody ||
                                g.isOverrideLingerieBody
                            ) {
                                BlurRenderer.computeUniformBrownGrayColor(
                                    source = frameBmp,
                                    left = gl,
                                    top = gt,
                                    safeW = gr - gl,
                                    safeH = gb - gt,
                                    grayscale = settings.grayscaleBlur
                                )
                            } else {
                                BlurRenderer.computeSkinToneHazeColor(
                                    source = frameBmp,
                                    left = gl,
                                    top = gt,
                                    safeW = gr - gl,
                                    safeH = gb - gt,
                                    grayscale = settings.grayscaleBlur
                                )
                            }
                        }
                        // Independent second-stage coverage audit catches missed or lagging masks immediately.
                        val guardObs = ArrayList<com.aistudio.ghaddalbasar.khfpzm.guard.FaceGuardObservation>(result.masks.size)
                        val activeNumericIds = ArrayList<Int>(outGroups.size)
                        val guardBoundsMap = HashMap<Int, RectF>(outGroups.size)
                        val groupIdByRawIndex = HashMap<Int, Int>(outGroups.size)
                        for (g in outGroups) {
                            val numId = g.groupId.substringAfter("face_").toIntOrNull() ?: continue
                            activeNumericIds.add(numId)
                            guardBoundsMap[numId] = g.bounds
                            val nearestIdx = result.masks.indices.minByOrNull { idx ->
                                val rm = result.masks[idx].targetNormBounds
                                abs(rm.centerX() - g.bounds.centerX()) + abs(rm.centerY() - g.bounds.centerY())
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
                                timestampMs = nowMs,
                                personFilter = settings.personFilter,
                                observations = guardObs,
                                activeTrackIds = activeNumericIds,
                                activeBounds = guardBoundsMap,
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
                                    outColors.remove(targetGroupId)
                                }
                                else -> Unit
                            }
                        }
                        coordinators.keys.toList().forEach { id ->
                            if (id !in seenIds) {
                                coordinators.remove(id)
                                cachedColors = cachedColors - id
                            }
                        }
                        auditCadence.pruneMissingTracks(seenIds)
                        if (runDeepAudit) {
                            auditCadence.recordDeepAudit(nowMs, seenIds)
                        }
                        lumaInfo?.let { opticalFlow.updateReferenceLuma(it.first, it.second.first, it.second.second) }
                        cachedGroups = outGroups
                        cachedColors = outColors
                        pipelineStatus = if (outGroups.isNotEmpty()) {
                            VideoAiPipelineStatus.BLUR_ACTIVE
                        } else {
                            VideoAiPipelineStatus.DETECTING_FACES
                        }
                        outGroups to outColors
                    } else {
                        // Fast zero-delay optical-flow + Kalman tracking between 1-second background audits.
                        // Shifts ONLY when optical-flow confidence is reliable (prevents random noise drift).
                        val shifted = ArrayList<GroupedBlurRegion>(cachedGroups.size)
                        val info = lumaInfo
                        for (g in cachedGroups) {
                            val disp = if (info != null) {
                                opticalFlow.trackDisplacement(info.first, info.second.first, info.second.second, g.bounds)
                            } else {
                                com.aistudio.ghaddalbasar.khfpzm.ai.OpticalFlowFaceTracker.FrameDisplacement(0f, 0f, 0f)
                            }
                            val movedBounds = if (disp.confidence >= com.aistudio.ghaddalbasar.khfpzm.ai.OpticalFlowFaceTracker.MIN_RELIABLE_CONFIDENCE) {
                                opticalFlow.shiftRect(g.bounds, disp)
                            } else {
                                RectF(g.bounds)
                            }
                            val coord = coordinators.getOrPut(g.groupId) { SingleLayerBlurCoordinator(holdTimeoutMs = 110L) }
                            val stepped = coord.step(
                                trackId = g.groupId,
                                detectedBounds = movedBounds,
                                nowMs = nowMs,
                                isOverrideLingerieBody = g.isOverrideLingerieBody,
                                rollAngleDeg = g.rollAngleDeg,
                                yawAngleDeg = g.yawAngleDeg,
                                contour = SingleLayerBlurCoordinator.transformContour(g.contour, g.bounds, movedBounds)
                            )
                            val finalBounds = stepped?.unifiedBounds ?: movedBounds
                            shifted.add(
                                g.copy(
                                    bounds = finalBounds,
                                    contour = stepped?.contour ?: SingleLayerBlurCoordinator.transformContour(g.contour, g.bounds, finalBounds),
                                    velocityX = stepped?.velocityX ?: g.velocityX,
                                    velocityY = stepped?.velocityY ?: g.velocityY
                                )
                            )
                        }
                        info?.let { opticalFlow.updateReferenceLuma(it.first, it.second.first, it.second.second) }
                        cachedGroups = shifted
                        pipelineStatus = if (shifted.isNotEmpty()) {
                            VideoAiPipelineStatus.TRACKING_FACES
                        } else {
                            VideoAiPipelineStatus.DETECTING_FACES
                        }
                        shifted to cachedColors
                    }
                }
            }
            overlayViewState?.updateLive(
                newGroups = updated.first,
                newColors = updated.second,
                srcW = videoDims.first,
                srcH = videoDims.second,
                newRenderMode = settings.defaultRenderMode,
                newIntensity = settings.blurIntensity,
                newShowSmartLockChrome = settings.showSmartLockChrome
            )
            activeCount = updated.first.size
            // Adaptive pacing: never queue stale frames — sleep only if we finished ahead of the target frame budget.
            val elapsedMs = (android.os.SystemClock.elapsedRealtime() - loopStartMs).coerceAtLeast(0L)
            val remainingMs = (targetFrameIntervalMs - elapsedMs).coerceAtLeast(0L)
            if (remainingMs > 0L) {
                kotlinx.coroutines.delay(remainingMs)
            } else {
                kotlinx.coroutines.yield()
            }
        }
        } finally {
            reusableFrameBmp?.let { if (!it.isRecycled) it.recycle() }
            reusableFrameBmp = null
        }
    }

    Box(modifier = modifier) {
        AndroidView(
            factory = { ctx ->
                android.view.TextureView(ctx).apply {
                    textureViewState = this
                    surfaceTextureListener = object : android.view.TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(st: android.graphics.SurfaceTexture, w: Int, h: Int) {
                            runCatching {
                                val mp = android.media.MediaPlayer().apply {
                                    setSurface(android.view.Surface(st))
                                    setDataSource(ctx, videoUri)
                                    isLooping = true
                                    setOnPreparedListener { readyMp ->
                                        videoDims = readyMp.videoWidth to readyMp.videoHeight
                                        if (isPlaying) {
                                            readyMp.start()
                                            overlayViewState?.startSync()
                                        }
                                    }
                                    prepareAsync()
                                }
                                mediaPlayerState = mp
                            }
                        }

                        override fun onSurfaceTextureSizeChanged(st: android.graphics.SurfaceTexture, w: Int, h: Int) = Unit
                        override fun onSurfaceTextureDestroyed(st: android.graphics.SurfaceTexture): Boolean {
                            runCatching {
                                mediaPlayerState?.stop()
                                mediaPlayerState?.release()
                            }
                            mediaPlayerState = null
                            return true
                        }

                        override fun onSurfaceTextureUpdated(st: android.graphics.SurfaceTexture) = Unit
                    }
                }
            },
            update = { tv ->
                textureViewState = tv
                val mp = mediaPlayerState
                if (mp != null) {
                    runCatching {
                        if (isPlaying && !mp.isPlaying) {
                            mp.start()
                            overlayViewState?.startSync()
                        } else if (!isPlaying && mp.isPlaying) {
                            mp.pause()
                            overlayViewState?.stopSync()
                        }
                    }
                }
            },
            modifier = Modifier.fillMaxSize()
        )
        AndroidView(
            factory = { ctx ->
                LiveVideoMaskOverlayView(ctx).apply {
                    overlayViewState = this
                    if (isPlaying) startSync()
                }
            },
            update = { ov ->
                overlayViewState = ov
                if (isPlaying) ov.startSync() else ov.stopSync()
            },
            modifier = Modifier.fillMaxSize()
        )

        Row(
            modifier = Modifier
                .align(Alignment.TopStart)
                .fillMaxWidth()
                .padding(10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = RoundedCornerShape(50.dp),
                color = MaterialTheme.colorScheme.background.copy(alpha = 0.68f),
                border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)),
                modifier = Modifier.testTag("video_ai_status_pill")
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                ) {
                    val dotColor = when (pipelineStatus) {
                        VideoAiPipelineStatus.BLUR_ACTIVE -> MaterialTheme.colorScheme.primary
                        VideoAiPipelineStatus.TRACKING_FACES -> MaterialTheme.colorScheme.secondary
                        VideoAiPipelineStatus.VERIFYING_COVERAGE -> MaterialTheme.colorScheme.tertiary
                        VideoAiPipelineStatus.DETECTING_FACES -> MaterialTheme.colorScheme.onBackground.copy(alpha = 0.65f)
                    }
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .background(dotColor, CircleShape)
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = if (activeCount > 0 && pipelineStatus == VideoAiPipelineStatus.BLUR_ACTIVE) {
                            "${pipelineStatus.labelAr} • $activeCount"
                        } else {
                            pipelineStatus.labelAr
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.92f),
                        maxLines = 1
                    )
                }
            }
            Surface(
                shape = RoundedCornerShape(50.dp),
                color = MaterialTheme.colorScheme.background.copy(alpha = 0.82f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                IconButton(
                    onClick = { isPlaying = !isPlaying },
                    modifier = Modifier.testTag("video_play_pause_btn")
                ) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                        contentDescription = if (isPlaying) "إيقاف مؤقت" else "تشغيل",
                        tint = MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

/**
 * VSYNC-aligned overlay drawing live single-pass tracked organic Media Mode masks directly over
 * the playing [android.view.TextureView].
 */
private class LiveVideoMaskOverlayView(context: Context) : View(context) {
    private var groups: List<GroupedBlurRegion> = emptyList()
    private var colors: Map<String, Int> = emptyMap()
    private var videoWidthPx: Int = 0
    private var videoHeightPx: Int = 0
    private var renderMode: com.aistudio.ghaddalbasar.khfpzm.ai.BlurRenderMode =
        com.aistudio.ghaddalbasar.khfpzm.ai.BlurRenderMode.MEDIATOR_CONTOUR
    private var intensity: Float = 0.85f
    private var showSmartLockChrome: Boolean = true
    private var running = false
    private val ovalPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val contourPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val contourPath = Path()
    private val faceRectPx = RectF()
    private val choreographer: Choreographer? = runCatching { Choreographer.getInstance() }.getOrNull()

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            invalidate()
            choreographer?.postFrameCallback(this)
        }
    }

    fun updateLive(
        newGroups: List<GroupedBlurRegion>,
        newColors: Map<String, Int>,
        srcW: Int,
        srcH: Int,
        newRenderMode: com.aistudio.ghaddalbasar.khfpzm.ai.BlurRenderMode = renderMode,
        newIntensity: Float = intensity,
        newShowSmartLockChrome: Boolean = showSmartLockChrome
    ) {
        groups = newGroups
        colors = newColors
        videoWidthPx = srcW
        videoHeightPx = srcH
        renderMode = newRenderMode
        intensity = newIntensity
        showSmartLockChrome = newShowSmartLockChrome
        invalidate()
    }

    fun startSync() {
        if (running) return
        running = true
        choreographer?.postFrameCallback(frameCallback)
    }

    fun stopSync() {
        running = false
        choreographer?.removeFrameCallback(frameCallback)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val snap = groups
        if (snap.isEmpty() || width <= 1 || height <= 1) return

        val vw = width.toFloat()
        val vh = height.toFloat()
        val srcW = if (videoWidthPx > 0) videoWidthPx.toFloat() else vw
        val srcH = if (videoHeightPx > 0) videoHeightPx.toFloat() else vh
        val scale = min(vw / srcW, vh / srcH)
        val drawW = srcW * scale
        val drawH = srcH * scale
        val offsetX = (vw - drawW) * 0.5f
        val offsetY = (vh - drawH) * 0.5f
        val defaultColor = BlurRenderer.computeUniformBrownGrayColor(null, 0, 0, 0, 0)

        for (group in snap) {
            val b = group.bounds
            val l = (offsetX + b.left * drawW).coerceIn(0f, vw)
            val t = (offsetY + b.top * drawH).coerceIn(0f, vh)
            val r = (offsetX + b.right * drawW).coerceIn(l, vw)
            val bt = (offsetY + b.bottom * drawH).coerceIn(t, vh)
            faceRectPx.set(l, t, r, bt)
            if (faceRectPx.width() <= 2f || faceRectPx.height() <= 2f) continue

            val rgb = colors[group.groupId] ?: defaultColor
            val tilt = group.rollAngleDeg.coerceIn(-45f, 45f)
            val yaw = group.yawAngleDeg.coerceIn(-60f, 60f)
            val effIntensity = if (group.isOverrideLingerieBody) 1.0f else max(intensity, group.requiredIntensity).coerceIn(0.25f, 1.0f)

            if (renderMode == com.aistudio.ghaddalbasar.khfpzm.ai.BlurRenderMode.SHIELD_BOX ||
                group.isSmartLocked ||
                group.isMergedGroup ||
                group.isFullBody ||
                group.isOverrideLingerieBody
            ) {
                val shieldFallbackGray = BlurRenderer.computeShieldSilverGrayColor(null, 0, 0, 0, 0)
                val shieldRgb = colors[group.groupId] ?: shieldFallbackGray
                val boxRect = if (group.isFullBody || group.isOverrideLingerieBody) {
                    BlurRenderer.computeShieldFullBodyBox(faceRectPx, vw, vh)
                } else {
                    BlurRenderer.computeShieldFaceAndHairBox(faceRectPx, vw, vh, group.isMergedGroup)
                }
                BlurRenderer.drawSoftFeatheredShieldOverlay(
                    canvas = canvas,
                    boxRect = boxRect,
                    rollAngleDeg = tilt,
                    rgbColor = shieldRgb,
                    intensity = effIntensity,
                    showSmartLockChrome = showSmartLockChrome && (group.isSmartLocked || renderMode == com.aistudio.ghaddalbasar.khfpzm.ai.BlurRenderMode.SHIELD_BOX),
                    isMergedGroup = group.isMergedGroup
                )
                continue
            }

            val oval = if (group.isFeaturesOnly) {
                BlurRenderer.computeFeaturesOnlyOvalRect(faceRectPx, vw, vh)
            } else {
                BlurRenderer.computeForeheadToChinOvalRect(faceRectPx, vw, vh, group.excludeBeard)
            }
            // Anchor tight features-only (eyebrows/eyes/nose/mouth) or face oval tilted with head roll.
            BlurRenderer.drawUniformHazyOval(canvas, oval, tilt, rgb, ovalPaint, yawAngleDeg = yaw, intensity = effIntensity)

            if (!group.isMergedGroup && group.contour.size >= 6) {
                val pxPoints = group.contour.mapNotNull { pt ->
                    if (!pt.x.isFinite() || !pt.y.isFinite()) null
                    else PointF(
                        (offsetX + pt.x * drawW).coerceIn(oval.left, oval.right),
                        (offsetY + pt.y * drawH).coerceIn(oval.top, oval.bottom)
                    )
                }
                if (pxPoints.size >= 6) {
                    val minX = pxPoints.minOf { it.x }
                    val maxX = pxPoints.maxOf { it.x }
                    val minY = pxPoints.minOf { it.y }
                    val maxY = pxPoints.maxOf { it.y }
                    if ((maxX - minX) >= oval.width() * 0.55f && (maxY - minY) >= oval.height() * 0.55f) {
                        val alphaScale = if (effIntensity >= 0.70f) 1.0f else (0.76f + (effIntensity - 0.25f) / 0.45f * 0.24f)
                        val featherPx = (min(oval.width(), oval.height()) * 0.19f).coerceIn(7f, 42f)
                        BlurRenderer.buildSmoothClosedContourPath(
                            points = pxPoints,
                            centerX = oval.centerX(),
                            centerY = oval.centerY(),
                            scaleX = 0.96f,
                            scaleY = 0.98f,
                            outPath = contourPath
                        )
                        contourPaint.color = Color.argb((235f * alphaScale).toInt().coerceIn(170, 235), Color.red(rgb), Color.green(rgb), Color.blue(rgb))
                        runCatching {
                            contourPaint.maskFilter = BlurMaskFilter(featherPx, BlurMaskFilter.Blur.NORMAL)
                        }
                        canvas.drawPath(contourPath, contourPaint)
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
