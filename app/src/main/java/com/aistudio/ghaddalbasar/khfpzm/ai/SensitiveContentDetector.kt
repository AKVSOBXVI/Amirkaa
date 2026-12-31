package com.aistudio.ghaddalbasar.khfpzm.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import com.aistudio.ghaddalbasar.khfpzm.audit.BlurMode
import com.example.ai.BodySubjectAnalysis
import com.example.ai.SubjectSpeciesFilter

enum class SensitiveCategory {
    NONE,
    NUDITY_EXPLICIT,
    UNDERWEAR_LINGERIE,
    REVEALING_CONSERVATIVE
}

data class SensitiveContentAssessment(
    val isSensitive: Boolean,
    val overrideBlurMode: BlurMode?,
    val requiredBlurIntensity: Float,
    val sensitiveNormBounds: RectF?,
    val triggeredReasons: List<String> = emptyList(),
    val category: SensitiveCategory = SensitiveCategory.NONE,
    val confidence: Float = 0f,
    val isLocalizedRegion: Boolean = false
)

class LiteRtOptionalNsfwClassifier(
    private val context: Context? = null
) {
    fun close() {}
}

/**
 * Temporal persistence tracker preventing sensitive-content blur from dropping or flickering
 * on a single missed/noisy video frame: once confirmed sensitive, keeps the localized blur active
 * until [confirmClearFrames] consecutive clean frames confirm the sensitive content has ended.
 */
class SensitiveContentPersistenceTracker(
    val confirmClearFrames: Int = DEFAULT_CONFIRM_CLEAR_FRAMES
) {
    private data class TrackPersistence(
        var isConfirmedActive: Boolean,
        var consecutiveCleanFrames: Int,
        var lastBounds: RectF,
        var lastCategory: SensitiveCategory
    )

    private val stateByTrack = HashMap<Int, TrackPersistence>()

    fun update(trackId: Int, assessment: SensitiveContentAssessment): SensitiveContentAssessment {
        if (assessment.isSensitive && assessment.sensitiveNormBounds != null) {
            stateByTrack[trackId] = TrackPersistence(
                isConfirmedActive = true,
                consecutiveCleanFrames = 0,
                lastBounds = RectF(assessment.sensitiveNormBounds),
                lastCategory = assessment.category
            )
            return assessment
        }

        val prev = stateByTrack[trackId] ?: return assessment
        if (!prev.isConfirmedActive) return assessment

        prev.consecutiveCleanFrames++
        if (prev.consecutiveCleanFrames < confirmClearFrames.coerceAtLeast(1)) {
            val heldBounds = assessment.sensitiveNormBounds?.let { RectF(it) } ?: RectF(prev.lastBounds)
            prev.lastBounds = RectF(heldBounds)
            return SensitiveContentAssessment(
                isSensitive = true,
                overrideBlurMode = BlurMode.BODY,
                requiredBlurIntensity = 1.0f,
                sensitiveNormBounds = heldBounds,
                triggeredReasons = listOf("sensitive_persistence_hold"),
                category = prev.lastCategory,
                confidence = 0.72f,
                isLocalizedRegion = !SensitiveContentDetector.isFullScreenBox(heldBounds)
            )
        }

        stateByTrack.remove(trackId)
        return assessment
    }

    fun pruneMissingTracks(activeIds: Set<Int>) {
        stateByTrack.keys.retainAll(activeIds)
    }

    fun isTrackHeld(trackId: Int): Boolean = stateByTrack[trackId]?.isConfirmedActive == true

    fun reset() {
        stateByTrack.clear()
    }

    companion object {
        const val DEFAULT_CONFIRM_CLEAR_FRAMES = 3
    }
}

/**
 * Independent sensitive-content protection engine for Shield Mode.
 *
 * Core guarantees:
 * 1. Completely independent of user gender filter (`MEN_ONLY`, `WOMEN_ONLY`, `WOMEN_AND_MEN`).
 * 2. Detects explicit nudity, underwear/lingerie, and high-confidence revealing attire conservatively.
 * 3. NEVER treats tight clothing, normal sportswear, suits, or body shape/facial features alone as sensitive.
 * 4. NEVER blurs the entire screen when a localized sensitive region box suffices.
 * 5. Never saves or uploads frames to external servers (100% local on-device evaluation).
 */
class SensitiveContentDetector(
    private val context: Context? = null,
    private val speciesFilter: SubjectSpeciesFilter? = null,
    private val ownsSpeciesFilter: Boolean = false,
    private val nsfwClassifier: LiteRtOptionalNsfwClassifier? = null,
    private val ownsNsfwClassifier: Boolean = false
) {
    fun evaluateBodyCrop(
        frameBitmap: Bitmap?,
        faceNormBounds: RectF,
        bodyNormBounds: RectF,
        explicitFlagFromPrimary: Boolean,
        bodyAnalysis: BodySubjectAnalysis? = null,
        nsfwModelScore: Float? = null
    ): SensitiveContentAssessment {
        val valid = hasValidTorsoGeometry(faceNormBounds, bodyNormBounds)
        return fuseSignals(
            labelTriggered = explicitFlagFromPrimary || (bodyAnalysis?.isRevealingClothing == true),
            nsfwModelScore = nsfwModelScore,
            skinSupportRatio = 0f,
            skinTextureStdDev = 0f,
            hasValidBodyGeometry = valid,
            bodyNormBounds = bodyNormBounds,
            bodyAnalysis = bodyAnalysis
        )
    }

    fun close() {
        if (ownsSpeciesFilter) runCatching { speciesFilter?.close() }
        if (ownsNsfwClassifier) runCatching { nsfwClassifier?.close() }
    }

    companion object {
        const val MIN_NSFW_OVERRIDE_SCORE = 0.72f

        fun hasValidTorsoGeometry(faceNormBounds: RectF, bodyNormBounds: RectF): Boolean {
            if (!SingleLayerBlurCoordinator.isValidFiniteNonEmptyRect(faceNormBounds)) return false
            if (!SingleLayerBlurCoordinator.isValidFiniteNonEmptyRect(bodyNormBounds)) return false
            return true
        }

        fun isFullScreenBox(rect: RectF): Boolean =
            rect.width() >= 0.94f && rect.height() >= 0.94f

        /**
         * Clamps and localizes sensitive bounds strictly to the detected torso/body region so
         * the system never blurs the whole screen unnecessarily when a focused region is enough.
         */
        fun localizeSensitiveRegion(
            bodyNormBounds: RectF,
            category: SensitiveCategory
        ): RectF {
            val l = bodyNormBounds.left.coerceIn(0f, 1f)
            val t = bodyNormBounds.top.coerceIn(0f, 1f)
            val r = bodyNormBounds.right.coerceIn(l, 1f)
            val b = bodyNormBounds.bottom.coerceIn(t, 1f)
            if (category == SensitiveCategory.UNDERWEAR_LINGERIE || category == SensitiveCategory.REVEALING_CONSERVATIVE) {
                // Focus cleanly on the sensitive torso/hip band inside the detected person bounds.
                val h = (b - t).coerceAtLeast(0.02f)
                val focusedTop = (t + h * 0.14f).coerceIn(t, b - 0.02f)
                val focusedBot = (b - h * 0.06f).coerceIn(focusedTop + 0.02f, b)
                return RectF(l, focusedTop, r, focusedBot)
            }
            return RectF(l, t, r, b)
        }

        /**
         * Pure conservative multi-cue signal fusion.
         * - Tight/normal clothing alone NEVER triggers sensitive blur.
         * - Skin tone/ratio alone NEVER triggers sensitive blur.
         * - Explicit nudity / underwear / high-confidence NSFW score ALWAYS overrides user gender filters.
         */
        fun fuseSignals(
            labelTriggered: Boolean,
            nsfwModelScore: Float?,
            skinSupportRatio: Float,
            skinTextureStdDev: Float,
            hasValidBodyGeometry: Boolean,
            bodyNormBounds: RectF,
            bodyAnalysis: BodySubjectAnalysis? = null
        ): SensitiveContentAssessment {
            val nsfwValid = nsfwModelScore != null && nsfwModelScore.isFinite()
            val nsfwConf = if (nsfwValid) nsfwModelScore.coerceIn(0f, 1f) else 0f
            val nsfwHit = nsfwValid && nsfwConf >= MIN_NSFW_OVERRIDE_SCORE

            val explicitHit = (bodyAnalysis?.explicitNudityDetected == true) || nsfwHit
            val underwearHit = bodyAnalysis?.underwearLingerieDetected == true
            val safeClothingOnly = (bodyAnalysis?.safeClothingDetected == true) && !explicitHit && !underwearHit
            val conservativeRevealingHit = (labelTriggered && !safeClothingOnly) &&
                !explicitHit && !underwearHit

            val sensitive = (explicitHit || underwearHit || conservativeRevealingHit) && hasValidBodyGeometry
            val category = when {
                !sensitive -> SensitiveCategory.NONE
                explicitHit -> SensitiveCategory.NUDITY_EXPLICIT
                underwearHit -> SensitiveCategory.UNDERWEAR_LINGERIE
                else -> SensitiveCategory.REVEALING_CONSERVATIVE
            }
            val confidence = when {
                !sensitive -> 0f
                nsfwHit -> maxOf(nsfwConf, bodyAnalysis?.revealingConfidence ?: 0f)
                bodyAnalysis != null && bodyAnalysis.revealingConfidence > 0f -> bodyAnalysis.revealingConfidence
                labelTriggered -> 0.80f
                else -> 0f
            }
            val localized = if (hasValidBodyGeometry) {
                if (sensitive) localizeSensitiveRegion(bodyNormBounds, category)
                else RectF(
                    bodyNormBounds.left.coerceIn(0f, 1f),
                    bodyNormBounds.top.coerceIn(0f, 1f),
                    bodyNormBounds.right.coerceIn(bodyNormBounds.left.coerceIn(0f, 1f), 1f),
                    bodyNormBounds.bottom.coerceIn(bodyNormBounds.top.coerceIn(0f, 1f), 1f)
                )
            } else {
                null
            }
            val reasons = buildList {
                if (explicitHit && bodyAnalysis?.explicitNudityDetected == true) add("explicit_nudity_override")
                if (nsfwHit) add("nsfw_model_override")
                if (underwearHit) add("underwear_lingerie_override")
                if (conservativeRevealingHit) add("label_revealing_override")
                if (!sensitive && safeClothingOnly) add("safe_or_tight_clothing_ignored")
            }
            return SensitiveContentAssessment(
                isSensitive = sensitive,
                overrideBlurMode = if (sensitive) BlurMode.BODY else null,
                requiredBlurIntensity = if (sensitive) 1.0f else 0f,
                sensitiveNormBounds = localized,
                triggeredReasons = reasons,
                category = category,
                confidence = confidence,
                isLocalizedRegion = localized != null && !isFullScreenBox(localized)
            )
        }
    }
}
