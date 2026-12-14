import Foundation

/// One show from the user's MyAnimeList (MalAnimeEntry on Android). `title` is MAL's main,
/// usually romaji, title. The JSON keys match what the Android app stores.
public struct MalAnimeEntry: Codable, Hashable, Identifiable, Sendable {
    public var title: String
    public var score: Int
    public var englishTitle: String
    public var synonyms: [String]
    public var picture: String
    public var status: String
    public var year: Int
    public var mediaType: String
    /// MAL's Japanese title (kanji/kana, e.g. "進撃の巨人").
    public var japaneseTitle: String

    public var id: String { title }

    public init(
        title: String, score: Int = 0, englishTitle: String = "", synonyms: [String] = [], picture: String = "",
        status: String = "", year: Int = 0, mediaType: String = "", japaneseTitle: String = ""
    ) {
        self.title = title; self.score = score; self.englishTitle = englishTitle; self.synonyms = synonyms
        self.picture = picture; self.status = status; self.year = year; self.mediaType = mediaType
        self.japaneseTitle = japaneseTitle
    }

    /// The name people know it by: English when MAL has one.
    public var displayTitle: String { englishTitle.isBlank ? title : englishTitle }
    /// MAL's title, shown under `displayTitle` when they differ.
    public var originalTitle: String? {
        englishTitle.isBlank || title.caseInsensitiveCompare(englishTitle) == .orderedSame ? nil : title
    }
    public var hasDetails: Bool { !picture.isBlank || !englishTitle.isBlank || !status.isBlank }

    enum CodingKeys: String, CodingKey {
        case title, score, englishTitle = "en", synonyms = "syn", picture = "pic", status, year, mediaType = "type", japaneseTitle = "ja"
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        title = try c.decode(String.self, forKey: .title)
        score = c.value(.score, 0)
        englishTitle = c.value(.englishTitle, "")
        synonyms = c.value(.synonyms, [])
        picture = c.value(.picture, "")
        status = c.value(.status, "")
        year = c.value(.year, 0)
        mediaType = c.value(.mediaType, "")
        japaneseTitle = c.value(.japaneseTitle, "")
    }
}

/// Human label for a MAL list status.
public func malStatusLabel(_ status: String) -> String {
    switch status {
    case "watching": "Watching"
    case "completed": "Completed"
    case "on_hold": "On hold"
    case "dropped": "Dropped"
    case "plan_to_watch": "Plan to watch"
    default: status.replacingOccurrences(of: "_", with: " ").capitalized
    }
}

/// Everything MyAnimeList-related the app keeps (MalPreferences on Android).
public struct MalState: Codable, Sendable {
    public var accessToken = ""
    public var refreshToken = ""
    public var username = ""
    /// A public list read by username, for when signing in isn't possible.
    public var publicUsername = ""
    public var codeVerifier = ""
    public var entries: [MalAnimeEntry] = []
    /// MAL title → the series tag image sites use for it ("" = none found).
    public var seriesTags: [String: String] = [:]
    public var filterStatuses: [String] = MalState.defaultStatuses
    public var filterMinScore = 0
    public var lastFetchMs: Int64 = 0
    /// A client ID the user entered, used when the app wasn't built with one.
    public var customClientId = ""

    public static let defaultStatuses = ["completed", "watching"]
    public static let allStatuses = ["watching", "completed", "on_hold", "dropped", "plan_to_watch"]

    public init() {}

    public var isLoggedIn: Bool { !accessToken.isBlank }
    /// A list can be read: signed in, or a public username given.
    public var isLinked: Bool { isLoggedIn || !publicUsername.isBlank }

    /// Shows that pass the min-score filter: what Discover's MAL feed draws from.
    public var filteredEntries: [MalAnimeEntry] {
        entries.filter { filterMinScore == 0 || $0.score >= filterMinScore }
    }

    enum CodingKeys: String, CodingKey {
        case accessToken, refreshToken, username, publicUsername, codeVerifier, entries, seriesTags
        case filterStatuses, filterMinScore, lastFetchMs, customClientId
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        accessToken = c.value(.accessToken, "")
        refreshToken = c.value(.refreshToken, "")
        username = c.value(.username, "")
        publicUsername = c.value(.publicUsername, "")
        codeVerifier = c.value(.codeVerifier, "")
        entries = (c.optionalValue(.entries) as LossyArray<MalAnimeEntry>?)?.elements ?? []
        seriesTags = c.value(.seriesTags, [:])
        filterStatuses = c.value(.filterStatuses, MalState.defaultStatuses)
        filterMinScore = c.value(.filterMinScore, 0)
        lastFetchMs = c.value(.lastFetchMs, 0)
        customClientId = c.value(.customClientId, "")
    }
}

extension DataFiles {
    public static let mal = DataFile<MalState>("mal.json") { MalState() }
}

public enum MALError: LocalizedError, Sendable {
    case noClientId
    case notSignedIn
    case noStatuses
    case tokenExpired
    case http(String)

    public var errorDescription: String? {
        switch self {
        case .noClientId: "This build has no MyAnimeList client ID. Add yours under MyAnimeList › Client ID."
        case .notSignedIn: "Sign in to MyAnimeList first."
        case .noStatuses: "Pick at least one list status."
        case .tokenExpired: "Your MyAnimeList sign-in expired. Sign in again."
        case .http(let m): m
        }
    }
}

/// MyAnimeList sign-in (OAuth with PKCE) and list reading (MalRepository on Android). Uses the
/// same client ID and `rotato://callback` redirect as the Android app.
public struct MALClient: Sendable {
    public static let redirectURI = "rotato://callback"
    public static let callbackScheme = "rotato"

    public let db: RotatoDatabase

    public init(db: RotatoDatabase = .shared) { self.db = db }

    /// The client ID: the one the app was built with (Info.plist MALClientID), else one the user entered.
    public var clientId: String {
        let custom = db.read(DataFiles.mal).customClientId.trimmingCharacters(in: .whitespaces)
        if !custom.isEmpty { return custom }
        return (Bundle.main.object(forInfoDictionaryKey: "MALClientID") as? String ?? "")
            .trimmingCharacters(in: .whitespaces)
    }

    var clientSecret: String {
        guard db.read(DataFiles.mal).customClientId.isBlank else { return "" }
        return (Bundle.main.object(forInfoDictionaryKey: "MALClientSecret") as? String ?? "").trimmingCharacters(in: .whitespaces)
    }

    public var hasClientId: Bool { !clientId.isEmpty && !clientId.hasPrefix("$(") }

    static func makeVerifier() -> String {
        var bytes = [UInt8](repeating: 0, count: 64)
        for i in bytes.indices { bytes[i] = UInt8.random(in: 0...255) }
        return Data(bytes).base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    /// The sign-in page. A pending verifier is reused, so tapping Connect twice still works.
    public func authURL() throws -> URL {
        guard hasClientId else { throw MALError.noClientId }
        let verifier = db.update(DataFiles.mal) { s -> String in
            if s.codeVerifier.isBlank { s.codeVerifier = Self.makeVerifier() }
            return s.codeVerifier
        }
        var c = URLComponents(string: "https://myanimelist.net/v1/oauth2/authorize")!
        // MAL only implements the "plain" PKCE method.
        c.queryItems = [
            URLQueryItem(name: "response_type", value: "code"),
            URLQueryItem(name: "client_id", value: clientId),
            URLQueryItem(name: "redirect_uri", value: Self.redirectURI),
            URLQueryItem(name: "code_challenge", value: verifier),
            URLQueryItem(name: "code_challenge_method", value: "plain"),
        ]
        return c.url!
    }

    /// The `code` in a `rotato://callback?code=…` URL, if it is one.
    public static func code(in url: URL) -> String? {
        guard url.scheme == callbackScheme, url.host == "callback" else { return nil }
        return URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?.first { $0.name == "code" }?.value
    }

    private func postForm(_ url: String, _ fields: [String: String]) async throws -> [String: Any] {
        var req = URLRequest(url: URL(string: url)!)
        req.httpMethod = "POST"
        req.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
        req.httpBody = fields.map { "\($0.key)=\($0.value.urlEncoded)" }.joined(separator: "&").data(using: .utf8)
        let (data, resp) = try await HTTP.session.data(for: req)
        let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
        guard (200..<300).contains(code) else {
            throw MALError.http("MyAnimeList said \(code): \(String(data: data, encoding: .utf8)?.prefix(200) ?? "")")
        }
        return (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] ?? [:]
    }

    private func authFields(_ base: [String: String]) -> [String: String] {
        var f = base
        f["client_id"] = clientId
        if !clientSecret.isEmpty { f["client_secret"] = clientSecret }
        return f
    }

    /// Trades the sign-in code for tokens, then reads the user's name.
    public func exchange(code: String) async throws {
        let verifier = db.read(DataFiles.mal).codeVerifier
        guard !verifier.isBlank else { throw MALError.http("Sign-in expired. Try again.") }
        let json = try await postForm("https://myanimelist.net/v1/oauth2/token", authFields([
            "grant_type": "authorization_code", "code": code, "redirect_uri": Self.redirectURI, "code_verifier": verifier,
        ]))
        let access = json.str("access_token"), refresh = json.str("refresh_token")
        guard !access.isEmpty else { throw MALError.http("MyAnimeList sent no token.") }
        let name = (try? await username(token: access)) ?? ""
        db.update(DataFiles.mal) { s in
            s.accessToken = access; s.refreshToken = refresh; s.username = name; s.codeVerifier = ""
        }
    }

    private func username(token: String) async throws -> String {
        guard let (data, _) = await HTTP.data("https://api.myanimelist.net/v2/users/@me", headers: ["Authorization": "Bearer \(token)"]),
              let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else { throw MALError.http("No user") }
        return obj.str("name")
    }

    public func refreshToken() async throws -> String {
        let refresh = db.read(DataFiles.mal).refreshToken
        guard !refresh.isBlank else { throw MALError.notSignedIn }
        let json = try await postForm("https://myanimelist.net/v1/oauth2/token", authFields([
            "grant_type": "refresh_token", "refresh_token": refresh,
        ]))
        let access = json.str("access_token")
        guard !access.isEmpty else { throw MALError.tokenExpired }
        let newRefresh = json.str("refresh_token")
        db.update(DataFiles.mal) { s in s.accessToken = access; if !newRefresh.isEmpty { s.refreshToken = newRefresh } }
        return access
    }

    public func signOut() {
        db.update(DataFiles.mal) { s in
            s.accessToken = ""; s.refreshToken = ""; s.username = ""; s.codeVerifier = ""
            s.entries = []; s.seriesTags = [:]; s.lastFetchMs = 0; s.publicUsername = ""
        }
    }

    /// Reads the list (signed in, or a public list by username) and saves it. Returns the shows.
    @discardableResult
    public func fetchList() async throws -> [MalAnimeEntry] {
        let state = db.read(DataFiles.mal)
        guard !state.filterStatuses.isEmpty else { throw MALError.noStatuses }
        let entries: [MalAnimeEntry]
        if state.isLoggedIn {
            do {
                entries = try await fetch(user: "@me", auth: ["Authorization": "Bearer \(state.accessToken)"], statuses: state.filterStatuses)
            } catch MALError.tokenExpired {
                let token = try await refreshToken()
                entries = try await fetch(user: "@me", auth: ["Authorization": "Bearer \(token)"], statuses: state.filterStatuses)
            }
        } else if !state.publicUsername.isBlank {
            guard hasClientId else { throw MALError.noClientId }
            entries = try await fetch(user: state.publicUsername.urlEncoded, auth: ["X-MAL-CLIENT-ID": clientId], statuses: state.filterStatuses)
        } else {
            throw MALError.notSignedIn
        }
        db.update(DataFiles.mal) { s in s.entries = entries; s.lastFetchMs = nowMillis() }
        return entries
    }

    /// Refreshes the list when it's older than `maxAge` seconds. Errors are swallowed.
    public func refreshIfStale(maxAge: TimeInterval = 6 * 3600) async {
        let s = db.read(DataFiles.mal)
        guard s.isLinked, Double(nowMillis() - s.lastFetchMs) / 1000 > maxAge else { return }
        _ = try? await fetchList()
    }

    private func fetch(user: String, auth: [String: String], statuses: [String]) async throws -> [MalAnimeEntry] {
        var out: [MalAnimeEntry] = []
        for status in statuses {
            var next: String? = "https://api.myanimelist.net/v2/users/\(user)/animelist?status=\(status)" +
                "&fields=list_status,alternative_titles,main_picture,start_season,media_type&limit=1000&nsfw=true"
            while let url = next {
                guard let req = HTTP.request(url, headers: auth) else { break }
                let (data, resp) = try await HTTP.session.data(for: req)
                let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
                if code == 401 { throw MALError.tokenExpired }
                if code == 403 || code == 404 { throw MALError.http("That MyAnimeList list isn't public or doesn't exist.") }
                guard (200..<300).contains(code), let json = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
                    throw MALError.http("Couldn't read the anime list (\(code)).")
                }
                out += Self.parse(json, status: status)
                let n = json.obj("paging")?.str("next") ?? ""
                next = n.isEmpty ? nil : n
            }
        }
        var seen = Set<String>()
        return out.filter { seen.insert($0.title).inserted }
    }

    static func parse(_ json: [String: Any], status: String) -> [MalAnimeEntry] {
        (json.objs("data") ?? []).compactMap { item in
            guard let node = item.obj("node") else { return nil }
            let title = node.str("title")
            guard !title.isEmpty else { return nil }
            let list = item.obj("list_status")
            let alt = node.obj("alternative_titles")
            let pic = node.obj("main_picture")
            let large = pic?.str("large") ?? ""
            let listStatus = list?.str("status") ?? ""
            return MalAnimeEntry(
                title: title,
                score: list?.int("score") ?? 0,
                englishTitle: alt?.str("en") ?? "",
                synonyms: ((alt?.arr("synonyms") as? [String]) ?? []).filter { !$0.isBlank },
                picture: large.isEmpty ? (pic?.str("medium") ?? "") : large,
                status: listStatus.isEmpty ? status : listStatus,
                year: node.obj("start_season")?.int("year") ?? 0,
                mediaType: node.str("media_type"),
                japaneseTitle: alt?.str("ja") ?? ""
            )
        }
    }
}

/// A collection that follows one MAL show (MalCollectionConfig on Android, same JSON keys).
public struct MalCollectionConfig: Codable, Hashable, Sendable {
    public var animeTitle: String
    /// The series tag searched ("" = the cleaned title).
    public var animeQuery: String
    public var characterTags: [String]
    public var sourcePluginId: String?
    public var sourceInstanceId: String
    public var fillCount: Int
    public var matchAny: Bool
    public var autoAddToLibrary: Bool
    /// nil = follow global/source defaults, false = force SFW.
    public var nsfwOverride: Bool?
    public var minResolution: MinResolution
    public var aspectRatio: AspectRatio
    public var useMalFilter: Bool

    public init(
        animeTitle: String, animeQuery: String = "", characterTags: [String] = [], sourcePluginId: String? = nil,
        sourceInstanceId: String = "", fillCount: Int = 25, matchAny: Bool = false, autoAddToLibrary: Bool = false,
        nsfwOverride: Bool? = nil, minResolution: MinResolution = .ANY, aspectRatio: AspectRatio = .ANY, useMalFilter: Bool = false
    ) {
        self.animeTitle = animeTitle; self.animeQuery = animeQuery; self.characterTags = characterTags
        self.sourcePluginId = sourcePluginId; self.sourceInstanceId = sourceInstanceId; self.fillCount = fillCount
        self.matchAny = matchAny; self.autoAddToLibrary = autoAddToLibrary; self.nsfwOverride = nsfwOverride
        self.minResolution = minResolution; self.aspectRatio = aspectRatio; self.useMalFilter = useMalFilter
    }

    public var resolvedAnimeQuery: String { animeQuery.isBlank ? normalizeBooruQuery(animeTitle) : animeQuery }

    /// Tags to search: the picked characters (they already belong to their series), else the series tag.
    public var booruQuery: String {
        let chars = characterTags.map(normalizeBooruQuery).filter { !$0.isEmpty }
        if !chars.isEmpty { return chars.joined(separator: " ") }
        return normalizeBooruQuery(resolvedAnimeQuery.isBlank ? animeTitle : resolvedAnimeQuery)
    }

    enum CodingKeys: String, CodingKey {
        case animeTitle, animeQuery, characterTags, sourcePluginId, sourceInstanceId, fillCount, matchAny
        case autoAddToLibrary, nsfwOverride, minResolution, aspectRatio, useMalFilter
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        animeTitle = c.value(.animeTitle, "")
        animeQuery = c.value(.animeQuery, "")
        characterTags = (c.value(.characterTags, [String]())).filter { !$0.isBlank }
        let plugin: String = c.value(.sourcePluginId, "")
        sourcePluginId = plugin.isBlank ? nil : plugin
        sourceInstanceId = c.value(.sourceInstanceId, "")
        fillCount = max(1, c.value(.fillCount, 25))
        matchAny = c.value(.matchAny, false)
        autoAddToLibrary = c.value(.autoAddToLibrary, false)
        nsfwOverride = c.optionalValue(.nsfwOverride)
        minResolution = c.value(.minResolution, .ANY)
        aspectRatio = c.value(.aspectRatio, .ANY)
        useMalFilter = c.value(.useMalFilter, false)
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(animeTitle, forKey: .animeTitle)
        try c.encode(animeQuery, forKey: .animeQuery)
        try c.encode(characterTags, forKey: .characterTags)
        // Android writes "" for no source.
        try c.encode(sourcePluginId ?? "", forKey: .sourcePluginId)
        try c.encode(sourceInstanceId, forKey: .sourceInstanceId)
        try c.encode(fillCount, forKey: .fillCount)
        try c.encode(matchAny, forKey: .matchAny)
        try c.encode(autoAddToLibrary, forKey: .autoAddToLibrary)
        try c.encodeIfPresent(nsfwOverride, forKey: .nsfwOverride)
        try c.encode(minResolution, forKey: .minResolution)
        try c.encode(aspectRatio, forKey: .aspectRatio)
        try c.encode(useMalFilter, forKey: .useMalFilter)
    }
}
