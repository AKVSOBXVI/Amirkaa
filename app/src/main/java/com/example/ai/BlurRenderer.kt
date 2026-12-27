package com.example.ai

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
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
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Renders the reference full uniform hazy brownish-gray occlusion mask:
 * - [BlurRenderMode.MEDIATOR_CONTOUR]: full smooth oval from forehead to chin (excluding hair
 *   and background), filled with a strong completely uniform hazy brownish-gray tone (`alpha = 255`
 *   across the entire inner core so zero facial features, lines, or blotchy shadows bleed through)
 *   and silky feathered edges fading seamlessly to `alpha = 0` at the perimeter.
 * - [BlurRenderMode.SHIELD_BOX]: soft-edged rounded rectangular/square box using the same
 *   homogeneous hazy brownish-gray occlusion fill (for screen shield & merged multi-person groups).
 *
 * Always samples strictly from the immutable [source] bitmap so overlapping faces never double-blur.
 */
object BlurRenderer {

    private const val BASE_HAZE_R = 122f
    private const val BASE_HAZE_G = 111f
    private const val BASE_HAZE_B = 103f

    // Tight forehead-to-chin oval framing (excludes scalp hair, side hair, and background).
    const val OVAL_SIDE_EXPAND_RATIO = 0.03f
    const val OVAL_TOP_FOREHEAD_EXPAND_RATIO = 0.13f
    const val OVAL_BOTTOM_CHIN_EXPAND_RATIO = 0.04f
    const val OVAL_SOLID_CORE_STOP = 0.82f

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

            drawRegion(
                canvas = canvas,
                source = source,
                rect = rect,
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
     * Computes a completely uniform hazy brownish-gray occlusion color gently harmonized
     * with the face region's clamped global mean (zero spatial detail, zero eye/nose/shadow bleed).
     */
    fun computeUniformBrownGrayColor(
        source: Bitmap?,
        left: Int,
        top: Int,
        safeW: Int,
        safeH: Int,
        grayscale: Boolean = false
    ): Int {
        var rOut = BASE_HAZE_R
        var gOut = BASE_HAZE_G
        var bOut = BASE_HAZE_B

        if (source != null && !source.isRecycled && safeW >= 4 && safeH >= 4) {
            val cl = left.coerceIn(0, (source.width - 1).coerceAtLeast(0))
            val ct = top.coerceIn(0, (source.height - 1).coerceAtLeast(0))
            val cw = safeW.coerceAtMost(source.width - cl)
            val ch = safeH.coerceAtMost(source.height - ct)
            if (cw >= 4 && ch >= 4) {
                val startX = cl + (cw * 0.22f).roundToInt()
                val endX = cl + (cw * 0.78f).roundToInt()
                val startY = ct + (ch * 0.22f).roundToInt()
                val endY = ct + (ch * 0.78f).roundToInt()
                val stepX = max(1, (endX - startX) / 6)
                val stepY = max(1, (endY - startY) / 6)
                var sumR = 0f
                var sumG = 0f
                var sumB = 0f
                var count = 0
                var y = startY
                while (y <= endY && y < source.height) {
                    var x = startX
                    while (x <= endX && x < source.width) {
                        val px = source.getPixel(x, y)
                        sumR += Color.red(px)
                        sumG += Color.green(px)
                        sumB += Color.blue(px)
                        count++
                        x += stepX
                    }
                    y += stepY
                }
                if (count > 0) {
                    // Gently clamp sample mean so dark shadows or bright highlights stay in calm brownish-gray band.
                    val meanR = (sumR / count).coerceIn(98f, 146f)
                    val meanG = (sumG / count).coerceIn(90f, 134f)
                    val meanB = (sumB / count).coerceIn(82f, 126f)
                    rOut = BASE_HAZE_R * 0.82f + meanR * 0.18f
                    gOut = BASE_HAZE_G * 0.82f + meanG * 0.18f
                    bOut = BASE_HAZE_B * 0.82f + meanB * 0.18f
                }
            }
        }

        if (grayscale) {
            val luma = (0.299f * rOut + 0.587f * gOut + 0.114f * bOut).roundToInt().coerceIn(0, 255)
            return Color.rgb(luma, luma, luma)
        }
        return Color.rgb(
            rOut.roundToInt().coerceIn(0, 255),
            gOut.roundToInt().coerceIn(0, 255),
            bOut.roundToInt().coerceIn(0, 255)
        )
    }

    /**
     * Computes exact forehead-to-chin oval bounds for a single face while excluding hair and background.
     */
    fun computeForeheadToChinOvalRect(
        faceRect: RectF,
        maxWidth: Float,
        maxHeight: Float
    ): RectF {
        val fw = faceRect.width()
        val fh = faceRect.height()
        val l = (faceRect.left - fw * OVAL_SIDE_EXPAND_RATIO).coerceIn(0f, maxWidth)
        val t = (faceRect.top - fh * OVAL_TOP_FOREHEAD_EXPAND_RATIO).coerceIn(0f, maxHeight)
        val r = (faceRect.right + fw * OVAL_SIDE_EXPAND_RATIO).coerceIn(l, maxWidth)
        val b = (faceRect.bottom + fh * OVAL_BOTTOM_CHIN_EXPAND_RATIO).coerceIn(t, maxHeight)
        return RectF(l, t, r, b)
    }

    /**
     * Builds a smooth feathered unit-circle [RadialGradient] transformed to cover [ovalRect]
     * and rotated around its center by [rollAngleDeg]:
     * - Inner core (`0.00..0.78`): 100% opaque uniform brownish-gray (completely hides all facial features).
     * - Outer band (`0.78..1.00`): silky smooth transition to transparent with zero lines or halos.
     */
    fun createSoftUniformOvalShader(
        ovalRect: RectF,
        rollAngleDeg: Float,
        rgbColor: Int
    ): Shader {
        val r = Color.red(rgbColor)
        val g = Color.green(rgbColor)
        val b = Color.blue(rgbColor)
        val shader = RadialGradient(
            0f,
            0f,
            1f,
            intArrayOf(
                Color.argb(255, r, g, b),
                Color.argb(255, r, g, b),
                Color.argb(215, r, g, b),
                Color.argb(108, r, g, b),
                Color.argb(28, r, g, b),
                Color.argb(0, r, g, b)
            ),
            floatArrayOf(0f, OVAL_SOLID_CORE_STOP, 0.88f, 0.94f, 0.98f, 1f),
            Shader.TileMode.CLAMP
        )
        val matrix = Matrix()
        val rx = (ovalRect.width() * 0.5f).coerceAtLeast(1f)
        val ry = (ovalRect.height() * 0.5f).coerceAtLeast(1f)
        matrix.postScale(rx, ry)
        if (abs(rollAngleDeg) >= 1.5f) {
            matrix.postRotate(rollAngleDeg.coerceIn(-45f, 45f))
        }
        matrix.postTranslate(ovalRect.centerX(), ovalRect.centerY())
        shader.setLocalMatrix(matrix)
        return shader
    }

    /**
     * Draws a complete uniform hazy brownish-gray oval mask with smooth feathered edges onto [canvas].
     * Shared identically by both [BlurRenderer] (photos/video/capture) and `ScreenShieldService`.
     */
    fun drawUniformHazyOval(
        canvas: Canvas,
        ovalRect: RectF,
        rollAngleDeg: Float,
        rgbColor: Int,
        paint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    ) {
        if (ovalRect.width() <= 2f || ovalRect.height() <= 2f) return
        val prevShader = paint.shader
        val prevMask = paint.maskFilter
        paint.maskFilter = null
        paint.style = Paint.Style.FILL
        // Keep shader axis-aligned in ovalRect space; canvas.rotate handles both shape and shader together.
        paint.shader = createSoftUniformOvalShader(ovalRect, 0f, rgbColor)
        if (abs(rollAngleDeg) >= 1.5f) {
            canvas.save()
            canvas.rotate(rollAngleDeg.coerceIn(-45f, 45f), ovalRect.centerX(), ovalRect.centerY())
            canvas.drawOval(ovalRect, paint)
            canvas.restore()
        } else {
            canvas.drawOval(ovalRect, paint)
        }
        paint.shader = prevShader
        paint.maskFilter = prevMask
    }

    /**
     * Generates a true natural-color progressive pyramid Gaussian-blurred patch from [source].
     * Preserved for compatibility with existing callers/tests.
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
        style: BlurStyle,
        intensity: Float,
        grayscale: Boolean,
        renderMode: BlurRenderMode,
        isMergedGroup: Boolean,
        rollAngleDeg: Float = 0f
    ) {
        val left = rect.left.roundToInt().coerceIn(0, (source.width - 1).coerceAtLeast(0))
        val top = rect.top.roundToInt().coerceIn(0, (source.height - 1).coerceAtLeast(0))
        val safeW = rect.width().roundToInt().coerceAtLeast(2).coerceAtMost(source.width - left)
        val safeH = rect.height().roundToInt().coerceAtLeast(2).coerceAtMost(source.height - top)
        if (safeW <= 1 || safeH <= 1) return

        // Reference uniform hazy brownish-gray occlusion for GAUSSIAN / FROSTED_SOLID:
        // zero facial features bleeding through, zero bands/lines/shadows, soft feathered edges.
        if (style == BlurStyle.GAUSSIAN || style == BlurStyle.FROSTED_SOLID) {
            val rgbColor = computeUniformBrownGrayColor(
                source = source,
                left = left,
                top = top,
                safeW = safeW,
                safeH = safeH,
                grayscale = grayscale
            )
            if (renderMode == BlurRenderMode.MEDIATOR_CONTOUR && !isMergedGroup) {
                val ovalRect = computeForeheadToChinOvalRect(
                    faceRect = rect,
                    maxWidth = source.width.toFloat(),
                    maxHeight = source.height.toFloat()
                )
                drawUniformHazyOval(canvas, ovalRect, rollAngleDeg, rgbColor)
            } else {
                drawUniformSoftBox(canvas, source, rect, rgbColor, rollAngleDeg, isMergedGroup)
            }
            return
        }

        // Explicit user-selected alternative styles (PIXELATE / SOLID_GRAY / SOLID_BLACK).
        val padFactor = if (isMergedGroup) 0.14f else 0.08f
        val padX = rect.width() * padFactor
        val padY = rect.height() * padFactor
        val expanded = RectF(
            (rect.left - padX).coerceIn(0f, source.width.toFloat()),
            (rect.top - padY).coerceIn(0f, source.height.toFloat()),
            (rect.right + padX).coerceIn(0f, source.width.toFloat()),
            (rect.bottom + padY).coerceIn(0f, source.height.toFloat())
        )
        val eLeft = expanded.left.roundToInt().coerceIn(0, (source.width - 1).coerceAtLeast(0))
        val eTop = expanded.top.roundToInt().coerceIn(0, (source.height - 1).coerceAtLeast(0))
        val eW = expanded.width().roundToInt().coerceAtLeast(2).coerceAtMost(source.width - eLeft)
        val eH = expanded.height().roundToInt().coerceAtLeast(2).coerceAtMost(source.height - eTop)
        if (eW <= 1 || eH <= 1) return

        val patch = when (style) {
            BlurStyle.PIXELATE -> {
                val block = (8f + intensity * 16f).roundToInt().coerceIn(8, 26)
                val crop = Bitmap.createBitmap(source, eLeft, eTop, eW, eH)
                val small = Bitmap.createScaledBitmap(crop, max(2, eW / block), max(2, eH / block), false)
                val pixelated = Bitmap.createScaledBitmap(small, eW, eH, false)
                if (crop !== source && !crop.isRecycled) crop.recycle()
                if (small !== pixelated && !small.isRecycled) small.recycle()
                pixelated
            }
            else -> {
                val bmp = Bitmap.createBitmap(eW, eH, Bitmap.Config.ARGB_8888)
                val c = Canvas(bmp)
                c.drawColor(if (style == BlurStyle.SOLID_BLACK) Color.rgb(12, 12, 14) else Color.rgb(104, 112, 118))
                bmp
            }
        }

        val masked = Bitmap.createBitmap(eW, eH, Bitmap.Config.ARGB_8888)
        val mc = Canvas(masked)
        val drawPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        if (grayscale) {
            val cm = ColorMatrix().apply { setSaturation(0f) }
            drawPaint.colorFilter = ColorMatrixColorFilter(cm)
        }
        mc.drawBitmap(patch, 0f, 0f, drawPaint)

        val alphaMaskBitmap = Bitmap.createBitmap(eW, eH, Bitmap.Config.ARGB_8888)
        val ac = Canvas(alphaMaskBitmap)
        val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            setStyle(Paint.Style.FILL)
        }
        val featherRadius = (min(eW, eH) * 0.12f).coerceIn(4f, 40f)
        runCatching {
            maskPaint.maskFilter = BlurMaskFilter(featherRadius, BlurMaskFilter.Blur.NORMAL)
        }
        val inset = featherRadius * 0.55f
        val shapeRect = RectF(inset, inset, eW - inset, eH - inset)
        val applyTilt = !isMergedGroup && abs(rollAngleDeg) >= 1.5f
        if (applyTilt) {
            ac.save()
            ac.rotate(rollAngleDeg.coerceIn(-45f, 45f), shapeRect.centerX(), shapeRect.centerY())
        }
        if (renderMode == BlurRenderMode.MEDIATOR_CONTOUR && !isMergedGroup) {
            ac.drawOval(shapeRect, maskPaint)
        } else {
            val corner = (min(shapeRect.width(), shapeRect.height()) * 0.14f).coerceIn(6f, 36f)
            ac.drawRoundRect(shapeRect, corner, corner, maskPaint)
        }
        if (applyTilt) {
            ac.restore()
        }

        val dstInPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        }
        mc.drawBitmap(alphaMaskBitmap, 0f, 0f, dstInPaint)
        canvas.drawBitmap(
            masked,
            Rect(0, 0, eW, eH),
            RectF(eLeft.toFloat(), eTop.toFloat(), (eLeft + eW).toFloat(), (eTop + eH).toFloat()),
            null
        )

        if (!patch.isRecycled) patch.recycle()
        if (!alphaMaskBitmap.isRecycled) alphaMaskBitmap.recycle()
        if (!masked.isRecycled) masked.recycle()
    }

    private fun drawUniformSoftBox(
        canvas: Canvas,
        source: Bitmap,
        rect: RectF,
        rgbColor: Int,
        rollAngleDeg: Float,
        isMergedGroup: Boolean
    ) {
        val padFactor = if (isMergedGroup) 0.14f else 0.12f
        val padX = rect.width() * padFactor
        val padY = rect.height() * padFactor
        val expanded = RectF(
            (rect.left - padX).coerceIn(0f, source.width.toFloat()),
            (rect.top - padY).coerceIn(0f, source.height.toFloat()),
            (rect.right + padX).coerceIn(0f, source.width.toFloat()),
            (rect.bottom + padY).coerceIn(0f, source.height.toFloat())
        )
        val eW = expanded.width().roundToInt().coerceAtLeast(2)
        val eH = expanded.height().roundToInt().coerceAtLeast(2)
        val eLeft = expanded.left.roundToInt().coerceIn(0, (source.width - 1).coerceAtLeast(0))
        val eTop = expanded.top.roundToInt().coerceIn(0, (source.height - 1).coerceAtLeast(0))
        val safeW = eW.coerceAtMost(source.width - eLeft)
        val safeH = eH.coerceAtMost(source.height - eTop)
        if (safeW <= 1 || safeH <= 1) return

        val boxBitmap = Bitmap.createBitmap(safeW, safeH, Bitmap.Config.ARGB_8888)
        val bc = Canvas(boxBitmap)
        val featherPx = (min(safeW, safeH) * 0.10f).coerceIn(4f, 32f)
        val inset = featherPx * 0.85f
        val innerRect = RectF(inset, inset, safeW - inset, safeH - inset)
        val corner = (min(innerRect.width(), innerRect.height()) * 0.22f).coerceIn(8f, 44f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(255, Color.red(rgbColor), Color.green(rgbColor), Color.blue(rgbColor))
            setStyle(Paint.Style.FILL)
            runCatching { maskFilter = BlurMaskFilter(featherPx, BlurMaskFilter.Blur.NORMAL) }
        }
        val applyTilt = !isMergedGroup && abs(rollAngleDeg) >= 1.5f
        if (applyTilt) {
            bc.save()
            bc.rotate(rollAngleDeg.coerceIn(-45f, 45f), innerRect.centerX(), innerRect.centerY())
        }
        bc.drawRoundRect(innerRect, corner, corner, paint)
        if (applyTilt) {
            bc.restore()
        }
        canvas.drawBitmap(
            boxBitmap,
            Rect(0, 0, safeW, safeH),
            RectF(eLeft.toFloat(), eTop.toFloat(), (eLeft + safeW).toFloat(), (eTop + safeH).toFloat()),
            null
        )
        if (!boxBitmap.isRecycled) boxBitmap.recycle()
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
