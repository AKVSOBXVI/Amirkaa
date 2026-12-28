package com.aistudio.ghaddalbasar.khfpzm.ai

import android.graphics.PointF
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Snapshot emitted by [SingleLayerBlurCoordinator] for VSYNC-aligned rendering.
 * Always targets [ActiveBlurLayer.LAYER_A] with unified normalized `[0..1]` bounds,
 * head roll/yaw orientation, scale velocities, and contour anchored to a single TrackID.
 */
data class SingleLayerFrame(
    val trackId: String,
    val unifiedBounds: RectF,
    val activeLayer: ActiveBlurLayer = ActiveBlurLayer.LAYER_A,
    val layerAAlpha: Float = 1f,
    val velocityX: Float = 0f,
    val velocityY: Float = 0f,
    val isStaticFrozen: Boolean = false,
    val isPredictedHold: Boolean = false,
    val isOverrideLingerieBody: Boolean = false,
    val rollAngleDeg: Float = 0f,
    val yawAngleDeg: Float = 0f,
    val velocityW: Float = 0f,
    val velocityH: Float = 0f,
    val contour: List<PointF> = emptyList()
)

/**
 * Identity-bound single-layer (`LAYER_A` only) face blur coordinator:
 * - Strictly requires a real non-blank, non-negative `trackId` and valid finite non-empty bounds.
 * - Uses scale-adaptive deadzones so BOTH close-up and distant faces freeze rock-steady when still
 *   yet wake up immediately when moving even a small fraction of their own width.
 * - Uses adaptive speed-aware smoothing (One-Euro-inspired): calm damping for slow motion (zero shake),
 *   crisp tracking for fast movement, and instant reversal snap (zero overshoot lag).
 * - Tracks center position `(cx, cy)`, size `(w, h)` with scale velocities `(velocityW, velocityH)`,
 *   head roll/tilt (`rollAngleDeg`), yaw (`yawAngleDeg`), and smoothed contour points bound strictly
 *   to the face identity.
 * - Holds briefly across transient 1-2 frame misses strictly within [holdTimeoutMs] with bounded
 *   position+scale prediction, then clears all state immediately (zero orphan masks or stale residue,
 *   even for `OVERRIDE_LINGERIE_BODY`).
 */
class SingleLayerBlurCoordinator(
    private val holdTimeoutMs: Long = DEFAULT_HOLD_TIMEOUT_MS,
    private val staticCenterDeadzone: Float = FocusedGenderBlurEngine.STATIC_CENTER_DEADZONE,
    private val staticSizeDeadzone: Float = FocusedGenderBlurEngine.STATIC_SIZE_DEADZONE,
    private val maxPredictShiftNorm: Float = FocusedGenderBlurEngine.MAX_TEMP_MISS_SHIFT_NORM,
    private val followAlpha: Float = 0.90f,
    private val rollDeadzoneDeg: Float = DEFAULT_ROLL_DEADZONE_DEG,
    private val maxPredictScaleDelta: Float = DEFAULT_MAX_PREDICT_SCALE_DELTA
) {
    private val lastBounds = RectF()
    private var hasTarget = false
    private var lastGoodTimestampMs = 0L
    private var velocityX = 0f
    private var velocityY = 0f
    private var velocityW = 0f
    private var velocityH = 0f
    private var lastRollDeg = 0f
    private var lastYawDeg = 0f
    private var lastContour: List<PointF> = emptyList()
    private var isStaticFrozen = false
    private var lastTrackId = ""
    private var lastOverride = false

    fun step(
        trackId: String,
        detectedBounds: RectF?,
        nowMs: Long,
        isStaticFrame: Boolean = false,
        isOverrideLingerieBody: Boolean = false,
        rollAngleDeg: Float = 0f,
        yawAngleDeg: Float = 0f,
        contour: List<PointF> = emptyList()
    ): SingleLayerFrame? {
        if (!isRealTrackId(trackId)) {
            return null
        }

        val validFresh = detectedBounds != null && isValidFiniteNonEmptyRect(detectedBounds)
        if (validFresh) {
            val incoming = clampNormalizedRect(detectedBounds)
            val safeRoll = if (rollAngleDeg.isFinite()) rollAngleDeg.coerceIn(-45f, 45f) else 0f
            val safeYaw = if (yawAngleDeg.isFinite()) yawAngleDeg.coerceIn(-60f, 60f) else 0f
            val validContour = sanitizeContour(contour)

            if (!hasTarget || lastTrackId != trackId) {
                lastBounds.set(incoming)
                velocityX = 0f
                velocityY = 0f
                velocityW = 0f
                velocityH = 0f
                lastRollDeg = safeRoll
                lastYawDeg = safeYaw
                lastContour = validContour
                isStaticFrozen = isStaticFrame
                lastTrackId = trackId
                hasTarget = true
                lastGoodTimestampMs = nowMs
                lastOverride = isOverrideLingerieBody
            } else {
                val dx = incoming.centerX() - lastBounds.centerX()
                val dy = incoming.centerY() - lastBounds.centerY()
                val dw = incoming.width() - lastBounds.width()
                val dh = incoming.height() - lastBounds.height()
                val dRoll = safeRoll - lastRollDeg

                // Scale-adaptive deadzone so distant small faces stay responsive while close-up faces stay steady.
                val refSize = max(incoming.width(), incoming.height()).coerceAtLeast(0.02f)
                val effCenterDz = effectiveCenterDeadzone(staticCenterDeadzone, refSize)
                val effSizeDz = effectiveSizeDeadzone(staticSizeDeadzone, refSize)

                val insideDeadzone = isStaticFrame || (
                    abs(dx) < effCenterDz &&
                        abs(dy) < effCenterDz &&
                        abs(dw) < effSizeDz &&
                        abs(dh) < effSizeDz &&
                        abs(dRoll) < rollDeadzoneDeg
                    )

                if (insideDeadzone) {
                    // Static face / deadzone: freeze exact bounds, size, tilt, and contour with zero velocity.
                    velocityX = 0f
                    velocityY = 0f
                    velocityW = 0f
                    velocityH = 0f
                    isStaticFrozen = true
                } else {
                    val dtSec = ((nowMs - lastGoodTimestampMs).coerceIn(SYNC_INTERVAL_MS, 500L)) / 1000f
                    // 1) Kalman alpha-beta PREDICTION step along constant-velocity model before correction.
                    val predCx = (lastBounds.centerX() + velocityX * dtSec).coerceIn(0f, 1f)
                    val predCy = (lastBounds.centerY() + velocityY * dtSec).coerceIn(0f, 1f)
                    val predW = (lastBounds.width() + velocityW * dtSec).coerceIn(0.004f, 1.0f)
                    val predH = (lastBounds.height() + velocityH * dtSec).coerceIn(0.004f, 1.0f)

                    val rawVx = (dx / dtSec).coerceIn(-3.5f, 3.5f)
                    val rawVy = (dy / dtSec).coerceIn(-3.5f, 3.5f)
                    val rawVw = (dw / dtSec).coerceIn(-2.0f, 2.0f)
                    val rawVh = (dh / dtSec).coerceIn(-2.0f, 2.0f)

                    val reversedX = velocityX * rawVx < 0f
                    val reversedY = velocityY * rawVy < 0f
                    val reversedW = velocityW * rawVw < 0f
                    val reversedH = velocityH * rawVh < 0f

                    // Innovation residuals relative to the Kalman predicted state (eliminates lag on steady lateral pans).
                    val resX = incoming.centerX() - predCx
                    val resY = incoming.centerY() - predCy
                    val resW = incoming.width() - predW
                    val resH = incoming.height() - predH

                    val speedNorm = hypot(rawVx.toDouble(), rawVy.toDouble()).toFloat() +
                        0.5f * hypot(rawVw.toDouble(), rawVh.toDouble()).toFloat()
                    val isReversal = reversedX || reversedY || reversedW || reversedH
                    val alpha = resolveAdaptiveSmoothingAlpha(
                        baseAlpha = followAlpha,
                        speedNormPerSec = speedNorm,
                        isReversal = isReversal
                    )
                    val beta = resolveKalmanBeta(speedNormPerSec = speedNorm, isReversal = isReversal)

                    // 2) Kalman alpha-beta UPDATE step (snap cleanly on reversal so there is zero overshoot).
                    val newCx = if (reversedX) {
                        incoming.centerX()
                    } else {
                        (predCx + resX * alpha).coerceIn(0f, 1f)
                    }
                    val newCy = if (reversedY) {
                        incoming.centerY()
                    } else {
                        (predCy + resY * alpha).coerceIn(0f, 1f)
                    }
                    val newW = (if (reversedW) incoming.width() else predW + resW * alpha).coerceIn(0.004f, 1.0f)
                    val newH = (if (reversedH) incoming.height() else predH + resH * alpha).coerceIn(0.004f, 1.0f)

                    velocityX = if (reversedX) rawVx else (velocityX + (beta * resX / dtSec)).coerceIn(-3.5f, 3.5f)
                    velocityY = if (reversedY) rawVy else (velocityY + (beta * resY / dtSec)).coerceIn(-3.5f, 3.5f)
                    velocityW = if (reversedW) rawVw else (velocityW + (beta * resW / dtSec)).coerceIn(-2.0f, 2.0f)
                    velocityH = if (reversedH) rawVh else (velocityH + (beta * resH / dtSec)).coerceIn(-2.0f, 2.0f)
                    isStaticFrozen = false

                    val l = (newCx - newW * 0.5f).coerceIn(0f, 1f)
                    val t = (newCy - newH * 0.5f).coerceIn(0f, 1f)
                    val r = (newCx + newW * 0.5f).coerceIn(l, 1f)
                    val b = (newCy + newH * 0.5f).coerceIn(t, 1f)
                    lastBounds.set(l, t, r, b)

                    val rollAlpha = if (abs(dRoll) >= 8f) 0.94f else alpha
                    lastRollDeg = (lastRollDeg + dRoll * rollAlpha).coerceIn(-45f, 45f)
                    lastYawDeg = (lastYawDeg + (safeYaw - lastYawDeg) * rollAlpha).coerceIn(-60f, 60f)

                    if (validContour.isNotEmpty()) {
                        lastContour = smoothContour(lastContour, validContour, alpha)
                    } else if (lastContour.isNotEmpty() && (abs(dx) > effCenterDz || abs(dw) > effSizeDz)) {
                        // Keep existing contour aligned with the updated face rect if this frame omitted contour points.
                        lastContour = emptyList()
                    }
                }
                lastGoodTimestampMs = nowMs
                lastOverride = lastOverride || isOverrideLingerieBody
            }

            return SingleLayerFrame(
                trackId = trackId,
                unifiedBounds = RectF(lastBounds),
                activeLayer = ActiveBlurLayer.LAYER_A,
                layerAAlpha = 1f,
                velocityX = velocityX,
                velocityY = velocityY,
                isStaticFrozen = isStaticFrozen,
                isPredictedHold = false,
                isOverrideLingerieBody = lastOverride,
                rollAngleDeg = lastRollDeg,
                yawAngleDeg = lastYawDeg,
                velocityW = velocityW,
                velocityH = velocityH,
                contour = lastContour.map { PointF(it.x, it.y) }
            )
        }

        // No valid detection this frame: hold ONLY for the same real TrackID inside holdTimeoutMs.
        if (!hasTarget || lastTrackId != trackId) {
            return null
        }
        val elapsedMs = (nowMs - lastGoodTimestampMs).coerceAtLeast(0L)
        if (elapsedMs > holdTimeoutMs.coerceAtLeast(0L)) {
            reset()
            return null
        }

        val hasMotion = !isStaticFrozen && (
            abs(velocityX) >= 1e-4f ||
                abs(velocityY) >= 1e-4f ||
                abs(velocityW) >= 1e-4f ||
                abs(velocityH) >= 1e-4f
            )
        val predicted: RectF
        val predictedContour: List<PointF>
        if (!hasMotion) {
            predicted = RectF(lastBounds)
            predictedContour = lastContour.map { PointF(it.x, it.y) }
        } else {
            val dtSec = (elapsedMs.coerceAtMost(FocusedGenderBlurEngine.MAX_TEMP_MISS_PREDICT_MS)) / 1000f
            val dx = (velocityX * dtSec).coerceIn(-maxPredictShiftNorm, maxPredictShiftNorm)
            val dy = (velocityY * dtSec).coerceIn(-maxPredictShiftNorm, maxPredictShiftNorm)
            val dW = (velocityW * dtSec).coerceIn(-maxPredictScaleDelta, maxPredictScaleDelta)
            val dH = (velocityH * dtSec).coerceIn(-maxPredictScaleDelta, maxPredictScaleDelta)
            val predCx = lastBounds.centerX() + dx
            val predCy = lastBounds.centerY() + dy
            val predW = (lastBounds.width() + dW).coerceIn(0.004f, 1.0f)
            val predH = (lastBounds.height() + dH).coerceIn(0.004f, 1.0f)
            val l = (predCx - predW * 0.5f).coerceIn(0f, 1f)
            val t = (predCy - predH * 0.5f).coerceIn(0f, 1f)
            val r = (predCx + predW * 0.5f).coerceIn(l, 1f)
            val b = (predCy + predH * 0.5f).coerceIn(t, 1f)
            predicted = RectF(l, t, r, b)
            predictedContour = transformContour(lastContour, lastBounds, predicted)
        }
        if (predicted.width() <= 0f || predicted.height() <= 0f) {
            reset()
            return null
        }

        return SingleLayerFrame(
            trackId = trackId,
            unifiedBounds = predicted,
            activeLayer = ActiveBlurLayer.LAYER_A,
            layerAAlpha = 1f,
            velocityX = if (isStaticFrozen) 0f else velocityX,
            velocityY = if (isStaticFrozen) 0f else velocityY,
            isStaticFrozen = isStaticFrozen,
            isPredictedHold = true,
            isOverrideLingerieBody = lastOverride,
            rollAngleDeg = lastRollDeg,
            yawAngleDeg = lastYawDeg,
            velocityW = if (isStaticFrozen) 0f else velocityW,
            velocityH = if (isStaticFrozen) 0f else velocityH,
            contour = predictedContour
        )
    }

    fun reset() {
        lastBounds.setEmpty()
        hasTarget = false
        lastGoodTimestampMs = 0L
        velocityX = 0f
        velocityY = 0f
        velocityW = 0f
        velocityH = 0f
        lastRollDeg = 0f
        lastYawDeg = 0f
        lastContour = emptyList()
        isStaticFrozen = false
        lastTrackId = ""
        lastOverride = false
    }

    companion object {
        const val TARGET_SYNC_HZ = 100
        const val SYNC_INTERVAL_MS = 10L
        const val SYNC_INTERVAL_NANOS = 10_000_000L
        const val DEFAULT_HOLD_TIMEOUT_MS = 90L
        const val DEFAULT_ROLL_DEADZONE_DEG = 1.6f
        const val DEFAULT_MAX_PREDICT_SCALE_DELTA = 0.08f

        /**
         * Scale-adaptive center deadzone so tiny distant faces don't lag behind while
         * close-up faces stay completely free of micro-jitter.
         */
        fun effectiveCenterDeadzone(baseDeadzone: Float, refFaceSizeNorm: Float): Float =
            min(baseDeadzone, max(0.0018f, refFaceSizeNorm * 0.025f))

        /**
         * Scale-adaptive size deadzone matched to the face's own normalized dimension.
         */
        fun effectiveSizeDeadzone(baseDeadzone: Float, refFaceSizeNorm: Float): Float =
            min(baseDeadzone, max(0.0025f, refFaceSizeNorm * 0.035f))

        /**
         * One-Euro-inspired adaptive smoothing factor:
         * - Slow motion -> smooth damping to suppress sensor jitter.
         * - Fast motion -> responsive high alpha to eliminate trailing lag.
         * - Direction reversal -> instant snap (`1.0f`) to eliminate overshoot.
         */
        fun resolveAdaptiveSmoothingAlpha(
            baseAlpha: Float,
            speedNormPerSec: Float,
            isReversal: Boolean
        ): Float {
            if (isReversal) return 1.0f
            val clampedBase = baseAlpha.coerceIn(0.10f, 1.0f)
            val lowAlpha = min(clampedBase, 0.68f)
            val highAlpha = max(clampedBase, 0.94f)
            val t = ((speedNormPerSec - 0.12f) / 1.10f).coerceIn(0f, 1f)
            return (lowAlpha + (highAlpha - lowAlpha) * t).coerceIn(0.10f, 1.0f)
        }

        /**
         * Adaptive Kalman alpha-beta velocity gain:
         * - Slow/near-static motion -> damped beta (0.28) to suppress detection noise.
         * - Rapid lateral sweep -> responsive beta (0.62) so predicted position hugs the face tightly.
         * - Direction reversal -> handled directly by snapping velocity to raw measured velocity.
         */
        fun resolveKalmanBeta(
            speedNormPerSec: Float,
            isReversal: Boolean
        ): Float {
            if (isReversal) return 1.0f
            val t = ((speedNormPerSec - 0.10f) / 1.00f).coerceIn(0f, 1f)
            return (0.28f + (0.62f - 0.28f) * t).coerceIn(0.20f, 0.85f)
        }

        /**
         * Computes VSYNC pacing interval aligned to the device refresh rate (~60Hz..144Hz),
         * guaranteeing at least ~100Hz cadence on capable displays without excessive CPU churn.
         */
        fun effectiveSyncIntervalMs(displayRefreshRateHz: Float): Long {
            val hz = if (displayRefreshRateHz.isFinite()) displayRefreshRateHz.coerceIn(60f, 144f) else TARGET_SYNC_HZ.toFloat()
            val targetHz = maxOf(hz, TARGET_SYNC_HZ.toFloat())
            return (1000f / targetHz).toLong().coerceIn(6L, 16L)
        }

        fun isRealTrackId(trackId: String): Boolean {
            if (trackId.isBlank()) return false
            val parsed = trackId.toIntOrNull()
            return if (parsed != null) parsed >= 0 else true
        }

        fun isValidFiniteNonEmptyRect(rect: RectF): Boolean =
            rect.left.isFinite() &&
                rect.top.isFinite() &&
                rect.right.isFinite() &&
                rect.bottom.isFinite() &&
                rect.right > rect.left &&
                rect.bottom > rect.top

        private fun clampNormalizedRect(rect: RectF): RectF {
            val l = rect.left.coerceIn(0f, 1f)
            val t = rect.top.coerceIn(0f, 1f)
            val r = rect.right.coerceIn(l, 1f)
            val b = rect.bottom.coerceIn(t, 1f)
            return RectF(l, t, r, b)
        }

        private fun sanitizeContour(points: List<PointF>): List<PointF> {
            if (points.size < 3) return emptyList()
            val out = ArrayList<PointF>(points.size)
            for (pt in points) {
                if (pt.x.isFinite() && pt.y.isFinite()) {
                    out.add(PointF(pt.x.coerceIn(0f, 1f), pt.y.coerceIn(0f, 1f)))
                }
            }
            return if (out.size >= 3) out else emptyList()
        }

        private fun smoothContour(prev: List<PointF>, next: List<PointF>, alpha: Float): List<PointF> {
            if (prev.size != next.size || prev.size < 3) {
                return next.map { PointF(it.x, it.y) }
            }
            val out = ArrayList<PointF>(next.size)
            for (i in next.indices) {
                val p = prev[i]
                val n = next[i]
                out.add(
                    PointF(
                        (p.x + (n.x - p.x) * alpha).coerceIn(0f, 1f),
                        (p.y + (n.y - p.y) * alpha).coerceIn(0f, 1f)
                    )
                )
            }
            return out
        }

        fun transformContour(points: List<PointF>, from: RectF, to: RectF): List<PointF> {
            if (points.size < 3 || from.width() <= 1e-4f || from.height() <= 1e-4f) {
                return emptyList()
            }
            val sx = to.width() / from.width()
            val sy = to.height() / from.height()
            val fcx = from.centerX()
            val fcy = from.centerY()
            val tcx = to.centerX()
            val tcy = to.centerY()
            return points.map { pt ->
                PointF(
                    (tcx + (pt.x - fcx) * sx).coerceIn(0f, 1f),
                    (tcy + (pt.y - fcy) * sy).coerceIn(0f, 1f)
                )
            }
        }
    }
}
