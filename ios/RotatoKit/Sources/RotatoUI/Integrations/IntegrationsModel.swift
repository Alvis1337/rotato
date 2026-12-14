import CoreLocation
import Foundation
import RotatoKit
#if os(iOS)
import MediaPlayer
#endif

/// MyAnimeList, the weather/place/now-playing rules, automatic backups and collection sharing.
extension AppModel {
    // MARK: MyAnimeList

    public var malClient: MALClient { MALClient(db: db) }

    public func updateMal(_ change: (inout MalState) -> Void) {
        db.update(DataFiles.mal, change)
        mal = db.read(DataFiles.mal)
    }

    public func finishMalSignIn(code: String) async {
        malBusy = true; malError = nil
        defer { malBusy = false; reload() }
        do {
            try await malClient.exchange(code: code)
            let shows = try await malClient.fetchList()
            showToast("MyAnimeList linked: \(shows.count) anime")
        } catch {
            malError = error.localizedDescription
        }
    }

    public func refreshMal() async {
        malBusy = true; malError = nil
        defer { malBusy = false; reload() }
        do {
            let shows = try await malClient.fetchList()
            showToast("MAL list updated: \(shows.count) anime")
        } catch {
            malError = error.localizedDescription
        }
    }

    public func signOutMal() {
        malClient.signOut()
        reload()
    }

    /// Statuses change what MAL is asked for, so the list is read again.
    public func setMalStatuses(_ statuses: [String]) {
        updateMal { $0.filterStatuses = statuses }
        if mal.isLinked && !statuses.isEmpty { Task { await refreshMal() } }
    }

    // MARK: Anime collections

    public func createAnimeCollection(name: String, config: MalCollectionConfig) async {
        guard let made = await MalCollections.create(name: name, config: config, db: db) else {
            showToast("Collection name already taken"); return
        }
        let (list, added) = made
        reload()
        showToast(added > 0 ? "Created \"\(list.name)\" and added \(added) image\(added == 1 ? "" : "s")" : "Created \"\(list.name)\"")
        if config.autoAddToLibrary { Task { await syncPool() } }
    }

    public func updateAnimeCollection(_ list: WallpaperCollection, name: String, config: MalCollectionConfig) async {
        guard let added = await MalCollections.update(list, name: name, config: config, db: db) else {
            showToast("Collection name already taken"); return
        }
        reload()
        showToast(added > 0 ? "Updated \"\(name)\" and added \(added) image\(added == 1 ? "" : "s")" : "Updated \"\(name)\"")
    }

    public func refreshAnimeCollection(_ list: WallpaperCollection) async {
        let added = await MalCollections.refresh(list, db: db)
        reload()
        showToast(added > 0 ? "Added \(added) image\(added == 1 ? "" : "s") to \"\(list.name)\"" : "No new matches for \"\(list.name)\"")
    }

    public func syncAnimeCollections() async {
        let (refreshed, added, skipped) = await MalCollections.syncAll(db: db)
        reload()
        if refreshed == 0 && skipped == 0 { showToast("No anime collections yet"); return }
        var msg = "Synced \(refreshed) anime collection\(refreshed == 1 ? "" : "s"), added \(added) image\(added == 1 ? "" : "s")"
        if skipped > 0 { msg += ", skipped \(skipped) no longer on your list" }
        showToast(msg)
    }

    public func quickStartAnime(_ shows: [MalAnimeEntry], addToRotation: Bool) async {
        showToast("Making \(shows.count) collections…")
        let made = await MalCollections.quickStart(shows, addToRotation: addToRotation, db: db)
        reload()
        showToast("Made \(made) collection\(made == 1 ? "" : "s") from your favourites")
        if addToRotation { Task { await syncPool() } }
    }

    // MARK: Sharing and backups

    /// A file holding `listId` for another Rotato to import, or nil (with a toast) when there's nothing to share.
    public func shareFile(for listId: String) -> URL? {
        do {
            if let url = try BackupService.shareCollection(listId, db: db) { return url }
            showToast("Nothing to share: this collection has no linked images")
        } catch {
            showToast("Couldn't prepare the file: \(error.localizedDescription)")
        }
        return nil
    }

    /// Imports a shared collection or restores a backup, whichever the file is.
    public func importFile(_ url: URL) {
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        do {
            let summary = try BackupService.restore(from: url, db: db)
            afterCollectionsChange()
            showToast(summary)
        } catch {
            showToast("That isn't a Rotato backup or collection")
        }
    }

    public func enableAutoBackup(folder: URL) {
        do {
            try AutoBackup.enable(folder: folder, db: db)
            reload()
            showToast(autoBackup.error ?? "Backed up to \(autoBackup.folderName). Rotato will do this daily.")
        } catch {
            showToast("Couldn't use that folder: \(error.localizedDescription)")
        }
    }

    public func disableAutoBackup() {
        AutoBackup.disable(db: db)
        reload()
    }

    public func backupNow() {
        let ok = AutoBackup.runIfDue(force: true, db: db)
        reload()
        showToast(ok ? "Backed up" : (autoBackup.error ?? "Backup failed"))
    }

    // MARK: Weather, place and now playing

    public func updateContextRules(_ change: (inout ContextRulesState) -> Void) {
        db.update(DataFiles.contextRules, change)
        contextRules = db.read(DataFiles.contextRules)
    }

    /// Reads the weather now (skipping the cache) so the screen shows it.
    public func refreshWeather() async {
        if contextRules.useDeviceLocation { await updateWeatherLocation() }
        await WeatherRules.current(db: db, force: true)
        reload()
    }

    /// Records the phone's location (rounded to about a kilometre) for weather.
    public func updateWeatherLocation() async {
        guard let loc = await LocationOnce.shared.fetch() else { return }
        updateContextRules { s in
            let place = WeatherPlace(name: "Your location", lat: loc.coordinate.latitude, lon: loc.coordinate.longitude)
            if s.weatherPlace != place { s.weatherPlace = place; s.cachedAt = 0 }
        }
    }

    /// Asks for access to what the Music app plays. True when granted.
    public func requestMusicAccess() async -> Bool {
        #if os(iOS)
        if MPMediaLibrary.authorizationStatus() == .authorized { return true }
        let status = await withCheckedContinuation { c in MPMediaLibrary.requestAuthorization { c.resume(returning: $0) } }
        return status == .authorized
        #else
        return false
        #endif
    }

    /// The Music app's current track, for the Now Playing screen.
    public func currentTrack() -> PlayingTrack? { NowPlaying.current() }

    /// Things to do each time the app comes to the front.
    public func becameActive() async {
        AutoBackup.runIfDue(db: db)
        if contextRules.weatherEnabled && contextRules.useDeviceLocation { await updateWeatherLocation() }
        reload()
    }
}

/// One location fix, asking for "while using" access the first time.
@MainActor
final class LocationOnce: NSObject, CLLocationManagerDelegate {
    static let shared = LocationOnce()
    private let manager = CLLocationManager()
    private var waiting: [CheckedContinuation<CLLocation?, Never>] = []

    override init() {
        super.init()
        manager.delegate = self
        manager.desiredAccuracy = kCLLocationAccuracyKilometer
    }

    func fetch() async -> CLLocation? {
        switch manager.authorizationStatus {
        case .denied, .restricted: return nil
        default: break
        }
        if let recent = manager.location, recent.timestamp.timeIntervalSinceNow > -600 { return recent }
        return await withCheckedContinuation { c in
            waiting.append(c)
            if waiting.count == 1 {
                if manager.authorizationStatus == .notDetermined {
                    #if os(iOS)
                    manager.requestWhenInUseAuthorization()
                    #else
                    manager.requestAlwaysAuthorization()
                    #endif
                } else {
                    manager.requestLocation()
                }
            }
        }
    }

    private func finish(_ loc: CLLocation?) {
        let w = waiting
        waiting = []
        w.forEach { $0.resume(returning: loc) }
    }

    nonisolated func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        Task { @MainActor in
            guard !self.waiting.isEmpty else { return }
            switch self.manager.authorizationStatus {
            case .notDetermined: break
            case .denied, .restricted: self.finish(nil)
            default: self.manager.requestLocation()
            }
        }
    }

    nonisolated func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        let last = locations.last
        Task { @MainActor in self.finish(last) }
    }

    nonisolated func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {
        Task { @MainActor in self.finish(nil) }
    }
}
