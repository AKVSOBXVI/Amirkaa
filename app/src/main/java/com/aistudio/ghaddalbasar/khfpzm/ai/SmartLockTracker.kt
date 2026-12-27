package com.aistudio.ghaddalbasar.khfpzm.ai

import android.graphics.PointF
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

enum class SmartLockState {
    UNLOCKED,
    WAITING_TARGET,
    LOCKED,
    HOLDING_OCCLUDED
}

/**
 * Snapshot emitted by [SmartLockTracker] for a frame.
 * [lockedFrame] holds the single locked target (if active), rendered with the soft hazy
 * Smart Lock box, subtle tracking corners, and "قفل ذكي" badge.
 * [otherFrames] contains all remaining detected targets (blurred normally if enabled).
 */
data class SmartLockStepOutput(
    val state: SmartLockState,
    val lockedTrackId: Int?,
    val lockedFrame: SingleLayerFrame?,
    val otherFrames: List<SingleLayerFrame>,
    val consecutiveMissFrames: Int
)

/**
 * Dedicated Smart Lock face tracker:
 * - Pins tracking onto a single chosen `trackingId` with temporal smoothing so the box never
 *   shakes, jumps, or transfers onto another person.
 * - Uses strict spatial+size anti-transfer gating if ML Kit temporarily recycles a tracking ID.
 * - Holds the lock across transient blinks/occlusions for [maxConsecutiveMissFrames] consecutive
 *   frames (never dropping on a single missed frame), and unlocks ONLY when the locked person
 *   leaves for several consecutive frames or the user explicitly calls [unlock].
 * - Keeps the locked face independent from other faces so multi-person scenes stay accurate.
 */
class SmartLockTracker(
    private val maxConsecutiveMissFrames: Int = DEFAULT_MAX_MISS_FRAMES,
    private val smoothingAlpha: Float = 0.68f,
    private val maxPredictShiftNorm: Float = 0.055f
) {
    private var lockedTrackId: Int? = null
    private var lockActive: Boolean = false
    private var hasLockedBounds: Boolean = false
    private val lockedBounds = RectF()
    private var lockedRollDeg = 0f
    private var lockedYawDeg = 0f
    private var lockedContour: List<PointF> = emptyList()
    private var lockedOverride = false
    private var velocityX = 0f
    private var velocityY = 0f
    private var velocityW = 0f
    private var velocityH = 0f
    private var lastGoodTimestampMs = 0L
    private var consecutiveMissFrames = 0
    private var state: SmartLockState = SmartLockState.UNLOCKED

    val currentLockedTrackId: Int?
        get() = lockedTrackId

    val currentState: SmartLockState
        get() = state

    val isLocked: Boolean
        get() = lockActive && lockedTrackId != null

    /**
     * Activates Smart Lock waiting for either [trackId] (if provided) or the first visible face.
     */
    fun lock(trackId: Int? = null, initialBounds: RectF? = null, nowMs: Long = 0L) {
        lockActive = true
        consecutiveMissFrames = 0
        if (trackId != null && trackId >= 0) {
            lockedTrackId = trackId
            if (initialBounds != null && SingleLayerBlurCoordinator.isValidFiniteNonEmptyRect(initialBounds)) {
                lockedBounds.set(clampRect(initialBounds))
                hasLockedBounds = true
                lastGoodTimestampMs = nowMs
                velocityX = 0f
                velocityY = 0f
                velocityW = 0f
                velocityH = 0f
                state = SmartLockState.LOCKED
            } else {
                hasLockedBounds = false
                state = SmartLockState.WAITING_TARGET
            }
        } else {
            lockedTrackId = null
            hasLockedBounds = false
            state = SmartLockState.WAITING_TARGET
        }
    }

    /**
     * Manually cancels Smart Lock and clears all held state immediately.
     */
    fun unlock() {
        lockActive = false
        lockedTrackId = null
        hasLockedBounds = false
        lockedBounds.setEmpty()
        lockedRollDeg = 0f
        lockedYawDeg = 0f
        lockedContour = emptyList()
        lockedOverride = false
        velocityX = 0f
        velocityY = 0f
        velocityW = 0f
        velocityH = 0f
        lastGoodTimestampMs = 0L
        consecutiveMissFrames = 0
        state = SmartLockState.UNLOCKED
    }

    /**
     * Advances Smart Lock by one frame given the currently tracked [frames].
     * Never transfers the lock onto a distant unrelated person.
     */
    fun step(
        frames: List<SingleLayerFrame>,
        nowMs: Long,
        blurOthers: Boolean = true
    ): SmartLockStepOutput {
        if (!lockActive) {
            return SmartLockStepOutput(
                state = SmartLockState.UNLOCKED,
                lockedTrackId = null,
                lockedFrame = null,
                otherFrames = frames,
                consecutiveMissFrames = 0
            )
        }

        val validFrames = frames.filter {
            SingleLayerBlurCoordinator.isRealTrackId(it.trackId) &&
                SingleLayerBlurCoordinator.isValidFiniteNonEmptyRect(it.unifiedBounds)
        }

        // If waiting for initial target selection, auto-pin the largest visible face.
        if (lockedTrackId == null) {
            val primary = validFrames.maxByOrNull { it.unifiedBounds.width() * it.unifiedBounds.height() }
            if (primary == null) {
                state = SmartLockState.WAITING_TARGET
                return SmartLockStepOutput(
                    state = SmartLockState.WAITING_TARGET,
                    lockedTrackId = null,
                    lockedFrame = null,
                    otherFrames = if (blurOthers) validFrames else emptyList(),
                    consecutiveMissFrames = 0
                )
            }
            val parsedId = primary.trackId.toIntOrNull()
            if (parsedId != null && parsedId >= 0) {
                lockedTrackId = parsedId
                initializeFromFrame(primary, nowMs)
                val others = if (blurOthers) validFrames.filter { it !== primary } else emptyList()
                return SmartLockStepOutput(
                    state = SmartLockState.LOCKED,
                    lockedTrackId = lockedTrackId,
                    lockedFrame = buildLockedFrame(primary.trackId, isStaticFrozen = primary.isStaticFrozen, isPredictedHold = false),
                    otherFrames = others,
                    consecutiveMissFrames = 0
                )
            }
        }

        val targetIdStr = lockedTrackId.toString()
        val exactMatch = validFrames.firstOrNull { it.trackId == targetIdStr }

        // Anti-transfer check: if exact ID teleported far across frame onto a different person, reject it.
        val trustedMatch: SingleLayerFrame? = when {
            exactMatch != null && (!hasLockedBounds || isSpatiallyConsistent(lockedBounds, exactMatch.unifiedBounds)) -> exactMatch
            hasLockedBounds -> findClosestReassociationCandidate(validFrames, excludeId = targetIdStr)
            else -> exactMatch
        }

        if (trustedMatch != null) {
            consecutiveMissFrames = 0
            val updated = if (!hasLockedBounds) {
                initializeFromFrame(trustedMatch, nowMs)
                buildLockedFrame(targetIdStr, isStaticFrozen = trustedMatch.isStaticFrozen, isPredictedHold = false)
            } else {
                smoothAndUpdate(trustedMatch, nowMs, targetIdStr)
            }
            state = SmartLockState.LOCKED
            val others = if (blurOthers) {
                validFrames.filter { it !== trustedMatch && it.trackId != targetIdStr }
            } else {
                emptyList()
            }
            return SmartLockStepOutput(
                state = SmartLockState.LOCKED,
                lockedTrackId = lockedTrackId,
                lockedFrame = updated,
                otherFrames = others,
                consecutiveMissFrames = 0
            )
        }

        // Target momentarily absent: hold lock across up to maxConsecutiveMissFrames.
        if (!hasLockedBounds) {
            state = SmartLockState.WAITING_TARGET
            return SmartLockStepOutput(
                state = SmartLockState.WAITING_TARGET,
                lockedTrackId = lockedTrackId,
                lockedFrame = null,
                otherFrames = if (blurOthers) validFrames else emptyList(),
                consecutiveMissFrames = 0
            )
        }

        consecutiveMissFrames++
        if (consecutiveMissFrames > maxConsecutiveMissFrames) {
            // Locked person departed for multiple consecutive frames -> release lock cleanly with zero residue.
            lockedTrackId = null
            hasLockedBounds = false
            lockedBounds.setEmpty()
            velocityX = 0f
            velocityY = 0f
            velocityW = 0f
            velocityH = 0f
            lockedContour = emptyList()
            lockedOverride = false
            consecutiveMissFrames = 0
            state = SmartLockState.WAITING_TARGET
            return SmartLockStepOutput(
                state = SmartLockState.WAITING_TARGET,
                lockedTrackId = null,
                lockedFrame = null,
                otherFrames = if (blurOthers) validFrames else emptyList(),
                consecutiveMissFrames = 0
            )
        }

        // Bounded motion-predicted hold while occluded.
        state = SmartLockState.HOLDING_OCCLUDED
        val dtSec = ((nowMs - lastGoodTimestampMs).coerceIn(0L, 120L)) / 1000f
        val dx = (velocityX * dtSec).coerceIn(-maxPredictShiftNorm, maxPredictShiftNorm)
        val dy = (velocityY * dtSec).coerceIn(-maxPredictShiftNorm, maxPredictShiftNorm)
        val dW = (velocityW * dtSec).coerceIn(-0.04f, 0.04f)
        val dH = (velocityH * dtSec).coerceIn(-0.04f, 0.04f)
        val cx = lockedBounds.centerX() + dx
        val cy = lockedBounds.centerY() + dy
        val hw = (lockedBounds.width() + dW).coerceAtLeast(0.01f) * 0.5f
        val hh = (lockedBounds.height() + dH).coerceAtLeast(0.01f) * 0.5f
        val predBounds = clampRect(RectF(cx - hw, cy - hh, cx + hw, cy + hh))

        val heldFrame = SingleLayerFrame(
            trackId = targetIdStr,
            unifiedBounds = predBounds,
            activeLayer = ActiveBlurLayer.LAYER_A,
            layerAAlpha = 1f,
            velocityX = velocityX * 0.5f,
            velocityY = velocityY * 0.5f,
            isStaticFrozen = true,
            isPredictedHold = true,
            isOverrideLingerieBody = lockedOverride,
            rollAngleDeg = lockedRollDeg,
            yawAngleDeg = lockedYawDeg,
            velocityW = 0f,
            velocityH = 0f,
            contour = SingleLayerBlurCoordinator.transformContour(lockedContour, lockedBounds, predBounds)
        )
        val others = if (blurOthers) validFrames.filter { it.trackId != targetIdStr } else emptyList()
        return SmartLockStepOutput(
            state = SmartLockState.HOLDING_OCCLUDED,
            lockedTrackId = lockedTrackId,
            lockedFrame = heldFrame,
            otherFrames = others,
            consecutiveMissFrames = consecutiveMissFrames
        )
    }

    private fun initializeFromFrame(frame: SingleLayerFrame, nowMs: Long) {
        lockedBounds.set(clampRect(frame.unifiedBounds))
        lockedRollDeg = frame.rollAngleDeg.coerceIn(-45f, 45f)
        lockedYawDeg = frame.yawAngleDeg.coerceIn(-60f, 60f)
        lockedContour = frame.contour.map { PointF(it.x, it.y) }
        lockedOverride = frame.isOverrideLingerieBody
        velocityX = 0f
        velocityY = 0f
        velocityW = 0f
        velocityH = 0f
        lastGoodTimestampMs = nowMs
        hasLockedBounds = true
    }

    private fun smoothAndUpdate(
        incoming: SingleLayerFrame,
        nowMs: Long,
        stableTrackId: String
    ): SingleLayerFrame {
        val next = clampRect(incoming.unifiedBounds)
        val dx = next.centerX() - lockedBounds.centerX()
        val dy = next.centerY() - lockedBounds.centerY()
        val dw = next.width() - lockedBounds.width()
        val dh = next.height() - lockedBounds.height()
        val dRoll = incoming.rollAngleDeg.coerceIn(-45f, 45f) - lockedRollDeg

        val refSize = max(next.width(), next.height()).coerceAtLeast(0.02f)
        val centerDz = SingleLayerBlurCoordinator.effectiveCenterDeadzone(0.008f, refSize)
        val sizeDz = SingleLayerBlurCoordinator.effectiveSizeDeadzone(0.010f, refSize)

        val insideDeadzone = incoming.isStaticFrozen || (
            abs(dx) < centerDz &&
                abs(dy) < centerDz &&
                abs(dw) < sizeDz &&
                abs(dh) < sizeDz &&
                abs(dRoll) < 1.8f
            )

        if (insideDeadzone) {
            velocityX = 0f
            velocityY = 0f
            velocityW = 0f
            velocityH = 0f
            lastGoodTimestampMs = nowMs
            lockedOverride = lockedOverride || incoming.isOverrideLingerieBody
            return buildLockedFrame(stableTrackId, isStaticFrozen = true, isPredictedHold = false)
        }

        val dtSec = ((nowMs - lastGoodTimestampMs).coerceIn(10L, 500L)) / 1000f
        val rawVx = (dx / dtSec).coerceIn(-2.5f, 2.5f)
        val rawVy = (dy / dtSec).coerceIn(-2.5f, 2.5f)
        val rawVw = (dw / dtSec).coerceIn(-1.5f, 1.5f)
        val rawVh = (dh / dtSec).coerceIn(-1.5f, 1.5f)
        val isReversal = (velocityX * rawVx < 0f) || (velocityY * rawVy < 0f)

        velocityX = if (velocityX * rawVx < 0f) rawVx else velocityX * 0.45f + rawVx * 0.55f
        velocityY = if (velocityY * rawVy < 0f) rawVy else velocityY * 0.45f + rawVy * 0.55f
        velocityW = if (velocityW * rawVw < 0f) rawVw else velocityW * 0.45f + rawVw * 0.55f
        velocityH = if (velocityH * rawVh < 0f) rawVh else velocityH * 0.45f + rawVh * 0.55f

        val speedNorm = hypot(rawVx.toDouble(), rawVy.toDouble()).toFloat()
        val alpha = SingleLayerBlurCoordinator.resolveAdaptiveSmoothingAlpha(
            baseAlpha = smoothingAlpha,
            speedNormPerSec = speedNorm,
            isReversal = isReversal
        )

        val newCx = lockedBounds.centerX() + dx * alpha
        val newCy = lockedBounds.centerY() + dy * alpha
        val newW = (lockedBounds.width() + dw * alpha).coerceIn(0.008f, 1.0f)
        val newH = (lockedBounds.height() + dh * alpha).coerceIn(0.008f, 1.0f)
        lockedBounds.set(clampRect(RectF(newCx - newW * 0.5f, newCy - newH * 0.5f, newCx + newW * 0.5f, newCy + newH * 0.5f)))

        lockedRollDeg = (lockedRollDeg + dRoll * alpha).coerceIn(-45f, 45f)
        lockedYawDeg = (lockedYawDeg + (incoming.yawAngleDeg.coerceIn(-60f, 60f) - lockedYawDeg) * alpha).coerceIn(-60f, 60f)
        if (incoming.contour.size >= 3) {
            lockedContour = incoming.contour.map { PointF(it.x, it.y) }
        }
        lockedOverride = lockedOverride || incoming.isOverrideLingerieBody
        lastGoodTimestampMs = nowMs

        return buildLockedFrame(stableTrackId, isStaticFrozen = false, isPredictedHold = false)
    }

    private fun buildLockedFrame(
        trackId: String,
        isStaticFrozen: Boolean,
        isPredictedHold: Boolean
    ): SingleLayerFrame = SingleLayerFrame(
        trackId = trackId,
        unifiedBounds = RectF(lockedBounds),
        activeLayer = ActiveBlurLayer.LAYER_A,
        layerAAlpha = 1f,
        velocityX = velocityX,
        velocityY = velocityY,
        isStaticFrozen = isStaticFrozen,
        isPredictedHold = isPredictedHold,
        isOverrideLingerieBody = lockedOverride,
        rollAngleDeg = lockedRollDeg,
        yawAngleDeg = lockedYawDeg,
        velocityW = velocityW,
        velocityH = velocityH,
        contour = lockedContour.map { PointF(it.x, it.y) }
    )

    private fun isSpatiallyConsistent(prev: RectF, candidate: RectF): Boolean {
        val dist = hypot(
            (candidate.centerX() - prev.centerX()).toDouble(),
            (candidate.centerY() - prev.centerY()).toDouble()
        ).toFloat()
        val refDim = max(prev.width(), prev.height()).coerceAtLeast(0.05f)
        val maxAllowedJump = max(0.14f, refDim * 1.15f)
        if (dist > maxAllowedJump) return false
        val areaPrev = (prev.width() * prev.height()).coerceAtLeast(1e-5f)
        val areaNext = (candidate.width() * candidate.height()).coerceAtLeast(1e-5f)
        val ratio = areaNext / areaPrev
        return ratio in 0.30f..3.2f
    }

    private fun findClosestReassociationCandidate(
        candidates: List<SingleLayerFrame>,
        excludeId: String
    ): SingleLayerFrame? {
        val refDim = max(lockedBounds.width(), lockedBounds.height()).coerceAtLeast(0.05f)
        val maxGate = max(0.08f, refDim * 0.65f)
        var best: SingleLayerFrame? = null
        var bestDist = maxGate
        for (f in candidates) {
            if (f.trackId == excludeId) continue
            val dist = hypot(
                (f.unifiedBounds.centerX() - lockedBounds.centerX()).toDouble(),
                (f.unifiedBounds.centerY() - lockedBounds.centerY()).toDouble()
            ).toFloat()
            val areaPrev = (lockedBounds.width() * lockedBounds.height()).coerceAtLeast(1e-5f)
            val areaNext = (f.unifiedBounds.width() * f.unifiedBounds.height()).coerceAtLeast(1e-5f)
            val sizeRatio = areaNext / areaPrev
            if (dist < bestDist && sizeRatio in 0.50f..2.0f) {
                bestDist = dist
                best = f
            }
        }
        return best
    }

    private fun clampRect(rect: RectF): RectF {
        val l = rect.left.coerceIn(0f, 1f)
        val t = rect.top.coerceIn(0f, 1f)
        val r = rect.right.coerceIn(l, 1f)
        val b = rect.bottom.coerceIn(t, 1f)
        return RectF(l, t, r, b)
    }

    companion object {
        const val DEFAULT_MAX_MISS_FRAMES = 12
        const val SMART_LOCK_BADGE_TEXT = "قفل ذكي"
    }
}
