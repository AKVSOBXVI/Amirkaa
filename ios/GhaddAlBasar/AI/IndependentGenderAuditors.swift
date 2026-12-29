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
        thresholdOverride: Float = 0.46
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

/// Completely decoupled Male appearance auditor.
/// Any detected beard, mustache, stubble, or jaw/upper-lip hair trace routes directly toward male.
public enum MaleAppearanceAuditor {
    public static let facialHairCueThreshold: Float = 0.08

    public static func audit(
        cues: FacialStructureCues,
        modelMaleProbability: Float? = nil,
        thresholdOverride: Float = 0.50
    ) -> MaleAuditResult {
        let clampedHair = max(0, min(1, cues.facialHairScore))
        let hasHairCue = clampedHair > facialHairCueThreshold
        let angularity = 1.0 - max(0, min(1, cues.jawSoftnessScore))
        let structureScore = min(1.0, angularity * 0.52 + clampedHair * 0.48)

        let blended: Float
        if let prob = modelMaleProbability {
            blended = max(0, min(1, prob * 0.60 + structureScore * 0.40))
        } else {
            blended = structureScore
        }

        let finalScore = hasHairCue ? max(blended, 0.72) : blended
        let threshold = max(0.35, min(0.75, thresholdOverride))
        let matched = hasHairCue || finalScore >= threshold
        let reason = hasHairCue ? "male_facial_hair_cue" : (matched ? "male_match" : "below_male_threshold")
        return MaleAuditResult(
            isMatch: matched,
            maleScore: finalScore,
            hasFacialHairCue: hasHairCue,
            decisionReason: reason
        )
    }
}

/// Strict filter resolver enforcing:
/// 1. `OVERRIDE_LINGERIE_BODY = 1.0` absolute priority (bypasses even `MEN_ONLY`).
/// 2. Decoupled female/male decision margin preventing cross-gender confusion.
public enum IndependentGenderFilterResolver {
    public static let strictSeparationMargin: Float = 0.08
    public static let overrideLingerieBodyIntensity: Float = GhaddAppMeta.overrideLingerieBodyIntensity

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

        switch personFilter {
        case .womenOnly:
            return femaleAudit.isMatch &&
                !femaleAudit.hasDenseFacialHair &&
                !maleAudit.hasFacialHairCue &&
                !(maleAudit.isMatch && maleAudit.maleScore + strictSeparationMargin >= femaleAudit.femaleScore)
        case .menOnly:
            return maleAudit.hasFacialHairCue ||
                (maleAudit.isMatch && !(femaleAudit.isMatch && !femaleAudit.hasDenseFacialHair && femaleAudit.femaleScore >= maleAudit.maleScore + strictSeparationMargin))
        case .womenAndMen:
            return femaleAudit.isMatch || maleAudit.isMatch || maleAudit.hasFacialHairCue
        }
    }

    public static func resolvedIntensity(baseIntensity: Float, isOverrideLingerieBody: Bool) -> Float {
        isOverrideLingerieBody ? overrideLingerieBodyIntensity : max(0.25, min(1.0, baseIntensity))
    }

    public static func resolvedGenderLabel(
        femaleAudit: FemaleAuditResult,
        maleAudit: MaleAuditResult
    ) -> DetectedGender {
        if maleAudit.hasFacialHairCue || femaleAudit.hasDenseFacialHair {
            return .male
        }
        if femaleAudit.isMatch && !maleAudit.isMatch {
            return .female
        }
        if maleAudit.isMatch && !femaleAudit.isMatch {
            return .male
        }
        if femaleAudit.isMatch && maleAudit.isMatch {
            if femaleAudit.femaleScore >= maleAudit.maleScore + strictSeparationMargin { return .female }
            if maleAudit.maleScore >= femaleAudit.femaleScore + strictSeparationMargin { return .male }
        }
        return .unknown
    }
}
