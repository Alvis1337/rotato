import Foundation

/// A booru tag and how many posts carry it.
public struct TagMatch: Hashable, Sendable, Identifiable {
    public let name: String
    public let postCount: Int
    public var id: String { name }

    public init(name: String, postCount: Int) { self.name = name; self.postCount = postCount }

    /// "my_hero_academia" → "My Hero Academia".
    public var label: String {
        name.replacingOccurrences(of: "_", with: " ").split(separator: " ")
            .map { w in w.prefix(1).uppercased() + w.dropFirst() }.joined(separator: " ")
    }
}

/// Turns a MAL show into the tags image sites actually use (AnimeTagResolver on Android).
/// Booru sites tag a series once (no "3rd Season", no subtitles), often under a name that
/// differs from MAL's, so the English title, MAL's title and its synonyms are cleaned up and
/// looked up as series tags (aliases included) on Danbooru, whose tag names the other boorus
/// largely share; the Japanese title is matched against the "other names" on Danbooru's wiki.
public enum AnimeTagResolver {
    static let categoryCopyright = 3
    public static let categoryCharacter = 4

    private static let seasonSuffix = try! NSRegularExpression(
        pattern: "(?i)(?:\\s+|\\s*[:\\-–]\\s*)(the\\s+)?(\\d+(st|nd|rd|th)\\s+season|season\\s*\\d+|s\\d+|part\\s*\\d+|cour\\s*\\d+|" +
            "final\\s+season|the\\s+final|the\\s+movie|movie|film|ova|specials?|recap|ii+|iv|\\d+)\\s*$"
    )
    /// Japanese season markers at the end: "第2期", "第3シーズン", "ファイナルシーズン", "完結編".
    private static let jaSeasonSuffix = try! NSRegularExpression(
        pattern: "\\s*(第?[0-9０-９一二三四五六七八九十]+(期|シーズン|クール|章|部)|ファイナルシーズン|最終章|完結編|続編|特別編|OVA|総集編)\\s*$"
    )
    /// "劇場版" (the movie) leads the title rather than following it.
    private static let jaMoviePrefix = try! NSRegularExpression(pattern: "^\\s*劇場版\\s*")

    static func replace(_ re: NSRegularExpression, in s: String, with t: String = "") -> String {
        re.stringByReplacingMatches(in: s, range: NSRange(s.startIndex..., in: s), withTemplate: t)
    }

    static func stripAccents(_ s: String) -> String {
        String(String.UnicodeScalarView(s.decomposedStringWithCanonicalMapping.unicodeScalars.filter {
            $0.properties.generalCategory != .nonspacingMark
        }))
    }

    static func isLatin(_ s: String) -> Bool {
        s.unicodeScalars.allSatisfy { $0.value <= 0x24F } && s.contains { $0.isLetter || $0.isNumber }
    }

    static func hasJapanese(_ s: String) -> Bool {
        s.unicodeScalars.contains { u in
            (0x3040...0x30FF).contains(u.value) || (0x4E00...0x9FFF).contains(u.value) ||
                (0x3400...0x4DBF).contains(u.value) || (0xFF66...0xFF9F).contains(u.value)
        }
    }

    /// Title variants worth looking up as tags, most specific first, without season/part
    /// suffixes. English and romaji only: tag names are ASCII.
    public static func candidateQueries(_ entry: MalAnimeEntry) -> [String] {
        let titles = ([entry.englishTitle, entry.title] + entry.synonyms)
            .map(stripAccents).filter { !$0.isBlank && isLatin($0) }
        var out: [String] = []
        func add(_ s: String) { if s.count >= 2 && !out.contains(s) { out.append(s) } }
        let punct = try! NSRegularExpression(pattern: "[\"'’!?.,]")
        for t in titles {
            var base = t
            for _ in 0..<3 { base = replace(seasonSuffix, in: base) }
            let beforeColon = (base.split(separator: ":", maxSplits: 1, omittingEmptySubsequences: false).first.map(String.init) ?? base)
                .trimmingCharacters(in: .whitespaces)
            for v in [base, beforeColon] { add(normalizeBooruQuery(replace(punct, in: v))) }
        }
        // The titles as they are, in case a suffix was really part of the name ("Mob Psycho 100").
        for t in titles { add(normalizeBooruQuery(t)) }
        return out
    }

    /// The romaji title cleaned the same way, searched when no tag was found.
    public static func fallbackQuery(_ entry: MalAnimeEntry) -> String {
        var romaji = entry
        romaji.englishTitle = ""; romaji.synonyms = []
        return candidateQueries(romaji).first ?? candidateQueries(entry).first ?? normalizeBooruQuery(entry.title)
    }

    /// Japanese-script names of `entry`, with and without season suffixes.
    public static func japaneseNames(_ entry: MalAnimeEntry) -> [String] {
        let names = ([entry.japaneseTitle] + entry.synonyms + [entry.title])
            .map { $0.precomposedStringWithCompatibilityMapping.trimmingCharacters(in: .whitespaces) }
            .filter { !$0.isEmpty && hasJapanese($0) }
        var out: [String] = []
        func add(_ s: String) { if !s.isEmpty && !out.contains(s) { out.append(s) } }
        let brackets = try! NSRegularExpression(pattern: "[【】「」『』]")
        for n in names {
            add(n)
            var base = replace(jaMoviePrefix, in: n)
            for _ in 0..<2 { base = replace(jaSeasonSuffix, in: base).trimmingCharacters(in: .whitespaces) }
            add(base)
            add(replace(brackets, in: base).trimmingCharacters(in: .whitespaces))
            let first = base.split(whereSeparator: { "～~〜 　".contains($0) }).first.map(String.init)?
                .trimmingCharacters(in: .whitespaces) ?? ""
            if first.count >= 2 { add(first) }
        }
        return out
    }

    /// Series tags that match `entry`, best first. Empty when nothing was found.
    public static func seriesTags(_ entry: MalAnimeEntry) async -> [TagMatch] { await find(entry).0 }

    /// The one series tag sites use for `entry`. "" when none matched; nil when a lookup failed.
    public static func resolveSeriesTag(_ entry: MalAnimeEntry) async -> String? {
        let (found, failed) = await find(entry)
        if let best = found.first { return best.name }
        return failed ? nil : ""
    }

    static func find(_ entry: MalAnimeEntry) async -> ([TagMatch], Bool) {
        var found: [String: TagMatch] = [:]
        var order: [String] = []
        var failed = false
        func keep(_ hits: [TagMatch]) { for m in hits where found[m.name] == nil { found[m.name] = m; order.append(m.name) } }
        for q in candidateQueries(entry).prefix(6) {
            // Exact name or alias first, then a prefix match ("one_piece" → "one_piece_(anime)").
            for pattern in [q, "\(q)*"] {
                if let hits = await lookup(pattern, category: categoryCopyright) { keep(hits) } else { failed = true }
            }
            if found.values.contains(where: { $0.postCount >= 200 }) { break }
        }
        if !found.values.contains(where: { $0.postCount >= 200 }) {
            for name in japaneseNames(entry).prefix(4) {
                guard let hits = await byJapaneseName(name) else { failed = true; continue }
                keep(hits)
                if !hits.isEmpty { break }
            }
        }
        let best = order.compactMap { found[$0] }.filter { $0.postCount > 0 }.sorted { $0.postCount > $1.postCount }.prefix(5)
        return (Array(best), failed && best.isEmpty)
    }

    /// Copyright tags whose Danbooru wiki lists `name` among its other names.
    static func byJapaneseName(_ name: String) async -> [TagMatch]? {
        let url = "https://danbooru.donmai.us/wiki_pages.json?search[other_names_match]=\(name.urlEncoded)" +
            "&search[is_deleted]=false&limit=5&only=title"
        guard let arr = await getArray(url) else { return nil }
        var out: [TagMatch] = []
        for title in arr.map({ $0.str("title") }) where !title.isEmpty {
            out += await lookup(title, category: categoryCopyright) ?? []
        }
        return out
    }

    /// Search queries for MAL shows, by MAL title: each show's series tag where known, else its
    /// cleaned romaji title. Unknown shows are looked up first, waiting at most `waitMs`; the
    /// rest keep resolving in the background and are used next time.
    public static func queriesFor(_ entries: [MalAnimeEntry], db: RotatoDatabase = .shared, waitMs: Int = 4000) async -> [String: String] {
        let known = db.read(DataFiles.mal).seriesTags
        var seen = Set<String>()
        let candidates = entries.filter { known[$0.title] == nil && seen.insert($0.title).inserted }
        let todo = await inFlight.claim(candidates)
        if !todo.isEmpty {
            let job = Task.detached {
                // A few at a time: Danbooru limits how fast anonymous clients may ask.
                for start in stride(from: 0, to: todo.count, by: 3) {
                    let batch = Array(todo[start..<min(start + 3, todo.count)])
                    let results = await withTaskGroup(of: (MalAnimeEntry, String?).self) { g in
                        for e in batch { g.addTask { (e, await resolveSeriesTag(e)) } }
                        var r: [(MalAnimeEntry, String?)] = []
                        for await x in g { r.append(x) }
                        return r
                    }
                    var found: [String: String] = [:]
                    for (e, tag) in results {
                        // "Nothing found" is only final once the Japanese title was tried too.
                        if let tag, !tag.isEmpty || !e.japaneseTitle.isBlank { found[e.title] = tag }
                    }
                    if !found.isEmpty { db.update(DataFiles.mal) { $0.seriesTags.merge(found) { _, b in b } } }
                }
                await inFlight.release(todo.map(\.title))
            }
            await waitAtMost(waitMs, for: job)
        }
        let tags = db.read(DataFiles.mal).seriesTags
        return Dictionary(entries.map { e in
            let t = tags[e.title] ?? ""
            return (e.title, t.isEmpty ? fallbackQuery(e) : t)
        }, uniquingKeysWith: { a, _ in a })
    }

    /// Search for a MAL collection. Collections saved with MAL's raw title as their query now
    /// search the show's series tag; a tag the user picked, and picked characters, are kept.
    public static func managedQuery(_ config: MalCollectionConfig, db: RotatoDatabase = .shared) async -> String {
        let saved = config.booruQuery
        let rawTitle = normalizeBooruQuery(config.animeTitle)
        if !config.characterTags.isEmpty || (!config.animeQuery.isBlank && normalizeBooruQuery(config.animeQuery) != rawTitle) { return saved }
        let entry = db.read(DataFiles.mal).entries.first { $0.title == config.animeTitle } ?? MalAnimeEntry(title: config.animeTitle)
        let q = await queriesFor([entry], db: db, waitMs: 8000)[entry.title] ?? ""
        return q.isEmpty ? saved : q
    }

    /// The most-drawn characters of a series tag.
    public static func characters(_ seriesTag: String, limit: Int = 16) async -> [TagMatch] {
        let url = "https://danbooru.donmai.us/related_tag.json?query=\(seriesTag.urlEncoded)&category=\(categoryCharacter)&limit=\(limit)"
        guard let (data, _) = await HTTP.data(url, headers: headers),
              let json = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else { return [] }
        var out: [TagMatch] = []
        if let related = json.objs("related_tags") {
            for r in related {
                guard let tag = r.obj("tag") else { continue }
                if tag["category"] != nil && tag.int("category") != categoryCharacter { continue }
                out.append(TagMatch(name: tag.str("name"), postCount: tag.int("post_count")))
            }
        } else if let tags = json["tags"] as? [[Any]] {
            // Older response shape: "tags": [["name", count], ...]
            for pair in tags where pair.count >= 2 {
                out.append(TagMatch(name: "\(pair[0])", postCount: (pair[1] as? NSNumber)?.intValue ?? 0))
            }
        }
        var seen = Set<String>()
        return Array(out.filter { !$0.name.isEmpty && seen.insert($0.name).inserted }.prefix(limit))
    }

    /// Tag autocomplete for a typed name (characters by default). Danbooru names characters
    /// family name first with long vowels spelled out ("kamado_tanjirou"), so English-order or
    /// short-vowel typing and Japanese script are matched too.
    public static func search(_ text: String, category: Int? = categoryCharacter) async -> [TagMatch] {
        let typed = text.precomposedStringWithCompatibilityMapping.trimmingCharacters(in: .whitespaces)
        if hasJapanese(typed) {
            guard typed.count >= 2 else { return [] }
            let url = "https://danbooru.donmai.us/wiki_pages.json?search[other_names_match]=\((typed + "*").urlEncoded)" +
                "&search[is_deleted]=false&limit=8&only=title"
            let titles = (await getArray(url) ?? []).map { $0.str("title") }.filter { !$0.isEmpty }
            var out: [TagMatch] = []
            for t in titles { out += await lookup(t, category: category, limit: 1) ?? [] }
            return dedupe(out).sorted { $0.postCount > $1.postCount }
        }
        let q = normalizeBooruQuery(stripAccents(typed))
        guard q.count >= 2 else { return [] }
        let direct = await lookup("\(q)*", category: category, limit: 8) ?? []
        let words = q.split(separator: "_").map(String.init).filter { !$0.isEmpty }
        if !direct.isEmpty || words.count != 2 || words.contains(where: { $0.contains("*") }) { return direct }
        // Two names: swap the order and let each run on ("tanjiro" → "tanjirou").
        let swapped = await lookup("\(words[1])*_\(words[0])*", category: category, limit: 8) ?? []
        let same = await lookup("\(words[0])*_\(words[1])*", category: category, limit: 8) ?? []
        return Array(dedupe(swapped + same).sorted { $0.postCount > $1.postCount }.prefix(8))
    }

    private static func dedupe(_ m: [TagMatch]) -> [TagMatch] {
        var seen = Set<String>()
        return m.filter { seen.insert($0.name).inserted }
    }

    static let headers = ["User-Agent": "Rotato/1.0"]

    /// Matching tags, or nil when Danbooru couldn't be reached.
    static func lookup(_ pattern: String, category: Int?, limit: Int = 5) async -> [TagMatch]? {
        let cat = category.map { "&search[category]=\($0)" } ?? ""
        let url = "https://danbooru.donmai.us/tags.json?search[name_or_alias_matches]=\(pattern.urlEncoded)\(cat)" +
            "&search[hide_empty]=true&search[order]=count&limit=\(limit)"
        guard let arr = await getArray(url) else { return nil }
        return arr.map { TagMatch(name: $0.str("name"), postCount: $0.int("post_count")) }.filter { !$0.name.isEmpty }
    }

    private static func getArray(_ url: String) async -> [[String: Any]]? {
        guard let (data, _) = await HTTP.data(url, headers: headers) else { return nil }
        return ((try? JSONSerialization.jsonObject(with: data)) as? [Any])?.compactMap { $0 as? [String: Any] } ?? []
    }

    /// Titles being looked up right now, so overlapping feed loads don't ask twice.
    private static let inFlight = InFlight()

    actor InFlight {
        private var titles = Set<String>()
        func claim(_ entries: [MalAnimeEntry]) -> [MalAnimeEntry] {
            let free = entries.filter { !titles.contains($0.title) }
            titles.formUnion(free.map(\.title))
            return free
        }
        func release(_ done: [String]) { titles.subtract(done) }
    }
}

/// Waits for `job` or `ms` milliseconds, whichever comes first; the job keeps running.
func waitAtMost(_ ms: Int, for job: Task<Void, Never>) async {
    let once = OnceFlag()
    await withCheckedContinuation { (c: CheckedContinuation<Void, Never>) in
        Task { await job.value; if once.claim() { c.resume() } }
        Task { try? await Task.sleep(nanoseconds: UInt64(ms) * 1_000_000); if once.claim() { c.resume() } }
    }
}

final class OnceFlag: @unchecked Sendable {
    private let lock = NSLock()
    private var done = false
    func claim() -> Bool {
        lock.lock(); defer { lock.unlock() }
        if done { return false }
        done = true
        return true
    }
}
