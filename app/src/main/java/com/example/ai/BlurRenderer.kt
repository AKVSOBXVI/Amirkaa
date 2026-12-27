package com.example.ai

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import com.aistudio.ghaddalbasar.khfpzm.ai.BlurRenderMode
import com.aistudio.ghaddalbasar.khfpzm.ai.GroupedBlurRegion
import com.example.domain.model.BlurStyle
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Renders natural-color soft Gaussian blur with clear visual differentiation:
 * - [BlurRenderMode.MEDIATOR_CONTOUR]: smooth facial/head contour-following blur with soft feathering
 *   (camera, capture, photos, video frames, browser snapshots).
 * - [BlurRenderMode.SHIELD_BOX]: soft-edged rounded rectangular/square box blur covering the full
 *   target region (screen shield live overlay & unified multi-person boxes).
 *
 * Always samples strictly from the immutable [source] bitmap so overlapping faces never double-blur.
 */
object BlurRenderer {

    fun renderBlurredBitmap(
        source: Bitmap,
        normalizedRects: List<RectF>,
        style: BlurStyle = BlurStyle.GAUSSIAN,
        intensity: Float = 0.85f,
        grayscale: Boolean = false,
        renderMode: BlurRenderMode = BlurRenderMode.MEDIATOR_CONTOUR
    ): Bitmap {
        val groups = normalizedRects.mapIndexedNotNull { idx, norm ->
            if (!norm.left.isFinite() || !norm.top.isFinite() || !norm.right.isFinite() || !norm.bottom.isFinite()) {
                null
            } else if (norm.right <= norm.left || norm.bottom <= norm.top) {
                null
            } else {
                GroupedBlurRegion(
                    groupId = "rect_$idx",
                    memberIds = listOf("rect_$idx"),
                    bounds = RectF(norm),
                    isMergedGroup = false,
                    requiredIntensity = intensity.coerceIn(0.25f, 1.0f)
                )
            }
        }
        return renderGroupedMasks(
            source = source,
            groups = groups,
            style = style,
            intensity = intensity,
            grayscale = grayscale,
            renderMode = renderMode
        )
    }

    fun renderGroupedMasks(
        source: Bitmap,
        groups: List<GroupedBlurRegion>,
        style: BlurStyle = BlurStyle.GAUSSIAN,
        intensity: Float = 0.85f,
        grayscale: Boolean = false,
        renderMode: BlurRenderMode = BlurRenderMode.MEDIATOR_CONTOUR
    ): Bitmap {
        val result = source.copy(Bitmap.Config.ARGB_8888, true)
        if (groups.isEmpty()) return result
        val canvas = Canvas(result)
        val w = result.width.toFloat()
        val h = result.height.toFloat()

        for (group in groups) {
            val norm = group.bounds
            if (!norm.left.isFinite() || !norm.top.isFinite() || !norm.right.isFinite() || !norm.bottom.isFinite()) continue
            val rect = RectF(
                (norm.left * w).coerceIn(0f, w),
                (norm.top * h).coerceIn(0f, h),
                (norm.right * w).coerceIn(0f, w),
                (norm.bottom * h).coerceIn(0f, h)
            )
            if (rect.width() <= 2f || rect.height() <= 2f) continue

            val effectiveIntensity = if (group.isOverrideLingerieBody) {
                1.0f
            } else {
                max(intensity, group.requiredIntensity).coerceIn(0.25f, 1.0f)
            }

            // Convert normalized contour points to pixel coordinates when available for single-face Mediator mode.
            val pixelContour = if (renderMode == BlurRenderMode.MEDIATOR_CONTOUR && group.contour.size >= 3) {
                group.contour.mapNotNull { pt ->
                    if (pt.x.isFinite() && pt.y.isFinite()) PointF(pt.x * w, pt.y * h) else null
                }
            } else {
                emptyList()
            }

            drawRegion(
                canvas = canvas,
                source = source,
                rect = rect,
                contourPx = pixelContour,
                style = style,
                intensity = effectiveIntensity,
                grayscale = grayscale,
                renderMode = renderMode,
                isMergedGroup = group.isMergedGroup,
                rollAngleDeg = group.rollAngleDeg
            )
        }
        return result
    }

    /**
     * Generates a true natural-color two-pass Gaussian-blurred patch from [source].
     * Used by both [BlurRenderer] (photos/video/capture) and ScreenShieldService (live overlay).
     */
    fun createNaturalGaussianPatch(
        source: Bitmap,
        left: Int,
        top: Int,
        safeW: Int,
        safeH: Int,
        intensity: Float
    ): Bitmap? {
        if (source.isRecycled || safeW <= 1 || safeH <= 1) return null
        val clampedLeft = left.coerceIn(0, (source.width - 1).coerceAtLeast(0))
        val clampedTop = top.coerceIn(0, (source.height - 1).coerceAtLeast(0))
        val cw = safeW.coerceAtMost(source.width - clampedLeft)
        val ch = safeH.coerceAtMost(source.height - clampedTop)
        if (cw <= 1 || ch <= 1) return null
        return runCatching {
            val crop = Bitmap.createBitmap(source, clampedLeft, clampedTop, cw, ch)
            val factor1 = (5f + intensity * 12f).roundToInt().coerceIn(5, 18)
            val factor2 = (factor1 * 1.45f).roundToInt().coerceIn(7, 26)
            val targetW = max(2, cw / factor2)
            val targetH = max(2, ch / factor2)

            // Progressive 2x pyramid downsampling averages every pixel cleanly (eliminates aliasing shimmer on video).
            var current = crop
            var curW = cw
            var curH = ch
            while (curW > targetW * 2 || curH > targetH * 2) {
                val nextW = max(targetW, (curW / 2).coerceAtLeast(2))
                val nextH = max(targetH, (curH / 2).coerceAtLeast(2))
                if (nextW == curW && nextH == curH) break
                val next = Bitmap.createScaledBitmap(current, nextW, nextH, true)
                if (current !== crop && current !== next && !current.isRecycled) current.recycle()
                current = next
                curW = nextW
                curH = nextH
            }
            val small = Bitmap.createScaledBitmap(current, targetW, targetH, true)
            if (current !== crop && current !== small && !current.isRecycled) current.recycle()
            val pass1 = Bitmap.createScaledBitmap(small, max(2, cw / factor1), max(2, ch / factor1), true)
            val blurred = Bitmap.createScaledBitmap(pass1, cw, ch, true)

            if (crop !== source && crop !== small && crop !== blurred && !crop.isRecycled) crop.recycle()
            if (small !== pass1 && small !== blurred && !small.isRecycled) small.recycle()
            if (pass1 !== blurred && !pass1.isRecycled) pass1.recycle()
            blurred
        }.getOrNull()
    }

    private fun drawRegion(
        canvas: Canvas,
        source: Bitmap,
        rect: RectF,
        contourPx: List<PointF>,
        style: BlurStyle,
        intensity: Float,
        grayscale: Boolean,
        renderMode: BlurRenderMode,
        isMergedGroup: Boolean,
        rollAngleDeg: Float = 0f
    ) {
        val padFactor = when {
            renderMode == BlurRenderMode.SHIELD_BOX && isMergedGroup -> 0.16f
            renderMode == BlurRenderMode.SHIELD_BOX -> 0.14f
            isMergedGroup -> 0.18f
            else -> 0.16f
        }
        val padX = rect.width() * padFactor
        val padY = rect.height() * padFactor
        val expanded = RectF(
            (rect.left - padX).coerceIn(0f, source.width.toFloat()),
            (rect.top - padY).coerceIn(0f, source.height.toFloat()),
            (rect.right + padX).coerceIn(0f, source.width.toFloat()),
            (rect.bottom + padY).coerceIn(0f, source.height.toFloat())
        )
        val rw = expanded.width().roundToInt().coerceAtLeast(2)
        val rh = expanded.height().roundToInt().coerceAtLeast(2)
        val left = expanded.left.roundToInt().coerceIn(0, (source.width - 1).coerceAtLeast(0))
        val top = expanded.top.roundToInt().coerceIn(0, (source.height - 1).coerceAtLeast(0))
        val safeW = rw.coerceAtMost(source.width - left)
        val safeH = rh.coerceAtMost(source.height - top)
        if (safeW <= 1 || safeH <= 1) return

        val patch = when (style) {
            BlurStyle.GAUSSIAN, BlurStyle.FROSTED_SOLID -> {
                createNaturalGaussianPatch(source, left, top, safeW, safeH, intensity)
                    ?: return
            }
            BlurStyle.PIXELATE -> {
                val block = (8f + intensity * 16f).roundToInt().coerceIn(8, 26)
                val crop = Bitmap.createBitmap(source, left, top, safeW, safeH)
                val small = Bitmap.createScaledBitmap(crop, max(2, safeW / block), max(2, safeH / block), false)
                val pixelated = Bitmap.createScaledBitmap(small, safeW, safeH, false)
                if (crop !== source && !crop.isRecycled) crop.recycle()
                if (small !== pixelated && !small.isRecycled) small.recycle()
                pixelated
            }
            BlurStyle.SOLID_GRAY, BlurStyle.SOLID_BLACK -> {
                val bmp = Bitmap.createBitmap(safeW, safeH, Bitmap.Config.ARGB_8888)
                val c = Canvas(bmp)
                c.drawColor(if (style == BlurStyle.SOLID_BLACK) Color.rgb(12, 12, 14) else Color.rgb(104, 112, 118))
                bmp
            }
        }

        val masked = Bitmap.createBitmap(safeW, safeH, Bitmap.Config.ARGB_8888)
        val mc = Canvas(masked)
        val drawPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        if (grayscale) {
            val cm = ColorMatrix().apply { setSaturation(0f) }
            drawPaint.colorFilter = ColorMatrixColorFilter(cm)
        }
        mc.drawBitmap(patch, 0f, 0f, drawPaint)

        // Subtle natural frosted tint only when FROSTED_SOLID is requested (keeps scene color, never flat opaque).
        if (style == BlurStyle.FROSTED_SOLID) {
            mc.drawColor(Color.argb((32 + intensity * 38).roundToInt().coerceIn(32, 70), 235, 240, 245))
        }

        val alphaMaskBitmap = Bitmap.createBitmap(safeW, safeH, Bitmap.Config.ARGB_8888)
        val ac = Canvas(alphaMaskBitmap)
        val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            setStyle(Paint.Style.FILL)
        }
        val featherRadius = (min(safeW, safeH) * 0.14f).coerceIn(4f, 48f)
        runCatching {
            maskPaint.maskFilter = BlurMaskFilter(featherRadius, BlurMaskFilter.Blur.NORMAL)
        }

        val applyTilt = !isMergedGroup && kotlin.math.abs(rollAngleDeg) >= 1.5f
        val centerPxX = rect.centerX() - left
        val centerPxY = rect.centerY() - top

        when (renderMode) {
            BlurRenderMode.SHIELD_BOX -> {
                // Soft-edged rounded rectangular/square Shield Box covering the entire target/group region.
                val inset = featherRadius * 0.65f
                val boxRect = RectF(inset, inset, safeW - inset, safeH - inset)
                val corner = (min(boxRect.width(), boxRect.height()) * 0.14f).coerceIn(6f, 36f)
                if (applyTilt) {
                    ac.save()
                    ac.rotate(rollAngleDeg.coerceIn(-45f, 45f), centerPxX, centerPxY)
                    ac.drawRoundRect(boxRect, corner, corner, maskPaint)
                    ac.restore()
                } else {
                    ac.drawRoundRect(boxRect, corner, corner, maskPaint)
                }
            }
            BlurRenderMode.MEDIATOR_CONTOUR -> {
                if (contourPx.size >= 3 && !isMergedGroup) {
                    // Precise facial/head contour mask translated into patch coordinates (already carries head tilt).
                    val localPoints = contourPx.map { PointF(it.x - left, it.y - top) }
                    val path = Path()
                    buildSmoothClosedContourPath(localPoints, centerPxX, centerPxY, 1.16f, 1.18f, path)
                    ac.drawPath(path, maskPaint)
                } else {
                    // Smooth head/group oval fallback with soft feathered radial blend.
                    val inset = featherRadius * 0.55f
                    if (isMergedGroup) {
                        val ovalRect = RectF(inset, inset, safeW - inset, safeH - inset)
                        val corner = min(ovalRect.width(), ovalRect.height()) * 0.36f
                        ac.drawRoundRect(ovalRect, corner, corner, maskPaint)
                    } else if (applyTilt) {
                        val ovalRect = RectF(inset, inset, safeW - inset, safeH - inset)
                        ac.save()
                        ac.rotate(rollAngleDeg.coerceIn(-45f, 45f), centerPxX, centerPxY)
                        ac.drawOval(ovalRect, maskPaint)
                        ac.restore()
                    } else {
                        val radius = max(safeW, safeH) * 0.52f
                        val gradPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            shader = RadialGradient(
                                safeW * 0.5f,
                                safeH * 0.5f,
                                radius,
                                intArrayOf(
                                    Color.argb(255, 255, 255, 255),
                                    Color.argb(245, 255, 255, 255),
                                    Color.argb(140, 255, 255, 255),
                                    Color.argb(0, 255, 255, 255)
                                ),
                                floatArrayOf(0f, 0.54f, 0.78f, 1f),
                                Shader.TileMode.CLAMP
                            )
                        }
                        ac.drawRect(0f, 0f, safeW.toFloat(), safeH.toFloat(), gradPaint)
                    }
                }
            }
        }

        val dstInPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        }
        mc.drawBitmap(alphaMaskBitmap, 0f, 0f, dstInPaint)
        canvas.drawBitmap(
            masked,
            Rect(0, 0, safeW, safeH),
            RectF(left.toFloat(), top.toFloat(), (left + safeW).toFloat(), (top + safeH).toFloat()),
            null
        )

        if (!patch.isRecycled) patch.recycle()
        if (!alphaMaskBitmap.isRecycled) alphaMaskBitmap.recycle()
        if (!masked.isRecycled) masked.recycle()
    }

    fun buildSmoothClosedContourPath(
        points: List<PointF>,
        centerX: Float,
        centerY: Float,
        scaleX: Float,
        scaleY: Float,
        outPath: Path
    ) {
        outPath.reset()
        if (points.size < 3) return
        val first = points[0]
        outPath.moveTo(centerX + (first.x - centerX) * scaleX, centerY + (first.y - centerY) * scaleY)
        for (i in 1 until points.size) {
            val prev = points[i - 1]
            val cur = points[i]
            val px = centerX + (prev.x - centerX) * scaleX
            val py = centerY + (prev.y - centerY) * scaleY
            val cx = centerX + (cur.x - centerX) * scaleX
            val cy = centerY + (cur.y - centerY) * scaleY
            outPath.quadTo(px, py, (px + cx) * 0.5f, (py + cy) * 0.5f)
        }
        outPath.close()
    }

    fun drawTrackingLockIndicator(
        canvas: Canvas,
        rect: RectF,
        angleDeg: Float = 0f,
        isLockedEligible: Boolean = true,
        showBadge: Boolean = false
    ) {
        if (!showBadge || !isLockedEligible) return
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
            color = Color.argb(180, 228, 228, 231)
        }
        canvas.save()
        canvas.rotate(angleDeg, rect.centerX(), rect.centerY())
        val r = minOf(rect.width(), rect.height()) * 0.12f
        canvas.drawRoundRect(rect, r, r, paint)
        canvas.restore()
    }
}
