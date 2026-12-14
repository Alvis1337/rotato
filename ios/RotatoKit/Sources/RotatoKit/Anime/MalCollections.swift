import Foundation

/// Collections that follow a MyAnimeList show: created from the anime builder, refilled from
/// the show's series tag (or picked characters) on demand.
public enum MalCollections {
    /// Creates a collection for `config` and fills it. Nil when the name is taken.
    public static func create(name: String, config: MalCollectionConfig, db: RotatoDatabase = .shared) async -> (WallpaperCollection, Int)? {
        let repo = CollectionsRepository(db: db)
        guard let list = repo.create(name: name.trimmingCharacters(in: .whitespaces), useAsRotation: config.autoAddToLibrary) else { return nil }
        repo.modify(list.id) { $0.malConfig = config }
        var made = list
        made.malConfig = config
        return (made, await refresh(made, db: db))
    }

    /// Saves new settings for a MAL collection (and its name), then tops it up. Nil when the new name is taken.
    public static func update(_ list: WallpaperCollection, name: String, config: MalCollectionConfig, db: RotatoDatabase = .shared) async -> Int? {
        let repo = CollectionsRepository(db: db)
        let trimmed = name.trimmingCharacters(in: .whitespaces)
        if trimmed != list.name, !repo.rename(list.id, to: trimmed) { return nil }
        repo.modify(list.id) { $0.malConfig = config; $0.useAsRotation = config.autoAddToLibrary }
        guard let updated = repo.collections.first(where: { $0.id == list.id }) else { return 0 }
        return await refresh(updated, db: db)
    }

    /// Adds up to the collection's fill count of new images. A show that left the MAL list is skipped.
    public static func refresh(_ list: WallpaperCollection, db: RotatoDatabase = .shared) async -> Int {
        guard let config = list.malConfig else { return 0 }
        let titles = Set(db.read(DataFiles.mal).entries.map(\.title))
        if !titles.isEmpty && !titles.contains(config.animeTitle) { return 0 }
        let tags = await AnimeTagResolver.managedQuery(config, db: db)
        return await CollectionFiller(db: db).fill(
            listId: list.id, tags: tags, count: config.fillCount, pluginId: config.sourcePluginId,
            instanceId: config.sourceInstanceId.isBlank ? nil : config.sourceInstanceId, matchAny: config.matchAny,
            nsfwOverride: config.nsfwOverride, minResolution: config.minResolution, aspectRatio: config.aspectRatio
        )
    }

    /// Refreshes every MAL collection. Returns (refreshed, images added, skipped).
    public static func syncAll(db: RotatoDatabase = .shared) async -> (Int, Int, Int) {
        let titles = Set(db.read(DataFiles.mal).entries.map(\.title))
        var refreshed = 0, added = 0, skipped = 0
        for list in CollectionsRepository(db: db).collections where list.isMalManaged {
            if !titles.isEmpty && !titles.contains(list.malConfig!.animeTitle) { skipped += 1; continue }
            added += await refresh(list, db: db)
            refreshed += 1
        }
        return (refreshed, added, skipped)
    }

    /// Quick start: one collection per show, named after it, filled from its series tag.
    public static func quickStart(_ shows: [MalAnimeEntry], addToRotation: Bool, db: RotatoDatabase = .shared) async -> Int {
        let tags = await AnimeTagResolver.queriesFor(shows, db: db, waitMs: 10_000)
        var made = 0
        for show in shows {
            let config = MalCollectionConfig(
                animeTitle: show.title, animeQuery: tags[show.title] ?? AnimeTagResolver.fallbackQuery(show),
                autoAddToLibrary: addToRotation
            )
            if await create(name: show.displayTitle, config: config, db: db) != nil { made += 1 }
        }
        return made
    }

    /// A sample of what sources have for `tags`, for the builder's preview.
    public static func preview(tags: String, matchAny: Bool, db: RotatoDatabase = .shared, limit: Int = 12) async -> [Wallpaper] {
        let manifests = PluginCatalog(db: db).installed
        let settings = db.read(DataFiles.settings)
        let nsfw = settings.effectiveNsfw
        let blocklist = ContentBlocklist.load(db: db, nsfw: nsfw)
        var filters = settings.filters
        filters.matchAny = matchAny
        filters.videoOnly = false
        filters.serverExcludeTags = Array(blocklist.tags).shuffled()
        let requests: [FetchRequest] = SourcesRepository(db: db).sources.filter(\.enabled).compactMap { s in
            guard let m = manifests.first(where: { $0.id.caseInsensitiveCompare(s.pluginId) == .orderedSame }),
                  m.carriesTags, blocklist.allowsSource(m) else { return nil }
            if m.requiresCredentials && s.apiKey.isBlank { return nil }
            let effective = nsfw && s.nsfwEnabled != false
            guard PluginExecutor.canServe(m, nsfw: effective, source: s) else { return nil }
            return FetchRequest(manifest: m, source: s, query: tags, nsfw: effective, filters: filters, limit: 20)
        }
        let pages = await withTaskGroup(of: [Wallpaper].self) { g in
            for r in requests.prefix(4) { g.addTask { await PluginExecutor.fetchPage(r) } }
            var all: [[Wallpaper]] = []
            for await p in g { all.append(p) }
            return all
        }
        // Interleave sources so one site doesn't fill the preview.
        var out: [Wallpaper] = []
        var i = 0
        while out.count < limit && pages.contains(where: { $0.count > i }) {
            for p in pages where p.count > i && out.count < limit {
                if !blocklist.blocks(p[i]) && !(!nsfw && p[i].isNsfw) { out.append(p[i]) }
            }
            i += 1
        }
        return out
    }
}
