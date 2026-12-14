import Foundation

/// Backups in the Android app's format (version 4): sources with keys, a few preferences,
/// collections, their wallpapers and installed plugins. Backups move between the two apps;
/// iOS-only settings ride along under "iosSettings", which Android ignores.
public enum BackupService {
    struct Backup: Codable {
        var version: Int = 4
        var sources: [SourceConfig]
        var preferences: Preferences
        var collections: [WallpaperCollection]
        var collectionWallpapers: [CollectionEntry]
        var installedPlugins: [PluginManifest]
        var iosSettings: RotatoSettings?
        var taste: Taste?
        var mal: Mal?
        /// "rotato-collection" for a single shared collection rather than a full backup.
        var kind: String?

        enum CodingKeys: String, CodingKey {
            case version, sources, preferences, collections, collectionWallpapers, installedPlugins, iosSettings, taste, mal, kind
        }

        init(sources: [SourceConfig], preferences: Preferences, collections: [WallpaperCollection],
             collectionWallpapers: [CollectionEntry], installedPlugins: [PluginManifest], iosSettings: RotatoSettings?,
             taste: Taste?, mal: Mal? = nil) {
            self.sources = sources; self.preferences = preferences; self.collections = collections
            self.collectionWallpapers = collectionWallpapers; self.installedPlugins = installedPlugins; self.iosSettings = iosSettings
            self.taste = taste; self.mal = mal
        }

        init(from decoder: Decoder) throws {
            let c = try decoder.container(keyedBy: CodingKeys.self)
            version = c.value(.version, 0)
            guard version > 0 else {
                throw DecodingError.dataCorruptedError(forKey: .version, in: c, debugDescription: "Not a Rotato backup")
            }
            sources = (c.optionalValue(.sources) as LossyArray<SourceConfig>?)?.elements ?? []
            preferences = c.value(.preferences, Preferences())
            collections = (c.optionalValue(.collections) as LossyArray<WallpaperCollection>?)?.elements ?? []
            collectionWallpapers = (c.optionalValue(.collectionWallpapers) as LossyArray<CollectionEntry>?)?.elements ?? []
            installedPlugins = (c.optionalValue(.installedPlugins) as LossyArray<PluginManifest>?)?.elements ?? []
            iosSettings = c.optionalValue(.iosSettings)
            taste = c.optionalValue(.taste)
            mal = c.optionalValue(.mal)
            kind = c.optionalValue(.kind)
        }
    }

    /// MyAnimeList list settings (never tokens), as Android writes them.
    struct Mal: Codable {
        var username: String?
        var filterStatuses: [String]?
        var filterMinScore: Int?
    }

    /// Tag tiers (Never included), the blacklist and blocked images. Both apps read and write
    /// this section; a backup without it leaves the phone's taste as it is.
    struct Taste: Codable {
        var sfwTagTiers: [String: String]?
        var nsfwTagTiers: [String: String]?
        var globalBlacklist: [String]?
        var blockedUrls: [String]?
        var interestProfiles: [InterestProfile]?
    }

    /// The preferences both apps share.
    struct Preferences: Codable {
        var shuffleMode: Bool?
        var nsfwMode: Bool?
        var nsfwHidden: Bool?
        var minResolution: String?
        var aspectRatio: String?
    }

    /// Writes a backup file to the temporary folder and returns it (for ShareLink).
    public static func export(db: RotatoDatabase = .shared) throws -> URL {
        let day = Date().formatted(.iso8601.year().month().day())
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("rotato-backup-\(day).json")
        try backupData(db: db).write(to: url, options: .atomic)
        return url
    }

    /// The whole backup as JSON.
    public static func backupData(db: RotatoDatabase = .shared) throws -> Data {
        let s = db.read(DataFiles.settings)
        let m = db.read(DataFiles.mal)
        let backup = Backup(
            sources: db.read(DataFiles.sources),
            preferences: Preferences(
                shuffleMode: s.shuffleMode, nsfwMode: s.nsfwMode, nsfwHidden: s.nsfwHidden,
                minResolution: s.filters.minResolution.rawValue, aspectRatio: s.filters.aspectRatio.rawValue
            ),
            collections: db.read(DataFiles.collections),
            // Device photos live only on this phone.
            collectionWallpapers: db.read(DataFiles.entries).filter { !$0.isDeviceImage },
            installedPlugins: db.read(DataFiles.plugins),
            iosSettings: s,
            taste: {
                let st = db.read(DataFiles.state)
                return Taste(
                    sfwTagTiers: st.sfwTagTiers.mapValues(\.rawValue), nsfwTagTiers: st.nsfwTagTiers.mapValues(\.rawValue),
                    globalBlacklist: s.globalBlacklist, blockedUrls: st.blockedUrls.sorted(),
                    interestProfiles: st.interestProfiles
                )
            }(),
            mal: Mal(username: m.username.ifBlank(m.publicUsername), filterStatuses: m.filterStatuses, filterMinScore: m.filterMinScore)
        )
        let enc = JSONEncoder()
        enc.outputFormatting = [.prettyPrinted, .sortedKeys]
        return try enc.encode(backup)
    }

    /// Restores a backup: sources and plugins are replaced, collections and wallpapers merged in.
    /// Returns a one-line summary.
    @discardableResult
    public static func restore(from url: URL, db: RotatoDatabase = .shared) throws -> String {
        let backup = try JSONDecoder().decode(Backup.self, from: Data(contentsOf: url))
        // A shared collection, not a backup: add it without touching sources or settings.
        if backup.kind == "rotato-collection" || (backup.sources.isEmpty && backup.installedPlugins.isEmpty && backup.collections.count == 1 && backup.taste == nil && backup.iosSettings == nil) {
            return importCollection(backup, db: db)
        }
        if !backup.installedPlugins.isEmpty { db.write(DataFiles.plugins, backup.installedPlugins) }
        db.write(DataFiles.sources, backup.sources)
        db.update(DataFiles.collections) { lists in
            let have = Set(lists.map(\.id))
            lists += backup.collections.filter { !have.contains($0.id) }
        }
        let added = CollectionsRepository(db: db).add(entries: backup.collectionWallpapers)
        db.update(DataFiles.settings) { s in
            if let ios = backup.iosSettings {
                let done = s.setupDone, screenW = s.filters.phoneScreenWidth, screenH = s.filters.phoneScreenHeight
                s = ios
                s.setupDone = done
                s.filters.phoneScreenWidth = screenW
                s.filters.phoneScreenHeight = screenH
            } else {
                let p = backup.preferences
                if let v = p.shuffleMode { s.shuffleMode = v }
                if let v = p.nsfwMode { s.nsfwMode = v }
                if let v = p.nsfwHidden { s.nsfwHidden = v }
                if let v = p.minResolution.flatMap(MinResolution.init) { s.filters.minResolution = v }
                if let v = p.aspectRatio.flatMap(AspectRatio.init) { s.filters.aspectRatio = v }
            }
        }
        var tierCount = 0
        if let t = backup.taste {
            func tiers(_ raw: [String: String]?) -> [String: TagTier] {
                Dictionary((raw ?? [:]).compactMap { k, v in TagTier(rawValue: v.uppercased()).map { (normalizeTag(k), $0) } },
                           uniquingKeysWith: { _, b in b })
            }
            let sfw = tiers(t.sfwTagTiers), nsfw = tiers(t.nsfwTagTiers)
            tierCount = sfw.count + nsfw.count
            db.update(DataFiles.state) { st in
                st.sfwTagTiers.merge(sfw) { _, b in b }
                st.nsfwTagTiers.merge(nsfw) { _, b in b }
                st.blockedUrls.formUnion(t.blockedUrls ?? [])
                let have = Set(st.interestProfiles.map(\.id))
                st.interestProfiles += (t.interestProfiles ?? []).filter { !have.contains($0.id) && !$0.name.isBlank }
            }
            if let bl = t.globalBlacklist, !bl.isEmpty {
                db.update(DataFiles.settings) { s in
                    let have = Set(s.globalBlacklist.map(normalizeTag))
                    s.globalBlacklist += bl.filter { !have.contains(normalizeTag($0)) }
                }
            }
        }
        if let m = backup.mal {
            db.update(DataFiles.mal) { s in
                if let st = m.filterStatuses, !st.isEmpty { s.filterStatuses = st }
                if let score = m.filterMinScore { s.filterMinScore = score }
                // A signed-out phone can still read the list publicly by name.
                if !s.isLoggedIn, let name = m.username, !name.isBlank, s.publicUsername.isBlank { s.publicUsername = name }
            }
        }
        let tasteNote = tierCount > 0 ? ", \(tierCount) tag tiers" : ""
        return "Restored \(backup.collections.count) collections, \(added) wallpapers, \(backup.sources.count) sources\(tasteNote)"
    }

    // MARK: Sharing one collection

    /// Writes `listId` as a small file another Rotato (iPhone or Android) can import: the
    /// collection's name and its images' links and tags only, no settings, sources or keys.
    /// Nil when the collection has no linked images (device photos aren't shared).
    public static func shareCollection(_ listId: String, db: RotatoDatabase = .shared) throws -> URL? {
        guard let list = db.read(DataFiles.collections).first(where: { $0.id == listId }) else { return nil }
        let entries = db.read(DataFiles.entries).filter { $0.listId == listId && !$0.isDeviceImage }
        guard !entries.isEmpty else { return nil }
        let json: [String: Any] = [
            "version": 4,
            "kind": "rotato-collection",
            "collections": [["id": list.id, "name": list.name]],
            "collectionWallpapers": entries.map { e -> [String: Any] in
                ["listId": list.id, "sourceId": e.sourceId, "source": e.source, "thumbUrl": e.thumbUrl, "sampleUrl": e.sampleUrl,
                 "fullUrl": e.fullUrl, "resolution": e.resolution, "pageUrl": e.pageUrl, "tags": e.tags,
                 "isVideo": e.isVideo, "isNsfw": e.isNsfw]
            },
        ]
        let data = try JSONSerialization.data(withJSONObject: json, options: [.prettyPrinted, .sortedKeys])
        let safe = String(list.name.unicodeScalars.filter { CharacterSet.alphanumerics.contains($0) || " _-".unicodeScalars.contains($0) })
            .trimmingCharacters(in: .whitespaces)
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("shared", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let url = dir.appendingPathComponent("\(safe.isEmpty ? "collection" : safe).rotato.json")
        try data.write(to: url, options: .atomic)
        return url
    }

    /// Adds a shared collection: into one with the same name if there is one, else a new one.
    static func importCollection(_ backup: Backup, db: RotatoDatabase) -> String {
        let repo = CollectionsRepository(db: db)
        var idMap: [String: String] = [:]
        var names: [String] = []
        for c in backup.collections where !c.name.isBlank {
            let target = repo.collections.first { $0.name.trimmingCharacters(in: .whitespaces).lowercased() == c.name.trimmingCharacters(in: .whitespaces).lowercased() }
                ?? repo.create(name: c.name.trimmingCharacters(in: .whitespaces))
            if let target { idMap[c.id] = target.id; names.append(target.name) }
        }
        let fallback = backup.collections.first.flatMap { idMap[$0.id] }
        let entries = backup.collectionWallpapers.compactMap { e -> CollectionEntry? in
            guard let to = idMap[e.listId] ?? fallback else { return nil }
            var copy = e
            copy.listId = to
            copy.id = UUID().uuidString.lowercased()
            return copy
        }
        let added = repo.add(entries: entries)
        let name = names.first.map { "\"\($0)\"" } ?? "the collection"
        return "Added \(added) wallpaper\(added == 1 ? "" : "s") to \(name)"
    }
}
