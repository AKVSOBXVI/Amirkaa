package com.example.ai

import android.graphics.Color
import kotlin.math.abs
import kotlin.math.max

data class FacialDetailReport(
    val lowerFaceMaleCueScore: Float,
    val lightingSkewed: Boolean,
    val shadowLikely: Boolean,
    val mustacheTraceScore: Float = 0f,
    val beardTraceScore: Float = 0f,
    val hasAnyFacialHairTrace: Boolean = false,
    val eyeLinerOrLashDefinitionScore: Float = 0f,
    val lipDefinitionScore: Float = 0f
)

/**
 * Samples cheek luminance as skin baseline, then separately inspects:
 * 1. Upper-lip (mustache / mustache trace) zone
 * 2. Chin & jaw (beard / beard trace) zone
 * 3. Eye / lash definition band (dark crisp edge contrast)
 * 4. Lip definition band (warm chromatic saturation vs cheek skin)
 * to support decoupled gender auditing while filtering out weak uneven lighting shadows.
 */
object FacialDetailAnalyzer {
    private const val TRACE_DETECT_THRESHOLD = 0.09f

    fun analyze128x128Pixels(pixels: IntArray): FacialDetailReport {
        if (pixels.size < 128 * 128) {
            return FacialDetailReport(0f, lightingSkewed = false, shadowLikely = false)
        }

        var leftCheekSum = 0.0
        var leftCheekCount = 0
        var rightCheekSum = 0.0
        var rightCheekCount = 0
        var cheekChromaSum = 0.0
        var cheekCount = 0

        for (y in 46 until 72) {
            val rowOffset = y * 128
            for (x in 22 until 50) {
                val px = pixels[rowOffset + x]
                leftCheekSum += luma(px)
                cheekChromaSum += lipWarmthChroma(px)
                leftCheekCount++
                cheekCount++
            }
            for (x in 78 until 106) {
                val px = pixels[rowOffset + x]
                rightCheekSum += luma(px)
                cheekChromaSum += lipWarmthChroma(px)
                rightCheekCount++
                cheekCount++
            }
        }
        val leftCheekAvg = if (leftCheekCount > 0) leftCheekSum / leftCheekCount else 128.0
        val rightCheekAvg = if (rightCheekCount > 0) rightCheekSum / rightCheekCount else 128.0
        val cheekAvg = ((leftCheekAvg + rightCheekAvg) * 0.5).coerceAtLeast(18.0)
        val cheekChromaAvg = if (cheekCount > 0) cheekChromaSum / cheekCount else 0.0
        val lightingDiff = abs(leftCheekAvg - rightCheekAvg)
        val lightingSkewed = lightingDiff > 34.0

        // Zone 1: Upper-lip / mustache trace inspection
        val mustache = measureZone(pixels, xStart = 42, xEnd = 86, yStart = 72, yEnd = 88, cheekAvg = cheekAvg)
        // Zone 2: Chin & jaw / beard trace inspection
        val beard = measureZone(pixels, xStart = 32, xEnd = 96, yStart = 92, yEnd = 122, cheekAvg = cheekAvg)
        // Full lower-face combined check (preserves continuity across partial stubble)
        val lower = measureZone(pixels, xStart = 34, xEnd = 94, yStart = 76, yEnd = 118, cheekAvg = cheekAvg)

        // Zone 3: Eye / lash definition (left + right upper eye band)
        val leftEyeDef = measureEyeLashDefinition(pixels, xStart = 28, xEnd = 56, yStart = 34, yEnd = 50, cheekAvg = cheekAvg)
        val rightEyeDef = measureEyeLashDefinition(pixels, xStart = 72, xEnd = 100, yStart = 34, yEnd = 50, cheekAvg = cheekAvg)
        val eyeLashDefScore = ((leftEyeDef + rightEyeDef) * 0.5f).coerceIn(0f, 1f)

        // Zone 4: Lip color/contour definition relative to surrounding cheek skin
        val lipDefScore = measureLipDefinition(pixels, xStart = 44, xEnd = 84, yStart = 84, yEnd = 98, cheekChromaAvg = cheekChromaAvg)

        val mustacheRaw = mustache.score
        val beardRaw = beard.score
        val rawHairScore = maxOf(lower.score, mustacheRaw * 0.96f, beardRaw * 0.98f).coerceIn(0f, 1f)

        val avgTexture = maxOf(lower.avgTexture, mustache.avgTexture, beard.avgTexture)
        val contrastDrop = maxOf(lower.contrastDrop, mustache.contrastDrop, beard.contrastDrop)
        val shadowLikely = (lightingSkewed || (contrastDrop > 0.18 && avgTexture < 7.5)) && rawHairScore < 0.55f

        val effectiveMustache = if (shadowLikely && mustacheRaw < 0.28f) 0f else mustacheRaw
        val effectiveBeard = if (shadowLikely && beardRaw < 0.28f) 0f else beardRaw
        val effectiveHair = if (shadowLikely && rawHairScore < 0.25f) 0f else rawHairScore
        val hasTrace = !shadowLikely && (
            effectiveMustache >= TRACE_DETECT_THRESHOLD ||
                effectiveBeard >= TRACE_DETECT_THRESHOLD ||
                effectiveHair >= TRACE_DETECT_THRESHOLD
            ) || rawHairScore >= 0.55f

        return FacialDetailReport(
            lowerFaceMaleCueScore = effectiveHair,
            lightingSkewed = lightingSkewed,
            shadowLikely = shadowLikely,
            mustacheTraceScore = effectiveMustache,
            beardTraceScore = effectiveBeard,
            hasAnyFacialHairTrace = hasTrace,
            eyeLinerOrLashDefinitionScore = eyeLashDefScore,
            lipDefinitionScore = lipDefScore
        )
    }

    private fun measureEyeLashDefinition(
        pixels: IntArray,
        xStart: Int,
        xEnd: Int,
        yStart: Int,
        yEnd: Int,
        cheekAvg: Double
    ): Float {
        var darkEdgePixels = 0
        var total = 0
        var verticalContrastSum = 0.0
        for (y in yStart until yEnd) {
            val rowOffset = y * 128
            val prevRow = ((y - 1).coerceAtLeast(0)) * 128
            for (x in xStart until xEnd) {
                val cur = luma(pixels[rowOffset + x])
                val above = luma(pixels[prevRow + x])
                val vDiff = abs(cur - above)
                verticalContrastSum += vDiff
                if (cur < cheekAvg * 0.52 && vDiff > 16.0) darkEdgePixels++
                total++
            }
        }
        if (total == 0) return 0f
        val edgeRatio = darkEdgePixels.toDouble() / total
        val avgVContrast = verticalContrastSum / total
        return (edgeRatio * 3.8 + (avgVContrast / 34.0).coerceAtMost(1.0) * 0.55).toFloat().coerceIn(0f, 1f)
    }

    private fun measureLipDefinition(
        pixels: IntArray,
        xStart: Int,
        xEnd: Int,
        yStart: Int,
        yEnd: Int,
        cheekChromaAvg: Double
    ): Float {
        var lipSum = 0.0
        var definedCount = 0
        var total = 0
        for (y in yStart until yEnd) {
            val rowOffset = y * 128
            for (x in xStart until xEnd) {
                val c = lipWarmthChroma(pixels[rowOffset + x])
                lipSum += c
                if (c > cheekChromaAvg + 16.0) definedCount++
                total++
            }
        }
        if (total == 0) return 0f
        val avgDiff = ((lipSum / total) - cheekChromaAvg).coerceAtLeast(0.0)
        val definedRatio = definedCount.toDouble() / total
        return ((avgDiff / 42.0).coerceAtMost(1.0) * 0.55 + definedRatio * 0.75).toFloat().coerceIn(0f, 1f)
    }

    private fun lipWarmthChroma(pixel: Int): Double {
        val r = Color.red(pixel).toDouble()
        val g = Color.green(pixel).toDouble()
        val b = Color.blue(pixel).toDouble()
        // Emphasizes rose/coral/red lip saturation above neutral skin tone.
        return (r - (g * 0.65 + b * 0.35)).coerceAtLeast(0.0)
    }

    private data class ZoneStats(val score: Float, val avgTexture: Double, val contrastDrop: Double)

    private fun measureZone(
        pixels: IntArray,
        xStart: Int,
        xEnd: Int,
        yStart: Int,
        yEnd: Int,
        cheekAvg: Double
    ): ZoneStats {
        var sum = 0.0
        var darkCount = 0
        var textureSum = 0.0
        var count = 0
        for (y in yStart until yEnd) {
            val rowOffset = y * 128
            for (x in xStart until xEnd) {
                val cur = luma(pixels[rowOffset + x])
                val prev = luma(pixels[rowOffset + (x - 1).coerceAtLeast(0)])
                sum += cur
                textureSum += abs(cur - prev)
                if (cur < cheekAvg * 0.68) darkCount++
                count++
            }
        }
        if (count == 0) return ZoneStats(0f, 0.0, 0.0)
        val avg = sum / count
        val darkRatio = darkCount.toDouble() / count
        val avgTexture = textureSum / count
        val contrastDrop = ((cheekAvg - avg) / cheekAvg).coerceIn(0.0, 1.0)
        val score = (darkRatio * 0.55 + contrastDrop * 0.35 + (avgTexture / 28.0).coerceAtMost(1.0) * 0.15)
            .toFloat()
            .coerceIn(0f, 1f)
        return ZoneStats(score = score, avgTexture = avgTexture, contrastDrop = contrastDrop)
    }

    private fun luma(pixel: Int): Double {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return max(0.0, 0.299 * r + 0.587 * g + 0.114 * b)
    }
}
