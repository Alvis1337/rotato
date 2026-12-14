import Foundation
import Observation
import RotatoKit

/// Discover's screen state over DiscoverFeed (the UI half of BrainrotViewModel).
@MainActor
@Observable
final class DiscoverModel {
    private(set) var items: [Wallpaper] = []
    private(set) var loading = false
    private(set) var loadingMore = false
    private(set) var endReached = false
    private(set) var noResults: NoResultsReason?
    private(set) var query = ""
    private(set) var health: [SourceHealth] = []
    /// Enabled sources strict Never filtering is skipping (no tags to check).
    private(set) var strictSkipped: [String] = []
    private(set) var includeUntagged = false
    /// What each source returned for the current search, or why it sat out.
    private(set) var coverage: [SourceCoverage] = []
    /// The general feed is drawing from the linked MyAnimeList.
    private(set) var malDriven = false
    /// The last few skipped or blocked posts, for Undo.
    private(set) var undoStack: [(Wallpaper, Int)] = []

    private let feed: DiscoverFeed
    private let db: RotatoDatabase
    private var loadTask: Task<Void, Never>?
    private var started = false

    init(db: RotatoDatabase = .shared) {
        self.db = db
        feed = DiscoverFeed(db: db)
    }

    func startIfNeeded() {
        guard !started else { return }
        started = true
        loadMore()
    }

    /// Starts the feed over, optionally with a new search.
    func reset(query newQuery: String? = nil) {
        loadTask?.cancel()
        loadTask = nil
        if let newQuery { query = newQuery.trimmingCharacters(in: .whitespacesAndNewlines) }
        items = []
        endReached = false
        noResults = nil
        undoStack = []
        coverage = []
        let q = query
        let feed = self.feed
        loadTask = Task {
            await feed.reset(query: q)
            loadTask = nil
            loadMore()
        }
    }

    /// Loads the next batch unless one is already loading or the feed ran out.
    func loadMore() {
        guard loadTask == nil, !endReached else { return }
        let initial = items.isEmpty
        if initial { loading = true } else { loadingMore = true }
        let feed = self.feed
        loadTask = Task {
            let batch = await feed.next(initial: initial)
            if Task.isCancelled { return }
            let have = Set(items.map(\.key))
            items += batch.items.filter { !have.contains($0.key) }
            endReached = batch.endReached
            noResults = batch.noResults
            health = await feed.health.values.sorted { $0.name < $1.name }
            strictSkipped = await feed.strictSkipped
            coverage = await feed.coverage
            malDriven = await feed.malDriven
            loading = false
            loadingMore = false
            loadTask = nil
        }
    }

    /// "Include them anyway": lets sources without tags back in for this session.
    func includeUntaggedSources() {
        includeUntagged = true
        loadTask?.cancel()
        let feed = self.feed
        loadTask = Task {
            await feed.setIncludeUntagged(true)
            loadTask = nil
            reset()
        }
    }

    /// Drops posts a new Never tag, blocked tag, blocked image or active profile now hides, so
    /// nothing blocked stays on screen (or gets its full image requested from the viewer).
    func prune() {
        let base = ContentBlocklist.load(db: db)
        let state = db.read(DataFiles.state)
        let excludes = Set(state.interestProfiles.filter(\.isActive).flatMap(\.excludeTags).map(normalizeTag))
        let blocklist = ContentBlocklist(tags: base.tags.union(excludes), urls: base.urls)
        let nsfw = db.read(DataFiles.settings).effectiveNsfw
        let before = items.count
        items.removeAll { blocklist.blocks($0) || (!nsfw && $0.isNsfw) }
        if items.count < before && items.count < 6 { loadMore() }
    }

    /// Prefetches when the viewer gets near the end.
    func onAppear(index: Int) {
        if index >= items.count - 6 { loadMore() }
    }

    /// Removes a post from the feed (skip in grid mode, block), remembering it for Undo.
    func remove(_ wp: Wallpaper) {
        guard let i = items.firstIndex(where: { $0.key == wp.key }) else { return }
        items.remove(at: i)
        undoStack.append((wp, i))
        if undoStack.count > 3 { undoStack.removeFirst() }
        if items.count < 6 { loadMore() }
    }

    func undo() -> Int? {
        guard let (wp, i) = undoStack.popLast() else { return nil }
        let at = min(i, items.count)
        items.insert(wp, at: at)
        return at
    }

    func skip(_ wp: Wallpaper) {
        LearnedTaste.record(wp.tags, .skipped, db: db)
    }
}
