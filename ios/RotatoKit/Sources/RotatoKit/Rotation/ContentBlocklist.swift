import Foundation

/// Tags and URLs that must never be shown: the global blacklist, "Never" tiers and blocked images.
public struct ContentBlocklist: Sendable {
    public let tags: Set<String>
    public let urls: Set<String>
    /// Strict mode is on and something is blocked: sources without tags sit out.
    public let skipsUntaggedSources: Bool

    public init(tags: Set<String>, urls: Set<String>, skipsUntaggedSources: Bool = false) {
        self.tags = tags
        self.urls = urls
        self.skipsUntaggedSources = skipsUntaggedSources
    }

    /// False for a source whose posts can't be checked against Never tags while strict mode is on.
    public func allowsSource(_ manifest: PluginManifest) -> Bool {
        !skipsUntaggedSources || manifest.carriesTags
    }

    /// True when `wp` must not be shown. A blocked post's image URLs are also handed to
    /// `BlockedImageGate`, so if one is ever passed to an image loader anyway the request is
    /// refused on the phone instead of going out to the site.
    public func blocks(_ wp: Wallpaper) -> Bool {
        let matched = tags.isEmpty ? [] : wp.tags.map(normalizeTag).filter { tags.contains($0) }
        let byUrl = !urls.isEmpty && (urls.contains(wp.fullUrl) || urls.contains(wp.thumbUrl))
        if matched.isEmpty && !byUrl { return false }
        BlockedImageGate.shared.record(wp, matchedTags: matched)
        return true
    }

    /// The blocklist in force. "Never" in either tier always applies: a tag marked Never in the
    /// NSFW tier can turn up on posts rated safe too, and with NSFW off those were let through.
    /// `nsfw` is kept for callers; it no longer narrows the list.
    public static func load(db: RotatoDatabase = .shared, nsfw: Bool = false) -> ContentBlocklist {
        let settings = db.read(DataFiles.settings)
        let state = db.read(DataFiles.state)
        let never = (Array(state.sfwTagTiers) + Array(state.nsfwTagTiers)).filter { $0.value == .NEVER }.map(\.key)
        let tags = Set((settings.globalBlacklist + never).map(normalizeTag).filter { !$0.isEmpty })
        let urls = state.blockedUrls
        // Saved images stay the user's call: the gate never refuses one, even with a Never tag.
        BlockedImageGate.shared.update(tags: tags, urls: urls, saved: SavedImageUrls.current(db: db))
        return ContentBlocklist(tags: tags, urls: urls, skipsUntaggedSources: settings.strictNeverSources && !tags.isEmpty)
    }
}

/// Image URLs of everything saved in the Library, re-read only when the entries file changes:
/// the blocklist loads on every Discover page.
enum SavedImageUrls {
    private static let lock = NSLock()
    nonisolated(unsafe) private static var cache: (stamp: String, urls: Set<String>)?

    static func current(db: RotatoDatabase) -> Set<String> {
        let path = db.directory.appendingPathComponent(DataFiles.entries.name).path
        let attrs = try? FileManager.default.attributesOfItem(atPath: path)
        let stamp = attrs.map { "\(path)|\(($0[.modificationDate] as? Date)?.timeIntervalSince1970 ?? 0)|\(($0[.size] as? NSNumber)?.intValue ?? 0)" }
        lock.lock(); defer { lock.unlock() }
        if let cache, let stamp, cache.stamp == stamp { return cache.urls }
        let urls = Set(db.read(DataFiles.entries).flatMap { [$0.thumbUrl, $0.sampleUrl, $0.fullUrl] }.filter { !$0.isBlank })
        cache = (stamp ?? "", urls)
        return urls
    }
}

/// Last line of defence for "never load a blocked image": every post a `ContentBlocklist` turned
/// away has its image URLs remembered here (for this run of the app), and
/// `BlockedImageURLProtocol`, installed on the app's one URLSession, answers a request for one of
/// them on the phone without contacting the site. Video players check `refuses` before opening a
/// URL. A URL is only refused while the tag that blocked it is still blocked, so taking a tag off
/// Never lets its images load again.
public final class BlockedImageGate: @unchecked Sendable {
    public static let shared = BlockedImageGate()

    /// Prefix for a reason that is a blocked image URL rather than a tag.
    private static let byUrl = "\u{0}"
    /// Most URLs remembered at once; past this the oldest are forgotten first.
    static let maxSeen = 20_000

    private let lock = NSLock()
    private var activeTags: Set<String> = []
    private var activeUrls: Set<String> = []
    /// Images saved in the Library, which load whatever their tags.
    private var savedUrls: Set<String> = []
    /// Image URL → why its post was blocked (tags, or byUrl + the blocked image's URL), with a
    /// use counter so a long session drops its least recently used entries rather than all.
    private var seen: [String: (reasons: Set<String>, tick: Int)] = [:]
    private var tick = 0

    init() {}

    public func update(tags: Set<String>, urls: Set<String>, saved: Set<String>? = nil) {
        let canon = saved.map { Set($0.map(Self.canonical)) }
        lock.lock(); defer { lock.unlock() }
        activeTags = tags
        activeUrls = urls
        if let canon { savedUrls = canon }
    }

    func record(_ wp: Wallpaper, matchedTags: [String]) {
        let keys = [wp.thumbUrl, wp.sampleUrl, wp.fullUrl].filter { !$0.isBlank }.map(Self.canonical)
        lock.lock(); defer { lock.unlock() }
        let reasons = Set(matchedTags).union(
            [wp.fullUrl, wp.thumbUrl].filter { !$0.isBlank && activeUrls.contains($0) }.map { Self.byUrl + $0 }
        )
        for key in keys {
            tick += 1
            seen[key] = ((seen[key]?.reasons ?? []).union(reasons), tick)
        }
        if seen.count > Self.maxSeen {
            let drop = seen.sorted { $0.value.tick < $1.value.tick }.prefix(seen.count - Self.maxSeen * 3 / 4)
            for (k, _) in drop { seen[k] = nil }
        }
    }

    /// URLs are compared the way URLSession spells them.
    static func canonical(_ url: String) -> String { URL(string: url)?.absoluteString ?? url }

    /// True when `url` belongs to a post that's blocked right now.
    public func refuses(_ url: String) -> Bool {
        let key = Self.canonical(url)
        lock.lock(); defer { lock.unlock() }
        if activeUrls.contains(url) || activeUrls.contains(key) { return true }
        if savedUrls.contains(key) { return false }
        guard var entry = seen[key] else { return false }
        tick += 1
        entry.tick = tick
        seen[key] = entry
        return entry.reasons.contains { r in
            r.hasPrefix(Self.byUrl) ? activeUrls.contains(String(r.dropFirst(Self.byUrl.count))) : activeTags.contains(r)
        }
    }

    /// Forgets everything (checks only).
    func reset() {
        lock.lock(); defer { lock.unlock() }
        activeTags = []; activeUrls = []; savedUrls = []; seen = [:]; tick = 0
    }
}

/// Answers requests `BlockedImageGate` refuses with a local 403, so a blocked image never leaves
/// the phone. Installed on `HTTP.session`.
public final class BlockedImageURLProtocol: URLProtocol {
    public override class func canInit(with request: URLRequest) -> Bool {
        guard let url = request.url?.absoluteString else { return false }
        return BlockedImageGate.shared.refuses(url)
    }

    public override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    public override func startLoading() {
        let url = request.url ?? URL(string: "about:blank")!
        let response = HTTPURLResponse(url: url, statusCode: 403, httpVersion: "HTTP/1.1", headerFields: ["X-Rotato": "Blocked by a Never tag"])!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: Data())
        client?.urlProtocolDidFinishLoading(self)
    }

    public override func stopLoading() {}
}

/// Heads-up after `tag` is set to Never: saved images carrying it stay in the Library and keep
/// rotating (that's the user's call), so say how many there are. nil when there are none.
public func savedWithNeverTagNotice(_ tag: String, db: RotatoDatabase = .shared) -> String? {
    let key = normalizeTag(tag)
    guard !key.isEmpty else { return nil }
    var seen = Set<String>()
    let count = db.read(DataFiles.entries)
        .filter { seen.insert($0.fullUrl.ifBlank("\($0.source):\($0.sourceId)")).inserted }
        .filter { $0.tags.contains { normalizeTag($0) == key } }
        .count
    guard count > 0 else { return nil }
    let label = tag.trimmingCharacters(in: .whitespaces).replacingOccurrences(of: "_", with: " ")
    return count == 1
        ? "1 saved image in your Library is tagged \"\(label)\". It stays there and in rotation."
        : "\(count) saved images in your Library are tagged \"\(label)\". They stay there and in rotation."
}

/// What Discover has learned without being told: saves and sets nudge an image's tags up, skips
/// and blocks nudge them down, and older signals fade. Drives the "For you" ordering.
public enum LearnedTaste {
    public enum Signal: Double, Sendable {
        case setWallpaper = 3, saved = 2, downloaded = 1.5, skipped = -1, blocked = -3
    }

    static let decay = 0.985
    static let maxWeight = 20.0
    static let maxTags = 600

    public static func record(_ tags: [String], _ signal: Signal, db: RotatoDatabase = .shared) {
        let normalized = Array(Set(tags.map(normalizeTag).filter { !$0.isEmpty }))
        guard !normalized.isEmpty else { return }
        // Spread the signal so a 40-tag post doesn't outweigh a 5-tag one.
        let perTag = signal.rawValue / Double(normalized.count).squareRoot()
        db.update(DataFiles.state) { s in
            var w = s.learnedWeights.mapValues { $0 * decay }
            for t in normalized { w[t] = min(max((w[t] ?? 0) + perTag, -maxWeight), maxWeight) }
            let kept = w.filter { abs($0.value) >= 0.05 }.sorted { abs($0.value) > abs($1.value) }.prefix(maxTags)
            s.learnedWeights = Dictionary(uniqueKeysWithValues: kept.map { ($0.key, $0.value) })
        }
    }

    /// Ranking score: learned tag affinity plus a bonus for resolutions that look good as wallpaper.
    public static func score(_ wp: Wallpaper, weights: [String: Double]) -> Double {
        let tags = wp.tags.map(normalizeTag)
        let affinity = (tags.isEmpty || weights.isEmpty) ? 0
            : tags.reduce(0) { $0 + (weights[$1] ?? 0) } / Double(tags.count).squareRoot()
        let longSide = wp.dimensions.map { max($0.width, $0.height) } ?? 0
        let resBonus: Double = switch longSide {
        case 3840...: 1.2
        case 2560...: 0.7
        case 1920...: 0.3
        case 1...999: -0.8
        default: 0
        }
        return affinity + resBonus
    }
}

/// Fills a collection from the enabled sources (FillHelper on Android).
public struct CollectionFiller: Sendable {
    public let db: RotatoDatabase

    public init(db: RotatoDatabase = .shared) { self.db = db }

    /// Adds up to `count` wallpapers matching `tags`. Returns how many were added.
    public func fill(
        listId: String, tags: String, count: Int, pluginId: String? = nil, instanceId: String? = nil,
        matchAny: Bool = false, nsfwOverride: Bool? = nil,
        minResolution: MinResolution = .ANY, aspectRatio: AspectRatio = .ANY
    ) async -> Int {
        let manifests = PluginCatalog(db: db).installed
        let settings = db.read(DataFiles.settings)
        let globalNsfw = settings.effectiveNsfw
        let blocklist = ContentBlocklist.load(db: db, nsfw: globalNsfw)
        func manifest(_ s: SourceConfig) -> PluginManifest? {
            manifests.first { $0.id.caseInsensitiveCompare(s.pluginId) == .orderedSame }
        }
        // Global NSFW is a ceiling: overrides can force SFW but never re-enable NSFW.
        func nsfw(_ s: SourceConfig) -> Bool { globalNsfw && s.nsfwEnabled != false && nsfwOverride != false }
        let candidates = SourcesRepository(db: db).sources.filter { s in
            guard s.enabled else { return false }
            if let pluginId, s.pluginId != pluginId { return false }
            if let instanceId, s.instanceId != instanceId { return false }
            guard let m = manifest(s), blocklist.allowsSource(m) else { return false }
            return PluginExecutor.canServe(m, nsfw: nsfw(s), source: s)
        }.shuffled()
        guard !candidates.isEmpty else { return 0 }

        var filters = settings.filters
        filters.minResolution = minResolution
        filters.aspectRatio = aspectRatio
        filters.matchAny = matchAny
        filters.videoOnly = false
        filters.serverExcludeTags = Array(blocklist.tags).shuffled()
        let repo = CollectionsRepository(db: db)
        var added = 0
        for _ in 0..<15 where added < count {
            var addedThisRound = 0
            for s in candidates where added < count {
                guard let m = manifest(s) else { continue }
                let page = await PluginExecutor.fetchPage(FetchRequest(
                    manifest: m, source: s, query: tags.trimmingCharacters(in: .whitespaces),
                    nsfw: nsfw(s), filters: filters, limit: count - added + 5
                ))
                for wp in page where added < count && !blocklist.blocks(wp) {
                    if repo.add(wp, to: listId) { added += 1; addedThisRound += 1 }
                }
            }
            if addedThisRound == 0 { break }
        }
        return added
    }
}
