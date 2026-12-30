import Foundation
import CoreGraphics
import CoreImage
import UIKit

/// Renders both swapped visual modes for **غضّ البصر (iOS)**:
/// - **Media Mode (`.mediatorContour`)**: STRONG rounded square/rectangle Gaussian blurred box
///   covering the full face (higher Gaussian radius, lower background detail bleed) with emerald
///   tracking corners and a compact `"قفل ذكي"` badge.
/// - **Shield Mode (`.shieldBox`)**: DARKER organic feathered oval sampled via **median** skin tone
///   with boosted `tintStrength` and lowered luminance for clearer coverage (plus wide dark graduated
///   full-body coverage when `.fullPerson` or `OVERRIDE_LINGERIE_BODY` is active).
public enum GhaddBlurRenderer {

    private static let darkHazeR: CGFloat = 78.0 / 255.0
    private static let darkHazeG: CGFloat = 70.0 / 255.0
    private static let darkHazeB: CGFloat = 64.0 / 255.0
    private static let darkTintStrength: CGFloat = 0.72
    private static let darkLuminanceMultiplier: CGFloat = 0.80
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

    /// Tight forehead-to-chin oval for Shield Mode's darker organic face mask (excludes scalp hair, hat, background, and beard when flagged).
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

    /// Samples surrounding skin tone using an outlier-resistant median, then applies elevated `tintStrength`
    /// and darkened luminance so the Shield Mode organic mask provides deep, unmistakable occlusion.
    public static func sampleMedianSkinToneColor(from cgImage: CGImage, faceRectTopLeft: CGRect) -> (r: CGFloat, g: CGFloat, b: CGFloat) {
        let imgW = cgImage.width
        let imgH = cgImage.height
        guard imgW >= 8, imgH >= 8 else { return (darkHazeR, darkHazeG, darkHazeB) }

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
            return (darkHazeR, darkHazeG, darkHazeB)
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

        guard !rVals.isEmpty else { return (darkHazeR, darkHazeG, darkHazeB) }
        let skinR = min(132.0 / 255.0, max(66.0 / 255.0, median(rVals)))
        let skinG = min(118.0 / 255.0, max(58.0 / 255.0, median(gVals)))
        let skinB = min(108.0 / 255.0, max(52.0 / 255.0, median(bVals)))

        var rOut = (skinR * (1.0 - darkTintStrength) + darkHazeR * darkTintStrength) * darkLuminanceMultiplier
        var gOut = (skinG * (1.0 - darkTintStrength) + darkHazeG * darkTintStrength) * darkLuminanceMultiplier
        var bOut = (skinB * (1.0 - darkTintStrength) + darkHazeB * darkTintStrength) * darkLuminanceMultiplier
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
        renderMode: BlurRenderMode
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

            // Swapped mapping:
            // - Media Mode (`.mediatorContour`): STRONG Gaussian rounded box + "قفل ذكي" badge & corners.
            // - Shield Mode (`.shieldBox`): DARKER organic oval mask (plus wide dark full-body coverage when selected).
            if renderMode == .mediatorContour {
                let box = (region.isFullBody || region.isOverrideLingerieBody)
                    ? computeShieldFullBodyBox(bodyRect: pxRect, boundsSize: size)
                    : computeShieldFaceBox(faceRect: pxRect, boundsSize: size)
                drawStrongMediaBlurredBox(
                    in: ctx,
                    sourceCGImage: sourceCGImage,
                    rect: box,
                    imageSize: size,
                    rollDeg: region.rollAngleDeg,
                    intensity: region.isOverrideLingerieBody ? 1.0 : region.requiredIntensity,
                    showSmartLockChrome: !region.isFullBody || region.isSmartLocked
                )
            } else if region.isFullBody || region.isOverrideLingerieBody {
                let bodyBox = computeShieldFullBodyBox(bodyRect: pxRect, boundsSize: size)
                let color = sampleMedianSkinToneColor(from: sourceCGImage, faceRectTopLeft: pxRect)
                drawDarkShieldFullBodyMask(in: ctx, rect: bodyBox, color: color)
            } else {
                let oval = computeMediaFeaturesOval(faceRect: pxRect, boundsSize: size, excludeBeard: region.excludeBeard)
                let color = sampleMedianSkinToneColor(from: sourceCGImage, faceRectTopLeft: pxRect)
                drawShieldDarkOrganicOval(in: ctx, oval: oval, rollDeg: region.rollAngleDeg, yawDeg: region.yawAngleDeg, color: color)
            }
        }
    }

    private static func drawShieldDarkOrganicOval(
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
            CGColor(red: color.r, green: color.g, blue: color.b, alpha: 0.90),
            CGColor(red: color.r, green: color.g, blue: color.b, alpha: 0.48),
            CGColor(red: color.r, green: color.g, blue: color.b, alpha: 0.0)
        ] as CFArray
        let stops: [CGFloat] = [0.0, 0.80, 0.89, 0.95, 1.0]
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

    private static func drawDarkShieldFullBodyMask(
        in ctx: CGContext,
        rect: CGRect,
        color: (r: CGFloat, g: CGFloat, b: CGFloat)
    ) {
        let corner = max(14, min(48, min(rect.width, rect.height) * 0.16))
        let path = CGPath(roundedRect: rect, cornerWidth: corner, cornerHeight: corner, transform: nil)
        ctx.saveGState()
        ctx.setFillColor(red: color.r, green: color.g, blue: color.b, alpha: 0.94)
        ctx.setShadow(
            offset: .zero,
            blur: max(12, min(36, min(rect.width, rect.height) * 0.16)),
            color: CGColor(red: color.r, green: color.g, blue: color.b, alpha: 0.70)
        )
        ctx.addPath(path)
        ctx.fillPath()
        ctx.restoreGState()
    }

    private static func drawStrongMediaBlurredBox(
        in ctx: CGContext,
        sourceCGImage: CGImage,
        rect: CGRect,
        imageSize: CGSize,
        rollDeg: Float,
        intensity: Float,
        showSmartLockChrome: Bool
    ) {
        let corner = max(10, min(42, min(rect.width, rect.height) * 0.20))
        let path = CGPath(roundedRect: rect, cornerWidth: corner, cornerHeight: corner, transform: nil)
        ctx.saveGState()
        if abs(rollDeg) >= 1.5 {
            ctx.translateBy(x: rect.midX, y: rect.midY)
            ctx.rotate(by: CGFloat(max(-45, min(45, rollDeg))) * .pi / 180.0)
            ctx.translateBy(x: -rect.midX, y: -rect.midY)
        }

        // Strong Gaussian blur patch (increased radius) to suppress detail visibility beneath the box.
        let radius = Double(max(24, min(72, min(rect.width, rect.height) * (0.28 + CGFloat(intensity) * 0.18))))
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

        // Stronger veil to minimize underlying detail bleed.
        let veilAlpha = CGFloat(min(0.92, max(0.74, 0.72 + Double(intensity) * 0.20)))
        ctx.setFillColor(red: 158.0 / 255.0, green: 162.0 / 255.0, blue: 170.0 / 255.0, alpha: veilAlpha)
        ctx.setShadow(
            offset: .zero,
            blur: max(12, min(36, min(rect.width, rect.height) * 0.18)),
            color: CGColor(red: 0.62, green: 0.64, blue: 0.68, alpha: 0.62)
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
