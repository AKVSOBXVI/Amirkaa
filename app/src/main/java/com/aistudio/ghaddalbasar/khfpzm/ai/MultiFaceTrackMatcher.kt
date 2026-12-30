package com.aistudio.ghaddalbasar.khfpzm.ai

import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Deterministic, zero-jump multi-face identity tracker for Shield Mode & live video:
 * - Assigns each real detected face a stable, independent `trackId` across frames.
 * - Matches detections to existing tracks using **IoU + center distance + scale similarity**
 *   with strict gating so a mask NEVER jumps between two different faces or teleports without
 *   an actual matching detection.
 * - On temporary loss (1–2 frames), holds the **exact last reliable bounds stationary** with
 *   zero speculative drift/guessing, and removes the track completely once [expireAfterMs]
 *   elapses so disappeared faces leave zero stale masks behind.
 */
class MultiFaceTrackMatcher(
    private val minConfidenceIoU: Float = DEFAULT_MIN_IOU,
    private val maxCenterJumpNorm: Float = DEFAULT_MAX_CENTER_JUMP_NORM,
    private val expireAfterMs: Long = DEFAULT_EXPIRE_AFTER_MS
) {
    data class MatchedTrack(
        val trackId: String,
        val bounds: RectF,
        val isHeldStationary: Boolean,
        val lastSeenMs: Long,
        val missedFrames: Int
    )

    private var nextId: Int = 1
    private val tracks = LinkedHashMap<String, MatchedTrack>()

    /**
     * Updates active tracks strictly from [detectedBounds] observed at [nowMs].
     * - Matched tracks keep their original `trackId` and update directly to the new detection.
     * - Unmatched detections receive a fresh independent `trackId`.
     * - Absent tracks remain pinned stationary (zero guessing) only while `(nowMs - lastSeenMs) <= expireAfterMs`.
     */
    fun update(detectedBounds: List<RectF>, nowMs: Long): List<MatchedTrack> {
        val valid = detectedBounds.filter {
            SingleLayerBlurCoordinator.isValidFiniteNonEmptyRect(it)
        }.map { clamp01(it) }

        val activeList = tracks.values.toList()
        val pairs = ArrayList<CandidatePair>(activeList.size * valid.size)

        for (track in activeList) {
            for (detIdx in valid.indices) {
                val det = valid[detIdx]
                val iou = computeIoU(track.bounds, det)
                val dist = hypot(
                    (track.bounds.centerX() - det.centerX()).toDouble(),
                    (track.bounds.centerY() - det.centerY()).toDouble()
                ).toFloat()
                // Scale gate: adapt smoothly to approaching/receding zoom, reject unrelated distant sizes.
                val refSize = max(
                    max(track.bounds.width(), track.bounds.height()),
                    max(det.width(), det.height())
                ).coerceAtLeast(0.04f)
                val dynamicJumpGate = min(maxCenterJumpNorm, max(0.09f, refSize * 0.95f))
                val areaA = (track.bounds.width() * track.bounds.height()).coerceAtLeast(1e-5f)
                val areaB = (det.width() * det.height()).coerceAtLeast(1e-5f)
                val areaRatio = min(areaA, areaB) / max(areaA, areaB)

                if ((iou >= minConfidenceIoU || dist <= dynamicJumpGate) && areaRatio >= 0.28f) {
                    val score = iou * 2.5f + (1f - (dist / max(dynamicJumpGate, 0.01f))).coerceAtLeast(0f) + areaRatio * 0.5f
                    pairs.add(CandidatePair(track.trackId, detIdx, score))
                }
            }
        }

        // Deterministic greedy highest-score bipartite assignment (prevents swaps & duplicate IDs).
        pairs.sortByDescending { it.score }
        val claimedTracks = HashSet<String>()
        val claimedDetections = HashSet<Int>()
        val nextMap = LinkedHashMap<String, MatchedTrack>()

        for (p in pairs) {
            if (p.trackId in claimedTracks || p.detIdx in claimedDetections) continue
            claimedTracks.add(p.trackId)
            claimedDetections.add(p.detIdx)
            val det = valid[p.detIdx]
            nextMap[p.trackId] = MatchedTrack(
                trackId = p.trackId,
                bounds = RectF(det),
                isHeldStationary = false,
                lastSeenMs = nowMs,
                missedFrames = 0
            )
        }

        // New real detections receive independent stable IDs.
        for (detIdx in valid.indices) {
            if (detIdx in claimedDetections) continue
            val newId = "face_${nextId++}"
            nextMap[newId] = MatchedTrack(
                trackId = newId,
                bounds = RectF(valid[detIdx]),
                isHeldStationary = false,
                lastSeenMs = nowMs,
                missedFrames = 0
            )
        }

        // Absent tracks: hold exact last reliable position stationary (zero guessing) until expireAfterMs.
        for (prev in activeList) {
            if (prev.trackId in claimedTracks) continue
            val elapsed = (nowMs - prev.lastSeenMs).coerceAtLeast(0L)
            if (elapsed <= expireAfterMs) {
                nextMap[prev.trackId] = prev.copy(
                    bounds = RectF(prev.bounds),
                    isHeldStationary = true,
                    missedFrames = prev.missedFrames + 1
                )
            }
        }

        tracks.clear()
        tracks.putAll(nextMap)
        return nextMap.values.toList()
    }

    /**
     * Resolves an existing ID match for a single detection without mutating internal state.
     */
    fun getTrack(trackId: String): MatchedTrack? = tracks[trackId]

    fun activeTrackCount(): Int = tracks.size

    fun reset() {
        tracks.clear()
        nextId = 1
    }

    private data class CandidatePair(
        val trackId: String,
        val detIdx: Int,
        val score: Float
    )

    companion object {
        const val DEFAULT_MIN_IOU = 0.18f
        const val DEFAULT_MAX_CENTER_JUMP_NORM = 0.20f
        const val DEFAULT_EXPIRE_AFTER_MS = 320L

        fun computeIoU(a: RectF, b: RectF): Float {
            val l = max(a.left, b.left)
            val t = max(a.top, b.top)
            val r = min(a.right, b.right)
            val bt = min(a.bottom, b.bottom)
            if (r <= l || bt <= t) return 0f
            val inter = (r - l) * (bt - t)
            val areaA = (a.width() * a.height()).coerceAtLeast(0f)
            val areaB = (b.width() * b.height()).coerceAtLeast(0f)
            val union = (areaA + areaB - inter).coerceAtLeast(1e-6f)
            return (inter / union).coerceIn(0f, 1f)
        }

        private fun clamp01(r: RectF): RectF {
            val l = r.left.coerceIn(0f, 1f)
            val t = r.top.coerceIn(0f, 1f)
            val right = r.right.coerceIn(l, 1f)
            val bottom = r.bottom.coerceIn(t, 1f)
            return RectF(l, t, right, bottom)
        }
    }
}
