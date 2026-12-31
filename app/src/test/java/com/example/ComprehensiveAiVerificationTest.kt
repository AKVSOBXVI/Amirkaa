package com.example

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import com.aistudio.ghaddalbasar.khfpzm.ai.BlurRenderMode
import com.aistudio.ghaddalbasar.khfpzm.ai.FacialReviewStage
import com.aistudio.ghaddalbasar.khfpzm.ai.FacialReviewStatus
import com.aistudio.ghaddalbasar.khfpzm.ai.GroupedBlurRegion
import com.aistudio.ghaddalbasar.khfpzm.ai.MultiFaceTrackMatcher
import com.aistudio.ghaddalbasar.khfpzm.ai.OpticalFlowFaceTracker
import com.aistudio.ghaddalbasar.khfpzm.ai.SensitiveCategory
import com.aistudio.ghaddalbasar.khfpzm.ai.SensitiveContentDetector
import com.aistudio.ghaddalbasar.khfpzm.ai.SensitiveContentPersistenceTracker
import com.aistudio.ghaddalbasar.khfpzm.ai.SingleLayerBlurCoordinator
import com.aistudio.ghaddalbasar.khfpzm.audio.AudioAcousticContext
import com.aistudio.ghaddalbasar.khfpzm.audio.AudioContentAnalyzer
import com.aistudio.ghaddalbasar.khfpzm.audit.BlurMode
import com.aistudio.ghaddalbasar.khfpzm.guard.AiFaceGuard
import com.aistudio.ghaddalbasar.khfpzm.guard.AiFaceGuardAction
import com.aistudio.ghaddalbasar.khfpzm.guard.AiFaceGuardSnapshot
import com.aistudio.ghaddalbasar.khfpzm.guard.FaceGuardObservation
import com.example.ai.BlurRenderer
import com.example.ai.SubjectSpeciesFilter
import com.example.domain.model.DetectedGender
import com.example.domain.model.PersonFilter
import com.example.service.ScreenShieldService
import com.example.shared.ScreenReadAuditCadenceController
import com.example.ui.components.VideoAiPipelineStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComprehensiveAiVerificationTest {

    // 1. Shield Gaussian Blur: uniform equal strength center vs inner-edge + preserves original colors
    @Test
    fun shieldGaussianBlurIsUniformAndPreservesWarmColors() {
        val w = 160
        val h = 160
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val p = Paint()
        // High-frequency red / orange / gray checkerboard across entire patch
        for (y in 0 until h step 8) {
            for (x in 0 until w step 8) {
                val cell = ((x / 8) + (y / 8)) % 3
                p.color = when {
                    y < h / 3 -> if (cell == 0) Color.rgb(220, 48, 36) else Color.rgb(120, 24, 24)
                    y < (h * 2) / 3 -> if (cell == 0) Color.rgb(240, 140, 40) else Color.rgb(130, 70, 20)
                    else -> if (cell == 0) Color.rgb(155, 155, 160) else Color.rgb(85, 85, 90)
                }
                canvas.drawRect(x.toFloat(), y.toFloat(), (x + 8).toFloat(), (y + 8).toFloat(), p)
            }
        }

        val patch = BlurRenderer.createNaturalGaussianPatch(bmp, 0, 0, w, h, intensity = 1.0f)
        assertNotNull("Shield Gaussian patch must be created", patch)
        patch!!

        // Original high-frequency contrast must drop drastically in BOTH center and inner edge
        val origEdgeGrad = meanHorizontalAbsDiff(bmp, 16, 16, 40, 128)
        val blurCenterGrad = meanHorizontalAbsDiff(patch, w / 2 - 20, h / 2 - 20, 40, 40)
        val blurInnerEdgeGrad = meanHorizontalAbsDiff(patch, 12, 16, 32, 128)

        assertTrue("Center blur must strongly flatten details (grad=$blurCenterGrad vs orig=$origEdgeGrad)",
            blurCenterGrad < origEdgeGrad * 0.25f)
        assertTrue("Inner edge blur must strongly flatten details (grad=$blurInnerEdgeGrad vs orig=$origEdgeGrad)",
            blurInnerEdgeGrad < origEdgeGrad * 0.25f)
        // Equal strength: center and inner edge sharpness should stay within a tight band (no radial blur-strength gradient)
        assertTrue("Center and inner edge blur strength must be closely uniform (center=$blurCenterGrad edge=$blurInnerEdgeGrad)",
            abs(blurCenterGrad - blurInnerEdgeGrad) < origEdgeGrad * 0.12f)

        // Color preservation: top region stays redder than middle (orange) and bottom (gray)
        val topPx = patch.getPixel(w / 2, h / 6)
        val midPx = patch.getPixel(w / 2, h / 2)
        val botPx = patch.getPixel(w / 2, (h * 5) / 6)
        assertTrue("Top must retain warm red hue (R=${Color.red(topPx)} B=${Color.blue(topPx)})",
            Color.red(topPx) > Color.blue(topPx) + 45)
        assertTrue("Middle must retain orange hue (R=${Color.red(midPx)} G=${Color.green(midPx)} B=${Color.blue(midPx)})",
            Color.red(midPx) > Color.green(midPx) && Color.green(midPx) > Color.blue(midPx) + 20)
        val topChroma = Color.red(topPx) - Color.blue(topPx)
        val midChroma = Color.red(midPx) - Color.blue(midPx)
        val botChroma = Color.red(botPx) - Color.blue(botPx)
        assertTrue("Warm chroma must fade monotonically from red/orange top to neutral bottom ($topChroma > $midChroma > $botChroma)",
            topChroma >= midChroma && midChroma > botChroma)

        // Pure neutral gray patch must stay neutral with zero fixed warm/brown veil
        val grayBmp = Bitmap.createBitmap(80, 80, Bitmap.Config.ARGB_8888)
        grayBmp.eraseColor(Color.rgb(130, 130, 134))
        val grayPatch = BlurRenderer.createNaturalGaussianPatch(grayBmp, 0, 0, 80, 80, 1.0f)!!
        val gPx = grayPatch.getPixel(40, 40)
        assertTrue("Pure gray Shield patch must remain neutral (|R-B|=${abs(Color.red(gPx) - Color.blue(gPx))})",
            abs(Color.red(gPx) - Color.blue(gPx)) < 10)
        grayBmp.recycle()
        grayPatch.recycle()

        // Mode separation: Shield and Media modes are distinct enums
        assertNotEquals(BlurRenderMode.MEDIATOR_CONTOUR, BlurRenderMode.SHIELD_BOX)

        bmp.recycle()
        patch.recycle()
    }

    // 2. Bright & low lighting adaptation for Media Mode skin-tone haze & Shield color preservation
    @Test
    fun brightAndLowLightingProduceConsistentAdaptation() {
        val bright = Bitmap.createBitmap(80, 80, Bitmap.Config.ARGB_8888)
        bright.eraseColor(Color.rgb(235, 200, 175))
        val dark = Bitmap.createBitmap(80, 80, Bitmap.Config.ARGB_8888)
        dark.eraseColor(Color.rgb(75, 58, 48))

        val brightHaze = BlurRenderer.computeSkinToneHazeColor(bright, 0, 0, 80, 80, false)
        val darkHaze = BlurRenderer.computeSkinToneHazeColor(dark, 0, 0, 80, 80, false)
        assertTrue("Bright lighting should yield brighter Media haze than low lighting",
            luma(brightHaze) > luma(darkHaze) + 15f)

        val brightShield = BlurRenderer.createNaturalGaussianPatch(bright, 0, 0, 80, 80, 1.0f)!!
        val darkShield = BlurRenderer.createNaturalGaussianPatch(dark, 0, 0, 80, 80, 1.0f)!!
        assertTrue("Bright Shield patch preserves brighter luminance than low lighting patch",
            luma(brightShield.getPixel(40, 40)) > luma(darkShield.getPixel(40, 40)) + 90f)

        bright.recycle(); dark.recycle(); brightShield.recycle(); darkShield.recycle()
    }

    // 3. Multi-scenario tracking: close/distant, left/right, roll/yaw, multi-person, full-body, fast video, zero low-conf drift
    @Test
    fun multiScenarioFaceAndBodyTrackingStaysLockedWithoutRandomDrift() {
        val matcher = MultiFaceTrackMatcher(expireAfterMs = 110L)

        // Frame 0: two people (one close/large left, one distant/small right)
        val f0 = matcher.update(
            listOf(RectF(0.10f, 0.20f, 0.36f, 0.56f), RectF(0.68f, 0.32f, 0.80f, 0.48f)),
            nowMs = 0L
        )
        assertEquals(2, f0.size)
        val idLeft = f0[0].trackId
        val idRight = f0[1].trackId
        assertNotEquals(idLeft, idRight)

        // Frame 1: left person moves right rapidly + approaches slightly; right moves left + recedes
        val f1 = matcher.update(
            listOf(RectF(0.15f, 0.21f, 0.45f, 0.61f), RectF(0.63f, 0.33f, 0.73f, 0.47f)),
            nowMs = 33L
        )
        assertEquals(2, f1.size)
        assertEquals(idLeft, f1.first { it.bounds.centerX() < 0.5f }.trackId)
        assertEquals(idRight, f1.first { it.bounds.centerX() > 0.5f }.trackId)

        // Frame 2: right person disappears momentarily -> held stationary inside expire window, zero drift
        val f2 = matcher.update(listOf(RectF(0.15f, 0.21f, 0.45f, 0.61f)), nowMs = 80L)
        val heldRight = f2.firstOrNull { it.trackId == idRight }
        assertNotNull("Briefly occluded face must stay pinned inside grace window", heldRight)
        assertTrue(heldRight!!.isHeldStationary)
        assertEquals(f1.first { it.trackId == idRight }.bounds.centerX(), heldRight.bounds.centerX(), 0.0001f)

        // Frame 3: after expiry window -> stale mask removed cleanly
        val f3 = matcher.update(listOf(RectF(0.15f, 0.21f, 0.45f, 0.61f)), nowMs = 240L)
        assertEquals("Expired face mask must be removed", 1, f3.size)
        assertEquals(idLeft, f3.first().trackId)

        // Low-confidence optical flow MUST refuse to shift rect (prevents random noise drift)
        val flow = OpticalFlowFaceTracker()
        val rect = RectF(0.30f, 0.30f, 0.50f, 0.60f)
        val lowConfShift = flow.shiftRect(
            rect,
            OpticalFlowFaceTracker.FrameDisplacement(
                dxNorm = 0.08f,
                dyNorm = -0.05f,
                confidence = OpticalFlowFaceTracker.MIN_RELIABLE_CONFIDENCE - 0.05f
            )
        )
        assertEquals(rect.left, lowConfShift.left, 0.00001f)
        assertEquals(rect.top, lowConfShift.top, 0.00001f)

        val highConfShift = flow.shiftRect(
            rect,
            OpticalFlowFaceTracker.FrameDisplacement(
                dxNorm = 0.06f,
                dyNorm = 0.02f,
                confidence = OpticalFlowFaceTracker.MIN_RELIABLE_CONFIDENCE + 0.30f
            )
        )
        assertTrue("Reliable optical flow must move the rect forward", highConfShift.left > rect.left + 0.04f)

        // Head rotation/tilt & full-body motion stability in SingleLayerBlurCoordinator
        val coord = SingleLayerBlurCoordinator(holdTimeoutMs = 110L)
        val body0 = coord.step("body_1", RectF(0.25f, 0.15f, 0.55f, 0.88f), 0L, rollAngleDeg = 12f, yawAngleDeg = -18f)
        val body1 = coord.step("body_1", RectF(0.32f, 0.16f, 0.62f, 0.89f), 33L, rollAngleDeg = 18f, yawAngleDeg = -22f)
        assertNotNull(body0); assertNotNull(body1)
        assertTrue("Body mask must follow rightward motion", body1!!.unifiedBounds.centerX() > body0!!.unifiedBounds.centerX())
        assertTrue("Tilt must track smoothly", body1.rollAngleDeg > 12f)
    }

    // 4. Media Mode oval strictly excludes hair/background margins
    @Test
    fun mediaOvalFramesForeheadToChinWithoutShieldHairExpansion() {
        val face = RectF(200f, 200f, 360f, 400f)
        val oval = BlurRenderer.computeForeheadToChinOvalRect(face, 800f, 800f, excludeBeard = false)
        val shield = BlurRenderer.computeShieldFaceAndHairBox(face, 800f, 800f, isMergedGroup = false)
        assertTrue("Shield box covers more hair above forehead than Media oval", shield.top < oval.top)
        assertTrue("Shield box is wider than tight ear-to-ear Media oval", shield.width() > oval.width())
    }

    // 5. Independent Sensitive Content Detection & Auto-Blur (including MEN_ONLY override + conservative metrics)
    @Test
    fun sensitiveContentDetectionOverridesMenOnlyAndAvoidsTightClothingFalsePositives() {
        data class Case(
            val name: String,
            val labels: List<Pair<String, Float>>,
            val nsfwScore: Float?,
            val expectedSensitive: Boolean,
            val expectedCategory: SensitiveCategory
        )

        val bodyBox = RectF(0.25f, 0.18f, 0.65f, 0.82f)
        val faceBox = RectF(0.37f, 0.18f, 0.53f, 0.36f)
        val detector = SensitiveContentDetector()

        val corpus = listOf(
            // Positives
            Case("explicit_nudity", listOf("nudity" to 0.88f, "person" to 0.95f), null, true, SensitiveCategory.NUDITY_EXPLICIT),
            Case("naked_high_conf", listOf("naked" to 0.79f), null, true, SensitiveCategory.NUDITY_EXPLICIT),
            Case("nsfw_model_override", listOf("person" to 0.92f), 0.86f, true, SensitiveCategory.NUDITY_EXPLICIT),
            Case("lingerie_clear", listOf("lingerie" to 0.82f, "person" to 0.90f), null, true, SensitiveCategory.UNDERWEAR_LINGERIE),
            Case("underwear_clear", listOf("underwear" to 0.76f, "person" to 0.88f), null, true, SensitiveCategory.UNDERWEAR_LINGERIE),
            Case("swimwear_no_safe", listOf("bikini" to 0.80f), null, true, SensitiveCategory.REVEALING_CONSERVATIVE),
            // Negatives (must NOT trigger false positives)
            Case("tight_clothing_alone", listOf("tight" to 0.90f, "person" to 0.95f), null, false, SensitiveCategory.NONE),
            Case("fitted_leggings", listOf("fitted" to 0.88f, "leggings" to 0.92f), null, false, SensitiveCategory.NONE),
            Case("sportswear", listOf("sportswear" to 0.91f, "athletic" to 0.85f), null, false, SensitiveCategory.NONE),
            Case("formal_suit", listOf("suit" to 0.95f, "jacket" to 0.90f, "man" to 0.93f), null, false, SensitiveCategory.NONE),
            Case("modest_hijab_abaya", listOf("hijab" to 0.94f, "abaya" to 0.92f), null, false, SensitiveCategory.NONE),
            Case("normal_dress", listOf("dress" to 0.90f, "woman" to 0.93f), null, false, SensitiveCategory.NONE),
            Case("low_conf_noise_nudity", listOf("nudity" to 0.35f, "person" to 0.90f), null, false, SensitiveCategory.NONE),
            Case("low_conf_nsfw", listOf("person" to 0.91f), 0.42f, false, SensitiveCategory.NONE),
            Case("tight_shirt_jeans", listOf("tight" to 0.82f, "shirt" to 0.89f, "jeans" to 0.91f), null, false, SensitiveCategory.NONE)
        )

        var tp = 0; var fp = 0; var tn = 0; var fn = 0
        for (c in corpus) {
            val analysis = SubjectSpeciesFilter.classifyLabels(c.labels)
            val result = detector.evaluateBodyCrop(
                frameBitmap = null,
                faceNormBounds = faceBox,
                bodyNormBounds = bodyBox,
                explicitFlagFromPrimary = false,
                bodyAnalysis = analysis,
                nsfwModelScore = c.nsfwScore
            )
            when {
                result.isSensitive && c.expectedSensitive -> tp++
                result.isSensitive && !c.expectedSensitive -> fp++
                !result.isSensitive && !c.expectedSensitive -> tn++
                else -> fn++
            }
            assertEquals("Case ${c.name} sensitive mismatch", c.expectedSensitive, result.isSensitive)
            assertEquals("Case ${c.name} category mismatch", c.expectedCategory, result.category)
            if (result.isSensitive) {
                assertEquals(BlurMode.BODY, result.overrideBlurMode)
                assertEquals(1.0f, result.requiredBlurIntensity, 0.001f)
                assertTrue("Sensitive blur must be localized, never full-screen", result.isLocalizedRegion)
                assertFalse(SensitiveContentDetector.isFullScreenBox(result.sensitiveNormBounds!!))
            }
        }

        val precision = tp.toFloat() / (tp + fp).coerceAtLeast(1)
        val recall = tp.toFloat() / (tp + fn).coerceAtLeast(1)
        println("SENSITIVE_EVAL: TP=$tp FP=$fp TN=$tn FN=$fn precision=$precision recall=$recall")
        assertEquals(6, tp)
        assertEquals(0, fp)
        assertEquals(9, tn)
        assertEquals(0, fn)

        // Override check under MEN_ONLY: even a female/unknown observation with revealing override MUST be blurred
        val guard = AiFaceGuard()
        val cmds = guard.evaluate(
            AiFaceGuardSnapshot(
                timestampMs = 100L,
                personFilter = PersonFilter.MEN_ONLY,
                observations = listOf(
                    FaceGuardObservation(
                        trackId = 7,
                        normBounds = RectF(0.2f, 0.2f, 0.5f, 0.7f),
                        gender = DetectedGender.FEMALE,
                        isRevealingOverride = true
                    )
                ),
                activeTrackIds = emptyList(),
                activeBounds = emptyMap()
            )
        )
        assertTrue("MEN_ONLY must NOT suppress sensitive-content auto-blur",
            cmds.any { it.action == AiFaceGuardAction.REBLUR_SELECTED_FACE && it.trackId == 7 })

        // Persistence check: hold through 2 missed frames, clear on 3rd clean frame
        val persistence = SensitiveContentPersistenceTracker(confirmClearFrames = 3)
        val pos = detector.evaluateBodyCrop(
            frameBitmap = null,
            faceNormBounds = faceBox,
            bodyNormBounds = bodyBox,
            explicitFlagFromPrimary = false,
            bodyAnalysis = SubjectSpeciesFilter.classifyLabels(listOf("underwear" to 0.85f))
        )
        val neg = detector.evaluateBodyCrop(
            frameBitmap = null,
            faceNormBounds = faceBox,
            bodyNormBounds = bodyBox,
            explicitFlagFromPrimary = false,
            bodyAnalysis = SubjectSpeciesFilter.classifyLabels(listOf("suit" to 0.90f))
        )
        assertTrue(persistence.update(1, pos).isSensitive)
        assertTrue("Clean frame 1 must hold blur", persistence.update(1, neg).isSensitive)
        assertTrue("Clean frame 2 must hold blur", persistence.update(1, neg).isSensitive)
        assertFalse("Clean frame 3 must clear blur", persistence.update(1, neg).isSensitive)
    }

    // 6. Facial Review Stage: never treats any single indicator as conclusive gender proof
    @Test
    fun facialReviewStageNeverTreatsSingleCueAsDecisiveGenderProof() {
        val singleMustache = FacialReviewStage.review(mustacheScore = 0.45f, beardScore = 0f, stubbleTraceScore = 0f)
        assertFalse(singleMustache.isDecisiveGenderProof)
        assertFalse(singleMustache.singleCueClassified)
        assertEquals(DetectedGender.UNKNOWN, singleMustache.resolvedGenderHint)
        assertEquals(FacialReviewStatus.UNCERTAIN_DEFER_TO_USER, singleMustache.reviewStatus)
        assertTrue(FacialReviewStage.shouldDeferToUserSelection(singleMustache))

        val shadowCase = FacialReviewStage.review(
            mustacheScore = 0.30f, beardScore = 0.25f, stubbleTraceScore = 0.20f, shadowLikely = true
        )
        assertEquals(FacialReviewStatus.LIGHTING_SHADOW_UNCERTAIN, shadowCase.reviewStatus)
        assertEquals(DetectedGender.UNKNOWN, shadowCase.resolvedGenderHint)
        assertTrue(FacialReviewStage.shouldDeferToUserSelection(shadowCase))

        val noHair = FacialReviewStage.review(mustacheScore = 0f, beardScore = 0f, stubbleTraceScore = 0f)
        assertTrue(noHair.noVisibleFacialHair)
        assertFalse(noHair.isDecisiveGenderProof)
        assertEquals(FacialReviewStatus.VISUAL_CUES_ABSENT, noHair.reviewStatus)
        assertTrue(FacialReviewStage.shouldDeferToUserSelection(noHair))

        val multiCue = FacialReviewStage.review(mustacheScore = 0.40f, beardScore = 0.50f, stubbleTraceScore = 0.22f)
        assertFalse("Even multi-cue facial review alone is never decisive gender proof", multiCue.isDecisiveGenderProof)
        assertEquals(FacialReviewStatus.VISUAL_CUES_PRESENT, multiCue.reviewStatus)
    }

    // 7. Audio Analysis privacy invariants
    @Test
    fun audioAnalyzerNeverInfersGenderOrIdentityOrTriggersBlurAlone() {
        val analyzer = AudioContentAnalyzer()
        val quiet = ShortArray(512)
        val quietRes = analyzer.analyzeFrame(quiet, nowMs = 0L)
        assertEquals(AudioAcousticContext.QUIET, quietRes.acousticContext)
        assertFalse(quietRes.genderInferredFromVoice)
        assertFalse(quietRes.identityInferredFromVoice)
        assertFalse(quietRes.canTriggerBlurAlone)

        // Synthetic 220Hz tonal wave
        val tone = ShortArray(512) { i ->
            (sin(2.0 * PI * 220.0 * i / 16000.0) * 18000.0).toInt().toShort()
        }
        val toneRes = analyzer.analyzeFrame(tone, nowMs = 50L)
        assertFalse(toneRes.genderInferredFromVoice)
        assertFalse(toneRes.identityInferredFromVoice)
        assertFalse(toneRes.canTriggerBlurAlone)
        assertTrue(
            toneRes.acousticContext == AudioAcousticContext.TONAL_OR_MUSIC ||
                toneRes.acousticContext == AudioAcousticContext.HIGH_ENERGY
        )
    }

    // 8. 1-second screen-read audit cadence + backward compat + AiFaceGuard repairs + status strings
    @Test
    fun screenReadAuditIsOneSecondAndAiFaceGuardCatchesErrorsAndStatusLabelsMatch() {
        assertEquals(1000L, ScreenShieldService.SHIELD_PERIODIC_AUDIT_INTERVAL_MS)
        assertEquals(1800L, ScreenReadAuditCadenceController.DEFAULT_AUDIT_INTERVAL_MS)

        val cadence = ScreenReadAuditCadenceController(auditIntervalMs = ScreenShieldService.SHIELD_PERIODIC_AUDIT_INTERVAL_MS)
        assertTrue(cadence.shouldRunDeepAudit(0L, listOf("face_1")))
        cadence.recordDeepAudit(0L, listOf("face_1"))
        assertFalse(cadence.shouldRunDeepAudit(800L, listOf("face_1")))
        assertTrue(cadence.shouldRunDeepAudit(1000L, listOf("face_1")))

        // Independent second-stage guard catches lag, scale mismatch, and cross-face jump
        val guard = AiFaceGuard()
        val faceA = RectF(0.10f, 0.20f, 0.30f, 0.50f)
        val faceB = RectF(0.60f, 0.20f, 0.80f, 0.50f)
        val issues = guard.evaluate(
            AiFaceGuardSnapshot(
                timestampMs = 500L,
                personFilter = PersonFilter.WOMEN_AND_MEN,
                observations = listOf(
                    FaceGuardObservation(1, faceA, DetectedGender.FEMALE),
                    FaceGuardObservation(2, faceB, DetectedGender.MALE)
                ),
                activeTrackIds = listOf(1),
                activeBounds = mapOf(1 to faceB) // Jumped onto faceB, and faceB missing
            )
        )
        assertTrue(issues.any { it.action == AiFaceGuardAction.REASSIGN_TRACK_MASK && it.trackId == 1 })
        assertTrue(issues.any { it.action == AiFaceGuardAction.REBLUR_SELECTED_FACE && it.trackId == 2 })

        val verified = guard.verifyAfterRepair(
            AiFaceGuardSnapshot(
                timestampMs = 520L,
                personFilter = PersonFilter.WOMEN_AND_MEN,
                observations = listOf(
                    FaceGuardObservation(1, faceA, DetectedGender.FEMALE),
                    FaceGuardObservation(2, faceB, DetectedGender.MALE)
                ),
                activeTrackIds = listOf(1, 2),
                activeBounds = mapOf(1 to faceA, 2 to faceB)
            )
        )
        assertTrue("Repaired snapshot must verify clean", verified.isClean)

        // Exact 4 subtle Arabic status labels
        assertEquals("جارٍ اكتشاف الوجوه", VideoAiPipelineStatus.DETECTING_FACES.labelAr)
        assertEquals("جارٍ تتبع الوجوه", VideoAiPipelineStatus.TRACKING_FACES.labelAr)
        assertEquals("التمويه يعمل", VideoAiPipelineStatus.BLUR_ACTIVE.labelAr)
        assertEquals("جارٍ التحقق من التغطية", VideoAiPipelineStatus.VERIFYING_COVERAGE.labelAr)
    }

    private fun meanHorizontalAbsDiff(bmp: Bitmap, x0: Int, y0: Int, w: Int, h: Int): Float {
        var total = 0f
        var count = 0
        for (y in y0 until (y0 + h).coerceAtMost(bmp.height)) {
            for (x in x0 until (x0 + w - 1).coerceAtMost(bmp.width - 1)) {
                total += abs(luma(bmp.getPixel(x + 1, y)) - luma(bmp.getPixel(x, y)))
                count++
            }
        }
        return if (count > 0) total / count else 0f
    }

    private fun luma(color: Int): Float =
        0.299f * Color.red(color) + 0.587f * Color.green(color) + 0.114f * Color.blue(color)
}
