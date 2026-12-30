package com.example

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import com.aistudio.ghaddalbasar.khfpzm.ai.BlurRenderMode
import com.aistudio.ghaddalbasar.khfpzm.ai.GroupedBlurRegion
import com.aistudio.ghaddalbasar.khfpzm.ai.OpticalFlowFaceTracker
import com.aistudio.ghaddalbasar.khfpzm.ai.SingleLayerBlurCoordinator
import com.example.ai.BlurRenderer
import com.example.domain.model.BlurStyle
import com.example.ui.components.VideoTrackedKeyframe
import com.example.ui.components.interpolateVideoMasks
import org.junit.Assert.assertEquals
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
class ShieldVerticalGradientTest {

    private fun luma(color: Int): Float =
        0.299f * Color.red(color) + 0.587f * Color.green(color) + 0.114f * Color.blue(color)

    @Test
    fun `shield box enforces vertical rounded rectangle aspect ratio across wide and square faces`() {
        val wideFace = RectF(160f, 180f, 290f, 280f) // wider than tall (130x100)
        val squareFace = RectF(170f, 170f, 270f, 270f) // square (100x100)
        val smallFace = RectF(200f, 200f, 250f, 260f) // smaller distant face

        val wideBox = BlurRenderer.computeShieldFaceAndHairBox(wideFace, 600f, 800f)
        val squareBox = BlurRenderer.computeShieldFaceAndHairBox(squareFace, 600f, 800f)
        val smallBox = BlurRenderer.computeShieldFaceAndHairBox(smallFace, 600f, 800f)

        assertTrue(
            "Wide face Shield box must remain vertical (h >= w * 1.23), got ${wideBox.width()}x${wideBox.height()}",
            wideBox.height() >= wideBox.width() * 1.23f
        )
        assertTrue(
            "Square face Shield box must remain vertical (h >= w * 1.23), got ${squareBox.width()}x${squareBox.height()}",
            squareBox.height() >= squareBox.width() * 1.23f
        )
        assertTrue(
            "Shield box must adapt smaller for distant faces",
            smallBox.width() < wideBox.width() && smallBox.height() < wideBox.height()
        )
    }

    @Test
    fun `shield mode renders vertical gradient gray, obscures details, and keeps media oval unchanged`() {
        val src = Bitmap.createBitmap(320, 420, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(src)
        canvas.drawColor(Color.rgb(36, 40, 46))
        // Synthetic face skin region with sharp high-contrast eye/mouth bars inside.
        canvas.drawRect(100f, 110f, 220f, 290f, Paint().apply { color = Color.rgb(218, 184, 154) })
        canvas.drawRect(120f, 150f, 150f, 168f, Paint().apply { color = Color.rgb(18, 18, 20) }) // left eye
        canvas.drawRect(170f, 150f, 200f, 168f, Paint().apply { color = Color.rgb(18, 18, 20) }) // right eye
        canvas.drawRect(130f, 232f, 190f, 250f, Paint().apply { color = Color.rgb(92, 28, 32) }) // mouth

        val group = GroupedBlurRegion(
            groupId = "shield_1",
            memberIds = listOf("shield_1"),
            bounds = RectF(100f / 320f, 110f / 420f, 220f / 320f, 290f / 420f),
            requiredIntensity = 0.90f
        )

        val shieldBmp = BlurRenderer.renderGroupedMasks(
            source = src,
            groups = listOf(group),
            style = BlurStyle.GAUSSIAN,
            intensity = 0.90f,
            renderMode = BlurRenderMode.SHIELD_BOX,
            showSmartLockChrome = false
        )
        val mediaBmp = BlurRenderer.renderGroupedMasks(
            source = src,
            groups = listOf(group),
            style = BlurStyle.GAUSSIAN,
            intensity = 0.90f,
            renderMode = BlurRenderMode.MEDIATOR_CONTOUR,
            showSmartLockChrome = false
        )

        // 1) Patch gradient gray: top interior must be lighter gray than bottom interior.
        val patch = BlurRenderer.createNaturalFeatheredBoxBitmap(
            source = src,
            left = 80,
            top = 60,
            safeW = 160,
            safeH = 260,
            intensity = 0.90f,
            grayscale = false,
            rollAngleDeg = 0f,
            isMergedGroup = false
        )
        assertNotNull(patch)
        val p = patch!!
        assertEquals("Outer corner of vertical Shield patch must fade to transparent", 0, Color.alpha(p.getPixel(0, 0)))
        val topLuma = luma(p.getPixel(p.width / 2, (p.height * 0.22f).toInt()))
        val botLuma = luma(p.getPixel(p.width / 2, (p.height * 0.78f).toInt()))
        assertTrue("Shield gradient gray must fade from lighter top ($topLuma) to deeper bottom ($botLuma)", topLuma > botLuma + 10f)

        // 2) Strong homogeneous detail suppression over eye/skin contrast.
        val rawContrast = abs(luma(src.getPixel(135, 159)) - luma(src.getPixel(160, 159)))
        val blurredContrast = abs(luma(shieldBmp.getPixel(135, 159)) - luma(shieldBmp.getPixel(160, 159)))
        assertTrue("Raw eye contrast must be high for test validity ($rawContrast)", rawContrast > 120f)
        assertTrue("Shield blur must strongly suppress internal facial details ($blurredContrast)", blurredContrast < 22f)

        // 3) No border/frame chrome when showSmartLockChrome = false.
        var greenBorderPixels = 0
        for (y in 20 until 390 step 3) {
            for (x in 40 until 280 step 3) {
                val px = shieldBmp.getPixel(x, y)
                if (px != src.getPixel(x, y) && Color.green(px) > Color.red(px) + 18 && Color.green(px) > Color.blue(px) + 10) {
                    greenBorderPixels++
                }
            }
        }
        assertEquals("Borderless Shield blur must have zero green frame pixels when toggle is off", 0, greenBorderPixels)

        // 4) Media Mode oval remains completely untouched (uniform warm oval core).
        val mdLeft = mediaBmp.getPixel(130, 195)
        val mdRight = mediaBmp.getPixel(190, 195)
        assertEquals("Media Mode oval core must stay untouched and uniform", mdLeft, mdRight)

        p.recycle()
        shieldBmp.recycle()
        mediaBmp.recycle()
        src.recycle()
    }

    @Test
    fun `live soft feathered shield overlay draws vertical gradient gray without border`() {
        val bmp = Bitmap.createBitmap(260, 340, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.rgb(20, 22, 26))

        val box = RectF(60f, 50f, 200f, 270f)
        val baseGray = BlurRenderer.computeShieldSilverGrayColor(null, 0, 0, 0, 0)
        BlurRenderer.drawSoftFeatheredShieldOverlay(
            canvas = canvas,
            boxRect = box,
            rollAngleDeg = 0f,
            rgbColor = baseGray,
            intensity = 0.90f,
            showSmartLockChrome = false,
            isMergedGroup = false
        )

        val topPx = bmp.getPixel(130, 90)
        val botPx = bmp.getPixel(130, 230)
        assertTrue("Live Shield overlay top (${luma(topPx)}) must be lighter than bottom (${luma(botPx)})", luma(topPx) > luma(botPx) + 12f)
        assertTrue("Corners well outside rounded Shield box must remain background", abs(luma(bmp.getPixel(5, 5)) - luma(Color.rgb(20, 22, 26))) < 2f)

        bmp.recycle()
    }

    @Test
    fun `video tracking adapts smoothly to pan, zoom in and out, and leaves no stale trails`() {
        val tracker = OpticalFlowFaceTracker()
        val initial = RectF(0.30f, 0.25f, 0.50f, 0.55f)
        val zoomedIn = tracker.shiftRect(initial, OpticalFlowFaceTracker.FrameDisplacement(0.05f, 0.0f, 0.9f, scaleFactor = 1.12f))
        val zoomedOut = tracker.shiftRect(zoomedIn, OpticalFlowFaceTracker.FrameDisplacement(-0.04f, 0.0f, 0.9f, scaleFactor = 0.89f))

        assertTrue("Zooming in must grow Shield bounds width & height", zoomedIn.width() > initial.width() && zoomedIn.height() > initial.height())
        assertTrue("Lateral pan must shift center smoothly", zoomedIn.centerX() > initial.centerX() + 0.04f)
        assertTrue("Zooming out must shrink Shield bounds back down", zoomedOut.width() < zoomedIn.width() && zoomedOut.height() < zoomedIn.height())

        // Video interpolation tracks position & scale across frames.
        val kf0 = VideoTrackedKeyframe(
            timestampMs = 0L,
            groups = listOf(GroupedBlurRegion("t1", listOf("t1"), RectF(0.20f, 0.20f, 0.36f, 0.44f)))
        )
        val kf1 = VideoTrackedKeyframe(
            timestampMs = 1000L,
            groups = listOf(GroupedBlurRegion("t1", listOf("t1"), RectF(0.40f, 0.20f, 0.64f, 0.56f)))
        )
        val mid = interpolateVideoMasks(listOf(kf0, kf1), 500L).first.single()
        assertEquals(0.40f, mid.bounds.centerX(), 0.02f)
        assertTrue("Interpolated box must grow smoothly when approaching", mid.bounds.width() > 0.17f && mid.bounds.width() < 0.23f)

        // SingleLayerBlurCoordinator removes vanished tracks cleanly past hold timeout (no stale artifacts).
        val coord = SingleLayerBlurCoordinator(holdTimeoutMs = 90L)
        assertNotNull(coord.step("t1", RectF(0.30f, 0.20f, 0.50f, 0.50f), nowMs = 0L))
        assertNotNull(coord.step("t1", null, nowMs = 50L))
        assertNull("Expired track must clear completely with zero stale blur trails", coord.step("t1", null, nowMs = 150L))
    }
}
