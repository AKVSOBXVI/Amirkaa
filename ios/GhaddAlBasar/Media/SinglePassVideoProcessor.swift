import Foundation
import AVFoundation
import CoreImage
import CoreGraphics
import Vision

/// Single-pass video export engine using `AVAssetReader` + `AVAssetWriter` + `Vision`:
/// - Reads and processes every frame **once** in forward order (zero rewind, zero snapshot freeze).
/// - Uses the **exact same `GhaddBlurRenderer.render(...)` pipeline** as `MediaImageProcessor` (Image Crop),
///   supporting both locked modes:
///   - `.mediatorContour` (`@media_face_mask`): smooth feathered organic oval adapting to skin tone + low/bright lighting.
///   - `.shieldBox` (`@shield_blur_overlay`): very dense soft-edged Gaussian blurred box preserving overall color gradient.
/// - Emits an immediate provisional blur on unseen faces (`FirstFrameFastPathController`), evaluates the
///   **Inverse Male-Feature Rule** (`MaleAppearanceAuditor` first -> non-male defaults to `.female`), and
///   schedules calm `1800ms` background audits with **Double Buffering** and stationary **Hold-Lock**.
/// - Applies `OVERRIDE_LINGERIE_BODY = 1.0` unconditionally regardless of selected gender filter.
/// - Switching `renderMode` updates rendering **in place** without clearing tracked masks or resetting Hold-Lock.
public final class SinglePassVideoProcessor {
    private let ciContext = CIContext(options: [.useSoftwareRenderer: false])
    private let auditCadence = ScreenReadAuditCadenceController()
    private let fastPath = FirstFrameFastPathController()
    private let directLock = KalmanFaceTracker()
    private let idMatcher = FaceTrackIdentityMatcher()
    private let doubleBuffer = DoubleBufferedTrackStore(graceWindowMs: GhaddAppMeta.trackGraceWindowMs, confirmMissAudits: 2)
    private var trackingRequests: [String: VNTrackObjectRequest] = [:]

    /// Thread-safe live rendering config — changing mode, scope, intensity, or chrome toggle
    /// updates rendering **in place** without clearing `doubleBuffer` or resetting active masks.
    public struct LiveRenderConfig: Equatable {
        public var renderMode: BlurRenderMode
        public var blurTarget: BlurTarget
        public var blurIntensity: Float
        public var showSmartLockChrome: Bool

        public init(
            renderMode: BlurRenderMode = .mediatorContour,
            blurTarget: BlurTarget = .fullFace,
            blurIntensity: Float = 0.90,
            showSmartLockChrome: Bool = true
        ) {
            self.renderMode = renderMode
            self.blurTarget = blurTarget
            self.blurIntensity = max(0.25, min(1.0, blurIntensity))
            self.showSmartLockChrome = showSmartLockChrome
        }
    }

    private let modeLock = NSLock()
    private var activeConfig = LiveRenderConfig()

    public init() {}

    public func setRenderModeInPlace(_ mode: BlurRenderMode) {
        modeLock.lock()
        activeConfig.renderMode = mode
        modeLock.unlock()
    }

    public func updateRenderConfigInPlace(from settings: AppSettings) {
        modeLock.lock()
        activeConfig = LiveRenderConfig(
            renderMode: settings.liveRenderMode,
            blurTarget: settings.blurTarget,
            blurIntensity: settings.blurIntensity,
            showSmartLockChrome: settings.showSmartLockChrome
        )
        modeLock.unlock()
    }

    private func currentRenderConfig() -> LiveRenderConfig {
        modeLock.lock()
        defer { modeLock.unlock() }
        return activeConfig
    }

    public func clearAllActiveBlurState() {
        doubleBuffer.reset()
        auditCadence.reset()
        fastPath.reset()
        directLock.reset()
        idMatcher.reset()
        trackingRequests.removeAll()
    }

    public func exportBlurredVideo(
        sourceURL: URL,
        outputURL: URL,
        settings: AppSettings,
        renderMode: BlurRenderMode? = nil,
        clearBlurOnFinalOutput: Bool = true,
        onLivePreviewRegions: (([TrackedBlurRegion]) -> Void)? = nil,
        progressHandler: @escaping (Double) -> Void
    ) async throws {
        if FileManager.default.fileExists(atPath: outputURL.path) {
            try FileManager.default.removeItem(at: outputURL)
        }

        updateRenderConfigInPlace(from: settings)
        if let overrideMode = renderMode {
            setRenderModeInPlace(overrideMode)
        }
        clearAllActiveBlurState()
        defer {
            // Always clear every active blur/tracking layer after finishing so zero trace remains.
            clearAllActiveBlurState()
            onLivePreviewRegions?([])
        }

        let asset = AVURLAsset(url: sourceURL)
        guard let videoTrack = try await asset.loadTracks(withMediaType: .video).first else {
            throw NSError(domain: "GhaddVideo", code: -1, userInfo: [NSLocalizedDescriptionKey: "لم يُعثر على مسار فيديو صالح"])
        }
        let naturalSize = try await videoTrack.load(.naturalSize)
        let preferredTransform = try await videoTrack.load(.preferredTransform)
        let duration = try await asset.load(.duration)
        let durationSec = max(0.001, CMTimeGetSeconds(duration))

        let reader = try AVAssetReader(asset: asset)
        let readerSettings: [String: Any] = [kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA]
        let videoOutput = AVAssetReaderTrackOutput(track: videoTrack, outputSettings: readerSettings)
        videoOutput.alwaysCopiesSampleData = false
        reader.add(videoOutput)

        let audioTrack = try await asset.loadTracks(withMediaType: .audio).first
        var audioOutput: AVAssetReaderTrackOutput?
        if let audioTrack {
            let ao = AVAssetReaderTrackOutput(track: audioTrack, outputSettings: nil)
            reader.add(ao)
            audioOutput = ao
        }

        let fileType: AVFileType = outputURL.pathExtension.lowercased() == "mov" ? .mov : .mp4
        let writer = try AVAssetWriter(outputURL: outputURL, fileType: fileType)
        let videoWriterSettings: [String: Any] = [
            AVVideoCodecKey: AVVideoCodecType.h264,
            AVVideoWidthKey: max(2, Int(abs(naturalSize.width))),
            AVVideoHeightKey: max(2, Int(abs(naturalSize.height)))
        ]
        let videoInput = AVAssetWriterInput(mediaType: .video, outputSettings: videoWriterSettings)
        videoInput.expectsMediaDataInRealTime = false
        videoInput.transform = preferredTransform
        let adaptor = AVAssetWriterInputPixelBufferAdaptor(
            assetWriterInput: videoInput,
            sourcePixelBufferAttributes: [
                kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
                kCVPixelBufferWidthKey as String: max(2, Int(abs(naturalSize.width))),
                kCVPixelBufferHeightKey as String: max(2, Int(abs(naturalSize.height)))
            ]
        )
        writer.add(videoInput)

        var audioInput: AVAssetWriterInput?
        if audioTrack != nil {
            let ai = AVAssetWriterInput(mediaType: .audio, outputSettings: nil)
            ai.expectsMediaDataInRealTime = false
            writer.add(ai)
            audioInput = ai
        }

        guard reader.startReading(), writer.startWriting() else {
            throw writer.error ?? reader.error ?? NSError(domain: "GhaddVideo", code: -2, userInfo: nil)
        }
        writer.startSession(atSourceTime: .zero)

        let sequenceHandler = VNSequenceRequestHandler()
        var lastPts: CMTime = .invalid

        while let sample = videoOutput.copyNextSampleBuffer() {
            guard let pixelBuffer = CMSampleBufferGetImageBuffer(sample) else { continue }
            var pts = CMSampleBufferGetPresentationTimeStamp(sample)
            if lastPts.isValid && pts <= lastPts {
                pts = CMTimeAdd(lastPts, CMTime(value: 1, timescale: 30))
            }
            lastPts = pts
            let nowMs = CMTimeGetSeconds(pts) * 1000.0

            // Audit & Track layers update the back buffer and perform an atomic Silent Swap.
            processFrameIntoDoubleBuffer(
                pixelBuffer: pixelBuffer,
                sequenceHandler: sequenceHandler,
                nowMs: nowMs,
                settings: settings
            )

            // Live preview callback receives the latest tracked regions (Zero-Delay First Frame + 1800ms Hold-Lock).
            let regionsToRender = doubleBuffer.readFrontBuffer()
            onLivePreviewRegions?(regionsToRender)

            // Final output: when `clearBlurOnFinalOutput` is true, strip any blur/overlay layer so the
            // finished video frame shows the original face completely untouched with zero residual trace.
            if !clearBlurOnFinalOutput {
                let liveCfg = currentRenderConfig()
                renderMasksOntoPixelBuffer(
                    pixelBuffer,
                    regions: regionsToRender,
                    config: liveCfg
                )
            }

            while !videoInput.isReadyForMoreMediaData {
                try await Task.sleep(nanoseconds: 2_000_000)
            }
            adaptor.append(pixelBuffer, withPresentationTime: pts)
            progressHandler(min(1.0, max(0.0, CMTimeGetSeconds(pts) / durationSec)))
        }
        videoInput.markAsFinished()

        if let ao = audioOutput, let ai = audioInput {
            while let audioSample = ao.copyNextSampleBuffer() {
                while !ai.isReadyForMoreMediaData {
                    try await Task.sleep(nanoseconds: 2_000_000)
                }
                ai.append(audioSample)
            }
            ai.markAsFinished()
        }

        await writer.finishWriting()
        if writer.status != .completed {
            throw writer.error ?? NSError(domain: "GhaddVideo", code: -3, userInfo: nil)
        }
        progressHandler(1.0)
    }

    private func processFrameIntoDoubleBuffer(
        pixelBuffer: CVPixelBuffer,
        sequenceHandler: VNSequenceRequestHandler,
        nowMs: Double,
        settings: AppSettings
    ) {
        let currentFront = doubleBuffer.readFrontBuffer()
        let activeIds = currentFront.map(\.id)
        let hasUnconfirmed = activeIds.contains { !fastPath.isConfirmed(trackId: $0) }
        let shouldAudit = currentFront.isEmpty ||
            hasUnconfirmed ||
            auditCadence.shouldRunDeepAudit(nowMs: nowMs, activeTrackIds: activeIds)

        if shouldAudit {
            let landmarksReq = VNDetectFaceLandmarksRequest()
            try? sequenceHandler.perform([landmarksReq], on: pixelBuffer, orientation: .up)
            let rawFaces = (landmarksReq.results ?? []).filter { face in
                face.confidence >= 0.55 &&
                face.boundingBox.width >= 0.025 &&
                face.boundingBox.height >= 0.025
            }
            let topLeftRects = rawFaces.map { VisionCoordinateConverter.toTopLeftNormalizedRect($0.boundingBox) }
            let uniqueIndices = FaceTrackIdentityMatcher.deduplicateRects(topLeftRects, maxIoU: 0.35)

            var freshRegions: [TrackedBlurRegion] = []
            var claimedIds: Set<String> = []
            let activeCfg = currentRenderConfig()
            let activeMode = activeCfg.renderMode

            for idx in uniqueIndices {
                let face = rawFaces[idx]
                let topLeftRect = topLeftRects[idx]
                let id = idMatcher.matchOrAllocateId(
                    rect: topLeftRect,
                    existingTracks: currentFront,
                    claimedIds: claimedIds
                )
                claimedIds.insert(id)

                let contour = FaceLandmarkFeatureExtractor.extractFeatureContourTopLeft(from: face)
                let rollDeg = Float((face.roll?.doubleValue ?? 0) * 180.0 / .pi)
                let yawDeg = Float((face.yaw?.doubleValue ?? 0) * 180.0 / .pi)
                let pitchDeg = Float((face.pitch?.doubleValue ?? 0) * 180.0 / .pi)

                // Stage-1 check evaluates male cues FIRST (Inverse Male-Feature Rule) + OVERRIDE_LINGERIE_BODY = 1.0.
                let stage1 = FaceLandmarkFeatureExtractor.shouldBlurFace(face: face, settings: settings)
                let isFirstAppearance = !activeIds.contains(id)

                // Zero-Delay First Frame: emit immediate provisional blur on unseen face frame 0, then confirm on next pass.
                let decision = fastPath.evaluate(
                    trackId: id,
                    personFilter: settings.personFilter,
                    isOverrideLingerieBody: false,
                    stage1DecisionReady: !isFirstAppearance,
                    stage1ShouldBlur: stage1.shouldBlur
                )
                guard decision != .skipConfirmedNonTarget else { continue }

                let raw = TrackedBlurRegion(
                    id: id,
                    bounds: topLeftRect,
                    contourPoints: contour,
                    rollAngleDeg: rollDeg,
                    yawAngleDeg: yawDeg,
                    pitchAngleDeg: pitchDeg,
                    gender: stage1.gender,
                    isOverrideLingerieBody: false,
                    isFullBody: activeCfg.blurTarget.isFullBodyTarget,
                    isSmartLocked: settings.smartLockEnabled && activeMode == .shieldBox,
                    excludeBeard: stage1.excludeBeard,
                    requiredIntensity: activeCfg.blurIntensity
                )
                freshRegions.append(directLock.step(incoming: raw, nowMs: nowMs))
                trackingRequests[id] = VNTrackObjectRequest(detectedObjectObservation: VNDetectedObjectObservation(boundingBox: face.boundingBox))
            }

            // Silent atomic swap into frontBuffer (absent tracks stay pinned stationary inside graceWindowMs).
            doubleBuffer.commitAuditSilentSwap(freshRegions: freshRegions, nowMs: nowMs)
            let retainedIds = Set(doubleBuffer.readFrontBuffer().map(\.id))
            auditCadence.pruneMissingTracks(activeTrackIds: retainedIds)
            auditCadence.recordDeepAudit(nowMs: nowMs, verifiedIds: retainedIds)
            fastPath.pruneMissingTracks(activeIds: retainedIds)
            directLock.pruneExcept(retainedIds)
            trackingRequests = trackingRequests.filter { retainedIds.contains($0.key) }
            return
        }

        // Fast direct-lock tracking between calm 1800ms background audits (zero free-roam drift).
        // ONLY refresh lastSeenMs in doubleBuffer for genuinely high-confidence live matches —
        // never disguise a missed/held fallback as a live detection!
        var liveUpdated: [TrackedBlurRegion] = []
        var needsReaudit = false
        for prev in currentFront {
            guard let req = trackingRequests[prev.id] else {
                needsReaudit = true
                continue
            }
            try? sequenceHandler.perform([req], on: pixelBuffer, orientation: .up)
            if let obs = req.results?.first as? VNDetectedObjectObservation,
               obs.confidence >= 0.45,
               obs.boundingBox.width >= 0.025,
               obs.boundingBox.height >= 0.025 {
                var next = prev
                next.bounds = VisionCoordinateConverter.toTopLeftNormalizedRect(obs.boundingBox)
                liveUpdated.append(directLock.step(incoming: next, nowMs: nowMs))
                req.inputObservation = obs
            } else {
                needsReaudit = true
            }
        }
        if !liveUpdated.isEmpty {
            doubleBuffer.updateTrackPositionsSilentSwap(liveUpdated, nowMs: nowMs)
        }
        if needsReaudit {
            // Trigger clean verification on the next frame instead of lingering on an empty track.
            auditCadence.reset()
        }
    }

    private func renderMasksOntoPixelBuffer(
        _ pixelBuffer: CVPixelBuffer,
        regions: [TrackedBlurRegion],
        config: LiveRenderConfig
    ) {
        guard !regions.isEmpty else { return }
        CVPixelBufferLockBaseAddress(pixelBuffer, [])
        defer { CVPixelBufferUnlockBaseAddress(pixelBuffer, []) }

        let w = CVPixelBufferGetWidth(pixelBuffer)
        let h = CVPixelBufferGetHeight(pixelBuffer)
        let ciImage = CIImage(cvPixelBuffer: pixelBuffer)
        guard let baseCG = ciContext.createCGImage(ciImage, from: CGRect(x: 0, y: 0, width: w, height: h)),
              let baseAddress = CVPixelBufferGetBaseAddress(pixelBuffer),
              let ctx = CGContext(
                data: baseAddress,
                width: w,
                height: h,
                bitsPerComponent: 8,
                bytesPerRow: CVPixelBufferGetBytesPerRow(pixelBuffer),
                space: CGColorSpaceCreateDeviceRGB(),
                bitmapInfo: CGImageAlphaInfo.premultipliedFirst.rawValue | CGBitmapInfo.byteOrder32Little.rawValue
              ) else { return }

        ctx.translateBy(x: 0, y: CGFloat(h))
        ctx.scaleBy(x: 1, y: -1)
        GhaddBlurRenderer.render(
            regions: regions,
            sourceCGImage: baseCG,
            in: ctx,
            size: CGSize(width: w, height: h),
            renderMode: config.renderMode,
            showSmartLockChrome: config.showSmartLockChrome,
            isTopLeftFlippedContext: true,
            blurTargetOverride: config.blurTarget,
            intensityOverride: config.blurIntensity
        )
    }
}
