package com.example

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import com.aistudio.ghaddalbasar.khfpzm.ai.BlurRenderMode
import com.aistudio.ghaddalbasar.khfpzm.ai.FocusedGenderBlurEngine
import com.aistudio.ghaddalbasar.khfpzm.ai.MultiPersonMaskGrouper
import com.aistudio.ghaddalbasar.khfpzm.ai.SingleLayerBlurCoordinator
import com.aistudio.ghaddalbasar.khfpzm.ai.SingleLayerFrame
import com.example.ai.BlurRenderer
import com.example.domain.model.BlurStyle
import com.example.domain.model.DetectedFaceRegion
import com.example.domain.model.DetectedGender
import com.example.domain.model.PersonFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FaceIdentityTrackingTest {

    @Test
    fun `mask locks directly on face and tracks left right up down with reversal snap`() {
        val coord = SingleLayerBlurCoordinator(holdTimeoutMs = 220L)
        val initial = RectF(0.40f, 0.35f, 0.56f, 0.55f)
        val f0 = coord.step("42", initial, nowMs = 1_000L)!!
        assertEquals(initial, f0.unifiedBounds)

        // Move right
        val right = RectF(0.52f, 0.35f, 0.68f, 0.55f)
        val f1 = coord.step("42", right, nowMs = 1_033L)!!
        assertTrue(f1.unifiedBounds.centerX() > f0.unifiedBounds.centerX())
        assertTrue(f1.velocityX > 0f)

        // Rapid reversal left -> must snap immediately without overshoot
        val left = RectF(0.46f, 0.35f, 0.62f, 0.55f)
        val f2 = coord.step("42", left, nowMs = 1_066L)!!
        assertEquals(left.centerX(), f2.unifiedBounds.centerX(), 0.002f)
        assertTrue(f2.velocityX < 0f)

        // Move up then down
        val up = RectF(0.46f, 0.20f, 0.62f, 0.40f)
        val f3 = coord.step("42", up, nowMs = 1_099L)!!
        assertTrue(f3.unifiedBounds.centerY() < f2.unifiedBounds.centerY())
        assertTrue(f3.velocityY < 0f)

        val down = RectF(0.46f, 0.32f, 0.62f, 0.52f)
        val f4 = coord.step("42", down, nowMs = 1_132L)!!
        assertEquals(down.centerY(), f4.unifiedBounds.centerY(), 0.002f)
        assertTrue(f4.velocityY > 0f)
    }

    @Test
    fun `mask adapts size symmetrically when approaching and receding and extrapolates briefly`() {
        val coord = SingleLayerBlurCoordinator(holdTimeoutMs = 220L)
        val far = RectF(0.45f, 0.45f, 0.55f, 0.55f)
        val f0 = coord.step("9", far, nowMs = 1_000L)!!
        assertEquals(0.10f, f0.unifiedBounds.width(), 0.001f)

        // Approaching: width grows from 0.10 -> 0.26 centered at (0.50, 0.50)
        val closer1 = RectF(0.41f, 0.41f, 0.59f, 0.59f)
        val closer2 = RectF(0.37f, 0.37f, 0.63f, 0.63f)
        val f1 = coord.step("9", closer1, nowMs = 1_040L)!!
        val f2 = coord.step("9", closer2, nowMs = 1_080L)!!
        assertTrue(f1.unifiedBounds.width() > f0.unifiedBounds.width())
        assertTrue(f2.unifiedBounds.width() > f1.unifiedBounds.width())
        assertEquals(0.50f, f2.unifiedBounds.centerX(), 0.002f)
        assertEquals(0.50f, f2.unifiedBounds.centerY(), 0.002f)
        assertTrue(f2.velocityW > 0f)
        assertTrue(f2.velocityH > 0f)

        // Brief 1-frame miss -> Direct Screen-Read Lock holds exact last confirmed bounds stationary (zero drift)
        val held = coord.step("9", null, nowMs = 1_110L)!!
        assertTrue(held.isPredictedHold)
        assertTrue(held.isStaticFrozen)
        assertEquals(f2.unifiedBounds.width(), held.unifiedBounds.width(), 0.001f)
        assertEquals(0.50f, held.unifiedBounds.centerX(), 0.003f)

        // Receding: shrinks back toward far face
        val back = RectF(0.44f, 0.44f, 0.56f, 0.56f)
        val f3 = coord.step("9", back, nowMs = 1_140L)!!
        assertTrue(f3.unifiedBounds.width() < held.unifiedBounds.width())
        assertTrue(f3.velocityW < 0f)
    }

    @Test
    fun `distant small face responds to small shifts while close up face stays jitter free`() {
        // Distant face: width = 0.045f
        val distantCoord = SingleLayerBlurCoordinator(holdTimeoutMs = 220L)
        val d0 = RectF(0.500f, 0.300f, 0.545f, 0.355f)
        distantCoord.step("1", d0, nowMs = 1_000L)!!
        // Small real shift of 0.005f (~11% of face width!) must wake up tracking, NOT be swallowed by 0.009f deadzone.
        val dMoved = RectF(0.505f, 0.300f, 0.550f, 0.355f)
        val df1 = distantCoord.step("1", dMoved, nowMs = 1_033L)!!
        assertFalse("Distant face shift should wake up tracker", df1.isStaticFrozen)
        assertTrue(df1.unifiedBounds.centerX() > d0.centerX())

        // Close-up face: width = 0.45f
        val closeCoord = SingleLayerBlurCoordinator(holdTimeoutMs = 220L)
        val c0 = RectF(0.250f, 0.200f, 0.700f, 0.750f)
        closeCoord.step("2", c0, nowMs = 1_000L)!!
        // Tiny sensor jitter of 0.004f (< 1% of face width) must stay frozen with zero velocity.
        val cJitter = RectF(0.254f, 0.203f, 0.704f, 0.753f)
        val cf1 = closeCoord.step("2", cJitter, nowMs = 1_033L)!!
        assertTrue("Close-up micro jitter must freeze", cf1.isStaticFrozen)
        assertEquals(0f, cf1.velocityX, 0.0001f)
        assertEquals(c0, cf1.unifiedBounds)
    }

    @Test
    fun `head roll tilt is tracked smoothed propagated and rotates rendered mask pixels`() {
        val coord = SingleLayerBlurCoordinator(holdTimeoutMs = 220L)
        val rect = RectF(0.30f, 0.25f, 0.70f, 0.75f)
        val f0 = coord.step("7", rect, nowMs = 1_000L, rollAngleDeg = 0f, yawAngleDeg = 0f)!!
        assertEquals(0f, f0.rollAngleDeg, 0.001f)

        // Small head tilt jitter (< 1.6 deg) stays frozen
        val fJitter = coord.step("7", rect, nowMs = 1_033L, rollAngleDeg = 1.0f, yawAngleDeg = 0f)!!
        assertTrue(fJitter.isStaticFrozen)
        assertEquals(0f, fJitter.rollAngleDeg, 0.001f)

        // Real 28 degree head tilt updates smoothly and propagates through MultiPersonMaskGrouper
        val fTilt = coord.step("7", rect, nowMs = 1_066L, rollAngleDeg = 28f, yawAngleDeg = 12f)!!
        assertTrue(fTilt.rollAngleDeg > 20f)
        assertTrue(fTilt.yawAngleDeg > 8f)
        val grouped = MultiPersonMaskGrouper.groupSingleLayerFrames(listOf(fTilt))
        assertEquals(1, grouped.size)
        assertEquals(fTilt.rollAngleDeg, grouped[0].rollAngleDeg, 0.001f)

        // Render upright vs tilted in BlurRenderer and verify tilted mask shifts coverage asymmetrically
        val src = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888)
        val c = Canvas(src)
        c.drawColor(Color.rgb(240, 240, 240))
        val darkPaint = Paint().apply { color = Color.rgb(20, 20, 20) }
        // Draw thin dark checkerboard / grid inside target box so blur clearly alters pixels
        for (y in 40 until 160 step 8) {
            for (x in 50 until 150 step 8) {
                if (((x + y) / 8) % 2 == 0) {
                    c.drawRect(x.toFloat(), y.toFloat(), (x + 8).toFloat(), (y + 8).toFloat(), darkPaint)
                }
            }
        }
        val uprightGroup = grouped.map { it.copy(rollAngleDeg = 0f) }
        val tiltedGroup = grouped.map { it.copy(rollAngleDeg = 35f) }

        val uprightBmp = BlurRenderer.renderGroupedMasks(
            source = src,
            groups = uprightGroup,
            style = BlurStyle.GAUSSIAN,
            intensity = 0.9f,
            renderMode = BlurRenderMode.SHIELD_BOX
        )
        val tiltedBmp = BlurRenderer.renderGroupedMasks(
            source = src,
            groups = tiltedGroup,
            style = BlurStyle.GAUSSIAN,
            intensity = 0.9f,
            renderMode = BlurRenderMode.SHIELD_BOX
        )

        var differingPixels = 0
        for (y in 30 until 170 step 4) {
            for (x in 30 until 170 step 4) {
                if (uprightBmp.getPixel(x, y) != tiltedBmp.getPixel(x, y)) {
                    differingPixels++
                }
            }
        }
        assertTrue("Tilted mask must differ from upright mask", differingPixels > 20)
        // Center remains naturally blurred (not identical to raw black/white square and not flat black)
        assertNotEquals(src.getPixel(100, 100), tiltedBmp.getPixel(100, 100))
        assertTrue(Color.red(tiltedBmp.getPixel(100, 100)) > 50)
        src.recycle()
        uprightBmp.recycle()
        tiltedBmp.recycle()
    }

    @Test
    fun `video sequence of 60 frames tracks smoothly across transient drops and leaves zero residue`() {
        val coord = SingleLayerBlurCoordinator(holdTimeoutMs = 220L)
        var t = 1_000L
        var lastCenterX = 0f
        var maxJump = 0f
        var cx = 0.15f

        for (frameIdx in 0 until 60) {
            val isDrop = frameIdx == 20 || frameIdx == 21 || frameIdx == 45
            val stepShift = 0.01f
            if (frameIdx < 50) {
                cx = (cx + stepShift).coerceAtMost(0.85f)
            }
            val rect = RectF(cx - 0.07f, 0.35f, cx + 0.07f, 0.55f)
            val contour = listOf(
                PointF(cx, 0.35f),
                PointF(cx + 0.06f, 0.45f),
                PointF(cx, 0.55f),
                PointF(cx - 0.06f, 0.45f)
            )
            val out = coord.step(
                trackId = "55",
                detectedBounds = if (isDrop) null else rect,
                nowMs = t,
                contour = if (isDrop) emptyList() else contour
            )
            assertNotNull("Frame $frameIdx must stay tracked across short dropouts", out)
            assertEquals(4, out!!.contour.size)
            if (frameIdx > 0) {
                val jump = abs(out.unifiedBounds.centerX() - lastCenterX)
                if (jump > maxJump) maxJump = jump
            }
            lastCenterX = out.unifiedBounds.centerX()
            t += 33L
        }
        assertTrue("No sudden jumps across video frames (maxJump=$maxJump)", maxJump < 0.045f)

        // Now face stops moving -> subsequent jittery frames around settled position freeze cleanly
        val stopRect = RectF(cx - 0.07f, 0.35f, cx + 0.07f, 0.55f)
        val settled = coord.step("55", stopRect, nowMs = t)!!
        val settledBounds = settled.unifiedBounds
        val frozen1 = coord.step(
            "55",
            RectF(settledBounds.left + 0.002f, settledBounds.top, settledBounds.right + 0.002f, settledBounds.bottom),
            nowMs = t + 33L
        )!!
        assertTrue(frozen1.isStaticFrozen)
        assertEquals(0f, frozen1.velocityX, 0.0001f)
        assertEquals(settledBounds, frozen1.unifiedBounds)

        // Now face leaves frame -> after holdTimeoutMs expires, ZERO residue remains at the previous position
        val expired = coord.step("55", null, nowMs = t + 300L)
        assertNull("Departed face must clear completely with zero residue", expired)
        assertNull(coord.step("55", null, nowMs = t + 350L))
    }

    @Test
    fun `multi person crossing and recycled id never transfers mask to wrong face`() {
        val engine = FocusedGenderBlurEngine(baseEmaAlpha = 0.85f)
        val woman = DetectedFaceRegion(
            trackingId = 10,
            bounds = RectF(0.18f, 0.25f, 0.34f, 0.48f),
            gender = DetectedGender.FEMALE,
            femaleConfidence = 0.94f,
            beardMustacheScore = 0.0f
        )
        val man = DetectedFaceRegion(
            trackingId = 20,
            bounds = RectF(0.68f, 0.25f, 0.84f, 0.48f),
            gender = DetectedGender.MALE,
            femaleConfidence = 0.06f,
            beardMustacheScore = 0.55f
        )

        val f1 = engine.refineAndFilterMasks(
            regions = listOf(woman, man),
            personFilter = PersonFilter.WOMEN_ONLY,
            nowMs = 1_000L
        )
        assertEquals(1, f1.size)
        assertEquals(10, f1[0].trackingId)
        assertEquals(0.26f, f1[0].targetNormBounds.centerX(), 0.005f)

        // Simulate ML Kit recycling ID 10 onto the man on the far right side while the woman moves slightly.
        val recycledMan = man.copy(trackingId = 10, bounds = RectF(0.69f, 0.25f, 0.85f, 0.48f))
        val womanMoved = woman.copy(trackingId = 99, bounds = RectF(0.20f, 0.25f, 0.36f, 0.48f))
        val f2 = engine.refineAndFilterMasks(
            regions = listOf(recycledMan, womanMoved),
            personFilter = PersonFilter.WOMEN_ONLY,
            nowMs = 1_033L
        )
        assertEquals("Only the woman must remain blurred", 1, f2.size)
        assertEquals("Mask must stay bound to woman's persistent TrackID 10", 10, f2[0].trackingId)
        assertTrue(
            "Mask must stay over woman (x~0.28), NEVER jump to man (x~0.77)",
            f2[0].targetNormBounds.centerX() < 0.40f
        )
    }

    @Test
    fun `reference uniform brownish gray oval hides all facial features excludes hair and feathers softly`() {
        val w = 300
        val h = 360
        val src = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(src)

        // Bright background.
        val bgColor = Color.rgb(235, 240, 245)
        c.drawColor(bgColor)

        // Distinct dark scalp hair well above the forehead & background outside cheeks.
        val hairColor = Color.rgb(25, 18, 16)
        c.drawRect(80f, 20f, 220f, 82f, Paint().apply { color = hairColor })

        // Face box (normalized 0.30..0.70 x, 0.30..0.70 y -> x: 90..210, y: 108..252).
        val faceNorm = RectF(0.30f, 0.30f, 0.70f, 0.70f)
        val facePx = RectF(faceNorm.left * w, faceNorm.top * h, faceNorm.right * w, faceNorm.bottom * h)
        c.drawRect(facePx, Paint().apply { color = Color.rgb(222, 186, 162) })

        // High-contrast facial features inside faceRect (eyes, nose shadow, red lips).
        val leftEyeX = 126
        val rightEyeX = 174
        val eyeY = 158
        val noseX = 150
        val noseY = 188
        val mouthX = 150
        val mouthY = 216
        val eyePaint = Paint().apply { color = Color.rgb(12, 12, 16) }
        c.drawCircle(leftEyeX.toFloat(), eyeY.toFloat(), 11f, eyePaint)
        c.drawCircle(rightEyeX.toFloat(), eyeY.toFloat(), 11f, eyePaint)
        c.drawRect(145f, 168f, 155f, 200f, Paint().apply { color = Color.rgb(65, 42, 34) })
        c.drawRect(132f, 210f, 168f, 224f, Paint().apply { color = Color.rgb(190, 48, 52) })

        val frame = SingleLayerFrame(
            trackId = "ref1",
            unifiedBounds = faceNorm,
            rollAngleDeg = 0f
        )
        val groups = MultiPersonMaskGrouper.groupSingleLayerFrames(listOf(frame))
        val out = BlurRenderer.renderGroupedMasks(
            source = src,
            groups = groups,
            style = BlurStyle.GAUSSIAN,
            intensity = 0.90f,
            renderMode = BlurRenderMode.MEDIATOR_CONTOUR
        )

        // 1. Inner core completely occludes all facial features with identical uniform warm skin-toned haze.
        val pxLeftEye = out.getPixel(leftEyeX, eyeY)
        val pxRightEye = out.getPixel(rightEyeX, eyeY)
        val pxNose = out.getPixel(noseX, noseY)
        val pxMouth = out.getPixel(mouthX, mouthY)
        assertEquals("Left eye and nose must have zero variance", pxLeftEye, pxNose)
        assertEquals("Right eye and nose must have zero variance", pxRightEye, pxNose)
        assertEquals("Mouth and nose must have zero variance", pxMouth, pxNose)

        val r = Color.red(pxNose)
        val g = Color.green(pxNose)
        val b = Color.blue(pxNose)
        assertTrue("Expected warm earthy brownish-gray tone (r>=g>=b), got rgb($r,$g,$b)", r >= g && g >= b)
        assertTrue("Expected Media Mode organic oval R in 105..140, got $r", r in 105..140)
        assertTrue("Expected Media Mode organic oval G in 95..130, got $g", g in 95..130)
        assertTrue("Expected Media Mode organic oval B in 88..122, got $b", b in 88..122)

        // 2. Hair above forehead and background outside cheeks stay untouched.
        assertEquals("Scalp hair must remain unmasked", hairColor, out.getPixel(150, 50))
        assertEquals("Left background must remain unmasked", bgColor, out.getPixel(40, 180))
        assertEquals("Right background must remain unmasked", bgColor, out.getPixel(260, 180))

        // 3. Soft feathered perimeter band strictly blends between core color and original background.
        val oval = BlurRenderer.computeForeheadToChinOvalRect(facePx, w.toFloat(), h.toFloat())
        val featherX = (oval.centerX() + oval.width() * 0.5f * 0.91f).toInt()
        val featherY = oval.centerY().toInt()
        val featherPx = out.getPixel(featherX, featherY)
        val origFeatherPx = src.getPixel(featherX, featherY)
        assertNotEquals("Feather band must differ from flat core", pxNose, featherPx)
        assertNotEquals("Feather band must differ from raw unmasked pixel", origFeatherPx, featherPx)
        val featherRed = Color.red(featherPx)
        assertTrue(
            "Feather red ($featherRed) should lie smoothly between core ($r) and raw (${Color.red(origFeatherPx)})",
            featherRed > minOf(r, Color.red(origFeatherPx)) && featherRed < maxOf(r, Color.red(origFeatherPx))
        )

        // 4. Head tilt rotates both oval shape and gradient symmetrically (zero double-rotation clipping).
        val tiltedOut = BlurRenderer.renderGroupedMasks(
            source = src,
            groups = groups.map { it.copy(rollAngleDeg = 30f) },
            style = BlurStyle.GAUSSIAN,
            intensity = 0.90f,
            renderMode = BlurRenderMode.MEDIATOR_CONTOUR
        )
        // Center remains identically occluded under head tilt.
        assertEquals(pxNose, tiltedOut.getPixel(oval.centerX().toInt(), oval.centerY().toInt()))
        // Tilted oval should cover symmetric points rotated ±30° equally.
        val rad = Math.toRadians(30.0)
        val dx = (oval.width() * 0.5f * 0.88f) * kotlin.math.cos(rad)
        val dy = (oval.width() * 0.5f * 0.88f) * kotlin.math.sin(rad)
        val symA = tiltedOut.getPixel((oval.centerX() + dx).toInt(), (oval.centerY() + dy).toInt())
        val symB = tiltedOut.getPixel((oval.centerX() - dx).toInt(), (oval.centerY() - dy).toInt())
        assertTrue(
            "Rotated oval feather should remain symmetric (diff=${abs(Color.red(symA) - Color.red(symB))})",
            abs(Color.red(symA) - Color.red(symB)) <= 12
        )

        src.recycle()
        out.recycle()
        tiltedOut.recycle()
    }

    @Test
    fun `median skin tone sampling resists dark hat shadow outlier and preserves warm earthy tone`() {
        val src = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888)
        val c = Canvas(src)
        c.drawColor(Color.rgb(214, 178, 152))
        // Inject harsh dark shadow outlier strip on one edge.
        c.drawRect(0f, 0f, 18f, 120f, Paint().apply { color = Color.rgb(18, 16, 15) })

        val sampled = BlurRenderer.computeSkinToneHazeColor(src, 0, 0, 120, 120)
        val r = Color.red(sampled)
        val g = Color.green(sampled)
        val b = Color.blue(sampled)
        assertTrue("Median skin tone must stay warm (r>=g>=b), got rgb($r,$g,$b)", r >= g && g >= b)
        assertTrue("Dark outlier must not drag R below mid warm tone, got $r", r in 115..145)
        src.recycle()
    }

    @Test
    fun `face affine matrix encodes translation scale roll and yaw foreshortening`() {
        val oval = RectF(100f, 80f, 220f, 240f)
        val mNeutral = BlurRenderer.buildFaceAffineMatrix(oval, rollAngleDeg = 0f, yawAngleDeg = 0f)
        val ptCenter = floatArrayOf(0f, 0f)
        val ptRight = floatArrayOf(1f, 0f)
        mNeutral.mapPoints(ptCenter)
        mNeutral.mapPoints(ptRight)
        assertEquals(oval.centerX(), ptCenter[0], 0.5f)
        assertEquals(oval.centerY(), ptCenter[1], 0.5f)
        assertEquals(oval.right, ptRight[0], 0.5f)

        val mYaw = BlurRenderer.buildFaceAffineMatrix(oval, rollAngleDeg = 0f, yawAngleDeg = 38f)
        val ptYawRight = floatArrayOf(1f, 0f)
        mYaw.mapPoints(ptYawRight)
        val yawHalfW = ptYawRight[0] - oval.centerX()
        assertTrue("Yaw rotation must foreshorten horizontal width, got $yawHalfW vs ${oval.width() * 0.5f}", yawHalfW < oval.width() * 0.5f)
        assertTrue("Yaw foreshortening must stay bounded (>= 0.78x)", yawHalfW >= oval.width() * 0.5f * 0.77f)
    }

    @Test
    fun `sparse nose contour never collapses media mode mask into an isolated nose spot`() {
        val w = 300
        val h = 360
        val src = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(src)
        c.drawColor(Color.rgb(218, 182, 158))
        val faceNorm = RectF(0.30f, 0.25f, 0.70f, 0.72f)
        // High-contrast eye and mouth landmarks far from the nose.
        c.drawCircle(126f, 150f, 10f, Paint().apply { color = Color.rgb(10, 10, 12) })
        c.drawCircle(174f, 150f, 10f, Paint().apply { color = Color.rgb(10, 10, 12) })
        c.drawRect(132f, 212f, 168f, 224f, Paint().apply { color = Color.rgb(188, 42, 46) })

        // Deliberately pass a tiny contour concentrated only around the nose center.
        val tinyNoseContour = listOf(
            android.graphics.PointF(0.48f, 0.48f),
            android.graphics.PointF(0.52f, 0.48f),
            android.graphics.PointF(0.52f, 0.52f),
            android.graphics.PointF(0.48f, 0.52f)
        )
        val frame = SingleLayerFrame(
            trackId = "nose1",
            unifiedBounds = faceNorm,
            contour = tinyNoseContour
        )
        val groups = MultiPersonMaskGrouper.groupSingleLayerFrames(listOf(frame))
        val out = BlurRenderer.renderGroupedMasks(
            source = src,
            groups = groups,
            style = BlurStyle.GAUSSIAN,
            intensity = 0.90f,
            renderMode = BlurRenderMode.MEDIATOR_CONTOUR
        )

        val eyePx = out.getPixel(126, 150)
        val nosePx = out.getPixel(150, 180)
        val mouthPx = out.getPixel(150, 218)
        assertEquals("Left eye must stay fully occluded even with nose-only contour", nosePx, eyePx)
        assertEquals("Mouth must stay fully occluded even with nose-only contour", nosePx, mouthPx)

        src.recycle()
        out.recycle()
    }
}
