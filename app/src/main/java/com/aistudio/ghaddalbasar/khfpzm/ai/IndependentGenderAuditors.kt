package com.aistudio.ghaddalbasar.khfpzm.ai

import com.example.domain.model.DetectedGender
import com.example.domain.model.PersonFilter

/**
 * Resolves blur eligibility strictly from the separated, independent auditors:
 * - [FemaleAppearanceAuditor] (female file only)
 * - [MaleAppearanceAuditor] (male file only)
 *
 * Rules:
 * - `OVERRIDE_LINGERIE_BODY`: bypasses ALL filters (`BlurMode.BODY`, `1.0f`) ONLY when [hasValidRealTarget] is true.
 * - `WOMEN_ONLY`: strictly blurs confirmed females (`facialHairScore <= 0.08f`) and blocks males,
 *   orientation inversions, and neutral ties.
 * - `MEN_ONLY`: strictly blurs confirmed males (`maleAudit.isMatch`) and blocks orientation inversions.
 * - `WOMEN_AND_MEN`: true only when either independent auditor matches (never default-blurs `neutral_shape_tie`).
 */
object IndependentGenderFilterResolver {

    const val STRICT_SEPARATION_MARGIN = 0.08f

    fun shouldEmitForFilter(
        personFilter: PersonFilter,
        femaleAudit: FemaleAuditResult,
        maleAudit: MaleAuditResult,
        isOverrideLingerieBody: Boolean,
        hasValidRealTarget: Boolean = true,
        orientationInversionSuspected: Boolean = false
    ): Boolean {
        if (!hasValidRealTarget) return false
        if (isOverrideLingerieBody) return true
        if (orientationInversionSuspected) return false
        return when (personFilter) {
            PersonFilter.WOMEN_ONLY ->
                femaleAudit.isMatch &&
                    !femaleAudit.hasDenseFacialHair &&
                    !maleAudit.hasFacialHairCue &&
                    !(maleAudit.isMatch && maleAudit.maleScore + STRICT_SEPARATION_MARGIN >= femaleAudit.femaleScore)
            PersonFilter.MEN_ONLY ->
                maleAudit.hasFacialHairCue ||
                    (maleAudit.isMatch && !(femaleAudit.isMatch && !femaleAudit.hasDenseFacialHair && femaleAudit.femaleScore >= maleAudit.maleScore + STRICT_SEPARATION_MARGIN))
            PersonFilter.WOMEN_AND_MEN ->
                femaleAudit.isMatch || maleAudit.isMatch || maleAudit.hasFacialHairCue
        }
    }

    fun resolveGenderLabel(
        personFilter: PersonFilter,
        femaleAudit: FemaleAuditResult,
        maleAudit: MaleAuditResult,
        orientationInversionSuspected: Boolean = false
    ): DetectedGender = when (personFilter) {
        PersonFilter.WOMEN_ONLY ->
            if (shouldEmitForFilter(PersonFilter.WOMEN_ONLY, femaleAudit, maleAudit, false, true, orientationInversionSuspected)) {
                DetectedGender.FEMALE
            } else if (maleAudit.isMatch || maleAudit.hasFacialHairCue || femaleAudit.hasDenseFacialHair) {
                DetectedGender.MALE
            } else {
                DetectedGender.UNKNOWN
            }
        PersonFilter.MEN_ONLY ->
            if (shouldEmitForFilter(PersonFilter.MEN_ONLY, femaleAudit, maleAudit, false, true, orientationInversionSuspected)) {
                DetectedGender.MALE
            } else {
                DetectedGender.UNKNOWN
            }
        PersonFilter.WOMEN_AND_MEN -> when {
            orientationInversionSuspected -> DetectedGender.UNKNOWN
            maleAudit.hasFacialHairCue || femaleAudit.hasDenseFacialHair -> DetectedGender.MALE
            femaleAudit.isMatch && !maleAudit.isMatch -> DetectedGender.FEMALE
            maleAudit.isMatch && !femaleAudit.isMatch -> DetectedGender.MALE
            femaleAudit.isMatch && maleAudit.isMatch -> when {
                femaleAudit.femaleScore >= maleAudit.maleScore + STRICT_SEPARATION_MARGIN -> DetectedGender.FEMALE
                maleAudit.maleScore >= femaleAudit.femaleScore + STRICT_SEPARATION_MARGIN -> DetectedGender.MALE
                else -> DetectedGender.UNKNOWN
            }
            else -> DetectedGender.UNKNOWN
        }
    }
}
