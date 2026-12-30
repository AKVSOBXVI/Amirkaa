package com.aistudio.ghaddalbasar.khfpzm.ai

import com.example.domain.model.DetectedGender
import com.example.domain.model.PersonFilter

/**
 * Resolves blur eligibility strictly from the separated, independent auditors:
 * - [MaleAppearanceAuditor] (evaluated FIRST: beard/mustache, jaw sharpness, brow thickness)
 * - [FemaleAppearanceAuditor] (female file only)
 *
 * Rules:
 * - `OVERRIDE_LINGERIE_BODY`: bypasses ALL filters (`BlurMode.BODY`, `1.0f`) ONLY when [hasValidRealTarget] is true.
 * - **Inverse Male-Feature Rule**: evaluates male cues FIRST (facial hair / jaw / brow). Any face lacking
 *   clear male features (or showing their inverse) is automatically classified as `FEMALE`, even if raw
 *   model confidence is uncertain.
 */
object IndependentGenderFilterResolver {

    const val STRICT_SEPARATION_MARGIN = 0.08f

    fun isConfirmedMale(
        femaleAudit: FemaleAuditResult,
        maleAudit: MaleAuditResult
    ): Boolean {
        if (maleAudit.hasFacialHairCue || femaleAudit.hasDenseFacialHair) {
            return true
        }
        if (maleAudit.matchedCueCount >= 2 && maleAudit.isMatch) {
            return true
        }
        return maleAudit.isMatch && maleAudit.maleScore >= femaleAudit.femaleScore + STRICT_SEPARATION_MARGIN
    }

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
        val confirmedMale = isConfirmedMale(femaleAudit, maleAudit)
        val inferredFemale = !confirmedMale
        return when (personFilter) {
            PersonFilter.WOMEN_ONLY -> inferredFemale
            PersonFilter.MEN_ONLY -> confirmedMale
            PersonFilter.WOMEN_AND_MEN -> true
        }
    }

    fun resolveGenderLabel(
        personFilter: PersonFilter,
        femaleAudit: FemaleAuditResult,
        maleAudit: MaleAuditResult,
        orientationInversionSuspected: Boolean = false
    ): DetectedGender = if (orientationInversionSuspected) {
        DetectedGender.UNKNOWN
    } else if (isConfirmedMale(femaleAudit, maleAudit)) {
        DetectedGender.MALE
    } else {
        // Explicit Inverse Male-Feature Rule: anything without clear male features -> FEMALE.
        DetectedGender.FEMALE
    }
}
