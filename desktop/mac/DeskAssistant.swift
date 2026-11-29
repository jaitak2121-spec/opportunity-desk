import AppKit
import AVFoundation
import EventKit
import Speech
import UniformTypeIdentifiers

final class DeskWindow: NSWindow {
    override var canBecomeKey: Bool { true }
}

@MainActor
final class DeskAssistant: NSObject, NSApplicationDelegate, NSWindowDelegate, AVSpeechSynthesizerDelegate {
    private let settings = UserDefaults.standard
    private let audio = AVAudioEngine()
    private let speaker = AVSpeechSynthesizer()
    private let events = EKEventStore()
    private var recognizer: SFSpeechRecognizer?
    private var request: SFSpeechAudioBufferRecognitionRequest?
    private var turnID: UUID?
    private var task: SFSpeechRecognitionTask?
    private var installedTap = false
    private var timeout: Timer?
    private var silence: Timer?
    private var wake: DispatchWorkItem?
    private var active = false
    private var requestingPermission = false
    private var calendarRequest: UUID?
    private var voiceTest = false
    private var transcript = ""
    private var pending: (String, Date)?
    private var runningShortcut = false
    private var timers: [Timer] = []
    private var window: NSWindow?
    private let status = NSTextField(labelWithString: "Microphone off")
    private let heard = NSTextField(wrappingLabelWithString: "")
    private let reply = NSTextField(wrappingLabelWithString: "Plan your day, remember a note, or set a timer.")
    private lazy var listen = NSButton(title: "Start listening", target: self, action: #selector(toggleListening))

    func applicationDidFinishLaunching(_ notification: Notification) {
        speaker.delegate = self
        buildWindow()
        showWindow()
        if !settings.bool(forKey: "voiceSetupSeen") {
            settings.set(true, forKey: "voiceSetupSeen")
            showSetup()
        }
    }

    func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows: Bool) -> Bool {
        showWindow()
        return true
    }

    func application(_ application: NSApplication, open urls: [URL]) {
        guard urls.contains(where: DeskCommand.isVoiceURL) else { return }
        showWindow()
        guard settings.bool(forKey: "vocalShortcutAllowed") else {
            setReply("Enable the Hey, bro shortcut in Voice setup, then try again.")
            return
        }
        startListening()
    }

    func applicationDidResignActive(_ notification: Notification) {
        if !requestingPermission { stop("Microphone off · window inactive") }
    }

    func windowWillClose(_ notification: Notification) { stop("Microphone off") }
    func windowDidMiniaturize(_ notification: Notification) { stop("Microphone off · window minimized") }
    func applicationDidHide(_ notification: Notification) { stop("Microphone off · app hidden") }

    func verifyWindow() -> Bool {
        buildWindow()
        return window?.title == "Desk Assistant" && listen.title == "Start listening"
    }

    private func buildWindow() {
        guard window == nil else { return }
        let frame = NSRect(x: 0, y: 0, width: 570, height: 400)
        let window = DeskWindow(contentRect: frame, styleMask: [.titled, .closable, .miniaturizable, .resizable], backing: .buffered, defer: false)
        window.title = "Desk Assistant"
        window.minSize = NSSize(width: 530, height: 360)
        window.isReleasedWhenClosed = false
        window.delegate = self
        let root = NSView(frame: frame)
        let title = NSTextField(labelWithString: "Desk Assistant")
        title.font = .systemFont(ofSize: 28, weight: .bold)
        status.textColor = .systemTeal
        status.font = .systemFont(ofSize: 16, weight: .semibold)
        heard.textColor = .secondaryLabelColor
        reply.font = .systemFont(ofSize: 17)
        reply.maximumNumberOfLines = 7
        let setup = NSButton(title: "Voice setup", target: self, action: #selector(showSetup))
        let help = NSButton(title: "Commands", target: self, action: #selector(showHelp))
        let plan = NSButton(title: "Plan my day", target: self, action: #selector(showToday))
        let attach = NSButton(title: "Attach plan", target: self, action: #selector(attachPlan))
        let buttons = NSStackView(views: [listen, plan, attach, setup, help])
        buttons.spacing = 10
        let stack = NSStackView(views: [title, status, buttons, heard, reply])
        stack.orientation = .vertical
        stack.alignment = .leading
        stack.spacing = 18
        stack.translatesAutoresizingMaskIntoConstraints = false
        root.addSubview(stack)
        NSLayoutConstraint.activate([
            stack.topAnchor.constraint(equalTo: root.topAnchor, constant: 28),
            stack.leadingAnchor.constraint(equalTo: root.leadingAnchor, constant: 28),
            stack.trailingAnchor.constraint(equalTo: root.trailingAnchor, constant: -28),
            heard.widthAnchor.constraint(lessThanOrEqualTo: stack.widthAnchor),
            reply.widthAnchor.constraint(lessThanOrEqualTo: stack.widthAnchor)
        ])
        window.contentView = root
        window.center()
        self.window = window
    }

    private func showWindow() {
        buildWindow()
        window?.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
    }

    @objc private func toggleListening() {
        if active { stop("Microphone off") } else { startListening() }
    }

    @objc private func showHelp() {
        setReply("Try “Plan my day”, “Plan my week”, “Show my prep plan”, “Review my progress”, “Open Calendar”, or “Set a timer for five minutes”. Say “Stop listening” to end.")
    }

    @objc private func attachPlan() {
        stop("Microphone off")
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

    private func sharedPlan() -> DeskPlan? {
        guard let path = settings.string(forKey: "sharedPlan") else { return nil }
        return try? DeskPlan.read(URL(fileURLWithPath: path))
    }

    private func readSharedPlan(progress: Bool) {
        guard let plan = sharedPlan() else {
            say("Attach a readable Opportunity Desk handoff to use your shared plan.")
            return
        }
        let now = Date()
        if progress {
            let today = plan.progress(now: now, calendar: .current, weekly: false)
            let week = plan.progress(now: now, calendar: .current, weekly: true)
            say(today + "\n" + week)
        } else {
            say(plan.nextAction(now: now, calendar: .current) ?? "Your shared plan has no upcoming prep blocks, dates, or weekly actions.")
        }
    }

    @objc private func showToday() {
        guard !requestingPermission else { return }
        stop("Microphone off")
        showSchedule(week: false)
    }

    private func showSchedule(week: Bool) {
        guard !requestingPermission else { return }
        setReply("Checking Calendar…")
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
            if allowed { message = scheduleSummary(week: week) }
            else {
                let plan = sharedPlan()?.nextAction(now: Date(), calendar: .current)
                message = "Allow Desk Assistant to access Calendars in System Settings." + (plan.map { "\n" + $0 } ?? "")
            }
            if spoken && active && NSApp.isActive { say(message) }
            else if spoken && active { stop("Microphone off · window inactive"); setReply(message) }
            else { setReply(message) }
        }
    }

    private func scheduleSummary(week: Bool) -> String {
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
        if let next = upcoming.first(where: { !$0.isAllDay && $0.startDate >= now }) {
            let time = DateFormatter.localizedString(from: next.startDate, dateStyle: week ? .medium : .none, timeStyle: .short)
            let title = (next.title ?? "").isEmpty ? "Calendar event" : (next.title ?? "")
            summary += " Next is \(title) at \(time)."
        }
        if !week {
            var busy = upcoming.filter { $0.availability != .free && $0.endDate > $0.startDate }
                .map { DateInterval(start: $0.startDate, end: $0.endDate) }
            busy.append(contentsOf: plan?.openFocus.compactMap(\.interval) ?? [])
            if let start = DeskCommand.focusStart(now: now, day: day.start, busy: busy, calendar: calendar) {
                let time = DateFormatter.localizedString(from: start, dateStyle: .none, timeStyle: .short)
                summary += " You have 30 minutes for focus work starting at \(time)."
            } else {
                summary += " I couldn’t find a 30-minute focus block before 9 PM today."
            }
        }
        if let action = plan?.nextAction(now: now, calendar: calendar) { summary += "\n" + action }
        return summary
    }

    @objc private func showSetup() {
        stop("Microphone off")
        let alert = NSAlert()
        alert.messageText = "Voice setup"
        alert.informativeText = "Choose your speech language and try a sample. The assistant does not save microphone recordings."
        let language = NSPopUpButton()
        let locales = ["en-IN", "en-US", "en-GB"]
        language.addItems(withTitles: ["English (India)", "English (US)", "English (UK)"])
        language.selectItem(at: locales.firstIndex(of: settings.string(forKey: "speechLanguage") ?? "en-IN") ?? 0)
        let terms = NSTextField(string: settings.string(forKey: "speechVocabulary") ?? "")
        terms.placeholderString = "Names or phrases, separated by commas"
        let shortcuts = NSTextField(string: settings.string(forKey: "approvedShortcuts") ?? "")
        shortcuts.placeholderString = "Allowed Mac shortcuts, separated by commas"
        let apple = NSButton(checkboxWithTitle: "Allow Apple online speech if offline is unavailable", target: nil, action: nil)
        apple.state = settings.bool(forKey: "appleSpeechAllowed") ? .on : .off
        let vocal = NSButton(checkboxWithTitle: "Allow the Hey, bro Vocal Shortcut to start listening", target: nil, action: nil)
        vocal.state = settings.bool(forKey: "vocalShortcutAllowed") ? .on : .off
        let box = NSView(frame: NSRect(x: 0, y: 0, width: 385, height: 176))
        let stack = NSStackView(views: [NSTextField(labelWithString: "Speech language"), language, terms, shortcuts, apple, vocal])
        stack.orientation = .vertical
        stack.alignment = .leading
        stack.spacing = 7
        stack.translatesAutoresizingMaskIntoConstraints = false
        box.addSubview(stack)
        NSLayoutConstraint.activate([
            stack.leadingAnchor.constraint(equalTo: box.leadingAnchor), stack.trailingAnchor.constraint(equalTo: box.trailingAnchor),
            stack.topAnchor.constraint(equalTo: box.topAnchor), terms.widthAnchor.constraint(equalTo: stack.widthAnchor),
            shortcuts.widthAnchor.constraint(equalTo: stack.widthAnchor)
        ])
        alert.accessoryView = box
        alert.addButton(withTitle: "Test my voice")
        alert.addButton(withTitle: "Save")
        alert.addButton(withTitle: "Cancel")
        let choice = alert.runModal()
        guard choice != .alertThirdButtonReturn else { return }
        settings.set(locales[max(0, language.indexOfSelectedItem)], forKey: "speechLanguage")
        settings.set(String(terms.stringValue.prefix(400)), forKey: "speechVocabulary")
        settings.set(String(shortcuts.stringValue.prefix(800)), forKey: "approvedShortcuts")
        settings.set(apple.state == .on, forKey: "appleSpeechAllowed")
        settings.set(vocal.state == .on, forKey: "vocalShortcutAllowed")
        if choice == .alertFirstButtonReturn {
            setReply("Try saying “Hey, bro, open Calendar.” This test shows what I heard without running the command.")
            startListening(test: true)
        }
    }

    private func startListening(test: Bool = false) {
        guard !active && !requestingPermission else { return }
        pending = nil
        active = true
        voiceTest = test
        listen.title = "Stop listening"
        status.stringValue = "Checking speech permissions…"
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
                        self.beginTurn()
                    }
                }
            }
        }
    }

    private func beginTurn() {
        guard active, NSApp.isActive else { stop("Microphone off"); return }
        stopCapture()
        let locale = Locale(identifier: settings.string(forKey: "speechLanguage") ?? "en-IN")
        guard let recognizer = SFSpeechRecognizer(locale: locale), recognizer.isAvailable else {
            stop("Speech engine unavailable. Try another English language in Voice setup."); return
        }
        let offline = recognizer.supportsOnDeviceRecognition
        guard offline || settings.bool(forKey: "appleSpeechAllowed") else {
            stop("No offline speech for this language. Choose another language in Voice setup."); return
        }
        let input = audio.inputNode
        let format = input.outputFormat(forBus: 0)
        guard format.sampleRate > 0 && format.channelCount > 0 else { stop("No microphone input is available."); return }
        let request = SFSpeechAudioBufferRecognitionRequest()
        request.requiresOnDeviceRecognition = offline
        request.shouldReportPartialResults = true
        request.contextualStrings = ["Hey bro", "confirm shortcut", "stop listening"] +
            (settings.string(forKey: "speechVocabulary") ?? "").split(separator: ",").map {
                $0.trimmingCharacters(in: .whitespacesAndNewlines)
            }.filter { !$0.isEmpty }
        self.recognizer = recognizer
        self.request = request
        let id = UUID()
        turnID = id
        transcript = ""
        input.installTap(onBus: 0, bufferSize: 1024, format: format) { buffer, _ in request.append(buffer) }
        installedTap = true
        audio.prepare()
        do { try audio.start() } catch { stop("Could not start the microphone."); return }
        status.stringValue = offline ? "Listening · on device" : "Listening · Apple speech service"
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
                        self.heard.stringValue = "Heard: " + words
                        self.silence?.invalidate()
                        self.silence = Timer.scheduledTimer(withTimeInterval: 2.2, repeats: false) { [weak self] _ in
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
        timeout = Timer.scheduledTimer(withTimeInterval: 18, repeats: false) { [weak self] _ in
            DispatchQueue.main.async {
                guard let self, self.turnID == id else { return }
                if self.transcript.isEmpty { self.stop("No speech heard · microphone off") }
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
    }

    private func stop(_ message: String) {
        active = false
        voiceTest = false
        requestingPermission = false
        calendarRequest = nil
        pending = nil
        wake?.cancel()
        wake = nil
        stopCapture()
        speaker.stopSpeaking(at: .immediate)
        listen.title = "Start listening"
        status.stringValue = message
    }

    private func finishTurn(_ spoken: String) {
        let words = spoken.trimmingCharacters(in: .whitespacesAndNewlines)
        stopCapture()
        heard.stringValue = "Heard: " + words
        if voiceTest {
            stop("Test complete · microphone off")
            setReply("Check the words above. You can adjust the language or vocabulary in Voice setup.")
            return
        }
        guard !words.isEmpty else { stop("No speech heard · microphone off"); return }
        let command = DeskCommand.parse(words)
        if command != .confirmShortcut { pending = nil }
        handle(command)
    }

    private func setReply(_ message: String) { reply.stringValue = message }

    private func say(_ message: String) {
        stopCapture()
        setReply(message)
        status.stringValue = "Replying"
        let line = AVSpeechUtterance(string: message)
        line.voice = AVSpeechSynthesisVoice(language: settings.string(forKey: "speechLanguage") ?? "en-IN")
            ?? AVSpeechSynthesisVoice(language: "en-US")
        speaker.speak(line)
    }

    nonisolated func speechSynthesizer(_ synthesizer: AVSpeechSynthesizer, didFinish utterance: AVSpeechUtterance) {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            guard self.active else { self.status.stringValue = "Microphone off"; return }
            let work = DispatchWorkItem { [weak self] in if self?.active == true { self?.beginTurn() } }
            self.wake = work
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.5, execute: work)
        }
    }

    private func handle(_ command: DeskCommand) {
        switch command {
        case .stop: stop("Microphone off"); setReply("Listening stopped.")
        case .help: say("Try plan my day, plan my week, open Calendar, remember this, or set a timer for five minutes.")
        case .time: say(DateFormatter.localizedString(from: Date(), dateStyle: .none, timeStyle: .short))
        case .date: say(DateFormatter.localizedString(from: Date(), dateStyle: .full, timeStyle: .none))
        case .today: showSchedule(week: false)
        case .week: showSchedule(week: true)
        case .sharedPlan: readSharedPlan(progress: false)
        case .progress: readSharedPlan(progress: true)
        case .openApp(let name):
            guard let identifier = DeskCommand.appIDs[name],
                  let url = NSWorkspace.shared.urlForApplication(withBundleIdentifier: identifier) else {
                say("That app isn’t on my built-in list or isn’t installed. You can add it through a Mac shortcut."); return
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
        case .web(let query):
            var url = URLComponents(string: "https://duckduckgo.com/")
            url?.queryItems = [URLQueryItem(name: "q", value: String(query.prefix(500)))]
            guard let target = url?.url else { say("I couldn’t open that search."); return }
            stop("Microphone off · opening browser")
            setReply("Opening a web search for " + query)
            NSWorkspace.shared.open(target)
        case .remember(let text):
            do {
                var notes = readNotes()
                notes.append(String(text.prefix(4000)))
                let url = try notesURL()
                try JSONEncoder().encode(notes).write(to: url, options: .atomic)
                say("Saved a voice note on this Mac.")
            } catch { say("I couldn’t save your note.") }
        case .notes:
            let notes = readNotes().suffix(2)
            say(notes.isEmpty ? "There are no saved voice notes on this Mac." : notes.joined(separator: ". Next note: "))
        case .timer(let seconds):
            timers.removeAll { !$0.isValid }
            guard timers.count < 8 else { say("There are already eight timers running."); return }
            timers.append(Timer.scheduledTimer(withTimeInterval: TimeInterval(seconds), repeats: false) { [weak self] _ in
                DispatchQueue.main.async {
                    self?.setReply("Timer finished.")
                    if NSApp.isActive { self?.say("Timer finished.") } else { NSSound.beep() }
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
            runShortcut(request.0)
        case .cancel: pending = nil; say("Cancelled.")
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

    private func notesURL() throws -> URL {
        let base = try FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
        let directory = base.appendingPathComponent("Opportunity Desk", isDirectory: true)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        return directory.appendingPathComponent("voice-notes.json")
    }

    private func readNotes() -> [String] {
        guard let url = try? notesURL(), let bytes = try? Data(contentsOf: url),
              let notes = try? JSONDecoder().decode([String].self, from: bytes) else { return [] }
        return notes
    }
}

@main
enum DeskAssistantApp {
    @MainActor static func main() {
        if CommandLine.arguments.contains("--self-test") {
            precondition(DeskCommand.parse("Hey, bro, open Safari") == .openApp("safari"))
            precondition(DeskCommand.parse("Hey, bro, plan my day") == .today)
            precondition(DeskCommand.parse("Plan my week") == .week)
            precondition(DeskCommand.parse("Review my progress") == .progress)
            precondition(DeskCommand.parse("Show my prep plan") == .sharedPlan)
            let calendar = Calendar(identifier: .gregorian)
            let start = calendar.date(from: DateComponents(year: 2026, month: 11, day: 29, hour: 9))!
            let end = start.addingTimeInterval(30 * 60)
            let busy = [DateInterval(start: start, end: end)]
            precondition(DeskCommand.focusStart(now: start, day: start, busy: busy, calendar: calendar) == end)
            precondition(DeskCommand.focusStart(now: start.addingTimeInterval(12 * 3600), day: start, busy: [], calendar: calendar) == nil)
            var utc = Calendar(identifier: .gregorian)
            utc.timeZone = TimeZone(secondsFromGMT: 0)!
            let when = utc.date(from: DateComponents(year: 2026, month: 11, day: 30, hour: 12))!
            let stamp = Int64(when.timeIntervalSince1970 * 1000)
            let json = """
            {"format":"opportunity-desk","version":1,
            "goals":[{"title":"Portfolio","week":"Draft an outline"}],
            "targets":[{"id":"day-2026-11-30","date":"2026-11-30","zone":"UTC","minutes":30}],
            "sessions":[{"endedAt":\(stamp),"seconds":900,"completed":true}]}
            """
            let plan = try! JSONDecoder().decode(DeskPlan.self, from: Data(json.utf8))
            precondition(plan.nextAction(now: when, calendar: utc) == "Weekly goal: Draft an outline.")
            precondition(plan.progress(now: when, calendar: utc, weekly: false).contains("50 percent"))
            precondition(DeskCommand.parse("Set a timer for five minutes") == .timer(300))
            precondition(DeskCommand.parse("Don't set a timer for five minutes") == .unknown)
            precondition(DeskCommand.parse("Remember this: prep for Friday") == .remember("prep for Friday"))
            precondition(DeskCommand.parse("Run shortcut Focus Mode") == .shortcut("Focus Mode"))
            precondition(DeskCommand.allowedShortcut("focus mode", configured: "Focus Mode, Open Work") == "Focus Mode")
            precondition(DeskCommand.allowedShortcut("delete all", configured: "Focus Mode") == nil)
            precondition(DeskCommand.parse("open a shell and execute anything") != .confirmShortcut)
            precondition(DeskCommand.isVoiceURL(URL(string: "opportunitydesk-mac://listen")!))
            precondition(!DeskCommand.isVoiceURL(URL(string: "opportunitydesk-mac://listen?run=anything")!))
            print("Mac assistant command and wake URL checks passed.")
            return
        }
        let app = NSApplication.shared
        let delegate = DeskAssistant()
        if CommandLine.arguments.contains("--self-test-window") {
            precondition(delegate.verifyWindow())
            print("Mac assistant window built with microphone off.")
            return
        }
        app.delegate = delegate
        app.setActivationPolicy(.regular)
        app.run()
        withExtendedLifetime(delegate) {}
    }
}
