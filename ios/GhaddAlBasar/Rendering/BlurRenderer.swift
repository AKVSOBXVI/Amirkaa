import Foundation
import CoreGraphics
import CoreImage
import UIKit

/// Renders the two locked visual references for **غضّ البصر (iOS)**:
///
/// 1. **Media Mode (`.mediatorContour` — `@media_face_mask`)**:
///    - Smooth, feathered **organic oval** covering **facial features ONLY** (brows, eyes, nose,
///      mouth, and chin) — keeping hair, hat/cap (القبعة/الطاقية), beard, clothes, and background
///      crisp and untouched outside with zero sharp rectangular edges.
///    - Automatically adapts to **both low-light (dim) and bright-light (sunlit) references** by
///      sampling surrounding skin-tone pixels (median, outlier-resistant) plus ambient luminance
///      and smoothly shifting warmth, saturation, and depth.
///    - Uses the **exact same renderer** across Image Crop and Single-Pass Camera/Video export,
///      transforming strictly by face roll, yaw foreshortening, scale, and position.
///
/// 2. **Shield Mode (`.shieldBox` — `@shield_blur_overlay`)**:
///    - Very dense, soft-edged Gaussian blurred rounded square/rectangle that thoroughly obscures
///      all recognizable facial/body features while **preserving the overall color gradient** of
///      the scene underneath (never a flat gray sticker box).
///    - Respects `showSmartLockChrome` toggle to show/hide green tracking corners & `"قفل ذكي"` badge.
public enum GhaddBlurRenderer {

    private static let baseHazeR: CGFloat = 122.0 / 255.0
    private static let baseHazeG: CGFloat = 111.0 / 255.0
    private static let baseHazeB: CGFloat = 103.0 / 255.0
    private static let ciContext = CIContext(options: [.useSoftwareRenderer: false])

    public struct AdaptiveSkinSample: Equatable {
        public let r: CGFloat
        public let g: CGFloat
        public let b: CGFloat
        public let ambientLuma: CGFloat
        public let lightingProfile: LightingProfile

        public enum LightingProfile: String {
            case lowLight
            case balanced
            case brightLight
        }
    }

    /// Generous **vertical** rounded-rectangle safety margin for Shield Mode `الوجه بالكامل`: covers forehead,
    /// eyes, nose, mouth, jawline, ears, and full scalp/side hair so zero features leak.
    /// Enforces a vertical portrait ratio (`height >= width * 1.24`) clamped safely to `boundsSize`.
    public static func computeShieldFaceBox(faceRect: CGRect, boundsSize: CGSize) -> CGRect {
        let side = faceRect.width * 0.22
        let top = faceRect.height * 0.38
        let bottom = faceRect.height * 0.18
        let l = max(0, faceRect.minX - side)
        var t = max(0, faceRect.minY - top)
        let r = min(boundsSize.width, faceRect.maxX + side)
        var b = min(boundsSize.height, faceRect.maxY + bottom)
        let boxW = max(2, r - l)
        let boxH = max(2, b - t)
        let minVerticalH = boxW * 1.24
        if boxH < minVerticalH {
            let extra = minVerticalH - boxH
            t = max(0, t - extra * 0.42)
            b = min(boundsSize.height, b + extra * 0.58)
        }
        return CGRect(x: l, y: t, width: max(2, r - l), height: max(2, b - t))
    }

    public static func computeShieldFullBodyBox(bodyRect: CGRect, boundsSize: CGSize) -> CGRect {
        let side = bodyRect.width * 0.08
        let top = bodyRect.height * 0.06
        let bottom = bodyRect.height * 0.04
        let l = max(0, bodyRect.minX - side)
        let t = max(0, bodyRect.minY - top)
        let r = min(boundsSize.width, bodyRect.maxX + side)
        let b = min(boundsSize.height, bodyRect.maxY + bottom)
        return CGRect(x: l, y: t, width: max(2, r - l), height: max(2, b - t))
    }

    /// Tight forehead-to-chin oval covering facial features ONLY (excludes hair, hat/cap, clothes,
    /// background, and the lower beard area when `excludeBeard` is set).
    /// When `contourPoints` (normalized top-left) span the face sufficiently, tightens inner edges
    /// softly inside the face contour without ever collapsing to an isolated nose spot.
    public static func computeMediaFeaturesOval(
        faceRect: CGRect,
        boundsSize: CGSize,
        excludeBeard: Bool,
        contourPointsNormalized: [CGPoint] = []
    ) -> CGRect {
        let side = faceRect.width * 0.025
        let top = faceRect.height * 0.09
        let bottom = faceRect.height * (excludeBeard ? -0.06 : 0.025)
        var l = max(0, faceRect.minX - side)
        var t = max(0, faceRect.minY - top)
        var r = min(boundsSize.width, faceRect.maxX + side)
        var b = max(t + 2, min(boundsSize.height, faceRect.maxY + bottom))

        // Optionally refine vertically/horizontally from landmarks when they span >= 55% of face rect
        // (guards against sparse nose-only contours collapsing the mask).
        if contourPointsNormalized.count >= 6 {
            let xs = contourPointsNormalized.map { $0.x * boundsSize.width }
            let ys = contourPointsNormalized.map { $0.y * boundsSize.height }
            if let minX = xs.min(), let maxX = xs.max(), let minY = ys.min(), let maxY = ys.max(),
               (maxX - minX) >= faceRect.width * 0.55,
               (maxY - minY) >= faceRect.height * 0.50 {
                // Blend gently toward landmark span while strictly excluding hat/hair above brow line.
                let padX = (maxX - minX) * 0.06
                let padTop = (maxY - minY) * 0.14
                let padBot = (maxY - minY) * (excludeBeard ? 0.0 : 0.05)
                l = max(0, l * 0.45 + (minX - padX) * 0.55)
                r = min(boundsSize.width, r * 0.45 + (maxX + padX) * 0.55)
                t = max(0, t * 0.45 + (minY - padTop) * 0.55)
                b = min(boundsSize.height, b * 0.45 + (maxY + padBot) * 0.55)
            }
        }

        return CGRect(x: l, y: t, width: max(2, r - l), height: max(2, b - t))
    }

    /// Reads an RGB pixel cleanly regardless of RGBA vs BGRA (`byteOrder32Little` pixel buffers).
    private static func readRGB(
        ptr: UnsafePointer<UInt8>,
        offset: Int,
        bitmapInfo: CGBitmapInfo,
        bpp: Int
    ) -> (CGFloat, CGFloat, CGFloat) {
        let byteOrder = bitmapInfo.intersection(.byteOrderMask)
        let alphaInfo = CGImageAlphaInfo(rawValue: bitmapInfo.rawValue & CGBitmapInfo.alphaInfoMask.rawValue)
        if bpp >= 4 && byteOrder == .byteOrder32Little &&
            (alphaInfo == .premultipliedFirst || alphaInfo == .first || alphaInfo == .noneSkipFirst) {
            // 32-bit little-endian BGRA (standard AVAssetWriter / CoreVideo pixel buffer layout)
            let b = CGFloat(ptr[offset]) / 255.0
            let g = CGFloat(ptr[offset + 1]) / 255.0
            let r = CGFloat(ptr[offset + 2]) / 255.0
            return (r, g, b)
        } else if bpp >= 4 && (alphaInfo == .premultipliedFirst || alphaInfo == .first || alphaInfo == .noneSkipFirst) {
            // ARGB
            let r = CGFloat(ptr[offset + 1]) / 255.0
            let g = CGFloat(ptr[offset + 2]) / 255.0
            let b = CGFloat(ptr[offset + 3]) / 255.0
            return (r, g, b)
        } else {
            // Standard RGBA / RGB
            let r = CGFloat(ptr[offset]) / 255.0
            let g = CGFloat(ptr[offset + 1]) / 255.0
            let b = CGFloat(ptr[offset + 2]) / 255.0
            return (r, g, b)
        }
    }

    /// Samples surrounding skin tone from forehead, cheeks, and temples via an outlier-resistant median,
    /// AND measures surrounding ambient luminance to adapt seamlessly to **both low-light and bright-light scenes**.
    public static func sampleAdaptiveSkinTone(
        from cgImage: CGImage,
        faceRectTopLeft: CGRect
    ) -> AdaptiveSkinSample {
        let imgW = cgImage.width
        let imgH = cgImage.height
        guard imgW >= 8, imgH >= 8 else {
            return AdaptiveSkinSample(r: baseHazeR, g: baseHazeG, b: baseHazeB, ambientLuma: 0.50, lightingProfile: .balanced)
        }

        // Expand slightly around the face to estimate ambient scene lighting without hitting the center features.
        let padW = faceRectTopLeft.width * 0.25
        let padH = faceRectTopLeft.height * 0.25
        let cropX = max(0, Int((faceRectTopLeft.minX - padW).rounded()))
        let cropY = max(0, Int((faceRectTopLeft.minY - padH).rounded()))
        let cropMaxX = min(imgW, Int((faceRectTopLeft.maxX + padW).rounded()))
        let cropMaxY = min(imgH, Int((faceRectTopLeft.maxY + padH).rounded()))
        let crop = CGRect(
            x: cropX,
            y: cropY,
            width: max(8, cropMaxX - cropX),
            height: max(8, cropMaxY - cropY)
        )
        guard let sub = cgImage.cropping(to: crop),
              let dataProvider = sub.dataProvider,
              let data = dataProvider.data,
              let ptr = CFDataGetBytePtr(data) else {
            return AdaptiveSkinSample(r: baseHazeR, g: baseHazeG, b: baseHazeB, ambientLuma: 0.50, lightingProfile: .balanced)
        }

        let bpp = max(3, sub.bitsPerPixel / 8)
        let bpr = sub.bytesPerRow
        let info = sub.bitmapInfo

        // Relative coordinates for inner skin ring (forehead, cheeks, temples) skipping hair/hat/beard/eyes.
        let innerRect = CGRect(
            x: (faceRectTopLeft.minX - CGFloat(cropX)) / CGFloat(sub.width),
            y: (faceRectTopLeft.minY - CGFloat(cropY)) / CGFloat(sub.height),
            width: faceRectTopLeft.width / CGFloat(sub.width),
            height: faceRectTopLeft.height / CGFloat(sub.height)
        )
        let ys: [CGFloat] = [0.16, 0.26, 0.44, 0.58, 0.70]
        let xs: [CGFloat] = [0.14, 0.26, 0.50, 0.74, 0.86]

        var skinR: [CGFloat] = []
        var skinG: [CGFloat] = []
        var skinB: [CGFloat] = []
        var ambientLumas: [CGFloat] = []

        for (yi, yf) in ys.enumerated() {
            let ny = max(0, min(1, innerRect.minY + innerRect.height * yf))
            let py = min(sub.height - 1, max(0, Int(ny * CGFloat(sub.height))))
            for (xi, xf) in xs.enumerated() {
                if yi >= 2 && xi == 2 { continue } // skip inner nose/mouth/eyes
                let nx = max(0, min(1, innerRect.minX + innerRect.width * xf))
                let px = min(sub.width - 1, max(0, Int(nx * CGFloat(sub.width))))
                let (r, g, b) = readRGB(ptr: ptr, offset: py * bpr + px * bpp, bitmapInfo: info, bpp: bpp)
                let luma = 0.299 * r + 0.587 * g + 0.114 * b
                ambientLumas.append(luma)
                // Accept wider range so dim low-light skin isn't dropped, while excluding pitch-black hair/hat & blown glare.
                if luma >= 0.12 && luma <= 0.96 {
                    skinR.append(r)
                    skinG.append(g)
                    skinB.append(b)
                }
            }
        }

        // Sample outer perimeter ring strictly for ambient lighting level (handles strong backlighting/dim rooms).
        for frac in [0.06, 0.25, 0.50, 0.75, 0.94] {
            let topX = min(sub.width - 1, max(0, Int(Double(sub.width) * frac)))
            let (rt, gt, bt) = readRGB(ptr: ptr, offset: topX * bpp, bitmapInfo: info, bpp: bpp)
            ambientLumas.append(0.299 * rt + 0.587 * gt + 0.114 * bt)
            let sideY = min(sub.height - 1, max(0, Int(Double(sub.height) * frac)))
            let (rl, gl, bl) = readRGB(ptr: ptr, offset: sideY * bpr, bitmapInfo: info, bpp: bpp)
            let (rr, gr, br) = readRGB(ptr: ptr, offset: sideY * bpr + (sub.width - 1) * bpp, bitmapInfo: info, bpp: bpp)
            ambientLumas.append(0.299 * rl + 0.587 * gl + 0.114 * bl)
            ambientLumas.append(0.299 * rr + 0.587 * gr + 0.114 * br)
        }

        let ambientLuma = ambientLumas.isEmpty ? 0.50 : median(ambientLumas)
        let profile: AdaptiveSkinSample.LightingProfile
        if ambientLuma < 0.38 {
            profile = .lowLight
        } else if ambientLuma > 0.66 {
            profile = .brightLight
        } else {
            profile = .balanced
        }

        guard !skinR.isEmpty else {
            // Fallback anchored to ambient lighting curve when no valid skin ring pixels are found.
            let mult: CGFloat = profile == .lowLight ? 0.72 : (profile == .brightLight ? 1.24 : 1.0)
            return AdaptiveSkinSample(
                r: min(0.86, baseHazeR * mult),
                g: min(0.82, baseHazeG * mult),
                b: min(0.78, baseHazeB * mult),
                ambientLuma: ambientLuma,
                lightingProfile: profile
            )
        }

        let rawMedR = median(skinR)
        let rawMedG = median(skinG)
        let rawMedB = median(skinB)

        // Smooth continuous lighting adaptation curve covering BOTH dim (low-light) and bright (sunlit) references.
        let clampedAmbient = max(0.18, min(0.92, ambientLuma))
        let lightingGain: CGFloat
        let skinWeight: CGFloat
        switch profile {
        case .lowLight:
            // Dim room reference: preserve natural darker depth so the oval never glows like a bright patch.
            lightingGain = 0.68 + (clampedAmbient - 0.18) * 0.90 // 0.68..0.86
            skinWeight = 0.62
        case .balanced:
            lightingGain = 0.88 + (clampedAmbient - 0.38) * 0.50 // 0.88..1.02
            skinWeight = 0.56
        case .brightLight:
            // Bright daylight reference: lift tone softly with surrounding illumination so it stays seamless.
            lightingGain = 1.02 + (clampedAmbient - 0.66) * 0.72 // 1.02..1.21
            skinWeight = 0.60
        }

        let minC: CGFloat = profile == .lowLight ? 0.22 : (profile == .brightLight ? 0.44 : 0.32)
        let maxC: CGFloat = profile == .lowLight ? 0.56 : (profile == .brightLight ? 0.84 : 0.68)
        let hazeWeight = 1.0 - skinWeight

        var rOut = max(minC, min(maxC, (rawMedR * skinWeight + baseHazeR * hazeWeight) * lightingGain))
        var gOut = max(minC - 0.03, min(maxC - 0.02, (rawMedG * skinWeight + baseHazeG * hazeWeight) * lightingGain))
        var bOut = max(minC - 0.05, min(maxC - 0.04, (rawMedB * skinWeight + baseHazeB * hazeWeight) * lightingGain))

        // Preserve warm natural skin harmony (r >= g >= b) without muddy green/blue cast.
        gOut = min(gOut, rOut)
        bOut = min(bOut, gOut)
        return AdaptiveSkinSample(r: rOut, g: gOut, b: bOut, ambientLuma: ambientLuma, lightingProfile: profile)
    }

    /// Draws all tracked masks into a CoreGraphics context matching the target frame dimensions.
    /// Set `isTopLeftFlippedContext = true` when drawing inside a Y-flipped `AVAssetWriter` pixel buffer
    /// so the `"قفل ذكي"` badge renders upright.
    public static func render(
        regions: [TrackedBlurRegion],
        sourceCGImage: CGImage,
        in ctx: CGContext,
        size: CGSize,
        renderMode: BlurRenderMode,
        showSmartLockChrome: Bool = true,
        isTopLeftFlippedContext: Bool = false,
        blurTargetOverride: BlurTarget? = nil,
        intensityOverride: Float? = nil
    ) {
        guard !regions.isEmpty else { return }
        // Deduplicate overlapping regions & reject tiny/empty boxes so chrome never stacks or floats over empty space.
        let validRegions = regions.filter { $0.bounds.width >= 0.025 && $0.bounds.height >= 0.025 }
        let uniqueIndices = FaceTrackIdentityMatcher.deduplicateRects(validRegions.map(\.bounds), maxIoU: 0.35)
        let cleanRegions = uniqueIndices.map { validRegions[$0] }
        guard !cleanRegions.isEmpty else { return }

        // Select at most ONE primary verified non-held target for Smart Lock corners & "قفل ذكي" badge.
        let primaryChromeId: String? = showSmartLockChrome
            ? cleanRegions
                .filter { $0.isSmartLocked && !$0.isHeldStationary }
                .max(by: { ($0.bounds.width * $0.bounds.height) < ($1.bounds.width * $1.bounds.height) })?
                .id
                ?? cleanRegions
                    .filter { !$0.isHeldStationary }
                    .max(by: { ($0.bounds.width * $0.bounds.height) < ($1.bounds.width * $1.bounds.height) })?
                    .id
            : nil

        for region in cleanRegions {
            let pxRect = CGRect(
                x: region.bounds.origin.x * size.width,
                y: region.bounds.origin.y * size.height,
                width: region.bounds.width * size.width,
                height: region.bounds.height * size.height
            )
            guard pxRect.width > 2, pxRect.height > 2 else { continue }

            let forceFullBody = region.isOverrideLingerieBody ||
                (blurTargetOverride?.isFullBodyTarget ?? region.isFullBody)
            let effIntensity = region.isOverrideLingerieBody
                ? GhaddAppMeta.overrideLingerieBodyIntensity
                : max(0.25, min(1.0, intensityOverride ?? region.requiredIntensity))

            // Locked unified references:
            // - `.shieldBox` (`@shield_blur_overlay`): very dense soft-edged Gaussian blurred rounded box preserving overall color gradient + optional single primary chrome badge.
            // - `.mediatorContour` (`@media_face_mask`): smooth feathered organic oval adapting to skin tone + low/bright ambient lighting, facial features ONLY.
            if renderMode == .shieldBox || forceFullBody {
                let box: CGRect
                if forceFullBody {
                    // Expand from face anchor to head-to-toe body bounds whenever region bounds only hold the face.
                    let normBody = region.bounds.height < 0.50
                        ? VisionCoordinateConverter.estimateFullBodyRectFromFace(region.bounds)
                        : region.bounds
                    let bodyPx = CGRect(
                        x: normBody.origin.x * size.width,
                        y: normBody.origin.y * size.height,
                        width: normBody.width * size.width,
                        height: normBody.height * size.height
                    )
                    box = computeShieldFullBodyBox(bodyRect: bodyPx, boundsSize: size)
                } else {
                    box = computeShieldFaceBox(faceRect: pxRect, boundsSize: size)
                }
                let drawChrome = showSmartLockChrome && (region.id == primaryChromeId)
                drawDenseShieldBlurOverlay(
                    in: ctx,
                    sourceCGImage: sourceCGImage,
                    rect: box,
                    imageSize: size,
                    rollDeg: forceFullBody ? 0 : region.rollAngleDeg,
                    intensity: effIntensity,
                    showSmartLockChrome: drawChrome,
                    isTopLeftFlippedContext: isTopLeftFlippedContext
                )
            } else {
                let oval = computeMediaFeaturesOval(
                    faceRect: pxRect,
                    boundsSize: size,
                    excludeBeard: region.excludeBeard,
                    contourPointsNormalized: region.contourPoints
                )
                let sample = sampleAdaptiveSkinTone(from: sourceCGImage, faceRectTopLeft: pxRect)
                drawMediaFaceMaskOval(
                    in: ctx,
                    sourceCGImage: sourceCGImage,
                    oval: oval,
                    imageSize: size,
                    rollDeg: region.rollAngleDeg,
                    yawDeg: region.yawAngleDeg,
                    sample: sample
                )
            }
        }
    }

    /// Renders `@media_face_mask`: combines a **high-density feathered Gaussian blur** inside the
    /// organic oval with a smooth ambient-matched skin-tone veil so facial features are thoroughly
    /// obscured while never appearing as a flat solid sticker block in cropped photos or videos.
    private static func drawMediaFaceMaskOval(
        in ctx: CGContext,
        sourceCGImage: CGImage,
        oval: CGRect,
        imageSize: CGSize,
        rollDeg: Float,
        yawDeg: Float,
        sample: AdaptiveSkinSample
    ) {
        let colorSpace = CGColorSpaceCreateDeviceRGB()
        let minDim = min(oval.width, oval.height)
        let cropRect = oval.insetBy(dx: -oval.width * 0.10, dy: -oval.height * 0.10)
            .intersection(CGRect(origin: .zero, size: imageSize)).integral

        ctx.saveGState()
        let affine = VisionCoordinateConverter.buildFaceAffineTransform(
            ovalRect: oval,
            rollAngleDeg: rollDeg,
            yawAngleDeg: yawDeg
        )

        // 1. Dense internal Gaussian blur pass masked by a silky feathered oval (hides features cleanly, zero sharp edges).
        var drewDenseBlur = false
        if cropRect.width >= 4, cropRect.height >= 4,
           let cropped = sourceCGImage.cropping(to: cropRect) {
            let inputCI = CIImage(cgImage: cropped).clampedToExtent()
            let blurRadius = Double(max(26, min(72, minDim * 0.36)))
            if let blur = CIFilter(name: "CIGaussianBlur") {
                blur.setValue(inputCI, forKey: kCIInputImageKey)
                blur.setValue(blurRadius, forKey: kCIInputRadiusKey)
                let extent = CGRect(origin: .zero, size: cropRect.size)
                if let output = blur.outputImage?.cropped(to: extent) {
                    // Build smooth radial oval alpha mask in local cropRect space honoring roll/yaw.
                    let maskRect = CGRect(
                        x: oval.minX - cropRect.minX,
                        y: oval.minY - cropRect.minY,
                        width: oval.width,
                        height: oval.height
                    )
                    if let maskCtx = CGContext(
                        data: nil,
                        width: max(4, Int(extent.width)),
                        height: max(4, Int(extent.height)),
                        bitsPerComponent: 8,
                        bytesPerRow: 0,
                        space: CGColorSpaceCreateDeviceGray(),
                        bitmapInfo: CGImageAlphaInfo.none.rawValue
                    ) {
                        maskCtx.setFillColor(gray: 0.0, alpha: 1.0)
                        maskCtx.fill(extent)
                        let maskAffine = VisionCoordinateConverter.buildFaceAffineTransform(
                            ovalRect: maskRect,
                            rollAngleDeg: rollDeg,
                            yawAngleDeg: yawDeg
                        )
                        let maskColors = [
                            CGColor(gray: 1.0, alpha: 1.0),
                            CGColor(gray: 1.0, alpha: 1.0),
                            CGColor(gray: 0.72, alpha: 1.0),
                            CGColor(gray: 0.25, alpha: 1.0),
                            CGColor(gray: 0.0, alpha: 1.0)
                        ] as CFArray
                        let maskStops: [CGFloat] = [0.0, 0.70, 0.84, 0.94, 1.0]
                        if let maskGrad = CGGradient(colorsSpace: CGColorSpaceCreateDeviceGray(), colors: maskColors, locations: maskStops) {
                            maskCtx.saveGState()
                            maskCtx.concatenate(maskAffine)
                            maskCtx.drawRadialGradient(
                                maskGrad,
                                startCenter: .zero,
                                startRadius: 0,
                                endCenter: .zero,
                                endRadius: 1.0,
                                options: [.drawsBeforeStartLocation]
                            )
                            maskCtx.restoreGState()
                        }
                        if let softMaskCG = maskCtx.makeImage(),
                           let blend = CIFilter(name: "CIBlendWithMask") {
                            blend.setValue(output, forKey: kCIInputImageKey)
                            blend.setValue(CIImage(color: .clear).cropped(to: extent), forKey: kCIInputBackgroundImageKey)
                            blend.setValue(CIImage(cgImage: softMaskCG), forKey: kCIInputMaskImageKey)
                            if let featheredOut = blend.outputImage,
                               let finalCG = ciContext.createCGImage(featheredOut, from: extent) {
                                ctx.draw(finalCG, in: cropRect)
                                drewDenseBlur = true
                            }
                        }
                    }
                }
            }
        }

        // 2. Harmonized ambient-matched skin-tone feathered veil layered smoothly over the dense blur.
        //    Softer when dense blur succeeded (preserves organic texture/gradient — never a flat block),
        //    denser only if CoreImage fallback is triggered.
        let coreAlpha: CGFloat = drewDenseBlur
            ? (sample.lightingProfile == .lowLight ? 0.82 : 0.76)
            : 0.96
        let coreStop: CGFloat = sample.lightingProfile == .lowLight ? 0.68 : 0.66
        let colors = [
            CGColor(red: sample.r, green: sample.g, blue: sample.b, alpha: coreAlpha),
            CGColor(red: sample.r, green: sample.g, blue: sample.b, alpha: coreAlpha * 0.96),
            CGColor(red: sample.r, green: sample.g, blue: sample.b, alpha: coreAlpha * 0.74),
            CGColor(red: sample.r, green: sample.g, blue: sample.b, alpha: coreAlpha * 0.40),
            CGColor(red: sample.r, green: sample.g, blue: sample.b, alpha: coreAlpha * 0.14),
            CGColor(red: sample.r, green: sample.g, blue: sample.b, alpha: 0.0)
        ] as CFArray
        let stops: [CGFloat] = [0.0, coreStop, 0.80, 0.89, 0.95, 1.0]
        if let gradient = CGGradient(colorsSpace: colorSpace, colors: colors, locations: stops) {
            ctx.concatenate(affine)
            ctx.drawRadialGradient(
                gradient,
                startCenter: .zero,
                startRadius: 0,
                endCenter: .zero,
                endRadius: 1.0,
                options: [.drawsBeforeStartLocation]
            )
        }
        ctx.restoreGState()
    }

    /// Renders `@shield_blur_overlay`: very dense Gaussian blur over a **vertical rounded rectangle**
    /// with a **smooth vertical neutral gradient gray veil** and **genuinely soft borderless feathered
    /// alpha edges** that thoroughly obscure details with zero sharp corners or visible frame.
    private static func drawDenseShieldBlurOverlay(
        in ctx: CGContext,
        sourceCGImage: CGImage,
        rect: CGRect,
        imageSize: CGSize,
        rollDeg: Float,
        intensity: Float,
        showSmartLockChrome: Bool,
        isTopLeftFlippedContext: Bool
    ) {
        let clampedIntensity = max(0.25, min(1.0, intensity))
        let minDim = min(rect.width, rect.height)
        let corner = max(14, min(54, minDim * 0.26))
        let featherRadius = max(12, min(44, minDim * 0.18))

        ctx.saveGState()
        if abs(rollDeg) >= 0.8 {
            ctx.translateBy(x: rect.midX, y: rect.midY)
            ctx.rotate(by: CGFloat(max(-45, min(45, rollDeg))) * .pi / 180.0)
            ctx.translateBy(x: -rect.midX, y: -rect.midY)
        }

        // Extra-dense Gaussian blur scaled directly by user's Blur Intensity slider (0.25...1.0).
        let radius = Double(max(24, min(120, minDim * (0.24 + CGFloat(clampedIntensity) * 0.54))))
        let cropRect = rect.intersection(CGRect(origin: .zero, size: imageSize)).integral
        var drewBlurredImage = false
        var cachedSoftMaskCG: CGImage? = nil
        if cropRect.width >= 4, cropRect.height >= 4,
           let cropped = sourceCGImage.cropping(to: cropRect) {
            let inputCI = CIImage(cgImage: cropped).clampedToExtent()
            if let blur = CIFilter(name: "CIGaussianBlur") {
                blur.setValue(inputCI, forKey: kCIInputImageKey)
                blur.setValue(radius, forKey: kCIInputRadiusKey)
                if let output = blur.outputImage {
                    let extent = CGRect(origin: .zero, size: cropRect.size)
                    let innerRect = extent.insetBy(dx: min(extent.width * 0.12, featherRadius * 0.55),
                                                   dy: min(extent.height * 0.12, featherRadius * 0.55))
                    // Build a genuinely soft-feathered alpha mask using CIBlendWithMask + blurred vertical rounded rectangle.
                    let maskPath = CGPath(roundedRect: innerRect, cornerWidth: corner, cornerHeight: corner, transform: nil)
                    if let maskCtx = CGContext(
                        data: nil,
                        width: max(4, Int(extent.width)),
                        height: max(4, Int(extent.height)),
                        bitsPerComponent: 8,
                        bytesPerRow: 0,
                        space: CGColorSpaceCreateDeviceGray(),
                        bitmapInfo: CGImageAlphaInfo.none.rawValue
                    ) {
                        maskCtx.setFillColor(gray: 0.0, alpha: 1.0)
                        maskCtx.fill(extent)
                        maskCtx.setFillColor(gray: 1.0, alpha: 1.0)
                        maskCtx.addPath(maskPath)
                        maskCtx.fillPath()
                        if let hardMaskCG = maskCtx.makeImage(),
                           let maskBlur = CIFilter(name: "CIGaussianBlur") {
                            maskBlur.setValue(CIImage(cgImage: hardMaskCG).clampedToExtent(), forKey: kCIInputImageKey)
                            maskBlur.setValue(Double(featherRadius * 0.72), forKey: kCIInputRadiusKey)
                            if let softMask = maskBlur.outputImage?.cropped(to: extent),
                               let blend = CIFilter(name: "CIBlendWithMask") {
                                blend.setValue(output.cropped(to: extent), forKey: kCIInputImageKey)
                                blend.setValue(CIImage(color: .clear).cropped(to: extent), forKey: kCIInputBackgroundImageKey)
                                blend.setValue(softMask, forKey: kCIInputMaskImageKey)
                                if let featheredOut = blend.outputImage,
                                   let finalCG = ciContext.createCGImage(featheredOut, from: extent) {
                                    // Draw into exact cropRect (prevents stretching when box meets image edge).
                                    ctx.draw(finalCG, in: cropRect)
                                    cachedSoftMaskCG = ciContext.createCGImage(softMask, from: extent)
                                    drewBlurredImage = true
                                }
                            }
                        }
                    }
                }
            }
        }

        // Smooth neutral vertical gradient gray (lighter silver-gray top -> balanced mid -> deeper slate-gray bottom).
        let sample = sampleAdaptiveSkinTone(from: sourceCGImage, faceRectTopLeft: rect)
        let sceneLuma = max(0.46, min(0.76, 0.299 * sample.r + 0.587 * sample.g + 0.114 * sample.b))
        let midGray = 0.65 * 0.72 + sceneLuma * 0.28
        let topGray = min(0.86, midGray + 0.086)
        let botGray = max(0.36, midGray - 0.102)
        let midAlpha = drewBlurredImage ? CGFloat(0.68 + Double(clampedIntensity) * 0.16) : 0.92
        let topAlpha = max(0.56, midAlpha - 0.05)
        let botAlpha = min(0.95, midAlpha + 0.05)

        let grayColors = [
            CGColor(red: topGray - 0.008, green: topGray, blue: topGray + 0.012, alpha: topAlpha),
            CGColor(red: midGray - 0.008, green: midGray, blue: midGray + 0.012, alpha: midAlpha),
            CGColor(red: botGray - 0.008, green: botGray, blue: botGray + 0.016, alpha: botAlpha)
        ] as CFArray
        let grayStops: [CGFloat] = [0.0, 0.50, 1.0]
        if let grad = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(), colors: grayColors, locations: grayStops) {
            ctx.saveGState()
            if let softMaskCG = cachedSoftMaskCG, cropRect.width >= 4, cropRect.height >= 4 {
                ctx.clip(to: cropRect, mask: softMaskCG)
                ctx.drawLinearGradient(
                    grad,
                    start: CGPoint(x: cropRect.midX, y: cropRect.minY),
                    end: CGPoint(x: cropRect.midX, y: cropRect.maxY),
                    options: []
                )
            } else {
                let inset = featherRadius * 0.35
                let fallbackRect = rect.insetBy(dx: inset, dy: inset)
                let path = CGPath(roundedRect: fallbackRect, cornerWidth: corner, cornerHeight: corner, transform: nil)
                ctx.addPath(path)
                ctx.clip()
                ctx.drawLinearGradient(
                    grad,
                    start: CGPoint(x: fallbackRect.midX, y: fallbackRect.minY),
                    end: CGPoint(x: fallbackRect.midX, y: fallbackRect.maxY),
                    options: []
                )
            }
            ctx.restoreGState()
        }

        if showSmartLockChrome {
            drawSmartLockCornersAndBadge(
                in: ctx,
                rect: rect.insetBy(dx: featherRadius * 0.25, dy: featherRadius * 0.25),
                isTopLeftFlippedContext: isTopLeftFlippedContext
            )
        }
        ctx.restoreGState()
    }

    private static func drawSmartLockCornersAndBadge(
        in ctx: CGContext,
        rect: CGRect,
        isTopLeftFlippedContext: Bool
    ) {
        guard rect.width > 16, rect.height > 16 else { return }
        let len = max(10, min(28, min(rect.width, rect.height) * 0.18))
        let lw = max(2.0, min(4.0, min(rect.width, rect.height) * 0.022))
        ctx.setStrokeColor(red: 74.0 / 255.0, green: 222.0 / 255.0, blue: 128.0 / 255.0, alpha: 0.88)
        ctx.setLineWidth(lw)
        ctx.setLineCap(.round)
        ctx.setLineJoin(.round)

        let l = rect.minX + lw * 0.5
        let t = rect.minY + lw * 0.5
        let r = rect.maxX - lw * 0.5
        let b = rect.maxY - lw * 0.5

        ctx.move(to: CGPoint(x: l, y: t + len)); ctx.addLine(to: CGPoint(x: l, y: t)); ctx.addLine(to: CGPoint(x: l + len, y: t))
        ctx.move(to: CGPoint(x: r - len, y: t)); ctx.addLine(to: CGPoint(x: r, y: t)); ctx.addLine(to: CGPoint(x: r, y: t + len))
        ctx.move(to: CGPoint(x: l, y: b - len)); ctx.addLine(to: CGPoint(x: l, y: b)); ctx.addLine(to: CGPoint(x: l + len, y: b))
        ctx.move(to: CGPoint(x: r - len, y: b)); ctx.addLine(to: CGPoint(x: r, y: b)); ctx.addLine(to: CGPoint(x: r, y: b - len))
        ctx.strokePath()

        let badgeText = "قفل ذكي" as NSString
        let font = UIFont.systemFont(ofSize: max(11, min(18, min(rect.width, rect.height) * 0.11)), weight: .bold)
        let attrs: [NSAttributedString.Key: Any] = [.font: font, .foregroundColor: UIColor.white]
        let textSize = badgeText.size(withAttributes: attrs)
        let pillW = textSize.width + 26
        let pillH = textSize.height + 8
        let pillRect = CGRect(x: rect.midX - pillW * 0.5, y: max(4, rect.minY - pillH - 6), width: pillW, height: pillH)
        let pillPath = CGPath(roundedRect: pillRect, cornerWidth: pillH * 0.5, cornerHeight: pillH * 0.5, transform: nil)
        ctx.setFillColor(red: 0.08, green: 0.09, blue: 0.08, alpha: 0.86)
        ctx.addPath(pillPath)
        ctx.fillPath()
        ctx.setStrokeColor(red: 74.0 / 255.0, green: 222.0 / 255.0, blue: 128.0 / 255.0, alpha: 0.72)
        ctx.setLineWidth(1.2)
        ctx.addPath(pillPath)
        ctx.strokePath()

        // Ensure badge text draws upright whether in UIKit top-left or flipped CoreGraphics video buffer.
        ctx.saveGState()
        if isTopLeftFlippedContext {
            ctx.translateBy(x: pillRect.midX, y: pillRect.midY)
            ctx.scaleBy(x: 1, y: -1)
            ctx.translateBy(x: -pillRect.midX, y: -pillRect.midY)
        }
        UIGraphicsPushContext(ctx)
        badgeText.draw(at: CGPoint(x: pillRect.minX + 13, y: pillRect.minY + 4), withAttributes: attrs)
        UIGraphicsPopContext()
        ctx.restoreGState()
    }

    private static func median(_ values: [CGFloat]) -> CGFloat {
        let sorted = values.sorted()
        let mid = sorted.count / 2
        return sorted.count % 2 == 1 ? sorted[mid] : (sorted[mid - 1] + sorted[mid]) * 0.5
    }
}
