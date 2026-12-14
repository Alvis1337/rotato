import AppIntents
import BackgroundTasks
import RotatoKit
import RotatoUI
import SwiftUI
import UserNotifications
import WidgetKit

@main
struct RotatoApp: App {
    @State private var model = AppModel.shared

    init() {
        AppModel.shared.observeExternalChanges()
        UNUserNotificationCenter.current().delegate = NotificationDelegate.shared
        AppModel.shared.onDailyPickChanged = { DailyPickScheduler.schedule() }
    }

    var body: some Scene {
        WindowGroup {
            AppShell()
                .environment(model)
        }
        // Daily Pick: find the day's wallpaper in the background, then schedule tomorrow's.
        .backgroundTask(.appRefresh(DailyPickScheduler.taskId)) {
            await AppModel.shared.refreshDailyPick()
            AutoBackup.runIfDue()
            DailyPickScheduler.schedule()
        }
    }
}

enum DailyPickScheduler {
    static let taskId = "com.chrisalvis.rotato.dailypick"

    /// Asks iOS for a refresh around the next due time. iOS picks the actual moment.
    static func schedule() {
        let request = BGAppRefreshTaskRequest(identifier: taskId)
        request.earliestBeginDate = DailyPick.nextDueDate()
        try? BGTaskScheduler.shared.submit(request)
        WidgetCenter.shared.reloadTimelines(ofKind: "DailyPick")
    }
}

/// Opens Rotato's Daily Pick when its notification is tapped.
final class NotificationDelegate: NSObject, UNUserNotificationCenterDelegate {
    static let shared = NotificationDelegate()

    func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse) async {
        if let s = response.notification.request.content.userInfo["url"] as? String, let url = URL(string: s) {
            await MainActor.run { AppModel.shared.handle(url) }
        }
    }

    func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification) async -> UNNotificationPresentationOptions {
        [.banner, .list]
    }
}

/// Wires the things only the app knows about into the shared model: opening URLs (to run the
/// user's shortcut) and this iPhone's screen size (for renders and "My Phone" filters).
private struct AppShell: View {
    @Environment(AppModel.self) private var model
    @Environment(\.openURL) private var openURL
    @Environment(\.scenePhase) private var scenePhase

    var body: some View {
        RotatoRootView()
            .onAppear {
                model.openURL = { openURL($0) }
                let px = UIScreen.main.nativeBounds.size
                model.recordScreen(width: Int(min(px.width, px.height)), height: Int(max(px.width, px.height)))
            }
            .onChange(of: scenePhase) { _, phase in
                if phase == .background {
                    WidgetCenter.shared.reloadAllTimelines()
                    DailyPickScheduler.schedule()
                }
                if phase == .active {
                    Task {
                        await model.refreshDailyPick()
                        await model.becameActive()
                    }
                }
            }
    }
}

/// Puts Rotato's actions in Shortcuts and Spotlight without any setup.
struct RotatoShortcuts: AppShortcutsProvider {
    static var appShortcuts: [AppShortcut] {
        AppShortcut(
            intent: GetRotatoWallpaperIntent(),
            phrases: ["Get a wallpaper from \(.applicationName)", "Next \(.applicationName) wallpaper"],
            shortTitle: "Get Wallpaper",
            systemImageName: "photo.on.rectangle"
        )
        AppShortcut(
            intent: SaveCurrentWallpaperIntent(),
            phrases: ["Save this wallpaper in \(.applicationName)"],
            shortTitle: "Save Wallpaper",
            systemImageName: "star"
        )
        AppShortcut(
            intent: PreviousRotatoWallpaperIntent(),
            phrases: ["Previous \(.applicationName) wallpaper"],
            shortTitle: "Previous Wallpaper",
            systemImageName: "arrow.uturn.backward"
        )
    }
}
