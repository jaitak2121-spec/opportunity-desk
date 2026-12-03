import AppKit
import QuartzCore

enum AssistantPhase: String, CaseIterable {
    case standby = "Standby"
    case waking = "Waking"
    case listening = "Listening"
    case thinking = "Thinking"
    case speaking = "Speaking"

    var color: NSColor {
        switch self {
        case .standby: return NSColor(srgbRed: 0.42, green: 0.58, blue: 0.88, alpha: 1)
        case .waking: return NSColor(srgbRed: 0.65, green: 0.79, blue: 1, alpha: 1)
        case .listening: return NSColor(srgbRed: 0.35, green: 0.92, blue: 0.96, alpha: 1)
        case .thinking: return NSColor(srgbRed: 0.76, green: 0.66, blue: 1, alpha: 1)
        case .speaking: return NSColor(srgbRed: 0.49, green: 0.95, blue: 0.73, alpha: 1)
        }
    }

    var symbol: String {
        switch self {
        case .standby, .listening: return "mic"
        case .waking: return "bolt"
        case .thinking: return "ellipsis"
        case .speaking: return "waveform"
        }
    }
}

final class AssistantStage: NSView {
    override func makeBackingLayer() -> CALayer {
        let layer = CAGradientLayer()
        layer.colors = [
            NSColor(srgbRed: 0.055, green: 0.086, blue: 0.17, alpha: 1).cgColor,
            NSColor(srgbRed: 0.032, green: 0.044, blue: 0.083, alpha: 1).cgColor
        ]
        layer.startPoint = CGPoint(x: 0.5, y: 1)
        layer.endPoint = CGPoint(x: 0.5, y: 0)
        layer.cornerRadius = 20
        layer.borderColor = NSColor(srgbRed: 0.19, green: 0.25, blue: 0.38, alpha: 1).cgColor
        layer.borderWidth = 1
        return layer
    }
}

final class AssistantOrb: NSView {
    private var phase: AssistantPhase = .standby
    private var phaseStart = CACurrentMediaTime()
    private var timer: Timer?
    private var motionObserver: NSObjectProtocol?

    override func viewDidMoveToWindow() {
        super.viewDidMoveToWindow()
        let center = NSWorkspace.shared.notificationCenter
        if let motionObserver { center.removeObserver(motionObserver) }
        motionObserver = nil
        if window != nil {
            motionObserver = center.addObserver(forName: NSWorkspace.accessibilityDisplayOptionsDidChangeNotification,
                                               object: nil, queue: .main) { [weak self] _ in
                MainActor.assumeIsolated { self?.updateAnimation() }
            }
        }
        updateAnimation()
    }

    deinit {
        timer?.invalidate()
        if let motionObserver { NSWorkspace.shared.notificationCenter.removeObserver(motionObserver) }
    }

    func setPhase(_ next: AssistantPhase) {
        guard phase != next else { return }
        phase = next
        phaseStart = CACurrentMediaTime()
        updateAnimation()
    }

    private func updateAnimation() {
        timer?.invalidate()
        timer = nil
        needsDisplay = true
        guard window != nil, phase != .standby, !NSWorkspace.shared.accessibilityDisplayShouldReduceMotion else { return }
        let animation = Timer(timeInterval: 1.0 / 30.0, repeats: true) { [weak self] _ in
            MainActor.assumeIsolated { self?.needsDisplay = true }
        }
        animation.tolerance = 0.008
        RunLoop.main.add(animation, forMode: .common)
        timer = animation
    }

    override func draw(_ dirtyRect: NSRect) {
        guard let context = NSGraphicsContext.current?.cgContext else { return }
        let elapsed = timer == nil ? 0 : CACurrentMediaTime() - phaseStart
        let clock = CGFloat(elapsed)
        let center = CGPoint(x: bounds.midX, y: bounds.midY)
        let radius = min(bounds.width, bounds.height) * 0.34
        let tint = phase.color
        let pulse: CGFloat
        switch phase {
        case .standby: pulse = 0
        case .waking: pulse = 0.09 * sin(clock * 8)
        case .listening: pulse = 0.055 * sin(clock * 5)
        case .thinking: pulse = 0.025 * sin(clock * 3)
        case .speaking: pulse = 0.075 * sin(clock * 8) + 0.03 * sin(clock * 17)
        }
        let core = radius * (0.62 + pulse)
        let space = CGColorSpaceCreateDeviceRGB()
        func gradient(_ colors: [NSColor], from origin: CGPoint, to distance: CGFloat) {
            let values = colors.map(\.cgColor) as CFArray
            guard let gradient = CGGradient(colorsSpace: space, colors: values, locations: nil) else { return }
            context.drawRadialGradient(gradient, startCenter: origin, startRadius: 0,
                                       endCenter: origin, endRadius: distance, options: [])
        }
        func rect(_ size: CGFloat) -> CGRect {
            CGRect(x: center.x - size, y: center.y - size, width: size * 2, height: size * 2)
        }
        gradient([tint.withAlphaComponent(0.40), tint.withAlphaComponent(0.09), tint.withAlphaComponent(0)],
                 from: center, to: radius * 1.45)

        context.setLineWidth(1)
        for scale: CGFloat in [0.82, 1.02, 1.23] {
            context.setStrokeColor(tint.withAlphaComponent(scale == 1.02 ? 0.32 : 0.16).cgColor)
            context.strokeEllipse(in: rect(radius * scale))
        }

        for tick in 0..<60 {
            let angle = CGFloat(tick) * .pi / 30
            let outside = radius * 1.23
            let length: CGFloat = tick.isMultiple(of: 5) ? 7 : 3
            let vector = CGVector(dx: cos(angle), dy: sin(angle))
            context.setStrokeColor(tint.withAlphaComponent(tick.isMultiple(of: 5) ? 0.55 : 0.23).cgColor)
            context.move(to: CGPoint(x: center.x + (outside - length) * vector.dx, y: center.y + (outside - length) * vector.dy))
            context.addLine(to: CGPoint(x: center.x + outside * vector.dx, y: center.y + outside * vector.dy))
            context.strokePath()
        }

        let speed: CGFloat = phase == .thinking ? 2.5 : 0.85
        for arc in 0..<3 {
            let offset = CGFloat(arc) * 2.1 + clock * speed
            context.setLineCap(.round)
            context.setLineWidth(arc == 0 ? 2.6 : 1.4)
            context.setStrokeColor(tint.withAlphaComponent(phase == .standby ? 0.43 : 0.88).cgColor)
            context.addArc(center: center, radius: radius * (arc == 1 ? 0.82 : 1.02),
                           startAngle: offset, endAngle: offset + (arc == 0 ? 0.88 : 0.46), clockwise: false)
            context.strokePath()
        }

        context.saveGState()
        context.addEllipse(in: rect(core))
        context.clip()
        context.setFillColor(NSColor(srgbRed: 0.065, green: 0.13, blue: 0.24, alpha: 1).cgColor)
        context.fill(rect(core))
        gradient([tint.withAlphaComponent(0.72), tint.withAlphaComponent(0.23), tint.withAlphaComponent(0)],
                 from: CGPoint(x: center.x - core * 0.28, y: center.y + core * 0.3), to: core * 1.35)
        context.restoreGState()
        context.setLineWidth(1.4)
        context.setStrokeColor(tint.withAlphaComponent(0.80).cgColor)
        context.strokeEllipse(in: rect(core))

        let configuration = NSImage.SymbolConfiguration(pointSize: core * 0.65, weight: .medium)
            .applying(.init(paletteColors: [NSColor.white]))
        if let image = NSImage(systemSymbolName: phase.symbol, accessibilityDescription: nil)?
            .withSymbolConfiguration(configuration) {
            image.draw(in: CGRect(x: center.x - image.size.width / 2, y: center.y - image.size.height / 2,
                                  width: image.size.width, height: image.size.height))
        }
    }
}
