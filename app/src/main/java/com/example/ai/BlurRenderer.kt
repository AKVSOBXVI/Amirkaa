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

    private const val SHIELD_SILVER_R = 166f
    private const val SHIELD_SILVER_G = 170f
    private const val SHIELD_SILVER_B = 176f
    private const val SHIELD_GRADIENT_TOP_LUMA_BOOST = 22f
    private const val SHIELD_GRADIENT_BOTTOM_LUMA_DROP = 26f

    const val SHIELD_SIDE_EXPAND_RATIO = 0.22f
    const val SHIELD_TOP_HAIR_EXPAND_RATIO = 0.36f
    const val SHIELD_BOTTOM_CHIN_EXPAND_RATIO = 0.16f
    const val SHIELD_MIN_VERTICAL_RATIO = 1.24f
    const val SHIELD_CORNER_RADIUS_RATIO = 0.26f
    const val SHIELD_FEATHER_RADIUS_RATIO = 0.18f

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
        renderMode: BlurRenderMode = BlurRenderMode.MEDIATOR_CONTOUR,
        showSmartLockChrome: Boolean = true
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
                contour = group.contour,
                style = style,
                intensity = effectiveIntensity,
                grayscale = grayscale,
                renderMode = renderMode,
                isMergedGroup = group.isMergedGroup,
                rollAngleDeg = group.rollAngleDeg,
                yawAngleDeg = group.yawAngleDeg,
                isSmartLocked = group.isSmartLocked,
                excludeBeard = group.excludeBeard,
                isFullBody = group.isFullBody || group.isOverrideLingerieBody,
                isFeaturesOnly = group.isFeaturesOnly && !group.isMergedGroup && !group.isFullBody && !group.isOverrideLingerieBody,
                showSmartLockChrome = showSmartLockChrome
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
                    // Gently harmonize warm earthy brownish-gray tone with the scene's clamped mean so both
                    // Shield Mode and Media Mode blend naturally without flat solid plastic fills.
                    val meanR = (sumR / count).coerceIn(92f, 162f)
                    val meanG = (sumG / count).coerceIn(84f, 148f)
                    val meanB = (sumB / count).coerceIn(76f, 138f)
                    rOut = BASE_HAZE_R * 0.68f + meanR * 0.32f
                    gOut = BASE_HAZE_G * 0.68f + meanG * 0.32f
                    bOut = BASE_HAZE_B * 0.68f + meanB * 0.32f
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
     * Samples surrounding skin-tone pixels around the face perimeter (forehead, cheeks, temples)
     * while rejecting very dark hair/eye/shadow outliers, then blends the live sampled skin tone
     * with the warm hazy brownish-gray occlusion base so Media Mode stays natural and completely uniform.
     */
    fun computeSkinToneHazeColor(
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

        if (source != null && !source.isRecycled && safeW >= 6 && safeH >= 6) {
            val cl = left.coerceIn(0, (source.width - 1).coerceAtLeast(0))
            val ct = top.coerceIn(0, (source.height - 1).coerceAtLeast(0))
            val cw = safeW.coerceAtMost(source.width - cl)
            val ch = safeH.coerceAtMost(source.height - ct)
            if (cw >= 6 && ch >= 6) {
                val rSamples = FloatArray(25)
                val gSamples = FloatArray(25)
                val bSamples = FloatArray(25)
                var sampleCount = 0

                // Collect surrounding cheek/temple ring and forehead band, skipping central dark eye/mouth core.
                val ys = intArrayOf(
                    ct + (ch * 0.14f).roundToInt(),
                    ct + (ch * 0.22f).roundToInt(),
                    ct + (ch * 0.44f).roundToInt(),
                    ct + (ch * 0.56f).roundToInt(),
                    ct + (ch * 0.68f).roundToInt()
                )
                val xs = intArrayOf(
                    cl + (cw * 0.12f).roundToInt(),
                    cl + (cw * 0.24f).roundToInt(),
                    cl + (cw * 0.50f).roundToInt(),
                    cl + (cw * 0.76f).roundToInt(),
                    cl + (cw * 0.88f).roundToInt()
                )
                for (yi in ys.indices) {
                    val y = ys[yi].coerceIn(0, source.height - 1)
                    for (xi in xs.indices) {
                        // Skip central mouth/nose/eye interior when below forehead band.
                        if (yi >= 2 && xi == 2) continue
                        val x = xs[xi].coerceIn(0, source.width - 1)
                        val px = source.getPixel(x, y)
                        val r = Color.red(px).toFloat()
                        val g = Color.green(px).toFloat()
                        val b = Color.blue(px).toFloat()
                        val luma = 0.299f * r + 0.587f * g + 0.114f * b
                        // Reject very dark hair/hat shadows and blown highlights so median locks onto true skin tone.
                        if (luma in 56f..238f && sampleCount < rSamples.size) {
                            rSamples[sampleCount] = r
                            gSamples[sampleCount] = g
                            bSamples[sampleCount] = b
                            sampleCount++
                        }
                    }
                }
                if (sampleCount > 0) {
                    val skinR = computeMedian(rSamples, sampleCount).coerceIn(88f, 152f)
                    val skinG = computeMedian(gSamples, sampleCount).coerceIn(76f, 138f)
                    val skinB = computeMedian(bSamples, sampleCount).coerceIn(68f, 128f)
                    // Blend surrounding median skin tone + subtle ambient lighting shadow depth with warm earthy base.
                    val avgSkinLuma = 0.299f * skinR + 0.587f * skinG + 0.114f * skinB
                    val shadowTint = if (avgSkinLuma < 118f) 0.94f else 1.0f
                    rOut = (skinR * 0.48f + BASE_HAZE_R * 0.52f) * shadowTint
                    gOut = (skinG * 0.48f + BASE_HAZE_G * 0.52f) * shadowTint
                    bOut = (skinB * 0.48f + BASE_HAZE_B * 0.52f) * shadowTint
                    // Preserve warm earthy harmony (r >= g >= b).
                    if (gOut > rOut) gOut = rOut
                    if (bOut > gOut) bOut = gOut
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

    private const val DARK_SHIELD_HAZE_R = 78f
    private const val DARK_SHIELD_HAZE_G = 70f
    private const val DARK_SHIELD_HAZE_B = 64f
    private const val DARK_SHIELD_TINT_STRENGTH = 0.72f
    private const val DARK_SHIELD_LUMA_MULT = 0.80f

    /**
     * Computes a darker, higher-tint-strength organic mask tone for **Shield Mode (swapped)**,
     * sampling surrounding skin tone via median while lowering luminance for clearer coverage.
     */
    fun computeDarkShieldSkinToneColor(
        source: Bitmap?,
        left: Int,
        top: Int,
        safeW: Int,
        safeH: Int,
        grayscale: Boolean = false
    ): Int {
        val base = computeSkinToneHazeColor(source, left, top, safeW, safeH, grayscale)
        val sr = Color.red(base).toFloat()
        val sg = Color.green(base).toFloat()
        val sb = Color.blue(base).toFloat()
        var rOut = (sr * (1f - DARK_SHIELD_TINT_STRENGTH) + DARK_SHIELD_HAZE_R * DARK_SHIELD_TINT_STRENGTH) * DARK_SHIELD_LUMA_MULT
        var gOut = (sg * (1f - DARK_SHIELD_TINT_STRENGTH) + DARK_SHIELD_HAZE_G * DARK_SHIELD_TINT_STRENGTH) * DARK_SHIELD_LUMA_MULT
        var bOut = (sb * (1f - DARK_SHIELD_TINT_STRENGTH) + DARK_SHIELD_HAZE_B * DARK_SHIELD_TINT_STRENGTH) * DARK_SHIELD_LUMA_MULT
        if (gOut > rOut) gOut = rOut
        if (bOut > gOut) bOut = gOut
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

    private fun computeMedian(values: FloatArray, count: Int): Float {
        if (count <= 0) return 0f
        if (count == 1) return values[0]
        val copy = values.copyOf(count)
        copy.sort()
        val mid = count / 2
        return if (count % 2 == 1) copy[mid] else (copy[mid - 1] + copy[mid]) * 0.5f
    }

    /**
     * Computes a cool silver-gray hazy tone for Shield Mode rounded-rectangle overlays,
     * softly harmonized with the scene's clamped mean without flattening blurred detail.
     */
    fun computeShieldSilverGrayColor(
        source: Bitmap?,
        left: Int,
        top: Int,
        safeW: Int,
        safeH: Int,
        grayscale: Boolean = false
    ): Int {
        var rOut = SHIELD_SILVER_R
        var gOut = SHIELD_SILVER_G
        var bOut = SHIELD_SILVER_B
        if (source != null && !source.isRecycled && safeW >= 4 && safeH >= 4) {
            val baseSample = computeUniformBrownGrayColor(source, left, top, safeW, safeH, grayscale)
            val mLuma = (0.299f * Color.red(baseSample) + 0.587f * Color.green(baseSample) + 0.114f * Color.blue(baseSample))
                .coerceIn(112f, 204f)
            rOut = SHIELD_SILVER_R * 0.72f + mLuma * 0.28f
            gOut = SHIELD_SILVER_G * 0.72f + mLuma * 0.28f
            bOut = SHIELD_SILVER_B * 0.72f + (mLuma + 4f).coerceAtMost(212f) * 0.28f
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
     * Computes exact forehead-to-chin oval bounds for a single face while excluding hair,
     * background, and (when [excludeBeard] is true) the lower beard region below the jawline.
     */
    fun computeForeheadToChinOvalRect(
        faceRect: RectF,
        maxWidth: Float,
        maxHeight: Float,
        excludeBeard: Boolean = false
    ): RectF {
        val fw = faceRect.width()
        val fh = faceRect.height()
        val bottomExpand = if (excludeBeard) -0.05f else OVAL_BOTTOM_CHIN_EXPAND_RATIO
        val l = (faceRect.left - fw * OVAL_SIDE_EXPAND_RATIO).coerceIn(0f, maxWidth)
        val t = (faceRect.top - fh * OVAL_TOP_FOREHEAD_EXPAND_RATIO).coerceIn(0f, maxHeight)
        val r = (faceRect.right + fw * OVAL_SIDE_EXPAND_RATIO).coerceIn(l, maxWidth)
        val b = (faceRect.bottom + fh * bottomExpand).coerceIn(t + 2f, maxHeight)
        return RectF(l, t, r, b)
    }

    /**
     * Computes a tight feathered oval strictly wrapping **facial features only**
     * (eyebrows, eyes, nose, and mouth) WITHOUT expanding up onto the forehead, hair,
     * ears, or down onto the chin.
     */
    fun computeFeaturesOnlyOvalRect(
        featuresRect: RectF,
        maxWidth: Float,
        maxHeight: Float
    ): RectF {
        val fw = featuresRect.width()
        val fh = featuresRect.height()
        val padX = fw * FEATURES_ONLY_SIDE_EXPAND_RATIO
        val padY = fh * FEATURES_ONLY_VERTICAL_EXPAND_RATIO
        val l = (featuresRect.left - padX).coerceIn(0f, maxWidth)
        val t = (featuresRect.top - padY).coerceIn(0f, maxHeight)
        val r = (featuresRect.right + padX).coerceIn(l + 2f, maxWidth)
        val b = (featuresRect.bottom + padY).coerceIn(t + 2f, maxHeight)
        return RectF(l, t, r, b)
    }

    const val FEATURES_ONLY_SIDE_EXPAND_RATIO = 0.04f
    const val FEATURES_ONLY_VERTICAL_EXPAND_RATIO = 0.04f

    /**
     * Computes a soft **vertical** rounded-rectangle Shield Mode box covering the FULL face
     * PLUS scalp hair above the forehead and side hair/ears while clamping to frame bounds.
     * Gently enforces a vertical portrait aspect ratio (`height >= width * 1.24`) on single
     * targets so even wide/close-up faces receive a clean vertical rounded rectangle.
     */
    fun computeShieldFaceAndHairBox(
        faceRect: RectF,
        maxWidth: Float,
        maxHeight: Float,
        isMergedGroup: Boolean = false
    ): RectF {
        val fw = faceRect.width()
        val fh = faceRect.height()
        val sidePad = fw * if (isMergedGroup) 0.24f else SHIELD_SIDE_EXPAND_RATIO
        val topPad = fh * if (isMergedGroup) 0.38f else SHIELD_TOP_HAIR_EXPAND_RATIO
        val bottomPad = fh * if (isMergedGroup) 0.20f else SHIELD_BOTTOM_CHIN_EXPAND_RATIO
        val l = (faceRect.left - sidePad).coerceIn(0f, maxWidth)
        var t = (faceRect.top - topPad).coerceIn(0f, maxHeight)
        val r = (faceRect.right + sidePad).coerceIn(l + 2f, maxWidth)
        var b = (faceRect.bottom + bottomPad).coerceIn(t + 2f, maxHeight)

        if (!isMergedGroup) {
            val boxW = r - l
            val boxH = b - t
            val minVerticalH = boxW * SHIELD_MIN_VERTICAL_RATIO
            if (boxH < minVerticalH) {
                val extra = minVerticalH - boxH
                t = (t - extra * 0.42f).coerceIn(0f, maxHeight)
                b = (b + extra * 0.58f).coerceIn(t + 2f, maxHeight)
            }
        }
        return RectF(l, t, r, b)
    }

    /**
     * Computes a wide, soft graduated full-body Shield Mode blur region covering head-to-toe
     * body bounds cleanly without clipping or excessive face-style top expansion.
     */
    fun computeShieldFullBodyBox(
        bodyRect: RectF,
        maxWidth: Float,
        maxHeight: Float
    ): RectF {
        val bw = bodyRect.width()
        val bh = bodyRect.height()
        val sidePad = bw * FULL_BODY_SIDE_EXPAND_RATIO
        val topPad = bh * FULL_BODY_TOP_EXPAND_RATIO
        val bottomPad = bh * FULL_BODY_BOTTOM_EXPAND_RATIO
        val l = (bodyRect.left - sidePad).coerceIn(0f, maxWidth)
        val t = (bodyRect.top - topPad).coerceIn(0f, maxHeight)
        val r = (bodyRect.right + sidePad).coerceIn(l + 2f, maxWidth)
        val b = (bodyRect.bottom + bottomPad).coerceIn(t + 2f, maxHeight)
        return RectF(l, t, r, b)
    }

    const val FULL_BODY_SIDE_EXPAND_RATIO = 0.08f
    const val FULL_BODY_TOP_EXPAND_RATIO = 0.06f
    const val FULL_BODY_BOTTOM_EXPAND_RATIO = 0.04f

    /**
     * Computes an explicit affine transformation [Matrix] mapping unit-circle mask space
     * to exact pixel-space face position `(cx, cy)`, size `(rx, ry)`, yaw foreshortening,
     * and roll tilt so Media Mode masks follow every face motion without slipping or freezing.
     */
    fun buildFaceAffineMatrix(
        ovalRect: RectF,
        rollAngleDeg: Float,
        yawAngleDeg: Float = 0f
    ): Matrix {
        val safeYaw = if (yawAngleDeg.isFinite()) yawAngleDeg.coerceIn(-60f, 60f) else 0f
        val yawScaleX = kotlin.math.cos(Math.toRadians(safeYaw.toDouble())).toFloat().coerceIn(0.78f, 1.0f)
        val rx = (ovalRect.width() * 0.5f * yawScaleX).coerceAtLeast(1f)
        val ry = (ovalRect.height() * 0.5f).coerceAtLeast(1f)
        val matrix = Matrix()
        matrix.postScale(rx, ry)
        if (rollAngleDeg.isFinite() && abs(rollAngleDeg) >= 0.8f) {
            matrix.postRotate(rollAngleDeg.coerceIn(-45f, 45f))
        }
        matrix.postTranslate(ovalRect.centerX(), ovalRect.centerY())
        return matrix
    }

    /**
     * Builds a smooth feathered unit-circle [RadialGradient] transformed via [buildFaceAffineMatrix]
     * to cover [ovalRect] seamlessly with zero lines, halos, or isolated nose spots:
     * - Inner core (`0.00..0.82`): 100% opaque uniform earthy/skin-toned haze (at intensity >= 0.70).
     * - Outer band (`0.82..1.00`): silky smooth radial feather fading to transparent.
     */
    fun createSoftUniformOvalShader(
        ovalRect: RectF,
        rollAngleDeg: Float,
        rgbColor: Int,
        yawAngleDeg: Float = 0f,
        intensity: Float = 1.0f
    ): Shader {
        val r = Color.red(rgbColor)
        val g = Color.green(rgbColor)
        val b = Color.blue(rgbColor)
        val alphaScale = if (intensity >= 0.70f) 1.0f else (0.76f + (intensity.coerceIn(0.25f, 0.70f) - 0.25f) / 0.45f * 0.24f)
        val aCore = (255f * alphaScale).roundToInt().coerceIn(180, 255)
        val shader = RadialGradient(
            0f,
            0f,
            1f,
            intArrayOf(
                Color.argb(aCore, r, g, b),
                Color.argb(aCore, r, g, b),
                Color.argb((215f * alphaScale).roundToInt(), r, g, b),
                Color.argb((108f * alphaScale).roundToInt(), r, g, b),
                Color.argb((28f * alphaScale).roundToInt(), r, g, b),
                Color.argb(0, r, g, b)
            ),
            floatArrayOf(0f, OVAL_SOLID_CORE_STOP, 0.88f, 0.94f, 0.98f, 1f),
            Shader.TileMode.CLAMP
        )
        shader.setLocalMatrix(buildFaceAffineMatrix(ovalRect, rollAngleDeg, yawAngleDeg))
        return shader
    }

    /**
     * Draws a complete uniform hazy brownish-gray oval mask with smooth feathered edges onto [canvas].
     * Shared identically by [BlurRenderer] (photos/video/capture), `LiveVideoMaskOverlayView`, and `ScreenShieldService`.
     */
    fun drawUniformHazyOval(
        canvas: Canvas,
        ovalRect: RectF,
        rollAngleDeg: Float,
        rgbColor: Int,
        paint: Paint = Paint(Paint.ANTI_ALIAS_FLAG),
        yawAngleDeg: Float = 0f,
        intensity: Float = 1.0f
    ) {
        if (ovalRect.width() <= 2f || ovalRect.height() <= 2f) return
        val prevShader = paint.shader
        val prevMask = paint.maskFilter
        val safeYaw = if (yawAngleDeg.isFinite()) yawAngleDeg.coerceIn(-60f, 60f) else 0f
        val yawScaleX = kotlin.math.cos(Math.toRadians(safeYaw.toDouble())).toFloat().coerceIn(0.78f, 1.0f)
        paint.maskFilter = null
        paint.style = Paint.Style.FILL
        // Keep shader axis-aligned in ovalRect space; canvas transform handles both shape & gradient symmetrically.
        paint.shader = createSoftUniformOvalShader(ovalRect, 0f, rgbColor, 0f, intensity = intensity)
        val applyTilt = abs(rollAngleDeg) >= 0.8f
        val applyYaw = yawScaleX < 0.995f
        if (applyTilt || applyYaw) {
            canvas.save()
            if (applyTilt) {
                canvas.rotate(rollAngleDeg.coerceIn(-45f, 45f), ovalRect.centerX(), ovalRect.centerY())
            }
            if (applyYaw) {
                canvas.scale(yawScaleX, 1f, ovalRect.centerX(), ovalRect.centerY())
            }
            canvas.drawOval(ovalRect, paint)
            canvas.restore()
        } else {
            canvas.drawOval(ovalRect, paint)
        }
        paint.shader = prevShader
        paint.maskFilter = prevMask
    }

    /**
     * Generates a **true strong Gaussian-blurred patch** directly from [source] that completely
     * hides internal details while **preserving the original image's colors and gradients**
     * (reds, oranges, grays, skin tones — zero flat gray color override).
     * Combines progressive downsampling with a 3-pass separable Gaussian/box convolution kernel
     * over the compact intermediate buffer so gradients stay silky smooth with zero blockiness.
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
            val clampedIntensity = intensity.coerceIn(0.25f, 1.0f)
            // Compact working grid (~18..42px) keeps color gradients rich while obliterating fine features.
            val workW = max(12, min(42, (cw.toFloat() / (cw.toFloat() / 28f).coerceAtLeast(1f)).roundToInt()))
            val workH = max(12, min(48, (ch.toFloat() / (max(cw, ch).toFloat() / 32f).coerceAtLeast(1f)).roundToInt()))
            val compact = Bitmap.createScaledBitmap(crop, workW, workH, true)

            // Apply true 3-pass separable box blur (= Gaussian approximation) uniformly across the ENTIRE patch
            // so blur strength is equal in the center and inner edges (zero radial blur gradient), preserving colors.
            val radius = (3f + clampedIntensity * (min(workW, workH) * 0.28f)).roundToInt().coerceIn(3, 12)
            val pixels = IntArray(workW * workH)
            compact.getPixels(pixels, 0, workW, 0, 0, workW, workH)
            applySeparableGaussianApprox(pixels, workW, workH, radius, passes = 3)
            val gaussSmall = Bitmap.createBitmap(pixels, workW, workH, Bitmap.Config.ARGB_8888)

            // Smooth bilinear upscale back to exact patch dimensions (zero blocky steps).
            val midW = max(8, (cw * 0.25f).roundToInt())
            val midH = max(8, (ch * 0.25f).roundToInt())
            val mid = Bitmap.createScaledBitmap(gaussSmall, midW, midH, true)
            val blurred = Bitmap.createScaledBitmap(mid, cw, ch, true)

            if (crop !== source && crop !== compact && crop !== blurred && !crop.isRecycled) crop.recycle()
            if (compact !== gaussSmall && !compact.isRecycled) compact.recycle()
            if (gaussSmall !== mid && !gaussSmall.isRecycled) gaussSmall.recycle()
            if (mid !== blurred && !mid.isRecycled) mid.recycle()
            blurred
        }.getOrNull()
    }

    /**
     * Multi-pass clamped-edge separable horizontal + vertical box filter converging cleanly to a
     * true Gaussian kernel while preserving full RGB color gradients (reds, oranges, grays, etc.).
     */
    internal fun applySeparableGaussianApprox(
        pixels: IntArray,
        width: Int,
        height: Int,
        radius: Int,
        passes: Int = 3
    ) {
        if (width < 2 || height < 2 || radius <= 0 || pixels.size < width * height) return
        val temp = IntArray(width * height)
        val rSafe = radius.coerceAtMost(max(width, height))
        repeat(passes.coerceIn(1, 5)) {
            // Horizontal pass: pixels -> temp
            for (y in 0 until height) {
                val rowOff = y * width
                for (x in 0 until width) {
                    var sr = 0
                    var sg = 0
                    var sb = 0
                    var sa = 0
                    var count = 0
                    val x0 = (x - rSafe).coerceAtLeast(0)
                    val x1 = (x + rSafe).coerceAtMost(width - 1)
                    for (kx in x0..x1) {
                        val px = pixels[rowOff + kx]
                        sa += (px ushr 24) and 0xFF
                        sr += (px ushr 16) and 0xFF
                        sg += (px ushr 8) and 0xFF
                        sb += px and 0xFF
                        count++
                    }
                    temp[rowOff + x] = Color.argb(sa / count, sr / count, sg / count, sb / count)
                }
            }
            // Vertical pass: temp -> pixels
            for (y in 0 until height) {
                val y0 = (y - rSafe).coerceAtLeast(0)
                val y1 = (y + rSafe).coerceAtMost(height - 1)
                val rowOff = y * width
                for (x in 0 until width) {
                    var sr = 0
                    var sg = 0
                    var sb = 0
                    var sa = 0
                    var count = 0
                    for (ky in y0..y1) {
                        val px = temp[ky * width + x]
                        sa += (px ushr 24) and 0xFF
                        sr += (px ushr 16) and 0xFF
                        sg += (px ushr 8) and 0xFF
                        sb += px and 0xFF
                        count++
                    }
                    pixels[rowOff + x] = Color.argb(sa / count, sr / count, sg / count, sb / count)
                }
            }
        }
    }

    /**
     * Computes the vertical neutral gradient gray trio `(topColor, midColor, bottomColor)` kept
     * strictly for fallback compatibility (no longer drawn as an opaque veil over Shield Gaussian blur).
     */
    fun computeShieldGradientGrayColors(baseGray: Int): Triple<Int, Int, Int> {
        val br = Color.red(baseGray).toFloat()
        val bg = Color.green(baseGray).toFloat()
        val bb = Color.blue(baseGray).toFloat()
        val luma = 0.299f * br + 0.587f * bg + 0.114f * bb
        val midR = (luma * 0.86f + br * 0.14f).coerceIn(120f, 194f)
        val midG = (luma * 0.88f + bg * 0.12f).coerceIn(122f, 196f)
        val midB = (luma * 0.84f + bb * 0.16f + 3f).coerceIn(126f, 202f)

        val topColor = Color.rgb(
            (midR + SHIELD_GRADIENT_TOP_LUMA_BOOST).roundToInt().coerceIn(0, 255),
            (midG + SHIELD_GRADIENT_TOP_LUMA_BOOST).roundToInt().coerceIn(0, 255),
            (midB + SHIELD_GRADIENT_TOP_LUMA_BOOST + 2f).roundToInt().coerceIn(0, 255)
        )
        val midColor = Color.rgb(
            midR.roundToInt().coerceIn(0, 255),
            midG.roundToInt().coerceIn(0, 255),
            midB.roundToInt().coerceIn(0, 255)
        )
        val bottomColor = Color.rgb(
            (midR - SHIELD_GRADIENT_BOTTOM_LUMA_DROP).roundToInt().coerceIn(0, 255),
            (midG - SHIELD_GRADIENT_BOTTOM_LUMA_DROP).roundToInt().coerceIn(0, 255),
            (midB - SHIELD_GRADIENT_BOTTOM_LUMA_DROP + 2f).roundToInt().coerceIn(0, 255)
        )
        return Triple(topColor, midColor, bottomColor)
    }

    /**
     * Creates a **color-preserving strong Gaussian blurred patch** for **Shield Mode (`SHIELD_BOX`)**
     * & Smart Lock: preserves the original image's exact colors and gradients (reds, oranges, grays,
     * skin tones) with **zero fixed gray color veil**, while completely hiding internal details.
     */
    fun createNaturalHazyBoxPatch(
        source: Bitmap,
        left: Int,
        top: Int,
        safeW: Int,
        safeH: Int,
        intensity: Float = 0.85f,
        grayscale: Boolean = false
    ): Bitmap? {
        val blurred = createNaturalGaussianPatch(source, left, top, safeW, safeH, intensity) ?: return null
        if (grayscale) {
            val c = Canvas(blurred)
            val cm = ColorMatrix().apply { setSaturation(0f) }
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { colorFilter = ColorMatrixColorFilter(cm) }
            val copy = blurred.copy(Bitmap.Config.ARGB_8888, false)
            c.drawBitmap(copy, 0f, 0f, paint)
            if (!copy.isRecycled) copy.recycle()
        }
        return blurred
    }

    /**
     * Draws subtle soft-green tracking corner L-brackets and a compact "قفل ذكي" badge around [rect].
     */
    fun drawSmartLockChrome(
        canvas: Canvas,
        rect: RectF,
        rollAngleDeg: Float = 0f,
        badgeText: String = "قفل ذكي"
    ) {
        if (rect.width() <= 16f || rect.height() <= 16f) return
        val cornerLen = (min(rect.width(), rect.height()) * 0.18f).coerceIn(10f, 28f)
        val strokeW = (min(rect.width(), rect.height()) * 0.022f).coerceIn(2.0f, 4.0f)
        val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokeW
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            // Subtle soft emerald green tracking corners matching the Smart Lock reference.
            color = Color.argb(200, 74, 222, 128)
        }

        val inset = strokeW * 0.5f
        val l = rect.left + inset
        val t = rect.top + inset
        val r = rect.right - inset
        val b = rect.bottom - inset

        val applyTilt = abs(rollAngleDeg) >= 0.8f
        if (applyTilt) {
            canvas.save()
            canvas.rotate(rollAngleDeg.coerceIn(-45f, 45f), rect.centerX(), rect.centerY())
        }

        val path = Path().apply {
            // Top-left
            moveTo(l, t + cornerLen); lineTo(l, t); lineTo(l + cornerLen, t)
            // Top-right
            moveTo(r - cornerLen, t); lineTo(r, t); lineTo(r, t + cornerLen)
            // Bottom-left
            moveTo(l, b - cornerLen); lineTo(l, b); lineTo(l + cornerLen, b)
            // Bottom-right
            moveTo(r - cornerLen, b); lineTo(r, b); lineTo(r, b - cornerLen)
        }
        canvas.drawPath(path, cornerPaint)

        // Small clean pill badge "قفل ذكي" with subtle green dot & hairline border positioned above top edge.
        val textSizePx = (min(rect.width(), rect.height()) * 0.13f).coerceIn(13f, 26f)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(245, 250, 250, 250)
            textSize = textSizePx
            isFakeBoldText = true
            textAlign = Paint.Align.CENTER
        }
        val textWidth = textPaint.measureText(badgeText)
        val dotRadius = (textSizePx * 0.20f).coerceIn(2.6f, 5.2f)
        val dotGap = dotRadius * 1.9f
        val padH = textSizePx * 0.65f
        val padV = textSizePx * 0.32f
        val pillW = textWidth + padH * 2f + dotRadius * 2f + dotGap
        val pillH = textSizePx + padV * 2f
        val pillLeft = (rect.centerX() - pillW * 0.5f).coerceIn(4f, (canvas.width - pillW - 4f).coerceAtLeast(4f))
        val desiredTop = rect.top - pillH - 6f
        val pillTop = if (desiredTop >= 4f) desiredTop else (rect.top + 6f).coerceAtMost((canvas.height - pillH - 4f).coerceAtLeast(4f))
        val pillRect = RectF(pillLeft, pillTop, pillLeft + pillW, pillTop + pillH)

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(215, 20, 24, 22)
        }
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.4f
            color = Color.argb(175, 74, 222, 128)
        }
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(230, 74, 222, 128)
        }
        val radius = pillH * 0.5f
        canvas.drawRoundRect(pillRect, radius, radius, bgPaint)
        canvas.drawRoundRect(pillRect, radius, radius, borderPaint)

        val dotCx = pillRect.right - padH - dotRadius
        canvas.drawCircle(dotCx, pillRect.centerY(), dotRadius, dotPaint)

        val fm = textPaint.fontMetrics
        val textBaseline = pillRect.centerY() - (fm.ascent + fm.descent) * 0.5f
        val textCx = pillRect.left + padH + textWidth * 0.5f
        canvas.drawText(badgeText, textCx, textBaseline, textPaint)

        if (applyTilt) {
            canvas.restore()
        }
    }

    /**
     * Builds a feathered rounded-rectangle natural hazy blur bitmap shared identically by
     * [BlurRenderer] (photos/video/capture) and `ScreenShieldService` (live overlay).
     */
    fun createNaturalFeatheredBoxBitmap(
        source: Bitmap,
        left: Int,
        top: Int,
        safeW: Int,
        safeH: Int,
        intensity: Float = 0.85f,
        grayscale: Boolean = false,
        rollAngleDeg: Float = 0f,
        isMergedGroup: Boolean = false
    ): Bitmap? {
        if (source.isRecycled || safeW <= 1 || safeH <= 1) return null
        val patch = createNaturalHazyBoxPatch(
            source = source,
            left = left,
            top = top,
            safeW = safeW,
            safeH = safeH,
            intensity = intensity,
            grayscale = grayscale
        ) ?: return null

        val masked = Bitmap.createBitmap(safeW, safeH, Bitmap.Config.ARGB_8888)
        val mc = Canvas(masked)
        mc.drawBitmap(patch, 0f, 0f, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))

        val alphaBmp = Bitmap.createBitmap(safeW, safeH, Bitmap.Config.ARGB_8888)
        val ac = Canvas(alphaBmp)
        val featherPx = (min(safeW, safeH) * SHIELD_FEATHER_RADIUS_RATIO).coerceIn(7f, 44f)
        val inset = featherPx * 0.85f
        val innerRect = RectF(inset, inset, safeW - inset, safeH - inset)
        val corner = (min(innerRect.width(), innerRect.height()) * SHIELD_CORNER_RADIUS_RATIO).coerceIn(14f, 54f)
        val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            setStyle(Paint.Style.FILL)
            runCatching { maskFilter = BlurMaskFilter(featherPx, BlurMaskFilter.Blur.NORMAL) }
        }
        val applyTilt = !isMergedGroup && abs(rollAngleDeg) >= 0.8f
        if (applyTilt) {
            ac.save()
            ac.rotate(rollAngleDeg.coerceIn(-45f, 45f), innerRect.centerX(), innerRect.centerY())
        }
        ac.drawRoundRect(innerRect, corner, corner, maskPaint)
        if (applyTilt) {
            ac.restore()
        }

        val dstIn = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        }
        mc.drawBitmap(alphaBmp, 0f, 0f, dstIn)

        if (!patch.isRecycled) patch.recycle()
        if (!alphaBmp.isRecycled) alphaBmp.recycle()
        return masked
    }

    private fun drawRegion(
        canvas: Canvas,
        source: Bitmap,
        rect: RectF,
        contour: List<PointF>,
        style: BlurStyle,
        intensity: Float,
        grayscale: Boolean,
        renderMode: BlurRenderMode,
        isMergedGroup: Boolean,
        rollAngleDeg: Float = 0f,
        yawAngleDeg: Float = 0f,
        isSmartLocked: Boolean = false,
        excludeBeard: Boolean = false,
        isFullBody: Boolean = false,
        isFeaturesOnly: Boolean = false,
        showSmartLockChrome: Boolean = true
    ) {
        val left = rect.left.roundToInt().coerceIn(0, (source.width - 1).coerceAtLeast(0))
        val top = rect.top.roundToInt().coerceIn(0, (source.height - 1).coerceAtLeast(0))
        val safeW = rect.width().roundToInt().coerceAtLeast(2).coerceAtMost(source.width - left)
        val safeH = rect.height().roundToInt().coerceAtLeast(2).coerceAtMost(source.height - top)
        if (safeW <= 1 || safeH <= 1) return

        // Locked style mapping (v1.16):
        // - Shield Mode (SHIELD_BOX / @shield_blur_overlay), Smart Lock, merged groups, or full-body override ->
        //   very dense soft-edged Gaussian blurred rounded square/rectangle; green corners + "قفل ذكي" badge controlled by showSmartLockChrome.
        // - Media Mode (MEDIATOR_CONTOUR / @media_face_mask) ->
        //   smooth feathered organic oval covering facial features ONLY, adapting to surrounding median skin tone & lighting.
        if ((style == BlurStyle.GAUSSIAN || style == BlurStyle.FROSTED_SOLID) &&
            (isSmartLocked || renderMode == BlurRenderMode.SHIELD_BOX || isMergedGroup || isFullBody)
        ) {
            val boxRect = drawNaturalHazySoftBox(
                canvas = canvas,
                source = source,
                rect = rect,
                intensity = intensity,
                grayscale = grayscale,
                rollAngleDeg = rollAngleDeg,
                isMergedGroup = isMergedGroup,
                isFullBody = isFullBody
            )
            if (showSmartLockChrome && (isSmartLocked || (renderMode == BlurRenderMode.SHIELD_BOX && !isMergedGroup)) && boxRect != null) {
                drawSmartLockChrome(canvas, boxRect, rollAngleDeg)
            }
            return
        }

        // Media Mode (MEDIATOR_CONTOUR / @media_face_mask) -> smooth feathered organic oval adapting to skin tone & lighting.
        if (style == BlurStyle.GAUSSIAN || style == BlurStyle.FROSTED_SOLID) {
            val skinHazeColor = computeSkinToneHazeColor(
                source = source,
                left = left,
                top = top,
                safeW = safeW,
                safeH = safeH,
                grayscale = grayscale
            )
            val ovalRect = if (isFeaturesOnly) {
                computeFeaturesOnlyOvalRect(
                    featuresRect = rect,
                    maxWidth = source.width.toFloat(),
                    maxHeight = source.height.toFloat()
                )
            } else {
                computeForeheadToChinOvalRect(
                    faceRect = rect,
                    maxWidth = source.width.toFloat(),
                    maxHeight = source.height.toFloat(),
                    excludeBeard = excludeBeard
                )
            }
            if (contour.size >= 3) {
                drawOrganicFeatheredContour(canvas, source, contour, ovalRect, skinHazeColor, rollAngleDeg, yawAngleDeg, intensity)
            } else {
                drawUniformHazyOval(canvas, ovalRect, rollAngleDeg, skinHazeColor, yawAngleDeg = yawAngleDeg, intensity = intensity)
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
        val applyTilt = !isMergedGroup && abs(rollAngleDeg) >= 0.8f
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

    private fun drawNaturalHazySoftBox(
        canvas: Canvas,
        source: Bitmap,
        rect: RectF,
        intensity: Float,
        grayscale: Boolean,
        rollAngleDeg: Float,
        isMergedGroup: Boolean,
        isFullBody: Boolean = false
    ): RectF? {
        val expanded = if (isFullBody) {
            computeShieldFullBodyBox(
                bodyRect = rect,
                maxWidth = source.width.toFloat(),
                maxHeight = source.height.toFloat()
            )
        } else {
            computeShieldFaceAndHairBox(
                faceRect = rect,
                maxWidth = source.width.toFloat(),
                maxHeight = source.height.toFloat(),
                isMergedGroup = isMergedGroup
            )
        }
        val eLeft = expanded.left.roundToInt().coerceIn(0, (source.width - 1).coerceAtLeast(0))
        val eTop = expanded.top.roundToInt().coerceIn(0, (source.height - 1).coerceAtLeast(0))
        val safeW = expanded.width().roundToInt().coerceAtLeast(2).coerceAtMost(source.width - eLeft)
        val safeH = expanded.height().roundToInt().coerceAtLeast(2).coerceAtMost(source.height - eTop)
        if (safeW <= 1 || safeH <= 1) return null

        val masked = createNaturalFeatheredBoxBitmap(
            source = source,
            left = eLeft,
            top = eTop,
            safeW = safeW,
            safeH = safeH,
            intensity = intensity,
            grayscale = grayscale,
            rollAngleDeg = rollAngleDeg,
            isMergedGroup = isMergedGroup
        ) ?: return null

        val featherPx = (min(safeW, safeH) * SHIELD_FEATHER_RADIUS_RATIO).coerceIn(7f, 44f)
        val inset = featherPx * 0.85f
        canvas.drawBitmap(
            masked,
            Rect(0, 0, safeW, safeH),
            RectF(eLeft.toFloat(), eTop.toFloat(), (eLeft + safeW).toFloat(), (eTop + safeH).toFloat()),
            null
        )
        if (!masked.isRecycled) masked.recycle()
        return RectF(eLeft + inset, eTop + inset, eLeft + safeW - inset, eTop + safeH - inset)
    }

    private fun drawOrganicFeatheredContour(
        canvas: Canvas,
        source: Bitmap,
        normContour: List<PointF>,
        clampOval: RectF,
        rgbColor: Int,
        rollAngleDeg: Float,
        yawAngleDeg: Float = 0f,
        intensity: Float = 1.0f
    ) {
        val w = source.width.toFloat()
        val h = source.height.toFloat()
        val pxPoints = normContour.mapNotNull { pt ->
            if (!pt.x.isFinite() || !pt.y.isFinite()) null
            else PointF(
                (pt.x * w).coerceIn(clampOval.left, clampOval.right),
                (pt.y * h).coerceIn(clampOval.top, clampOval.bottom)
            )
        }
        // Always anchor full forehead-to-chin feathered oval tilted with head roll so tight/partial contours NEVER collapse to a nose spot.
        // Note: pxPoints are already in tilted image coordinates, so do NOT double-rotate the contour path.
        drawUniformHazyOval(canvas, clampOval, rollAngleDeg, rgbColor, yawAngleDeg = yawAngleDeg, intensity = intensity)
        if (pxPoints.size < 6) return

        // Only blend contour refinement when its span actually encompasses the face (prevents isolated nose blotches).
        val minX = pxPoints.minOf { it.x }
        val maxX = pxPoints.maxOf { it.x }
        val minY = pxPoints.minOf { it.y }
        val maxY = pxPoints.maxOf { it.y }
        if ((maxX - minX) < clampOval.width() * 0.55f || (maxY - minY) < clampOval.height() * 0.55f) {
            return
        }

        val alphaScale = if (intensity >= 0.70f) 1.0f else (0.76f + (intensity.coerceIn(0.25f, 0.70f) - 0.25f) / 0.45f * 0.24f)
        val featherPx = (min(clampOval.width(), clampOval.height()) * 0.19f).coerceIn(7f, 42f)
        val path = Path()
        buildSmoothClosedContourPath(
            points = pxPoints,
            centerX = clampOval.centerX(),
            centerY = clampOval.centerY(),
            scaleX = 0.96f,
            scaleY = 0.98f,
            outPath = path
        )
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb((235f * alphaScale).roundToInt().coerceIn(170, 235), Color.red(rgbColor), Color.green(rgbColor), Color.blue(rgbColor))
            setStyle(Paint.Style.FILL)
            runCatching { maskFilter = BlurMaskFilter(featherPx, BlurMaskFilter.Blur.NORMAL) }
        }
        canvas.drawPath(path, paint)
    }

    /**
     * Draws a soft feathered **vertical** rounded-rectangle Shield Mode overlay for live video frames
     * where reading back a full GPU blur patch every VSYNC would stall playback.
     * Gently preserves the sampled scene hue ([rgbColor]) softly rather than a flat gray cover.
     */
    fun drawSoftFeatheredShieldOverlay(
        canvas: Canvas,
        boxRect: RectF,
        rollAngleDeg: Float,
        rgbColor: Int,
        intensity: Float = 0.90f,
        showSmartLockChrome: Boolean = true,
        isMergedGroup: Boolean = false
    ) {
        if (boxRect.width() <= 2f || boxRect.height() <= 2f) return
        val featherPx = (min(boxRect.width(), boxRect.height()) * SHIELD_FEATHER_RADIUS_RATIO).coerceIn(7f, 44f)
        val corner = (min(boxRect.width(), boxRect.height()) * SHIELD_CORNER_RADIUS_RATIO).coerceIn(14f, 54f)
        val clampedIntensity = intensity.coerceIn(0.45f, 1.0f)
        val baseR = Color.red(rgbColor)
        val baseG = Color.green(rgbColor)
        val baseB = Color.blue(rgbColor)
        // Gentle luminous top-to-bottom depth strictly preserving the sampled scene color hue.
        val topR = (baseR + 18).coerceIn(0, 255)
        val topG = (baseG + 18).coerceIn(0, 255)
        val topB = (baseB + 18).coerceIn(0, 255)
        val botR = (baseR - 22).coerceIn(0, 255)
        val botG = (baseG - 22).coerceIn(0, 255)
        val botB = (baseB - 22).coerceIn(0, 255)
        val midAlpha = (212f + clampedIntensity * 36f).roundToInt().coerceIn(190, 248)
        val topAlpha = (midAlpha - 12).coerceIn(176, 238)
        val botAlpha = (midAlpha + 6).coerceIn(196, 252)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            shader = android.graphics.LinearGradient(
                boxRect.left, boxRect.top, boxRect.left, boxRect.bottom,
                intArrayOf(
                    Color.argb(topAlpha, topR, topG, topB),
                    Color.argb(midAlpha, baseR, baseG, baseB),
                    Color.argb(botAlpha, botR, botG, botB)
                ),
                floatArrayOf(0f, 0.50f, 1f),
                Shader.TileMode.CLAMP
            )
            runCatching { maskFilter = BlurMaskFilter(featherPx, BlurMaskFilter.Blur.NORMAL) }
        }
        val applyTilt = !isMergedGroup && abs(rollAngleDeg) >= 0.8f
        if (applyTilt) {
            canvas.save()
            canvas.rotate(rollAngleDeg.coerceIn(-45f, 45f), boxRect.centerX(), boxRect.centerY())
        }
        canvas.drawRoundRect(boxRect, corner, corner, paint)
        if (applyTilt) {
            canvas.restore()
        }
        if (showSmartLockChrome && !isMergedGroup) {
            drawSmartLockChrome(canvas, boxRect, rollAngleDeg)
        }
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
