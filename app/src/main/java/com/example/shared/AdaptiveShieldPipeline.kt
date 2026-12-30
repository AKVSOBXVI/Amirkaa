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

/**
 * Result of the Zero-Delay First-Frame Fast-Path evaluator shared with iOS.
 */
enum class FastPathDecision {
    BLUR_PROVISIONALLY,
    BLUR_CONFIRMED,
    SKIP_CONFIRMED_NON_TARGET
}

/**
 * Zero-Delay First Frame provisional blur controller (Two-Stage Fast-Path + 1800ms Confirmation):
 * - On the VERY FIRST frame a face appears, emits an immediate provisional blur mask (zero wait!)
 *   across ALL three modes (`WOMEN_ONLY`, `MEN_ONLY`, `WOMEN_AND_MEN`).
 * - Immediately locks `BLUR_CONFIRMED` when `OVERRIDE_LINGERIE_BODY = 1.0f` is flagged or when
 *   Stage-1 fast facial/beard audit decides.
 * - Retains confirmed decisions silently across calm Stage-2 `1800ms` background audits and prunes
 *   departed IDs so returning subjects are evaluated fresh.
 */
class FirstFrameFastPathController {
    private val confirmedDecisions = HashMap<String, FastPathDecision>()

    fun evaluate(
        trackId: String,
        personFilter: com.example.domain.model.PersonFilter,
        isOverrideLingerieBody: Boolean,
        stage1DecisionReady: Boolean,
        stage1ShouldBlur: Boolean
    ): FastPathDecision {
        // Mandatory override always blurs instantly with zero delay across every filter mode.
        if (isOverrideLingerieBody) {
            confirmedDecisions[trackId] = FastPathDecision.BLUR_CONFIRMED
            return FastPathDecision.BLUR_CONFIRMED
        }
        if (stage1DecisionReady) {
            val decision = if (stage1ShouldBlur) {
                FastPathDecision.BLUR_CONFIRMED
            } else {
                FastPathDecision.SKIP_CONFIRMED_NON_TARGET
            }
            confirmedDecisions[trackId] = decision
            return decision
        }
        confirmedDecisions[trackId]?.let { return it }
        // Unseen face on frame 0: emit immediate protective blur in the SAME frame across all modes.
        @Suppress("UNUSED_VARIABLE")
        val mode = personFilter
        return FastPathDecision.BLUR_PROVISIONALLY
    }

    fun pruneMissingTracks(activeIds: Set<String>) {
        confirmedDecisions.keys.retainAll(activeIds)
    }

    fun reset() {
        confirmedDecisions.clear()
    }
}

/**
 * Double-buffered state container separating the **Render/Track Layer** (front buffer)
 * from the **Audit Layer** (back buffer), mirroring iOS `DoubleBufferedTrackStore`:
 * - Render Layer reads an immutable snapshot without clearing or blocking during audits.
 * - Audit Layer writes updates to a back buffer and performs an atomic **Silent Swap**.
 * - Absent tracks remain pinned stationary inside [graceWindowMs] (`1500ms..2500ms`, default `2100ms`)
 *   and are only dropped after [confirmMissAudits] consecutive missed audits confirm real absence.
 */
class DoubleBufferedMaskStore<T>(
    private val idSelector: (T) -> String,
    private val markHeldStationary: (T) -> T,
    private val markFresh: (T) -> T = { it },
    graceWindowMs: Long = DEFAULT_GRACE_WINDOW_MS,
    confirmMissAudits: Int = DEFAULT_CONFIRM_MISS_AUDITS
) {
    val graceWindowMs: Long = graceWindowMs.coerceIn(1500L, 2500L)
    val confirmMissAudits: Int = confirmMissAudits.coerceAtLeast(1)

    private val lock = Any()
    @Volatile
    private var frontBuffer: List<T> = emptyList()
    private val lastSeenMsById = HashMap<String, Long>()
    private val consecutiveMissById = HashMap<String, Int>()

    fun readFrontBuffer(): List<T> = frontBuffer

    fun commitAuditSilentSwap(freshItems: List<T>, nowMs: Long) {
        synchronized(lock) {
            val currentFront = frontBuffer
            val backBuffer = ArrayList<T>(maxOf(currentFront.size, freshItems.size))
            val seenIds = HashSet<String>(freshItems.size)

            for (raw in freshItems) {
                val id = idSelector(raw)
                seenIds.add(id)
                lastSeenMsById[id] = nowMs
                consecutiveMissById.remove(id)
                backBuffer.add(markFresh(raw))
            }

            for (prev in currentFront) {
                val id = idSelector(prev)
                if (id in seenIds) continue
                val lastMs = lastSeenMsById[id] ?: nowMs
                val elapsed = (nowMs - lastMs).coerceAtLeast(0L)
                val misses = (consecutiveMissById[id] ?: 0) + 1
                if (misses < confirmMissAudits || elapsed < graceWindowMs) {
                    consecutiveMissById[id] = misses
                    backBuffer.add(markHeldStationary(prev))
                } else {
                    lastSeenMsById.remove(id)
                    consecutiveMissById.remove(id)
                }
            }

            // Atomic Silent Swap: Render layer never sees an empty/cleared intermediate state.
            frontBuffer = backBuffer
        }
    }

    fun reset() {
        synchronized(lock) {
            frontBuffer = emptyList()
            lastSeenMsById.clear()
            consecutiveMissById.clear()
        }
    }

    companion object {
        const val DEFAULT_GRACE_WINDOW_MS = 2100L
        const val DEFAULT_CONFIRM_MISS_AUDITS = 2
    }
}


