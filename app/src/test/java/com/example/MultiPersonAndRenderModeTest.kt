package com.example

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PointF
import android.graphics.RectF
import com.aistudio.ghaddalbasar.khfpzm.audit.BlurMode
import com.aistudio.ghaddalbasar.khfpzm.ai.BlurRenderMode
import com.aistudio.ghaddalbasar.khfpzm.ai.FacialStructureCues
import com.aistudio.ghaddalbasar.khfpzm.ai.FemaleAppearanceAuditor
import com.aistudio.ghaddalbasar.khfpzm.ai.FemaleVoiceCue
import com.aistudio.ghaddalbasar.khfpzm.ai.FocusedBlurMask
import com.aistudio.ghaddalbasar.khfpzm.ai.MaleAppearanceAuditor
import com.aistudio.ghaddalbasar.khfpzm.ai.MultiPersonMaskGrouper
import com.aistudio.ghaddalbasar.khfpzm.ai.SingleLayerBlurCoordinator
import com.aistudio.ghaddalbasar.khfpzm.ai.SingleLayerFrame
import com.example.ai.BlurRenderer
import com.example.domain.model.BlurStyle
import com.example.domain.model.DetectedGender
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MultiPersonAndRenderModeTest {

    @Test
    fun closePeopleMergeIntoOneUnifiedRegionAndPropagateOverride() {
        val m1 = FocusedBlurMask(
            trackingId = 1,
            gender = DetectedGender.FEMALE,
            emaFemaleProbability = 0.85f,
            rawFemaleProbability = 0.85f,
            beardMustacheScore = 0.0f,
            headEulerAngleZ = 0f,
            headEulerAngleY = 0f,
            fullFaceNormBounds = RectF(0.20f, 0.20f, 0.36f, 0.42f),
            targetNormBounds = RectF(0.20f, 0.20f, 0.36f, 0.42f),
            targetNormContour = emptyList(),
            observationCount = 3
        )
        val m2 = m1.copy(
            trackingId = 2,
            fullFaceNormBounds = RectF(0.38f, 0.22f, 0.54f, 0.44f),
            targetNormBounds = RectF(0.38f, 0.22f, 0.54f, 0.44f),
            blurMode = BlurMode.BODY,
            isOverrideLingerieBody = true,
            requiredBlurIntensity = 1.0f
        )

        val groups = MultiPersonMaskGrouper.groupFocusedMasks(listOf(m1, m2))
        assertEquals(1, groups.size)
        assertTrue(groups[0].isMergedGroup)
        assertTrue(groups[0].isOverrideLingerieBody)
        assertEquals(1.0f, groups[0].requiredIntensity, 0.001f)
        assertEquals(0.20f, groups[0].bounds.left, 0.001f)
        assertEquals(0.54f, groups[0].bounds.right, 0.001f)
    }

    @Test
    fun farApartPeopleStayInSeparateIndependentRegions() {
        val f1 = SingleLayerFrame(
            trackId = "10",
            unifiedBounds = RectF(0.05f, 0.20f, 0.20f, 0.45f)
        )
        val f2 = SingleLayerFrame(
            trackId = "20",
            unifiedBounds = RectF(0.72f, 0.22f, 0.88f, 0.48f)
        )

        val groups = MultiPersonMaskGrouper.groupSingleLayerFrames(listOf(f1, f2))
        assertEquals(2, groups.size)
        assertFalse(groups[0].isMergedGroup)
        assertFalse(groups[1].isMergedGroup)
    }

    @Test
    fun mediatorContourAndShieldBoxProduceNaturalDifferentiatedBlur() {
        val source = Bitmap.createBitmap(160, 160, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(source)
        canvas.drawColor(Color.rgb(210, 165, 130))
        val detailPaint = android.graphics.Paint().apply { color = Color.rgb(40, 20, 15) }
        canvas.drawCircle(80f, 80f, 20f, detailPaint)

        val contour = listOf(
            PointF(0.50f, 0.25f),
            PointF(0.68f, 0.40f),
            PointF(0.65f, 0.65f),
            PointF(0.50f, 0.76f),
            PointF(0.35f, 0.65f),
            PointF(0.32f, 0.40f)
        )
        val m = FocusedBlurMask(
            trackingId = 7,
            gender = DetectedGender.FEMALE,
            emaFemaleProbability = 0.9f,
            rawFemaleProbability = 0.9f,
            beardMustacheScore = 0.0f,
            headEulerAngleZ = 0f,
            headEulerAngleY = 0f,
            fullFaceNormBounds = RectF(0.30f, 0.25f, 0.70f, 0.75f),
            targetNormBounds = RectF(0.30f, 0.25f, 0.70f, 0.75f),
            targetNormContour = contour,
            observationCount = 4
        )
        val groups = MultiPersonMaskGrouper.groupFocusedMasks(listOf(m))

        val mediatorBmp = BlurRenderer.renderGroupedMasks(
            source = source,
            groups = groups,
            style = BlurStyle.GAUSSIAN,
            intensity = 0.9f,
            renderMode = BlurRenderMode.MEDIATOR_CONTOUR
        )
        val shieldBmp = BlurRenderer.renderGroupedMasks(
            source = source,
            groups = groups,
            style = BlurStyle.GAUSSIAN,
            intensity = 0.9f,
            renderMode = BlurRenderMode.SHIELD_BOX
        )

        // Both must blur the center pixel naturally (not identical to raw detail dark dot and not flat black).
        val origCenter = source.getPixel(80, 80)
        val medCenter = mediatorBmp.getPixel(80, 80)
        val shdCenter = shieldBmp.getPixel(80, 80)
        assertNotEquals(origCenter, medCenter)
        assertNotEquals(origCenter, shdCenter)
        assertTrue(Color.red(medCenter) > 50)
        assertTrue(Color.red(shdCenter) > 50)
        source.recycle()
        mediatorBmp.recycle()
        shieldBmp.recycle()
    }

    @Test
    fun adaptiveVsyncIntervalScalesForHighRefreshDisplays() {
        assertEquals(10L, SingleLayerBlurCoordinator.effectiveSyncIntervalMs(60f))
        assertEquals(10L, SingleLayerBlurCoordinator.effectiveSyncIntervalMs(100f))
        assertEquals(8L, SingleLayerBlurCoordinator.effectiveSyncIntervalMs(120f))
        assertEquals(6L, SingleLayerBlurCoordinator.effectiveSyncIntervalMs(144f))
    }

    @Test
    fun independentAuditorsRemainStrictlySeparated() {
        val femaleCues = FacialStructureCues(
            faceAspectRatio = 1.26f,
            landmarksAvailable = true,
            jawToFaceWidthRatio = 0.72f,
            chinSharpnessRatio = 0.34f,
            browToEyeSpacingRatio = 0.11f,
            browArchRatio = 0.10f,
            cheekFullnessRatio = 1.24f,
            hasLongHair = true
        )
        val femaleOk = FemaleAppearanceAuditor.audit(
            cues = femaleCues,
            facialHairScore = 0.02f,
            femaleVoiceCue = FemaleVoiceCue(femaleVoiceProbability = 0.85f, isActive = true)
        )
        assertTrue(femaleOk.isMatch)
        assertTrue(femaleOk.femaleVoiceApplied)

        val femaleBlockedByHair = FemaleAppearanceAuditor.audit(
            cues = femaleCues,
            facialHairScore = 0.25f,
            femaleVoiceCue = FemaleVoiceCue(femaleVoiceProbability = 0.90f, isActive = true)
        )
        assertFalse(femaleBlockedByHair.isMatch)

        val maleCues = FacialStructureCues(
            faceAspectRatio = 1.18f,
            landmarksAvailable = true,
            jawToFaceWidthRatio = 0.88f,
            chinSharpnessRatio = 0.52f,
            browToEyeSpacingRatio = 0.06f,
            browRidgeProminenceHint = 0.65f
        )
        val maleOk = MaleAppearanceAuditor.audit(
            cues = maleCues,
            facialHairScore = 0.45f,
            shadowLikely = false
        )
        assertTrue(maleOk.isMatch)
        assertTrue(maleOk.hasFacialHairCue)
    }
}
