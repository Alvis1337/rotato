import Foundation

/// Automatic daily backups (AutoBackupWorker on Android): the backup file is rewritten once a
/// day into a folder the user picked (iCloud Drive, On My iPhone, any Files location), so a
/// reinstall or new phone can restore everything. Runs when the app opens and during
/// background refresh; iOS decides when the latter happens.
public struct AutoBackupState: Codable, Sendable {
    /// Bookmark to the chosen folder; nil = off.
    public var folderBookmark: Data?
    public var folderName = ""
    public var lastMs: Int64 = 0
    public var error: String?

    public init() {}

    public var enabled: Bool { folderBookmark != nil }

    enum CodingKeys: String, CodingKey { case folderBookmark, folderName, lastMs, error }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        folderBookmark = c.optionalValue(.folderBookmark)
        folderName = c.value(.folderName, "")
        lastMs = c.value(.lastMs, 0)
        error = c.optionalValue(.error)
    }
}

extension DataFiles {
    public static let autoBackup = DataFile<AutoBackupState>("auto_backup.json") { AutoBackupState() }
}

public enum AutoBackup {
    public static let fileName = "rotato-backup.json"
    static let dayMs: Int64 = 24 * 3600 * 1000

    #if canImport(Darwin)
    /// Remembers `folder` (from the Files picker) and backs up straight away.
    public static func enable(folder: URL, db: RotatoDatabase = .shared) throws {
        let scoped = folder.startAccessingSecurityScopedResource()
        defer { if scoped { folder.stopAccessingSecurityScopedResource() } }
        let bookmark = try folder.bookmarkData(options: [], includingResourceValuesForKeys: nil, relativeTo: nil)
        db.update(DataFiles.autoBackup) { s in
            s.folderBookmark = bookmark; s.folderName = folder.lastPathComponent; s.error = nil; s.lastMs = 0
        }
        runIfDue(force: true, db: db)
    }

    public static func disable(db: RotatoDatabase = .shared) {
        db.write(DataFiles.autoBackup, AutoBackupState())
    }

    /// Writes the backup when a day has passed since the last one (or `force`). Returns true when written.
    @discardableResult
    public static func runIfDue(force: Bool = false, db: RotatoDatabase = .shared) -> Bool {
        let state = db.read(DataFiles.autoBackup)
        guard let bookmark = state.folderBookmark else { return false }
        guard force || nowMillis() - state.lastMs >= dayMs else { return false }
        do {
            var stale = false
            let folder = try URL(resolvingBookmarkData: bookmark, options: [], relativeTo: nil, bookmarkDataIsStale: &stale)
            let scoped = folder.startAccessingSecurityScopedResource()
            defer { if scoped { folder.stopAccessingSecurityScopedResource() } }
            let data = try BackupService.backupData(db: db)
            var coordError: NSError?
            var writeError: Error?
            let target = folder.appendingPathComponent(fileName)
            NSFileCoordinator().coordinate(writingItemAt: target, options: .forReplacing, error: &coordError) { url in
                do { try data.write(to: url, options: .atomic) } catch { writeError = error }
            }
            if let e = coordError ?? writeError { throw e }
            let fresh = stale ? (try? folder.bookmarkData(options: [], includingResourceValuesForKeys: nil, relativeTo: nil)) : nil
            db.update(DataFiles.autoBackup) { s in
                s.lastMs = nowMillis(); s.error = nil
                if let fresh { s.folderBookmark = fresh }
            }
            return true
        } catch {
            db.update(DataFiles.autoBackup) { $0.error = "Couldn't write the backup: \(error.localizedDescription). Choose the folder again." }
            return false
        }
    }
    #endif
}
