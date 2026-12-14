import RotatoKit
import SwiftUI

/// Schedules: switch which collections rotate on days and times, with seasonal date ranges
/// that win while they're on (ScheduleScreen on Android). The Shortcuts automation still
/// decides how often the wallpaper changes; the schedule decides what it changes to.
public struct ScheduleScreen: View {
    @Environment(AppModel.self) private var model
    @State private var entries: [ScheduleEntry] = []
    @State private var editing: ScheduleEntry?

    public init() {}

    public var body: some View {
        let active = Schedules.active(entries)
        List {
            Section {
                ForEach(entries) { e in
                    Button { editing = e } label: {
                        HStack {
                            VStack(alignment: .leading, spacing: 3) {
                                Text(timeLabel(e)).font(.headline).foregroundStyle(e.enabled ? .primary : .secondary)
                                Text(daysLabel(e)).font(.caption).foregroundStyle(.secondary)
                                Text(listsLabel(e)).font(.caption).foregroundStyle(.secondary).lineLimit(2)
                            }
                            Spacer()
                            if e.id == active?.id {
                                Text("Now").font(.caption.bold()).padding(.horizontal, 8).padding(.vertical, 3)
                                    .background(Color.rotatoAccent.opacity(0.25), in: Capsule())
                            }
                        }
                    }
                    .buttonStyle(.plain)
                }
                .onDelete { idx in
                    entries.remove(atOffsets: idx)
                    save()
                }
                Button { editing = ScheduleEntry() } label: { Label("Add schedule", systemImage: "plus") }
            } footer: {
                Text("From each schedule's start time until the next one starts, rotation uses only its collections. A seasonal schedule (with dates) takes over while its dates are on. Your Shortcuts automation still sets how often the wallpaper changes.")
            }
        }
        .groupedList()
        .navigationTitle("Schedules")
        .inlineTitle()
        .onAppear { entries = model.db.read(DataFiles.schedules) }
        .sheet(item: $editing) { e in
            ScheduleEditor(entry: e) { updated in
                if let i = entries.firstIndex(where: { $0.id == updated.id }) { entries[i] = updated } else { entries.append(updated) }
                save()
            }
        }
    }

    private func save() {
        model.db.write(DataFiles.schedules, entries)
        Task { await model.syncPool() }
    }

    private func timeLabel(_ e: ScheduleEntry) -> String {
        let d = Calendar.current.date(bySettingHour: e.startHour, minute: e.startMinute, second: 0, of: Date()) ?? Date()
        return d.formatted(date: .omitted, time: .shortened)
    }

    private func daysLabel(_ e: ScheduleEntry) -> String {
        let days = e.days.count == 7 ? "Every day"
            : e.days.sorted().map { Calendar.current.shortWeekdaySymbols[($0 - 1) % 7] }.joined(separator: " ")
        return e.dateRange.map { "\(days) · \($0.label)" } ?? days
    }

    private func listsLabel(_ e: ScheduleEntry) -> String {
        if e.listIds.isEmpty { return "Usual rotation collections" }
        let names = model.collections.filter { e.listIds.contains($0.id) }.map { c in c.isLocked && !model.lockedUnlocked ? "Locked collection" : c.name }
        return names.isEmpty ? "Collections were deleted" : names.joined(separator: ", ")
    }
}

private struct ScheduleEditor: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State var entry: ScheduleEntry
    let onSave: (ScheduleEntry) -> Void

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    DatePicker("Starts at", selection: Binding(
                        get: { Calendar.current.date(bySettingHour: entry.startHour, minute: entry.startMinute, second: 0, of: Date()) ?? Date() },
                        set: { d in
                            let c = Calendar.current.dateComponents([.hour, .minute], from: d)
                            entry.startHour = c.hour ?? 0
                            entry.startMinute = c.minute ?? 0
                        }
                    ), displayedComponents: .hourAndMinute)
                    HStack {
                        ForEach(1...7, id: \.self) { d in
                            let on = entry.days.contains(d)
                            Button(String(Calendar.current.veryShortWeekdaySymbols[d - 1])) {
                                if on { entry.days.remove(d) } else { entry.days.insert(d) }
                            }
                            .frame(width: 34, height: 34)
                            .background(on ? Color.rotatoAccent.opacity(0.3) : .clear, in: Circle())
                            .overlay(Circle().stroke(on ? Color.rotatoAccent : .secondary.opacity(0.4)))
                            .buttonStyle(.plain)
                        }
                    }
                    Toggle("On", isOn: $entry.enabled)
                }
                Section {
                    ForEach(model.visibleCollections) { c in
                        Button {
                            if entry.listIds.contains(c.id) { entry.listIds.remove(c.id) } else { entry.listIds.insert(c.id) }
                        } label: {
                            HStack {
                                Image(systemName: entry.listIds.contains(c.id) ? "checkmark.circle.fill" : "circle")
                                    .foregroundStyle(entry.listIds.contains(c.id) ? Color.rotatoAccent : .secondary)
                                Text(c.name).foregroundStyle(.primary)
                            }
                        }
                    }
                } header: {
                    Text("Collections")
                } footer: {
                    Text(model.lockedHiddenCount > 0 ? "Unlock locked collections in Collections to schedule them." : "None picked: the usual rotation collections.")
                }
                Section {
                    Toggle("Only on certain dates", isOn: Binding(
                        get: { entry.dateRange != nil },
                        set: { on in entry.dateRange = on ? (entry.dateRange ?? DateRange(startMonth: 12, startDay: 1, endMonth: 12, endDay: 26)) : nil }
                    ))
                    if entry.dateRange != nil {
                        monthDay("From", month: rangeBinding(\.startMonth), day: rangeBinding(\.startDay))
                        monthDay("To", month: rangeBinding(\.endMonth), day: rangeBinding(\.endDay))
                    }
                } footer: {
                    Text("Seasonal: repeats every year, and wins over weekly schedules while it's on.")
                }
            }
            .navigationTitle("Schedule")
            .inlineTitle()
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save") { onSave(entry); dismiss() }.disabled(entry.days.isEmpty)
                }
            }
        }
    }

    private func rangeBinding(_ key: WritableKeyPath<DateRange, Int>) -> Binding<Int> {
        Binding(get: { entry.dateRange?[keyPath: key] ?? 1 }, set: { entry.dateRange?[keyPath: key] = $0 })
    }

    private func monthDay(_ title: String, month: Binding<Int>, day: Binding<Int>) -> some View {
        HStack {
            Text(title)
            Spacer()
            Picker("Month", selection: month) {
                ForEach(1...12, id: \.self) { Text(Calendar.current.shortMonthSymbols[$0 - 1]).tag($0) }
            }
            .labelsHidden()
            Picker("Day", selection: day) {
                ForEach(1...31, id: \.self) { Text("\($0)").tag($0) }
            }
            .labelsHidden()
        }
    }
}
