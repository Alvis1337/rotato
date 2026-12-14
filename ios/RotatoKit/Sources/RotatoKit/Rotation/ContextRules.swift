import Foundation

/// The kinds of weather a rule can match, from Open-Meteo's WMO weather codes.
public enum WeatherKind: String, Codable, CaseIterable, Sendable, Identifiable {
    case CLEAR, CLOUDY, FOG, RAIN, SNOW, STORM

    public var id: String { rawValue }

    public var label: String {
        switch self {
        case .CLEAR: "Clear"
        case .CLOUDY: "Cloudy"
        case .FOG: "Fog"
        case .RAIN: "Rain"
        case .SNOW: "Snow"
        case .STORM: "Storm"
        }
    }

    public static func fromWmo(_ code: Int) -> WeatherKind {
        switch code {
        case 0, 1: .CLEAR
        case 2, 3: .CLOUDY
        case 45, 48: .FOG
        case 51...67, 80...82: .RAIN
        case 71...77, 85, 86: .SNOW
        case 95...99: .STORM
        default: .CLOUDY
        }
    }
}

/// A place weather is read for, picked by name search or from the phone's location.
public struct WeatherPlace: Codable, Hashable, Sendable {
    public var name: String
    public var lat: Double
    public var lon: Double

    public init(name: String, lat: Double, lon: Double) {
        // Two decimals is about a kilometre: plenty for weather, and no more precise than needed.
        self.name = name; self.lat = (lat * 100).rounded() / 100; self.lon = (lon * 100).rounded() / 100
    }
}

/// At this place (named by a Shortcuts automation), rotate from this collection.
public struct PlaceRule: Codable, Hashable, Identifiable, Sendable {
    public var id: String
    public var name: String
    public var collectionId: String

    public init(id: String = UUID().uuidString.lowercased(), name: String, collectionId: String) {
        self.id = id; self.name = name; self.collectionId = collectionId
    }
}

/// When this artist plays, the wallpaper comes from this collection instead of the album art.
public struct ArtistRule: Codable, Hashable, Identifiable, Sendable {
    public var id: String
    public var artist: String
    public var collectionId: String

    public init(id: String = UUID().uuidString.lowercased(), artist: String, collectionId: String) {
        self.id = id; self.artist = artist; self.collectionId = collectionId
    }
}

/// Weather, place and now-playing rules (WeatherRules, PlaceRules and NowPlaying on Android).
public struct ContextRulesState: Codable, Sendable {
    // Weather
    public var weatherEnabled = false
    /// WeatherKind raw value → collection id.
    public var weatherRules: [String: String] = [:]
    /// Collection for weather no rule covers; "" = leave rotation as it is.
    public var weatherOtherwise = ""
    public var weatherPlace: WeatherPlace?
    /// Follow the phone: the app updates `weatherPlace` from its location whenever it opens.
    public var useDeviceLocation = false
    public var cachedKind: WeatherKind?
    public var cachedTemp: Double = 0
    public var cachedAt: Int64 = 0

    // Place
    public var placeEnabled = false
    public var placeRules: [PlaceRule] = []
    /// Collection for anywhere no rule names; "" = leave rotation as it is.
    public var placeElsewhere = ""
    /// Where the phone is, as the "Set Rotato Place" Shortcuts action last said ("" = unknown).
    public var currentPlace = ""
    public var currentPlaceAt: Int64 = 0

    // Now playing
    public var nowPlayingEnabled = false
    /// Album art for music no artist rule covers.
    public var albumArt = true
    public var artistRules: [ArtistRule] = []
    public var lastArtist = ""

    public init() {}

    enum CodingKeys: String, CodingKey {
        case weatherEnabled, weatherRules, weatherOtherwise, weatherPlace, useDeviceLocation, cachedKind, cachedTemp, cachedAt
        case placeEnabled, placeRules, placeElsewhere, currentPlace, currentPlaceAt
        case nowPlayingEnabled, albumArt, artistRules, lastArtist
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        weatherEnabled = c.value(.weatherEnabled, false)
        weatherRules = c.value(.weatherRules, [:])
        weatherOtherwise = c.value(.weatherOtherwise, "")
        weatherPlace = c.optionalValue(.weatherPlace)
        useDeviceLocation = c.value(.useDeviceLocation, false)
        cachedKind = c.optionalValue(.cachedKind)
        cachedTemp = c.value(.cachedTemp, 0)
        cachedAt = c.value(.cachedAt, 0)
        placeEnabled = c.value(.placeEnabled, false)
        placeRules = c.value(.placeRules, [])
        placeElsewhere = c.value(.placeElsewhere, "")
        currentPlace = c.value(.currentPlace, "")
        currentPlaceAt = c.value(.currentPlaceAt, 0)
        nowPlayingEnabled = c.value(.nowPlayingEnabled, false)
        albumArt = c.value(.albumArt, true)
        artistRules = c.value(.artistRules, [])
        lastArtist = c.value(.lastArtist, "")
    }

    public func weatherRule(_ kind: WeatherKind) -> String? { weatherRules[kind.rawValue].flatMap { $0.isEmpty ? nil : $0 } }
}

extension DataFiles {
    public static let contextRules = DataFile<ContextRulesState>("context_rules.json") { ContextRulesState() }
}

public enum WeatherRules {
    static let cacheMs: Int64 = 30 * 60_000
    static let staleMs: Int64 = 6 * 3600_000

    /// Places matching `query`, from Open-Meteo's free geocoding search (no key, no account).
    public static func searchPlaces(_ query: String) async -> [WeatherPlace] {
        let q = query.trimmingCharacters(in: .whitespaces)
        guard !q.isEmpty else { return [] }
        let lang = Locale.current.language.languageCode?.identifier ?? "en"
        let url = "https://geocoding-api.open-meteo.com/v1/search?name=\(q.urlEncoded)&count=6&language=\(lang)"
        guard let json = await HTTP.jsonObject(url) else { return [] }
        return (json.objs("results") ?? []).compactMap { r in
            guard let lat = (r["latitude"] as? NSNumber)?.doubleValue, let lon = (r["longitude"] as? NSNumber)?.doubleValue else { return nil }
            var parts: [String] = []
            for p in [r.str("name"), r.str("admin1"), r.str("country")] where !p.isEmpty && !parts.contains(p) { parts.append(p) }
            return WeatherPlace(name: parts.joined(separator: ", "), lat: lat, lon: lon)
        }
    }

    /// The weather now, cached for 30 minutes; `force` skips the cache. Nil when offline with
    /// nothing recent, or no place set.
    @discardableResult
    public static func current(db: RotatoDatabase = .shared, force: Bool = false) async -> WeatherKind? {
        let s = db.read(DataFiles.contextRules)
        let age = nowMillis() - s.cachedAt
        if !force, let k = s.cachedKind, age < cacheMs { return k }
        guard let place = s.weatherPlace else { return s.cachedKind }
        let url = "https://api.open-meteo.com/v1/forecast?latitude=\(place.lat)&longitude=\(place.lon)&current=weather_code,temperature_2m"
        guard let current = await HTTP.jsonObject(url)?.obj("current"), current["weather_code"] != nil else {
            // Offline: keep the last reading for a few hours rather than flip-flopping.
            return age < staleMs ? s.cachedKind : nil
        }
        let kind = WeatherKind.fromWmo(current.int("weather_code"))
        let temp = (current["temperature_2m"] as? NSNumber)?.doubleValue ?? 0
        db.update(DataFiles.contextRules) { $0.cachedKind = kind; $0.cachedTemp = temp; $0.cachedAt = nowMillis() }
        return kind
    }

    /// The collection the last weather reading calls for, or nil.
    public static func target(_ s: ContextRulesState, nowMs: Int64 = nowMillis()) -> String? {
        guard s.weatherEnabled, let kind = s.cachedKind, nowMs - s.cachedAt < staleMs else { return nil }
        return s.weatherRule(kind) ?? s.weatherOtherwise.nilIfBlank
    }
}

public enum PlaceRules {
    /// What a "Set Rotato Place" action passes when leaving everywhere named.
    public static let elsewhere = "Elsewhere"

    /// Records where the phone is (from a Shortcuts automation such as "When I join Wi-Fi Home").
    public static func setCurrentPlace(_ name: String, db: RotatoDatabase = .shared) {
        db.update(DataFiles.contextRules) { s in
            s.currentPlace = name.trimmingCharacters(in: .whitespaces)
            s.currentPlaceAt = nowMillis()
        }
    }

    /// The collection the current place calls for, or nil to leave rotation as it is. Only
    /// "elsewhere" when Rotato was told a place no rule names.
    public static func target(_ s: ContextRulesState) -> String? {
        guard s.placeEnabled, !s.currentPlace.isBlank else { return nil }
        if let rule = s.placeRules.first(where: { $0.name.caseInsensitiveCompare(s.currentPlace) == .orderedSame }) {
            return rule.collectionId
        }
        return s.placeElsewhere.nilIfBlank
    }
}

public enum NowPlayingRules {
    private static let splitter = try! NSRegularExpression(
        pattern: "\\s*(,|&|/|;|\\bfeat\\.?|\\bft\\.?|\\bfeaturing|\\bx\\b|\\band\\b)\\s*", options: [.caseInsensitive]
    )

    /// The rule for `artist`: an exact name first, then one named among several ("A, B", "A feat. B").
    public static func rule(for artist: String, in rules: [ArtistRule]) -> ArtistRule? {
        let a = artist.trimmingCharacters(in: .whitespaces)
        guard !a.isEmpty else { return nil }
        if let r = rules.first(where: { $0.artist.caseInsensitiveCompare(a) == .orderedSame }) { return r }
        let marked = splitter.stringByReplacingMatches(in: a, range: NSRange(a.startIndex..., in: a), withTemplate: "\u{1}")
        let parts = marked.split(separator: "\u{1}").map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }
        return rules.first { r in parts.contains { $0.caseInsensitiveCompare(r.artist) == .orderedSame } }
    }
}

public enum ContextRules {
    /// Every collection a rule can switch to, so its images are downloaded ahead of time.
    public static func referencedListIds(db: RotatoDatabase = .shared) -> Set<String> {
        let s = db.read(DataFiles.contextRules)
        var ids = Set<String>()
        if s.weatherEnabled { ids.formUnion(s.weatherRules.values); ids.insert(s.weatherOtherwise) }
        if s.placeEnabled { ids.formUnion(s.placeRules.map(\.collectionId)); ids.insert(s.placeElsewhere) }
        if s.nowPlayingEnabled { ids.formUnion(s.artistRules.map(\.collectionId)) }
        ids.remove("")
        return ids
    }

    /// The collection weather or place calls for right now: weather wins when both have a rule,
    /// and a seasonal schedule in its dates wins over both (as on Android). Nil = usual rotation.
    public static func overrideListId(db: RotatoDatabase = .shared, now: Date = Date()) -> String? {
        if let e = Schedules.active(db.read(DataFiles.schedules), now: now), e.isSeasonal { return nil }
        let s = db.read(DataFiles.contextRules)
        let nowMs = Int64(now.timeIntervalSince1970 * 1000)
        let lists = Set(db.read(DataFiles.collections).map(\.id))
        for id in [WeatherRules.target(s, nowMs: nowMs), PlaceRules.target(s)].compactMap({ $0 }) where lists.contains(id) {
            return id
        }
        return nil
    }
}
