import Foundation

struct DeskPlan: Decodable {
    struct Opportunity: Decodable {
        let title: String
        let state: String?
        let type: String?
        let deadline: String?
        let submission: String?
        let event: String?
        let completed: Int?
    }

    struct Goal: Decodable {
        let title: String
        let week: String?
        let done: Bool?
    }

    struct Focus: Decodable {
        let title: String
        let step: String
        let start: Int64
        let end: Int64
        let doneAt: Int64?

        var interval: DateInterval? {
            guard start > 0, end > start else { return nil }
            return DateInterval(start: Date(timeIntervalSince1970: Double(start) / 1000),
                                end: Date(timeIntervalSince1970: Double(end) / 1000))
        }
    }

    struct Target: Decodable {
        let id: String
        let date: String
        let zone: String
        let minutes: Int
    }

    struct Session: Decodable {
        let endedAt: Int64?
        let seconds: Int?
        let completed: Bool?
    }

    let format: String
    let version: Int
    let opportunities: [Opportunity]?
    let goals: [Goal]?
    let sessions: [Session]?
    let focus: [Focus]?
    let targets: [Target]?
    let checklists: [String: [String]]?

    static func read(_ url: URL) throws -> Self {
        let file = try FileHandle(forReadingFrom: url)
        defer { try? file.close() }
        let limit = 4 * 1024 * 1024
        guard let data = try file.read(upToCount: limit + 1), data.count <= limit else {
            throw CocoaError(.fileReadTooLarge)
        }
        let plan = try JSONDecoder().decode(Self.self, from: data)
        guard plan.format == "opportunity-desk", plan.version == 1 else { throw CocoaError(.fileReadCorruptFile) }
        return plan
    }

    var openFocus: [Focus] { (focus ?? []).filter { ($0.doneAt ?? 0) == 0 } }

    func nextAction(now: Date, calendar: Calendar) -> String? {
        let nextBlock = openFocus.filter { ($0.interval?.end ?? .distantPast) > now }
            .min(by: { $0.start < $1.start })
        if let block = nextBlock, let start = block.interval?.start {
            let slot = DateFormatter.localizedString(from: start, dateStyle: .medium, timeStyle: .short)
            return "\(block.title). \(block.step), \(slot)."
        }
        let today = dayString(now, calendar: calendar)
        let dated = (opportunities ?? []).filter { $0.state == "Committed" || $0.state == "Considering" }
            .flatMap { item in [item.deadline, item.submission, item.event].compactMap { $0 }
                .filter { $0 >= today }.map { (date: $0, item: item) } }
        if let nearest = dated.min(by: { $0.date < $1.date }) {
            let type = nearest.item.type ?? "Other"
            let checklist = checklists?[type] ?? []
            let count = nearest.item.completed ?? 0
            let step = checklist.indices.contains(count) ? " Next prep step: \(checklist[count])." : ""
            return "\(nearest.item.title) has a saved date on \(nearest.date)." + step
        }
        if let goal = goals?.first(where: { $0.done != true && !($0.week ?? "").isEmpty }), let week = goal.week {
            return "Weekly goal: \(week)."
        }
        return nil
    }

    func progress(now: Date, calendar: Calendar, weekly: Bool) -> String {
        var monday = calendar
        monday.firstWeekday = 2
        let start = weekly ? monday.dateInterval(of: .weekOfYear, for: now)?.start ?? now : calendar.startOfDay(for: now)
        let id = (weekly ? "week-" : "day-") + dayString(start, calendar: calendar)
        let target = targets?.first { $0.id == id && $0.minutes > 0 && $0.minutes <= (weekly ? 10080 : 1440) }
        var measurement = calendar
        var from = start
        if let target, let zone = TimeZone(identifier: target.zone) {
            measurement.timeZone = zone
            let parser = DateFormatter()
            parser.calendar = measurement
            parser.locale = Locale(identifier: "en_US_POSIX")
            parser.timeZone = zone
            parser.dateFormat = "yyyy-MM-dd"
            from = parser.date(from: target.date) ?? start
        }
        guard let until = measurement.date(byAdding: .day, value: weekly ? 7 : 1, to: from) else { return "Progress is unavailable." }
        func includes(_ stamp: Int64?) -> Bool {
            guard let stamp else { return false }
            let date = Date(timeIntervalSince1970: Double(stamp) / 1000)
            return date >= from && date < until
        }
        let logged = (sessions ?? []).filter { includes($0.endedAt) }
        let seconds = logged.reduce(0.0) { $0 + Double(max(0, $1.seconds ?? 0)) }
        let minutes = Int(min(Double(Int32.max), (seconds / 60).rounded()))
        let steps = logged.filter { $0.completed == true }.count
        let blocks = (focus ?? []).filter { includes($0.doneAt) }.count
        let total: String
        if let target {
            let percent = Int(min(9999, (100 * seconds / (60 * Double(target.minutes))).rounded()))
            total = "\(minutes) of \(target.minutes) focus minutes logged, \(percent) percent."
        } else { total = "\(minutes) focus minutes logged. No target set." }
        return "\(weekly ? "This week" : "Today"), \(total) \(steps) steps completed, \(blocks) blocks marked done."
    }

    private func dayString(_ date: Date, calendar: Calendar) -> String {
        var iso = Calendar(identifier: .gregorian)
        iso.timeZone = calendar.timeZone
        let parts = iso.dateComponents([.year, .month, .day], from: date)
        return String(format: "%04d-%02d-%02d", parts.year ?? 0, parts.month ?? 0, parts.day ?? 0)
    }
}
