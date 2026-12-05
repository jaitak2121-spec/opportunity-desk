import AppKit
import Carbon.HIToolbox

@MainActor
final class ScreenPlanHotKey {
    private var handler: EventHandlerRef?
    private var hotKey: EventHotKeyRef?
    private let action: () -> Void

    init?(action: @escaping () -> Void) {
        self.action = action
        var event = EventTypeSpec(eventClass: OSType(kEventClassKeyboard), eventKind: UInt32(kEventHotKeyPressed))
        let context = Unmanaged.passUnretained(self).toOpaque()
        let signature: OSType = 0x4F44534B
        let callback: EventHandlerUPP = { _, event, context in
            guard let event, let context else { return OSStatus(eventNotHandledErr) }
            var value = EventHotKeyID()
            let result = GetEventParameter(event, EventParamName(kEventParamDirectObject), EventParamType(typeEventHotKeyID),
                                           nil, MemoryLayout<EventHotKeyID>.size, nil, &value)
            guard result == noErr, value.signature == 0x4F44534B, value.id == 1 else { return OSStatus(eventNotHandledErr) }
            let hotKey = Unmanaged<ScreenPlanHotKey>.fromOpaque(context).takeUnretainedValue()
            MainActor.assumeIsolated { hotKey.action() }
            return noErr
        }
        guard InstallEventHandler(GetApplicationEventTarget(), callback, 1, &event, context, &handler) == noErr else { return nil }
        guard RegisterEventHotKey(UInt32(kVK_ANSI_P), UInt32(cmdKey | optionKey | controlKey),
                                  EventHotKeyID(signature: signature, id: 1), GetApplicationEventTarget(), 0, &hotKey) == noErr else {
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

enum ScreenPlan {
    enum Selection { case cancelled, text(String) }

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
