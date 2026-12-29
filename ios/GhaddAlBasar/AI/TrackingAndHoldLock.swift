import Foundation
import CoreGraphics
import Vision

/// Unifies Vision's normalized bottom-left origin coordinates `(0,0 = bottom-left)`
/// with UIKit / CoreImage / AVAssetWriter top-left origin coordinates `(0,0 = top-left)`
/// so masks never invert vertically or drift onto the nose/background.
public enum VisionCoordinateConverter {
    /// Converts a normalized Vision bounding box (bottom-left origin) into top-left normalized `[0..1]`.
    public static func toTopLeftNormalizedRect(_ visionRect: CGRect) -> CGRect {
        let clampedX = max(0, min(1, visionRect.origin.x))
        let clampedW = max(0, min(1 - clampedX, visionRect.width))
        let topY = max(0, min(1, 1.0 - visionRect.origin.y - visionRect.height))
        let clampedH = max(0, min(1 - topY, visionRect.height))
        return CGRect(x: clampedX, y: topY, width: clampedW, height: clampedH)
    }

    /// Converts a top-left normalized rect back to Vision's bottom-left normalized rect (for `VNTrackObjectRequest`).
    public static func toVisionNormalizedRect(_ topLeftRect: CGRect) -> CGRect {
        let visionY = max(0, min(1, 1.0 - topLeftRect.origin.y - topLeftRect.height))
        return CGRect(x: topLeftRect.origin.x, y: visionY, width: topLeftRect.width, height: topLeftRect.height)
    }

    /// Converts a Vision face landmark point (relative to the face bbox, bottom-left) to top-left normalized `[0..1]` image space.
    public static func toTopLeftImagePoint(landmarkPoint: CGPoint, faceBoundingBoxVision: CGRect) -> CGPoint {
        let imgX = faceBoundingBoxVision.origin.x + landmarkPoint.x * faceBoundingBoxVision.width
        let imgYBottomLeft = faceBoundingBoxVision.origin.y + landmarkPoint.y * faceBoundingBoxVision.height
        return CGPoint(
            x: max(0, min(1, imgX)),
            y: max(0, min(1, 1.0 - imgYBottomLeft))
        )
    }

    /// Converts a top-left normalized rect to CoreImage pixel coordinates (bottom-left origin in CIImage space).
    public static func toCoreImagePixelRect(_ topLeftNorm: CGRect, imageSize: CGSize) -> CGRect {
        let w = imageSize.width
        let h = imageSize.height
        let x = topLeftNorm.origin.x * w
        let rectW = topLeftNorm.width * w
        let rectH = topLeftNorm.height * h
        let yBottom = (1.0 - topLeftNorm.origin.y - topLeftNorm.height) * h
        return CGRect(x: x, y: yBottom, width: rectW, height: rectH)
    }

    /// Builds an explicit affine transform mapping unit-circle mask space to pixel-space face center,
    /// scale, yaw foreshortening, and roll rotation.
    public static func buildFaceAffineTransform(
        ovalRect: CGRect,
        rollAngleDeg: Float,
        yawAngleDeg: Float
    ) -> CGAffineTransform {
        let safeYaw = max(-60, min(60, yawAngleDeg))
        let yawScaleX = CGFloat(max(0.78, min(1.0, cos(Double(safeYaw) * .pi / 180.0))))
        let rx = max(1, ovalRect.width * 0.5 * yawScaleX)
        let ry = max(1, ovalRect.height * 0.5)
        let rollRad = abs(rollAngleDeg) >= 1.5 ? CGFloat(max(-45, min(45, rollAngleDeg))) * .pi / 180.0 : 0

        var t = CGAffineTransform.identity
        t = t.translatedBy(x: ovalRect.midX, y: ovalRect.midY)
        if rollRad != 0 {
            t = t.rotated(by: rollRad)
        }
        t = t.scaledBy(x: rx, y: ry)
        return t
    }
}

/// Schedules calm `1800ms` background re-audits while keeping every live frame unblocked.
public final class ScreenReadAuditCadenceController {
    public let auditIntervalMs: Double
    private var lastDeepAuditMs: Double = -1
    private var verifiedTrackIds: Set<String> = []

    public init(auditIntervalMs: Double = GhaddAppMeta.screenReadAuditIntervalMs) {
        self.auditIntervalMs = auditIntervalMs
    }

    public func shouldRunDeepAudit(nowMs: Double, activeTrackIds: [String]) -> Bool {
        if lastDeepAuditMs < 0 { return true }
        if activeTrackIds.contains(where: { !verifiedTrackIds.contains($0) }) { return true }
        return (nowMs - lastDeepAuditMs) >= auditIntervalMs
    }

    public func recordDeepAudit(nowMs: Double, verifiedIds: Set<String>) {
        lastDeepAuditMs = nowMs
        verifiedTrackIds.formUnion(verifiedIds)
    }

    public func pruneMissingTracks(activeTrackIds: Set<String>) {
        verifiedTrackIds.formIntersection(activeTrackIds)
    }

    public func reset() {
        lastDeepAuditMs = -1
        verifiedTrackIds.removeAll()
    }
}

/// Prevents Shield Mode blinking during `1800ms` audit cycles: retains a locked person
/// across transient misses and only drops the lock after actual disappearance is confirmed.
public final class HoldLockAbsenceController {
    public let confirmMissAudits: Int
    private var consecutiveMissById: [String: Int] = [:]

    public init(confirmMissAudits: Int = 2) {
        self.confirmMissAudits = max(1, confirmMissAudits)
    }

    public func resolveRetainedIds(freshlySeenIds: Set<String>, previouslyHeldIds: Set<String>) -> Set<String> {
        var retained = freshlySeenIds
        for id in freshlySeenIds {
            consecutiveMissById.removeValue(forKey: id)
        }
        for id in previouslyHeldIds where !freshlySeenIds.contains(id) {
            let misses = (consecutiveMissById[id] ?? 0) + 1
            if misses < confirmMissAudits {
                consecutiveMissById[id] = misses
                retained.insert(id)
            } else {
                consecutiveMissById.removeValue(forKey: id)
            }
        }
        consecutiveMissById = consecutiveMissById.filter { retained.contains($0.key) }
        return retained
    }

    public func reset() {
        consecutiveMissById.removeAll()
    }
}

/// Zero-Delay First Frame provisional blur controller (Two-Stage Fast-Path + 1800ms Confirmation):
/// - On the VERY FIRST frame a face appears, emits an immediate provisional blur mask (zero wait!)
///   across ALL three modes (`WOMEN_ONLY`, `MEN_ONLY`, `WOMEN_AND_MEN`).
/// - Immediately resolves/confirms once Stage-1 fast facial/beard audit completes, and keeps
///   locked masks active silently across Stage-2 `1800ms` background re-audits.
public enum FastPathDecision {
    case blurProvisionally
    case blurConfirmed
    case skipConfirmedNonTarget
}

public final class FirstFrameFastPathController {
    private var confirmedDecisions: [String: FastPathDecision] = [:]

    public init() {}

    public func evaluate(
        trackId: String,
        personFilter: PersonFilter,
        isOverrideLingerieBody: Bool,
        stage1DecisionReady: Bool,
        stage1ShouldBlur: Bool
    ) -> FastPathDecision {
        // Mandatory override always blurs instantly with zero delay across every filter mode.
        if isOverrideLingerieBody {
            confirmedDecisions[trackId] = .blurConfirmed
            return .blurConfirmed
        }
        if stage1DecisionReady {
            let decision: FastPathDecision = stage1ShouldBlur ? .blurConfirmed : .skipConfirmedNonTarget
            confirmedDecisions[trackId] = decision
            return decision
        }
        if let existing = confirmedDecisions[trackId] {
            return existing
        }
        // Unseen face on frame 0: emit immediate protective blur in the SAME frame (no lag).
        _ = personFilter
        return .blurProvisionally
    }

    public func pruneMissingTracks(activeIds: Set<String>) {
        confirmedDecisions = confirmedDecisions.filter { activeIds.contains($0.key) }
    }

    public func reset() {
        confirmedDecisions.removeAll()
    }
}

/// Kalman alpha-beta tracker smoothing position, width/height scale, and roll/yaw/pitch
/// with instant reversal snap (zero trailing lag on fast left-right sweeps).
public final class KalmanFaceTracker {
    private var stateById: [String: TrackState] = [:]

    private struct TrackState {
        var region: TrackedBlurRegion
        var lastTimestampMs: Double
    }

    public init() {}

    public func step(incoming: TrackedBlurRegion, nowMs: Double) -> TrackedBlurRegion {
        guard let prev = stateById[incoming.id] else {
            stateById[incoming.id] = TrackState(region: incoming, lastTimestampMs: nowMs)
            return incoming
        }

        let dtSec = Float(max(0.010, min(0.500, (nowMs - prev.lastTimestampMs) / 1000.0)))
        let p = prev.region
        let dx = Float(incoming.bounds.midX - p.bounds.midX)
        let dy = Float(incoming.bounds.midY - p.bounds.midY)
        let dw = Float(incoming.bounds.width - p.bounds.width)
        let dh = Float(incoming.bounds.height - p.bounds.height)

        let rawVx = max(-3.5, min(3.5, dx / dtSec))
        let rawVy = max(-3.5, min(3.5, dy / dtSec))
        let rawVw = max(-2.0, min(2.0, dw / dtSec))
        let rawVh = max(-2.0, min(2.0, dh / dtSec))

        let reversedX = p.velocityX * rawVx < 0
        let reversedY = p.velocityY * rawVy < 0

        let predCx = Float(p.bounds.midX) + p.velocityX * dtSec
        let predCy = Float(p.bounds.midY) + p.velocityY * dtSec
        let predW = max(0.004, min(1.0, Float(p.bounds.width) + p.velocityW * dtSec))
        let predH = max(0.004, min(1.0, Float(p.bounds.height) + p.velocityH * dtSec))

        let speed = hypot(rawVx, rawVy)
        let alpha: Float = (reversedX || reversedY) ? 1.0 : min(0.94, max(0.68, 0.68 + (speed / 1.1) * 0.26))
        let beta: Float = (reversedX || reversedY) ? 1.0 : min(0.62, max(0.28, 0.28 + (speed / 1.0) * 0.34))

        let resX = Float(incoming.bounds.midX) - predCx
        let resY = Float(incoming.bounds.midY) - predCy
        let resW = Float(incoming.bounds.width) - predW
        let resH = Float(incoming.bounds.height) - predH

        let newCx = reversedX ? Float(incoming.bounds.midX) : max(0, min(1, predCx + resX * alpha))
        let newCy = reversedY ? Float(incoming.bounds.midY) : max(0, min(1, predCy + resY * alpha))
        let newW = max(0.004, min(1.0, predW + resW * alpha))
        let newH = max(0.004, min(1.0, predH + resH * alpha))

        var updated = incoming
        updated.bounds = CGRect(
            x: CGFloat(max(0, newCx - newW * 0.5)),
            y: CGFloat(max(0, newCy - newH * 0.5)),
            width: CGFloat(newW),
            height: CGFloat(newH)
        )
        updated.velocityX = reversedX ? rawVx : max(-3.5, min(3.5, p.velocityX + (beta * resX / dtSec)))
        updated.velocityY = reversedY ? rawVy : max(-3.5, min(3.5, p.velocityY + (beta * resY / dtSec)))
        updated.velocityW = max(-2.0, min(2.0, p.velocityW + (beta * resW / dtSec)))
        updated.velocityH = max(-2.0, min(2.0, p.velocityH + (beta * resH / dtSec)))
        updated.rollAngleDeg = p.rollAngleDeg + (incoming.rollAngleDeg - p.rollAngleDeg) * alpha
        updated.yawAngleDeg = p.yawAngleDeg + (incoming.yawAngleDeg - p.yawAngleDeg) * alpha
        updated.pitchAngleDeg = p.pitchAngleDeg + (incoming.pitchAngleDeg - p.pitchAngleDeg) * alpha
        updated.isOverrideLingerieBody = p.isOverrideLingerieBody || incoming.isOverrideLingerieBody
        updated.isFullBody = updated.isFullBody || updated.isOverrideLingerieBody
        if updated.isOverrideLingerieBody {
            updated.requiredIntensity = GhaddAppMeta.overrideLingerieBodyIntensity
        }

        stateById[incoming.id] = TrackState(region: updated, lastTimestampMs: nowMs)
        return updated
    }

    public func heldRegion(id: String, nowMs: Double, maxHoldMs: Double = 2100.0) -> TrackedBlurRegion? {
        guard let prev = stateById[id] else { return nil }
        let elapsed = max(0, nowMs - prev.lastTimestampMs)
        guard elapsed <= maxHoldMs else {
            stateById.removeValue(forKey: id)
            return nil
        }
        return prev.region
    }

    public func pruneExcept(_ keepIds: Set<String>) {
        stateById = stateById.filter { keepIds.contains($0.key) }
    }

    public func reset() {
        stateById.removeAll()
    }
}
