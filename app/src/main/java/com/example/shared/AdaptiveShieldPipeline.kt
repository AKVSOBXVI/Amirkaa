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

