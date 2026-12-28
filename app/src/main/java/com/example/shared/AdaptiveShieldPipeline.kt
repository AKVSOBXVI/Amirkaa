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
