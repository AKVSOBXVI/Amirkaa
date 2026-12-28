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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
            // Brief linear velocity prediction before disappearing when absent from the next keyframe.
            val dtSec = ((positionMs - prev.timestampMs).coerceIn(0L, 220L)) / 1000f
            val dx = (pg.velocityX * dtSec).coerceIn(-0.08f, 0.08f)
            val dy = (pg.velocityY * dtSec).coerceIn(-0.08f, 0.08f)
            val rect = RectF(
                (pg.bounds.left + dx).coerceIn(0f, 1f),
                (pg.bounds.top + dy).coerceIn(0f, 1f),
                (pg.bounds.right + dx).coerceIn(0f, 1f),
                (pg.bounds.bottom + dy).coerceIn(0f, 1f)
            )
            if (rect.right > rect.left && rect.bottom > rect.top && t < 0.65f) {
                outGroups.add(
                    pg.copy(
                        bounds = rect,
                        contour = SingleLayerBlurCoordinator.transformContour(pg.contour, pg.bounds, rect)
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
            val oval = BlurRenderer.computeForeheadToChinOvalRect(faceRectPx, vw, vh, group.excludeBeard)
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
    modifier: Modifier = Modifier
) {
    var isPlaying by remember(videoUri) { mutableStateOf(true) }
    var videoViewState by remember(videoUri) { mutableStateOf<VideoView?>(null) }
    var overlayViewState by remember(videoUri) { mutableStateOf<TrackedVideoMaskOverlayView?>(null) }

    DisposableEffect(videoUri) {
        onDispose {
            overlayViewState?.stopSync()
            runCatching { videoViewState?.stopPlayback() }
        }
    }

    Box(modifier = modifier) {
        AndroidView(
            factory = { ctx ->
                VideoView(ctx).apply {
                    videoViewState = this
                    setVideoURI(videoUri)
                    setOnPreparedListener { mp ->
                        mp.isLooping = true
                        overlayViewState?.attachVideo(this, mp.videoWidth, mp.videoHeight)
                        if (isPlaying) {
                            start()
                            overlayViewState?.startSync()
                        }
                    }
                }
            },
            update = { vv ->
                videoViewState = vv
                if (isPlaying && !vv.isPlaying) {
                    runCatching { vv.start() }
                    overlayViewState?.startSync()
                } else if (!isPlaying && vv.isPlaying) {
                    runCatching { vv.pause() }
                    overlayViewState?.stopSync()
                }
            },
            modifier = Modifier.fillMaxSize()
        )
        AndroidView(
            factory = { ctx ->
                TrackedVideoMaskOverlayView(ctx).apply {
                    overlayViewState = this
                    updateTimeline(timeline)
                    videoViewState?.let { attachVideo(it, 0, 0) }
                    if (isPlaying) startSync()
                }
            },
            update = { ov ->
                overlayViewState = ov
                ov.updateTimeline(timeline)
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
                color = MaterialTheme.colorScheme.background.copy(alpha = 0.82f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Text(
                    text = if (isAnalyzing) {
                        "جارٍ تتبع إطارات الفيديو..."
                    } else if (timeline.isNotEmpty()) {
                        "تتبع VSYNC • ${timeline.size} إطار مرجعي"
                    } else {
                        "تشغيل محلي مباشر"
                    },
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                    maxLines = 1
                )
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
