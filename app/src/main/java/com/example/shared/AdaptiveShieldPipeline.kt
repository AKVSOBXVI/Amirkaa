package com.example.shared

class AdaptiveResolutionController(
    private val baseWidth: Int = 960,
    private val minWidth: Int = 384
) {
    @Volatile
    var currentWidth: Int = baseWidth
        private set

    fun recommendWidth(lastInferenceMs: Long, motionSpeedNorm: Float = 0f): Int {
        val fastMotion = motionSpeedNorm.isFinite() && motionSpeedNorm >= FAST_SCROLL_SPEED_NORM
        val settled = !motionSpeedNorm.isFinite() || motionSpeedNorm < SETTLED_SPEED_NORM
        val next = when {
            fastMotion -> (currentWidth - 160).coerceAtLeast(minWidth).coerceAtMost(FAST_SCROLL_MAX_WIDTH)
            lastInferenceMs > 55L -> (currentWidth - 112).coerceAtLeast(minWidth)
            settled && lastInferenceMs < 32L -> (currentWidth + 128).coerceAtMost(baseWidth)
            lastInferenceMs < 24L -> (currentWidth + 64).coerceAtMost(baseWidth)
            else -> currentWidth
        }
        currentWidth = next.coerceIn(minWidth, baseWidth)
        return currentWidth
    }

    fun reset() {
        currentWidth = baseWidth
    }

    companion object {
        const val FAST_SCROLL_SPEED_NORM = 0.45f
        const val SETTLED_SPEED_NORM = 0.15f
        const val FAST_SCROLL_MAX_WIDTH = 540
    }
}

/**
 * Schedules heavy background gender/appearance re-audits on a calm [auditIntervalMs] cadence
 * (default **1800ms**) while keeping per-frame optical-flow + Kalman tracking and mask drawing
 * completely unblocked and immediate on every single frame.
 *
 * - Brand-new unseen tracks trigger an immediate audit on their first frame (zero-lag lock).
 * - Departed tracks are pruned immediately so a returning person gets audited fresh.
 */
class ScreenReadAuditCadenceController(
    val auditIntervalMs: Long = DEFAULT_AUDIT_INTERVAL_MS
) {
    private var lastDeepAuditMs: Long = -1L
    private val verifiedTrackIds = HashSet<String>()

    fun shouldRunDeepAudit(nowMs: Long, activeTrackIds: Collection<String> = emptyList()): Boolean {
        if (lastDeepAuditMs < 0L) return true
        if (activeTrackIds.any { it !in verifiedTrackIds }) return true
        val elapsed = (nowMs - lastDeepAuditMs).coerceAtLeast(0L)
        return elapsed >= auditIntervalMs
    }

    fun recordDeepAudit(nowMs: Long, verifiedIds: Collection<String>) {
        lastDeepAuditMs = nowMs
        verifiedTrackIds.addAll(verifiedIds)
    }

    fun pruneMissingTracks(activeTrackIds: Set<String>) {
        verifiedTrackIds.retainAll(activeTrackIds)
    }

    fun reset() {
        lastDeepAuditMs = -1L
        verifiedTrackIds.clear()
    }

    companion object {
        const val DEFAULT_AUDIT_INTERVAL_MS = 1800L
    }
}

/**
 * Prevents Shield Mode flicker/blinking during `1800ms` screen-read deep-audit cycles:
 * holds the active locked target(s) across transient single-frame detector drops and releases
 * them ONLY after [confirmMissAudits] consecutive deep audits confirm actual disappearance
 * (or immediately on [reset]).
 */
class HoldLockAbsenceController(
    val confirmMissAudits: Int = DEFAULT_CONFIRM_MISS_AUDITS
) {
    private val consecutiveMissById = HashMap<String, Int>()

    /**
     * Given the IDs freshly confirmed by the latest deep audit and the previously locked IDs,
     * returns the set of track IDs that should remain held (kept alive) right now.
     */
    fun resolveRetainedIds(
        freshlySeenIds: Set<String>,
        previouslyHeldIds: Set<String>
    ): Set<String> {
        val retained = LinkedHashSet<String>(freshlySeenIds.size + previouslyHeldIds.size)
        for (id in freshlySeenIds) {
            consecutiveMissById.remove(id)
            retained.add(id)
        }
        val threshold = confirmMissAudits.coerceAtLeast(1)
        for (id in previouslyHeldIds) {
            if (id in freshlySeenIds) continue
            val misses = (consecutiveMissById[id] ?: 0) + 1
            if (misses < threshold) {
                consecutiveMissById[id] = misses
                retained.add(id)
            } else {
                consecutiveMissById.remove(id)
            }
        }
        // Clean up any stale keys no longer held or seen.
        val iter = consecutiveMissById.keys.iterator()
        while (iter.hasNext()) {
            val k = iter.next()
            if (k !in retained) iter.remove()
        }
        return retained
    }

    fun consecutiveMissesFor(trackId: String): Int = consecutiveMissById[trackId] ?: 0

    fun reset() {
        consecutiveMissById.clear()
    }

    companion object {
        const val DEFAULT_CONFIRM_MISS_AUDITS = 2
    }
}
