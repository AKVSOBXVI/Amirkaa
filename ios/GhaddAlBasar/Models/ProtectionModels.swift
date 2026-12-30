import Foundation
import CoreGraphics

/// Version metadata for the standalone iOS (Swift / SwiftUI) codebase, kept separate from Android Kotlin sources.
public enum GhaddAppMeta {
    public static let bundleIdentifier = "com.aistudio.ghaddalbasar.khfpzm.ios"
    public static let versionName = "1.18"
    public static let buildNumber = 19
    public static let overrideLingerieBodyIntensity: Float = 1.0
    public static let screenReadAuditIntervalMs: Double = 1800.0
    /// Grace window keeping the pinned track alive silently across transient detector drops (1500ms–2500ms).
    public static let trackGraceWindowMs: Double = 2100.0
}

public enum PersonFilter: String, Codable, CaseIterable, Identifiable {
    case womenOnly = "WOMEN_ONLY"
    case menOnly = "MEN_ONLY"
    case womenAndMen = "WOMEN_AND_MEN"

    public var id: String { rawValue }

    public var displayNameAr: String {
        switch self {
        case .womenOnly: return "النساء فقط"
        case .menOnly: return "الرجال فقط"
        case .womenAndMen: return "النساء والرجال"
        }
    }
}

public enum BlurTarget: String, Codable, CaseIterable, Identifiable {
    case eyesOnly = "EYES_ONLY"
    case fullFace = "FULL_FACE"
    case fullPerson = "FULL_PERSON"
    case personsAndFaces = "PERSONS_AND_FACES"

    public var id: String { rawValue }

    public var displayNameAr: String {
        switch self {
        case .eyesOnly: return "منطقة العينين"
        case .fullFace: return "الوجه بالكامل"
        case .fullPerson: return "جسم كامل"
        case .personsAndFaces: return "الأشخاص والوجوه"
        }
    }

    public var isFullBodyTarget: Bool {
        self == .fullPerson || self == .personsAndFaces
    }

    /// Primary scope choices exposed inside Shield Mode controls (`الوجه بالكامل` and `جسم كامل`).
    public static let shieldScopeCases: [BlurTarget] = [.fullFace, .fullPerson]
}

public enum BlurStyle: String, Codable, CaseIterable, Identifiable {
    case gaussian = "GAUSSIAN"
    case pixelate = "PIXELATE"
    case frostedSolid = "FROSTED_SOLID"

    public var id: String { rawValue }

    public var displayNameAr: String {
        switch self {
        case .gaussian: return "ضبابي ناعم"
        case .pixelate: return "فسيفساء"
        case .frostedSolid: return "تعتيم متكامل"
        }
    }
}

public enum BlurRenderMode: String, Codable, CaseIterable, Identifiable {
    /// Unified `@media_face_mask`: smooth feathered skin-tone oval covering facial features ONLY (hair, hat, beard, clothes excluded).
    case mediatorContour = "MEDIATOR_CONTOUR"
    /// Unified `@shield_blur_overlay`: very dense soft-edged blurred box covering full face/body with optional Smart Lock chrome toggle.
    case shieldBox = "SHIELD_BOX"

    public var id: String { rawValue }

    public var displayNameAr: String {
        switch self {
        case .mediatorContour: return "الوسيط (قناع الوجه العضوي)"
        case .shieldBox: return "الدرع (تمويه كثيف ناعم)"
        }
    }
}

public enum DetectedGender: String, Codable {
    case female = "FEMALE"
    case male = "MALE"
    case unknown = "UNKNOWN"
}

public struct LiveStreamAppOption: Identifiable, Hashable {
    public let id: String
    public let labelAr: String
    public let urlScheme: String?

    public static let catalog: [LiveStreamAppOption] = [
        LiveStreamAppOption(id: "tiktok", labelAr: "TikTok", urlScheme: "snssdk1233://"),
        LiveStreamAppOption(id: "instagram", labelAr: "Instagram", urlScheme: "instagram://"),
        LiveStreamAppOption(id: "youtube", labelAr: "YouTube", urlScheme: "youtube://"),
        LiveStreamAppOption(id: "facebook", labelAr: "Facebook", urlScheme: "fb://"),
        LiveStreamAppOption(id: "snapchat", labelAr: "Snapchat", urlScheme: "snapchat://"),
        LiveStreamAppOption(id: "other", labelAr: "تطبيق بث آخر", urlScheme: nil)
    ]
}

public struct FacialStructureCues: Equatable {
    public var eyebrowArchScore: Float
    public var eyeLashDefinitionScore: Float
    public var lipDefinitionScore: Float
    public var jawSoftnessScore: Float
    /// Explicit male cues evaluated FIRST for the Inverse Male-Feature Rule.
    public var browThicknessScore: Float
    public var jawSharpnessScore: Float
    public var facialHairScore: Float // 0 = completely clean, > 0.08 = beard/mustache trace

    public init(
        eyebrowArchScore: Float = 0,
        eyeLashDefinitionScore: Float = 0,
        lipDefinitionScore: Float = 0,
        jawSoftnessScore: Float = 0,
        browThicknessScore: Float = 0,
        jawSharpnessScore: Float = 0,
        facialHairScore: Float = 0
    ) {
        self.eyebrowArchScore = eyebrowArchScore
        self.eyeLashDefinitionScore = eyeLashDefinitionScore
        self.lipDefinitionScore = lipDefinitionScore
        self.jawSoftnessScore = jawSoftnessScore
        self.browThicknessScore = browThicknessScore
        self.jawSharpnessScore = jawSharpnessScore
        self.facialHairScore = facialHairScore
    }
}

public struct TrackedBlurRegion: Identifiable, Equatable {
    public let id: String
    /// Normalized top-left origin rect `[0..1]` unified across Vision/CoreImage/UIKit/AVAssetWriter.
    public var bounds: CGRect
    /// Normalized organic contour points in top-left origin space `[0..1]`.
    public var contourPoints: [CGPoint]
    public var rollAngleDeg: Float
    public var yawAngleDeg: Float
    public var pitchAngleDeg: Float
    public var velocityX: Float
    public var velocityY: Float
    public var velocityW: Float
    public var velocityH: Float
    public var gender: DetectedGender
    public var isOverrideLingerieBody: Bool
    public var isFullBody: Bool
    public var isSmartLocked: Bool
    public var isHeldStationary: Bool
    public var excludeBeard: Bool
    public var requiredIntensity: Float

    public init(
        id: String,
        bounds: CGRect,
        contourPoints: [CGPoint] = [],
        rollAngleDeg: Float = 0,
        yawAngleDeg: Float = 0,
        pitchAngleDeg: Float = 0,
        velocityX: Float = 0,
        velocityY: Float = 0,
        velocityW: Float = 0,
        velocityH: Float = 0,
        gender: DetectedGender = .unknown,
        isOverrideLingerieBody: Bool = false,
        isFullBody: Bool = false,
        isSmartLocked: Bool = false,
        isHeldStationary: Bool = false,
        excludeBeard: Bool = false,
        requiredIntensity: Float = 0.90
    ) {
        self.id = id
        self.bounds = bounds
        self.contourPoints = contourPoints
        self.rollAngleDeg = rollAngleDeg
        self.yawAngleDeg = yawAngleDeg
        self.pitchAngleDeg = pitchAngleDeg
        self.velocityX = velocityX
        self.velocityY = velocityY
        self.velocityW = velocityW
        self.velocityH = velocityH
        self.gender = gender
        self.isOverrideLingerieBody = isOverrideLingerieBody
        self.isFullBody = isFullBody || isOverrideLingerieBody
        self.isSmartLocked = isSmartLocked
        self.isHeldStationary = isHeldStationary
        self.excludeBeard = excludeBeard
        self.requiredIntensity = isOverrideLingerieBody ? GhaddAppMeta.overrideLingerieBodyIntensity : requiredIntensity
    }
}

public struct AppSettings: Codable, Equatable {
    public var personFilter: PersonFilter = .womenOnly
    public var blurTarget: BlurTarget = .fullFace
    public var blurStyle: BlurStyle = .gaussian
    public var blurIntensity: Float = 0.90
    public var smartLockEnabled: Bool = true
    public var smartLockBlurOthers: Bool = true
    /// Toggle for green tracking lines/corners and the "قفل ذكي" badge on Shield Mode overlays.
    public var showSmartLockChrome: Bool = true
    public var femaleAuditThreshold: Float = 0.44
    public var maleAuditThreshold: Float = 0.52
    public var liveStreamPermittedApps: Set<String> = []
    public var liveFaceBlurEnabled: Bool = true
    public var liveRenderMode: BlurRenderMode = .mediatorContour
    public var protectedAppIds: Set<String> = []

    public init() {}
}
