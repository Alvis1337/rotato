import Foundation

/// A yearly date range, such as Dec 1 – Dec 26. Months are 1–12. A range may wrap the new year
/// (Dec 20 – Jan 5). The year is never stored, so it repeats every year.
public struct DateRange: Codable, Hashable, Sendable {
    public var startMonth: Int
    public var startDay: Int
    public var endMonth: Int
    public var endDay: Int

    public init(startMonth: Int, startDay: Int, endMonth: Int, endDay: Int) {
        self.startMonth = startMonth; self.startDay = startDay; self.endMonth = endMonth; self.endDay = endDay
    }

    public func contains(_ date: Date, calendar: Calendar = .current) -> Bool {
        let c = calendar.dateComponents([.month, .day], from: date)
        let md = (c.month ?? 1) * 100 + (c.day ?? 1)
        let start = startMonth * 100 + startDay, end = endMonth * 100 + endDay
        return start <= end ? (start...end).contains(md) : md >= start || md <= end
    }

    public var label: String {
        let months = Calendar.current.shortMonthSymbols
        func name(_ m: Int) -> String { months.indices.contains(m - 1) ? months[m - 1] : "?" }
        return "\(name(startMonth)) \(startDay) – \(name(endMonth)) \(endDay)"
    }
}

/// Switches which collections rotate on days and times (ScheduleEntry on Android). From each
/// entry's start time until the next entry starts, rotation draws only from its collections.
/// A seasonal entry (with a date range) takes priority over weekly ones while its range is on.
/// On iPhone there's no alarm to fire: the "Get Rotato Wallpaper" action checks the schedule
/// each time the user's automation runs it.
public struct ScheduleEntry: Codable, Hashable, Identifiable, Sendable {
    public var id: String
    /// Weekdays, 1 = Sunday … 7 = Saturday (Calendar's numbering, as on Android).
    public var days: Set<Int>
    public var startHour: Int
    public var startMinute: Int
    public var listIds: Set<String>
    public var enabled: Bool
    public var dateRange: DateRange?

    public init(id: String = UUID().uuidString.lowercased(), days: Set<Int> = Set(1...7), startHour: Int = 9, startMinute: Int = 0,
                listIds: Set<String> = [], enabled: Bool = true, dateRange: DateRange? = nil) {
        self.id = id; self.days = days; self.startHour = startHour; self.startMinute = startMinute
        self.listIds = listIds; self.enabled = enabled; self.dateRange = dateRange
    }

    public var isSeasonal: Bool { dateRange != nil }

    enum CodingKeys: String, CodingKey { case id, days, startHour, startMinute, listIds, enabled, dateRange }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = c.value(.id, UUID().uuidString.lowercased())
        days = c.value(.days, Set(1...7))
        startHour = min(max(c.value(.startHour, 9), 0), 23)
        startMinute = min(max(c.value(.startMinute, 0), 0), 59)
        listIds = c.value(.listIds, [])
        enabled = c.value(.enabled, true)
        dateRange = c.optionalValue(.dateRange)
    }

    /// Minutes since the start of the week (Sunday 00:00) for `weekday` at this entry's time.
    func weekMinute(_ weekday: Int) -> Int { (weekday - 1) * 1440 + startHour * 60 + startMinute }
}

extension DataFiles {
    public static let schedules = DataFile<[ScheduleEntry]>("schedules.json") { [] }
}

public enum Schedules {
    /// The entry in charge at `now`: an enabled seasonal entry whose range includes today (the
    /// one that started most recently this week), else the weekly entry that started most
    /// recently, wrapping round from last week. Nil when nothing is scheduled.
    public static func active(_ entries: [ScheduleEntry], now: Date = Date(), calendar: Calendar = .current) -> ScheduleEntry? {
        let enabled = entries.filter { $0.enabled && !$0.days.isEmpty }
        let seasonal = enabled.filter { $0.dateRange?.contains(now, calendar: calendar) == true }
        let pool = seasonal.isEmpty ? enabled.filter { !$0.isSeasonal } : seasonal
        guard !pool.isEmpty else { return nil }
        let c = calendar.dateComponents([.weekday, .hour, .minute], from: now)
        let nowMin = ((c.weekday ?? 1) - 1) * 1440 + (c.hour ?? 0) * 60 + (c.minute ?? 0)
        let week = 7 * 1440
        var best: (ScheduleEntry, Int)?
        for e in pool {
            for d in e.days where (1...7).contains(d) {
                // How long ago this start was, 0 ..< a week.
                let ago = ((nowMin - e.weekMinute(d)) % week + week) % week
                if best == nil || ago < best!.1 { best = (e, ago) }
            }
        }
        return best?.0
    }

    /// Collections the active schedule rotates, or nil to use the usual rotation collections.
    public static func activeListIds(db: RotatoDatabase = .shared, now: Date = Date()) -> Set<String>? {
        guard let e = active(db.read(DataFiles.schedules), now: now), !e.listIds.isEmpty else { return nil }
        return e.listIds
    }

    /// Every collection any enabled schedule uses, so their images are downloaded ahead of time.
    public static func scheduledListIds(db: RotatoDatabase = .shared) -> Set<String> {
        Set(db.read(DataFiles.schedules).filter(\.enabled).flatMap(\.listIds))
    }
}
