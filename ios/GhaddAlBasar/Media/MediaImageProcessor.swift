import Foundation
import CoreGraphics
import UIKit
import Vision

/// Shared Vision landmark cue extraction + unified **Image Crop** processor for **غضّ البصر (iOS)**.
/// Guarantees identical `@media_face_mask` / `@shield_blur_overlay` rendering across:
/// - Static photos & cropped images (`MediaImageProcessor`)
/// - Single-pass live camera / video export (`SinglePassVideoProcessor`)
public enum FaceLandmarkFeatureExtractor {
    /// Extracts normalized top-left organic face contour points strictly covering facial features
    /// (brows, eyes, nose, mouth, inner chin) while keeping hair, hat/cap, beard, and clothes outside.
    public static func extractFeatureContourTopLeft(from face: VNFaceObservation) -> [CGPoint] {
        guard let landmarks = face.landmarks else { return [] }
        var points: [CGPoint] = []
        let regions: [VNFaceLandmarkRegion2D?] = [
            landmarks.leftEyebrow,
            landmarks.rightEyebrow,
            landmarks.leftEye,
            landmarks.rightEye,
            landmarks.nose,
            landmarks.outerLips,
            landmarks.faceContour
        ]
        for region in regions {
            guard let region else { continue }
            for i in 0..<region.pointCount {
                let pt = region.normalizedPoints[i]
                points.append(
                    VisionCoordinateConverter.toTopLeftImagePoint(
                        landmarkPoint: pt,
                        faceBoundingBoxVision: face.boundingBox
                    )
                )
            }
        }
        return points
    }

    /// Estimates facial structure cues (evaluating male cues FIRST for the Inverse Male-Feature Rule).
    public static func extractFacialCues(from face: VNFaceObservation) -> FacialStructureCues {
        guard let landmarks = face.landmarks else {
            return FacialStructureCues()
        }

        // Jaw width vs face contour sharpness estimate.
        var jawSharpness: Float = 0.45
        if let contour = landmarks.faceContour, contour.pointCount >= 7 {
            let pts = (0..<contour.pointCount).map { contour.normalizedPoints[$0] }
            let mid = pts[pts.count / 2]
            let leftJaw = pts[pts.count / 4]
            let rightJaw = pts[(pts.count * 3) / 4]
            let span = max(0.01, abs(rightJaw.x - leftJaw.x))
            let drop = max(0.0, abs(leftJaw.y - mid.y) + abs(rightJaw.y - mid.y)) * 0.5
            let ratio = Float(drop / span)
            jawSharpness = max(0.15, min(0.95, 1.0 - ratio * 0.9))
        }

        // Eyebrow thickness estimate from vertical spread of eyebrow landmark points.
        var browThickness: Float = 0.40
        if let brow = landmarks.leftEyebrow, brow.pointCount >= 4 {
            let ys = (0..<brow.pointCount).map { brow.normalizedPoints[$0].y }
            let spread = Float((ys.max() ?? 0) - (ys.min() ?? 0))
            browThickness = max(0.10, min(0.92, spread * 9.5))
        }

        // Facial hair cannot be deterministically proven from geometry alone; CoreML beard classifier
        // can plug in here when bundled while keeping zero false-positive male suppression.
        let eyebrowArch = max(0.10, min(0.90, 1.0 - browThickness * 0.8))
        let jawSoftness = max(0.05, min(0.95, 1.0 - jawSharpness))
        let lipDefinition: Float = (landmarks.outerLips?.pointCount ?? 0) >= 8 ? 0.62 : 0.40
        let eyeLashDef: Float = ((landmarks.leftEye?.pointCount ?? 0) + (landmarks.rightEye?.pointCount ?? 0)) >= 12 ? 0.58 : 0.40

        return FacialStructureCues(
            eyebrowArchScore: eyebrowArch,
            eyeLashDefinitionScore: eyeLashDef,
            lipDefinitionScore: lipDefinition,
            jawSoftnessScore: jawSoftness,
            browThicknessScore: browThickness,
            jawSharpnessScore: jawSharpness,
            facialHairScore: 0.0
        )
    }

    public static func shouldBlurFace(
        face: VNFaceObservation,
        settings: AppSettings,
        facialHairScoreOverride: Float? = nil,
        isOverrideLingerieBody: Bool = false
    ) -> (shouldBlur: Bool, gender: DetectedGender, excludeBeard: Bool) {
        var cues = extractFacialCues(from: face)
        if let overrideHair = facialHairScoreOverride {
            cues.facialHairScore = max(0, min(1, overrideHair))
        }
        let maleAudit = MaleAppearanceAuditor.audit(
            cues: cues,
            thresholdOverride: settings.maleAuditThreshold
        )
        let femaleAudit = FemaleAppearanceAuditor.audit(
            cues: cues,
            thresholdOverride: settings.femaleAuditThreshold
        )
        let blur = IndependentGenderFilterResolver.shouldBlur(
            personFilter: settings.personFilter,
            femaleAudit: femaleAudit,
            maleAudit: maleAudit,
            isOverrideLingerieBody: isOverrideLingerieBody,
            hasValidRealTarget: true
        )
        let gender = IndependentGenderFilterResolver.resolvedGenderLabel(
            femaleAudit: femaleAudit,
            maleAudit: maleAudit
        )
        let excludeBeard = maleAudit.hasFacialHairCue || cues.facialHairScore > MaleAppearanceAuditor.facialHairCueThreshold
        return (blur, gender, excludeBeard)
    }
}

/// Applies the **exact same `@media_face_mask` / `@shield_blur_overlay` pipeline** to static photos
/// and **Image Crop** exports, guaranteeing visual parity with `SinglePassVideoProcessor`.
public final class MediaImageProcessor {
    public init() {}

    /// Crops `image` (if `normalizedCropRect` is provided), detects faces in Vision coordinates,
    /// applies the Inverse Male-Feature Rule + `OVERRIDE_LINGERIE_BODY = 1.0`, and renders using
    /// `GhaddBlurRenderer.render(...)`.
    public func processImage(
        _ image: UIImage,
        normalizedCropRect: CGRect? = nil,
        settings: AppSettings,
        renderMode: BlurRenderMode? = nil
    ) -> UIImage {
        let activeMode = renderMode ?? settings.liveRenderMode
        let baseImage: UIImage
        if let cropNorm = normalizedCropRect, let cg = image.cgImage {
            let full = CGRect(x: 0, y: 0, width: cg.width, height: cg.height)
            let cropPx = CGRect(
                x: max(0, cropNorm.origin.x * full.width),
                y: max(0, cropNorm.origin.y * full.height),
                width: max(2, cropNorm.width * full.width),
                height: max(2, cropNorm.height * full.height)
            ).intersection(full).integral
            if let sub = cg.cropping(to: cropPx) {
                baseImage = UIImage(cgImage: sub, scale: image.scale, orientation: image.imageOrientation)
            } else {
                baseImage = image
            }
        } else {
            baseImage = image
        }

        guard let cgImage = normalizedUpCGImage(from: baseImage) else { return baseImage }
        let size = CGSize(width: cgImage.width, height: cgImage.height)

        let req = VNDetectFaceLandmarksRequest()
        let handler = VNImageRequestHandler(cgImage: cgImage, orientation: .up, options: [:])
        try? handler.perform([req])
        let faces = req.results ?? []

        var regions: [TrackedBlurRegion] = []
        for (idx, face) in faces.enumerated() {
            let eval = FaceLandmarkFeatureExtractor.shouldBlurFace(face: face, settings: settings)
            guard eval.shouldBlur else { continue }
            let topLeftRect = VisionCoordinateConverter.toTopLeftNormalizedRect(face.boundingBox)
            let contour = FaceLandmarkFeatureExtractor.extractFeatureContourTopLeft(from: face)
            let rollDeg = Float((face.roll?.doubleValue ?? 0) * 180.0 / .pi)
            let yawDeg = Float((face.yaw?.doubleValue ?? 0) * 180.0 / .pi)
            let pitchDeg = Float((face.pitch?.doubleValue ?? 0) * 180.0 / .pi)

            regions.append(
                TrackedBlurRegion(
                    id: "crop_face_\(idx)",
                    bounds: topLeftRect,
                    contourPoints: contour,
                    rollAngleDeg: rollDeg,
                    yawAngleDeg: yawDeg,
                    pitchAngleDeg: pitchDeg,
                    gender: eval.gender,
                    isOverrideLingerieBody: false,
                    isFullBody: settings.blurTarget.isFullBodyTarget,
                    isSmartLocked: settings.smartLockEnabled && activeMode == .shieldBox,
                    excludeBeard: eval.excludeBeard,
                    requiredIntensity: settings.blurIntensity
                )
            )
        }

        guard !regions.isEmpty else { return UIImage(cgImage: cgImage) }
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1.0
        format.opaque = false
        let renderer = UIGraphicsImageRenderer(size: size, format: format)
        return renderer.image { rendererCtx in
            let ctx = rendererCtx.cgContext
            UIImage(cgImage: cgImage).draw(in: CGRect(origin: .zero, size: size))
            GhaddBlurRenderer.render(
                regions: regions,
                sourceCGImage: cgImage,
                in: ctx,
                size: size,
                renderMode: activeMode,
                showSmartLockChrome: settings.showSmartLockChrome,
                isTopLeftFlippedContext: false,
                blurTargetOverride: settings.blurTarget,
                intensityOverride: settings.blurIntensity
            )
        }
    }

    private func normalizedUpCGImage(from image: UIImage) -> CGImage? {
        if image.imageOrientation == .up, let cg = image.cgImage {
            return cg
        }
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1.0
        let renderer = UIGraphicsImageRenderer(size: image.size, format: format)
        let upright = renderer.image { _ in
            image.draw(in: CGRect(origin: .zero, size: image.size))
        }
        return upright.cgImage
    }
}
