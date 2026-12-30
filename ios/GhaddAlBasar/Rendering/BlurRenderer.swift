import Foundation
import CoreGraphics
import CoreImage
import UIKit

/// Renders the two locked visual references for **غضّ البصر (iOS)**:
/// - **Shield Mode (`.shieldBox` — `@shield_blur_overlay`)**: very dense, soft-edged rounded
///   square/rectangle Gaussian blurred box covering full face (or full body when `.fullPerson` /
///   `OVERRIDE_LINGERIE_BODY` is active). Green tracking corners + `"قفل ذكي"` badge are controlled
///   by `showSmartLockChrome`.
/// - **Media Mode (`.mediatorContour` — `@media_face_mask`)**: smooth feathered organic oval
///   adapting to median surrounding skin tone & lighting, covering brows, eyes, nose, mouth, and
///   chin ONLY while leaving hair, hat, beard, clothes, and background crisp outside.
public enum GhaddBlurRenderer {

    private static let baseHazeR: CGFloat = 122.0 / 255.0
    private static let baseHazeG: CGFloat = 111.0 / 255.0
    private static let baseHazeB: CGFloat = 103.0 / 255.0
    private static let ciContext = CIContext(options: [.useSoftwareRenderer: false])

    public static func computeShieldFaceBox(faceRect: CGRect, boundsSize: CGSize) -> CGRect {
        let side = faceRect.width * 0.22
        let top = faceRect.height * 0.36
        let bottom = faceRect.height * 0.16
        return CGRect(
            x: max(0, faceRect.minX - side),
            y: max(0, faceRect.minY - top),
            width: min(boundsSize.width, faceRect.maxX + side) - max(0, faceRect.minX - side),
            height: min(boundsSize.height, faceRect.maxY + bottom) - max(0, faceRect.minY - top)
        )
    }

    public static func computeShieldFullBodyBox(bodyRect: CGRect, boundsSize: CGSize) -> CGRect {
        let side = bodyRect.width * 0.08
        let top = bodyRect.height * 0.06
        let bottom = bodyRect.height * 0.04
        return CGRect(
            x: max(0, bodyRect.minX - side),
            y: max(0, bodyRect.minY - top),
            width: min(boundsSize.width, bodyRect.maxX + side) - max(0, bodyRect.minX - side),
            height: min(boundsSize.height, bodyRect.maxY + bottom) - max(0, bodyRect.minY - top)
        )
    }

    /// Tight forehead-to-chin oval for `@media_face_mask` (excludes hair, hat, clothes, background, and beard when flagged).
    public static func computeMediaFeaturesOval(faceRect: CGRect, boundsSize: CGSize, excludeBeard: Bool) -> CGRect {
        let side = faceRect.width * 0.03
        let top = faceRect.height * 0.13
        let bottom = faceRect.height * (excludeBeard ? -0.05 : 0.04)
        let l = max(0, faceRect.minX - side)
        let t = max(0, faceRect.minY - top)
        let r = min(boundsSize.width, faceRect.maxX + side)
        let b = max(t + 2, min(boundsSize.height, faceRect.maxY + bottom))
        return CGRect(x: l, y: t, width: max(2, r - l), height: max(2, b - t))
    }

    /// Samples surrounding skin tone from forehead, cheeks, and temples via an outlier-resistant median,
    /// adapting naturally to local lighting for `@media_face_mask`.
    public static func sampleMedianSkinToneColor(from cgImage: CGImage, faceRectTopLeft: CGRect) -> (r: CGFloat, g: CGFloat, b: CGFloat) {
        let imgW = cgImage.width
        let imgH = cgImage.height
        guard imgW >= 8, imgH >= 8 else { return (baseHazeR, baseHazeG, baseHazeB) }

        let crop = CGRect(
            x: max(0, Int(faceRectTopLeft.minX.rounded())),
            y: max(0, Int(faceRectTopLeft.minY.rounded())),
            width: min(imgW, max(8, Int(faceRectTopLeft.width.rounded()))),
            height: min(imgH, max(8, Int(faceRectTopLeft.height.rounded())))
        )
        guard let sub = cgImage.cropping(to: crop),
              let dataProvider = sub.dataProvider,
              let data = dataProvider.data,
              let ptr = CFDataGetBytePtr(data) else {
            return (baseHazeR, baseHazeG, baseHazeB)
        }

        let bpp = max(4, sub.bitsPerPixel / 8)
        let bpr = sub.bytesPerRow
        let ys: [Double] = [0.14, 0.22, 0.44, 0.56, 0.68]
        let xs: [Double] = [0.12, 0.24, 0.50, 0.76, 0.88]
        var rVals: [CGFloat] = []
        var gVals: [CGFloat] = []
        var bVals: [CGFloat] = []

        for (yi, yf) in ys.enumerated() {
            let y = min(sub.height - 1, max(0, Int(Double(sub.height) * yf)))
            for (xi, xf) in xs.enumerated() {
                if yi >= 2 && xi == 2 { continue } // skip inner eyes/nose/mouth
                let x = min(sub.width - 1, max(0, Int(Double(sub.width) * xf)))
                let offset = y * bpr + x * bpp
                let r = CGFloat(ptr[offset]) / 255.0
                let g = CGFloat(ptr[offset + 1]) / 255.0
                let b = CGFloat(ptr[offset + 2]) / 255.0
                let luma = 0.299 * r + 0.587 * g + 0.114 * b
                if luma >= 0.22 && luma <= 0.93 {
                    rVals.append(r)
                    gVals.append(g)
                    bVals.append(b)
                }
            }
        }

        guard !rVals.isEmpty else { return (baseHazeR, baseHazeG, baseHazeB) }
        let skinR = min(152.0 / 255.0, max(88.0 / 255.0, median(rVals)))
        let skinG = min(138.0 / 255.0, max(76.0 / 255.0, median(gVals)))
        let skinB = min(128.0 / 255.0, max(68.0 / 255.0, median(bVals)))
        let avgLuma = 0.299 * skinR + 0.587 * skinG + 0.114 * skinB
        let lightingShift: CGFloat = avgLuma < (118.0 / 255.0) ? 0.94 : 1.0

        var rOut = (skinR * 0.48 + baseHazeR * 0.52) * lightingShift
        var gOut = (skinG * 0.48 + baseHazeG * 0.52) * lightingShift
        var bOut = (skinB * 0.48 + baseHazeB * 0.52) * lightingShift
        gOut = min(gOut, rOut)
        bOut = min(bOut, gOut)
        return (rOut, gOut, bOut)
    }

    /// Draws all tracked masks into a CoreGraphics context matching the target frame dimensions.
    public static func render(
        regions: [TrackedBlurRegion],
        sourceCGImage: CGImage,
        in ctx: CGContext,
        size: CGSize,
        renderMode: BlurRenderMode,
        showSmartLockChrome: Bool = true
    ) {
        guard !regions.isEmpty else { return }
        for region in regions {
            let pxRect = CGRect(
                x: region.bounds.origin.x * size.width,
                y: region.bounds.origin.y * size.height,
                width: region.bounds.width * size.width,
                height: region.bounds.height * size.height
            )
            guard pxRect.width > 2, pxRect.height > 2 else { continue }

            // Locked unified references:
            // - `.shieldBox` (`@shield_blur_overlay`): very dense soft-edged Gaussian blurred rounded box + optional chrome toggle.
            // - `.mediatorContour` (`@media_face_mask`): smooth feathered skin-tone oval covering facial features ONLY.
            if renderMode == .shieldBox || region.isFullBody || region.isOverrideLingerieBody {
                let box = (region.isFullBody || region.isOverrideLingerieBody)
                    ? computeShieldFullBodyBox(bodyRect: pxRect, boundsSize: size)
                    : computeShieldFaceBox(faceRect: pxRect, boundsSize: size)
                let drawChrome = showSmartLockChrome && (region.isSmartLocked || !region.isFullBody)
                drawDenseShieldBlurOverlay(
                    in: ctx,
                    sourceCGImage: sourceCGImage,
                    rect: box,
                    imageSize: size,
                    rollDeg: region.rollAngleDeg,
                    intensity: region.isOverrideLingerieBody ? 1.0 : region.requiredIntensity,
                    showSmartLockChrome: drawChrome
                )
            } else {
                let oval = computeMediaFeaturesOval(faceRect: pxRect, boundsSize: size, excludeBeard: region.excludeBeard)
                let color = sampleMedianSkinToneColor(from: sourceCGImage, faceRectTopLeft: pxRect)
                drawMediaFaceMaskOval(in: ctx, oval: oval, rollDeg: region.rollAngleDeg, yawDeg: region.yawAngleDeg, color: color)
            }
        }
    }

    private static func drawMediaFaceMaskOval(
        in ctx: CGContext,
        oval: CGRect,
        rollDeg: Float,
        yawDeg: Float,
        color: (r: CGFloat, g: CGFloat, b: CGFloat)
    ) {
        let colorSpace = CGColorSpaceCreateDeviceRGB()
        let colors = [
            CGColor(red: color.r, green: color.g, blue: color.b, alpha: 1.0),
            CGColor(red: color.r, green: color.g, blue: color.b, alpha: 1.0),
            CGColor(red: color.r, green: color.g, blue: color.b, alpha: 0.86),
            CGColor(red: color.r, green: color.g, blue: color.b, alpha: 0.44),
            CGColor(red: color.r, green: color.g, blue: color.b, alpha: 0.0)
        ] as CFArray
        let stops: [CGFloat] = [0.0, 0.78, 0.87, 0.94, 1.0]
        guard let gradient = CGGradient(colorsSpace: colorSpace, colors: colors, locations: stops) else { return }

        ctx.saveGState()
        let affine = VisionCoordinateConverter.buildFaceAffineTransform(
            ovalRect: oval,
            rollAngleDeg: rollDeg,
            yawAngleDeg: yawDeg
        )
        ctx.concatenate(affine)
        ctx.drawRadialGradient(
            gradient,
            startCenter: .zero,
            startRadius: 0,
            endCenter: .zero,
            endRadius: 1.0,
            options: [.drawsBeforeStartLocation]
        )
        ctx.restoreGState()
    }

    private static func drawDenseShieldBlurOverlay(
        in ctx: CGContext,
        sourceCGImage: CGImage,
        rect: CGRect,
        imageSize: CGSize,
        rollDeg: Float,
        intensity: Float,
        showSmartLockChrome: Bool
    ) {
        let corner = max(12, min(44, min(rect.width, rect.height) * 0.22))
        let path = CGPath(roundedRect: rect, cornerWidth: corner, cornerHeight: corner, transform: nil)
        ctx.saveGState()
        if abs(rollDeg) >= 1.5 {
            ctx.translateBy(x: rect.midX, y: rect.midY)
            ctx.rotate(by: CGFloat(max(-45, min(45, rollDeg))) * .pi / 180.0)
            ctx.translateBy(x: -rect.midX, y: -rect.midY)
        }

        // Very dense multi-radius Gaussian blur so zero recognizable details show beneath the overlay.
        let radius = Double(max(32, min(88, min(rect.width, rect.height) * (0.34 + CGFloat(intensity) * 0.22))))
        let cropRect = rect.intersection(CGRect(origin: .zero, size: imageSize)).integral
        if cropRect.width >= 4, cropRect.height >= 4,
           let cropped = sourceCGImage.cropping(to: cropRect) {
            let inputCI = CIImage(cgImage: cropped).clampedToExtent()
            if let blur = CIFilter(name: "CIGaussianBlur") {
                blur.setValue(inputCI, forKey: kCIInputImageKey)
                blur.setValue(radius, forKey: kCIInputRadiusKey)
                if let output = blur.outputImage,
                   let blurredCG = ciContext.createCGImage(output, from: CGRect(origin: .zero, size: cropRect.size)) {
                    ctx.saveGState()
                    ctx.addPath(path)
                    ctx.clip()
                    ctx.draw(blurredCG, in: rect)
                    ctx.restoreGState()
                }
            }
        }

        // Dense soft-feathered veil blocking crisp facial lines while blending smoothly at edges.
        let veilAlpha = CGFloat(min(0.95, max(0.82, 0.78 + Double(intensity) * 0.17)))
        ctx.setFillColor(red: 146.0 / 255.0, green: 150.0 / 255.0, blue: 158.0 / 255.0, alpha: veilAlpha)
        ctx.setShadow(
            offset: .zero,
            blur: max(14, min(40, min(rect.width, rect.height) * 0.20)),
            color: CGColor(red: 0.56, green: 0.58, blue: 0.62, alpha: 0.68)
        )
        ctx.addPath(path)
        ctx.fillPath()
        ctx.setShadow(offset: .zero, blur: 0, color: nil)

        if showSmartLockChrome {
            drawSmartLockCornersAndBadge(in: ctx, rect: rect)
        }
        ctx.restoreGState()
    }

    private static func drawSmartLockCornersAndBadge(in ctx: CGContext, rect: CGRect) {
        let len = max(10, min(28, min(rect.width, rect.height) * 0.18))
        let lw = max(2.0, min(4.0, min(rect.width, rect.height) * 0.022))
        ctx.setStrokeColor(red: 74.0 / 255.0, green: 222.0 / 255.0, blue: 128.0 / 255.0, alpha: 0.85)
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

        UIGraphicsPushContext(ctx)
        badgeText.draw(at: CGPoint(x: pillRect.minX + 13, y: pillRect.minY + 4), withAttributes: attrs)
        UIGraphicsPopContext()
    }

    private static func median(_ values: [CGFloat]) -> CGFloat {
        let sorted = values.sorted()
        let mid = sorted.count / 2
        return sorted.count % 2 == 1 ? sorted[mid] : (sorted[mid - 1] + sorted[mid]) * 0.5
    }
}
