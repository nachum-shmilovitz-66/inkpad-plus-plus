/// The bookmark ball and the fold marks, drawn in plain Swift for Linux (the Mac draws them with
/// Core Graphics in EditorStyler.swift). Same geometry and colours; RGBA, not premultiplied, top row
/// first, as SCI_MARKERDEFINERGBAIMAGE expects. Edges are anti-aliased by 4 x 4 supersampling.
extension EditorStyler {
    private static let samples = 4

    /// Fraction (0…1) of the pixel at (x, y) for which `inside` holds, in image coordinates.
    private static func coverage(_ x: Int, _ y: Int, _ inside: (Double, Double) -> Bool) -> Double {
        var hits = 0
        for sy in 0..<samples {
            for sx in 0..<samples {
                let px = Double(x) + (Double(sx) + 0.5) / Double(samples)
                let py = Double(y) + (Double(sy) + 0.5) / Double(samples)
                if inside(px, py) { hits += 1 }
            }
        }
        return Double(hits) / Double(samples * samples)
    }

    private static func put(_ pixels: inout [UInt8], _ i: Int, _ rgb: (Double, Double, Double), _ alpha: Double) {
        pixels[i] = UInt8((rgb.0 * 255).rounded())
        pixels[i + 1] = UInt8((rgb.1 * 255).rounded())
        pixels[i + 2] = UInt8((rgb.2 * 255).rounded())
        pixels[i + 3] = UInt8((min(max(alpha, 0), 1) * 255).rounded())
    }

    /// The bookmark: a blue ball with a light upper-left, ringed in dark blue.
    static func bookmarkImage(points: Int, scale: Int) -> [UInt8] {
        let size = points * scale
        var pixels = [UInt8](repeating: 0, count: size * size * 4)
        let s = Double(scale)
        let radius = (Double(points) - 3) * s / 2
        let cx = 1.5 * s + radius, cy = 1.5 * s + radius
        // The gradient's light centre: up and left of the middle (Quartz's y is flipped here).
        let lx = cx - radius * 0.36, ly = cy - radius * 0.36
        let light = (0.53, 0.60, 0.89), dark = (0.19, 0.33, 0.80), ring = (0.12, 0.22, 0.62)
        let ringHalf = s * 0.75 / 2
        for y in 0..<size {
            for x in 0..<size {
                let fill = coverage(x, y) { px, py in hypot(px - cx, py - cy) <= radius }
                let stroke = coverage(x, y) { px, py in abs(hypot(px - cx, py - cy) - radius) <= ringHalf }
                guard fill > 0 || stroke > 0 else { continue }
                let px = Double(x) + 0.5, py = Double(y) + 0.5
                let t = min(1, hypot(px - lx, py - ly) / radius)
                let ball = (light.0 + (dark.0 - light.0) * t, light.1 + (dark.1 - light.1) * t, light.2 + (dark.2 - light.2) * t)
                // The ring over the ball: blend colours by the ring's share, alpha by the union.
                let alpha = min(1, fill + stroke * (1 - fill))
                let w = alpha > 0 ? stroke / max(alpha, stroke) : 0
                let rgb = (ball.0 + (ring.0 - ball.0) * w, ball.1 + (ring.1 - ball.1) * w, ball.2 + (ring.2 - ball.2) * w)
                put(&pixels, (y * size + x) * 4, rgb, alpha)
            }
        }
        return pixels
    }

    /// A fold mark in a Scintilla colour (BGR): a flat triangle pointing down (open) or right
    /// (folded), or the small corner on a block's last line. Coordinates in points, top-down.
    static func foldMarkImage(_ shape: FoldMarkShape, points: Int, scale: Int, colour: Int) -> [UInt8] {
        let size = points * scale
        var pixels = [UInt8](repeating: 0, count: size * size * 4)
        let s = Double(scale), m = Double(points) / 2
        let rgb = (Double(colour & 0xFF) / 255, Double((colour >> 8) & 0xFF) / 255, Double((colour >> 16) & 0xFF) / 255)

        func inTriangle(_ p: (Double, Double), _ a: (Double, Double), _ b: (Double, Double), _ c: (Double, Double)) -> Bool {
            func side(_ p1: (Double, Double), _ p2: (Double, Double)) -> Double {
                (p.0 - p2.0) * (p1.1 - p2.1) - (p1.0 - p2.0) * (p.1 - p2.1)
            }
            let d1 = side(a, b), d2 = side(b, c), d3 = side(c, a)
            return !((d1 < 0 || d2 < 0 || d3 < 0) && (d1 > 0 || d2 > 0 || d3 > 0))
        }
        func inRect(_ p: (Double, Double), _ x: Double, _ y: Double, _ w: Double, _ h: Double) -> Bool {
            p.0 >= x && p.0 <= x + w && p.1 >= y && p.1 <= y + h
        }
        let inside: (Double, Double) -> Bool
        switch shape {
        case .open:
            inside = { inTriangle(($0 / s, $1 / s), (m - 4, m - 2.25), (m + 4, m - 2.25), (m, m + 2.25)) }
        case .closed:
            inside = { inTriangle(($0 / s, $1 / s), (m - 2.25, m - 4), (m - 2.25, m + 4), (m + 2.25, m)) }
        case .end:
            inside = { px, py in
                let p = (px / s, py / s)
                return inRect(p, m - 3, m - 2.25, 2, 4.5) || inRect(p, m - 3, m + 0.25, 6.25, 2)
            }
        }
        for y in 0..<size {
            for x in 0..<size {
                let a = coverage(x, y, inside)
                if a > 0 { put(&pixels, (y * size + x) * 4, rgb, a) }
            }
        }
        return pixels
    }
}
