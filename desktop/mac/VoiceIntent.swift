import Foundation
#if canImport(FoundationModels)
import FoundationModels
#endif

enum VoiceIntent: Equatable {
    case command(DeskCommand), draft(String), calendarEvent(CalendarDraft), calendarDetailsNeeded, clarify, unavailable

    enum Context: String {
        case none, planDraft, focusConfirmation, shortcutConfirmation, projectLink, calendarConfirmation
    }

    struct CalendarDraft: Equatable {
        let title: String
        let start: Date
        let minutes: Int

        static func parse(title: String, localStart: String, minutes: Int, now: Date = Date(),
                          zone: TimeZone = .current) -> Self? {
            guard !title.isEmpty, title.utf16.count <= 140, (1...720).contains(minutes) else { return nil }
            let format = DateFormatter()
            format.locale = Locale(identifier: "en_US_POSIX")
            format.calendar = Calendar(identifier: .gregorian)
            format.timeZone = zone
            format.dateFormat = "yyyy-MM-dd HH:mm"
            guard let date = format.date(from: localStart), format.string(from: date) == localStart, date > now else { return nil }
            return Self(title: title, start: date, minutes: minutes)
        }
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
        case "saveEvent" where context == .calendarConfirmation: return .command(.saveCalendarEvent)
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
        let confirmation = context == .calendarConfirmation
        let instructions = confirmation ? """
            The assistant just read back a proposed calendar event and asked whether to save it.
            Classify the reply as saveEvent for a clear yes or explicit request to go ahead, cancel for a negative
            or request to discard, stop for ending the conversation, or clarify if ambiguous or requesting changes.
            An answer such as “Yes, go ahead and put that on my calendar” is saveEvent.
            “Don't add it” is cancel. Other output fields are unused and must be empty or zero.
            """ : """
            Interpret what the user wants G One to do. The input is a spoken transcript, which can be conversational,
            English, Hindi, or Hinglish. “Hey G One”, “Hey Jeevan”, and similar greetings can precede a request.
            Detect one clear request and return its action identifier and detail. Do not carry out any action yourself.
            today or week for seeing the existing schedule, workload for finding priorities, progress for progress,
            plan for adding or outlining work, note for saving what they ask to remember, readNotes for retrieving notes,
            event for explicitly adding an appointment, meeting, or time block to Calendar or their schedule.
            For event, return the title in detail, start in local yyyy-MM-dd HH:mm, and duration in eventMinutes
            (30 when no duration is given). Leave eventStart empty if the day or start time is ambiguous.
            music for playing a named song in Dhun, app for opening one of these apps: \(apps),
            shortcut for asking to run a named shortcut, resume for continuing a named project,
            focus or nextTask for preparing a focus session, finishFocus for ending it, screen for planning from a screen selection,
            voiceControl for opening macOS Voice Control settings, time, date, stop, or ready for a greeting alone.
            If there is a pending plan draft, an explicit request to save it is savePlan, to share it is sharePlan,
            and to see or edit it is reviewPlan. Use confirmFocus, confirmShortcut, or projectLink only for an explicit
            affirmative request matching the pending context. Use cancel for a request to discard a pending action.
            In calendarConfirmation, use saveEvent only when explicitly agreeing to add the event that was just read back.
            Never turn a negative, hypothetical, quoted, or uncertain request into confirmation.
            For plan and note, keep the speaker's concrete details and language. Do not invent dates, tasks, or names.
            For plan, put each separate action in the tasks array. For music, return just the song title and artist.
            If the intent is unclear, unsupported, or contains multiple unrelated requests, return clarify.
            """
        let session = LanguageModelSession(instructions: instructions)
        do {
            let actions = confirmation ? ["saveEvent", "cancel", "stop", "clarify"] :
                          ["today", "week", "workload", "progress", "plan", "savePlan", "sharePlan", "reviewPlan",
                           "note", "readNotes", "music", "app", "shortcut", "confirmShortcut", "resume", "projectLink",
                           "focus", "nextTask", "confirmFocus", "finishFocus", "screen", "voiceControl", "time",
                           "date", "stop", "cancel", "ready", "event", "saveEvent", "clarify"]
            let decision = DynamicGenerationSchema(name: "VoiceDecision", properties: [
                .init(name: "action", schema: .init(name: "Action", anyOf: actions)),
                .init(name: "detail", description: "Requested title, name, or note. Empty for actions without a detail.",
                      schema: .init(type: String.self)),
                .init(name: "tasks", description: "One entry per distinct task for plan. An empty array for other actions.",
                      schema: .init(arrayOf: .init(type: String.self), maximumElements: 30)),
                .init(name: "eventStart", description: "Local yyyy-MM-dd HH:mm for event, empty otherwise.",
                      schema: .init(type: String.self)),
                .init(name: "eventMinutes", description: "Event length in minutes, 30 by default; 0 for other actions.",
                      schema: .init(type: Int.self))
            ])
            let schema = try GenerationSchema(root: decision, dependencies: [])
            let now = Date()
            let zone = TimeZone.current
            let formatter = DateFormatter()
            formatter.locale = Locale(identifier: "en_US_POSIX")
            formatter.calendar = Calendar(identifier: .gregorian)
            formatter.timeZone = zone
            formatter.dateFormat = "EEEE yyyy-MM-dd HH:mm"
            let localTime = formatter.string(from: now)
            let result = try await session.respond(
                to: "Local time: \(localTime) (\(zone.identifier)). Pending context: \(context.rawValue)\nSpoken transcript: \(String(speech.prefix(2_000)))",
                schema: schema, options: GenerationOptions(temperature: 0)
            ).content
            let action = try result.value(String.self, forProperty: "action")
            if action == "event" {
                let title = try result.value(String.self, forProperty: "detail").trimmingCharacters(in: .whitespacesAndNewlines)
                let start = try result.value(String.self, forProperty: "eventStart")
                let duration = try result.value(Int.self, forProperty: "eventMinutes")
                return CalendarDraft.parse(title: title, localStart: start, minutes: duration, now: now, zone: zone)
                    .map(Self.calendarEvent) ?? .calendarDetailsNeeded
            }
            let tasks = action == "plan" ? try result.value([String].self, forProperty: "tasks") : []
            let detail = tasks.isEmpty ? try result.value(String.self, forProperty: "detail") : tasks.joined(separator: "\n")
            return route(action, detail: detail, context: context)
        } catch {
            return .clarify
        }
    }
    #endif
}
