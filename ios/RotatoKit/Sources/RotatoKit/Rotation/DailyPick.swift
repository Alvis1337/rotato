import Foundation

/// Daily Pick's stored state: today's find, whether it was saved or set, and what was picked
/// before so it never repeats.
public struct DailyPickState: Codable, Hashable, Sendable {
    /// Whether the daily notification is on. The widget works with or without it.
    public var enabled: Bool = false
    /// Hour of the day (0–23) the pick arrives.
    public var hour: Int = 9
    public var pick: Wallpaper?
    /// "yyyy-MM-dd" of the current pick.
    public var date: String = ""
    public var pastKeys: [String] = []
    public var error: String?
    public var saved: Bool = false
    public var applied: Bool = false

    public init() {}

    enum CodingKeys: String, CodingKey { case enabled, hour, pick, date, pastKeys, error, saved, applied }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        enabled = c.value(.enabled, false)
        hour = min(max(c.value(.hour, 9), 0), 23)
        pick = c.optionalValue(.pick)
        date = c.value(.date, "")
        pastKeys = c.value(.pastKeys, [])
        error = c.optionalValue(.error)
        saved = c.value(.saved, false)
        applied = c.value(.applied, false)
    }
}

extension DataFiles {
    public static let dailyPick = DataFile<DailyPickState>("daily_pick.json") { DailyPickState() }
}

/// Once a day, one fresh find from the user's Discover sources, ranked the way "For you" ranks
/// the feed. It shows on the Daily Pick widget and, if switched on, as a notification.
///
/// Always SFW: the widget and the notification can be seen by anyone who glances at the phone.
/// Never tags and strict mode apply as in Discover, and only a pick that passed them is ever
/// downloaded.
public enum DailyPick {
    static let maxPast = 200

    /// Small local copy of the pick for the widget and the notification.
    public static var previewFile: URL { RotatoPaths.rendered.appendingPathComponent("daily_pick.jpg") }

    public static func today(_ now: Date = Date()) -> String {
        let c = Calendar.current.dateComponents([.year, .month, .day], from: now)
        return String(format: "%04d-%02d-%02d", c.year ?? 0, c.month ?? 0, c.day ?? 0)
    }

    /// True when today's pick is due: none yet today and the chosen hour has passed.
    public static func isDue(db: RotatoDatabase = .shared, now: Date = Date()) -> Bool {
        let st = db.read(DataFiles.dailyPick)
        guard st.date != today(now) else { return false }
        return Calendar.current.component(.hour, from: now) >= st.hour || st.pick == nil
    }

    /// The next time a pick is due, for scheduling background refresh.
    public static func nextDueDate(db: RotatoDatabase = .shared, now: Date = Date()) -> Date {
        let st = db.read(DataFiles.dailyPick)
        let cal = Calendar.current
        let todayAt = cal.date(bySettingHour: st.hour, minute: 0, second: 0, of: now) ?? now
        if st.date != today(now) && todayAt > now { return todayAt }
        return cal.date(byAdding: .day, value: 1, to: todayAt) ?? now.addingTimeInterval(86_400)
    }

    /// Finds a new pick, downloads its preview and stores both. Nil when no source returned
    /// anything usable (the reason is kept for Settings).
    @discardableResult
    public static func refresh(db: RotatoDatabase = .shared) async -> Wallpaper? {
        guard let pick = await findPick(db: db) else {
            db.update(DataFiles.dailyPick) { $0.error = "No new images from your sources. Check Discover → Sources." }
            return nil
        }
        if let dl = await ImageDownloader.download(pick.sampleUrl.ifBlank(pick.fullUrl), fallback: pick.thumbUrl) {
            try? dl.data.write(to: previewFile, options: .atomic)
        }
        db.update(DataFiles.dailyPick) { s in
            s.pick = pick
            s.date = today()
            s.pastKeys.append(pick.key)
            if s.pastKeys.count > maxPast { s.pastKeys.removeFirst(s.pastKeys.count - maxPast) }
            s.error = nil
            s.saved = false
            s.applied = false
        }
        return pick
    }

    /// Asks every enabled source for a page (its own tags, plus a couple of the most-liked
    /// learned tags so the pool leans the user's way), drops anything already seen, saved,
    /// blocked or picked before, and returns the best "For you" score.
    static func findPick(db: RotatoDatabase) async -> Wallpaper? {
        let settings = db.read(DataFiles.settings)
        let state = db.read(DataFiles.state)
        let weights = state.learnedWeights
        let blocklist = ContentBlocklist.load(db: db, nsfw: false)
        let past = Set(db.read(DataFiles.dailyPick).pastKeys)
        let seen = Set(state.seenKeys)
        let entries = db.read(DataFiles.entries)
        let savedKeys = Set(entries.map { "\($0.source):\($0.sourceId)" })
        let savedUrls = Set(entries.map(\.fullUrl).filter { !$0.isBlank })
        var filters = settings.filters
        filters.videoOnly = false
        filters.serverExcludeTags = Array(blocklist.tags).shuffled()
        let liked = weights.filter { $0.value > 1 }.sorted { $0.value > $1.value }.prefix(12).map(\.key)
            .filter { !blocklist.tags.contains($0) }

        let manifests = PluginCatalog(db: db).installed
        var requests: [FetchRequest] = []
        for s in SourcesRepository(db: db).sources where s.enabled {
            guard let m = manifests.first(where: { $0.id.caseInsensitiveCompare(s.pluginId) == .orderedSame }) else { continue }
            if m.requiresCredentials && (s.apiKey.isBlank || (m.needsApiUser && s.apiUser.isBlank)) { continue }
            guard PluginExecutor.canServe(m, nsfw: false, source: s), blocklist.allowsSource(m) else { continue }
            var queries = [s.tags.trimmingCharacters(in: .whitespaces)]
            if s.tags.isBlank { queries += liked.shuffled().prefix(2) }
            if m.maxTagCount != Int.max {
                queries = queries.map { $0.split(whereSeparator: \.isWhitespace).prefix(m.maxTagCount).joined(separator: " ") }
            }
            for q in Array(Set(queries)) {
                requests.append(FetchRequest(manifest: m, source: s, query: q, nsfw: false, filters: filters, limit: 60))
            }
        }
        guard !requests.isEmpty else { return nil }
        let candidates = await withTaskGroup(of: [Wallpaper].self) { group in
            for r in requests { group.addTask { await PluginExecutor.fetchPage(r) } }
            var all: [Wallpaper] = []
            for await page in group { all += page }
            return all
        }
        var uniq: [String: Wallpaper] = [:]
        for wp in candidates where uniq[wp.key] == nil { uniq[wp.key] = wp }
        let base = uniq.values.filter { wp in
            !wp.isVideo && !wp.isNsfw && !MediaType.isVideoURL(wp.fullUrl) &&
                !past.contains(wp.key) && !savedKeys.contains(wp.key) && !savedUrls.contains(wp.fullUrl) &&
                !blocklist.blocks(wp)
        }
        // Never-seen images first; if everything has been scrolled past, allow seen ones.
        let unseen = base.filter { !seen.contains($0.key) }
        let pool = unseen.isEmpty ? base : unseen
        return pool.map { ($0, LearnedTaste.score($0, weights: weights) + .random(in: 0..<0.6)) }
            .max { $0.1 < $1.1 }?.0
    }
}
