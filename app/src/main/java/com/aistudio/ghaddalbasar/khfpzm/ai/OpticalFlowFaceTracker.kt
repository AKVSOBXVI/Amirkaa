package com.aistudio.ghaddalbasar.khfpzm.ai

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Lightweight, zero-dependency sparse SAD optical-flow tracker operating on a small
 * luma buffer (`~160px` wide) to follow facial landmarks (brows, eyes, nose, mouth)
 * frame-by-frame during rapid horizontal/vertical pans with zero rewind or lag.
 *
 * Uses 5 facial anchor blocks inside each tracked normalized face box and takes the
 * **median** `(dx, dy)` displacement so blinking, partial occlusion, or background edges
 * never pull the mask off the face.
 */
class OpticalFlowFaceTracker(
    private val targetGridWidth: Int = DEFAULT_GRID_WIDTH,
    private val patchRadiusPx: Int = DEFAULT_PATCH_RADIUS_PX,
    private val searchRadiusPx: Int = DEFAULT_SEARCH_RADIUS_PX
) {
    private var prevLuma: ByteArray? = null
    private var prevW: Int = 0
    private var prevH: Int = 0

    data class FrameDisplacement(
        val dxNorm: Float,
        val dyNorm: Float,
        val confidence: Float,
        val scaleFactor: Float = 1f
    )

    /**
     * Extracts a compact luma frame buffer from [bitmap] for fast optical-flow matching.
     */
    fun captureLumaFrame(bitmap: Bitmap): Pair<ByteArray, Pair<Int, Int>>? {
        if (bitmap.isRecycled || bitmap.width < 16 || bitmap.height < 16) return null
        val scale = if (bitmap.width > targetGridWidth) {
            targetGridWidth.toFloat() / bitmap.width.toFloat()
        } else {
            1f
        }
        val gw = (bitmap.width * scale).roundToInt().coerceAtLeast(16)
        val gh = (bitmap.height * scale).roundToInt().coerceAtLeast(16)
        val scaled = if (gw != bitmap.width || gh != bitmap.height) {
            runCatching { Bitmap.createScaledBitmap(bitmap, gw, gh, true) }.getOrNull() ?: return null
        } else {
            bitmap
        }
        return try {
            val pixels = IntArray(gw * gh)
            scaled.getPixels(pixels, 0, gw, 0, 0, gw, gh)
            val luma = ByteArray(gw * gh)
            for (i in pixels.indices) {
                val px = pixels[i]
                val r = (px shr 16) and 0xFF
                val g = (px shr 8) and 0xFF
                val b = px and 0xFF
                luma[i] = ((r * 77 + g * 150 + b * 29) shr 8).coerceIn(0, 255).toByte()
            }
            luma to (gw to gh)
        } finally {
            if (scaled !== bitmap && !scaled.isRecycled) scaled.recycle()
        }
    }

    /**
     * Stores [luma] (`w x h`) as the reference frame for the next [trackDisplacement] call.
     */
    fun updateReferenceLuma(luma: ByteArray, w: Int, h: Int) {
        if (w >= 16 && h >= 16 && luma.size >= w * h) {
            prevLuma = luma
            prevW = w
            prevH = h
        }
    }

    fun updateReference(bitmap: Bitmap) {
        val captured = captureLumaFrame(bitmap) ?: return
        updateReferenceLuma(captured.first, captured.second.first, captured.second.second)
    }

    /**
     * Estimates normalized `(dx, dy)` shift of [normBounds] from the previous luma frame
     * to the current `(currLuma, currW, currH)` frame using 5-point sparse SAD block matching.
     */
    fun trackDisplacement(
        currLuma: ByteArray,
        currW: Int,
        currH: Int,
        normBounds: RectF
    ): FrameDisplacement {
        val pLuma = prevLuma ?: return FrameDisplacement(0f, 0f, 0f)
        if (prevW != currW || prevH != currH || currLuma.size < currW * currH) {
            return FrameDisplacement(0f, 0f, 0f)
        }
        return estimateDisplacementBetweenBuffers(
            prevLuma = pLuma,
            currLuma = currLuma,
            width = currW,
            height = currH,
            normBounds = normBounds,
            patchRadiusPx = patchRadiusPx,
            searchRadiusPx = searchRadiusPx
        )
    }

    /**
     * Shifts and scales [normBounds] by [disp] (translation + approaching/receding scale) clamped safely inside `[0..1]`.
     */
    fun shiftRect(normBounds: RectF, disp: FrameDisplacement): RectF {
        val safeScale = if (disp.scaleFactor.isFinite()) disp.scaleFactor.coerceIn(0.88f, 1.14f) else 1f
        val hasScale = abs(safeScale - 1f) >= 0.008f
        if (disp.confidence < MIN_RELIABLE_CONFIDENCE || (!hasScale && abs(disp.dxNorm) < 1e-5f && abs(disp.dyNorm) < 1e-5f)) {
            return RectF(normBounds)
        }
        val w = (normBounds.width() * if (hasScale) safeScale else 1f).coerceIn(0.004f, 1f)
        val h = (normBounds.height() * if (hasScale) safeScale else 1f).coerceIn(0.004f, 1f)
        val cx = (normBounds.centerX() + disp.dxNorm).coerceIn(w * 0.5f, (1f - w * 0.5f).coerceAtLeast(w * 0.5f))
        val cy = (normBounds.centerY() + disp.dyNorm).coerceIn(h * 0.5f, (1f - h * 0.5f).coerceAtLeast(h * 0.5f))
        val l = (cx - w * 0.5f).coerceIn(0f, (1f - w).coerceAtLeast(0f))
        val t = (cy - h * 0.5f).coerceIn(0f, (1f - h).coerceAtLeast(0f))
        return RectF(l, t, (l + w).coerceIn(l, 1f), (t + h).coerceIn(t, 1f))
    }

    fun reset() {
        prevLuma = null
        prevW = 0
        prevH = 0
    }

    companion object {
        const val DEFAULT_GRID_WIDTH = 160
        const val DEFAULT_PATCH_RADIUS_PX = 3
        const val DEFAULT_SEARCH_RADIUS_PX = 10
        const val MIN_RELIABLE_CONFIDENCE = 0.40f

        /**
         * Pure sparse SAD block matcher over 5 facial anchor points (left/right eye, brow, nose, mouth).
         * Exposed directly for deterministic JVM unit testing without requiring Bitmap decoding.
         */
        fun estimateDisplacementBetweenBuffers(
            prevLuma: ByteArray,
            currLuma: ByteArray,
            width: Int,
            height: Int,
            normBounds: RectF,
            patchRadiusPx: Int = DEFAULT_PATCH_RADIUS_PX,
            searchRadiusPx: Int = DEFAULT_SEARCH_RADIUS_PX
        ): FrameDisplacement {
            if (width < 16 || height < 16 || prevLuma.size < width * height || currLuma.size < width * height) {
                return FrameDisplacement(0f, 0f, 0f)
            }
            val bw = normBounds.width()
            val bh = normBounds.height()
            if (bw <= 0.01f || bh <= 0.01f) return FrameDisplacement(0f, 0f, 0f)

            // 5 facial anchor coordinates inside the normalized face bounding box.
            val anchors = arrayOf(
                0.32f to 0.36f, // left eye
                0.68f to 0.36f, // right eye
                0.50f to 0.24f, // brow bridge
                0.50f to 0.54f, // nose bridge
                0.50f to 0.72f  // mouth center
            )
            val dxs = FloatArray(anchors.size)
            val dys = FloatArray(anchors.size)
            val prevX = FloatArray(anchors.size)
            val prevY = FloatArray(anchors.size)
            var validCount = 0
            var totalSadRatio = 0f

            val minCoordX = patchRadiusPx + searchRadiusPx
            val minCoordY = patchRadiusPx + searchRadiusPx
            val maxCoordX = width - 1 - patchRadiusPx - searchRadiusPx
            val maxCoordY = height - 1 - patchRadiusPx - searchRadiusPx
            if (maxCoordX <= minCoordX || maxCoordY <= minCoordY) {
                return FrameDisplacement(0f, 0f, 0f)
            }

            for ((ax, ay) in anchors) {
                val cx = ((normBounds.left + bw * ax) * width).roundToInt().coerceIn(minCoordX, maxCoordX)
                val cy = ((normBounds.top + bh * ay) * height).roundToInt().coerceIn(minCoordY, maxCoordY)

                var bestSad = Long.MAX_VALUE
                var bestDistSq = Int.MAX_VALUE
                var bestDx = 0
                var bestDy = 0
                var zeroSad = 0L
                val patchPixels = (patchRadiusPx * 2 + 1) * (patchRadiusPx * 2 + 1)

                for (sy in -searchRadiusPx..searchRadiusPx) {
                    for (sx in -searchRadiusPx..searchRadiusPx) {
                        var sad = 0L
                        for (py in -patchRadiusPx..patchRadiusPx) {
                            val pRow = (cy + py) * width
                            val cRow = (cy + py + sy) * width
                            for (px in -patchRadiusPx..patchRadiusPx) {
                                val pv = prevLuma[pRow + cx + px].toInt() and 0xFF
                                val cv = currLuma[cRow + cx + px + sx].toInt() and 0xFF
                                sad += abs(pv - cv)
                            }
                        }
                        if (sx == 0 && sy == 0) zeroSad = sad
                        val distSq = sx * sx + sy * sy
                        if (sad < bestSad || (sad == bestSad && distSq < bestDistSq)) {
                            bestSad = sad
                            bestDistSq = distSq
                            bestDx = sx
                            bestDy = sy
                        }
                    }
                }
                val meanAbsDiff = bestSad.toFloat() / patchPixels.toFloat()
                // Prefer zero shift when image patch is completely flat/textureless.
                if (zeroSad <= bestSad + patchPixels * 2) {
                    bestDx = 0
                    bestDy = 0
                }
                if (meanAbsDiff <= 38f) {
                    prevX[validCount] = cx.toFloat() / width.toFloat()
                    prevY[validCount] = cy.toFloat() / height.toFloat()
                    dxs[validCount] = bestDx.toFloat() / width.toFloat()
                    dys[validCount] = bestDy.toFloat() / height.toFloat()
                    totalSadRatio += (1f - (meanAbsDiff / 64f)).coerceIn(0f, 1f)
                    validCount++
                }
            }

            if (validCount == 0) return FrameDisplacement(0f, 0f, 0f)
            val medDx = median(dxs, validCount)
            val medDy = median(dys, validCount)
            val scaleFactor = estimateScaleRatio(prevX, prevY, dxs, dys, validCount, medDx, medDy)
            val conf = (totalSadRatio / validCount.toFloat()).coerceIn(0f, 1f)
            return FrameDisplacement(dxNorm = medDx, dyNorm = medDy, confidence = conf, scaleFactor = scaleFactor)
        }

        private fun estimateScaleRatio(
            prevX: FloatArray,
            prevY: FloatArray,
            dxs: FloatArray,
            dys: FloatArray,
            count: Int,
            medDx: Float,
            medDy: Float
        ): Float {
            if (count < 3) return 1f
            var pcx = 0f
            var pcy = 0f
            for (i in 0 until count) {
                pcx += prevX[i]
                pcy += prevY[i]
            }
            pcx /= count.toFloat()
            pcy /= count.toFloat()

            var sumPrevSq = 0f
            var sumDot = 0f
            for (i in 0 until count) {
                val rx = prevX[i] - pcx
                val ry = prevY[i] - pcy
                val rSq = rx * rx + ry * ry
                if (rSq > 1e-5f) {
                    val nx = rx + (dxs[i] - medDx)
                    val ny = ry + (dys[i] - medDy)
                    sumPrevSq += rSq
                    sumDot += (rx * nx + ry * ny)
                }
            }
            if (sumPrevSq <= 1e-4f) return 1f
            val ratio = (sumDot / sumPrevSq).coerceIn(0.88f, 1.14f)
            return if (abs(ratio - 1f) < 0.015f) 1f else ratio
        }

        private fun median(arr: FloatArray, count: Int): Float {
            if (count <= 0) return 0f
            val copy = arr.copyOf(count)
            copy.sort()
            val mid = count / 2
            return if (count % 2 == 1) copy[mid] else (copy[mid - 1] + copy[mid]) * 0.5f
        }
    }
}
