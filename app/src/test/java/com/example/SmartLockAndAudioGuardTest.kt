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

        val shieldBmp = BlurRenderer.renderGroupedMasks(
            source = src,
            groups = listOf(baseGroup),
            style = BlurStyle.GAUSSIAN,
            intensity = 0.85f,
            renderMode = BlurRenderMode.SHIELD_BOX
        )
        val mediaBmp = BlurRenderer.renderGroupedMasks(
            source = src,
            groups = listOf(baseGroup),
            style = BlurStyle.GAUSSIAN,
            intensity = 0.85f,
            renderMode = BlurRenderMode.MEDIATOR_CONTOUR
        )
        val smartLockBmp = BlurRenderer.renderGroupedMasks(
            source = src,
            groups = listOf(baseGroup.copy(isSmartLocked = true)),
            style = BlurStyle.GAUSSIAN,
            intensity = 0.85f,
            renderMode = BlurRenderMode.MEDIATOR_CONTOUR
        )

        // Shield Mode produces a natural blurred hazy gradient (left != right, NOT flat solid color!).
        val shLeft = shieldBmp.getPixel(95, 130)
        val shRight = shieldBmp.getPixel(165, 130)
        assertNotEquals("Shield box must preserve soft natural color variation, not flat solid fill", shLeft, shRight)
        assertTrue(abs(Color.red(shLeft) - Color.red(shRight)) > 15)

        // Media Mode produces a completely uniform hazy brownish-gray core (left == right).
        val mdLeft = mediaBmp.getPixel(105, 130)
        val mdRight = mediaBmp.getPixel(155, 130)
        assertEquals("Media oval core must be completely uniform", mdLeft, mdRight)

        // Smart Lock renders natural hazy box + corner/badge chrome distinct from plain Media Mode.
        assertNotEquals(mediaBmp.getPixel(95, 130), smartLockBmp.getPixel(95, 130))
        // Check subtle chrome corner pixels differ from untouched background above top edge (badge area).
        var chromePixels = 0
        for (y in 18 until 58 step 2) {
            for (x in 80 until 180 step 2) {
                if (smartLockBmp.getPixel(x, y) != src.getPixel(x, y)) chromePixels++
            }
        }
        assertTrue("Smart Lock badge/corners must render visibly above target", chromePixels > 10)

        // Verify subtle soft green tracking corner/border chrome renders distinctly.
        var greenChromePixels = 0
        for (y in 20 until 215 step 2) {
            for (x in 50 until 210 step 2) {
                val px = smartLockBmp.getPixel(x, y)
                if (px != src.getPixel(x, y) && Color.green(px) > Color.red(px) + 20 && Color.green(px) > Color.blue(px) + 10) {
                    greenChromePixels++
                }
            }
        }
        assertTrue("Smart Lock must render subtle green tracking corners/badge accents", greenChromePixels > 8)

        src.recycle()
        shieldBmp.recycle()
        mediaBmp.recycle()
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
}
