package com.example

import android.graphics.PointF
import android.graphics.RectF
import com.aistudio.ghaddalbasar.khfpzm.ai.FocusedGenderBlurEngine
import com.example.ai.BlurRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LandmarkRollAndMultiScaleTest {

    @Test
    fun eyeRollAngleMatchesRightAndLeftHeadTiltDirection() {
        // Viewer-left eye higher than viewer-right eye -> head tilted right (clockwise positive angle).
        val rightTilt = FocusedGenderBlurEngine.resolveEyeRollAngleDeg(
            leftEye = PointF(100f, 100f),
            rightEye = PointF(200f, 136f),
            fallbackEulerZ = 0f
        )
        assertTrue("Expected positive clockwise roll angle for right tilt, got $rightTilt", rightTilt > 15f)

        // Viewer-left eye lower than viewer-right eye -> head tilted left (counter-clockwise negative angle).
        val leftTilt = FocusedGenderBlurEngine.resolveEyeRollAngleDeg(
            leftEye = PointF(100f, 136f),
            rightEye = PointF(200f, 100f),
            fallbackEulerZ = 0f
        )
        assertTrue("Expected negative counter-clockwise roll angle for left tilt, got $leftTilt", leftTilt < -15f)

        // Missing eye landmark falls back cleanly to ML Kit Euler Z.
        val fallback = FocusedGenderBlurEngine.resolveEyeRollAngleDeg(null, PointF(200f, 100f), -12.5f)
        assertEquals(-12.5f, fallback, 0.01f)
    }

    @Test
    fun facialFeaturesMaskAndContourExcludeHairEarsAndNeck() {
        val faceBounds = RectF(0.20f, 0.10f, 0.60f, 0.70f)
        val featurePts = listOf(
            PointF(0.26f, 0.28f), // left eyebrow
            PointF(0.54f, 0.28f), // right eyebrow
            PointF(0.30f, 0.34f), // left eye
            PointF(0.50f, 0.34f), // right eye
            PointF(0.40f, 0.44f), // nose
            PointF(0.34f, 0.56f), // mouth left
            PointF(0.46f, 0.56f), // mouth right
            PointF(0.40f, 0.60f)  // lower lip
        )

        val mask = FocusedGenderBlurEngine.extractFacialFeaturesMask(
            faceNormBounds = faceBounds,
            contour = emptyList(),
            leftEye = PointF(0.30f, 0.34f),
            rightEye = PointF(0.50f, 0.34f),
            featurePoints = featurePts
        )
        // Must strictly exclude scalp hair (top 14%), ears/side hair (8% each side), and neck/below chin (bottom 6%).
        assertTrue(mask.left >= faceBounds.left + faceBounds.width() * 0.079f)
        assertTrue(mask.right <= faceBounds.right - faceBounds.width() * 0.079f)
        assertTrue(mask.top >= faceBounds.top + faceBounds.height() * 0.139f)
        assertTrue(mask.bottom <= faceBounds.bottom - faceBounds.height() * 0.059f)

        val contour = FocusedGenderBlurEngine.buildInnerFacialFeatureContour(
            faceNormBounds = faceBounds,
            rawFaceContour = emptyList(),
            featurePoints = featurePts + listOf(PointF(0.05f, 0.02f), PointF(0.95f, 0.99f)) // outlier outside face
        )
        assertEquals(featurePts.size + 2, contour.size)
        for (pt in contour) {
            assertTrue("x out of inner bounds: ${pt.x}", pt.x in (faceBounds.left + faceBounds.width() * 0.079f)..(faceBounds.right - faceBounds.width() * 0.079f))
            assertTrue("y out of inner bounds: ${pt.y}", pt.y in (faceBounds.top + faceBounds.height() * 0.139f)..(faceBounds.bottom - faceBounds.height() * 0.059f))
        }
    }

    @Test
    fun multiScaleCandidateDeduplicationRejectsDuplicatesAndKeepsDistantFaces() {
        val primary = listOf(RectF(0.10f, 0.20f, 0.30f, 0.50f))
        val candidates = listOf(
            RectF(0.11f, 0.21f, 0.29f, 0.49f), // duplicate of primary (high IoU)
            RectF(0.70f, 0.22f, 0.78f, 0.34f), // distinct distant small face
            RectF(0.705f, 0.225f, 0.785f, 0.345f) // duplicate of previous distant face
        )
        val kept = FocusedGenderBlurEngine.selectUniqueCandidateIndices(primary, candidates)
        assertEquals(listOf(1), kept)
    }

    @Test
    fun affineMatrixRotatesForSubtleHeadTiltBothDirections() {
        val oval = RectF(100f, 100f, 220f, 260f)
        val straight = BlurRenderer.buildFaceAffineMatrix(oval, rollAngleDeg = 0f, yawAngleDeg = 0f)
        val tiltedRight = BlurRenderer.buildFaceAffineMatrix(oval, rollAngleDeg = 1.2f, yawAngleDeg = 0f)
        val tiltedLeft = BlurRenderer.buildFaceAffineMatrix(oval, rollAngleDeg = -1.2f, yawAngleDeg = 0f)
        assertFalse("Subtle right tilt should rotate affine matrix", straight == tiltedRight)
        assertFalse("Subtle left tilt should rotate affine matrix", straight == tiltedLeft)
        assertFalse("Left and right tilts must differ", tiltedLeft == tiltedRight)
    }
}
