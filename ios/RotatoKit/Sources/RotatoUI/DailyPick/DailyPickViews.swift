import RotatoKit
import SwiftUI
import UserNotifications

/// Posts the day's pick as a local notification with its picture.
enum DailyPickNotifier {
    static func requestPermission() async -> Bool {
        (try? await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound])) ?? false
    }

    static func post(_ pick: Wallpaper) async {
        let center = UNUserNotificationCenter.current()
        let status = await center.notificationSettings().authorizationStatus
        guard status == .authorized || status == .provisional else { return }
        let content = UNMutableNotificationContent()
        content.title = "Today's pick"
        content.body = pick.tags.prefix(3).map { $0.replacingOccurrences(of: "_", with: " ") }.joined(separator: ", ")
            .ifBlank("A fresh wallpaper from your sources")
        content.userInfo = ["url": "rotato://dailypick"]
        // Attachments are moved into the notification store, so hand over a copy.
        let copy = FileManager.default.temporaryDirectory.appendingPathComponent("daily-\(UUID().uuidString).jpg")
        if (try? FileManager.default.copyItem(at: DailyPick.previewFile, to: copy)) != nil,
           let attachment = try? UNNotificationAttachment(identifier: "pick", url: copy) {
            content.attachments = [attachment]
        }
        let request = UNNotificationRequest(identifier: "dailypick", content: content, trigger: nil)
        try? await center.add(request)
    }
}

/// Settings → Daily Pick: today's find with Save and Set, the notification and its hour.
public struct DailyPickSettingsView: View {
    @Environment(AppModel.self) private var model
    @State private var viewer: ViewerStart?

    public init() {}

    public var body: some View {
        let st = model.dailyPick
        Form {
            Section {
                if let pick = st.pick {
                    // Read straight from disk: the file keeps its name from day to day, so the
                    // image cache would show yesterday's.
                    Group {
                        if let img = ImageLoader.thumbnail(DailyPick.previewFile, maxPixel: 900) {
                            Image(decorative: img, scale: 1).resizable().aspectRatio(contentMode: .fill)
                        } else {
                            RemoteImage(pick.sampleUrl.ifBlank(pick.thumbUrl), maxPixel: 900)
                        }
                    }
                        .frame(height: 280)
                        .frame(maxWidth: .infinity)
                        .clipShape(RoundedRectangle(cornerRadius: 14))
                        .onTapGesture { viewer = ViewerStart(index: 0) }
                        .listRowInsets(EdgeInsets())
                    HStack {
                        Button(st.saved ? "Saved" : "Save") { model.saveDailyPick() }
                            .buttonStyle(.bordered)
                            .disabled(st.saved)
                        Button(st.applied ? "Set" : "Set as wallpaper") { Task { await model.setDailyPick() } }
                            .buttonStyle(.borderedProminent)
                            .disabled(pick.isVideo)
                        Spacer()
                        Text(SourceStyle.name(pick.source)).font(.caption).foregroundStyle(.secondary)
                    }
                } else {
                    Text(st.error ?? "No pick yet.").foregroundStyle(.secondary)
                }
                Button {
                    Task { await model.refreshDailyPick(force: true) }
                } label: {
                    if model.isRefreshingDailyPick { ProgressView() } else { Label("New pick now", systemImage: "arrow.clockwise") }
                }
                .disabled(model.isRefreshingDailyPick)
            } header: {
                Text("Today")
            } footer: {
                Text("One fresh find a day from your Discover sources, ranked toward what you save and set. Always safe for work, and your Never tags apply. Add the Daily Pick widget to your Home Screen to see it there.")
            }
            Section {
                Toggle("Daily notification", isOn: Binding(
                    get: { model.dailyPick.enabled },
                    set: { on in
                        model.updateDailyPick { $0.enabled = on }
                        if on { Task { _ = await DailyPickNotifier.requestPermission() } }
                        model.onDailyPickChanged?()
                    }
                ))
                Picker("Arrives at", selection: Binding(
                    get: { model.dailyPick.hour },
                    set: { h in model.updateDailyPick { $0.hour = h }; model.onDailyPickChanged?() }
                )) {
                    ForEach(0..<24, id: \.self) { h in Text(hourLabel(h)).tag(h) }
                }
            } footer: {
                Text("iOS decides exactly when background refresh runs, so the pick can arrive a little after this hour. Opening Rotato fetches it if it's due.")
            }
        }
        .navigationTitle("Daily Pick")
        .inlineTitle()
        .fullScreen(item: $viewer) { _ in
            if let pick = model.dailyPick.pick { WallpaperViewer(items: [pick], startIndex: 0) }
        }
    }

    private func hourLabel(_ h: Int) -> String {
        let d = Calendar.current.date(bySettingHour: h, minute: 0, second: 0, of: Date()) ?? Date()
        return d.formatted(date: .omitted, time: .shortened)
    }
}
