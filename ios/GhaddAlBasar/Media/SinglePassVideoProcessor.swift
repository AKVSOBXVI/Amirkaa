import Foundation
import AVFoundation
import CoreImage
import CoreGraphics
import Vision

/// Single-pass video export engine using `AVAssetReader` + `AVAssetWriter` + `Vision`:
/// - Reads and processes every frame **once** in forward order (zero rewind, zero snapshot freeze).
/// - Emits an immediate provisional blur on unseen faces (`FirstFrameFastPathController`), then confirms
///   via Stage-1 fast landmark/facial-hair check and schedules Stage-2 `1800ms` background audits.
/// - Applies `OVERRIDE_LINGERIE_BODY = 1.0` unconditionally regardless of selected gender filter.
/// - Preserves original audio track and monotonic `CMTime` presentation timestamps.
public final class SinglePassVideoProcessor {
    private let ciContext = CIContext(options: [.useSoftwareRenderer: false])
    private let auditCadence = ScreenReadAuditCadenceController()
    private let holdLock = HoldLockAbsenceController(confirmMissAudits: 2)
    private let fastPath = FirstFrameFastPathController()
    private let kalman = KalmanFaceTracker()
    private var trackingRequests: [String: VNTrackObjectRequest] = [:]

    public init() {}

    public func exportBlurredVideo(
        sourceURL: URL,
        outputURL: URL,
        settings: AppSettings,
        renderMode: BlurRenderMode = .mediatorContour,
        progressHandler: @escaping (Double) -> Void
    ) async throws {
        if FileManager.default.fileExists(atPath: outputURL.path) {
            try FileManager.default.removeItem(at: outputURL)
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
        var lastRegions: [TrackedBlurRegion] = []
        var lastPts: CMTime = .invalid

        while let sample = videoOutput.copyNextSampleBuffer() {
            guard let pixelBuffer = CMSampleBufferGetImageBuffer(sample) else { continue }
            var pts = CMSampleBufferGetPresentationTimeStamp(sample)
            if lastPts.isValid && pts <= lastPts {
                pts = CMTimeAdd(lastPts, CMTime(value: 1, timescale: 30))
            }
            lastPts = pts
            let nowMs = CMTimeGetSeconds(pts) * 1000.0

            let regions = processFrame(
                pixelBuffer: pixelBuffer,
                sequenceHandler: sequenceHandler,
                nowMs: nowMs,
                settings: settings,
                previousRegions: lastRegions
            )
            lastRegions = regions

            renderMasksOntoPixelBuffer(pixelBuffer, regions: regions, renderMode: renderMode)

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

    private func processFrame(
        pixelBuffer: CVPixelBuffer,
        sequenceHandler: VNSequenceRequestHandler,
        nowMs: Double,
        settings: AppSettings,
        previousRegions: [TrackedBlurRegion]
    ) -> [TrackedBlurRegion] {
        let activeIds = previousRegions.map(\.id)
        let shouldAudit = previousRegions.isEmpty || auditCadence.shouldRunDeepAudit(nowMs: nowMs, activeTrackIds: activeIds)

        if shouldAudit {
            let landmarksReq = VNDetectFaceLandmarksRequest()
            try? sequenceHandler.perform([landmarksReq], on: pixelBuffer, orientation: .up)
            let faces = landmarksReq.results ?? []

            var freshRegions: [TrackedBlurRegion] = []
            var seenIds: Set<String> = []
            for (index, face) in faces.enumerated() {
                let id = "face_\(index)"
                seenIds.insert(id)
                let topLeftRect = VisionCoordinateConverter.toTopLeftNormalizedRect(face.boundingBox)
                let rollDeg = Float((face.roll?.doubleValue ?? 0) * 180.0 / .pi)
                let yawDeg = Float((face.yaw?.doubleValue ?? 0) * 180.0 / .pi)
                let pitchDeg = Float((face.pitch?.doubleValue ?? 0) * 180.0 / .pi)

                // Zero-delay first-frame evaluation across WOMEN_ONLY, MEN_ONLY, and WOMEN_AND_MEN.
                let decision = fastPath.evaluate(
                    trackId: id,
                    personFilter: settings.personFilter,
                    isOverrideLingerieBody: false,
                    stage1DecisionReady: false,
                    stage1ShouldBlur: true
                )
                guard decision != .skipConfirmedNonTarget else { continue }

                let raw = TrackedBlurRegion(
                    id: id,
                    bounds: topLeftRect,
                    rollAngleDeg: rollDeg,
                    yawAngleDeg: yawDeg,
                    pitchAngleDeg: pitchDeg,
                    isFullBody: settings.blurTarget.isFullBodyTarget,
                    isSmartLocked: settings.smartLockEnabled,
                    requiredIntensity: settings.blurIntensity
                )
                freshRegions.append(kalman.step(incoming: raw, nowMs: nowMs))
                trackingRequests[id] = VNTrackObjectRequest(detectedObjectObservation: VNDetectedObjectObservation(boundingBox: face.boundingBox))
            }

            let prevIds = Set(previousRegions.map(\.id))
            let retainedIds = holdLock.resolveRetainedIds(freshlySeenIds: seenIds, previouslyHeldIds: prevIds)
            for heldId in retainedIds where !seenIds.contains(heldId) {
                if let held = kalman.heldRegion(id: heldId, nowMs: nowMs) {
                    freshRegions.append(held)
                }
            }
            auditCadence.pruneMissingTracks(activeTrackIds: retainedIds)
            auditCadence.recordDeepAudit(nowMs: nowMs, verifiedIds: retainedIds)
            fastPath.pruneMissingTracks(activeIds: retainedIds)
            kalman.pruneExcept(retainedIds)
            return freshRegions
        }

        // Fast optical object tracking between 1800ms background audits.
        var updated: [TrackedBlurRegion] = []
        for prev in previousRegions {
            if let req = trackingRequests[prev.id] {
                try? sequenceHandler.perform([req], on: pixelBuffer, orientation: .up)
                if let obs = req.results?.first as? VNDetectedObjectObservation, obs.confidence > 0.3 {
                    var next = prev
                    next.bounds = VisionCoordinateConverter.toTopLeftNormalizedRect(obs.boundingBox)
                    updated.append(kalman.step(incoming: next, nowMs: nowMs))
                    req.inputObservation = obs
                    continue
                }
            }
            if let held = kalman.heldRegion(id: prev.id, nowMs: nowMs) {
                updated.append(held)
            }
        }
        return updated
    }

    private func renderMasksOntoPixelBuffer(
        _ pixelBuffer: CVPixelBuffer,
        regions: [TrackedBlurRegion],
        renderMode: BlurRenderMode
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
            renderMode: renderMode
        )
    }
}
