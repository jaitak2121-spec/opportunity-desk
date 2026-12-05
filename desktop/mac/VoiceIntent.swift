import Foundation
#if canImport(FoundationModels)
import FoundationModels
#endif

enum VoiceIntent: Equatable {
    case command(DeskCommand), draft(String), clarify, unavailable

    enum Context: String {
        case none, planDraft, focusConfirmation, shortcutConfirmation, projectLink
    }

    static func route(_ action: String, detail: String, context: Context) -> Self {
        let text = detail.trimmingCharacters(in: .whitespacesAndNewlines)
        guard text.utf16.count <= 1_000 else { return .clarify }
        switch action {
        case "today": return .command(.today)
        case "week": return .command(.week)
        case "workload": return .command(.workload)
        case "progress": return .command(.progress)
        case "plan":
            let tasks = DeskCommand.planDraft(text, continuing: true)
            return tasks.isEmpty ? .command(.dictatePlan) : .draft(tasks)
        case "savePlan" where context == .planDraft: return .command(.savePlan(share: false))
        case "sharePlan" where context == .planDraft: return .command(.savePlan(share: true))
        case "reviewPlan" where context == .planDraft: return .command(.reviewPlan)
        case "note" where !text.isEmpty: return .command(.remember(text))
        case "readNotes": return .command(text.isEmpty ? .notes : .readNotes(text))
        case "music":
            let song = text.replacingOccurrences(of: #"(?i)\s+(?:on|in)\s+(?:dhun|dhoon|धुन)[.!?]*$"#,
                                                 with: "", options: .regularExpression)
            return DeskCommand.dhunPlaybackURL(song: song) == nil ? .clarify : .command(.playDhun(song))
        case "app" where DeskCommand.appIDs[text.lowercased()] != nil: return .command(.openApp(text.lowercased()))
        case "shortcut" where !text.isEmpty: return .command(.shortcut(text))
        case "confirmShortcut" where context == .shortcutConfirmation: return .command(.confirmShortcut)
        case "resume" where !text.isEmpty: return .command(.resume(text))
        case "projectLink" where context == .projectLink: return .command(.openProject)
        case "focus": return .command(.focus(false))
        case "nextTask": return .command(.nextTask)
        case "confirmFocus" where context == .focusConfirmation: return .command(.confirmFocus)
        case "finishFocus": return .command(.finishFocus)
        case "screen": return .command(.screenPlan)
        case "voiceControl": return .command(.voiceControl)
        case "time": return .command(.time)
        case "date": return .command(.date)
        case "stop": return .command(.stop)
        case "cancel" where context != .none: return .command(.cancel)
        case "ready": return .command(.ready)
        default: return .clarify
        }
    }

    static func interpret(_ speech: String, context: Context) async -> Self {
        #if canImport(FoundationModels)
        if #available(macOS 26.0, *) {
            guard SystemLanguageModel.default.isAvailable else { return .unavailable }
            return await interpretLocally(speech, context: context)
        }
        #endif
        return .unavailable
    }

    #if canImport(FoundationModels)
    @available(macOS 26.0, *)
    private static func interpretLocally(_ speech: String, context: Context) async -> Self {
        let apps = DeskCommand.appIDs.keys.sorted().joined(separator: ", ")
        let session = LanguageModelSession(instructions: """
            Interpret what the user wants G One to do. The input is a spoken transcript, which can be conversational,
            English, Hindi, or Hinglish. “Hey G One”, “Hey Jeevan”, and similar greetings can precede a request.
            Detect one clear request and return its action identifier and detail. Do not carry out any action yourself.
            today or week for seeing the existing schedule, workload for finding priorities, progress for progress,
            plan for adding or outlining work, note for saving what they ask to remember, readNotes for retrieving notes,
            music for playing a named song in Dhun, app for opening one of these apps: \(apps),
            shortcut for asking to run a named shortcut, resume for continuing a named project,
            focus or nextTask for preparing a focus session, finishFocus for ending it, screen for planning from a screen selection,
            voiceControl for opening macOS Voice Control settings, time, date, stop, or ready for a greeting alone.
            If there is a pending plan draft, an explicit request to save it is savePlan, to share it is sharePlan,
            and to see or edit it is reviewPlan. Use confirmFocus, confirmShortcut, or projectLink only for an explicit
            affirmative request matching the pending context. Use cancel for a request to discard a pending action.
            Never turn a negative, hypothetical, quoted, or uncertain request into confirmation.
            For plan and note, keep the speaker's concrete details and language. Do not invent dates, tasks, or names.
            For plan, put each separate action in the tasks array. For music, return just the song title and artist.
            If the intent is unclear, unsupported, or contains multiple unrelated requests, return clarify.
            """)
        do {
            let actions = ["today", "week", "workload", "progress", "plan", "savePlan", "sharePlan", "reviewPlan",
                           "note", "readNotes", "music", "app", "shortcut", "confirmShortcut", "resume", "projectLink",
                           "focus", "nextTask", "confirmFocus", "finishFocus", "screen", "voiceControl", "time",
                           "date", "stop", "cancel", "ready", "clarify"]
            let decision = DynamicGenerationSchema(name: "VoiceDecision", properties: [
                .init(name: "action", schema: .init(name: "Action", anyOf: actions)),
                .init(name: "detail", description: "Requested title, name, or note. Empty for actions without a detail.",
                      schema: .init(type: String.self)),
                .init(name: "tasks", description: "One entry per distinct task for plan. An empty array for other actions.",
                      schema: .init(arrayOf: .init(type: String.self), maximumElements: 30))
            ])
            let schema = try GenerationSchema(root: decision, dependencies: [])
            let result = try await session.respond(
                to: "Pending context: \(context.rawValue)\nSpoken transcript: \(String(speech.prefix(2_000)))",
                schema: schema, options: GenerationOptions(temperature: 0)
            ).content
            let action = try result.value(String.self, forProperty: "action")
            let tasks = action == "plan" ? try result.value([String].self, forProperty: "tasks") : []
            let detail = tasks.isEmpty ? try result.value(String.self, forProperty: "detail") : tasks.joined(separator: "\n")
            return route(action, detail: detail, context: context)
        } catch {
            return .clarify
        }
    }
    #endif
}
