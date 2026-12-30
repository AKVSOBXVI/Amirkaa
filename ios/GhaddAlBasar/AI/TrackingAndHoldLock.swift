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
        let rollRad = abs(rollAngleDeg) >= 0.8 ? CGFloat(max(-45, min(45, rollAngleDeg))) * .pi / 180.0 : 0

        var t = CGAffineTransform.identity
        t = t.translatedBy(x: ovalRect.midX, y: ovalRect.midY)
        if rollRad != 0 {
            t = t.rotated(by: rollRad)
        }
        t = t.scaledBy(x: rx, y: ry)
        return t
    }

    /// Expands a top-left normalized face anchor into a generous head-to-toe full-body normalized box
    /// so Shield Mode `جسم كامل` and `OVERRIDE_LINGERIE_BODY = 1.0f` obscure the entire person safely.
    public static func estimateFullBodyRectFromFace(_ faceRectTopLeft: CGRect) -> CGRect {
        let fw = max(0.02, faceRectTopLeft.width)
        let fh = max(0.02, faceRectTopLeft.height)
        let l = max(0, faceRectTopLeft.minX - fw * 1.15)
        let t = max(0, faceRectTopLeft.minY - fh * 0.44)
        let r = min(1, max(l + 0.02, faceRectTopLeft.maxX + fw * 1.15))
        let b = min(1, max(t + 0.02, faceRectTopLeft.maxY + fh * 4.90))
        return CGRect(x: l, y: t, width: r - l, height: b - t)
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

    public func isConfirmed(trackId: String) -> Bool {
        guard let d = confirmedDecisions[trackId] else { return false }
        return d == .blurConfirmed || d == .skipConfirmedNonTarget
    }

    public func pruneMissingTracks(activeIds: Set<String>) {
        confirmedDecisions = confirmedDecisions.filter { activeIds.contains($0.key) }
    }

    public func reset() {
        confirmedDecisions.removeAll()
    }
}

/// Deterministic spatial IoU + center-distance persistent TrackID matcher that prevents
/// duplicate/phantom locks and avoids swapping IDs when faces appear, disappear, or reorder.
public final class FaceTrackIdentityMatcher {
    private var nextId: Int = 1

    public init() {}

    public static func computeIoU(_ a: CGRect, _ b: CGRect) -> CGFloat {
        let inter = a.intersection(b)
        guard !inter.isNull, inter.width > 0, inter.height > 0 else { return 0 }
        let interArea = inter.width * inter.height
        let unionArea = max(1e-6, a.width * a.height + b.width * b.height - interArea)
        return interArea / unionArea
    }

    public static func deduplicateRects(_ rects: [CGRect], maxIoU: CGFloat = 0.35) -> [Int] {
        var kept: [Int] = []
        var accepted: [CGRect] = []
        for (idx, rect) in rects.enumerated() {
            guard rect.width >= 0.025, rect.height >= 0.025 else { continue }
            let overlaps = accepted.contains { computeIoU(rect, $0) >= maxIoU }
            if !overlaps {
                kept.append(idx)
                accepted.append(rect)
            }
        }
        return kept
    }

    public func matchOrAllocateId(
        rect: CGRect,
        existingTracks: [TrackedBlurRegion],
        claimedIds: Set<String>
    ) -> String {
        var bestId: String?
        var bestScore: CGFloat = 0
        for prev in existingTracks where !claimedIds.contains(prev.id) {
            let iou = Self.computeIoU(rect, prev.bounds)
            let dist = hypot(rect.midX - prev.bounds.midX, rect.midY - prev.bounds.midY)
            if iou >= 0.22 || dist <= 0.14 {
                let score = iou * 2.0 + max(0, 0.20 - dist)
                if score > bestScore {
                    bestScore = score
                    bestId = prev.id
                }
            }
        }
        if let matched = bestId {
            return matched
        }
        let allocated = "track_\(nextId)"
        nextId += 1
        return allocated
    }

    public func reset() {
        nextId = 1
    }
}

/// Double-buffered state container separating the **Render/Track Layer** (front buffer)
/// from the **Audit Layer** (back buffer):
/// - The Render Layer reads an immutable snapshot without blocking or seeing empty frames.
/// - The Audit Layer builds updates into the back buffer and performs a single atomic **Silent Swap**.
/// - Missing targets stay pinned stationary inside `graceWindowMs` (`1500ms–2500ms`) and are
///   only dropped after `confirmMissAudits` consecutive missed audits confirm real absence.
public final class DoubleBufferedTrackStore {
    public let graceWindowMs: Double
    public let confirmMissAudits: Int

    private let lock = NSLock()
    private var frontBuffer: [TrackedBlurRegion] = []
    private var lastSeenMsById: [String: Double] = [:]
    private var consecutiveMissById: [String: Int] = [:]

    public init(
        graceWindowMs: Double = GhaddAppMeta.trackGraceWindowMs,
        confirmMissAudits: Int = 2
    ) {
        self.graceWindowMs = max(1500.0, min(2500.0, graceWindowMs))
        self.confirmMissAudits = max(1, confirmMissAudits)
    }

    /// Read-only snapshot consumed by the Render/Track Layer (zero blocking, never wiped mid-audit).
    public func readFrontBuffer() -> [TrackedBlurRegion] {
        lock.lock()
        defer { lock.unlock() }
        return frontBuffer
    }

    /// Silent Swap from the Audit Layer: updates confirmed tracks directly, holds transient misses
    /// stationary within `graceWindowMs`, and swaps the entire array atomically in one step.
    public func commitAuditSilentSwap(freshRegions: [TrackedBlurRegion], nowMs: Double) {
        lock.lock()
        defer { lock.unlock() }

        var backBuffer: [TrackedBlurRegion] = []
        backBuffer.reserveCapacity(max(frontBuffer.count, freshRegions.count))
        var seenIds: Set<String> = []

        for var region in freshRegions {
            seenIds.insert(region.id)
            region.isHeldStationary = false
            region.velocityX = 0
            region.velocityY = 0
            region.velocityW = 0
            region.velocityH = 0
            lastSeenMsById[region.id] = nowMs
            consecutiveMissById.removeValue(forKey: region.id)
            backBuffer.append(region)
        }

        // Preserve absent tracks pinned stationary inside the grace window until absence is confirmed.
        for prev in frontBuffer where !seenIds.contains(prev.id) {
            let lastMs = lastSeenMsById[prev.id] ?? nowMs
            let elapsed = max(0, nowMs - lastMs)
            let misses = (consecutiveMissById[prev.id] ?? 0) + 1
            if misses < confirmMissAudits || elapsed < graceWindowMs {
                consecutiveMissById[prev.id] = misses
                var held = prev
                held.isHeldStationary = true
                held.velocityX = 0
                held.velocityY = 0
                held.velocityW = 0
                held.velocityH = 0
                backBuffer.append(held)
            } else {
                lastSeenMsById.removeValue(forKey: prev.id)
                consecutiveMissById.removeValue(forKey: prev.id)
            }
        }

        // Atomic Silent Swap (never leaves frontBuffer empty between audit cycles).
        frontBuffer = backBuffer
    }

    /// Direct position update from the fast per-frame tracker without re-running heavy audits.
    public func updateTrackPositionsSilentSwap(_ updatedRegions: [TrackedBlurRegion], nowMs: Double) {
        lock.lock()
        defer { lock.unlock() }

        var byId: [String: TrackedBlurRegion] = [:]
        for region in frontBuffer {
            byId[region.id] = region
        }
        for var next in updatedRegions {
            next.isHeldStationary = false
            next.velocityX = 0
            next.velocityY = 0
            next.velocityW = 0
            next.velocityH = 0
            lastSeenMsById[next.id] = nowMs
            consecutiveMissById.removeValue(forKey: next.id)
            byId[next.id] = next
        }
        frontBuffer = Array(byId.values)
    }

    public func reset() {
        lock.lock()
        defer { lock.unlock() }
        frontBuffer.removeAll()
        lastSeenMsById.removeAll()
        consecutiveMissById.removeAll()
    }
}

/// **Direct Screen-Read Lock** tracker (zero free-roam prediction / zero random drift):
/// - Snaps mask coordinates directly to the detected face position immediately wherever it appears.
/// - Applies only subtle micro-jitter damping on tiny movements (< 3% of frame) so the mask never wobbles.
/// - When detection drops transiently, holds the mask **pinned stationary** at its exact last confirmed
///   bounds within `maxHoldMs` — never drifting or roaming freely across the screen.
public final class KalmanFaceTracker {
    private var stateById: [String: TrackState] = [:]

    private struct TrackState {
        var region: TrackedBlurRegion
        var lastTimestampMs: Double
    }

    public init() {}

    public func step(incoming: TrackedBlurRegion, nowMs: Double) -> TrackedBlurRegion {
        guard let prev = stateById[incoming.id] else {
            var initial = incoming
            initial.velocityX = 0
            initial.velocityY = 0
            initial.velocityW = 0
            initial.velocityH = 0
            initial.isHeldStationary = false
            stateById[incoming.id] = TrackState(region: initial, lastTimestampMs: nowMs)
            return initial
        }

        let p = prev.region
        let dx = Float(incoming.bounds.midX - p.bounds.midX)
        let dy = Float(incoming.bounds.midY - p.bounds.midY)
        let jumpDist = hypot(dx, dy)

        // Faster direct snap on real face movement (> 0.015 normalized); crisp micro-damping only to stop pixel shimmer.
        let alpha: Float = jumpDist >= 0.015 ? 1.0 : 0.88
        let newCx = Float(p.bounds.midX) + dx * alpha
        let newCy = Float(p.bounds.midY) + dy * alpha
        let newW = Float(p.bounds.width) + Float(incoming.bounds.width - p.bounds.width) * alpha
        let newH = Float(p.bounds.height) + Float(incoming.bounds.height - p.bounds.height) * alpha

        var updated = incoming
        updated.bounds = CGRect(
            x: CGFloat(max(0, min(1, newCx - newW * 0.5))),
            y: CGFloat(max(0, min(1, newCy - newH * 0.5))),
            width: CGFloat(max(0.004, min(1.0, newW))),
            height: CGFloat(max(0.004, min(1.0, newH)))
        )
        // Zero free-roam velocity drift.
        updated.velocityX = 0
        updated.velocityY = 0
        updated.velocityW = 0
        updated.velocityH = 0
        updated.isHeldStationary = false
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

    /// Returns the last confirmed position pinned stationary (zero drift) inside `maxHoldMs`.
    public func heldRegion(id: String, nowMs: Double, maxHoldMs: Double = GhaddAppMeta.trackGraceWindowMs) -> TrackedBlurRegion? {
        guard let prev = stateById[id] else { return nil }
        let elapsed = max(0, nowMs - prev.lastTimestampMs)
        guard elapsed <= maxHoldMs else {
            stateById.removeValue(forKey: id)
            return nil
        }
        var held = prev.region
        held.velocityX = 0
        held.velocityY = 0
        held.velocityW = 0
        held.velocityH = 0
        held.isHeldStationary = true
        return held
    }

    public func pruneExcept(_ keepIds: Set<String>) {
        stateById = stateById.filter { keepIds.contains($0.key) }
    }

    public func reset() {
        stateById.removeAll()
    }
}
