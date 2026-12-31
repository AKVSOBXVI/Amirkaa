package com.aistudio.ghaddalbasar.khfpzm.ai

import com.example.domain.model.DetectedGender
import com.example.domain.model.PersonFilter

enum class FacialReviewStatus {
    VISUAL_CUES_PRESENT,
    VISUAL_CUES_ABSENT,
    LIGHTING_SHADOW_UNCERTAIN,
    UNCERTAIN_DEFER_TO_USER
}

/**
 * Auxiliary visual review report summarizing facial-hair observations WITHOUT treating
 * any single indicator as conclusive proof of a person's gender.
 */
data class FacialReviewReport(
    val hasFacialHair: Boolean,
    val mustacheScore: Float,
    val beardScore: Float,
    val stubbleTraceScore: Float,
    val noVisibleFacialHair: Boolean,
    val activeCueCount: Int,
    val isLightingShadowUncertain: Boolean,
    val isDecisiveGenderProof: Boolean = false,
    val singleCueClassified: Boolean = false,
    val reviewStatus: FacialReviewStatus,
    val resolvedGenderHint: DetectedGender = DetectedGender.UNKNOWN,
    val reasonAr: String
)

/**
 * Independent auxiliary visual facial-review stage:
 * - Inspects mustache, beard, stubble/trace, and absence of visible facial hair.
 * - Explicitly forbids treating facial hair or any SINGLE visual indicator as conclusive
 *   proof of gender.
 * - When lighting shadows, weak cues, or conflicting indicators exist, leaves classification
 *   unresolved (`DetectedGender.UNKNOWN`) so the user's explicit selection guides behavior.
 */
object FacialReviewStage {

    const val MIN_VISIBLE_CUE_THRESHOLD = 0.09f
    const val CLEAR_CUE_THRESHOLD = 0.24f

    fun review(
        mustacheScore: Float,
        beardScore: Float,
        stubbleTraceScore: Float,
        lightingSkewed: Boolean = false,
        shadowLikely: Boolean = false,
        userFilter: PersonFilter = PersonFilter.WOMEN_AND_MEN
    ): FacialReviewReport {
        val m = mustacheScore.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
        val b = beardScore.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
        val s = stubbleTraceScore.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
        val shadowAmbiguous = (lightingSkewed || shadowLikely) && maxOf(m, b, s) < 0.55f

        val hasMustache = !shadowAmbiguous && m >= MIN_VISIBLE_CUE_THRESHOLD
        val hasBeard = !shadowAmbiguous && b >= MIN_VISIBLE_CUE_THRESHOLD
        val hasStubble = !shadowAmbiguous && s >= MIN_VISIBLE_CUE_THRESHOLD
        val cueCount = listOf(hasMustache, hasBeard, hasStubble).count { it }
        val hasAnyHair = cueCount > 0
        val noVisibleHair = !hasAnyHair && !shadowAmbiguous

        val status = when {
            shadowAmbiguous -> FacialReviewStatus.LIGHTING_SHADOW_UNCERTAIN
            cueCount >= 2 && (m >= CLEAR_CUE_THRESHOLD || b >= CLEAR_CUE_THRESHOLD) -> FacialReviewStatus.VISUAL_CUES_PRESENT
            cueCount == 1 -> FacialReviewStatus.UNCERTAIN_DEFER_TO_USER
            noVisibleHair -> FacialReviewStatus.VISUAL_CUES_ABSENT
            else -> FacialReviewStatus.UNCERTAIN_DEFER_TO_USER
        }

        // Never treat a single visual indicator as conclusive proof of gender.
        // Leave unresolved whenever status is uncertain or shadow-affected.
        val reasonAr = when (status) {
            FacialReviewStatus.VISUAL_CUES_PRESENT ->
                "مؤشرات شعر وجه مساعدة (غير قطعية بمفردها)"
            FacialReviewStatus.VISUAL_CUES_ABSENT ->
                "لا يظهر شعر وجه واضح (لا يكفي وحده للتصنيف)"
            FacialReviewStatus.LIGHTING_SHADOW_UNCERTAIN ->
                "الإضاءة/الظل غير واضحة — يُترك التصنيف غير محسوم أو وفق اختيار المستخدم"
            FacialReviewStatus.UNCERTAIN_DEFER_TO_USER ->
                "مؤشر واحد غير كافٍ للتصنيف — يُحترم اختيار المستخدم ($userFilter)"
        }

        return FacialReviewReport(
            hasFacialHair = hasAnyHair,
            mustacheScore = m,
            beardScore = b,
            stubbleTraceScore = s,
            noVisibleFacialHair = noVisibleHair,
            activeCueCount = cueCount,
            isLightingShadowUncertain = shadowAmbiguous,
            isDecisiveGenderProof = false,
            singleCueClassified = false,
            reviewStatus = status,
            resolvedGenderHint = DetectedGender.UNKNOWN,
            reasonAr = reasonAr
        )
    }

    /**
     * Resolves whether a face review result should remain unresolved and defer to user filter.
     */
    fun shouldDeferToUserSelection(report: FacialReviewReport): Boolean =
        report.reviewStatus == FacialReviewStatus.UNCERTAIN_DEFER_TO_USER ||
            report.reviewStatus == FacialReviewStatus.LIGHTING_SHADOW_UNCERTAIN ||
            report.reviewStatus == FacialReviewStatus.VISUAL_CUES_ABSENT ||
            report.activeCueCount < 2
}
