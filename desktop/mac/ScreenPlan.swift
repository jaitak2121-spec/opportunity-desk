import AppKit
import Carbon.HIToolbox
import ScreenCaptureKit

@MainActor
final class ScreenPlanHotKey {
    private var handler: EventHandlerRef?
    private var hotKey: EventHotKeyRef?
    private let action: () -> Void
    private let keyCode: UInt32

    init?(quickControls: Bool = false, action: @escaping () -> Void) {
        self.action = action
        keyCode = UInt32(quickControls ? kVK_Space : kVK_ANSI_P)
        var event = EventTypeSpec(eventClass: OSType(kEventClassKeyboard), eventKind: UInt32(kEventHotKeyPressed))
        let context = Unmanaged.passUnretained(self).toOpaque()
        let signature: OSType = 0x4F44534B
        let callback: EventHandlerUPP = { _, event, context in
            guard let event, let context else { return OSStatus(eventNotHandledErr) }
            var value = EventHotKeyID()
            let result = GetEventParameter(event, EventParamName(kEventParamDirectObject), EventParamType(typeEventHotKeyID),
                                           nil, MemoryLayout<EventHotKeyID>.size, nil, &value)
            guard result == noErr, value.signature == 0x4F44534B else { return OSStatus(eventNotHandledErr) }
            let hotKey = Unmanaged<ScreenPlanHotKey>.fromOpaque(context).takeUnretainedValue()
            return MainActor.assumeIsolated {
                guard value.id == hotKey.keyCode else { return OSStatus(eventNotHandledErr) }
                hotKey.action()
                return noErr
            }
        }
        guard InstallEventHandler(GetApplicationEventTarget(), callback, 1, &event, context, &handler) == noErr else { return nil }
        let modifiers = quickControls ? optionKey : cmdKey | optionKey | controlKey
        guard RegisterEventHotKey(keyCode, UInt32(modifiers),
                                  EventHotKeyID(signature: signature, id: keyCode), GetApplicationEventTarget(), 0, &hotKey) == noErr else {
            if let handler { RemoveEventHandler(handler) }
            handler = nil
            return nil
        }
    }

    deinit {
        if let hotKey { UnregisterEventHotKey(hotKey) }
        if let handler { RemoveEventHandler(handler) }
    }
}

enum AppNavigation {
    static func pageKey(up: Bool, down: Bool) -> CGEvent? {
        CGEvent(keyboardEventSource: nil, virtualKey: CGKeyCode(up ? kVK_PageUp : kVK_PageDown), keyDown: down)
    }

    static func application(named name: String) -> URL? {
        let workspace = NSWorkspace.shared
        if let identifier = DeskCommand.appIDs[name], let url = workspace.urlForApplication(withBundleIdentifier: identifier) {
            return url
        }
        let query = name.trimmingCharacters(in: .whitespacesAndNewlines.union(CharacterSet(charactersIn: ".!?")))
        guard !query.isEmpty else { return nil }
        let directories = ["/Applications", "/System/Applications", "/System/Applications/Utilities",
                           FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Applications").path]
        let matches = directories.flatMap { directory in
            (try? FileManager.default.contentsOfDirectory(at: URL(fileURLWithPath: directory),
                                                         includingPropertiesForKeys: nil, options: .skipsHiddenFiles)) ?? []
        }.filter { $0.pathExtension == "app" && $0.deletingPathExtension().lastPathComponent.caseInsensitiveCompare(query) == .orderedSame }
        return matches.count == 1 ? matches.first : nil
    }
}

enum ScreenPlan {
    enum Selection { case cancelled, text(String) }

    static func isBrowser(_ bundleID: String?) -> Bool {
        guard let bundleID else { return false }
        return ["com.apple.Safari", "com.google.Chrome", "com.microsoft.edgemac", "org.mozilla.firefox",
                "com.brave.Browser", "company.thebrowser.Browser", "com.operasoftware.Opera",
                "com.vivaldi.Vivaldi"].contains(bundleID)
    }

    @available(macOS 14.0, *)
    static func browserText(processID: pid_t, prefersHindi: Bool) async throws -> String? {
        let content = try await SCShareableContent.excludingDesktopWindows(true, onScreenWindowsOnly: true)
        let candidates = content.windows.filter {
            $0.owningApplication?.processID == processID && $0.isOnScreen && $0.windowLayer == 0 &&
                $0.frame.width >= 320 && $0.frame.height >= 240
        }
        let ordered = CGWindowListCopyWindowInfo(.optionOnScreenOnly, kCGNullWindowID) as? [[String: Any]] ?? []
        let ids = ordered.compactMap { ($0[kCGWindowNumber as String] as? NSNumber)?.uint32Value }
        guard let window = ids.lazy.compactMap({ id in candidates.first { $0.windowID == id } }).first else { return nil }
        let filter = SCContentFilter(desktopIndependentWindow: window)
        let config = SCStreamConfiguration()
        let scale = min(2, 3000 / max(window.frame.width, window.frame.height))
        config.width = Int(window.frame.width * scale)
        config.height = Int(window.frame.height * scale)
        config.showsCursor = false
        try Task.checkCancellation()
        let image = try await SCScreenshotManager.captureImage(contentFilter: filter, configuration: config)
        try Task.checkCancellation()
        return try ImageScan.read(image, prefersHindi: prefersHindi)
    }

    static func selectedText(prefersHindi: Bool) throws -> Selection {
        let files = FileManager.default
        let directory = files.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try files.createDirectory(at: directory, withIntermediateDirectories: false, attributes: [.posixPermissions: 0o700])
        defer { try? files.removeItem(at: directory) }
        let image = directory.appendingPathComponent("selection.png")
        let capture = Process()
        capture.executableURL = URL(fileURLWithPath: "/usr/sbin/screencapture")
        capture.arguments = ["-i", "-s", "-x", image.path]
        capture.standardError = FileHandle.nullDevice
        try capture.run()
        capture.waitUntilExit()
        if capture.terminationReason == .exit, !files.fileExists(atPath: image.path),
           capture.terminationStatus == 0 || capture.terminationStatus == 1 { return .cancelled }
        guard capture.terminationStatus == 0 else { throw CocoaError(.fileReadUnknown) }
        return .text(try ImageScan.read(image, prefersHindi: prefersHindi))
    }
}
