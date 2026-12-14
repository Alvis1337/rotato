import Foundation

public enum NoResultsReason: Sendable {
    case noSources
    case searchEmpty
    case exhausted
    /// Every enabled source is one strict Never filtering skips (no tags to check).
    case onlyUntaggedSources
}

/// How a source fared in this session (SourceHealth on Android).
public struct SourceHealth: Sendable, Hashable, Identifiable {
    public let id: String
    public var name: String
    public var fetches = 0
    public var successes = 0
    public var lastError: String?
    public var lastSuccess: Date?
}

/// Builds the Discover feed (BrainrotViewModel.loadMore on Android):
///  1. Queries are computed once per session per source, so pages stay cached between loads.
///  2. Every (source, query) page is fetched in parallel into a shuffled cache.
///  3. Batches drain round-robin from the caches, skipping seen, blocked and blacklisted posts.
///  4. Each batch is ordered by tag tiers and, for "For you", by learned taste.
public actor DiscoverFeed {
    public struct Batch: Sendable {
        public let items: [Wallpaper]
        public let endReached: Bool
        public let noResults: NoResultsReason?
    }

    struct Request {
        let source: SourceConfig
        let manifest: PluginManifest
        let queries: [String]
        let nsfw: Bool
    }

    private let db: RotatoDatabase
    private var requests: [Request]?
    private var caches: [String: [Wallpaper]] = [:]
    private var drainOrder: [String] = []
    private var drainCursor = 0
    /// Shown in this feed since the last reset: never served twice.
    private var displayed: Set<String> = []
    /// Shown before (earlier sessions, or before a refresh): kept out while there's anything
    /// else, and only used to top up a batch that would otherwise come up short.
    private var seenBefore: Set<String> = []
    private var consecutiveEmpty = 0
    private var generation = 0
    public private(set) var query = ""
    public private(set) var health: [String: SourceHealth] = [:]
    public private(set) var hasItems = false
    /// Names of enabled sources strict Never filtering is skipping right now.
    public private(set) var strictSkipped: [String] = []
    /// "Include them anyway": untagged sources join this session despite strict mode.
    public private(set) var includeUntagged = false
    private var requestsStrict = false
    /// Blocked tags in a shuffled order, kept while the set is unchanged, so each site gets a
    /// different slice of a long list over time but pages stay consistent.
    private var serverExcludeOrder: (Set<String>, [String]) = ([], [])

    public init(db: RotatoDatabase = .shared) {
        self.db = db
        seenBefore = Set(db.read(DataFiles.state).seenKeys)
    }

    /// Starts over with `query` ("" for the general feed). Seen history is cleared, as on Android.
    public func reset(query: String) {
        self.query = query.trimmingCharacters(in: .whitespacesAndNewlines)
        generation += 1
        requests = nil
        caches = [:]
        drainOrder = []
        drainCursor = 0
        // Keep the seen history: clearing it on every reset put the same posts straight back.
        seenBefore.formUnion(displayed)
        displayed = []
        consecutiveEmpty = 0
        hasItems = false
    }

    /// Lets sources without tags back in for this session even though strict mode is on.
    public func setIncludeUntagged(_ include: Bool) {
        guard include != includeUntagged else { return }
        includeUntagged = include
        requests = nil
        caches = [:]
    }

    /// Marks a post as shown elsewhere (undo, restored items) so it isn't served again.
    public func markDisplayed(_ keys: [String]) { displayed.formUnion(keys) }

    /// Loads the next batch. `initial` asks for a double batch to fill the first screen.
    public func next(initial: Bool) async -> Batch {
        let settings = db.read(DataFiles.settings)
        let state = db.read(DataFiles.state)
        let nsfw = settings.effectiveNsfw
        let target = settings.discoverBatchSize * (initial ? 2 : 1)
        let gen = generation

        // Never tags from both tiers always apply, whatever the NSFW mode.
        let base = ContentBlocklist.load(db: db, nsfw: nsfw)
        // Active interest profiles: their excludes join the blocklist, their includes rank first.
        let profiles = state.interestProfiles.filter(\.isActive)
        let profileExcludes = Set(profiles.flatMap(\.excludeTags).map(normalizeTag).filter { !$0.isEmpty })
        let profileIncludes = Set(profiles.flatMap(\.includeTags).map(normalizeTag).filter { !$0.isEmpty })
        let blocklist = profileExcludes.isEmpty ? base
            : ContentBlocklist(tags: base.tags.union(profileExcludes), urls: base.urls, skipsUntaggedSources: base.skipsUntaggedSources)
        let strict = blocklist.skipsUntaggedSources && !includeUntagged
        if requests == nil || requestsStrict != strict {
            requests = buildRequests(settings: settings, strict: strict)
            requestsStrict = strict
            caches = [:]
        }
        guard let requests, !requests.isEmpty else {
            let reason: NoResultsReason = strictSkipped.isEmpty ? .noSources : .onlyUntaggedSources
            return Batch(items: [], endReached: true, noResults: reason)
        }

        var tiers = state.sfwTagTiers
        if nsfw { tiers.merge(state.nsfwTagTiers) { _, b in b } }
        let boost = Set(tiers.filter { $0.value == .LOVE || $0.value == .LIKE }.map(\.key)).union(profileIncludes)
        let demote = Set(tiers.filter { $0.value == .DISLIKE }.map(\.key))
        // Strict filters discard most of a page, so fetch more candidates per call.
        var f = settings.filters
        if serverExcludeOrder.0 != blocklist.tags { serverExcludeOrder = (blocklist.tags, Array(blocklist.tags).shuffled()) }
        f.serverExcludeTags = serverExcludeOrder.1
        let fetchLimit = (f.aspectRatio != .ANY || f.minResolution != .ANY || f.videoOnly) ? 200 : 100

        var items: [Wallpaper] = []
        var skipped = 0
        // Seen-before posts that turned up, held back for topping up a short batch.
        var held: [Wallpaper] = []
        for round in 0..<3 where items.count < target {
            await fillCaches(requests, filters: f, limit: fetchLimit, generation: gen)
            guard gen == generation else { return Batch(items: [], endReached: false, noResults: nil) }
            while items.count < target, let wp = drainOne() {
                if displayed.contains(wp.key) { skipped += 1; if skipped >= 200 { break }; continue }
                // Blocked and NSFW posts don't count toward the run of repeats: a long Never list
                // used to end the feed early.
                if blocklist.blocks(wp) { continue }
                // With NSFW off nothing fetched as NSFW is ever shown, whatever cache it came from.
                if !nsfw && wp.isNsfw { continue }
                if f.videoOnly && !wp.isVideo { continue }
                // Not counted toward the skip limit, so the fresh posts further down are reached.
                if seenBefore.contains(wp.key) { if held.count < 200 { held.append(wp) }; continue }
                skipped = 0
                displayed.insert(wp.key)
                items.append(wp)
            }
            // Still short: clear the caches so the next round fetches fresh random pages.
            if round < 2 && items.count < target { caches = [:] }
        }
        // A narrow search that has run out of new posts tops up with ones seen before.
        for wp in held where items.count < target && !displayed.contains(wp.key) {
            displayed.insert(wp.key)
            items.append(wp)
        }

        if items.isEmpty {
            if !hasItems {
                return Batch(items: [], endReached: true, noResults: query.isEmpty ? .exhausted : .searchEmpty)
            }
            // Two empty pages in a row with content showing: the filters are too tight to find more.
            consecutiveEmpty += 1
            if consecutiveEmpty >= 2 { consecutiveEmpty = 0; return Batch(items: [], endReached: true, noResults: nil) }
            caches = [:]
            return Batch(items: [], endReached: false, noResults: nil)
        }

        consecutiveEmpty = 0
        hasItems = true
        let ordered = order(items, boost: boost, demote: demote, forYou: settings.forYouEnabled && query.isEmpty, weights: state.learnedWeights)
        let keys = items.map(\.key)
        db.update(DataFiles.state) { s in
            s.seenKeys += keys
            if s.seenKeys.count > RotatoState.seenCap { s.seenKeys.removeFirst(s.seenKeys.count - RotatoState.seenCap) }
        }
        return Batch(items: ordered, endReached: false, noResults: nil)
    }

    // MARK: Steps

    func buildRequests(settings: RotatoSettings, strict: Bool = false) -> [Request] {
        let manifests = PluginCatalog(db: db).installed
        let nsfw = settings.effectiveNsfw
        var skipped: [String] = []
        let built: [Request] = SourcesRepository(db: db).sources.filter(\.enabled).compactMap { s in
            guard let m = manifests.first(where: { $0.id.caseInsensitiveCompare(s.pluginId) == .orderedSame }) else { return nil }
            if m.requiresCredentials && (s.apiKey.isBlank || (m.needsApiUser && s.apiUser.isBlank)) { return nil }
            // Global NSFW is a ceiling: a source can opt out, never back in.
            let effective = nsfw && s.nsfwEnabled != false
            guard PluginExecutor.canServe(m, nsfw: effective, source: s) else { return nil }
            // Strict Never filtering: posts here carry no tags to check, so the source sits out.
            if strict && !m.carriesTags {
                skipped.append(m.isMultiInstance && !s.instanceId.isEmpty ? "r/\(s.instanceId)" : m.name)
                return nil
            }
            var queries = [query.isEmpty ? s.tags.trimmingCharacters(in: .whitespaces) : query]
            // Searches with more tags than a source allows would fail there, so skip it.
            if m.maxTagCount != Int.max {
                queries = queries.filter { $0.split(whereSeparator: \.isWhitespace).count <= m.maxTagCount }
            }
            guard !queries.isEmpty else { return nil }
            return Request(source: s, manifest: m, queries: queries, nsfw: effective)
        }
        strictSkipped = skipped
        return built
    }

    private func cacheKey(_ s: SourceConfig, _ q: String) -> String { "\(s.pluginId):\(s.instanceId):\(q)" }

    /// Fetches every empty (source, query) cache in parallel.
    private func fillCaches(_ requests: [Request], filters: DiscoverFilters, limit: Int, generation gen: Int) async {
        var jobs: [(String, FetchRequest, SourceConfig, String)] = []
        for r in requests {
            let prefix = "\(r.manifest.id.lowercased()):"
            let excludes = Set(displayed.filter { $0.hasPrefix(prefix) }.map { String($0.dropFirst(prefix.count)) })
            for q in r.queries {
                let key = cacheKey(r.source, q)
                if !(caches[key]?.isEmpty ?? true) { continue }
                let fr = FetchRequest(manifest: r.manifest, source: r.source, query: q, exclude: excludes, nsfw: r.nsfw, filters: filters, limit: limit)
                jobs.append((key, fr, r.source, r.manifest.name))
            }
        }
        guard !jobs.isEmpty else { return }
        let results = await withTaskGroup(of: (String, [Wallpaper]).self) { group in
            for (key, fr, _, _) in jobs { group.addTask { (key, await PluginExecutor.fetchPage(fr)) } }
            var out: [String: [Wallpaper]] = [:]
            for await (k, page) in group { out[k] = page }
            return out
        }
        guard gen == generation else { return }
        for (key, _, source, name) in jobs {
            let page = results[key] ?? []
            recordHealth(source, name: name, ok: !page.isEmpty)
            if !page.isEmpty { caches[key] = page.shuffled() }
        }
        drainOrder = caches.keys.sorted().shuffled()
        drainCursor = 0
    }

    /// One post from the next non-empty cache, round-robin, so sources interleave.
    private func drainOne() -> Wallpaper? {
        let order = drainOrder.filter { !(caches[$0]?.isEmpty ?? true) }
        guard !order.isEmpty else { return nil }
        let key = order[drainCursor % order.count]
        drainCursor += 1
        return caches[key]?.popLast()
    }

    /// How hard taste pulls a batch's order: one standard deviation above average is about e
    /// times as likely to lead.
    static let tastePull = 1.0

    /// Orders a batch so taste leads without fixing the order. Each item's taste score (loved or
    /// disliked tags, plus "For you" when on) is standardised across the batch and drawn against
    /// Gumbel noise, which samples the order in proportion to exp(score): a strong match is
    /// likely near the top, never guaranteed. Sorting the raw scores with a little jitter gave the
    /// same favourites in the same order every time.
    func order(_ items: [Wallpaper], boost: Set<String>, demote: Set<String>, forYou: Bool, weights: [String: Double]) -> [Wallpaper] {
        guard items.count > 1 else { return items }
        let raw = items.map { wp -> Double in
            var score = 0.0
            if wp.hasAnyTag(boost) { score += 2 } else if wp.hasAnyTag(demote) { score -= 2 }
            if forYou { score += LearnedTaste.score(wp, weights: weights) }
            return score
        }
        let mean = raw.reduce(0, +) / Double(raw.count)
        let sd = (raw.map { ($0 - mean) * ($0 - mean) }.reduce(0, +) / Double(raw.count)).squareRoot()
        guard sd > 1e-9 else { return items.shuffled() }
        // Keys are drawn once per item, so the sort's comparisons stay consistent.
        let keyed = items.indices.map { i -> (Wallpaper, Double) in
            let u = Double.random(in: Double.ulpOfOne..<1)
            return (items[i], (raw[i] - mean) / sd * Self.tastePull - log(-log(u)))
        }
        return keyed.sorted { $0.1 > $1.1 }.map(\.0)
    }

    private func recordHealth(_ s: SourceConfig, name: String, ok: Bool) {
        let id = s.instanceId.isEmpty ? s.pluginId : "\(s.pluginId):\(s.instanceId)"
        var h = health[id] ?? SourceHealth(id: id, name: s.instanceId.isEmpty ? name : "r/\(s.instanceId)")
        h.fetches += 1
        if ok { h.successes += 1; h.lastSuccess = Date(); h.lastError = nil } else { h.lastError = "No results" }
        health[id] = h
    }
}
