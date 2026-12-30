package com.example

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import com.aistudio.ghaddalbasar.khfpzm.ai.BlurRenderMode
import com.aistudio.ghaddalbasar.khfpzm.ai.GroupedBlurRegion
import com.aistudio.ghaddalbasar.khfpzm.ai.MultiFaceTrackMatcher
import com.aistudio.ghaddalbasar.khfpzm.ai.SingleLayerBlurCoordinator
import com.example.ai.BlurRenderer
import com.example.domain.model.BlurStyle
import com.example.ui.components.VideoTrackedKeyframe
import com.example.ui.components.interpolateVideoMasks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/**
 * Independent verification suite confirming all Shield Mode precision tracking invariants:
 * - Multiple faces moving in opposite directions keep independent stable TrackIDs without swapping.
 * - Close/approaching faces enlarge masks; distant/receding faces shrink masks.
 * - Stationary faces remain locked cleanly with zero jitter.
 * - Temporary detection loss pins exact last reliable bounds (zero speculative guessing).
 * - Masks never jump to an unrelated distant face.
 * - Truly disappeared faces have their old masks removed completely.
 * - Rendered masks cover the exact intended moving face pixels continuously across video frames.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ShieldPrecisionTrackingTest {

    @Test
    fun `two faces moving in opposite directions keep stable independent track ids without swapping`() {
        val matcher = MultiFaceTrackMatcher(expireAfterMs = 250L)

        // Frame 0: Face A on left, Face B on right.
        val f0 = matcher.update(
            listOf(
                RectF(0.10f, 0.20f, 0.24f, 0.42f),
                RectF(0.74f, 0.25f, 0.88f, 0.47f)
            ),
            nowMs = 0L
        )
        assertEquals(2, f0.size)
        val idLeft = f0.minBy { it.bounds.centerX() }.trackId
        val idRight = f0.maxBy { it.bounds.centerX() }.trackId
        assertNotEquals(idLeft, idRight)

        // Frames 1..4: Face A moves right+down; Face B moves left+up (reverse order in input list!).
        val frames = listOf(
            Pair(50L, listOf(RectF(0.70f, 0.23f, 0.84f, 0.45f), RectF(0.14f, 0.22f, 0.28f, 0.44f))),
            Pair(100L, listOf(RectF(0.66f, 0.21f, 0.80f, 0.43f), RectF(0.18f, 0.24f, 0.32f, 0.46f))),
            Pair(150L, listOf(RectF(0.62f, 0.19f, 0.76f, 0.41f), RectF(0.22f, 0.26f, 0.36f, 0.48f)))
        )
        for ((ts, dets) in frames) {
            val out = matcher.update(dets, nowMs = ts)
            assertEquals(2, out.size)
            val trackA = out.first { it.trackId == idLeft }
            val trackB = out.first { it.trackId == idRight }
            assertTrue("Face A must keep moving right", trackA.bounds.centerX() <= 0.36f)
            assertTrue("Face B must keep moving left", trackB.bounds.centerX() >= 0.62f)
            assertFalse(trackA.isHeldStationary)
            assertFalse(trackB.isHeldStationary)
        }
    }

    @Test
    fun `temporary loss holds exact position without guessing and real disappearance removes old mask`() {
        val matcher = MultiFaceTrackMatcher(expireAfterMs = 200L)
        val initialRect = RectF(0.30f, 0.20f, 0.46f, 0.46f)
        val id = matcher.update(listOf(initialRect), nowMs = 0L).single().trackId

        // Temporary miss at 80ms: must hold exact last position stationary (no speculative shift).
        val held = matcher.update(emptyList(), nowMs = 80L).single()
        assertEquals(id, held.trackId)
        assertTrue(held.isHeldStationary)
        assertEquals(initialRect.centerX(), held.bounds.centerX(), 0.0001f)
        assertEquals(initialRect.centerY(), held.bounds.centerY(), 0.0001f)

        // New unrelated distant face appears on far right at 120ms: old track MUST NOT jump to it!
        val afterNewFace = matcher.update(listOf(RectF(0.80f, 0.60f, 0.94f, 0.84f)), nowMs = 120L)
        assertEquals(2, afterNewFace.size)
        val newTrack = afterNewFace.first { it.bounds.centerX() > 0.70f }
        assertNotEquals("Old mask must never teleport to an unrelated distant face", id, newTrack.trackId)

        // After expireAfterMs (250ms > 200ms since lastSeenMs=0L), old track must vanish completely.
        val afterExpiry = matcher.update(listOf(RectF(0.80f, 0.60f, 0.94f, 0.84f)), nowMs = 260L)
        assertEquals("Disappeared face mask must be removed completely", 1, afterExpiry.size)
        assertEquals(newTrack.trackId, afterExpiry.single().trackId)
    }

    @Test
    fun `video interpolation holds vanished track stationary without speculative drift`() {
        val kf0 = VideoTrackedKeyframe(
            timestampMs = 0L,
            groups = listOf(
                GroupedBlurRegion(
                    groupId = "face_1",
                    memberIds = listOf("face_1"),
                    bounds = RectF(0.25f, 0.25f, 0.40f, 0.50f),
                    velocityX = 0.8f, // high prior velocity must NOT cause speculative drifting!
                    velocityY = 0.5f
                )
            )
        )
        val kf1 = VideoTrackedKeyframe(timestampMs = 1000L, groups = emptyList())

        val midEarly = interpolateVideoMasks(listOf(kf0, kf1), 200L).first.single()
        assertEquals("Absent track must stay pinned at last reliable X", 0.325f, midEarly.bounds.centerX(), 0.001f)
        assertEquals("Absent track must stay pinned at last reliable Y", 0.375f, midEarly.bounds.centerY(), 0.001f)
        assertEquals(0f, midEarly.velocityX, 0.0001f)

        val midLate = interpolateVideoMasks(listOf(kf0, kf1), 500L).first
        assertTrue("Absent track must be completely cleared after brief hold", midLate.isEmpty())
    }

    @Test
    fun `close and distant faces resize mask continuously and stationary face stays frozen`() {
        val coord = SingleLayerBlurCoordinator(holdTimeoutMs = 120L)
        val distant = RectF(0.45f, 0.40f, 0.53f, 0.52f)
        val f0 = coord.step("face_zoom", distant, nowMs = 0L)!!
        val fStatic = coord.step("face_zoom", RectF(0.4505f, 0.4005f, 0.5305f, 0.5205f), nowMs = 33L)!!
        assertTrue("Tiny micro-jitter must keep mask frozen stationary", fStatic.isStaticFrozen)
        assertEquals(f0.unifiedBounds.centerX(), fStatic.unifiedBounds.centerX(), 0.0001f)

        // Face approaches camera -> grows significantly.
        val close = RectF(0.32f, 0.22f, 0.66f, 0.72f)
        val fClose = coord.step("face_zoom", close, nowMs = 120L)!!
        assertTrue("Approaching face must enlarge mask", fClose.unifiedBounds.width() > f0.unifiedBounds.width() * 2.5f)

        // Face recedes back away -> shrinks cleanly.
        val backFar = RectF(0.44f, 0.39f, 0.54f, 0.54f)
        val fFar = coord.step("face_zoom", backFar, nowMs = 240L)!!
        assertTrue("Receding face must shrink mask", fFar.unifiedBounds.width() < fClose.unifiedBounds.width() * 0.6f)
    }

    @Test
    fun `multi frame synthetic video verifies shield mask covers exact moving face pixels continuously`() {
        val w = 320
        val h = 240
        val matcher = MultiFaceTrackMatcher(expireAfterMs = 150L)

        // 4 sequential frames: face moves left->right while growing slightly; background is clean dark gray.
        val sequence = listOf(
            Triple(0L, RectF(0.12f, 0.28f, 0.30f, 0.62f), Color.rgb(225, 92, 66)),
            Triple(40L, RectF(0.22f, 0.26f, 0.42f, 0.64f), Color.rgb(225, 92, 66)),
            Triple(80L, RectF(0.34f, 0.24f, 0.56f, 0.66f), Color.rgb(225, 92, 66)),
            Triple(120L, RectF(0.48f, 0.22f, 0.72f, 0.68f), Color.rgb(225, 92, 66))
        )

        var expectedTrackId: String? = null
        for ((tMs, faceNorm, faceColor) in sequence) {
            val frame = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(frame)
            c.drawColor(Color.rgb(34, 38, 44))
            val fx = faceNorm.left * w
            val fy = faceNorm.top * h
            val fr = faceNorm.right * w
            val fb = faceNorm.bottom * h
            c.drawRect(fx, fy, fr, fb, Paint().apply { color = faceColor })
            // Draw sharp dark detail bar right in the center of the face.
            val cx = ((fx + fr) * 0.5f)
            val cy = ((fy + fb) * 0.5f)
            c.drawRect(cx - 12f, cy - 6f, cx + 12f, cy + 6f, Paint().apply { color = Color.rgb(10, 10, 12) })

            val track = matcher.update(listOf(faceNorm), nowMs = tMs).single()
            if (expectedTrackId == null) expectedTrackId = track.trackId
            assertEquals("Same moving face must keep exact same TrackID on every frame", expectedTrackId, track.trackId)

            val rendered = BlurRenderer.renderGroupedMasks(
                source = frame,
                groups = listOf(GroupedBlurRegion(track.trackId, listOf(track.trackId), track.bounds, requiredIntensity = 0.92f)),
                style = BlurStyle.GAUSSIAN,
                intensity = 0.92f,
                renderMode = BlurRenderMode.SHIELD_BOX,
                showSmartLockChrome = false
            )

            // Face center pixel MUST be heavily blurred (not raw black bar!), while keeping warm hue.
            val outCenter = rendered.getPixel(cx.toInt(), cy.toInt())
            assertTrue(
                "Shield mask must blur the exact moving face center at t=${tMs}ms (got r=${Color.red(outCenter)})",
                Color.red(outCenter) > 80
            )
            assertTrue(
                "Shield mask must preserve warm face hue (not flat gray) at t=${tMs}ms",
                Color.red(outCenter) > Color.blue(outCenter) + 35
            )
            // Corner pixel far away from face MUST remain completely untouched background.
            val cornerDiff = abs(Color.red(rendered.getPixel(w - 6, 6)) - 34)
            assertEquals("Background outside moving face must stay completely unblurred", 0, cornerDiff)

            frame.recycle()
            rendered.recycle()
        }
    }
}
