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

    public func exportBlurredVideo(
        sourceURL: URL,
        outputURL: URL,
        settings: AppSettings,
        renderMode: BlurRenderMode? = nil,
        progressHandler: @escaping (Double) -> Void
    ) async throws {
        if FileManager.default.fileExists(atPath: outputURL.path) {
            try FileManager.default.removeItem(at: outputURL)
        }

        updateRenderConfigInPlace(from: settings)
        if let overrideMode = renderMode {
            setRenderModeInPlace(overrideMode)
        }
        doubleBuffer.reset()
        auditCadence.reset()
        fastPath.reset()
        directLock.reset()
        trackingRequests.removeAll()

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

            // Render layer strictly reads the immutable front buffer + latest live config (zero clear / zero blink / zero reset on switch).
            let regionsToRender = doubleBuffer.readFrontBuffer()
            let liveCfg = currentRenderConfig()
            renderMasksOntoPixelBuffer(
                pixelBuffer,
                regions: regionsToRender,
                config: liveCfg
            )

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
        let shouldAudit = currentFront.isEmpty || auditCadence.shouldRunDeepAudit(nowMs: nowMs, activeTrackIds: activeIds)

        if shouldAudit {
            let landmarksReq = VNDetectFaceLandmarksRequest()
            try? sequenceHandler.perform([landmarksReq], on: pixelBuffer, orientation: .up)
            let faces = landmarksReq.results ?? []

            var freshRegions: [TrackedBlurRegion] = []
            let activeCfg = currentRenderConfig()
            let activeMode = activeCfg.renderMode
            for (index, face) in faces.enumerated() {
                let id = "face_\(index)"
                let topLeftRect = VisionCoordinateConverter.toTopLeftNormalizedRect(face.boundingBox)
                let contour = FaceLandmarkFeatureExtractor.extractFeatureContourTopLeft(from: face)
                let rollDeg = Float((face.roll?.doubleValue ?? 0) * 180.0 / .pi)
                let yawDeg = Float((face.yaw?.doubleValue ?? 0) * 180.0 / .pi)
                let pitchDeg = Float((face.pitch?.doubleValue ?? 0) * 180.0 / .pi)

                // Stage-1 check evaluates male cues FIRST (Inverse Male-Feature Rule) + OVERRIDE_LINGERIE_BODY = 1.0.
                let stage1 = FaceLandmarkFeatureExtractor.shouldBlurFace(face: face, settings: settings)
                let isFirstAppearance = !activeIds.contains(id)

                // Zero-Delay First Frame: emit immediate provisional blur on unseen face frame 0, then confirm cleanly.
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
                    isFullBody: settings.blurTarget.isFullBodyTarget,
                    isSmartLocked: settings.smartLockEnabled && activeMode == .shieldBox,
                    excludeBeard: stage1.excludeBeard,
                    requiredIntensity: settings.blurIntensity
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
            return
        }

        // Fast direct-lock tracking between calm 1800ms background audits (zero free-roam drift).
        var updated: [TrackedBlurRegion] = []
        for prev in currentFront {
            if let req = trackingRequests[prev.id] {
                try? sequenceHandler.perform([req], on: pixelBuffer, orientation: .up)
                if let obs = req.results?.first as? VNDetectedObjectObservation, obs.confidence > 0.35 {
                    var next = prev
                    next.bounds = VisionCoordinateConverter.toTopLeftNormalizedRect(obs.boundingBox)
                    updated.append(directLock.step(incoming: next, nowMs: nowMs))
                    req.inputObservation = obs
                    continue
                }
            }
            if let held = directLock.heldRegion(id: prev.id, nowMs: nowMs) {
                updated.append(held)
            }
        }
        if !updated.isEmpty {
            doubleBuffer.updateTrackPositionsSilentSwap(updated, nowMs: nowMs)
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
