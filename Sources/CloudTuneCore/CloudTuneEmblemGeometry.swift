import CoreGraphics
import Foundation

public enum CloudTuneEmblemGeometry {
    public static func emitEmblem(
        moveTo: (Double, Double) -> Void,
        lineTo: (Double, Double) -> Void,
        cubicTo: (Double, Double, Double, Double, Double, Double) -> Void,
        close: () -> Void
    ) {
        func appendEllipticalArc(
            cx: Double,
            cy: Double,
            rx: Double,
            ry: Double,
            phi: Double = 0.0,
            startAngle: Double,
            sweepAngle: Double
        ) {
            let segments = max(1, Int(ceil(abs(sweepAngle) / (.pi / 2.0))))
            let step = sweepAngle / Double(segments)
            let k = (4.0 / 3.0) * tan(step / 4.0)
            let cp = cos(phi), sp = sin(phi)
            func pt(_ t: Double) -> (Double, Double) {
                let ct = cos(t), st = sin(t)
                return (cx + rx * cp * ct - ry * sp * st, cy + rx * sp * ct + ry * cp * st)
            }
            func deriv(_ t: Double) -> (Double, Double) {
                let ct = cos(t), st = sin(t)
                return (-rx * cp * st - ry * sp * ct, -rx * sp * st + ry * cp * ct)
            }
            for i in 0..<segments {
                let a = startAngle + Double(i) * step
                let b = a + step
                let p0 = pt(a), d0 = deriv(a)
                let p1 = pt(b), d1 = deriv(b)
                cubicTo(p0.0 + k * d0.0, p0.1 + k * d0.1, p1.0 - k * d1.0, p1.1 - k * d1.1, p1.0, p1.1)
            }
        }

        func appendRoundedCorner(
            from prev: (Double, Double),
            corner: (Double, Double),
            toward next: (Double, Double),
            radius: Double
        ) {
            let v1x = prev.0 - corner.0, v1y = prev.1 - corner.1
            let v2x = next.0 - corner.0, v2y = next.1 - corner.1
            let len1 = hypot(v1x, v1y), len2 = hypot(v2x, v2y)
            let u1x = v1x / len1, u1y = v1y / len1
            let u2x = v2x / len2, u2y = v2y / len2
            let dotVal = max(-1.0, min(1.0, u1x * u2x + u1y * u2y))
            let halfAngle = acos(dotVal) * 0.5
            let tanDist = radius / tan(halfAngle)
            let t1x = corner.0 + tanDist * u1x, t1y = corner.1 + tanDist * u1y
            let t2x = corner.0 + tanDist * u2x, t2y = corner.1 + tanDist * u2y
            let bx = u1x + u2x, by = u1y + u2y
            let blen = hypot(bx, by)
            let centerDist = radius / sin(halfAngle)
            let cx = corner.0 + centerDist * (bx / blen)
            let cy = corner.1 + centerDist * (by / blen)
            let a1 = atan2(t1y - cy, t1x - cx)
            let a2 = atan2(t2y - cy, t2x - cx)
            let sweep = atan2(sin(a2 - a1), cos(a2 - a1))
            lineTo(t1x, t1y)
            appendEllipticalArc(cx: cx, cy: cy, rx: radius, ry: radius, startAngle: a1, sweepAngle: sweep)
        }

        let c1 = (x: 350.0, y: 522.0, r: 64.0)
        let c2 = (x: 436.0, y: 476.0, r: 86.0)
        let stem1L = 518.0, stem1R = 564.0
        let stem2L = 676.0, stem2R = 722.0
        let floorY = 586.0
        let floorFilletR = 20.0

        let dx12 = c2.x - c1.x, dy12 = c2.y - c1.y
        let d12 = hypot(dx12, dy12)
        let a12 = (c1.r * c1.r - c2.r * c2.r + d12 * d12) / (2.0 * d12)
        let h12 = sqrt(c1.r * c1.r - a12 * a12)
        let p0x = c1.x + (a12 / d12) * dx12, p0y = c1.y + (a12 / d12) * dy12
        let interX = p0x + h12 * (dy12 / d12)
        let interY = p0y - h12 * (dx12 / d12)

        var c1End = atan2(interY - c1.y, interX - c1.x)
        if c1End < .pi / 2.0 { c1End += 2.0 * .pi }
        let c1Sweep = c1End - (.pi / 2.0)

        let shoulderR = 24.0
        let sfx = stem1L - shoulderR
        let sfDy = sqrt((c2.r + shoulderR) * (c2.r + shoulderR) - (sfx - c2.x) * (sfx - c2.x))
        let sfy = c2.y - sfDy

        var c2Start = atan2(interY - c2.y, interX - c2.x)
        if c2Start < 0 { c2Start += 2.0 * .pi }
        var c2End = atan2(sfy - c2.y, sfx - c2.x)
        if c2End < c2Start { c2End += 2.0 * .pi }
        let c2Sweep = c2End - c2Start
        let sfStart = atan2(c2.y - sfy, c2.x - sfx)

        moveTo(stem1L - floorFilletR, floorY)
        lineTo(c1.x, floorY)
        appendEllipticalArc(cx: c1.x, cy: c1.y, rx: c1.r, ry: c1.r, startAngle: .pi / 2.0, sweepAngle: c1Sweep)
        appendEllipticalArc(cx: c2.x, cy: c2.y, rx: c2.r, ry: c2.r, startAngle: c2Start, sweepAngle: c2Sweep)
        appendEllipticalArc(cx: sfx, cy: sfy, rx: shoulderR, ry: shoulderR, startAngle: sfStart, sweepAngle: -sfStart)

        let beamTopL = (stem1L, 322.0)
        let beamTopR = (stem2R, 286.0)
        let beamSlope = (beamTopR.1 - beamTopL.1) / (beamTopR.0 - beamTopL.0)
        let beamThickness = 58.0
        let beamInnerL = (stem1R, beamTopL.1 + beamSlope * (stem1R - beamTopL.0) + beamThickness)
        let beamInnerR = (stem2L, beamTopL.1 + beamSlope * (stem2L - beamTopL.0) + beamThickness)

        appendRoundedCorner(from: (stem1L, sfy), corner: beamTopL, toward: beamTopR, radius: 22.0)
        appendRoundedCorner(from: beamTopL, corner: beamTopR, toward: (stem2R, 636.0), radius: 22.0)

        let rx = 60.0, ry = 43.0, phi = -20.0 * .pi / 180.0
        let cp = cos(phi), sp = sin(phi)
        let ax = rx * cp, bx = -ry * sp
        let ay = rx * sp, by = ry * cp
        let tRight = atan2(bx, ax)
        let xMaxRel = hypot(ax, bx)
        let yAtRightRel = ay * cos(tRight) + by * sin(tRight)
        let stemW = stem2R - stem2L
        let deltaT = acos((xMaxRel - stemW) / xMaxRel)
        let tInner = tRight + (2.0 * .pi - deltaT)

        let cy2 = 646.0
        let cx2 = stem2R - xMaxRel
        lineTo(stem2R, cy2 + yAtRightRel)
        appendEllipticalArc(cx: cx2, cy: cy2, rx: rx, ry: ry, phi: phi, startAngle: tRight, sweepAngle: tInner - tRight)

        let head2InnerY = cy2 + ay * cos(tInner) + by * sin(tInner)
        appendRoundedCorner(from: (stem2L, head2InnerY), corner: beamInnerR, toward: beamInnerL, radius: 14.0)
        appendRoundedCorner(from: beamInnerR, corner: beamInnerL, toward: (stem1R, 672.0), radius: 14.0)

        let cy1 = 682.0
        let cx1 = stem1R - xMaxRel
        lineTo(stem1R, cy1 + yAtRightRel)
        appendEllipticalArc(cx: cx1, cy: cy1, rx: rx, ry: ry, phi: phi, startAngle: tRight, sweepAngle: tInner - tRight)

        lineTo(stem1L, floorY + floorFilletR)
        appendEllipticalArc(
            cx: stem1L - floorFilletR,
            cy: floorY + floorFilletR,
            rx: floorFilletR,
            ry: floorFilletR,
            startAngle: 0.0,
            sweepAngle: -.pi / 2.0
        )
        close()
    }

    public static func buildUnitCGPath() -> CGPath {
        let artScale = 1.18
        let transform = CGAffineTransform(scaleX: 1.0 / 1024.0, y: 1.0 / 1024.0)
            .translatedBy(x: 512.0, y: 512.0)
            .scaledBy(x: artScale, y: artScale)
            .translatedBy(x: -504.0, y: -506.0)
        let cgPath = CGMutablePath()
        func mapPt(_ x: Double, _ y: Double) -> CGPoint {
            CGPoint(x: x, y: y).applying(transform)
        }
        emitEmblem(
            moveTo: { x, y in cgPath.move(to: mapPt(x, y)) },
            lineTo: { x, y in cgPath.addLine(to: mapPt(x, y)) },
            cubicTo: { c1x, c1y, c2x, c2y, x, y in
                cgPath.addCurve(to: mapPt(x, y), control1: mapPt(c1x, c1y), control2: mapPt(c2x, c2y))
            },
            close: { cgPath.closeSubpath() }
        )
        return cgPath
    }
}
