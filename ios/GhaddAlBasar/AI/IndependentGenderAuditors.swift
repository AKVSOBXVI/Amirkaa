import Foundation

public struct FemaleAuditResult: Equatable {
    public let isMatch: Bool
    public let femaleScore: Float
    public let hasDenseFacialHair: Bool
    public let decisionReason: String
}

public struct MaleAuditResult: Equatable {
    public let isMatch: Bool
    public let maleScore: Float
    public let hasFacialHairCue: Bool
    public let maleFeatureCount: Int
    public let decisionReason: String
}

/// Completely decoupled Female appearance auditor.
/// Evaluates arched eyebrows, eye/lash definition, lip contour, jaw softness, and ABSENCE of facial hair.
public enum FemaleAppearanceAuditor {
    public static let cleanFacialHairThreshold: Float = 0.08
    public static let denseFacialHairThreshold: Float = 0.24

    public static func audit(
        cues: FacialStructureCues,
        modelFemaleProbability: Float? = nil,
        thresholdOverride: Float = 0.44
    ) -> FemaleAuditResult {
        let clampedHair = max(0, min(1, cues.facialHairScore))
        let hasDenseHair = clampedHair >= denseFacialHairThreshold
        let hasAnyHair = clampedHair > cleanFacialHairThreshold

        let structureScore = (
            cues.eyebrowArchScore * 0.28 +
            cues.eyeLashDefinitionScore * 0.26 +
            cues.lipDefinitionScore * 0.24 +
            cues.jawSoftnessScore * 0.22
        )
        let blended: Float
        if let prob = modelFemaleProbability {
            blended = max(0, min(1, prob * 0.62 + structureScore * 0.38))
        } else {
            blended = max(0, min(1, structureScore))
        }

        // Strict beard/mustache guard: ANY detected beard/mustache trace suppresses female classification.
        let adjustedScore = hasDenseHair ? blended * 0.20 : (hasAnyHair ? blended * 0.55 : min(1.0, blended + 0.06))
        let threshold = max(0.35, min(0.75, thresholdOverride))
        let matched = !hasAnyHair && adjustedScore >= threshold
        let reason = hasDenseHair ? "blocked_dense_facial_hair" : (hasAnyHair ? "blocked_facial_hair_trace" : (matched ? "female_match" : "below_female_threshold"))
        return FemaleAuditResult(
            isMatch: matched,
            femaleScore: adjustedScore,
            hasDenseFacialHair: hasDenseHair,
            decisionReason: reason
        )
    }
}

/// Completely decoupled Male appearance auditor (evaluated FIRST in the Inverse Male-Feature Rule).
/// Checks: (1) beard/mustache, (2) jaw sharpness, and (3) brow thickness.
public enum MaleAppearanceAuditor {
    public static let facialHairCueThreshold: Float = 0.08
    public static let sharpJawThreshold: Float = 0.58
    public static let thickBrowThreshold: Float = 0.55

    public static func audit(
        cues: FacialStructureCues,
        modelMaleProbability: Float? = nil,
        thresholdOverride: Float = 0.52
    ) -> MaleAuditResult {
        let clampedHair = max(0, min(1, cues.facialHairScore))
        let hasHairCue = clampedHair > facialHairCueThreshold
        let effectiveJawSharpness = max(cues.jawSharpnessScore, 1.0 - max(0, min(1, cues.jawSoftnessScore)))
        let hasSharpJaw = effectiveJawSharpness >= sharpJawThreshold
        let hasThickBrow = cues.browThicknessScore >= thickBrowThreshold

        var featureCount = 0
        if hasHairCue { featureCount += 1 }
        if hasSharpJaw { featureCount += 1 }
        if hasThickBrow { featureCount += 1 }

        let structureScore = min(
            1.0,
            clampedHair * 0.42 + effectiveJawSharpness * 0.34 + cues.browThicknessScore * 0.24
        )

        let blended: Float
        if let prob = modelMaleProbability {
            blended = max(0, min(1, prob * 0.58 + structureScore * 0.42))
        } else {
            blended = structureScore
        }

        let finalScore = hasHairCue ? max(blended, 0.78) : blended
        let threshold = max(0.35, min(0.75, thresholdOverride))
        // Male requires clear facial hair OR >= 2 explicit male features OR score >= threshold without inverse female cues.
        let matched = hasHairCue || featureCount >= 2 || finalScore >= threshold
        let reason: String
        if hasHairCue {
            reason = "male_facial_hair_cue"
        } else if featureCount >= 2 {
            reason = "male_multi_feature_match"
        } else if matched {
            reason = "male_match"
        } else {
            reason = "no_strong_male_features"
        }
        return MaleAuditResult(
            isMatch: matched,
            maleScore: finalScore,
            hasFacialHairCue: hasHairCue,
            maleFeatureCount: featureCount,
            decisionReason: reason
        )
    }
}

/// Strict filter resolver enforcing:
/// 1. `OVERRIDE_LINGERIE_BODY = 1.0` absolute priority (bypasses even `MEN_ONLY`).
/// 2. **Inverse Male-Feature Rule**: evaluates male cues FIRST (beard/mustache, jaw sharpness,
///    brow thickness). Any face lacking clear male features is automatically classified as `.female`,
///    even when raw model confidence is uncertain.
public enum IndependentGenderFilterResolver {
    public static let strictSeparationMargin: Float = 0.08
    public static let overrideLingerieBodyIntensity: Float = GhaddAppMeta.overrideLingerieBodyIntensity

    public static func isConfirmedMale(
        maleAudit: MaleAuditResult,
        femaleAudit: FemaleAuditResult
    ) -> Bool {
        if maleAudit.hasFacialHairCue || femaleAudit.hasDenseFacialHair {
            return true
        }
        if maleAudit.maleFeatureCount >= 2 {
            return true
        }
        return maleAudit.isMatch && maleAudit.maleScore >= femaleAudit.femaleScore + strictSeparationMargin
    }

    public static func shouldBlur(
        personFilter: PersonFilter,
        femaleAudit: FemaleAuditResult,
        maleAudit: MaleAuditResult,
        isOverrideLingerieBody: Bool,
        hasValidRealTarget: Bool = true
    ) -> Bool {
        guard hasValidRealTarget else { return false }
        // Supreme priority: always blur nude/lingerie woman immediately regardless of filter selection.
        if isOverrideLingerieBody { return true }

        // Inverse Male-Feature Rule: evaluate male FIRST; everything without clear male features -> female!
        let confirmedMale = isConfirmedMale(maleAudit: maleAudit, femaleAudit: femaleAudit)
        let inferredFemale = !confirmedMale

        switch personFilter {
        case .womenOnly:
            return inferredFemale
        case .menOnly:
            return confirmedMale
        case .womenAndMen:
            return true
        }
    }

    public static func resolvedIntensity(baseIntensity: Float, isOverrideLingerieBody: Bool) -> Float {
        isOverrideLingerieBody ? overrideLingerieBodyIntensity : max(0.25, min(1.0, baseIntensity))
    }

    public static func resolvedGenderLabel(
        femaleAudit: FemaleAuditResult,
        maleAudit: MaleAuditResult
    ) -> DetectedGender {
        // Explicit Inverse Male-Feature Rule: male cues first, otherwise female.
        isConfirmedMale(maleAudit: maleAudit, femaleAudit: femaleAudit) ? .male : .female
    }
}
