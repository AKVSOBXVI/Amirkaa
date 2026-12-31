package com.example

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.graphics.RectF
import com.aistudio.ghaddalbasar.khfpzm.ai.FocusedGenderBlurEngine
import com.aistudio.ghaddalbasar.khfpzm.ai.MultiFaceTrackMatcher
import com.aistudio.ghaddalbasar.khfpzm.ai.SingleLayerBlurCoordinator
import com.aistudio.ghaddalbasar.khfpzm.guard.AiFaceGuard
import com.aistudio.ghaddalbasar.khfpzm.guard.AiFaceGuardAction
import com.aistudio.ghaddalbasar.khfpzm.guard.AiFaceGuardSnapshot
import com.aistudio.ghaddalbasar.khfpzm.guard.FaceGuardObservation
import com.example.ai.BlurRenderer
import com.example.domain.model.DetectedGender
import com.example.domain.model.PersonFilter
import com.example.ui.StudioUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MediaFeaturesTrackingStressTest {

    // 1. Media Mode covers eyebrows + eyes + nose + mouth ONLY (excludes forehead, hair, ears, chin)
    @Test
    fun featuresOnlyMaskExcludesForeheadHairEarsAndChin() {
        val face = RectF(0.30f, 0.20f, 0.60f, 0.70f) // w=0.30, h=0.50
        val featurePoints = listOf(
            // Left & right eyebrows (y ~ 0.34)
            PointF(0.36f, 0.34f), PointF(0.42f, 0.33f),
            PointF(0.48f, 0.33f), PointF(0.54f, 0.34f),
            // Left & right eyes (y ~ 0.39)
            PointF(0.37f, 0.39f), PointF(0.53f, 0.39f),
            // Nose bridge & bottom (y ~ 0.43..0.49)
            PointF(0.45f, 0.43f), PointF(0.43f, 0.49f), PointF(0.47f, 0.49f),
            // Mouth corners & lips (y ~ 0.54..0.58)
            PointF(0.40f, 0.56f), PointF(0.50f, 0.56f), PointF(0.45f, 0.54f), PointF(0.45f, 0.58f)
        )

        val featuresBox = FocusedGenderBlurEngine.extractFacialFeaturesMask(
            faceNormBounds = face,
            contour = emptyList(),
            leftEye = PointF(0.37f, 0.39f),
            rightEye = PointF(0.53f, 0.39f),
            featurePoints = featurePoints
        )

        // All real feature points must be completely inside the computed mask
        for (pt in featurePoints) {
            assertTrue("Feature point $pt must be inside features mask $featuresBox",
                pt.x in featuresBox.left..featuresBox.right && pt.y in featuresBox.top..featuresBox.bottom)
        }
        // Forehead & hair above y=0.295 and chin below y=0.64 must remain strictly outside
        assertTrue("Forehead/hair must be excluded (top=${featuresBox.top})", featuresBox.top > face.top + face.height() * 0.18f)
        assertTrue("Chin must be excluded (bottom=${featuresBox.bottom})", featuresBox.bottom < face.bottom - face.height() * 0.11f)
        assertTrue("Ears/sides must be excluded (left=${featuresBox.left}, right=${featuresBox.right})",
            featuresBox.left > face.left + face.width() * 0.08f && featuresBox.right < face.right - face.width() * 0.08f)

        // BlurRenderer features-only oval must stay strictly smaller than forehead-to-chin & Shield hair box
        val pxFeatures = RectF(featuresBox.left * 1000f, featuresBox.top * 1000f, featuresBox.right * 1000f, featuresBox.bottom * 1000f)
        val pxFace = RectF(face.left * 1000f, face.top * 1000f, face.right * 1000f, face.bottom * 1000f)
        val featuresOval = BlurRenderer.computeFeaturesOnlyOvalRect(pxFeatures, 1000f, 1000f)
        val fullFaceOval = BlurRenderer.computeForeheadToChinOvalRect(pxFace, 1000f, 1000f, excludeBeard = false)
        val shieldBox = BlurRenderer.computeShieldFaceAndHairBox(pxFace, 1000f, 1000f, isMergedGroup = false)
        assertTrue("Features-only oval must stay below forehead-to-chin top", featuresOval.top > fullFaceOval.top + 40f)
        assertTrue("Features-only oval must stay above chin bottom", featuresOval.bottom < fullFaceOval.bottom - 35f)
        assertTrue("Shield box must remain untouched and larger than features oval",
            shieldBox.height() > featuresOval.height() * 1.6f)
    }

    // 2. Continuous tracking across move -> zoom -> stop -> resume (NEVER disappears when stopped or moving)
    @Test
    fun continuousTrackingStaysLockedWhenMovingStoppedZoomingAndResuming() {
        val matcher = MultiFaceTrackMatcher(expireAfterMs = 110L)
        val coord = SingleLayerBlurCoordinator(holdTimeoutMs = 110L)

        // Start moving right (frames 0..10)
        var trackId = ""
        var prevCx = 0f
        for (i in 0..10) {
            val cx = 0.25f + i * 0.02f
            val r = RectF(cx - 0.08f, 0.30f, cx + 0.08f, 0.50f)
            val m = matcher.update(listOf(r), i * 33L)
            assertEquals("Mask must stay visible while moving (frame $i)", 1, m.size)
            if (trackId.isEmpty()) trackId = m[0].trackId else assertEquals(trackId, m[0].trackId)
            val stepped = coord.step(trackId, m[0].bounds, i * 33L)
            assertNotNull(stepped)
            if (i > 0) assertTrue("Mask must follow rightward motion", stepped!!.unifiedBounds.centerX() >= prevCx)
            prevCx = stepped!!.unifiedBounds.centerX()
        }

        // Approach camera (scale up)
        val approachStart = coord.step(trackId, RectF(0.45f - 0.08f, 0.30f, 0.45f + 0.08f, 0.50f), 363L)!!
        val approachEnd = coord.step(trackId, RectF(0.45f - 0.14f, 0.22f, 0.45f + 0.14f, 0.58f), 429L)!!
        assertTrue("Mask must grow when approaching", approachEnd.unifiedBounds.width() > approachStart.unifiedBounds.width() + 0.05f)

        // Recede (scale down)
        val recedeEnd = coord.step(trackId, RectF(0.45f - 0.07f, 0.31f, 0.45f + 0.07f, 0.49f), 528L)!!
        assertTrue("Mask must shrink when receding", recedeEnd.unifiedBounds.width() < approachEnd.unifiedBounds.width() - 0.05f)

        // Stop completely (frames 20..35): MUST STAY VISIBLE AND FROZEN OVER FEATURES
        val stopBounds = RectF(0.45f - 0.07f, 0.31f, 0.45f + 0.07f, 0.49f)
        val firstStop = coord.step(trackId, stopBounds, 600L)!!
        for (k in 1..15) {
            val tMs = 600L + k * 33L
            val m = matcher.update(listOf(stopBounds), tMs)
            assertEquals("Mask must NEVER disappear when stopped (step $k)", 1, m.size)
            assertEquals(trackId, m[0].trackId)
            val s = coord.step(trackId, m[0].bounds, tMs)!!
            assertEquals("Mask must stay locked still when stopped", firstStop.unifiedBounds.centerX(), s.unifiedBounds.centerX(), 0.002f)
            assertEquals("Mask must stay locked still vertically", firstStop.unifiedBounds.centerY(), s.unifiedBounds.centerY(), 0.002f)
        }

        // Resume moving left immediately
        val resumed = coord.step(trackId, RectF(0.32f - 0.07f, 0.31f, 0.32f + 0.07f, 0.49f), 1160L)!!
        assertTrue("Mask must resume leftward tracking immediately", resumed.unifiedBounds.centerX() < firstStop.unifiedBounds.centerX() - 0.05f)
    }

    // 3. Long 300-frame (10s @ 30fps) multi-face stress benchmark measuring real latency & stability
    @Test
    fun longMultiFaceStressTestReportsLatencyAndZeroIdSwaps() {
        val matcher = MultiFaceTrackMatcher(expireAfterMs = 110L)
        val coords = HashMap<String, SingleLayerBlurCoordinator>()
        val guard = AiFaceGuard(holdGraceMs = 180L)
        val frameDurationsUs = ArrayList<Long>(300)
        var swaps = 0
        var activeDrops = 0
        val initialIds = ArrayList<String>()

        for (frame in 0 until 300) {
            val tMs = frame * 33L
            val p = frame / 300f
            // 3 separated people moving smoothly at different speeds & oscillating scale
            val f1x = 0.16f + 0.06f * sin(p * 12.0).toFloat()
            val f2x = 0.50f + 0.08f * sin(p * 18.0 + 1.1).toFloat()
            val f3x = 0.82f + 0.05f * sin(p * 10.0 + 2.2).toFloat()
            val f1 = RectF(f1x - 0.06f, 0.28f, f1x + 0.06f, 0.46f)
            val f2 = RectF(f2x - 0.07f, 0.25f, f2x + 0.07f, 0.47f)
            val f3 = RectF(f3x - 0.05f, 0.32f, f3x + 0.05f, 0.48f)

            val t0 = System.nanoTime()
            val matched = matcher.update(listOf(f1, f2, f3), tMs)
            val obs = ArrayList<FaceGuardObservation>(3)
            val activeIds = ArrayList<Int>(3)
            val activeBounds = HashMap<Int, RectF>(3)

            if (matched.size != 3) activeDrops++
            val sortedByX = matched.sortedBy { it.bounds.centerX() }
            if (frame == 0) {
                sortedByX.forEach { initialIds.add(it.trackId) }
            } else if (sortedByX.size == 3) {
                for (i in 0..2) if (sortedByX[i].trackId != initialIds[i]) swaps++
            }

            for (m in matched) {
                val c = coords.getOrPut(m.trackId) { SingleLayerBlurCoordinator(holdTimeoutMs = 110L) }
                val s = c.step(m.trackId, m.bounds, tMs)!!
                val num = m.trackId.substringAfter("face_").toInt()
                activeIds.add(num)
                activeBounds[num] = s.unifiedBounds
                obs.add(FaceGuardObservation(num, m.bounds, DetectedGender.UNKNOWN, isRevealingOverride = true))
            }
            guard.evaluate(AiFaceGuardSnapshot(tMs, PersonFilter.WOMEN_AND_MEN, obs, activeIds, activeBounds))
            frameDurationsUs.add((System.nanoTime() - t0) / 1_000L)
        }

        val sortedUs = frameDurationsUs.sorted()
        val avgMs = sortedUs.average() / 1000.0
        val p95Ms = sortedUs[(sortedUs.size * 95) / 100] / 1000.0
        val maxMs = sortedUs.last() / 1000.0
        println("STRESS_TRACK_BENCH: frames=300 faces=3 avgMs=${"%.3f".format(avgMs)} p95Ms=${"%.3f".format(p95Ms)} maxMs=${"%.3f".format(maxMs)} swaps=$swaps drops=$activeDrops")

        assertEquals("Zero cross-face ID swaps allowed across 300 frames", 0, swaps)
        assertEquals("Zero dropped active tracks allowed across 300 frames", 0, activeDrops)
        assertTrue("Average tracking+guard latency must stay comfortably under 5ms on JVM (got $avgMs ms)", avgMs < 5.0)
    }

    // 4. Second-stage AiFaceGuard catches incomplete feature coverage and verifies clean after fix
    @Test
    fun aiFaceGuardCatchesClippedFeaturesRegionAndRepairsImmediately() {
        val guard = AiFaceGuard()
        val requiredFeatures = RectF(0.30f, 0.30f, 0.50f, 0.50f)
        val clippedMask = RectF(0.30f, 0.35f, 0.50f, 0.45f) // misses eyebrows top & mouth bottom!

        val issues = guard.evaluate(
            AiFaceGuardSnapshot(
                timestampMs = 100L,
                personFilter = PersonFilter.WOMEN_AND_MEN,
                observations = listOf(FaceGuardObservation(1, requiredFeatures, DetectedGender.FEMALE)),
                activeTrackIds = listOf(1),
                activeBounds = mapOf(1 to clippedMask)
            )
        )
        assertTrue("Guard must flag clipped eyebrows/mouth as RESIZE_MASK_TO_FACE",
            issues.any { it.action == AiFaceGuardAction.RESIZE_MASK_TO_FACE && it.reason == "mask_incomplete_feature_coverage" })

        val clean = guard.verifyAfterRepair(
            AiFaceGuardSnapshot(
                timestampMs = 116L,
                personFilter = PersonFilter.WOMEN_AND_MEN,
                observations = listOf(FaceGuardObservation(1, requiredFeatures, DetectedGender.FEMALE)),
                activeTrackIds = listOf(1),
                activeBounds = mapOf(1 to requiredFeatures)
            )
        )
        assertTrue(clean.isClean)
    }

    // 5. Post-capture review flag defaults safely off
    @Test
    fun studioUiStateCaptureReviewFlagDefaultsFalse() {
        val state = StudioUiState()
        assertFalse(state.pendingCaptureReview)
        val reviewing = state.copy(pendingCaptureReview = true)
        assertTrue(reviewing.pendingCaptureReview)
        val confirmed = reviewing.copy(pendingCaptureReview = false)
        assertFalse(confirmed.pendingCaptureReview)
    }

    // 6. Varying lighting check for Media features-only skin haze adaptation & Shield color-preserving patch
    @Test
    fun shieldAndMediaKeepDistinctBehaviorAcrossLightingLevels() {
        val dark = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(65, 50, 42)) }
        val bright = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(230, 198, 174)) }

        val shieldDark = BlurRenderer.createNaturalGaussianPatch(dark, 0, 0, 64, 64, 1.0f)!!
        val shieldBright = BlurRenderer.createNaturalGaussianPatch(bright, 0, 0, 64, 64, 1.0f)!!
        assertTrue("Shield keeps original brightness difference",
            Color.red(shieldBright.getPixel(32, 32)) > Color.red(shieldDark.getPixel(32, 32)) + 120)

        val mediaDark = BlurRenderer.computeSkinToneHazeColor(dark, 0, 0, 64, 64, false)
        val mediaBright = BlurRenderer.computeSkinToneHazeColor(bright, 0, 0, 64, 64, false)
        assertTrue("Media haze adapts gently to lighting (bright=${Color.red(mediaBright)} dark=${Color.red(mediaDark)})",
            Color.red(mediaBright) > Color.red(mediaDark))

        dark.recycle(); bright.recycle(); shieldDark.recycle(); shieldBright.recycle()
    }
}
