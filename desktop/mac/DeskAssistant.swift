import AppKit
import ApplicationServices
import AVFoundation
import EventKit
import LocalAuthentication
import QuartzCore
import Speech
import UniformTypeIdentifiers
import WebKit

final class DeskWindow: NSWindow {
    override var canBecomeKey: Bool { true }
}

final class VoicePanel: NSView {
    override func makeBackingLayer() -> CALayer {
        let layer = CAGradientLayer()
        layer.colors = [NSColor(srgbRed: 0.047, green: 0.13, blue: 0.20, alpha: 1).cgColor,
                        NSColor(srgbRed: 0.027, green: 0.063, blue: 0.109, alpha: 1).cgColor]
        layer.startPoint = CGPoint(x: 0, y: 1)
        layer.endPoint = CGPoint(x: 1, y: 0)
        return layer
    }
}

final class DeskSurface: NSView {
    override func draw(_ dirtyRect: NSRect) {
        NSColor(srgbRed: 0.041, green: 0.085, blue: 0.133, alpha: 1).setFill()
        dirtyRect.fill()
    }
}

@MainActor
final class DeskAssistant: NSObject, NSApplicationDelegate, NSWindowDelegate, AVSpeechSynthesizerDelegate, WKNavigationDelegate {
    private let settings = UserDefaults.standard
    private let audio = AVAudioEngine()
    private let speaker = AVSpeechSynthesizer()
    private var utteranceID: ObjectIdentifier?
    private let events = EKEventStore()
    private let accountHost = PrivateSyncHost()
    private var recognizer: SFSpeechRecognizer?
    private var request: SFSpeechAudioBufferRecognitionRequest?
    private var turnID: UUID?
    private var task: SFSpeechRecognitionTask?
    private var installedTap = false
    private var timeout: Timer?
    private var silence: Timer?
    private var wake: DispatchWorkItem?
    private var pendingWake: UUID?
    private var armWakeWork: DispatchWorkItem?
    private var wakeSuspended = false
    private lazy var wakeListener = WakeListener(onWake: { [weak self] in self?.wakeFromIdle() },
        onStatus: { [weak self] message in self?.setPhase(.standby, message) })
    private lazy var interruptListener = WakeListener(interruptOnly: true, onWake: { [weak self] in
        self?.interruptReply()
    }, onStatus: { _ in })
    private var interpretation: Task<Void, Never>?
    private var active = false
    private var requestingPermission = false
    private var calendarRequest: UUID?
    private var voiceTest = false
    private var temporaryVoiceTimer: Timer?
    private var transcript = ""
    private var pending: (String, Date)?
    private var ownerContext: LAContext?
    private var ownerRequest: UUID?
    private var ownerSamples: [[Double]]?
    private var enrollingGuest: String?
    private var voiceCapture: VoiceCapture?
    private var verification: UUID?
    private var rejectedCommand: String?
    private var pendingFocus: (DeskPlan.Project?, Date)?
    private var projectLink: (URL, Date)?
    private var focusTimer: Timer?
    private var focusSession: (id: String, title: String, step: String, start: Date, file: URL?)?
    private var flushingFocus = false
    private var runningShortcut = false
    private var timers: [Timer] = []
    private var window: NSWindow?
    private let orb = AssistantOrb()
    private let phaseLabel = NSTextField(labelWithString: AssistantPhase.standby.rawValue)
    private let status = NSTextField(wrappingLabelWithString: "Microphone off")
    private let heard = NSTextField(wrappingLabelWithString: "")
    private lazy var searchSuggestions: WKWebView = {
        let configuration = WKWebViewConfiguration()
        configuration.defaultWebpagePreferences.allowsContentJavaScript = false
        configuration.websiteDataStore = .nonPersistent()
        let view = WKWebView(frame: .zero, configuration: configuration)
        view.navigationDelegate = self
        view.isHidden = true
        view.heightAnchor.constraint(equalToConstant: 72).isActive = true
        return view
    }()
    private let reply = NSTextView()
    private lazy var approveVoice = NSButton(title: "Review command and authenticate", target: self,
                                           action: #selector(approveRejectedCommand))
    private var availableUpdate: AppUpdate?
    private var scanningImage = false
    private var screenCaptureAfterReply = false
    private var screenSourceApp: NSRunningApplication?
    private var hackathonContextUntil: Date?
    private var hackathonName: String?
    private var hackathonDeadlineEvidence: String?
    private var proposedHackathonPrep: (draft: VoiceIntent.CalendarDraft, expires: Date)?
    private var screenPlanHotKey: ScreenPlanHotKey?
    private var quickControlsHotKey: ScreenPlanHotKey?
    private var selectedQuickAction: QuickAction?
    private var capturingPlan = false
    private var voicePlanDraft: String?
    private var pendingCalendarEvent: VoiceIntent.CalendarDraft?
    private var noteRequest: UUID?
    private var checkingUpdate = false
    private var nextUpdateCheck: TimeInterval = 0
    private let temporaryVoiceLabel = NSTextField(labelWithString: "Temporary session · Voice matching off")
    private let updateTitle = NSTextField(labelWithString: "")
    private let updateBanner = NSView()
    private lazy var listen = NSButton(title: "Start listening", target: self, action: #selector(toggleListening))
    private let railInk = NSColor(srgbRed: 0.055, green: 0.12, blue: 0.22, alpha: 1)
    private let railTint = NSColor(srgbRed: 0.59, green: 0.92, blue: 0.99, alpha: 1)

    func applicationDidFinishLaunching(_ notification: Notification) {
        speaker.delegate = self
        let workspace = NSWorkspace.shared.notificationCenter
        workspace.addObserver(self, selector: #selector(rememberScreenSource(_:)),
                              name: NSWorkspace.didActivateApplicationNotification, object: nil)
        if let front = NSWorkspace.shared.frontmostApplication,
           front.processIdentifier != ProcessInfo.processInfo.processIdentifier { screenSourceApp = front }
        workspace.addObserver(self, selector: #selector(suspendWake), name: NSWorkspace.willSleepNotification, object: nil)
        workspace.addObserver(self, selector: #selector(resumeWake), name: NSWorkspace.didWakeNotification, object: nil)
        buildWindow()
        showWindow()
        screenPlanHotKey = ScreenPlanHotKey { [weak self] in self?.captureScreenPlan() }
        quickControlsHotKey = ScreenPlanHotKey(quickControls: true) { [weak self] in self?.showQuickControls() }
        checkForUpdate()
        if settings.bool(forKey: "privateSyncEnabled") { try? startPrivateSync() }
        flushFocusLogs()
        if !settings.bool(forKey: "voiceSetupSeen") {
            settings.set(true, forKey: "voiceSetupSeen")
            showSetup()
        }
        scheduleWake()
    }

    func applicationDidBecomeActive(_ notification: Notification) {
        if pendingWake != nil {
            pendingWake = nil
            startListening(wakeResponse: true)
        }
        checkForUpdate()
        scheduleWake()
    }

    private func checkForUpdate() {
        guard !checkingUpdate, ProcessInfo.processInfo.systemUptime >= nextUpdateCheck,
              let installed = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String else { return }
        checkingUpdate = true
        Task {
            defer { checkingUpdate = false }
            do {
                presentUpdate(try await AppUpdate.check(installed: installed))
                nextUpdateCheck = ProcessInfo.processInfo.systemUptime + 60 * 60
            } catch {
                nextUpdateCheck = ProcessInfo.processInfo.systemUptime + 5 * 60
            }
        }
    }

    private func presentUpdate(_ update: AppUpdate?) {
        availableUpdate = update
        updateTitle.stringValue = update.map { "Update available · \($0.version)" } ?? ""
        updateBanner.isHidden = update == nil
    }

    @objc private func downloadUpdate() {
        if let update = availableUpdate { NSWorkspace.shared.open(update.downloadURL) }
    }

    func applicationWillTerminate(_ notification: Notification) {
        accountHost.stop()
        wakeListener.disarm()
        interruptListener.disarm()
        armWakeWork?.cancel()
        NSWorkspace.shared.notificationCenter.removeObserver(self)
        if focusSession != nil { finishFocus(announce: false) }
    }

    func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows: Bool) -> Bool {
        showWindow()
        scheduleWake()
        return true
    }

    func application(_ application: NSApplication, open urls: [URL]) {
        guard urls.contains(where: DeskCommand.isVoiceURL) else { return }
        guard settings.bool(forKey: "vocalShortcutAllowed") else {
            showWindow()
            setReply("Enable the vocal shortcut in Voice setup, then try again.")
            return
        }
        wakeFromIdle()
    }

    @objc private func rememberScreenSource(_ notification: Notification) {
        if let app = notification.userInfo?[NSWorkspace.applicationUserInfoKey] as? NSRunningApplication,
           app.processIdentifier != ProcessInfo.processInfo.processIdentifier {
            screenSourceApp = app
        }
    }

    private func wakeFromIdle() {
        guard !active, !requestingPermission, NSApp.modalWindow == nil else { return }
        if let front = NSWorkspace.shared.frontmostApplication,
           front.processIdentifier != ProcessInfo.processInfo.processIdentifier { screenSourceApp = front }
        armWakeWork?.cancel()
        wakeListener.disarm()
        let activation = UUID()
        pendingWake = activation
        showWindow()
        guard pendingWake == activation else { return }
        if NSApp.isActive {
            pendingWake = nil
            startListening(wakeResponse: true)
            return
        }
        setPhase(.waking, "Wake phrase detected · opening Jeevan")
        DispatchQueue.main.asyncAfter(deadline: .now() + 5) { [weak self] in
            guard let self, self.pendingWake == activation else { return }
            self.pendingWake = nil
            self.setPhase(.standby, "Wake phrase detected · Jeevan couldn’t come to the front")
            self.setReply("Bring Jeevan to the front or click Start listening.")
            self.scheduleWake()
        }
    }

    func applicationDidResignActive(_ notification: Notification) {
        if active && !requestingPermission { stop("Microphone off · window inactive") }
        else { scheduleWake() }
    }

    func windowWillClose(_ notification: Notification) {
        wakeListener.disarm()
        stop("Microphone off")
    }
    func windowDidMiniaturize(_ notification: Notification) { stop("Microphone off · window minimized") }
    func windowDidBecomeKey(_ notification: Notification) { scheduleWake() }
    func applicationDidHide(_ notification: Notification) {
        wakeListener.disarm()
        stop("Microphone off · app hidden")
    }
    func applicationDidUnhide(_ notification: Notification) { scheduleWake() }

    @objc private func suspendWake() {
        wakeSuspended = true
        wakeListener.disarm()
        stop("Microphone off · Mac asleep")
    }

    @objc private func resumeWake() {
        wakeSuspended = false
        scheduleWake()
    }

    private func scheduleWake() {
        armWakeWork?.cancel()
        guard settings.bool(forKey: "localWakeEnabled") else { return }
        let work = DispatchWorkItem { [weak self] in
            guard let self, !self.active, !self.requestingPermission, !self.scanningImage,
                  self.utteranceID == nil, self.pendingWake == nil,
                  !self.wakeSuspended, !NSApp.isHidden, NSApp.modalWindow == nil,
                  self.window?.isVisible == true || self.window?.isMiniaturized == true else { return }
            self.wakeListener.arm()
        }
        armWakeWork = work
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.6, execute: work)
    }

    func verifyWindow(snapshot: String? = nil, phase: AssistantPhase = .standby) -> Bool {
        buildWindow()
        guard let window, let content = window.contentView, window.title == "G One", listen.title == "Start listening" else {
            return false
        }
        for voicePhase in AssistantPhase.allCases {
            setPhase(voicePhase, "Voice state check")
            guard phaseLabel.stringValue == voicePhase.rawValue else { return false }
        }
        setPhase(phase, phase == .standby ? "Microphone off" : "Voice state preview")
        if let snapshot {
            content.layoutSubtreeIfNeeded()
            guard let bitmap = content.bitmapImageRepForCachingDisplay(in: content.bounds) else { return false }
            content.cacheDisplay(in: content.bounds, to: bitmap)
            guard let png = bitmap.representation(using: .png, properties: [:]) else { return false }
            do { try png.write(to: URL(fileURLWithPath: snapshot)) } catch { return false }
        }
        return true
    }

    private func buildWindow() {
        guard window == nil else { return }
        let frame = NSRect(x: 0, y: 0, width: 850, height: 660)
        let window = DeskWindow(contentRect: frame, styleMask: [.titled, .closable, .miniaturizable, .resizable], backing: .buffered, defer: false)
        window.title = "G One"
        window.minSize = NSSize(width: 680, height: 600)
        window.appearance = NSAppearance(named: .darkAqua)
        window.isReleasedWhenClosed = false
        window.delegate = self
        let root = DeskSurface(frame: frame)
        let sidebar = VoicePanel()
        sidebar.wantsLayer = true
        sidebar.translatesAutoresizingMaskIntoConstraints = false
        root.addSubview(sidebar)
        let symbol = NSImageView(image: NSImage(systemSymbolName: "hexagon.circle", accessibilityDescription: nil) ?? NSImage(size: .zero))
        symbol.symbolConfiguration = .init(pointSize: 26, weight: .medium)
        symbol.contentTintColor = railTint
        symbol.translatesAutoresizingMaskIntoConstraints = false
        symbol.widthAnchor.constraint(equalToConstant: 42).isActive = true
        symbol.heightAnchor.constraint(equalToConstant: 42).isActive = true
        let title = NSTextField(labelWithString: "G One")
        title.font = .systemFont(ofSize: 29, weight: .bold)
        title.textColor = .white
        status.textColor = railTint
        status.font = .systemFont(ofSize: 13, weight: .medium)
        status.setAccessibilityLabel("Microphone status")
        listen.imagePosition = .imageLeading
        listen.isBordered = false
        listen.wantsLayer = true
        listen.layer?.cornerRadius = 12
        listen.layer?.backgroundColor = railTint.cgColor
        listen.heightAnchor.constraint(equalToConstant: 44).isActive = true
        setListenButton(active: false)
        let plan = NSButton(title: "Start my day", target: self, action: #selector(showToday))
        plan.image = NSImage(systemSymbolName: "calendar", accessibilityDescription: nil)
        plan.imagePosition = .imageLeading
        let week = NSButton(title: "Week schedule", target: self, action: #selector(showWeekSchedule))
        week.image = NSImage(systemSymbolName: "calendar.badge.clock", accessibilityDescription: nil)
        week.imagePosition = .imageLeading
        let progress = NSButton(title: "Focus progress", target: self, action: #selector(showFocusProgress))
        progress.image = NSImage(systemSymbolName: "chart.bar", accessibilityDescription: nil)
        progress.imagePosition = .imageLeading
        let work = NSButton(title: "Work list", target: self, action: #selector(openWorkList))
        work.image = NSImage(systemSymbolName: "list.bullet", accessibilityDescription: nil)
        work.imagePosition = .imageLeading
        let notes = NSButton(title: "Voice notes", target: self, action: #selector(openVoiceNotes))
        notes.image = NSImage(systemSymbolName: "note.text", accessibilityDescription: nil)
        notes.imagePosition = .imageLeading
        let scan = NSButton(title: "Scan image", target: self, action: #selector(scanImage))
        scan.image = NSImage(systemSymbolName: "text.viewfinder", accessibilityDescription: nil)
        scan.imagePosition = .imageLeading
        let pastePost = NSButton(title: "Paste a post", target: self, action: #selector(pasteHackathonPost))
        pastePost.image = NSImage(systemSymbolName: "doc.on.clipboard", accessibilityDescription: nil)
        pastePost.imagePosition = .imageLeading
        let beforeEvent = NSButton(title: "Plan before an event", target: self, action: #selector(planBeforeEvent))
        beforeEvent.image = NSImage(systemSymbolName: "calendar.badge.clock", accessibilityDescription: nil)
        beforeEvent.imagePosition = .imageLeading
        let workload = NSButton(title: "Workload manager", target: self, action: #selector(showWorkload))
        workload.image = NSImage(systemSymbolName: "list.bullet.rectangle", accessibilityDescription: nil)
        workload.imagePosition = .imageLeading
        let capture = NSButton(title: "Plan from screen", target: self, action: #selector(captureScreenPlan))
        capture.image = NSImage(systemSymbolName: "viewfinder", accessibilityDescription: nil)
        capture.imagePosition = .imageLeading
        capture.toolTip = "Control–Option–Command–P"
        let attach = NSButton(title: "Connect phone", target: self, action: #selector(attachPlan))
        attach.image = NSImage(systemSymbolName: "iphone", accessibilityDescription: nil)
        attach.imagePosition = .imageLeading
        for item in [plan, week, beforeEvent, progress, work, notes, workload, capture, pastePost, scan, attach] {
            item.isBordered = false
            item.contentTintColor = railTint
            item.alignment = .left
            item.attributedTitle = NSAttributedString(string: item.title, attributes: [
                .foregroundColor: railTint, .font: NSFont.systemFont(ofSize: 14, weight: .medium)
            ])
            item.heightAnchor.constraint(greaterThanOrEqualToConstant: 31).isActive = true
        }
        let rail = NSStackView(views: [symbol, title, listen, workload, plan, beforeEvent, week, notes, work, progress, capture, pastePost, scan, attach])
        rail.orientation = .vertical
        rail.alignment = .leading
        rail.spacing = 12
        rail.setCustomSpacing(22, after: title)
        rail.setCustomSpacing(17, after: listen)
        rail.setCustomSpacing(4, after: workload)
        rail.setCustomSpacing(4, after: capture)
        rail.setCustomSpacing(4, after: pastePost)
        rail.setCustomSpacing(4, after: plan)
        rail.setCustomSpacing(4, after: beforeEvent)
        rail.setCustomSpacing(4, after: week)
        rail.setCustomSpacing(4, after: progress)
        rail.setCustomSpacing(4, after: work)
        rail.setCustomSpacing(4, after: notes)
        rail.setCustomSpacing(4, after: scan)
        rail.translatesAutoresizingMaskIntoConstraints = false
        sidebar.addSubview(rail)

        let responseTitle = NSTextField(labelWithString: "Voice assistant")
        responseTitle.font = .systemFont(ofSize: 26, weight: .bold)
        let stage = AssistantStage()
        stage.wantsLayer = true
        let phase = NSStackView(views: [orb, phaseLabel, status])
        phase.orientation = .vertical
        phase.alignment = .centerX
        phase.spacing = 4
        phaseLabel.font = .systemFont(ofSize: 21, weight: .semibold)
        phaseLabel.alignment = .center
        status.alignment = .center
        status.maximumNumberOfLines = 2
        phase.translatesAutoresizingMaskIntoConstraints = false
        stage.addSubview(phase)
        phase.setCustomSpacing(0, after: orb)
        setPhase(.standby, "Microphone off")
        let responseArea = NSScrollView()
        responseArea.borderType = .noBorder
        responseArea.hasVerticalScroller = true
        responseArea.autohidesScrollers = true
        responseArea.drawsBackground = true
        responseArea.backgroundColor = NSColor(srgbRed: 0.031, green: 0.075, blue: 0.12, alpha: 1)
        responseArea.wantsLayer = true
        responseArea.layer?.cornerRadius = 14
        responseArea.layer?.borderWidth = 1
        responseArea.layer?.borderColor = NSColor.separatorColor.cgColor
        reply.isEditable = false
        reply.isSelectable = true
        reply.drawsBackground = false
        reply.isRichText = false
        reply.textContainerInset = NSSize(width: 13, height: 14)
        reply.isVerticallyResizable = true
        reply.isHorizontallyResizable = false
        reply.autoresizingMask = [.width]
        reply.textContainer?.widthTracksTextView = true
        reply.setAccessibilityLabel("Assistant response")
        responseArea.documentView = reply

        heard.textColor = .secondaryLabelColor
        heard.font = .systemFont(ofSize: 13)
        heard.maximumNumberOfLines = 3
        heard.isHidden = true
        let setup = NSButton(title: "Voice setup", target: self, action: #selector(showSetup))
        let help = NSButton(title: "Quick controls", target: self, action: #selector(showQuickControls))
        help.toolTip = "Option–Space"
        for item in [setup, help] {
            item.isBordered = false
            item.attributedTitle = NSAttributedString(string: item.title, attributes: [
                .foregroundColor: NSColor.labelColor, .font: NSFont.systemFont(ofSize: 13, weight: .semibold)
            ])
            item.heightAnchor.constraint(equalToConstant: 32).isActive = true
            item.widthAnchor.constraint(greaterThanOrEqualToConstant: 74).isActive = true
        }
        let top = NSStackView(views: [responseTitle, NSView(), setup, help])
        top.alignment = .centerY
        top.spacing = 8
        updateTitle.font = .systemFont(ofSize: 13, weight: .semibold)
        let download = NSButton(title: "Download update", target: self, action: #selector(downloadUpdate))
        let updateRow = NSStackView(views: [updateTitle, NSView(), download])
        updateRow.alignment = .centerY
        updateRow.spacing = 8
        updateRow.translatesAutoresizingMaskIntoConstraints = false
        updateBanner.addSubview(updateRow)
        updateBanner.wantsLayer = true
        updateBanner.layer?.cornerRadius = 11
        updateBanner.layer?.backgroundColor = NSColor.controlAccentColor.withAlphaComponent(0.14).cgColor
        updateBanner.isHidden = availableUpdate == nil
        approveVoice.isHidden = true
        temporaryVoiceLabel.isHidden = true
        temporaryVoiceLabel.font = .systemFont(ofSize: 13, weight: .semibold)
        let workspace = NSStackView(views: [top, updateBanner, temporaryVoiceLabel, stage, heard, approveVoice, responseArea, searchSuggestions])
        workspace.orientation = .vertical
        workspace.alignment = .leading
        workspace.spacing = 15
        workspace.translatesAutoresizingMaskIntoConstraints = false
        root.addSubview(workspace)
        let preferredStageHeight = stage.heightAnchor.constraint(equalToConstant: 298)
        preferredStageHeight.priority = .defaultHigh
        NSLayoutConstraint.activate([
            sidebar.leadingAnchor.constraint(equalTo: root.leadingAnchor),
            sidebar.topAnchor.constraint(equalTo: root.topAnchor),
            sidebar.bottomAnchor.constraint(equalTo: root.bottomAnchor),
            sidebar.widthAnchor.constraint(equalToConstant: 222),
            rail.leadingAnchor.constraint(equalTo: sidebar.leadingAnchor, constant: 25),
            rail.trailingAnchor.constraint(equalTo: sidebar.trailingAnchor, constant: -22),
            rail.topAnchor.constraint(equalTo: sidebar.topAnchor, constant: 30),
            listen.widthAnchor.constraint(equalTo: rail.widthAnchor),
            workspace.leadingAnchor.constraint(equalTo: sidebar.trailingAnchor, constant: 24),
            workspace.trailingAnchor.constraint(equalTo: root.trailingAnchor, constant: -24),
            workspace.topAnchor.constraint(equalTo: root.topAnchor, constant: 24),
            workspace.bottomAnchor.constraint(equalTo: root.bottomAnchor, constant: -24),
            top.widthAnchor.constraint(equalTo: workspace.widthAnchor),
            stage.widthAnchor.constraint(equalTo: workspace.widthAnchor),
            stage.heightAnchor.constraint(greaterThanOrEqualToConstant: 273),
            preferredStageHeight,
            phase.centerXAnchor.constraint(equalTo: stage.centerXAnchor),
            phase.centerYAnchor.constraint(equalTo: stage.centerYAnchor),
            phase.widthAnchor.constraint(equalTo: stage.widthAnchor, constant: -40),
            status.widthAnchor.constraint(lessThanOrEqualTo: phase.widthAnchor),
            orb.widthAnchor.constraint(equalTo: phase.widthAnchor),
            orb.heightAnchor.constraint(equalToConstant: 212),
            updateBanner.widthAnchor.constraint(equalTo: workspace.widthAnchor),
            updateRow.topAnchor.constraint(equalTo: updateBanner.topAnchor, constant: 8),
            updateRow.bottomAnchor.constraint(equalTo: updateBanner.bottomAnchor, constant: -8),
            updateRow.leadingAnchor.constraint(equalTo: updateBanner.leadingAnchor, constant: 12),
            updateRow.trailingAnchor.constraint(equalTo: updateBanner.trailingAnchor, constant: -12),
            heard.widthAnchor.constraint(equalTo: workspace.widthAnchor),
            responseArea.widthAnchor.constraint(equalTo: workspace.widthAnchor),
            searchSuggestions.widthAnchor.constraint(equalTo: workspace.widthAnchor),
            responseArea.heightAnchor.constraint(greaterThanOrEqualToConstant: 90)
        ])
        window.contentView = root
        window.initialFirstResponder = listen
        window.center()
        self.window = window
        setReply("Start listening and say “Plan my week” or “Read my notes about DevFest.”")
    }

    private func setPhase(_ phase: AssistantPhase, _ detail: String) {
        orb.setPhase(phase)
        phaseLabel.stringValue = phase.rawValue
        phaseLabel.textColor = phase.color
        status.stringValue = detail
    }

    private func setListenButton(active: Bool) {
        let label = active ? "Stop listening" : "Start listening"
        listen.attributedTitle = NSAttributedString(string: label, attributes: [
            .foregroundColor: railInk, .font: NSFont.systemFont(ofSize: 14, weight: .semibold)
        ])
        listen.image = NSImage(systemSymbolName: active ? "stop.circle" : "mic", accessibilityDescription: nil)
        listen.contentTintColor = railInk
        listen.setAccessibilityLabel(label)
    }

    private func showWindow() {
        buildWindow()
        if window?.isMiniaturized == true { window?.deminiaturize(nil) }
        window?.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
    }

    @objc private func toggleListening() {
        if active { stop("Microphone off") } else { startListening() }
    }

    private enum QuickAction: Int, CaseIterable {
        case listen, readScreen, planBeforeEvent, week, workList, commands, quietMode

        var title: String {
            switch self {
            case .listen: return "Start listening"
            case .readScreen: return "Read part of the screen"
            case .planBeforeEvent: return "Plan before an event"
            case .week: return "Show week schedule"
            case .workList: return "Open work list"
            case .commands: return "Show voice commands"
            case .quietMode: return "Toggle quiet mode"
            }
        }
    }

    @objc private func showQuickControls() {
        guard NSApp.modalWindow == nil, !requestingPermission, !scanningImage else { return }
        stop("Microphone off")
        wakeListener.disarm()
        if let front = NSWorkspace.shared.frontmostApplication,
           front.processIdentifier != ProcessInfo.processInfo.processIdentifier { screenSourceApp = front }
        NSApp.activate(ignoringOtherApps: true)
        let menu = NSAlert()
        menu.messageText = "What would you like to do?"
        let buttons = QuickAction.allCases.map { action in
            let label = action == .quietMode ? (quietMode ? "Turn off quiet mode" : "Turn on quiet mode") : action.title
            let button = NSButton(title: label, target: self, action: #selector(chooseQuickAction(_:)))
            button.tag = action.rawValue
            button.widthAnchor.constraint(equalToConstant: 230).isActive = true
            return button
        }
        let choices = NSStackView(views: buttons)
        choices.orientation = .vertical
        choices.alignment = .centerX
        choices.spacing = 6
        choices.frame = NSRect(x: 0, y: 0, width: 250, height: 199)
        menu.accessoryView = choices
        menu.addButton(withTitle: "Close").keyEquivalent = "\u{1b}"
        selectedQuickAction = nil
        menu.runModal()
        let action = selectedQuickAction
        selectedQuickAction = nil
        defer { scheduleWake() }
        guard let action else { return }
        showWindow()
        switch action {
        case .listen: startListening()
        case .readScreen: captureScreenPlan()
        case .planBeforeEvent: planBeforeEvent()
        case .week: showWeekSchedule()
        case .workList: openWorkList()
        case .commands: showHelp()
        case .quietMode: setQuietMode(!quietMode)
        }
    }

    @objc private func chooseQuickAction(_ sender: NSButton) {
        selectedQuickAction = QuickAction(rawValue: sender.tag)
        NSApp.stopModal()
    }

    private var quietMode: Bool { settings.bool(forKey: "quietReplies") }

    private func setQuietMode(_ enabled: Bool) {
        settings.set(enabled, forKey: "quietReplies")
        say(enabled ? "Quiet mode is on. Replies will appear here." : "Quiet mode is off. I’ll speak replies again.")
    }

    private func scrollPage(up: Bool, inJeevan: Bool) {
        if inJeevan {
            if up { reply.pageUp(nil) } else { reply.pageDown(nil) }
            if active { beginTurn() }
            return
        }
        guard let app = screenSourceApp, !app.isTerminated else {
            say("Open the app you want to scroll, then wake Jeevan. Say scroll down in Jeevan to scroll this reply.")
            return
        }
        guard AXIsProcessTrusted(),
              let press = AppNavigation.pageKey(up: up, down: true),
              let release = AppNavigation.pageKey(up: up, down: false) else {
            say("To scroll another app, allow G One under Privacy & Security → Accessibility.")
            return
        }
        let pid = app.processIdentifier
        stop("Microphone off · scrolling another app")
        guard app.activate(options: []) else { setReply("I couldn’t bring that app to the front."); return }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) { [weak self] in
            guard NSWorkspace.shared.frontmostApplication?.processIdentifier == pid else {
                self?.setReply("I couldn’t focus the app to scroll it.")
                return
            }
            press.postToPid(pid)
            release.postToPid(pid)
        }
    }

    @objc private func showHelp() {
        setReply("Try “Start my day”, “Start focus”, “Continue my portfolio”, or “Find notes about registration”. Say “Stop listening” to end.")
    }

    @objc private func attachPlan() {
        stop("Microphone off")
        let attached = settings.string(forKey: "sharedPlan")
        let alert = NSAlert()
        alert.messageText = "Connect phone"
        let instructions = "On Android, open Desk settings → Connect phone / laptop. Export the handoff JSON to a location both devices can open, then select that file here."
        alert.informativeText = attached.map { "Linked file: \(URL(fileURLWithPath: $0).lastPathComponent)\n\n" + instructions }
            ?? instructions
        alert.addButton(withTitle: attached == nil ? "Choose shared plan" : "Change shared plan")
        if attached != nil {
            alert.addButton(withTitle: "Share Mac work list")
            alert.addButton(withTitle: "Disconnect")
            alert.addButton(withTitle: "Transfer name and voice")
        }
        alert.addButton(withTitle: "Private account sync")
        alert.addButton(withTitle: "Cancel")
        let choice = alert.runModal()
        let accountButton = attached == nil ? NSApplication.ModalResponse.alertSecondButtonReturn.rawValue
            : NSApplication.ModalResponse.alertThirdButtonReturn.rawValue + 2
        if choice.rawValue == accountButton { showPrivateSync(); return }
        if attached != nil && choice == .alertSecondButtonReturn {
            shareMacPlan(settings.string(forKey: "workList") ?? "")
            return
        }
        if attached != nil && choice == .alertThirdButtonReturn {
            settings.removeObject(forKey: "sharedPlan")
            setReply("Shared plan disconnected.")
            return
        }
        if let attached, choice.rawValue == NSApplication.ModalResponse.alertThirdButtonReturn.rawValue + 1 {
            showProfileTransfer(URL(fileURLWithPath: attached))
            return
        }
        guard choice == .alertFirstButtonReturn else { return }
        let panel = NSOpenPanel()
        panel.message = "Choose an Opportunity Desk handoff exported from Android."
        panel.allowedContentTypes = [.json]
        guard panel.runModal() == .OK, let url = panel.url else { return }
        do {
            let plan = try DeskPlan.read(url)
            settings.set(url.path, forKey: "sharedPlan")
            setReply(plan.nextAction(now: Date(), calendar: .current) ?? "Plan attached. Ask me to review your progress.")
        } catch {
            setReply("The selected file couldn’t be read as an Opportunity Desk handoff.")
        }
    }

    private func startPrivateSync() throws {
        try accountHost.start()
        try DeskPlan.publishWorkList(settings.string(forKey: "workList") ?? "", to: accountHost.macFile)
        settings.set(true, forKey: "privateSyncEnabled")
    }

    private func showPrivateSync() {
        let alert = NSAlert()
        alert.messageText = "Private account sync"
        if let code = accountHost.code() {
            alert.informativeText = "On Android, open Connect phone / laptop → Private account sync and paste this pairing code. Keep Jeevan open and connect both devices to the same private network."
            let field = NSTextField(string: code)
            field.isEditable = false
            field.isSelectable = true
            field.frame.size.width = 420
            alert.accessoryView = field
            alert.addButton(withTitle: "Copy pairing code")
            alert.addButton(withTitle: "Close")
            alert.addButton(withTitle: "Stop private sync")
            switch alert.runModal() {
            case .alertFirstButtonReturn:
                NSPasteboard.general.clearContents()
                NSPasteboard.general.setString(code, forType: .string)
            case .alertThirdButtonReturn:
                settings.set(false, forKey: "privateSyncEnabled")
                accountHost.stop()
                setReply("Private account sync stopped.")
            default: break
            }
        } else {
            alert.informativeText = "Run your Jeevan account on this Mac. The Android app can automatically sync work lists, goals, opportunities and focus progress on the same private network. Gemini, mood check-ins, voice data and notes are outside account sync."
            alert.addButton(withTitle: "Start private sync")
            alert.addButton(withTitle: "Cancel")
            if settings.bool(forKey: "privateSyncEnabled") { alert.addButton(withTitle: "Stop private sync") }
            switch alert.runModal() {
            case .alertFirstButtonReturn:
                do {
                    try startPrivateSync()
                    let host = accountHost
                    Task {
                        for _ in 0..<20 {
                            if host.code() != nil {
                                if NSApp.isActive && self.window?.isVisible == true { self.showPrivateSync() }
                                else { self.setReply("Private sync is running. Open Connect phone to copy your pairing code.") }
                                return
                            }
                            if !host.running { break }
                            try? await Task.sleep(nanoseconds: 250_000_000)
                        }
                        self.setReply("Couldn’t start private sync. Check that Python 3 is installed and the Mac is on a private network.")
                    }
                } catch {
                    accountHost.stop()
                    setReply("Couldn’t start private sync.")
                }
            case .alertThirdButtonReturn:
                settings.set(false, forKey: "privateSyncEnabled")
                accountHost.stop()
                setReply("Private account sync stopped.")
            default: break
            }
        }
    }

    private func showProfileTransfer(_ file: URL) {
        let name = settings.string(forKey: "preferredName") ?? ""
        let alert = NSAlert()
        alert.messageText = "Transfer name and voice"
        alert.informativeText = "Share your enrolled profile with the other device using an encrypted copy in your linked plan. Enter the transfer code on the receiving device."
        alert.addButton(withTitle: "Use transfer code")
        alert.addButton(withTitle: "Cancel")
        if OwnerVoice.enabled && !name.isEmpty { alert.addButton(withTitle: "Share my profile") }
        let choice = alert.runModal()
        if choice == .alertFirstButtonReturn { enterProfileCode(file) }
        if choice == .alertThirdButtonReturn {
            requireOwner("share your voice profile with your phone") {
                Task {
                    do {
                        let code = try await Task.detached(priority: .userInitiated) {
                            let transfer = try SharedProfile(name: name, embeddings: OwnerVoice.load()).seal()
                            try DeskPlan.publishProfile(transfer.encoded, to: file)
                            return transfer.code
                        }.value
                        let result = NSAlert()
                        result.messageText = "Your transfer code"
                        result.informativeText = "On Android, open Desk settings → Connect phone / laptop → Transfer name and voice → Use transfer code."
                        let field = NSTextField(labelWithString: code)
                        field.font = .monospacedSystemFont(ofSize: 16, weight: .medium)
                        field.isSelectable = true
                        field.sizeToFit()
                        result.accessoryView = field
                        result.addButton(withTitle: "Done")
                        result.runModal()
                    } catch {
                        self.setReply("Couldn’t share your profile. Check your name, enrollment, and linked file.")
                    }
                }
            }
        }
    }

    private func enterProfileCode(_ file: URL) {
        guard OwnerVoice.installed else {
            setReply("Run Install Voice Matching from the Mac download first. Then reopen Transfer name and voice.")
            return
        }
        let alert = NSAlert()
        alert.messageText = "Use transfer code"
        alert.informativeText = "Enter the code shown on Android. This replaces any name and voice enrollment on this Mac."
        let field = NSTextField(frame: NSRect(x: 0, y: 0, width: 300, height: 24))
        field.placeholderString = "Transfer code"
        field.setAccessibilityLabel("Transfer code")
        alert.accessoryView = field
        alert.window.initialFirstResponder = field
        alert.addButton(withTitle: "Use profile")
        alert.addButton(withTitle: "Cancel")
        guard alert.runModal() == .alertFirstButtonReturn else { return }
        let code = field.stringValue
        requireOwner("use the transferred voice profile") {
            Task {
                do {
                    let profile = try await Task.detached(priority: .userInitiated) {
                        guard let encoded = try DeskPlan.read(file).encryptedProfileV1 else {
                            throw CocoaError(.fileReadNoSuchFile)
                        }
                        return try SharedProfile.open(encoded, code: code)
                    }.value
                    guard self.settings.string(forKey: "sharedPlan") == file.path else { return }
                    self.stop("Microphone off")
                    try OwnerVoice.store(profile.embeddings)
                    self.settings.set(profile.name, forKey: "preferredName")
                    self.setReply("Name and voice profile ready on this Mac. Start listening to try it.")
                } catch {
                    self.setReply("Couldn’t use the profile. Check the code and wait for the linked file to sync.")
                }
            }
        }
    }

    private func sharedPlan() -> DeskPlan? {
        if settings.bool(forKey: "privateSyncEnabled") { return accountHost.plan() }
        guard let path = settings.string(forKey: "sharedPlan") else { return nil }
        return try? DeskPlan.read(URL(fileURLWithPath: path))
    }

    private func shareMacPlan(_ text: String, aloud: Bool = false) {
        guard let path = settings.string(forKey: "sharedPlan") else { return }
        let file = URL(fileURLWithPath: path)
        setReply("Updating the shared plan…")
        Task {
            do {
                try await Task.detached(priority: .userInitiated) { try DeskPlan.publishWorkList(text, to: file) }.value
                let message = "Mac work list shared. On Android, choose Refresh linked plan."
                if aloud && active { say(message) } else { setReply(message) }
            } catch {
                let message = "Your work list is saved on this Mac. Check the shared file and try sharing again."
                if aloud && active { say(message) } else { setReply(message) }
            }
        }
    }

    private func readSharedPlan(progress: Bool, aloud: Bool = true) {
        let deliver = aloud ? say : setReply
        guard let plan = sharedPlan() else {
            deliver("Choose Connect phone to link your shared plan and see your progress.")
            return
        }
        let now = Date()
        if progress {
            let today = plan.progress(now: now, calendar: .current, weekly: false)
            let week = plan.progress(now: now, calendar: .current, weekly: true)
            deliver(today + "\n" + week)
        } else {
            deliver(plan.nextAction(now: now, calendar: .current) ?? "Your shared plan has no upcoming prep blocks, dates, or weekly actions.")
        }
    }

    @objc private func showToday() {
        guard !requestingPermission else { return }
        stop("Microphone off")
        showSchedule(week: false, morning: true, listEvents: true)
    }

    @objc private func showWeekSchedule() {
        guard !requestingPermission else { return }
        stop("Microphone off")
        showSchedule(week: true, listEvents: true)
    }

    @objc private func showFocusProgress() {
        stop("Microphone off")
        readSharedPlan(progress: true, aloud: false)
    }

    @objc private func openWorkList() {
        stop("Microphone off")
        showWorkList(draft: "", hindi: false)
    }

    private func workload() -> DeskPlan.Workload {
        let shared = sharedPlan()
        var plan = shared?.workload(now: Date(), calendar: .current) ?? DeskPlan.Workload()
        let local = settings.string(forKey: "workList") ?? ""
        let phone = shared?.workLists?["android"] ?? ""
        let tasks = (local + "\n" + phone).split(whereSeparator: \.isNewline)
        var seen = Set<String>()
        for task in tasks {
            let title = task.trimmingCharacters(in: .whitespacesAndNewlines)
            if !title.isEmpty && seen.insert(title).inserted {
                plan.ready.append(.init(title: title, step: "Work on this task", link: nil))
            }
        }
        return plan
    }

    @objc private func showWorkload() {
        stop("Microphone off")
        let plan = workload()
        var sections: [String] = []
        if let item = plan.ready.first { sections.append("Start here\n\(item.title) · \(item.step)") }
        if plan.ready.count > 1 {
            let remaining = plan.ready.dropFirst().map { "\($0.title) · \($0.step)" }.joined(separator: "\n")
            sections.append("Up next\n" + remaining)
        }
        if !plan.review.isEmpty { sections.append("Needs a decision\n" + plan.review.joined(separator: "\n")) }
        if sections.isEmpty { sections.append("Talk through a plan, capture text from your screen, or link your Android plan.") }
        setReply(sections.joined(separator: "\n\n"))
    }

    private func prepareNextTask() {
        guard focusSession == nil else { say("A focus session is already running."); return }
        guard let next = workload().ready.first else { say("Add some tasks or link your plan first."); return }
        pendingFocus = (next, Date().addingTimeInterval(75))
        say("\(next.title). \(next.step). Say confirm focus to start a 25-minute timer."
            + (focusShortcut() == nil ? "" : " Your configured focus shortcut requires Mac authentication."))
    }

    @objc private func captureScreenPlan() {
        guard !scanningImage, NSApp.modalWindow == nil else { return }
        scanningImage = true
        wakeListener.disarm()
        stop("Microphone paused · selecting screen text")
        guard CGPreflightScreenCaptureAccess() || CGRequestScreenCaptureAccess() else {
            scanningImage = false
            showWindow()
            setPhase(.standby, "Screen recording permission needed")
            setReply("Allow G One under Privacy & Security → Screen & System Audio Recording, then try again. You can also use Scan image with a screenshot.")
            scheduleWake()
            return
        }
        setPhase(.thinking, "Drag over the text you want to read")
        setReply("Select the post or text on your screen. Press Escape to cancel.")
        let wasActive = NSApp.isActive
        window?.orderOut(nil)
        if wasActive { screenSourceApp?.activate(options: []) }
        let hindi = settings.string(forKey: "speechLanguage") == "hi-IN"
        Task {
            defer {
                scanningImage = false
                scheduleWake()
            }
            do {
                let result = try await Task.detached(priority: .userInitiated) {
                    try ScreenPlan.selectedText(prefersHindi: hindi)
                }.value
                showWindow()
                switch result {
                case .cancelled:
                    setPhase(.standby, "Screen selection cancelled")
                    setReply("Screen selection cancelled. Ask me to read the screen again when you’re ready.")
                case .text(let text) where text.isEmpty:
                    setPhase(.standby, "No readable text found")
                    setReply("I couldn’t find readable text in the selection. Try selecting the post’s title and details.")
                case .text(let text):
                    setPhase(.thinking, "Reading selected text")
                    if hasHackathonContext || text.localizedCaseInsensitiveContains("hackathon") {
                        let result = await VoiceIntent.hackathonDetails(from: "Selected screen text:\n\(text)")
                        reportHackathon(result, fromScreen: true)
                    } else {
                        setReply("Screen text read. Review the draft before saving anything.")
                        showWorkList(draft: text, hindi: hindi, plan: true)
                        setPhase(.standby, "Screen reading complete")
                    }
                }
            } catch {
                showWindow()
                setPhase(.standby, "Screen capture failed")
                setReply("Couldn’t capture the screen. Check Screen & System Audio Recording in System Settings, or use Scan image with a screenshot.")
            }
        }
    }

    private func readLinkedInPost() {
        guard #available(macOS 14.0, *) else {
            say("Reading an open browser window by voice requires macOS 14 or later.")
            return
        }
        guard let app = screenSourceApp, !app.isTerminated, ScreenPlan.isBrowser(app.bundleIdentifier) else {
            say("Open the LinkedIn post in your browser, then call me and ask me to read this post.")
            return
        }
        guard CGPreflightScreenCaptureAccess() else {
            say("Enable screen recording for G One in Privacy and Security, then ask me to read the post again.")
            return
        }
        pendingCalendarEvent = nil
        voicePlanDraft = nil
        capturingPlan = false
        pending = nil
        pendingFocus = nil
        projectLink = nil
        proposedHackathonPrep = nil
        hackathonName = nil
        hackathonDeadlineEvidence = nil
        hackathonContextUntil = nil
        setPhase(.thinking, "Reading the browser window on this Mac")
        let processID = app.processIdentifier
        let hindi = settings.string(forKey: "speechLanguage") == "hi-IN"
        interpretation?.cancel()
        interpretation = Task {
            let scan = Task.detached(priority: .userInitiated) {
                try await ScreenPlan.browserText(processID: processID, prefersHindi: hindi)
            }
            let text = await withTaskCancellationHandler(operation: {
                try? await scan.value
            }, onCancel: { scan.cancel() })
            guard !Task.isCancelled, active, NSApp.isActive else { return }
            guard let text, !text.isEmpty else {
                interpretation = nil
                say("I couldn’t read the browser window. Open the post, expand its text, and try again.")
                return
            }
            // The selected browser window is read once. Only the on-device extractor gets its text.
            let result = await VoiceIntent.hackathonDetails(from: "Selected screen text:\n\(text)")
            guard !Task.isCancelled, active, NSApp.isActive else { return }
            interpretation = nil
            switch result {
            case .hackathon(nil):
                say("I couldn’t identify one hackathon in that window. Open the individual post and expand its text, then ask again.")
            default:
                reportHackathon(result)
            }
        }
    }

    private var hasHackathonContext: Bool {
        hackathonContextUntil.map { $0 > Date() } ?? false
    }

    private func openLinkedInSaved() {
        if hasHackathonContext { hackathonContextUntil = Date().addingTimeInterval(15 * 60) }
        stop("Microphone paused · opening LinkedIn")
        let message = "I’ll open your saved posts. Open the individual post, then call me and ask me to read this post."
        say(message)
        if let url = URL(string: "https://www.linkedin.com/my-items/saved-posts/") {
            NSWorkspace.shared.open(url)
        }
    }

    private func reportHackathon(_ result: VoiceIntent, fromScreen: Bool = false, confirmedYear: Int? = nil) {
        hackathonContextUntil = Date().addingTimeInterval(15 * 60)
        if case .unavailable = result {
            say("On-device language understanding is unavailable. You can still review the selected text and add tasks manually.")
            return
        }
        guard case .hackathon(let details?) = result else {
            say(fromScreen ? "I couldn’t identify one hackathon in that selection. Select the post’s title and deadline."
                : "Which hackathon? Tell me its name and deadline, or show me the post. I haven’t changed your schedule.")
            return
        }
        hackathonName = details.name
        hackathonDeadlineEvidence = details.deadlineText
        let suppliedCutoff = confirmedYear.flatMap { VoiceIntent.hackathonCutoff(details.deadlineText, spoken: false, confirmedYear: $0) }
        guard let cutoff = details.cutoff ?? suppliedCutoff, cutoff > Date() else {
            let known = details.deadlineText.isEmpty ? "" : " The source mentions \(details.deadlineText)."
            let localYear = Calendar.current.component(.year, from: Date())
            let missingYearOnly = details.cutoff == nil && confirmedYear == nil &&
                VoiceIntent.hackathonCutoff(details.deadlineText, spoken: false, confirmedYear: localYear) != nil
            say("I found \(details.name).\(known) " + (missingYearOnly
                ? "What year is that deadline?"
                : "What’s the upcoming registration or submission cutoff, including the time and time zone?"))
            return
        }
        let calendar = Calendar.current
        let now = Date()
        proposedHackathonPrep = nil
        let deadline = DateFormatter.localizedString(from: cutoff, dateStyle: .medium, timeStyle: .short)
        var draft = [
            "\(details.name) — verify the stated cutoff of \(deadline) and the eligibility rules",
            "\(details.name) — review the registration requirements and prepare the application or project outline"
        ]
        if hasReadableCalendar {
            let end = min(cutoff, calendar.date(byAdding: .day, value: 7, to: now) ?? cutoff)
            let predicate = events.predicateForEvents(withStart: now, end: end, calendars: nil)
            var busy = events.events(matching: predicate).filter {
                $0.status != .canceled && $0.availability != .free && $0.endDate > $0.startDate
            }.map { DateInterval(start: $0.startDate, end: $0.endDate) }
            busy += sharedPlan()?.openFocus.compactMap(\.interval) ?? []
            for offset in 0..<7 {
                guard let day = calendar.date(byAdding: .day, value: offset, to: calendar.startOfDay(for: now)),
                      day < end else { break }
                if let start = DeskCommand.focusStart(now: now, day: day, busy: busy, calendar: calendar),
                   start.addingTimeInterval(30 * 60) <= end {
                    let time = DateFormatter.localizedString(from: start, dateStyle: .medium, timeStyle: .short)
                    draft.append("\(details.name) — suggested 30-minute prep slot: \(time), available on your calendar")
                    proposedHackathonPrep = (.init(title: "\(details.name) preparation", start: start, minutes: 30),
                                              min(start, now.addingTimeInterval(15 * 60)))
                    break
                }
            }
        }
        hackathonContextUntil = nil
        hackathonName = nil
        hackathonDeadlineEvidence = nil
        let work = draft.joined(separator: "\n")
        if fromScreen {
            let next = proposedHackathonPrep == nil ? "" : " Ask me to book the prep slot if you want it on Calendar."
            setReply("Found \(details.name). Review the proposed work list. No calendar events were changed.\(next)")
            showWorkList(draft: work, hindi: false, plan: true)
            setPhase(.standby, "Screen plan ready for review")
        } else {
            let availability: String
            if proposedHackathonPrep != nil {
                availability = "You can ask me to book that slot."
            } else if hasReadableCalendar {
                availability = "I didn’t find an available thirty-minute slot in the next seven days before the cutoff."
            } else {
                availability = "I need Calendar access to find a free slot. Ask me to check your schedule to grant access."
            }
            presentVoiceDraft(work, followUp: availability)
        }
    }

    @objc private func pasteHackathonPost() {
        guard !scanningImage else { return }
        stop("Microphone paused · paste a post")
        let alert = NSAlert()
        alert.messageText = "Paste a hackathon post"
        alert.informativeText = "Paste the title and deadline from the post. Add the year only if you’ve verified it."
        let post = NSTextField(wrappingLabelWithString: "")
        post.isEditable = true
        post.isBezeled = true
        post.setAccessibilityLabel("Hackathon post text")
        let year = NSTextField()
        year.placeholderString = "Confirmed year (optional)"
        year.setAccessibilityLabel("Confirmed year")
        let box = NSView(frame: NSRect(x: 0, y: 0, width: 420, height: 145))
        post.frame = NSRect(x: 0, y: 38, width: 420, height: 105)
        year.frame = NSRect(x: 0, y: 0, width: 220, height: 26)
        box.addSubview(post)
        box.addSubview(year)
        alert.accessoryView = box
        alert.window.initialFirstResponder = post
        alert.addButton(withTitle: "Read post")
        alert.addButton(withTitle: "Cancel")
        guard alert.runModal() == .alertFirstButtonReturn else { return }
        let text = post.stringValue.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { setReply("Paste the post’s title and deadline first."); return }
        let supplied = VoiceIntent.confirmedHackathonYear(year.stringValue)
        scanningImage = true
        wakeListener.disarm()
        setPhase(.thinking, "Reading the pasted post")
        Task {
            defer { scanningImage = false; scheduleWake() }
            let result = await VoiceIntent.hackathonDetails(from: "Selected screen text:\n\(text)")
            reportHackathon(result, fromScreen: true, confirmedYear: supplied)
        }
    }

    private var hasReadableCalendar: Bool {
        if #available(macOS 14, *) { return EKEventStore.authorizationStatus(for: .event) == .fullAccess }
        return EKEventStore.authorizationStatus(for: .event) == .authorized
    }

    @objc private func scanImage() {
        guard !scanningImage else { return }
        stop("Microphone off")
        let panel = NSOpenPanel()
        panel.message = "Choose a photo or screenshot with text."
        panel.allowedContentTypes = [.image]
        guard panel.runModal() == .OK, let url = panel.url else { return }
        let prefersHindi = settings.string(forKey: "speechLanguage") == "hi-IN"
        scanningImage = true
        setReply("Reading text from the image…")
        Task {
            defer { scanningImage = false }
            do {
                let text = try await Task.detached(priority: .userInitiated) {
                    try ImageScan.read(url, prefersHindi: prefersHindi)
                }.value
                guard !text.isEmpty else { setReply("No text found. Try a clearer photo or screenshot."); return }
                setReply("Scan complete. Keep the lines you want in your work list.")
                if window?.isVisible == true { showWorkList(draft: text, hindi: false, scanned: true) }
            } catch {
                setReply("Couldn’t read that image. Try a clear photo or screenshot.")
            }
        }
    }

    private func showWorkList(draft: String, hindi: Bool, scanned: Bool = false, plan: Bool = false) {
        let existing = settings.string(forKey: "workList") ?? ""
        let alert = NSAlert()
        alert.messageText = plan ? "Review plan draft" : scanned ? "Review scanned text" : draft.isEmpty ? "Work list" : "Review new tasks"
        alert.informativeText = plan ? "Keep one action per line. Edit the draft before adding it to your workload."
            : scanned ? "Keep the lines you want to add to your work list."
            : hindi ? "एक लाइन में एक काम। एक बार देख लो, फिर सेव कर दो।" : "One task per line."
        let editor = NSTextView()
        editor.isRichText = false
        editor.font = .systemFont(ofSize: 15)
        editor.string = draft.isEmpty ? existing : draft
        editor.setAccessibilityLabel("Work list")
        editor.isVerticallyResizable = true
        editor.autoresizingMask = [.width]
        editor.textContainer?.widthTracksTextView = true
        let scroll = NSScrollView(frame: NSRect(x: 0, y: 0, width: 380, height: 180))
        editor.frame = scroll.contentView.bounds
        editor.minSize = NSSize(width: 0, height: scroll.contentView.bounds.height)
        scroll.documentView = editor
        scroll.hasVerticalScroller = true
        scroll.borderType = .bezelBorder
        alert.accessoryView = scroll
        alert.addButton(withTitle: "Save")
        alert.addButton(withTitle: "Cancel")
        if plan && settings.string(forKey: "sharedPlan") != nil { alert.addButton(withTitle: "Save and share") }
        let choice = alert.runModal()
        guard choice == .alertFirstButtonReturn || choice == .alertThirdButtonReturn else { return }
        let edited = editor.string.trimmingCharacters(in: .whitespacesAndNewlines)
        if !draft.isEmpty && edited.isEmpty { return }
        let next = draft.isEmpty || existing.isEmpty ? edited : existing + "\n" + edited
        guard storeWorkList(next) else { setReply("Keep the work list under 20,000 characters."); return }
        if choice == .alertThirdButtonReturn { shareMacPlan(next); return }
        if plan { showWorkload(); return }
        let message = hindi ? "हो गया। काम आपकी लिस्ट में सेव हैं।" : "Work list saved."
        if hindi { say(message) } else { setReply(message) }
    }

    private func storeWorkList(_ text: String) -> Bool {
        guard text.utf16.count <= 20_000 else { return false }
        if settings.bool(forKey: "privateSyncEnabled") {
            do { try DeskPlan.publishWorkList(text, to: accountHost.macFile) }
            catch { setReply("Couldn’t update the private account."); return false }
        }
        settings.set(text, forKey: "workList")
        return true
    }

    private func saveVoicePlan(share: Bool) {
        guard let draft = voicePlanDraft else { say("Say update my plan to start a draft."); return }
        guard !share || settings.string(forKey: "sharedPlan") != nil else {
            say("Link your phone to share this plan, or say save plan to keep it on this Mac.")
            return
        }
        let existing = settings.string(forKey: "workList") ?? ""
        let next = existing.isEmpty ? draft : existing + "\n" + draft
        guard storeWorkList(next) else {
            say("The work list is full. Say review plan to shorten the draft.")
            return
        }
        voicePlanDraft = nil
        if share { shareMacPlan(next, aloud: true) } else { say("Plan saved to your Mac work list.") }
    }

    @objc private func planBeforeEvent() {
        stop("Microphone off")
        let form = NSAlert()
        form.messageText = "Plan before an event"
        form.informativeText = "Enter a fixed time and the work you want to finish before it."
        let cutoff = NSDatePicker()
        cutoff.datePickerElements = [.yearMonthDay, .hourMinute]
        cutoff.dateValue = Date().addingTimeInterval(3600)
        cutoff.setAccessibilityLabel("Event start")
        let title = NSTextField(string: "")
        title.placeholderString = "e.g. Study"
        title.setAccessibilityLabel("Task")
        let length = NSPopUpButton()
        length.addItems(withTitles: ["15 minutes", "30 minutes", "45 minutes", "60 minutes", "90 minutes", "120 minutes"])
        length.selectItem(at: 1)
        length.setAccessibilityLabel("Study or work duration")
        let fields = NSStackView(views: [NSTextField(labelWithString: "Fixed event starts"), cutoff,
            NSTextField(labelWithString: "Task to do beforehand"), title,
            NSTextField(labelWithString: "Time needed"), length])
        fields.orientation = .vertical
        fields.alignment = .leading
        fields.spacing = 5
        title.widthAnchor.constraint(equalToConstant: 290).isActive = true
        fields.frame = NSRect(x: 0, y: 0, width: 300, height: 155)
        form.accessoryView = fields
        form.window.initialFirstResponder = title
        form.addButton(withTitle: "Find time")
        form.addButton(withTitle: "Cancel")
        while form.runModal() == .alertFirstButtonReturn {
            let task = title.stringValue.trimmingCharacters(in: .whitespacesAndNewlines)
            let deadline = cutoff.dateValue
            guard !task.isEmpty, task.utf16.count <= 140, deadline > Date() else {
                form.informativeText = "Enter a task of up to 140 characters and a future event time."
                continue
            }
            let minutes = [15, 30, 45, 60, 90, 120][length.indexOfSelectedItem]
            suggestBeforeEvent(task, minutes: minutes, deadline: deadline)
            return
        }
    }

    private func suggestBeforeEvent(_ title: String, minutes: Int, deadline: Date) {
        let spoken = active
        let requestID = UUID()
        calendarRequest = requestID
        requestingPermission = true
        setPhase(.thinking, "Checking Calendar for a free block")
        Task {
            let allowed: Bool
            if hasReadableCalendar { allowed = true }
            else if #available(macOS 14, *) { allowed = (try? await events.requestFullAccessToEvents()) == true }
            else { allowed = (try? await events.requestAccess(to: .event)) == true }
            guard calendarRequest == requestID else { return }
            calendarRequest = nil
            requestingPermission = false
            defer { scheduleWake() }
            setPhase(.standby, "Schedule check complete")
            let respond = spoken ? say : setReply
            guard allowed else {
                respond("Jeevan needs Calendar access to check for conflicts. Allow access in System Settings to find time before the event.")
                return
            }
            let now = Date()
            let calendar = Calendar.current
            let day = calendar.startOfDay(for: deadline)
            let start = max(now, day)
            guard deadline > start else {
                respond("That event time has passed. Choose a future time.")
                return
            }
            let predicate = events.predicateForEvents(withStart: start, end: deadline, calendars: nil)
            var busy = events.events(matching: predicate).filter {
                $0.status != .canceled && $0.availability != .free && $0.endDate > $0.startDate
                    && !($0.attendees?.contains { $0.isCurrentUser && $0.participantStatus == .declined } ?? false)
            }.map { DateInterval(start: $0.startDate, end: $0.endDate) }
            busy += sharedPlan()?.openFocus.compactMap(\.interval) ?? []
            guard let slot = DeskCommand.focusStart(now: now, day: day, busy: busy, calendar: calendar,
                                                    minutes: minutes, before: deadline) else {
                respond("I couldn’t find \(minutes) free minutes on the event day before it starts. Try a shorter block.")
                return
            }
            let end = slot.addingTimeInterval(TimeInterval(minutes * 60))
            let date = DateFormatter.localizedString(from: slot, dateStyle: .medium, timeStyle: .short)
            let endTime = DateFormatter.localizedString(from: end, dateStyle: .none, timeStyle: .short)
            let message = "\(title) fits on \(date)–\(endTime), before your event."
            if spoken {
                pendingCalendarEvent = .init(title: title, start: slot, minutes: minutes)
                say(message + " Say save the event to add your work block, or cancel.")
                return
            }
            setReply(message)
            guard NSApp.isActive, window?.isVisible == true else { return }
            let review = NSAlert()
            review.messageText = "Review your work block"
            review.informativeText = message
            review.addButton(withTitle: "Add work block to Calendar")
            review.addButton(withTitle: "Close")
            guard review.runModal() == .alertFirstButtonReturn else { return }
            pendingCalendarEvent = .init(title: title, start: slot, minutes: minutes)
            saveCalendarEvent()
        }
    }

    private func showSchedule(week: Bool, morning: Bool = false, listEvents: Bool = false, hindi: Bool = false) {
        guard !requestingPermission else { return }
        setReply("Checking Calendar…")
        setPhase(.thinking, "Checking Calendar")
        requestingPermission = true
        let request = UUID()
        calendarRequest = request
        let spoken = active
        Task {
            let allowed: Bool
            if #available(macOS 14, *) {
                allowed = (try? await events.requestFullAccessToEvents()) == true
            } else {
                allowed = (try? await events.requestAccess(to: .event)) == true
            }
            guard calendarRequest == request else { return }
            calendarRequest = nil
            requestingPermission = false
            let message: String
            if allowed { message = scheduleSummary(week: week, listEvents: listEvents, hindi: hindi) }
            else {
                let plan = sharedPlan()?.nextAction(now: Date(), calendar: .current)
                let permission = hindi ? "शेड्यूल देखने के लिए System Settings में Calendar की अनुमति दे दो।"
                    : "Allow Desk Assistant to access Calendars in System Settings."
                message = permission + (plan.map { "\n" + $0 } ?? "")
            }
            var brief = message
            if morning {
                if let name = settings.string(forKey: "preferredName"), !name.isEmpty { brief = "Hi, \(name).\n\n" + brief }
                if let plan = sharedPlan() { brief += "\n" + plan.progress(now: Date(), calendar: .current, weekly: true) }
                brief += "\nSay “Start focus” to prepare a session."
            }
            if spoken && active && NSApp.isActive { say(brief) }
            else if spoken && active { stop("Microphone off · window inactive"); setReply(brief) }
            else { setPhase(.standby, "Microphone off"); setReply(brief) }
        }
    }

    private func scheduleSummary(week: Bool, listEvents: Bool = false, hindi: Bool = false) -> String {
        let now = Date()
        let calendar = Calendar.current
        let plan = sharedPlan()
        guard let day = calendar.dateInterval(of: .day, for: now),
              let end = calendar.date(byAdding: .day, value: week ? 7 : 1, to: day.start) else {
            return "I couldn’t determine the calendar dates."
        }
        let predicate = events.predicateForEvents(withStart: now, end: end, calendars: nil)
        let upcoming = events.events(matching: predicate).filter { event in
            event.status != .canceled && event.endDate > now && event.startDate < end
                && !(event.attendees?.contains { $0.isCurrentUser && $0.participantStatus == .declined } ?? false)
        }.sorted { $0.startDate < $1.startDate }
        let period = week ? "over the next seven calendar days" : "for the rest of today"
        let count = upcoming.count
        let eventCount = count == 1 ? "one event" : "\(count) events"
        var summary = count == 0 ? "There are no events on Calendar \(period)." : "You have \(eventCount) \(period)."
        if hindi {
            let span = week ? "अगले सात दिनों में" : "आज बाकी दिन में"
            summary = count == 0 ? "\(span) कैलेंडर में कुछ नहीं है।" : "\(span) कैलेंडर में \(count) इवेंट हैं।"
        }
        if let next = upcoming.first(where: { !$0.isAllDay && $0.startDate >= now }) {
            let time = DateFormatter.localizedString(from: next.startDate, dateStyle: week ? .medium : .none, timeStyle: .short)
            let title = (next.title ?? "").isEmpty ? "Calendar event" : (next.title ?? "")
            summary += hindi ? " अगला है \(title), \(time) पर।" : " Next is \(title) at \(time)."
        }
        if !week {
            var busy = upcoming.filter { $0.availability != .free && $0.endDate > $0.startDate }
                .map { DateInterval(start: $0.startDate, end: $0.endDate) }
            busy.append(contentsOf: plan?.openFocus.compactMap(\.interval) ?? [])
            if let start = DeskCommand.focusStart(now: now, day: day.start, busy: busy, calendar: calendar) {
                let time = DateFormatter.localizedString(from: start, dateStyle: .none, timeStyle: .short)
                summary += hindi ? " \(time) से 30 मिनट खाली हैं। तब फोकस कर सकते हो।"
                    : " You have 30 minutes for focus work starting at \(time)."
            } else {
                summary += hindi ? " आज रात 9 बजे से पहले 30 मिनट का स्लॉट नहीं मिला।"
                    : " I couldn’t find a 30-minute focus block before 9 PM today."
            }
        }
        let overlaps = plan?.openFocus.filter { block in
            guard let interval = block.interval, interval.end > now else { return false }
            return upcoming.contains { event in
                event.availability != .free && event.startDate < interval.end && event.endDate > max(now, interval.start)
                    && !(event.startDate == interval.start && event.endDate == interval.end
                         && event.title == block.title + " · " + block.step)
            }
        }.count ?? 0
        if overlaps > 0 {
            summary += hindi ? "\n\(overlaps) फोकस स्लॉट कैलेंडर के इवेंट से टकरा रहे हैं। Android पर दूसरा समय देख लो।"
                : "\n\(overlaps) tracked focus blocks overlap Calendar. Review replacement times on Android."
        }
        if let action = plan?.nextAction(now: now, calendar: calendar) { summary += "\n" + action }
        if listEvents && !upcoming.isEmpty {
            let rows = upcoming.prefix(100).map { event in
                let day = DateFormatter.localizedString(from: event.startDate, dateStyle: .medium, timeStyle: .none)
                let time = event.isAllDay ? "All day" : DateFormatter.localizedString(from: event.startDate, dateStyle: .none, timeStyle: .short)
                let title = (event.title ?? "").isEmpty ? "Calendar event" : (event.title ?? "")
                return "\(day) · \(time) · \(title)"
            }
            summary += "\n\n" + rows.joined(separator: "\n")
            if upcoming.count > rows.count { summary += "\nOpen Calendar to see the remaining events." }
        }
        return summary
    }

    @objc private func showSetup() {
        wakeListener.disarm()
        stop("Microphone off")
        defer { scheduleWake() }
        let alert = NSAlert()
        alert.messageText = "Voice setup"
        alert.informativeText = "Choose your speech language and try a sample. The assistant does not save microphone recordings."
        let language = NSPopUpButton()
        let locales = ["en-IN", "en-US", "en-GB", "hi-IN"]
        language.addItems(withTitles: ["English (India)", "English (US)", "English (UK)", "हिन्दी (भारत)"])
        language.selectItem(at: locales.firstIndex(of: settings.string(forKey: "speechLanguage") ?? "en-IN") ?? 0)
        let terms = NSTextField(string: settings.string(forKey: "speechVocabulary") ?? "")
        let name = NSTextField(string: settings.string(forKey: "preferredName") ?? "")
        name.placeholderString = "What should I call you?"
        name.setAccessibilityLabel("Preferred name")
        terms.placeholderString = "Names or phrases, separated by commas"
        let shortcuts = NSTextField(string: settings.string(forKey: "approvedShortcuts") ?? "")
        shortcuts.placeholderString = "Allowed Mac shortcuts, separated by commas"
        let apple = NSButton(checkboxWithTitle: "Allow Apple online speech if offline is unavailable", target: nil, action: nil)
        apple.state = settings.bool(forKey: "appleSpeechAllowed") ? .on : .off
        let vocal = NSButton(checkboxWithTitle: "Allow a Vocal Shortcut to start listening", target: nil, action: nil)
        vocal.state = settings.bool(forKey: "vocalShortcutAllowed") ? .on : .off
        let localWake = NSButton(checkboxWithTitle: "Listen for Jeevan while the app is open", target: nil, action: nil)
        localWake.state = settings.bool(forKey: "localWakeEnabled") ? .on : .off
        localWake.toolTip = "Uses the microphone in Standby to recognize the wake phrase on this Mac."
        let box = NSView(frame: NSRect(x: 0, y: 0, width: 385, height: 232))
        let stack = NSStackView(views: [name, NSTextField(labelWithString: "Speech language"), language, terms, shortcuts, apple, vocal, localWake])
        stack.orientation = .vertical
        stack.alignment = .leading
        stack.spacing = 7
        stack.translatesAutoresizingMaskIntoConstraints = false
        box.addSubview(stack)
        NSLayoutConstraint.activate([
            stack.leadingAnchor.constraint(equalTo: box.leadingAnchor), stack.trailingAnchor.constraint(equalTo: box.trailingAnchor),
            stack.topAnchor.constraint(equalTo: box.topAnchor), terms.widthAnchor.constraint(equalTo: stack.widthAnchor),
            shortcuts.widthAnchor.constraint(equalTo: stack.widthAnchor),
            name.widthAnchor.constraint(equalTo: stack.widthAnchor)
        ])
        alert.accessoryView = box
        alert.addButton(withTitle: "Test my voice")
        alert.addButton(withTitle: "Save")
        alert.addButton(withTitle: "Cancel")
        alert.addButton(withTitle: "Owner voice")
        alert.addButton(withTitle: "Focus routine")
        alert.addButton(withTitle: "Gemini setup")
        alert.addButton(withTitle: "Temporary voice session")
        let choice = alert.runModal()
        if choice.rawValue == NSApplication.ModalResponse.alertThirdButtonReturn.rawValue + 4 {
            startTemporaryVoiceSession()
            return
        }
        guard choice != .alertThirdButtonReturn else { return }
        settings.set(locales[max(0, language.indexOfSelectedItem)], forKey: "speechLanguage")
        settings.set(String(name.stringValue.trimmingCharacters(in: .whitespacesAndNewlines).prefix(60)), forKey: "preferredName")
        settings.set(String(terms.stringValue.prefix(400)), forKey: "speechVocabulary")
        settings.set(String(shortcuts.stringValue.prefix(800)), forKey: "approvedShortcuts")
        settings.set(apple.state == .on, forKey: "appleSpeechAllowed")
        settings.set(vocal.state == .on, forKey: "vocalShortcutAllowed")
        settings.set(localWake.state == .on, forKey: "localWakeEnabled")
        if localWake.state == .on, choice == .alertSecondButtonReturn {
            requestWakeAccessIfNeeded()
        }
        if choice == .alertFirstButtonReturn {
            setReply("Try saying “Hey G One, open Calendar.” This test shows what I heard without running the command.")
            startListening(test: true)
        } else if choice.rawValue == NSApplication.ModalResponse.alertThirdButtonReturn.rawValue + 1 {
            showOwnerVoice()
        } else if choice.rawValue == NSApplication.ModalResponse.alertThirdButtonReturn.rawValue + 2 {
            showFocusSetup()
        } else if choice.rawValue == NSApplication.ModalResponse.alertThirdButtonReturn.rawValue + 3 {
            showGeminiSetup()
        }
    }

    private func startTemporaryVoiceSession() {
        let review = NSAlert()
        review.messageText = "Start a temporary voice session?"
        review.informativeText = "Anyone near this Mac can give supported voice commands during this session. Speech recognition stays on this Mac. The session ends after 10 minutes, when you click Stop listening, or when Jeevan loses focus."
        review.addButton(withTitle: "Authenticate and listen")
        review.addButton(withTitle: "Cancel")
        guard review.runModal() == .alertFirstButtonReturn else { return }
        requireOwner("start a temporary voice session without voice matching") { [weak self] in
            guard let self, NSApp.isActive, !self.active else { return }
            self.temporaryVoiceTimer = Timer.scheduledTimer(withTimeInterval: 600, repeats: false) { [weak self] _ in
                Task { @MainActor in
                    guard let self, self.temporaryVoiceTimer != nil else { return }
                    self.stop("Temporary voice session ended")
                    self.setReply("Temporary voice session ended. Start listening to use your saved voice profile.")
                }
            }
            self.temporaryVoiceLabel.isHidden = false
            self.setReply("Temporary voice session started. Say a command, such as “Plan my week.”")
            self.startListening()
        }
    }

    private func showGeminiSetup() {
        let alert = NSAlert()
        alert.messageText = "Gemini setup"
        alert.informativeText = """
            Connect Gemini for web research and brainstorming in Jeevan. Those requests send the words you say to Google. Your saved work, notes, calendar and microphone audio stay outside the request.
            """
        let key = NSSecureTextField(frame: NSRect(x: 0, y: 0, width: 340, height: 24))
        key.placeholderString = "Gemini API key"
        alert.accessoryView = key
        alert.window.initialFirstResponder = key
        alert.addButton(withTitle: "Save key")
        alert.addButton(withTitle: "Cancel")
        if GeminiAdvice.key() != nil { alert.addButton(withTitle: "Remove key") }
        let choice = alert.runModal()
        let success: Bool
        if choice == .alertFirstButtonReturn {
            let value = key.stringValue.trimmingCharacters(in: .whitespacesAndNewlines)
            guard GeminiAdvice.validKey(value) else { setReply("Enter a valid Gemini API key."); return }
            success = GeminiAdvice.saveKey(value)
        } else if choice == .alertThirdButtonReturn {
            success = GeminiAdvice.saveKey(nil)
        } else {
            return
        }
        setReply(success ? (choice == .alertFirstButtonReturn ? "Gemini key saved in Keychain." : "Gemini key removed.")
            : "Could not update the Gemini key in Keychain.")
    }

    private func askGemini(_ question: String, web: Bool = false) {
        guard !question.isEmpty, question.utf16.count <= 2_000 else {
            say("Give me a question of up to two thousand characters.")
            return
        }
        guard let key = GeminiAdvice.key() else {
            if web { openWebSearch(question) }
            else { say("Connect Gemini under Voice setup to use it for brainstorming.") }
            return
        }
        setPhase(.thinking, web ? "Searching the web" : "Working on your request")
        interpretation?.cancel()
        interpretation = Task {
            if web {
                let result = try? await GeminiAdvice.search(question, key: key)
                guard !Task.isCancelled, active, NSApp.isActive else { return }
                interpretation = nil
                if let result { showWebResult(result) }
                else { say("I couldn’t get a sourced answer. You can say open browser search followed by your query.") }
                return
            }
            let reply = try? await GeminiAdvice.answer(question, key: key)
            guard !Task.isCancelled, active, NSApp.isActive else { return }
            interpretation = nil
            say(reply ?? "Gemini is unavailable. Check your internet connection and Gemini key, then try again.")
        }
    }

    private func showWebResult(_ result: GeminiAdvice.SearchResult) {
        say(result.answer)
        reply.textStorage?.append(NSAttributedString(string: "\n\nSources\n"))
        for source in result.sources {
            guard let url = URL(string: source.uri) else { continue }
            reply.textStorage?.append(NSAttributedString(string: (source.title ?? url.host ?? "Source") + "\n",
                                                        attributes: [.link: url, .font: NSFont.systemFont(ofSize: 15)]))
        }
        guard !result.suggestions.isEmpty else { return }
        let policy = #"<meta http-equiv='Content-Security-Policy' content="default-src 'none'; style-src 'unsafe-inline'; img-src data:">"#
        searchSuggestions.isHidden = false
        searchSuggestions.loadHTMLString(policy + result.suggestions, baseURL: nil)
    }

    func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction,
                 decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        if action.navigationType == .linkActivated, let url = action.request.url, url.scheme == "https" {
            NSWorkspace.shared.open(url)
        }
        decisionHandler(action.request.url?.absoluteString == "about:blank" ? .allow : .cancel)
    }

    private func openWebSearch(_ query: String) {
        var url = URLComponents(string: "https://duckduckgo.com/")
        url?.queryItems = [URLQueryItem(name: "q", value: String(query.prefix(500)))]
        guard let target = url?.url else { say("I couldn’t open that search."); return }
        stop("Microphone off · opening browser")
        setReply("Opening a web search for " + query)
        NSWorkspace.shared.open(target)
    }

    private func requestWakeAccessIfNeeded() {
        let speech = SFSpeechRecognizer.authorizationStatus()
        let microphone = AVCaptureDevice.authorizationStatus(for: .audio)
        guard speech == .notDetermined || microphone == .notDetermined else { return }
        requestingPermission = true
        SFSpeechRecognizer.requestAuthorization { [weak self] status in
            Task { @MainActor in
                guard let self, self.requestingPermission else { return }
                if status == .authorized { _ = await AVCaptureDevice.requestAccess(for: .audio) }
                guard self.requestingPermission else { return }
                self.requestingPermission = false
                self.scheduleWake()
            }
        }
    }

    private func requireOwner(_ reason: String, _ action: @escaping () -> Void) {
        guard !requestingPermission else { return }
        let context = LAContext()
        guard context.canEvaluatePolicy(.deviceOwnerAuthentication, error: nil) else {
            say("Device authentication is unavailable. Use a Mac account with a password.")
            return
        }
        ownerContext = context
        let request = UUID()
        ownerRequest = request
        requestingPermission = true
        context.evaluatePolicy(.deviceOwnerAuthentication, localizedReason: reason) { [weak self] allowed, _ in
            DispatchQueue.main.async {
                guard let self, self.ownerRequest == request else { return }
                self.ownerRequest = nil
                self.ownerContext = nil
                self.requestingPermission = false
                if allowed, self.window?.isVisible == true { action() }
                else if self.active, NSApp.isActive { self.say("Device authentication was cancelled.") }
                else { self.stop("Microphone off"); self.setReply("Device authentication was cancelled.") }
            }
        }
    }

    private func showOwnerVoice() {
        let alert = NSAlert()
        alert.messageText = OwnerVoice.enabled ? "Owner voice matching is on" : "Enroll your voice on this Mac"
        alert.informativeText = OwnerVoice.installed
            ? "Record three sentences and verify the new profile with one more phrase. Only voice embeddings stay on this Mac. Voice matching can make mistakes and can be fooled by recordings."
            : "Run Install Voice Matching from the Mac download first. It installs the local model and runtime."
        alert.addButton(withTitle: OwnerVoice.installed ? "Enroll voice" : "Close")
        alert.addButton(withTitle: "Cancel")
        if OwnerVoice.enabled || OwnerVoice.hasGuestProfiles {
            alert.addButton(withTitle: "Guest voices")
        }
        if OwnerVoice.enabled { alert.addButton(withTitle: "Remove voice profile") }
        let result = alert.runModal()
        if result == .alertFirstButtonReturn, OwnerVoice.installed {
            requireOwner("enroll a voice profile") {
                self.beginEnrollment()
            }
        } else if result == .alertThirdButtonReturn {
            showGuestVoices()
        } else if result.rawValue == NSApplication.ModalResponse.alertThirdButtonReturn.rawValue + 1, OwnerVoice.enabled {
            requireOwner("remove the voice profile") {
                do { try OwnerVoice.remove(); self.setReply("Voice profile removed.") }
                catch { self.setReply("The voice profile couldn’t be removed.") }
            }
        }
    }

    private func beginEnrollment(guest: String? = nil) {
        ownerSamples = []
        enrollingGuest = guest
        let instruction = "Sample 1 of 3. Say a full sentence in your normal voice, such as “Help me plan my week and make time for my project.”"
        setReply(guest.map { "\($0), \(instruction)" } ?? instruction)
        startListening()
    }

    private func showGuestVoices() {
        guard let guests = try? OwnerVoice.guests() else { setReply("Couldn’t open guest voices."); return }
        let picker = NSPopUpButton(frame: NSRect(x: 0, y: 0, width: 280, height: 28))
        picker.addItems(withTitles: guests.map(\.name))
        let alert = NSAlert()
        alert.messageText = "Guest voices"
        alert.informativeText = "Guests can play music in Dhun and ask the time or date. Your plan, notes, and Mac shortcuts stay restricted to your owner voice."
        if !guests.isEmpty { alert.accessoryView = picker }
        alert.addButton(withTitle: "Add guest")
        alert.buttons[0].isEnabled = OwnerVoice.installed && OwnerVoice.enabled && guests.count < 5
        alert.addButton(withTitle: "Done")
        if !guests.isEmpty { alert.addButton(withTitle: "Remove selected guest") }
        let choice = alert.runModal()
        if choice == .alertFirstButtonReturn {
            let add = NSAlert()
            add.messageText = "Add a guest voice"
            add.informativeText = "Give this profile a name. The guest will say three sentences after you authenticate."
            let nameField = NSTextField(frame: NSRect(x: 0, y: 0, width: 280, height: 24))
            nameField.placeholderString = "Guest name"
            add.accessoryView = nameField
            add.window.initialFirstResponder = nameField
            add.addButton(withTitle: "Continue")
            add.addButton(withTitle: "Cancel")
            guard add.runModal() == .alertFirstButtonReturn else { return }
            let name = String(nameField.stringValue.trimmingCharacters(in: .whitespacesAndNewlines).prefix(60))
            guard !name.isEmpty, !guests.contains(where: { $0.name.caseInsensitiveCompare(name) == .orderedSame }) else {
                setReply("Enter a name that isn’t already in Guest voices."); return
            }
            requireOwner("enroll a guest voice") { self.beginEnrollment(guest: name) }
        } else if choice == .alertThirdButtonReturn, guests.indices.contains(picker.indexOfSelectedItem) {
            let selected = guests[picker.indexOfSelectedItem]
            requireOwner("remove the selected guest voice") {
                do {
                    try OwnerVoice.storeGuests(OwnerVoice.guests().filter { $0.name != selected.name })
                    self.setReply("Guest voice removed.")
                } catch { self.setReply("The guest voice couldn’t be removed.") }
            }
        }
    }

    private func verifyTurn(_ words: String, audio: VoiceCapture) {
        let id = UUID()
        verification = id
        setPhase(.thinking, "Checking your voice on this Mac")
        Task {
            let result = await Task.detached(priority: .userInitiated) { OwnerVoice.embedding(audio) }.value
            let sample = try? result.get()
            guard verification == id, active, NSApp.isActive else { return }
            verification = nil
            if var enrolled = ownerSamples {
                if enrollingGuest == nil, enrolled.count == 3 {
                    guard let sample, OwnerVoice.matches(sample, profile: enrolled) else {
                        say("That test phrase didn’t match. Try saying “Show me what I have planned for this week” in your usual voice. Your previous profile is still saved.")
                        return
                    }
                    stop("Voice enrollment complete")
                    do {
                        try OwnerVoice.store(enrolled)
                        setReply("Your new voice profile matched the test phrase and is now active.")
                    } catch { setReply("The new voice profile couldn’t be saved.") }
                    return
                }
                guard let sample, enrolled.allSatisfy({ OwnerVoice.score($0, sample) >= OwnerVoice.threshold }) else {
                    say("Try that sample again. Speak one full sentence in your normal voice.")
                    return
                }
                enrolled.append(sample)
                if enrolled.count < 3 {
                    ownerSamples = enrolled
                    say("Sample \(enrolled.count + 1) of 3. Say another full sentence in your normal voice.")
                } else if let guest = enrollingGuest {
                    stop("Microphone off")
                    do {
                        let existing = try OwnerVoice.guests()
                        let owner = try OwnerVoice.load()
                        guard existing.count < 5, enrolled.allSatisfy({
                            OwnerVoice.identify($0, owner: owner, guests: existing) == .unknown
                        }) else { setReply("That voice matches an existing profile or the guest list is full."); return }
                        try OwnerVoice.storeGuests(existing + [.init(name: guest, embeddings: enrolled)])
                        setReply("\(guest)’s guest voice is ready.")
                    } catch { setReply("The voice profile couldn’t be saved.") }
                } else {
                    ownerSamples = enrolled
                    say("Now test your new profile. Say “Show me what I have planned for this week” in your normal voice.")
                }
                return
            }
            let speaker = sample.map {
                OwnerVoice.identify($0, owner: (try? OwnerVoice.load()) ?? [], guests: (try? OwnerVoice.guests()) ?? [])
            } ?? .unknown
            if speaker != .owner {
                pending = nil
                pendingFocus = nil
                projectLink = nil
                voicePlanDraft = nil
                pendingCalendarEvent = nil
                capturingPlan = false
            }
            if speaker == .guest {
                let command = DeskCommand.parse(words)
                setHeard(words)
                if command.availableToGuest { handle(command) }
                else { say("Guest voices can play music in Dhun or ask the time or date.") }
                return
            }
            guard speaker == .owner else {
                rejectedCommand = words
                approveVoice.isHidden = false
                switch result {
                case .failure(.insufficientSpeech):
                    say("I heard the words, but there wasn’t enough clear speech to check your voice. Try a full sentence or review the command and authenticate.")
                case .failure(.runtimeUnavailable):
                    say("The on-device voice checker couldn’t run. You can review the command and authenticate, or reinstall Voice Matching.")
                case .success:
                    say("Your voice didn’t match the saved profile. You can review the command and authenticate, or re-enroll in Voice setup.")
                }
                return
            }
            runTurn(words)
        }
    }

    @objc private func approveRejectedCommand() {
        guard active, NSApp.isActive, let words = rejectedCommand else { return }
        clearRejectedCommand()
        stopCapture()
        interruptListener.disarm()
        wake?.cancel()
        wake = nil
        utteranceID = nil
        speaker.stopSpeaking(at: .immediate)
        let review = NSAlert()
        review.messageText = "Approve this voice command?"
        review.informativeText = words
        review.addButton(withTitle: "Authenticate")
        review.addButton(withTitle: "Cancel")
        guard review.runModal() == .alertFirstButtonReturn else {
            if active { beginTurn() }
            return
        }
        setPhase(.thinking, "Waiting for Mac authentication")
        requireOwner("approve this one voice command") {
            guard self.active, NSApp.isActive else { return }
            self.runTurn(words)
        }
    }

    private func clearRejectedCommand() {
        rejectedCommand = nil
        approveVoice.isHidden = true
    }

    private func showFocusSetup() {
        let alert = NSAlert()
        alert.messageText = "Focus routine"
        let folder = settings.string(forKey: "focusFolder")
        alert.informativeText = "Project folder: \(folder.map { URL(fileURLWithPath: $0).lastPathComponent } ?? "None")\nThe routine can also run one Shortcut from your approved list."
        let shortcut = NSTextField(string: settings.string(forKey: "focusShortcut") ?? "")
        shortcut.placeholderString = "Exact Shortcut name (optional)"
        shortcut.frame = NSRect(x: 0, y: 0, width: 330, height: 26)
        alert.accessoryView = shortcut
        alert.addButton(withTitle: "Save")
        alert.addButton(withTitle: "Choose Folder")
        alert.addButton(withTitle: "Clear Folder")
        alert.addButton(withTitle: "Cancel")
        let selection = alert.runModal()
        let name = shortcut.stringValue.trimmingCharacters(in: .whitespacesAndNewlines)
        guard selection.rawValue <= NSApplication.ModalResponse.alertThirdButtonReturn.rawValue else { return }
        guard name.isEmpty || DeskCommand.allowedShortcut(name, configured: settings.string(forKey: "approvedShortcuts") ?? "") != nil else {
            setReply("Approve that exact Shortcut name in Voice setup first.")
            return
        }
        settings.set(name, forKey: "focusShortcut")
        if selection == .alertThirdButtonReturn { settings.removeObject(forKey: "focusFolder") }
        if selection == .alertSecondButtonReturn {
            let panel = NSOpenPanel()
            panel.canChooseDirectories = true
            panel.canChooseFiles = false
            if panel.runModal() == .OK, let url = panel.url { settings.set(url.path, forKey: "focusFolder") }
        }
        setReply("Focus routine saved. Say “Start focus” to preview it.")
    }

    private func startListening(test: Bool = false, wakeResponse: Bool = false) {
        guard !active && !requestingPermission else { return }
        armWakeWork?.cancel()
        wakeListener.disarm()
        pending = nil
        active = true
        voiceTest = test
        setListenButton(active: true)
        setPhase(.waking, wakeResponse ? "Wake phrase detected" : "Checking speech permissions")
        if wakeResponse { setReply("Getting ready to listen…") }
        requestingPermission = true
        SFSpeechRecognizer.requestAuthorization { [weak self] permission in
            DispatchQueue.main.async {
                guard let self, self.active, self.requestingPermission else { return }
                guard permission == .authorized else {
                    self.requestingPermission = false
                    self.stop("Allow Speech Recognition in Privacy & Security settings.")
                    return
                }
                AVCaptureDevice.requestAccess(for: .audio) { allowed in
                    DispatchQueue.main.async {
                        guard self.active, self.requestingPermission else { return }
                        self.requestingPermission = false
                        guard allowed else { self.stop("Allow Microphone in Privacy & Security settings."); return }
                        if wakeResponse && NSApp.isActive {
                            self.say("Hmm?")
                        } else {
                            self.beginTurn()
                        }
                    }
                }
            }
        }
    }

    private func beginTurn() {
        guard active, NSApp.isActive else { stop("Microphone off"); return }
        wake = nil
        stopCapture()
        let locale = Locale(identifier: settings.string(forKey: "speechLanguage") ?? "en-IN")
        guard let recognizer = SFSpeechRecognizer(locale: locale), recognizer.isAvailable else {
            stop("Speech engine unavailable. Try another English language in Voice setup."); return
        }
        let offline = recognizer.supportsOnDeviceRecognition
        let localVoice = ownerSamples != nil || OwnerVoice.enabled || OwnerVoice.hasGuestProfiles
        let temporarySession = temporaryVoiceTimer != nil
        guard offline || (!temporarySession && !localVoice && settings.bool(forKey: "appleSpeechAllowed")) else {
            stop("Offline speech is unavailable for this language. Try another language or check your Mac’s speech settings."); return
        }
        let input = audio.inputNode
        let format = input.outputFormat(forBus: 0)
        guard format.sampleRate > 0 && format.channelCount > 0 else { stop("No microphone input is available."); return }
        let request = SFSpeechAudioBufferRecognitionRequest()
        request.requiresOnDeviceRecognition = offline
        request.shouldReportPartialResults = true
        request.contextualStrings = ["Hey G One", "Hey Jeevan", "Hey bro", "confirm shortcut", "confirm focus", "start my day", "stop listening",
                                     "plan this", "manage my work", "start my next task", "plan from screen",
                                     "read this LinkedIn post", "fit it into my schedule", "book that prep slot",
                                     "update my plan", "save plan", "save and share plan", "review plan", "cancel plan", "on Dhun",
                                     "go to sleep", "goodbye",
                                     "read my notes", "read notes about", "note padho", "नोट पढ़ो"] +
            (settings.string(forKey: "speechVocabulary") ?? "").split(separator: ",").map {
                $0.trimmingCharacters(in: .whitespacesAndNewlines)
            }.filter { !$0.isEmpty }
        self.recognizer = recognizer
        self.request = request
        let id = UUID()
        turnID = id
        transcript = ""
        let capture = !voiceTest && !temporarySession && localVoice ? VoiceCapture(rate: format.sampleRate) : nil
        voiceCapture = capture
        input.installTap(onBus: 0, bufferSize: 1024, format: format) { buffer, _ in
            capture?.append(buffer)
            request.append(buffer)
        }
        installedTap = true
        audio.prepare()
        do { try audio.start() } catch { stop("Could not start the microphone."); return }
        setPhase(.listening, offline ? "On-device microphone session" : "Using Apple speech recognition")
        task = recognizer.recognitionTask(with: request) { [weak self] result, error in
            DispatchQueue.main.async {
                guard let self, self.turnID == id else { return }
                if let result {
                    let words = result.bestTranscription.formattedString
                    if result.isFinal {
                        self.finishTurn(words)
                        return
                    }
                    if self.transcript != words {
                        self.transcript = words
                        if capture == nil { self.setHeard(words) }
                        self.silence?.invalidate()
                        self.silence = Timer.scheduledTimer(withTimeInterval: self.capturingPlan ? 5.5 : 4, repeats: false) { [weak self] _ in
                            DispatchQueue.main.async {
                                guard let self, self.turnID == id else { return }
                                self.finishTurn(self.transcript)
                            }
                        }
                    }
                } else if error != nil {
                    if !self.transcript.isEmpty { self.finishTurn(self.transcript) }
                    else { self.stop("Speech recognition stopped. Start listening to retry.") }
                }
            }
        }
        timeout = Timer.scheduledTimer(withTimeInterval: capturingPlan ? 60 : 35, repeats: false) { [weak self] _ in
            DispatchQueue.main.async {
                guard let self, self.turnID == id else { return }
                if self.transcript.isEmpty, self.ownerSamples != nil {
                    self.say("I didn’t hear that sample. Try again, or click Stop listening to end enrollment.")
                } else if self.transcript.isEmpty { self.stop("No speech heard · microphone off") }
                else { self.finishTurn(self.transcript) }
            }
        }
    }

    private func stopCapture() {
        timeout?.invalidate()
        timeout = nil
        silence?.invalidate()
        silence = nil
        let old = request
        request = nil
        turnID = nil
        if audio.isRunning { audio.stop() }
        if installedTap { audio.inputNode.removeTap(onBus: 0); installedTap = false }
        old?.endAudio()
        task?.cancel()
        task = nil
        recognizer = nil
        voiceCapture = nil
    }

    private func stop(_ message: String) {
        temporaryVoiceTimer?.invalidate()
        temporaryVoiceTimer = nil
        temporaryVoiceLabel.isHidden = true
        active = false
        voiceTest = false
        capturingPlan = false
        voicePlanDraft = nil
        pendingCalendarEvent = nil
        screenCaptureAfterReply = false
        pendingWake = nil
        interpretation?.cancel()
        interpretation = nil
        requestingPermission = false
        calendarRequest = nil
        noteRequest = nil
        pending = nil
        pendingFocus = nil
        projectLink = nil
        ownerSamples = nil
        enrollingGuest = nil
        verification = nil
        clearRejectedCommand()
        ownerContext?.invalidate()
        ownerContext = nil
        ownerRequest = nil
        wake?.cancel()
        wake = nil
        stopCapture()
        interruptListener.disarm()
        utteranceID = nil
        speaker.stopSpeaking(at: .immediate)
        setListenButton(active: false)
        setPhase(.standby, message)
        scheduleWake()
    }

    private func finishTurn(_ spoken: String) {
        clearRejectedCommand()
        let words = spoken.trimmingCharacters(in: .whitespacesAndNewlines)
        let audio = voiceCapture
        stopCapture()
        if voiceTest {
            stop("Test complete · microphone off")
            setHeard(words)
            setReply("Check the words above. You can adjust the language or vocabulary in Voice setup.")
            return
        }
        guard !words.isEmpty else { stop("No speech heard · microphone off"); return }
        if ownerSamples == nil {
            let command = DeskCommand.parse(words)
            if command == .ready || command == .stop {
                setHeard(words)
                handle(command, hindi: DeskCommand.casualHindi(words) != nil)
                return
            }
        }
        if let audio {
            verifyTurn(words, audio: audio)
            return
        }
        runTurn(words)
    }

    private func runTurn(_ words: String) {
        setHeard(words)
        setPhase(.thinking, "Processing your request")
        if pendingCalendarEvent == nil, voicePlanDraft == nil, !capturingPlan,
           let request = VoiceIntent.workBeforeEvent(words) {
            suggestBeforeEvent(request.title, minutes: request.minutes, deadline: request.deadline)
            return
        }
        if let question = GeminiAdvice.question(in: words) { askGemini(question); return }
        if pendingCalendarEvent == nil, voicePlanDraft == nil, !capturingPlan,
           let reminder = VoiceIntent.reminder(words) {
            switch reminder {
            case .calendarEvent(let draft): presentCalendarDraft(draft)
            default: say("Tell me what to remind you about and give an exact time. For example, remind me to rehearse tomorrow at 6 PM.")
            }
            return
        }
        let command = DeskCommand.parse(words)
        if command == .quickControls { showQuickControls(); return }
        if command == .readLinkedInPost { readLinkedInPost(); return }
        if command == .screenPlan || command == .linkedInSaved {
            if command == .linkedInSaved, words.localizedCaseInsensitiveContains("hackathon") {
                if !hasHackathonContext { hackathonName = nil }
                hackathonContextUntil = Date().addingTimeInterval(15 * 60)
            }
            handle(command)
            return
        }
        if pendingCalendarEvent == nil, hasHackathonContext, command == .cancel {
            hackathonContextUntil = nil
            hackathonName = nil
            hackathonDeadlineEvidence = nil
            say("Cancelled the hackathon plan.")
            return
        }
        if hasHackathonContext, let name = hackathonName, let evidence = hackathonDeadlineEvidence,
           let year = VoiceIntent.confirmedHackathonYear(words) {
            reportHackathon(.hackathon(.init(name: name, cutoff: nil, deadlineText: evidence)), confirmedYear: year)
            return
        }
        if command == .bookHackathonPrep { handle(command); return }
        if !capturingPlan, pendingCalendarEvent == nil, voicePlanDraft == nil,
           case .web(let query) = command { askGemini(query, web: true); return }
        if VoiceIntent.needsHackathonContext(words) || (hasHackathonContext && command == .unknown) {
            if !hasHackathonContext { hackathonName = nil }
            proposedHackathonPrep = nil
            let source = hackathonName.map { "Previously identified hackathon: \($0)\nUser speech: \(words)" } ?? "User speech: \(words)"
            setPhase(.thinking, "Checking the hackathon details")
            interpretation = Task {
                let result = await VoiceIntent.hackathonDetails(from: source)
                guard !Task.isCancelled, active, NSApp.isActive else { return }
                interpretation = nil
                reportHackathon(result)
            }
            return
        }
        if pendingCalendarEvent != nil {
            switch command {
            case .saveCalendarEvent, .saveReminder, .cancel, .stop: handle(command)
            default: interpretSpeech(words, context: .calendarConfirmation)
            }
            return
        }
        if voicePlanDraft != nil {
            switch command {
            case .savePlan, .reviewPlan, .cancel, .stop: handle(command)
            default: interpretSpeech(words, context: .planDraft)
            }
            return
        }
        let continuing = capturingPlan
        capturingPlan = false
        let plan: String
        switch command {
        case .stop, .cancel, .savePlan, .reviewPlan, .ready: plan = ""
        default: plan = DeskCommand.planDraft(words, continuing: continuing)
        }
        if !plan.isEmpty {
            presentVoiceDraft(plan)
            return
        }
        let draft = DeskCommand.taskDraft(words)
        if !draft.isEmpty || DeskCommand.showTasks(words) {
            let hindi = words.range(of: #"(?i)\p{Devanagari}|aaj mujhe|mere kaam|meri list|list (?:mein|me) daal do"#,
                                    options: .regularExpression) != nil
            stop("Microphone off")
            showWorkList(draft: draft, hindi: hindi)
            return
        }
        if command == .unknown {
            let now = Date()
            let context: VoiceIntent.Context
            if let pending, pending.1 > now { context = .shortcutConfirmation }
            else if let pendingFocus, pendingFocus.1 > now { context = .focusConfirmation }
            else if let projectLink, projectLink.1 > now { context = .projectLink }
            else { context = .none }
            if context == .none, GeminiAdvice.brainstorming(words) { askGemini(words); return }
            interpretSpeech(words, context: context)
            return
        }
        performVoiceCommand(command, words: words)
    }

    private func performVoiceCommand(_ command: DeskCommand, words: String) {
        if command != .confirmShortcut { pending = nil }
        if command != .confirmFocus { pendingFocus = nil }
        if command != .openProject { projectLink = nil }
        handle(command, hindi: DeskCommand.casualHindi(words) != nil || DeskCommand.hindiNote(words))
    }

    private func presentVoiceDraft(_ plan: String, followUp: String = "") {
        pending = nil
        pendingFocus = nil
        projectLink = nil
        if plan.utf16.count > 1000 {
            stop("Microphone off")
            showWorkList(draft: plan, hindi: false, plan: true)
        } else {
            voicePlanDraft = plan
            let tasks = plan.split(separator: "\n").map(String.init).joined(separator: ". ")
            let next = followUp.isEmpty ? "" : " " + followUp
            say("I have \(tasks).\(next) Would you like me to save it, review it, or discard it?")
        }
    }

    private func interpretSpeech(_ words: String, context: VoiceIntent.Context) {
        setPhase(.thinking, "Understanding what you said")
        interpretation?.cancel()
        interpretation = Task {
            let intent = await VoiceIntent.interpret(words, context: context)
            guard !Task.isCancelled, active, NSApp.isActive else { return }
            interpretation = nil
            switch intent {
            case .command(let command):
                if context == .calendarConfirmation {
                    switch command {
                    case .saveCalendarEvent, .saveReminder, .cancel, .stop: handle(command)
                    default: say("Would you like me to add that event to Calendar or discard it?")
                    }
                } else if context == .planDraft {
                    switch command {
                    case .savePlan, .reviewPlan, .cancel, .stop, .bookHackathonPrep: handle(command)
                    default: say("There’s still a draft open. Would you like to save it or discard it?")
                    }
                } else {
                    performVoiceCommand(command, words: words)
                }
            case .draft(let plan) where context != .planDraft: presentVoiceDraft(plan)
            case .calendarEvent(let draft) where context != .planDraft:
                presentCalendarDraft(draft)
            case .calendarDetailsNeeded:
                say("Tell me the event name, day, and start time together so I can add it to Calendar.")
            case .hackathon:
                reportHackathon(intent)
            case .unavailable:
                say("Natural-language understanding is unavailable. Check Apple Intelligence in System Settings.")
            default:
                if context == .calendarConfirmation { say("Would you like me to add that event to Calendar or discard it?") }
                else if context == .planDraft { say("Would you like me to save or discard that draft?") }
                else { say("I heard you. What would you like me to do with that?") }
            }
        }
    }

    private func presentCalendarDraft(_ draft: VoiceIntent.CalendarDraft) {
        pendingCalendarEvent = draft
        let date = DateFormatter.localizedString(from: draft.start, dateStyle: .full, timeStyle: .short)
        if draft.isReminder {
            say("Set a Calendar alert for \(draft.title) on \(date)? Say save the reminder or cancel.")
        } else {
            say("Add \(draft.title) on \(date), for \(draft.minutes) minutes, to your default calendar?")
        }
    }

    private func saveCalendarEvent() {
        guard let draft = pendingCalendarEvent else { say("Tell me what to add to your calendar first."); return }
        pendingCalendarEvent = nil
        guard draft.start > Date() else { say("That time has already passed. Tell me a new time."); return }
        let id = UUID()
        calendarRequest = id
        requestingPermission = true
        setPhase(.thinking, "Saving to Calendar")
        Task {
            let allowed: Bool
            if #available(macOS 14, *) {
                switch EKEventStore.authorizationStatus(for: .event) {
                case .fullAccess, .writeOnly: allowed = true
                default: allowed = (try? await events.requestWriteOnlyAccessToEvents()) == true
                }
            } else {
                allowed = (try? await events.requestAccess(to: .event)) == true
            }
            guard calendarRequest == id else { return }
            calendarRequest = nil
            requestingPermission = false
            guard allowed, let calendar = events.defaultCalendarForNewEvents else {
                say("I couldn’t access a writable default calendar. Check Calendar permissions in System Settings.")
                return
            }
            let event = EKEvent(eventStore: events)
            event.calendar = calendar
            event.title = draft.title
            event.startDate = draft.start
            event.endDate = draft.start.addingTimeInterval(TimeInterval(draft.minutes * 60))
            if draft.isReminder {
                event.availability = .free
                event.addAlarm(EKAlarm(relativeOffset: 0))
            }
            do {
                try events.save(event, span: .thisEvent)
                say(draft.isReminder ? "Saved the Calendar alert for \(draft.title)." : "Added \(draft.title) to your calendar.")
            } catch {
                say("Calendar couldn’t save that event. Try again when your calendar is available.")
            }
        }
    }

    private func setHeard(_ message: String) {
        heard.stringValue = "Heard: " + message
        heard.isHidden = message.isEmpty
    }

    private func setReply(_ message: String) {
        searchSuggestions.isHidden = true
        let paragraph = NSMutableParagraphStyle()
        paragraph.lineSpacing = 5
        reply.textStorage?.setAttributedString(NSAttributedString(string: message, attributes: [
            .font: NSFont.systemFont(ofSize: 16), .foregroundColor: NSColor.labelColor, .paragraphStyle: paragraph
        ]))
        reply.scrollRangeToVisible(NSRange(location: 0, length: 0))
    }

    private func say(_ message: String) {
        interruptListener.disarm()
        stopCapture()
        wake?.cancel()
        wake = nil
        setReply(message)
        if quietMode {
            utteranceID = nil
            speaker.stopSpeaking(at: .immediate)
            if screenCaptureAfterReply {
                screenCaptureAfterReply = false
                captureScreenPlan()
            } else if active {
                beginTurn()
            } else {
                scheduleWake()
            }
            return
        }
        let line = AVSpeechUtterance(string: message)
        let hindi = message.range(of: #"\p{Devanagari}"#, options: .regularExpression) != nil
        let selected = settings.string(forKey: "speechLanguage") ?? "en-IN"
        line.voice = AVSpeechSynthesisVoice(language: hindi ? "hi-IN" : selected == "hi-IN" ? "en-IN" : selected)
            ?? AVSpeechSynthesisVoice(language: "en-US")
        utteranceID = ObjectIdentifier(line)
        if speaker.isSpeaking { speaker.stopSpeaking(at: .immediate) }
        canInterruptReply = active && !voiceTest && !requestingPermission &&
            message.range(of: #"(?i)\b(?:jeevan|jivan|wait)\b|जीवन"#, options: .regularExpression) == nil
        speaker.speak(line)
    }

    private var canInterruptReply = false

    private func interruptReply() {
        guard active, NSApp.isActive, canInterruptReply, utteranceID != nil else { return }
        // The interruption can only stop playback; the next turn still verifies the speaker.
        canInterruptReply = false
        utteranceID = nil
        screenCaptureAfterReply = false
        speaker.stopSpeaking(at: .immediate)
        beginTurn()
    }

    nonisolated func speechSynthesizer(_ synthesizer: AVSpeechSynthesizer, didStart utterance: AVSpeechUtterance) {
        let id = ObjectIdentifier(utterance)
        DispatchQueue.main.async { [weak self] in
            guard let self, self.utteranceID == id else { return }
            if self.canInterruptReply {
                self.setPhase(.speaking, "Say “Jeevan” or “wait” to interrupt")
                self.interruptListener.arm()
            } else {
                self.setPhase(.speaking, "Microphone paused during reply")
            }
        }
    }

    nonisolated func speechSynthesizer(_ synthesizer: AVSpeechSynthesizer, didFinish utterance: AVSpeechUtterance) {
        let id = ObjectIdentifier(utterance)
        DispatchQueue.main.async { [weak self] in
            guard let self, self.utteranceID == id else { return }
            self.interruptListener.disarm()
            self.utteranceID = nil
            if self.screenCaptureAfterReply {
                self.screenCaptureAfterReply = false
                self.captureScreenPlan()
                return
            }
            guard self.active else {
                self.setPhase(.standby, "Microphone off")
                self.scheduleWake()
                return
            }
            self.setPhase(.waking, "Reopening the microphone")
            let work = DispatchWorkItem { [weak self] in if self?.active == true { self?.beginTurn() } }
            self.wake = work
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.15, execute: work)
        }
    }

    nonisolated func speechSynthesizer(_ synthesizer: AVSpeechSynthesizer, didCancel utterance: AVSpeechUtterance) {
        let id = ObjectIdentifier(utterance)
        DispatchQueue.main.async { [weak self] in
            guard let self, self.utteranceID == id else { return }
            self.stop("Voice reply interrupted")
        }
    }

    private func prepareFocus(hackathon: Bool, hindi: Bool = false) {
        guard focusSession == nil else {
            say(hindi ? "एक फोकस सेशन पहले से चल रहा है।" : "A focus session is already running. Say finish focus to log it.")
            return
        }
        let plan = sharedPlan()
        let now = Date()
        let upcoming = plan?.openFocus.filter { ($0.interval?.end ?? .distantPast) > now }
            .min { $0.start < $1.start }
        let project = hackathon ? plan?.project(named: "", hackathon: true) :
            (upcoming.flatMap { plan?.project(named: $0.title) } ?? plan?.project(named: ""))
        if hackathon, project == nil { say("Attach a plan with an active hackathon first."); return }
        pendingFocus = (project, Date().addingTimeInterval(75))
        if hindi {
            var message = project.map { "\($0.title)। \($0.step)। " } ?? ""
            message += "25 मिनट का फोकस टाइमर तैयार है।"
            if settings.string(forKey: "focusFolder") != nil { message += " आपका चुना हुआ प्रोजेक्ट फ़ोल्डर भी खुलेगा।" }
            if let name = focusShortcut() { message += " \(name) चलाने से पहले Mac की पुष्टि चाहिए होगी।" }
            if !settings.bool(forKey: "privateSyncEnabled") && settings.string(forKey: "sharedPlan") == nil { message += " समय लॉग करने के लिए पहले शेयर किया हुआ प्लान जोड़ लो।" }
            say(message + " शुरू करने के लिए बोलो, हाँ, फोकस शुरू करो।")
            return
        }
        var message = project.map { "\($0.title). \($0.step) A 25-minute focus timer is ready." }
            ?? "A 25-minute focus timer is ready."
        if settings.string(forKey: "focusFolder") != nil { message += " I’ll open your chosen project folder." }
        if let name = focusShortcut() { message += " I’ll ask you to authenticate before running \(name)." }
        if !settings.bool(forKey: "privateSyncEnabled") && settings.string(forKey: "sharedPlan") == nil { message += " Attach a shared plan to count this time toward your targets." }
        say(message + " Say confirm focus to start.")
    }

    private func focusShortcut() -> String? {
        let selected = settings.string(forKey: "focusShortcut") ?? ""
        return DeskCommand.allowedShortcut(selected, configured: settings.string(forKey: "approvedShortcuts") ?? "")
    }

    private func confirmFocus(hindi: Bool = false) {
        guard let (project, until) = pendingFocus, until > Date(), focusSession == nil else {
            pendingFocus = nil
            say(hindi ? "पहले बोलो, फोकस शुरू करो।" : "Ask me to start focus first.")
            return
        }
        pendingFocus = nil
        if let shortcut = focusShortcut() {
            guard !runningShortcut else { say("Wait for your current Shortcut to finish."); return }
            requireOwner("run your focus Shortcut and start a focus session") {
                self.startFocus(project, hindi: hindi)
                self.runShortcut(shortcut)
                self.openFocusFolder()
            }
        } else {
            startFocus(project, hindi: hindi)
            openFocusFolder()
        }
    }

    private func openFocusFolder() {
        guard let path = settings.string(forKey: "focusFolder") else { return }
        var isFolder: ObjCBool = false
        if FileManager.default.fileExists(atPath: path, isDirectory: &isFolder), isFolder.boolValue {
            NSWorkspace.shared.open(URL(fileURLWithPath: path, isDirectory: true))
        }
    }

    private func startFocus(_ project: DeskPlan.Project?, hindi: Bool = false) {
        let file = settings.bool(forKey: "privateSyncEnabled") ? accountHost.macFile
            : settings.string(forKey: "sharedPlan").map { URL(fileURLWithPath: $0) }
        focusSession = (UUID().uuidString, project?.title ?? "Focus session", project?.step ?? "Focus work", Date(), file)
        projectLink = project?.link.map { ($0, Date().addingTimeInterval(75)) }
        focusTimer = Timer.scheduledTimer(withTimeInterval: 25 * 60, repeats: false) { [weak self] _ in
            DispatchQueue.main.async { self?.finishFocus() }
        }
        let message = hindi ? "चलो, फोकस शुरू। \(project?.step ?? "टाइमर खत्म होगा तो बता दूँगा।")"
            : "Focus started. \(project?.step ?? "I’ll let you know when the timer ends.")"
        say(message + (projectLink == nil ? "" : hindi ? " लिंक खोलने के लिए बोलो, open project link." : " Say open project link to open its page."))
    }

    private func finishFocus(announce: Bool = true) {
        guard let session = focusSession else { say("There is no focus session running."); return }
        focusTimer?.invalidate()
        focusTimer = nil
        focusSession = nil
        let end = min(Date(), session.start.addingTimeInterval(25 * 60))
        let seconds = max(0, Int(end.timeIntervalSince(session.start)))
        if let file = session.file {
            var queue = focusLogs()
            queue.append(DeskPlan.FocusLog(file: file, id: session.id, title: session.title, step: session.step, start: session.start, end: end))
            saveFocusLogs(queue)
            if announce { flushFocusLogs() }
        }
        guard announce else { return }
        let message = "Focus session ended. \(seconds / 60) minutes and \(seconds % 60) seconds."
        if NSApp.isActive { say(message) } else { setReply(message); if !quietMode { NSSound.beep() } }
    }

    private func focusLogs() -> [DeskPlan.FocusLog] {
        guard let data = settings.data(forKey: "pendingFocusLogs") else { return [] }
        return (try? JSONDecoder().decode([DeskPlan.FocusLog].self, from: data)) ?? []
    }

    private func saveFocusLogs(_ logs: [DeskPlan.FocusLog]) {
        if let data = try? JSONEncoder().encode(logs) { settings.set(data, forKey: "pendingFocusLogs") }
    }

    private func flushFocusLogs(report: Bool = false) {
        guard !flushingFocus else { if report { say("Focus logs are updating.") }; return }
        let logs = focusLogs()
        guard !logs.isEmpty else { if report { say("There are no pending focus logs.") }; return }
        flushingFocus = true
        Task {
            let done = await Task.detached(priority: .utility) {
                logs.compactMap { log -> String? in
                    do { try log.write(); return log.id } catch { return nil }
                }
            }.value
            flushingFocus = false
            let remaining = focusLogs().filter { !done.contains($0.id) }
            saveFocusLogs(remaining)
            let message = remaining.isEmpty ? "Focus time saved to the shared plan." :
                "Some focus time is saved on this Mac. Say retry focus log when the shared file is available."
            if report && active && NSApp.isActive { say(message) }
            else { setReply(message) }
            if remaining.contains(where: { entry in !logs.contains(where: { $0.id == entry.id }) }) { flushFocusLogs() }
        }
    }

    private func resumeProject(_ name: String) {
        guard let project = sharedPlan()?.project(named: name) else {
            say("Use the exact title in your attached plan.")
            return
        }
        if let link = project.link { projectLink = (link, Date().addingTimeInterval(60)) }
        say("\(project.title). \(project.step)" + (projectLink == nil ? "" : " Say open project link to open its page."))
    }

    private func handle(_ command: DeskCommand, hindi: Bool = false) {
        switch command {
        case .stop:
            stop("Microphone off")
            if settings.bool(forKey: "localWakeEnabled") && !hindi {
                setReply("Conversation ended. Say Jeevan when you need me again.")
            } else {
                setReply(hindi ? "ठीक है, माइक बंद कर दिया।" : "Listening stopped.")
            }
        case .ready: say("Hmm?")
        case .quickControls: showQuickControls()
        case .quietMode(let enabled): setQuietMode(enabled)
        case .scroll(let up, let inJeevan): scrollPage(up: up, inJeevan: inJeevan)
        case .help: say("Try start my day, start focus, continue my portfolio, review my progress, or open Calendar.")
        case .time: say(DateFormatter.localizedString(from: Date(), dateStyle: .none, timeStyle: .short))
        case .date: say(DateFormatter.localizedString(from: Date(), dateStyle: .full, timeStyle: .none))
        case .morning: showSchedule(week: false, morning: true)
        case .today: showSchedule(week: false, hindi: hindi)
        case .week: showSchedule(week: true, hindi: hindi)
        case .planBeforeEvent: planBeforeEvent()
        case .sharedPlan: readSharedPlan(progress: false)
        case .progress: readSharedPlan(progress: true)
        case .workload:
            let plan = workload()
            if let next = plan.ready.first {
                say("Start with \(next.title). \(next.step). You have \(plan.ready.count) ready tasks and \(plan.review.count) items to review. Say start my next task for a timer.")
            } else {
                say("No tasks are ready. Dictate a plan or review considering opportunities in Workload manager.")
            }
        case .nextTask: prepareNextTask()
        case .dictatePlan:
            capturingPlan = true
            say("Tell me what to add to your plan. I’ll read it back before saving.")
        case .savePlan(let share): saveVoicePlan(share: share)
        case .saveReminder:
            guard pendingCalendarEvent?.isReminder == true else { say("There’s no reminder waiting to be saved."); return }
            saveCalendarEvent()
        case .saveCalendarEvent: saveCalendarEvent()
        case .reviewPlan:
            guard let draft = voicePlanDraft else { say("Say update my plan to start a draft."); return }
            stop("Microphone off")
            showWorkList(draft: draft, hindi: false, plan: true)
        case .playDhun(let song):
            guard let url = DeskCommand.dhunPlaybackURL(song: song) else {
                say("Say the song title and optionally the artist."); return
            }
            guard let dhun = NSWorkspace.shared.urlForApplication(withBundleIdentifier: "io.github.jaitak2121spec.dhun.desktop") else {
                say("Install Dhun on this Mac to play a song."); return
            }
            stop("Microphone off · opening Dhun")
            setReply("Sent “\(song)” to Dhun.")
            NSWorkspace.shared.open([url], withApplicationAt: dhun, configuration: .init()) { _, error in
                if error != nil { DispatchQueue.main.async { self.setReply("Couldn’t open Dhun. Check that it’s installed.") } }
            }
        case .screenPlan:
            screenCaptureAfterReply = true
            say("Select the part of your screen you want me to read.")
        case .readLinkedInPost: readLinkedInPost()
        case .linkedInSaved: openLinkedInSaved()
        case .bookHackathonPrep:
            guard let proposedHackathonPrep, proposedHackathonPrep.expires > Date() else {
                say("There’s no current prep slot to book. Ask me to plan around the hackathon first.")
                return
            }
            self.proposedHackathonPrep = nil
            presentCalendarDraft(proposedHackathonPrep.draft)
        case .voiceControl:
            stop("Microphone off · opening Accessibility")
            setReply("In Accessibility, open Voice Control to click, scroll, and dictate by voice.")
            if let url = URL(string: "x-apple.systempreferences:com.apple.preference.universalaccess") {
                NSWorkspace.shared.open(url)
            }
        case .focus(let hackathon): prepareFocus(hackathon: hackathon, hindi: hindi)
        case .confirmFocus: confirmFocus(hindi: hindi)
        case .finishFocus: finishFocus()
        case .retryLog: flushFocusLogs(report: true)
        case .resume(let name): resumeProject(name)
        case .openProject:
            guard let (url, until) = projectLink, until > Date() else { say("Ask me to continue a saved project first."); return }
            stop("Microphone off · opening project")
            NSWorkspace.shared.open(url)
        case .openApp(let name):
            guard let url = AppNavigation.application(named: name) else {
                say("I couldn’t find one installed app with that name. Try saying its full name."); return
            }
            stop("Microphone off · opening app")
            setReply("Opening " + name)
            NSWorkspace.shared.openApplication(at: url, configuration: .init()) { [weak self] _, error in
                if error != nil { DispatchQueue.main.async { self?.setReply("The app could not be opened.") } }
            }
        case .folder(let folder):
            let home = FileManager.default.homeDirectoryForCurrentUser
            let url = folder == "home" ? home : home.appendingPathComponent(folder.capitalized, isDirectory: true)
            stop("Microphone off · opening Finder")
            setReply("Opening " + folder)
            NSWorkspace.shared.open(url)
        case .web(let query): askGemini(query, web: true)
        case .browserSearch(let query): openWebSearch(query)
        case .remember(let text):
            withVoiceNotes(adding: text) { result in
                if !result.saved { self.say(hindi ? "नोट सेव नहीं हो पाया।" : "I couldn’t save your note.") }
                else if !result.synced { self.say(hindi ? "नोट इस मैक पर सेव है। सिंक फिर से कोशिश करेगा।"
                    : "Saved on this Mac. Sync will retry when you open Voice notes.") }
                else { self.say(hindi ? "ठीक है, नोट सेव कर दिया।" : "Saved your voice note.") }
            }
        case .notes: speakVoiceNotes(query: "", hindi: hindi)
        case .readNotes(let query): speakVoiceNotes(query: query, hindi: hindi)
        case .findNotes(let query): showVoiceNotes(query: query)
        case .timer(let seconds):
            timers.removeAll { !$0.isValid }
            guard timers.count < 8 else { say("There are already eight timers running."); return }
            timers.append(Timer.scheduledTimer(withTimeInterval: TimeInterval(seconds), repeats: false) { [weak self] _ in
                DispatchQueue.main.async {
                    self?.setReply("Timer finished.")
                    if NSApp.isActive { self?.say("Timer finished.") } else if self?.quietMode == false { NSSound.beep() }
                }
            })
            say(seconds % 60 == 0 ? "Timer set for \(seconds / 60) minutes." : "Timer set for \(seconds) seconds.")
        case .shortcut(let name):
            guard !runningShortcut, let approved = DeskCommand.allowedShortcut(name, configured: settings.string(forKey: "approvedShortcuts") ?? "") else {
                say("That shortcut is not approved or another shortcut is running. Review your allowed list in Voice setup."); return
            }
            pending = (approved, Date().addingTimeInterval(40))
            say("Run \(approved)? Say confirm shortcut or cancel.")
        case .confirmShortcut:
            guard let request = pending, request.1 > Date(), !runningShortcut else { pending = nil; say("There’s no shortcut waiting for confirmation."); return }
            pending = nil
            requireOwner("allow the approved Shortcut to run") { self.runShortcut(request.0) }
        case .cancel: pending = nil; voicePlanDraft = nil; pendingCalendarEvent = nil; say("Cancelled.")
        case .unknown: say("I didn’t recognize that command. Say help for the list.")
        }
    }

    private func runShortcut(_ name: String) {
        let process = Process()
        process.executableURL = URL(fileURLWithPath: "/usr/bin/shortcuts")
        process.arguments = ["run", name]
        process.standardOutput = FileHandle.nullDevice
        process.standardError = FileHandle.nullDevice
        process.terminationHandler = { [weak self] command in
            DispatchQueue.main.async {
                self?.runningShortcut = false
                self?.setReply(command.terminationStatus == 0 ? "Shortcut finished." : "Shortcut returned an error.")
            }
        }
        do {
            try process.run()
            runningShortcut = true
            say("Running \(name).")
        } catch { say("I couldn’t start that shortcut.") }
    }

    @objc private func openVoiceNotes() {
        showVoiceNotes(query: "")
    }

    private func showVoiceNotes(query: String) {
        stop("Microphone off")
        withVoiceNotes { result in self.showVoiceNotesPanel(query: query, result: result) }
    }

    private func showVoiceNotesPanel(query: String, result: VoiceNotes.Result) {
        let alert = NSAlert()
        alert.messageText = "Voice notes"
        let linked = settings.string(forKey: "voiceNotesFolder") != nil
        if linked && !result.synced { alert.informativeText = "Sync is unavailable. Showing saved and cached notes." }
        alert.addButton(withTitle: "Close")
        alert.addButton(withTitle: linked ? "Change sync folder" : "Link sync folder")
        if linked { alert.addButton(withTitle: "Disconnect sync") }
        let search = NSSearchField(frame: NSRect(x: 0, y: 234, width: 410, height: 24))
        search.placeholderString = "Search voice notes"
        search.setAccessibilityLabel("Search voice notes")
        search.stringValue = query
        let scroll = NSScrollView(frame: NSRect(x: 0, y: 0, width: 410, height: 224))
        scroll.borderType = .bezelBorder
        scroll.hasVerticalScroller = true
        let results = NSTextView(frame: scroll.contentView.bounds)
        results.isEditable = false
        results.isSelectable = true
        results.font = .systemFont(ofSize: 15)
        results.textContainerInset = NSSize(width: 8, height: 10)
        results.isVerticallyResizable = true
        results.autoresizingMask = [.width]
        results.minSize = NSSize(width: 0, height: scroll.contentView.bounds.height)
        results.textContainer?.widthTracksTextView = true
        results.setAccessibilityLabel("Matching voice notes")
        scroll.documentView = results
        let body = NSView(frame: NSRect(x: 0, y: 0, width: 410, height: 258))
        body.addSubview(search)
        body.addSubview(scroll)
        alert.accessoryView = body
        let notes = result.notes
        func update() {
            let matches = notes.filter { DeskCommand.noteMatches($0, query: search.stringValue) }
            results.string = notes.isEmpty ? "Say “Remember this” followed by a note to save it here."
                : matches.isEmpty ? "No matching voice notes." : matches.joined(separator: "\n\n")
            results.scrollRangeToVisible(NSRange(location: 0, length: 0))
        }
        update()
        let observer = NotificationCenter.default.addObserver(forName: NSControl.textDidChangeNotification,
                                                               object: search, queue: .main) { _ in
            MainActor.assumeIsolated { update() }
        }
        defer { NotificationCenter.default.removeObserver(observer) }
        alert.window.initialFirstResponder = search
        let choice = alert.runModal()
        if choice == .alertSecondButtonReturn { linkVoiceNotesFolder() }
        if choice == .alertThirdButtonReturn && linked {
            settings.removeObject(forKey: "voiceNotesFolder")
            setReply("Voice note sync disconnected.")
        }
    }

    private func linkVoiceNotesFolder() {
        let panel = NSOpenPanel()
        panel.canChooseDirectories = true
        panel.canChooseFiles = false
        panel.message = "Choose the same private folder you linked on Android. Voice note text is saved in that folder."
        guard panel.runModal() == .OK, let url = panel.url else { return }
        settings.set(url.path, forKey: "voiceNotesFolder")
        withVoiceNotes { result in
            self.setReply(result.synced ? "Voice notes folder synced." : "Couldn’t sync voice notes. Check the folder connection.")
        }
    }

    private func withVoiceNotes(adding text: String? = nil, then: @escaping (VoiceNotes.Result) -> Void) {
        let request = UUID()
        noteRequest = request
        let folder = settings.string(forKey: "voiceNotesFolder").map { URL(fileURLWithPath: $0, isDirectory: true) }
        let device = settings.string(forKey: "voiceNotesDevice") ?? UUID().uuidString.lowercased()
        settings.set(device, forKey: "voiceNotesDevice")
        let detail = text == nil ? "Checking voice notes" : "Saving voice note"
        setPhase(.thinking, detail)
        setReply(detail + "…")
        Task {
            let result = await VoiceNotes.update(folder: folder, device: device, adding: text)
            guard noteRequest == request else { return }
            noteRequest = nil
            if !active { setPhase(.standby, "Microphone off") }
            then(result)
        }
    }

    private func speakVoiceNotes(query: String, hindi: Bool) {
        withVoiceNotes { result in
            let matches = result.notes.filter { DeskCommand.noteMatches($0, query: query) }
            let preview = matches.prefix(2).map { String($0.prefix(500)) }.joined(separator: "। ")
            let message = preview.isEmpty ? (hindi ? "कोई मिलता हुआ नोट नहीं मिला।" : "I couldn’t find a matching note.") : preview
            let offline = result.synced ? "" : (hindi ? "सिंक उपलब्ध नहीं है। " : "Sync is unavailable. ")
            self.say(offline + message)
        }
    }
}

@main
enum DeskAssistantApp {
    @MainActor static func main() {
        signal(SIGPIPE, SIG_IGN)
        if CommandLine.arguments.contains("--self-test") {
            precondition(DeskCommand.parse("Hey, bro, आज क्या करना है भाई?") == .today)
            precondition(DeskCommand.parse("Hey G One, update my plan") == .dictatePlan)
            precondition(DeskCommand.planDraft("Hey G One, update my plan: draft a demo, then apply") == "draft a demo\napply")
            precondition(DeskCommand.parse("Save plan") == .savePlan(share: false))
            precondition(DeskCommand.parse("Save and share plan") == .savePlan(share: true))
            precondition(DeskCommand.parse("Review plan") == .reviewPlan)
            precondition(DeskCommand.parse("Cancel plan") == .cancel)
            precondition(DeskCommand.parse("Jeevan") == .ready)
            precondition(DeskCommand.parse("Hey Jeevan, plan my week") == .week)
            precondition(WakeListener.matches("Hey, G One"))
            precondition(WakeListener.matches("Jeevan"))
            precondition(WakeListener.matches("जीवन"))
            precondition(WakeListener.matches("Hey Jeevan."))
            precondition(WakeListener.matches("Hey G1"))
            precondition(WakeListener.matches("हे जीवन"))
            precondition(!WakeListener.matches("Hey, good one"))
            precondition(!WakeListener.matches("Jeevan works tomorrow"))
            precondition(DeskCommand.parse("Goodbye.") == .stop)
            precondition(DeskCommand.parse("Go to sleep.") == .stop)
            precondition(DeskCommand.parse("Could you look up COSMOTHON eligibility") == .web("COSMOTHON eligibility"))
            precondition(DeskCommand.parse("Update my plan to research COSMOTHON") == .unknown)
            precondition(DeskCommand.planDraft("Update my plan to research COSMOTHON") == "to research COSMOTHON")
            precondition(DeskCommand.parse("Look up my notes about COSMOTHON") == .findNotes("COSMOTHON"))
            precondition(DeskCommand.parse("Look up my schedule") == .week)
            precondition(GeminiAdvice.brainstorming("Help me brainstorm a demo"))
            precondition(!GeminiAdvice.brainstorming("Remember this: brainstorm a demo"))
            let searchFixture = Data(#"{"candidates":[{"content":{"parts":[{"text":"Results"}]},"groundingMetadata":{"groundingChunks":[{"web":{"uri":"https://example.org/event","title":"Organizer"}},{"web":{"uri":"file:///private","title":"Invalid"}}],"searchEntryPoint":{"renderedContent":"<div>Search suggestions</div>"}}}]}"#.utf8)
            let searchAnswer = try! GeminiAdvice.decodeSearch(searchFixture)
            precondition(searchAnswer.answer == "Results" && searchAnswer.sources.count == 1 && !searchAnswer.suggestions.isEmpty)
            precondition(GeminiAdvice.question(in: "Jeevan, ask Gemini: Help with my plan") == "Help with my plan")
            precondition(GeminiAdvice.question(in: "What can I ask Gemini?") == nil)
            let geminiFixture = Data(#"{"candidates":[{"content":{"parts":[{"thought":true,"text":"internal"},{"text":"Which event?"}]}}]}"#.utf8)
            precondition((try? GeminiAdvice.decode(geminiFixture)) == "Which event?")
            precondition(VoiceIntent.route("saveEvent", detail: "", context: .none) == .clarify)
            precondition(VoiceIntent.route("saveEvent", detail: "", context: .calendarConfirmation) == .command(.saveCalendarEvent))
            precondition(VoiceIntent.CalendarDraft.parse(title: "Practice", localStart: "2099-02-30 14:30", minutes: 30) == nil)
            precondition(VoiceIntent.CalendarDraft.parse(title: "Practice", localStart: "2099-02-28 14:30", minutes: 30) != nil)
            precondition(VoiceIntent.route("savePlan", detail: "", context: .none) == .clarify)
            precondition(VoiceIntent.route("savePlan", detail: "", context: .planDraft) == .command(.savePlan(share: false)))
            precondition(VoiceIntent.route("confirmShortcut", detail: "", context: .focusConfirmation) == .clarify)
            precondition(VoiceIntent.route("music", detail: "https://example.com", context: .none) == .clarify)
            precondition(VoiceIntent.route("plan", detail: "Draft the demo\nSend the application", context: .none) ==
                .draft("Draft the demo\nSend the application"))
            precondition(DeskCommand.playDhun("Kesariya").availableToGuest)
            precondition(!DeskCommand.savePlan(share: true).availableToGuest)
            precondition(!DeskCommand.shortcut("Focus").availableToGuest)
            precondition(DeskCommand.parse("Hey G One, play Kesariya by Arijit Singh on Dhun.") == .playDhun("Kesariya by Arijit Singh"))
            precondition(DeskCommand.dhunPlaybackURL(song: "A+B & बारिश")?.absoluteString.contains("A%2BB%20%26") == true)
            precondition(DeskCommand.dhunPlaybackURL(song: "https://example.com") == nil)
            precondition(DeskCommand.casualHindi("अच्छा, week ka plan batao") == .week)
            precondition(DeskCommand.casualHindi("हाँ, फोकस शुरू करो।") == .confirmFocus)
            precondition(DeskCommand.casualHindi("हाँ") == nil)
            precondition(DeskCommand.taskDraft("Aaj mujhe report bhejni hai aur bag pack karna hai, yeh list mein daal do.")
                         == "report bhejni hai\nbag pack karna hai")
            let updateJSON = """
                {"tag_name":"v0.10.0","draft":false,"prerelease":false,"assets":[
                {"name":"Opportunity-Desk-Mac.zip","state":"uploaded",
                "browser_download_url":"https://github.com/jaitak2121-spec/opportunity-desk/releases/download/v0.10.0/Opportunity-Desk-Mac.zip"}]}
                """
            func update(_ json: String, installed: String = "0.9.0") -> AppUpdate? {
                try! AppUpdate.parse(Data(json.utf8), installed: installed)
            }
            precondition(update(updateJSON)?.version == "0.10.0")
            precondition(update(updateJSON, installed: "0.10.0") == nil)
            precondition(update(updateJSON, installed: "0.11.0") == nil)
            precondition(update(updateJSON.replacingOccurrences(of: "prerelease\":false", with: "prerelease\":true")) == nil)
            precondition(update(updateJSON.replacingOccurrences(of: "github.com", with: "example.com")) == nil)
            precondition(update(updateJSON.replacingOccurrences(of: "Opportunity-Desk-Mac.zip", with: "other.zip")) == nil)
            precondition(DeskCommand.parse("Hey, bro, open Safari") == .openApp("safari"))
            precondition(DeskCommand.parse("Hey G One, open Safari") == .openApp("safari"))
            precondition(DeskCommand.parse("Hey Gee One, plan my day") == .today)
            precondition(DeskCommand.parse("Hey, bro, plan my day") == .today)
            let reminderZone = TimeZone(identifier: "Asia/Kolkata")!
            let reminderNow = ISO8601DateFormatter().date(from: "2026-12-07T12:00:00+05:30")!
            let reminderTime = ISO8601DateFormatter().date(from: "2026-12-08T18:00:00+05:30")!
            let study = VoiceIntent.workBeforeEvent("Find me 45 minutes to study before 6 PM tomorrow",
                                                   now: reminderNow, zone: reminderZone)
            precondition(study?.title == "study" && study?.minutes == 45 && study?.deadline == reminderTime)
            let expectedReminder = VoiceIntent.calendarEvent(.init(title: "practice my demo", start: reminderTime,
                minutes: 1, isReminder: true))
            precondition(VoiceIntent.reminder("Remind me to practice my demo tomorrow at 6 p.m.", now: reminderNow, zone: reminderZone) == expectedReminder)
            precondition(VoiceIntent.reminder("Hey Jeevan, remind me tomorrow at 6 PM to practice my demo", now: reminderNow, zone: reminderZone) == expectedReminder)
            precondition(VoiceIntent.reminder("Remind me to practice my demo tomorrow", now: reminderNow, zone: reminderZone) == .reminderDetailsNeeded)
            precondition(VoiceIntent.reminder("Remind me today at 9 AM to practice", now: reminderNow, zone: reminderZone) == .reminderDetailsNeeded)
            precondition(VoiceIntent.reminder("Don't remind me tomorrow at 6 PM", now: reminderNow, zone: reminderZone) == nil)
            precondition(DeskCommand.parse("Save the reminder") == .saveReminder)
            precondition(DeskCommand.parse("Open quick controls") == .quickControls)
            precondition(DeskCommand.parse("Turn on quiet mode") == .quietMode(true))
            precondition(DeskCommand.parse("Speak again") == .quietMode(false))
            precondition(DeskCommand.parse("Scroll down") == .scroll(up: false, inJeevan: false))
            precondition(DeskCommand.parse("Scroll up in Jeevan") == .scroll(up: true, inJeevan: true))
            precondition(DeskCommand.parse("Plan my week") == .week)
            precondition(DeskCommand.parse("Hey bro, start my day") == .morning)
            precondition(DeskCommand.parse("Start hackathon mode") == .focus(true))
            precondition(DeskCommand.parse("Continue my portfolio") == .resume("portfolio"))
            precondition(DeskCommand.parse("Confirm focus") == .confirmFocus)
            precondition(OwnerVoice.matches([0.8, 0.2], profile: [[1, 0], [0.9, 0.1], [1, 0.1]]))
            precondition(!OwnerVoice.matches([0, 1], profile: [[1, 0], [0.9, 0.1], [1, 0.1]]))
            precondition(DeskCommand.parse("Review my progress") == .progress)
            precondition(DeskCommand.parse("Show my prep plan") == .sharedPlan)
            let calendar = Calendar(identifier: .gregorian)
            let start = calendar.date(from: DateComponents(year: 2026, month: 11, day: 29, hour: 9))!
            let end = start.addingTimeInterval(30 * 60)
            let busy = [DateInterval(start: start, end: end)]
            let event = start.addingTimeInterval(75 * 60)
            precondition(DeskCommand.focusStart(now: start, day: start, busy: busy, calendar: calendar,
                                                minutes: 45, before: event) == end)
            precondition(DeskCommand.focusStart(now: start, day: start, busy: busy, calendar: calendar,
                                                minutes: 60, before: event) == nil)
            precondition(DeskCommand.focusStart(now: start, day: start, busy: busy, calendar: calendar) == end)
            precondition(DeskCommand.focusStart(now: start.addingTimeInterval(12 * 3600), day: start, busy: [], calendar: calendar) == nil)
            var utc = Calendar(identifier: .gregorian)
            utc.timeZone = TimeZone(secondsFromGMT: 0)!
            let when = utc.date(from: DateComponents(year: 2026, month: 11, day: 30, hour: 12))!
            let stamp = Int64(when.timeIntervalSince1970 * 1000)
            let json = """
            {"format":"opportunity-desk","version":1,
            "goals":[{"title":"Portfolio","week":"Draft an outline","resumeStep":"Write the problem statement",
              "resumeLink":"https://example.com/portfolio"}],
            "workLists":{"android":"Apply for internships"},
            "targets":[{"id":"day-2026-11-30","date":"2026-11-30","zone":"UTC","minutes":30}],
            "sessions":[{"endedAt":\(stamp),"seconds":900,"completed":true}]}
            """
            let plan = try! JSONDecoder().decode(DeskPlan.self, from: Data(json.utf8))
            precondition(plan.nextAction(now: when, calendar: utc) == "Weekly goal: Draft an outline.")
            precondition(plan.progress(now: when, calendar: utc, weekly: false).contains("50 percent"))
            precondition(plan.project(named: "portfolio")?.step == "Write the problem statement")
            precondition(plan.project(named: "portfolio")?.link?.host == "example.com")
            precondition(DeskCommand.parse("Set a timer for five minutes") == .timer(300))
            precondition(DeskCommand.parse("Don't set a timer for five minutes") == .unknown)
            precondition(DeskCommand.parse("Remember this: prep for Friday") == .remember("prep for Friday"))
            precondition(DeskCommand.parse("Hey, bro, note kar lo: DevFest demo on Friday") == .remember("DevFest demo on Friday"))
            precondition(DeskCommand.parse("Search my notes for DevFest registration?") == .findNotes("DevFest registration"))
            precondition(DeskCommand.parse("नोट ढूँढो: पंजीकरण।") == .findNotes("पंजीकरण"))
            precondition(DeskCommand.parse("Hey, bro, read my notes about DevFest") == .readNotes("DevFest"))
            precondition(DeskCommand.parse("Note padho DevFest") == .readNotes("DevFest"))
            precondition(DeskCommand.parse("मेरे नोट दिखाओ।") == .findNotes(""))
            precondition(DeskCommand.parse("Search for DevFest") == .web("DevFest"))
            precondition(DeskCommand.noteMatches("DevFest: confirm registration", query: "REGISTRATION devfest"))
            precondition(!DeskCommand.noteMatches("DevFest: write the pitch", query: "devfest registration"))
            precondition(DeskCommand.parse("Run shortcut Focus Mode") == .shortcut("Focus Mode"))
            precondition(DeskCommand.allowedShortcut("focus mode", configured: "Focus Mode, Open Work") == "Focus Mode")
            precondition(DeskCommand.allowedShortcut("delete all", configured: "Focus Mode") == nil)
            precondition(DeskCommand.parse("open a shell and execute anything") != .confirmShortcut)
            precondition(DeskCommand.isVoiceURL(URL(string: "opportunitydesk-mac://listen")!))
            precondition(!DeskCommand.isVoiceURL(URL(string: "opportunitydesk-mac://listen?run=anything")!))
            precondition(DeskCommand.parse("Hey, bro, manage my work") == .workload)
            precondition(DeskCommand.parse("Plan this.") == .dictatePlan)
            precondition(DeskCommand.parse("Plan from screen") == .screenPlan)
            precondition(DeskCommand.parse("Could you read my screen?") == .screenPlan)
            precondition(DeskCommand.parse("Could you see what's on my screen?") == .screenPlan)
            precondition(DeskCommand.parse("Read this LinkedIn post and fit it into my schedule") == .readLinkedInPost)
            precondition(DeskCommand.parse("Read this post and tell me when I can prepare") == .readLinkedInPost)
            precondition(DeskCommand.parse("Don’t read this LinkedIn post") != .readLinkedInPost)
            precondition(WakeListener.interruptMatches("Wait."))
            precondition(WakeListener.interruptMatches("Jeevan"))
            precondition(!WakeListener.interruptMatches("I can wait a moment"))
            precondition(ScreenPlan.isBrowser("com.google.Chrome") && !ScreenPlan.isBrowser("com.apple.mail"))
            precondition(DeskCommand.parse("Could you see my last saved post on LinkedIn and adjust for that hackathon?") == .linkedInSaved)
            precondition(DeskCommand.parse("Book the prep slot") == .bookHackathonPrep)
            precondition(VoiceIntent.needsHackathonContext("I’m planning to take part in a hackathon. Would you adjust my plan?"))
            precondition(VoiceIntent.confirmedHackathonYear("It’s in 2026.".replacingOccurrences(of: "’", with: "'")) == 2026)
            precondition(VoiceIntent.confirmedHackathonYear("not 2026") == nil)
            precondition(DeskCommand.parse("Open voice control settings") == .voiceControl)
            precondition(DeskCommand.planDraft("Plan this: build a demo, then apply for internships. Then make one contribution.")
                == "build a demo\napply for internships\nmake one contribution")
            let workloadFixture = """
            {"format":"opportunity-desk","version":1,
            "opportunities":[
                {"title":"Future internship","state":"Committed","deadline":"2026-12-07","deadlineZone":"UTC"},
                {"title":"Timeboxed contribution","state":"Committed","deadline":"2026-11-30","deadlineTime":"14:00","deadlineZone":"UTC"},
                {"title":"Old application","state":"Committed","deadline":"2026-11-29","deadlineZone":"UTC"},
                {"title":"Hackathon","state":"Considering"}],
            "goals":[{"title":"Portfolio","week":"Publish a case study"}]}
            """
            let workload = try! JSONDecoder().decode(DeskPlan.self, from: Data(workloadFixture.utf8))
                .workload(now: when, calendar: utc)
            precondition(workload.ready.map(\.title) == ["Timeboxed contribution", "Future internship", "Portfolio"])
            precondition(workload.review == ["Old application · check cutoff", "Hackathon · considering"])
            do {
                let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
                let file = directory.appendingPathComponent("plan.json")
                try! FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
                defer { try? FileManager.default.removeItem(at: directory) }
                try! Data(json.utf8).write(to: file)
                let log = DeskPlan.FocusLog(file: file, id: "smoke-focus", title: "Portfolio",
                                            step: "Write the problem statement", start: when, end: when.addingTimeInterval(600))
                try! log.write()
                try! log.write()
                try! DeskPlan.publishWorkList("Prepare a startup demo", to: file)
                let updated = try! DeskPlan.read(file)
                precondition(updated.sessions?.count == 2)
                precondition(updated.workLists == ["android": "Apply for internships", "mac": "Prepare a startup demo"])
                precondition(updated.progress(now: when, calendar: utc, weekly: false).contains("83 percent"))
                let notesFolder = directory.appendingPathComponent("shared", isDirectory: true)
                try! FileManager.default.createDirectory(at: notesFolder, withIntermediateDirectories: true)
                let phoneFile = notesFolder.appendingPathComponent("opportunity-desk-notes-00000000-0000-0000-0000-000000000001.json")
                let device = "00000000-0000-0000-0000-000000000002"
                let local = directory.appendingPathComponent("voice-notes.json")
                try! Data(#"["A legacy Mac note"]"#.utf8).write(to: local)
                let fixture = #"[{"id":"00000000-0000-0000-0000-000000000003","text":"DevFest is Friday","updatedAt":42}]"#
                try! Data(fixture.utf8).write(to: phoneFile)
                let result = VoiceNotes.load(directory: directory, folder: notesFolder, device: device, adding: "New Mac note")
                precondition(result.saved && result.synced && result.notes == ["New Mac note", "DevFest is Friday", "A legacy Mac note"])
                let macFile = notesFolder.appendingPathComponent("opportunity-desk-notes-" + device + ".json")
                precondition(try! JSONDecoder().decode([VoiceNote].self, from: Data(contentsOf: macFile)).count == 2)
                precondition(try! String(contentsOf: phoneFile, encoding: .utf8) == fixture)
                let tombstone = #"[{"id":"00000000-0000-0000-0000-000000000003","text":"","updatedAt":43,"deleted":true}]"#
                try! Data(tombstone.utf8).write(to: phoneFile)
                let afterDelete = VoiceNotes.load(directory: directory, folder: notesFolder, device: device, adding: nil)
                precondition(afterDelete.synced && afterDelete.notes == ["New Mac note", "A legacy Mac note"])
            }
            print("Mac commands, voice matching, and shared focus log checks passed.")
            return
        }
        let app = NSApplication.shared
        let delegate = DeskAssistant()
        if let check = CommandLine.arguments.firstIndex(of: "--self-test-window") {
            let snapshot = CommandLine.arguments.dropFirst(check + 1).first
            let state = CommandLine.arguments.dropFirst(check + 2).first.flatMap(AssistantPhase.init(rawValue:)) ?? .standby
            precondition(delegate.verifyWindow(snapshot: snapshot, phase: state))
            print("Mac assistant window built with microphone off.")
            return
        }
        app.delegate = delegate
        app.setActivationPolicy(.regular)
        app.run()
        withExtendedLifetime(delegate) {}
    }
}
