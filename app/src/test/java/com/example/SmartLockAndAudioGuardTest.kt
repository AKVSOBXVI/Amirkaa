package com.example

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import com.aistudio.ghaddalbasar.khfpzm.ai.BlurRenderMode
import com.aistudio.ghaddalbasar.khfpzm.ai.FacialStructureCues
import com.aistudio.ghaddalbasar.khfpzm.ai.FemaleAppearanceAuditor
import com.aistudio.ghaddalbasar.khfpzm.ai.GroupedBlurRegion
import com.aistudio.ghaddalbasar.khfpzm.ai.MaleAppearanceAuditor
import com.aistudio.ghaddalbasar.khfpzm.ai.SingleLayerFrame
import com.aistudio.ghaddalbasar.khfpzm.ai.SmartLockState
import com.aistudio.ghaddalbasar.khfpzm.ai.SmartLockTracker
import com.aistudio.ghaddalbasar.khfpzm.audio.AudioAlertLevel
import com.aistudio.ghaddalbasar.khfpzm.audio.AudioContentAnalyzer
import com.example.ai.BlurRenderer
import com.example.domain.model.AudioSensitivity
import com.example.domain.model.BlurStyle
import com.example.shared.AdaptiveResolutionController
import com.example.ui.components.VideoTrackedKeyframe
import com.example.ui.components.interpolateVideoMasks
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
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SmartLockAndAudioGuardTest {

    @Test
    fun `smart lock stays pinned to chosen face across occlusion and multi person crossing`() {
        val tracker = SmartLockTracker(maxConsecutiveMissFrames = 5)
        tracker.lock(trackId = 10, initialBounds = RectF(0.18f, 0.25f, 0.34f, 0.48f), nowMs = 1_000L)

        val p1 = SingleLayerFrame("10", RectF(0.20f, 0.25f, 0.36f, 0.48f))
        val p2 = SingleLayerFrame("20", RectF(0.70f, 0.25f, 0.86f, 0.48f))

        val out1 = tracker.step(listOf(p1, p2), nowMs = 1_033L, blurOthers = true)
        assertEquals(SmartLockState.LOCKED, out1.state)
        assertEquals(10, out1.lockedTrackId)
        assertNotNull(out1.lockedFrame)
        assertEquals(1, out1.otherFrames.size)
        assertEquals("20", out1.otherFrames[0].trackId)

        // When blurOthers=false, only locked face stays returned.
        val outOnly = tracker.step(listOf(p1, p2), nowMs = 1_066L, blurOthers = false)
        assertEquals(SmartLockState.LOCKED, outOnly.state)
        assertTrue(outOnly.otherFrames.isEmpty())

        // Simulate recycled ID 10 teleporting onto the distant right-hand person -> MUST reject jump!
        val recycledFar = SingleLayerFrame("10", RectF(0.72f, 0.25f, 0.88f, 0.48f))
        val outTeleport = tracker.step(listOf(recycledFar), nowMs = 1_100L, blurOthers = true)
        assertEquals(SmartLockState.HOLDING_OCCLUDED, outTeleport.state)
        assertNotNull(outTeleport.lockedFrame)
        assertTrue(
            "Smart lock must NEVER jump onto distant person",
            outTeleport.lockedFrame!!.unifiedBounds.centerX() < 0.45f
        )

        // Brief occlusion holds for up to maxConsecutiveMissFrames, then releases cleanly.
        var lastHold = outTeleport
        for (i in 2..5) {
            lastHold = tracker.step(emptyList(), nowMs = 1_100L + i * 33L, blurOthers = true)
            assertEquals(SmartLockState.HOLDING_OCCLUDED, lastHold.state)
            assertNotNull(lastHold.lockedFrame)
        }
        val released = tracker.step(emptyList(), nowMs = 1_400L, blurOthers = true)
        assertEquals(SmartLockState.WAITING_TARGET, released.state)
        assertNull(released.lockedFrame)
        assertNull(released.lockedTrackId)

        // Manual unlock clears immediately.
        tracker.lock(trackId = 7, initialBounds = RectF(0.4f, 0.3f, 0.6f, 0.6f), nowMs = 2_000L)
        assertTrue(tracker.isLocked)
        tracker.unlock()
        assertFalse(tracker.isLocked)
        assertEquals(SmartLockState.UNLOCKED, tracker.currentState)
    }

    @Test
    fun `shield mode natural hazy box differs from media mode uniform organic oval`() {
        val w = 260
        val h = 260
        val src = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(src)
        // Bright warm background on left half, deep cool tint on right half inside face box.
        c.drawColor(Color.rgb(230, 232, 235))
        c.drawRect(70f, 60f, 130f, 200f, Paint().apply { color = Color.rgb(235, 190, 145) })
        c.drawRect(130f, 60f, 190f, 200f, Paint().apply { color = Color.rgb(55, 70, 95) })

        val bounds = RectF(0.28f, 0.24f, 0.72f, 0.76f)
        val baseGroup = GroupedBlurRegion(
            groupId = "face_1",
            memberIds = listOf("1"),
            bounds = bounds
        )

        val mediaOvalBmp = BlurRenderer.renderGroupedMasks(
            source = src,
            groups = listOf(baseGroup),
            style = BlurStyle.GAUSSIAN,
            intensity = 0.85f,
            renderMode = BlurRenderMode.MEDIATOR_CONTOUR
        )
        val shieldBoxWithChrome = BlurRenderer.renderGroupedMasks(
            source = src,
            groups = listOf(baseGroup),
            style = BlurStyle.GAUSSIAN,
            intensity = 0.85f,
            renderMode = BlurRenderMode.SHIELD_BOX,
            showSmartLockChrome = true
        )
        val shieldBoxNoChrome = BlurRenderer.renderGroupedMasks(
            source = src,
            groups = listOf(baseGroup),
            style = BlurStyle.GAUSSIAN,
            intensity = 0.85f,
            renderMode = BlurRenderMode.SHIELD_BOX,
            showSmartLockChrome = false
        )
        val smartLockBmp = BlurRenderer.renderGroupedMasks(
            source = src,
            groups = listOf(baseGroup.copy(isSmartLocked = true)),
            style = BlurStyle.GAUSSIAN,
            intensity = 0.85f,
            renderMode = BlurRenderMode.SHIELD_BOX,
            showSmartLockChrome = true
        )

        // Locked Media Mode (@media_face_mask / MEDIATOR_CONTOUR) produces a completely uniform organic oval core (left == right).
        val mdLeft = mediaOvalBmp.getPixel(105, 130)
        val mdRight = mediaOvalBmp.getPixel(155, 130)
        assertEquals("Media organic oval core must be completely uniform", mdLeft, mdRight)

        // Locked Shield Mode (@shield_blur_overlay / SHIELD_BOX) produces a very dense soft Gaussian blurred box (left != right, heavily softened).
        val shLeft = shieldBoxWithChrome.getPixel(95, 130)
        val shRight = shieldBoxWithChrome.getPixel(165, 130)
        assertNotEquals("Shield dense blurred box must retain soft natural gradient, not flat fill", shLeft, shRight)
        assertTrue("Shield dense box must heavily compress raw warm/cool contrast", abs(Color.red(shLeft) - Color.red(shRight)) < 60)

        // Smart Lock renders dense blurred box distinct from Media organic oval.
        assertNotEquals(mediaOvalBmp.getPixel(95, 130), smartLockBmp.getPixel(95, 130))
        // Check subtle chrome corner pixels differ from untouched background above top edge (badge area).
        var chromePixels = 0
        for (y in 18 until 58 step 2) {
            for (x in 80 until 180 step 2) {
                if (smartLockBmp.getPixel(x, y) != src.getPixel(x, y)) chromePixels++
            }
        }
        assertTrue("Smart Lock badge/corners must render visibly above target", chromePixels > 10)

        // Verify subtle soft green tracking corner/border chrome renders when showSmartLockChrome = true and hides when false.
        fun countGreenChrome(bmp: Bitmap): Int {
            var count = 0
            for (y in 20 until 215 step 2) {
                for (x in 50 until 210 step 2) {
                    val px = bmp.getPixel(x, y)
                    if (px != src.getPixel(x, y) && Color.green(px) > Color.red(px) + 20 && Color.green(px) > Color.blue(px) + 10) {
                        count++
                    }
                }
            }
            return count
        }
        assertTrue("Shield box must render green tracking corners/badge when toggle is ON", countGreenChrome(shieldBoxWithChrome) > 8)
        assertEquals("Shield box must hide green tracking corners/badge when toggle is OFF", 0, countGreenChrome(shieldBoxNoChrome))

        src.recycle()
        mediaOvalBmp.recycle()
        shieldBoxWithChrome.recycle()
        shieldBoxNoChrome.recycle()
        smartLockBmp.recycle()
    }

    @Test
    fun `natural feathered shield patch has transparent feathered corners and non solid interior`() {
        val src = Bitmap.createBitmap(240, 240, Bitmap.Config.ARGB_8888)
        val c = Canvas(src)
        c.drawColor(Color.rgb(20, 24, 30))
        c.drawRect(60f, 60f, 120f, 180f, Paint().apply { color = Color.rgb(235, 195, 155) })
        c.drawRect(120f, 60f, 180f, 180f, Paint().apply { color = Color.rgb(65, 95, 130) })

        val patch = BlurRenderer.createNaturalFeatheredBoxBitmap(
            source = src,
            left = 60,
            top = 60,
            safeW = 120,
            safeH = 120,
            intensity = 0.85f,
            grayscale = false,
            rollAngleDeg = 0f,
            isMergedGroup = false
        )
        assertNotNull(patch)
        val bmp = patch!!
        assertEquals("Outer corner of feathered shield patch must fade to transparent", 0, Color.alpha(bmp.getPixel(0, 0)))
        val cxLeft = bmp.getPixel(bmp.width / 3, bmp.height / 2)
        val cxRight = bmp.getPixel((bmp.width * 2) / 3, bmp.height / 2)
        assertTrue("Center of feathered shield patch must remain opaque", Color.alpha(cxLeft) > 220)
        assertNotEquals("Natural hazy shield patch must not flatten to a solid color", cxLeft, cxRight)

        bmp.recycle()
        src.recycle()
    }

    @Test
    fun `female and male auditors obey independent threshold overrides without cross effect`() {
        val femaleCues = FacialStructureCues(
            faceAspectRatio = 1.25f,
            jawToFaceWidthRatio = 0.74f,
            chinSharpnessRatio = 0.36f,
            browToEyeSpacingRatio = 0.11f,
            landmarksAvailable = true
        )
        val femaleLoose = FemaleAppearanceAuditor.audit(
            cues = femaleCues,
            facialHairScore = 0.0f,
            modelFemaleProbability = 0.45f,
            thresholdOverride = 0.42f
        )
        val femaleStrict = FemaleAppearanceAuditor.audit(
            cues = femaleCues,
            facialHairScore = 0.0f,
            modelFemaleProbability = 0.45f,
            thresholdOverride = 0.72f
        )
        assertTrue("Lower female threshold must allow match", femaleLoose.isMatch)
        assertFalse("Higher female threshold must block match", femaleStrict.isMatch)

        val maleCues = FacialStructureCues(
            faceAspectRatio = 1.20f,
            jawToFaceWidthRatio = 0.88f,
            chinSharpnessRatio = 0.52f,
            browToEyeSpacingRatio = 0.065f,
            noseToFaceRatio = 0.27f,
            landmarksAvailable = true
        )
        val maleLoose = MaleAppearanceAuditor.audit(
            cues = maleCues,
            facialHairScore = 0.0f,
            modelMaleProbability = 0.44f,
            thresholdOverride = 0.42f
        )
        val maleStrict = MaleAppearanceAuditor.audit(
            cues = maleCues,
            facialHairScore = 0.0f,
            modelMaleProbability = 0.44f,
            thresholdOverride = 0.72f
        )
        assertTrue("Lower male threshold must allow match", maleLoose.isMatch)
        assertFalse("Higher male threshold must block match", maleStrict.isMatch)
    }

    @Test
    fun `exclude beard tightens oval bottom above jawline`() {
        val face = RectF(100f, 100f, 220f, 260f)
        val fullOval = BlurRenderer.computeForeheadToChinOvalRect(face, 400f, 400f, excludeBeard = false)
        val beardExcludedOval = BlurRenderer.computeForeheadToChinOvalRect(face, 400f, 400f, excludeBeard = true)
        assertEquals(fullOval.top, beardExcludedOval.top, 0.01f)
        assertTrue("Excluding beard must raise bottom oval boundary", beardExcludedOval.bottom < fullOval.bottom)
    }

    @Test
    fun `audio content analyzer stays quiet on silence ignores spikes and triggers on sustained vocal tone`() {
        val analyzer = AudioContentAnalyzer(sampleRateHz = 16_000, cooldownMs = 4_000L)
        val silence = ShortArray(1600) { 0 }
        val q = analyzer.analyzeFrame(silence, sensitivity = AudioSensitivity.MEDIUM, nowMs = 1_000L)
        assertEquals(AudioAlertLevel.QUIET, q.alertLevel)
        assertFalse(q.shouldTriggerAction)

        // Generate 220Hz loud tonal sine wave (simulating loud singing/vocal/melody burst).
        val loudTone = ShortArray(1600) { i ->
            (sin(2.0 * PI * 220.0 * i / 16_000.0) * 20_000.0).toInt().toShort()
        }

        // Single brief frame spike must NOT immediately trigger alert action.
        val spike = analyzer.analyzeFrame(loudTone, sensitivity = AudioSensitivity.MEDIUM, nowMs = 1_100L)
        assertFalse("Single brief spike must not trigger action", spike.shouldTriggerAction)

        // Sustained frames cross hysteresis threshold and trigger once.
        var triggeredCount = 0
        for (frameIdx in 1..6) {
            val res = analyzer.analyzeFrame(
                loudTone,
                sensitivity = AudioSensitivity.MEDIUM,
                nowMs = 1_100L + frameIdx * 100L,
                isMediaPlaying = true
            )
            if (res.shouldTriggerAction) triggeredCount++
        }
        assertEquals("Cooldown debounce must trigger exactly once inside 4s window", 1, triggeredCount)

        // After cooldown elapses, sustained alert can trigger again.
        val afterCooldown = analyzer.analyzeFrame(
            loudTone,
            sensitivity = AudioSensitivity.MEDIUM,
            nowMs = 5_500L,
            isMediaPlaying = true
        )
        assertEquals(AudioAlertLevel.ALERT, afterCooldown.alertLevel)
        assertTrue(afterCooldown.shouldTriggerAction)
    }

    @Test
    fun `adaptive resolution controller lowers width during fast scroll and recovers when settled`() {
        val controller = AdaptiveResolutionController(baseWidth = 960, minWidth = 384)
        assertEquals(960, controller.currentWidth)

        val scrolled = controller.recommendWidth(lastInferenceMs = 25L, motionSpeedNorm = 0.85f)
        assertTrue(
            "Fast scrolling must step down internal detection width immediately",
            scrolled <= AdaptiveResolutionController.FAST_SCROLL_MAX_WIDTH
        )

        var recovered = scrolled
        repeat(6) {
            recovered = controller.recommendWidth(lastInferenceMs = 18L, motionSpeedNorm = 0.02f)
        }
        assertEquals("Settled fast inference must restore crisp full resolution", 960, recovered)
    }

    @Test
    fun `video keyframe interpolation smoothly tracks moving identity and separates distant targets`() {
        val f0 = VideoTrackedKeyframe(
            timestampMs = 0L,
            groups = listOf(
                GroupedBlurRegion("1", listOf("1"), RectF(0.10f, 0.20f, 0.26f, 0.44f), rollAngleDeg = 0f),
                GroupedBlurRegion("2", listOf("2"), RectF(0.70f, 0.20f, 0.86f, 0.44f), rollAngleDeg = 0f)
            ),
            colorsByGroupId = mapOf("1" to Color.rgb(122, 111, 103), "2" to Color.rgb(122, 111, 103))
        )
        val f1 = VideoTrackedKeyframe(
            timestampMs = 1_000L,
            groups = listOf(
                GroupedBlurRegion("1", listOf("1"), RectF(0.20f, 0.20f, 0.36f, 0.44f), rollAngleDeg = 10f),
                GroupedBlurRegion("2", listOf("2"), RectF(0.70f, 0.30f, 0.86f, 0.54f), rollAngleDeg = -6f)
            ),
            colorsByGroupId = mapOf("1" to Color.rgb(138, 122, 110), "2" to Color.rgb(122, 111, 103))
        )

        val (midGroups, _) = interpolateVideoMasks(listOf(f0, f1), 500L)
        assertEquals(2, midGroups.size)
        val g1 = midGroups.first { it.groupId == "1" }
        val g2 = midGroups.first { it.groupId == "2" }
        assertEquals(0.15f, g1.bounds.left, 0.005f)
        assertEquals(5f, g1.rollAngleDeg, 0.2f)
        assertEquals(0.25f, g2.bounds.top, 0.005f)
        assertEquals(-3f, g2.rollAngleDeg, 0.2f)
    }

    @Test
    fun `female auditor fast-rejects facial hair and zero-lag vanish defaults stay tight`() {
        val cues = FacialStructureCues(
            faceAspectRatio = 1.24f,
            jawToFaceWidthRatio = 0.74f,
            chinSharpnessRatio = 0.35f,
            browToEyeSpacingRatio = 0.11f,
            landmarksAvailable = true,
            hasLongHair = true
        )
        val rejected = FemaleAppearanceAuditor.audit(
            cues = cues,
            facialHairScore = 0.12f,
            modelFemaleProbability = 0.99f,
            femaleVoiceScore = 0.99f
        )
        assertFalse(rejected.isMatch)
        assertTrue(rejected.hasDenseFacialHair)
        assertEquals(0, rejected.matchedCueCount)
        assertFalse(rejected.femaleVoiceApplied)

        val matched = FemaleAppearanceAuditor.audit(
            cues = cues,
            facialHairScore = 0.0f,
            modelFemaleProbability = 0.42f
        )
        assertTrue("Tightened female cue weights must confirm clean multi-cue female face promptly", matched.isMatch)
        assertTrue(SmartLockTracker.DEFAULT_MAX_MISS_FRAMES <= 4)
        assertTrue(com.aistudio.ghaddalbasar.khfpzm.ai.SingleLayerBlurCoordinator.DEFAULT_HOLD_TIMEOUT_MS <= 150L)
    }

    @Test
    fun `facial detail analyzer separates mustache and beard traces and enforces male priority on partial hair`() {
        val pixels = IntArray(128 * 128) { Color.rgb(215, 178, 150) } // clean uniform warm skin
        val cleanReport = com.example.ai.FacialDetailAnalyzer.analyze128x128Pixels(pixels)
        assertFalse("Clean skin must not report facial hair trace", cleanReport.hasAnyFacialHairTrace)
        assertTrue(cleanReport.lowerFaceMaleCueScore <= 0.08f)

        // Add subtle dark mustache band over upper lip only (y in 74..86, x in 46..82).
        for (y in 74..86) {
            for (x in 46..82) {
                pixels[y * 128 + x] = if ((x + y) % 2 == 0) Color.rgb(52, 42, 36) else Color.rgb(88, 70, 58)
            }
        }
        val mustacheReport = com.example.ai.FacialDetailAnalyzer.analyze128x128Pixels(pixels)
        assertTrue("Upper-lip mustache trace must be detected", mustacheReport.mustacheTraceScore >= 0.09f)
        assertTrue(mustacheReport.hasAnyFacialHairTrace)

        val neutralCues = FacialStructureCues(
            faceAspectRatio = 1.24f,
            jawToFaceWidthRatio = null,
            chinSharpnessRatio = null,
            browToEyeSpacingRatio = null,
            landmarksAvailable = false
        )
        val malePartial = MaleAppearanceAuditor.audit(
            cues = neutralCues,
            facialHairScore = 0.14f,
            modelMaleProbability = 0.45f,
            shadowLikely = false
        )
        assertTrue("Partial facial hair trace (0.14) must confirm male priority", malePartial.hasFacialHairCue)
        assertTrue(malePartial.isMatch)

        val femaleBlocked = FemaleAppearanceAuditor.audit(
            cues = neutralCues,
            facialHairScore = 0.14f,
            modelFemaleProbability = 0.96f
        )
        assertFalse("Partial facial hair trace (0.14) must reject female auditor", femaleBlocked.isMatch)
        assertTrue(femaleBlocked.hasDenseFacialHair)
    }

    @Test
    fun `skin tone haze sampling adapts to warm surrounding skin tone while keeping media mask uniform`() {
        val warmSrc = Bitmap.createBitmap(160, 160, Bitmap.Config.ARGB_8888)
        Canvas(warmSrc).drawColor(Color.rgb(220, 172, 136))
        val deepSrc = Bitmap.createBitmap(160, 160, Bitmap.Config.ARGB_8888)
        Canvas(deepSrc).drawColor(Color.rgb(112, 82, 64))

        val warmSample = BlurRenderer.computeSkinToneHazeColor(warmSrc, 20, 20, 120, 120)
        val deepSample = BlurRenderer.computeSkinToneHazeColor(deepSrc, 20, 20, 120, 120)
        assertTrue(
            "Warm surrounding skin tone must produce noticeably lighter/warmer haze than deep skin tone",
            Color.red(warmSample) > Color.red(deepSample) + 12
        )
        warmSrc.recycle()
        deepSrc.recycle()
    }

    @Test
    fun `live stream blur service exposes distinct lens and render mode toggles`() {
        val initialLens = com.example.service.LiveStreamBlurService.isFrontCameraFlow.value
        com.example.service.LiveStreamBlurService.toggleCamera()
        assertNotEquals(initialLens, com.example.service.LiveStreamBlurService.isFrontCameraFlow.value)
        com.example.service.LiveStreamBlurService.toggleCamera()
        assertEquals(initialLens, com.example.service.LiveStreamBlurService.isFrontCameraFlow.value)

        com.example.service.LiveStreamBlurService.setRenderMode(BlurRenderMode.SHIELD_BOX)
        assertEquals(BlurRenderMode.SHIELD_BOX, com.example.service.LiveStreamBlurService.renderModeFlow.value)
        com.example.service.LiveStreamBlurService.setRenderMode(BlurRenderMode.MEDIATOR_CONTOUR)
        assertEquals(BlurRenderMode.MEDIATOR_CONTOUR, com.example.service.LiveStreamBlurService.renderModeFlow.value)
    }

    @Test
    fun `female eye lash and lip definition cues help only female auditor and reject facial hair`() {
        val pixels = IntArray(128 * 128) { Color.rgb(218, 182, 158) }
        // Crisp dark upper eye/lash bands.
        for (y in 38..46) {
            for (x in 30..54) pixels[y * 128 + x] = if (y == 41 || y == 42) Color.rgb(24, 20, 20) else Color.rgb(218, 182, 158)
            for (x in 74..98) pixels[y * 128 + x] = if (y == 41 || y == 42) Color.rgb(24, 20, 20) else Color.rgb(218, 182, 158)
        }
        // Defined rose lip contour band.
        for (y in 86..95) {
            for (x in 48..80) pixels[y * 128 + x] = Color.rgb(198, 76, 86)
        }
        val detail = com.example.ai.FacialDetailAnalyzer.analyze128x128Pixels(pixels)
        assertTrue("Defined lashes must score visibly", detail.eyeLinerOrLashDefinitionScore >= 0.35f)
        assertTrue("Defined rose lips must score visibly", detail.lipDefinitionScore >= 0.38f)

        val cues = FacialStructureCues(
            faceAspectRatio = 1.24f,
            jawToFaceWidthRatio = null,
            chinSharpnessRatio = null,
            browToEyeSpacingRatio = null,
            landmarksAvailable = false,
            eyeLinerOrLashDefinitionScore = 0.72f,
            lipDefinitionScore = 0.68f
        )
        val femClean = FemaleAppearanceAuditor.audit(cues, facialHairScore = 0.0f, modelFemaleProbability = 0.45f)
        assertTrue(femClean.isMatch)
        assertTrue(femClean.matchedCues.contains("defined_eye_lash"))
        assertTrue(femClean.matchedCues.contains("defined_lips"))

        val femBlocked = FemaleAppearanceAuditor.audit(cues, facialHairScore = 0.14f, modelFemaleProbability = 0.95f)
        assertFalse(femBlocked.isMatch)
        assertTrue(femBlocked.hasDenseFacialHair)

        val maleIsolated = MaleAppearanceAuditor.audit(cues, facialHairScore = 0.0f, modelMaleProbability = 0.45f)
        assertFalse(maleIsolated.matchedCues.contains("defined_eye_lash"))
        assertFalse(maleIsolated.matchedCues.contains("defined_lips"))
    }

    @Test
    fun `zero lag appear and vanish thresholds stay tightly bounded`() {
        assertTrue(com.aistudio.ghaddalbasar.khfpzm.ai.SingleLayerBlurCoordinator.DEFAULT_HOLD_TIMEOUT_MS <= 100L)
        assertTrue(SmartLockTracker.DEFAULT_MAX_MISS_FRAMES <= 2)
    }

    @Test
    fun `live stream guard tracks per app permissions and instant face blur toggle`() {
        com.example.service.LiveStreamBlurService.syncPermittedApps(setOf("tiktok", "instagram"))
        assertTrue("tiktok" in com.example.service.LiveStreamBlurService.permittedLiveAppsFlow.value)
        com.example.service.LiveStreamBlurService.setActiveLiveApp("tiktok")
        assertEquals("TikTok", com.example.service.LiveStreamBlurService.resolveAppLabel(com.example.service.LiveStreamBlurService.activeLiveAppFlow.value))

        // Revoking permission clears active app selection immediately.
        com.example.service.LiveStreamBlurService.syncPermittedApps(setOf("instagram"))
        assertNull(com.example.service.LiveStreamBlurService.activeLiveAppFlow.value)

        // Instant face blur on/off selection.
        com.example.service.LiveStreamBlurService.setFaceBlurEnabled(false)
        assertFalse(com.example.service.LiveStreamBlurService.faceBlurEnabledFlow.value)
        com.example.service.LiveStreamBlurService.setFaceBlurEnabled(true)
        assertTrue(com.example.service.LiveStreamBlurService.faceBlurEnabledFlow.value)
    }

    @Test
    fun `strict decoupled gender resolver enforces 0_08f margin and routes facial hair to male`() {
        val fem = com.aistudio.ghaddalbasar.khfpzm.ai.FemaleAuditResult(
            isMatch = true,
            femaleScore = 0.56f,
            referenceCueScore = 0.10f,
            matchedCueCount = 2,
            matchedCues = listOf("elevated_arched_brow", "defined_lips"),
            hasDenseFacialHair = false,
            profileName = "FEMALE_REFERENCE_PROFILE",
            decisionReason = "match"
        )
        val maleClose = com.aistudio.ghaddalbasar.khfpzm.ai.MaleAuditResult(
            isMatch = true,
            maleScore = 0.52f,
            structuralCueScore = 0.06f,
            matchedCueCount = 1,
            matchedCues = listOf("wide_straight_jaw"),
            hasFacialHairCue = false,
            profileName = "MALE_REFERENCE_PROFILE",
            decisionReason = "match"
        )
        // Inverse Male-Feature Rule: close uncertain face with NO facial hair & only 1 weak male cue -> FEMALE!
        assertTrue(
            com.aistudio.ghaddalbasar.khfpzm.ai.IndependentGenderFilterResolver.shouldEmitForFilter(
                personFilter = com.example.domain.model.PersonFilter.WOMEN_ONLY,
                femaleAudit = fem,
                maleAudit = maleClose,
                isOverrideLingerieBody = false
            )
        )
        assertEquals(
            com.example.domain.model.DetectedGender.FEMALE,
            com.aistudio.ghaddalbasar.khfpzm.ai.IndependentGenderFilterResolver.resolveGenderLabel(
                personFilter = com.example.domain.model.PersonFilter.WOMEN_AND_MEN,
                femaleAudit = fem,
                maleAudit = maleClose
            )
        )

        // Confirmed clear female margin (>= 0.08) with no facial hair -> WOMEN_ONLY passes.
        val femStrong = fem.copy(femaleScore = 0.72f)
        assertTrue(
            com.aistudio.ghaddalbasar.khfpzm.ai.IndependentGenderFilterResolver.shouldEmitForFilter(
                personFilter = com.example.domain.model.PersonFilter.WOMEN_ONLY,
                femaleAudit = femStrong,
                maleAudit = maleClose,
                isOverrideLingerieBody = false
            )
        )

        // Any facial hair cue strictly routes to MALE even if female score is high.
        val maleHair = maleClose.copy(hasFacialHairCue = true)
        assertTrue(
            com.aistudio.ghaddalbasar.khfpzm.ai.IndependentGenderFilterResolver.shouldEmitForFilter(
                personFilter = com.example.domain.model.PersonFilter.MEN_ONLY,
                femaleAudit = femStrong,
                maleAudit = maleHair,
                isOverrideLingerieBody = false
            )
        )
        assertFalse(
            com.aistudio.ghaddalbasar.khfpzm.ai.IndependentGenderFilterResolver.shouldEmitForFilter(
                personFilter = com.example.domain.model.PersonFilter.WOMEN_ONLY,
                femaleAudit = femStrong,
                maleAudit = maleHair,
                isOverrideLingerieBody = false
            )
        )
    }

    @Test
    fun `shield silver gray haze differs clearly from warm earthy media mode skin tone`() {
        val src = Bitmap.createBitmap(160, 160, Bitmap.Config.ARGB_8888)
        Canvas(src).drawColor(Color.rgb(205, 165, 135))
        val shieldColor = BlurRenderer.computeShieldSilverGrayColor(src, 20, 20, 120, 120)
        val mediaColor = BlurRenderer.computeSkinToneHazeColor(src, 20, 20, 120, 120)

        assertTrue(
            "Shield Mode must use a cooler/brighter silver-gray tint than warm earthy Media Mode",
            Color.blue(shieldColor) >= Color.red(shieldColor) && Color.blue(shieldColor) > Color.blue(mediaColor) + 30
        )
        assertTrue(
            "Media Mode must stay warm earthy (r >= g >= b)",
            Color.red(mediaColor) >= Color.green(mediaColor) && Color.green(mediaColor) >= Color.blue(mediaColor)
        )
        src.recycle()
    }

    @Test
    fun `kalman lateral lock tracks fast left right sweeps smoothly and snaps cleanly on reversal`() {
        val coord = com.aistudio.ghaddalbasar.khfpzm.ai.SingleLayerBlurCoordinator(holdTimeoutMs = 90L)
        // Steady rightward sweep across 50ms intervals.
        val f0 = coord.step("7", RectF(0.10f, 0.20f, 0.26f, 0.44f), nowMs = 0L)!!
        assertEquals(0.18f, f0.unifiedBounds.centerX(), 0.002f)

        val f1 = coord.step("7", RectF(0.14f, 0.20f, 0.30f, 0.44f), nowMs = 50L)!!
        assertTrue("Velocity X must be positive during rightward sweep", f1.velocityX > 0.3f)

        val f2 = coord.step("7", RectF(0.18f, 0.20f, 0.34f, 0.44f), nowMs = 100L)!!
        assertTrue("Kalman prediction must hug lateral sweep tightly without trailing", kotlin.math.abs(f2.unifiedBounds.centerX() - 0.26f) < 0.015f)

        // Sudden reversal leftward -> must snap cleanly with zero overshoot and negative velocity.
        val f3 = coord.step("7", RectF(0.14f, 0.20f, 0.30f, 0.44f), nowMs = 150L)!!
        assertTrue("Velocity X must flip immediately negative on reversal", f3.velocityX < 0f)
        assertEquals(0.22f, f3.unifiedBounds.centerX(), 0.002f)

        // Vanishes cleanly past holdTimeoutMs (90ms).
        assertNotNull(coord.step("7", null, nowMs = 200L))
        assertNull(coord.step("7", null, nowMs = 280L))
    }

    @Test
    fun `shield face and hair box expands upward for scalp hair and wider on sides than media oval`() {
        val face = RectF(100f, 120f, 200f, 240f)
        val shieldBox = BlurRenderer.computeShieldFaceAndHairBox(face, maxWidth = 400f, maxHeight = 400f)
        val mediaOval = BlurRenderer.computeForeheadToChinOvalRect(face, maxWidth = 400f, maxHeight = 400f)

        assertTrue("Shield box must extend well above media oval to cover scalp hair", shieldBox.top < mediaOval.top - 20f)
        assertTrue("Shield box must extend wider than media oval to cover side hair", shieldBox.left < mediaOval.left - 12f && shieldBox.right > mediaOval.right + 12f)
        assertTrue("Shield box must include chin area cleanly", shieldBox.bottom > face.bottom)
    }

    @Test
    fun `blurred video exporter yuv420 conversion produces valid nv12 and i420 planes`() {
        val w = 4
        val h = 4
        val argb = IntArray(w * h) { Color.rgb(200, 120, 80) }
        val nv12 = ByteArray(w * h * 3 / 2)
        val i420 = ByteArray(w * h * 3 / 2)
        com.example.media.BlurredVideoExporter.argbToNv12(argb, w, h, nv12)
        com.example.media.BlurredVideoExporter.argbToI420(argb, w, h, i420)

        // Y plane must match across NV12 and I420 and stay in BT.601 studio range.
        for (i in 0 until w * h) {
            assertEquals(nv12[i], i420[i])
            val yUnsigned = nv12[i].toInt() and 0xFF
            assertTrue("Expected realistic luma, got $yUnsigned", yUnsigned in 100..160)
        }
        // Interleaved UV in NV12 matches planar U/V in I420.
        assertEquals(nv12[w * h], i420[w * h])
        assertEquals(nv12[w * h + 1], i420[w * h + (w * h) / 4])
    }

    @Test
    fun `optical flow tracker detects lateral rightward shift on synthetic face landmarks`() {
        val w = 80
        val h = 80
        val prev = ByteArray(w * h) { 180.toByte() }
        val curr = ByteArray(w * h) { 180.toByte() }

        fun stampFeature(buf: ByteArray, cx: Int, cy: Int, value: Int) {
            for (dy in -2..2) {
                for (dx in -2..2) {
                    val x = (cx + dx).coerceIn(0, w - 1)
                    val y = (cy + dy).coerceIn(0, h - 1)
                    buf[y * w + x] = value.toByte()
                }
            }
        }

        // Face box covering [0.25..0.75, 0.25..0.75] -> width 40px, height 40px.
        val faceBox = RectF(0.25f, 0.25f, 0.75f, 0.75f)
        val anchors = listOf(0.32f to 0.36f, 0.68f to 0.36f, 0.50f to 0.24f, 0.50f to 0.54f, 0.50f to 0.72f)
        val shiftPx = 4
        for ((ax, ay) in anchors) {
            val px = ((faceBox.left + faceBox.width() * ax) * w).toInt()
            val py = ((faceBox.top + faceBox.height() * ay) * h).toInt()
            stampFeature(prev, px, py, 32)
            stampFeature(curr, px + shiftPx, py, 32)
        }

        val disp = com.aistudio.ghaddalbasar.khfpzm.ai.OpticalFlowFaceTracker.estimateDisplacementBetweenBuffers(
            prevLuma = prev,
            currLuma = curr,
            width = w,
            height = h,
            normBounds = faceBox
        )
        assertTrue("Expected positive confidence on textured landmarks", disp.confidence > 0.5f)
        assertEquals(shiftPx.toFloat() / w.toFloat(), disp.dxNorm, 0.015f)
        assertEquals(0f, disp.dyNorm, 0.015f)
    }

    @Test
    fun `screen read audit cadence enforces 1800ms background interval and audits new tracks immediately`() {
        val cadence = com.example.shared.ScreenReadAuditCadenceController()
        assertEquals(1800L, com.example.shared.ScreenReadAuditCadenceController.DEFAULT_AUDIT_INTERVAL_MS)

        // First frame always triggers immediate deep audit.
        assertTrue(cadence.shouldRunDeepAudit(nowMs = 100L, activeTrackIds = listOf("1")))
        cadence.recordDeepAudit(nowMs = 100L, verifiedIds = listOf("1"))

        // Known track within 1800ms -> fast optical-flow tracking only (no deep audit pause).
        assertFalse(cadence.shouldRunDeepAudit(nowMs = 500L, activeTrackIds = listOf("1")))
        assertFalse(cadence.shouldRunDeepAudit(nowMs = 1899L, activeTrackIds = listOf("1")))

        // Brand-new unseen track triggers immediate zero-lag audit even before 1800ms.
        assertTrue(cadence.shouldRunDeepAudit(nowMs = 600L, activeTrackIds = listOf("1", "2")))

        // At 1800ms elapsed -> scheduled deep re-audit fires cleanly.
        assertTrue(cadence.shouldRunDeepAudit(nowMs = 1900L, activeTrackIds = listOf("1")))

        // Pruning departed track ensures returning person gets audited fresh.
        cadence.pruneMissingTracks(emptySet())
        assertTrue(cadence.shouldRunDeepAudit(nowMs = 200L, activeTrackIds = listOf("1")))
    }

    @Test
    fun `hold lock retains target across single missed 1800ms audit and drops after confirmed absence`() {
        val hold = com.example.shared.HoldLockAbsenceController(confirmMissAudits = 2)

        // Frame 1: target "7" is seen.
        assertEquals(setOf("7"), hold.resolveRetainedIds(setOf("7"), emptySet()))
        assertEquals(0, hold.consecutiveMissesFor("7"))

        // Audit 2: transient detector miss -> target "7" MUST stay held (zero blinking).
        assertEquals(setOf("7"), hold.resolveRetainedIds(emptySet(), setOf("7")))
        assertEquals(1, hold.consecutiveMissesFor("7"))

        // Audit 3: if re-seen, miss counter resets cleanly.
        assertEquals(setOf("7"), hold.resolveRetainedIds(setOf("7"), setOf("7")))
        assertEquals(0, hold.consecutiveMissesFor("7"))

        // Audits 4 & 5: two consecutive misses confirm actual departure -> lock released.
        assertEquals(setOf("7"), hold.resolveRetainedIds(emptySet(), setOf("7")))
        assertEquals(emptySet<String>(), hold.resolveRetainedIds(emptySet(), setOf("7")))
    }

    @Test
    fun `shield full body box expands proportionally for head to toe coverage without clipping`() {
        val body = RectF(100f, 80f, 220f, 360f)
        val expanded = BlurRenderer.computeShieldFullBodyBox(body, maxWidth = 400f, maxHeight = 400f)

        assertTrue("Full body blur must cover left & right shoulders", expanded.left < body.left && expanded.right > body.right)
        assertTrue("Full body blur must extend slightly above head and below feet", expanded.top < body.top && expanded.bottom > body.bottom)
        assertTrue("Full body blur must stay clamped within frame", expanded.left >= 0f && expanded.top >= 0f && expanded.right <= 400f && expanded.bottom <= 400f)
        // Must not over-expand vertically like a tiny head box (36% of height would push top far past frame).
        val topPad = body.top - expanded.top
        assertTrue("Full body top pad should be proportional (~6%), got $topPad", topPad < body.height() * 0.12f)
    }

    @Test
    fun `mandatory lingerie override bypasses men only filter at full intensity`() {
        val maleNoMatch = com.aistudio.ghaddalbasar.khfpzm.ai.MaleAuditResult(
            isMatch = false,
            maleScore = 0.12f,
            structuralCueScore = 0.10f,
            matchedCueCount = 0,
            matchedCues = emptyList(),
            hasFacialHairCue = false,
            profileName = "male_test",
            decisionReason = "no_male_cue"
        )
        val femaleWeak = com.aistudio.ghaddalbasar.khfpzm.ai.FemaleAuditResult(
            isMatch = false,
            femaleScore = 0.28f,
            referenceCueScore = 0.20f,
            matchedCueCount = 0,
            matchedCues = emptyList(),
            hasDenseFacialHair = false,
            profileName = "female_test",
            decisionReason = "weak"
        )
        assertTrue(
            "OVERRIDE_LINGERIE_BODY must mandatorily blur even when MEN_ONLY filter is active",
            com.aistudio.ghaddalbasar.khfpzm.ai.IndependentGenderFilterResolver.shouldEmitForFilter(
                personFilter = com.example.domain.model.PersonFilter.MEN_ONLY,
                femaleAudit = femaleWeak,
                maleAudit = maleNoMatch,
                isOverrideLingerieBody = true,
                hasValidRealTarget = true
            )
        )
        assertEquals(1.0f, com.aistudio.ghaddalbasar.khfpzm.ai.FocusedGenderBlurEngine.OVERRIDE_HEAVY_BLUR_INTENSITY, 0.0001f)
    }

    @Test
    fun `settings backup manager round trips local json profile and rejects corrupt input`() {
        val original = com.example.data.GhaddSettingsProfile(
            schemaVersion = 1,
            appVersionName = "1.12",
            personFilter = com.example.domain.model.PersonFilter.WOMEN_AND_MEN,
            blurTarget = com.example.domain.model.BlurTarget.FULL_PERSON,
            blurStyle = com.example.domain.model.BlurStyle.GAUSSIAN,
            blurIntensity = 0.92f,
            grayscaleBlur = true,
            autoShieldEnabled = true,
            protectedPackages = setOf("com.instagram.android", "com.zhiliaoapp.musically"),
            clonedAppIds = setOf("instagram", "tiktok"),
            smartLockEnabled = true,
            smartLockBlurOthers = false,
            audioGuardEnabled = true,
            femaleAuditThreshold = 0.42f,
            maleAuditThreshold = 0.56f,
            liveStreamPermittedApps = setOf("youtube", "tiktok"),
            liveFaceBlurEnabled = false,
            liveRenderMode = com.aistudio.ghaddalbasar.khfpzm.ai.BlurRenderMode.SHIELD_BOX,
            showSmartLockChrome = false
        )

        val encoded = com.example.data.SettingsBackupManager.encodeProfile(original)
        val decoded = com.example.data.SettingsBackupManager.decodeProfile(encoded).getOrThrow()

        assertEquals(original, decoded)
        assertTrue(com.example.data.SettingsBackupManager.decodeProfile("{not-valid-json").isFailure)
        assertTrue(com.example.data.SettingsBackupManager.decodeProfile("{\"schemaVersion\":99}").isFailure)

        val settings = com.example.domain.model.AppSettings(
            defaultRenderMode = com.aistudio.ghaddalbasar.khfpzm.ai.BlurRenderMode.SHIELD_BOX,
            showSmartLockChrome = false
        )
        val fromSettings = com.example.data.GhaddSettingsProfile.fromAppSettings(settings)
        val fromSettingsDecoded = com.example.data.SettingsBackupManager.decodeProfile(
            com.example.data.SettingsBackupManager.encodeProfile(fromSettings)
        ).getOrThrow()
        assertEquals(com.aistudio.ghaddalbasar.khfpzm.ai.BlurRenderMode.SHIELD_BOX, fromSettingsDecoded.liveRenderMode)
        assertEquals(false, fromSettingsDecoded.showSmartLockChrome)
    }

    @Test
    fun `first frame fast path blurs provisionally across all filter modes and honors immediate override`() {
        val controller = com.example.shared.FirstFrameFastPathController()
        val modes = listOf(
            com.example.domain.model.PersonFilter.WOMEN_ONLY,
            com.example.domain.model.PersonFilter.MEN_ONLY,
            com.example.domain.model.PersonFilter.WOMEN_AND_MEN
        )
        // Frame 0: unseen face gets immediate provisional blur across ALL 3 modes.
        for ((idx, mode) in modes.withIndex()) {
            val id = "new_$idx"
            assertEquals(
                "Mode $mode must emit immediate provisional blur on first frame",
                com.example.shared.FastPathDecision.BLUR_PROVISIONALLY,
                controller.evaluate(
                    trackId = id,
                    personFilter = mode,
                    isOverrideLingerieBody = false,
                    stage1DecisionReady = false,
                    stage1ShouldBlur = false
                )
            )
        }

        // Mandatory override locks immediately even in MEN_ONLY with stage1 not yet ready.
        assertEquals(
            com.example.shared.FastPathDecision.BLUR_CONFIRMED,
            controller.evaluate(
                trackId = "override_1",
                personFilter = com.example.domain.model.PersonFilter.MEN_ONLY,
                isOverrideLingerieBody = true,
                stage1DecisionReady = false,
                stage1ShouldBlur = false
            )
        )

        // Stage-1 confirms non-target -> skips until track leaves.
        assertEquals(
            com.example.shared.FastPathDecision.SKIP_CONFIRMED_NON_TARGET,
            controller.evaluate(
                trackId = "new_0",
                personFilter = com.example.domain.model.PersonFilter.WOMEN_ONLY,
                isOverrideLingerieBody = false,
                stage1DecisionReady = true,
                stage1ShouldBlur = false
            )
        )
        assertEquals(
            com.example.shared.FastPathDecision.SKIP_CONFIRMED_NON_TARGET,
            controller.evaluate(
                trackId = "new_0",
                personFilter = com.example.domain.model.PersonFilter.WOMEN_ONLY,
                isOverrideLingerieBody = false,
                stage1DecisionReady = false,
                stage1ShouldBlur = false
            )
        )

        // Pruning departed tracks clears cached decision so a returning face gets provisional blur again.
        controller.pruneMissingTracks(emptySet())
        assertEquals(
            com.example.shared.FastPathDecision.BLUR_PROVISIONALLY,
            controller.evaluate(
                trackId = "new_0",
                personFilter = com.example.domain.model.PersonFilter.WOMEN_ONLY,
                isOverrideLingerieBody = false,
                stage1DecisionReady = false,
                stage1ShouldBlur = false
            )
        )
    }

    @Test
    fun `double buffered store holds absent tracks silently within grace window and drops after confirmed miss`() {
        val store = com.example.shared.DoubleBufferedMaskStore<Pair<String, Boolean>>(
            idSelector = { it.first },
            markHeldStationary = { it.first to true },
            markFresh = { it.first to false },
            graceWindowMs = 2100L,
            confirmMissAudits = 2
        )

        // Initial audit publishes track "t1" as fresh.
        store.commitAuditSilentSwap(listOf("t1" to false), nowMs = 1000L)
        assertEquals(listOf("t1" to false), store.readFrontBuffer())

        // Single missed audit at 1800ms -> stays pinned stationary (never clears frontBuffer!).
        store.commitAuditSilentSwap(emptyList(), nowMs = 2800L)
        assertEquals(listOf("t1" to true), store.readFrontBuffer())

        // Second consecutive miss STILL inside 2100ms grace window -> still held.
        store.commitAuditSilentSwap(emptyList(), nowMs = 2900L)
        assertEquals(listOf("t1" to true), store.readFrontBuffer())

        // Past grace window (1000 + 2100 = 3100ms) with >= 2 consecutive misses -> dropped cleanly.
        store.commitAuditSilentSwap(emptyList(), nowMs = 3400L)
        assertTrue(store.readFrontBuffer().isEmpty())
    }

    @Test
    fun `dark shield skin tone is noticeably darker than standard organic skin tone`() {
        val src = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888)
        Canvas(src).drawColor(Color.rgb(214, 178, 152))
        val standard = BlurRenderer.computeSkinToneHazeColor(src, 0, 0, 120, 120)
        val darker = BlurRenderer.computeDarkShieldSkinToneColor(src, 0, 0, 120, 120)

        val stdLuma = 0.299 * Color.red(standard) + 0.587 * Color.green(standard) + 0.114 * Color.blue(standard)
        val darkLuma = 0.299 * Color.red(darker) + 0.587 * Color.green(darker) + 0.114 * Color.blue(darker)
        assertTrue("Dark shield mask tone ($darkLuma) must be clearly darker than base tone ($stdLuma)", darkLuma < stdLuma - 30.0)
        src.recycle()
    }

    @Test
    fun `coordinator holds exact pinned bounds with zero drift when detection drops`() {
        val coord = com.aistudio.ghaddalbasar.khfpzm.ai.SingleLayerBlurCoordinator(holdTimeoutMs = 150L)
        coord.step("9", RectF(0.20f, 0.20f, 0.36f, 0.44f), nowMs = 0L)
        val moving = coord.step("9", RectF(0.28f, 0.20f, 0.44f, 0.44f), nowMs = 50L)!!
        val held = coord.step("9", null, nowMs = 120L)!!

        assertTrue("Held frame must freeze stationary with zero drift", held.isStaticFrozen && held.isPredictedHold)
        assertEquals(0f, held.velocityX, 0.0001f)
        assertEquals(0f, held.velocityY, 0.0001f)
        assertEquals(moving.unifiedBounds.centerX(), held.unifiedBounds.centerX(), 0.0001f)
    }
}
