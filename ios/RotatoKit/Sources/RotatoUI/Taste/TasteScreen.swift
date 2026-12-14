import RotatoKit
import SwiftUI

/// Taste (TasteScreen on Android): tag tiers for safe and NSFW posts, interest profiles that
/// steer Discover, what Discover has learned, and which tags turn up together in your saves.
public struct TasteScreen: View {
    @Environment(AppModel.self) private var model
    @State private var page: Page = .tiers

    enum Page: String, CaseIterable, Identifiable {
        case tiers = "Tiers", profiles = "Profiles", learned = "My Taste", coTags = "Co-tags"
        var id: String { rawValue }
    }

    public init() {}

    public var body: some View {
        VStack(spacing: 0) {
            Picker("Page", selection: $page) {
                ForEach(Page.allCases) { Text($0.rawValue).tag($0) }
            }
            .pickerStyle(.segmented)
            .padding(.horizontal)
            .padding(.vertical, 8)
            switch page {
            case .tiers: TiersPage()
            case .profiles: ProfilesPage()
            case .learned: LearnedPage()
            case .coTags: CoTagsPage()
            }
        }
        .navigationTitle("Taste")
        .inlineTitle()
    }
}

// MARK: - Tiers

private struct TiersPage: View {
    @Environment(AppModel.self) private var model
    @State private var nsfw = false
    @State private var adding: TagTier?
    @State private var newTag = ""

    var body: some View {
        List {
            if !model.settings.nsfwHidden {
                Section {
                    Picker("Posts", selection: $nsfw) {
                        Text("Safe").tag(false)
                        Text("NSFW").tag(true)
                    }
                    .pickerStyle(.segmented)
                } footer: {
                    Text("Never applies from both lists, whatever the NSFW setting. Love and Like rank posts first; Dislike ranks them last.")
                }
            }
            ForEach(TagTier.allCases.filter { $0 != .NEUTRAL }, id: \.self) { tier in
                Section {
                    let tags = tags(in: tier)
                    if tags.isEmpty {
                        Text("None yet").foregroundStyle(.secondary)
                    }
                    ForEach(tags, id: \.self) { tag in
                        HStack {
                            Text(tag.replacingOccurrences(of: "_", with: " "))
                            Spacer()
                            Menu {
                                ForEach(TagTier.allCases, id: \.self) { t in
                                    Button(t == .NEUTRAL ? "Remove" : t.label) { model.setTagTier(tag, t, nsfw: nsfw) }
                                }
                            } label: {
                                Image(systemName: "arrow.left.arrow.right.circle").foregroundStyle(.secondary)
                            }
                            .dockMenuStyle()
                        }
                    }
                    .onDelete { idx in for i in idx { model.setTagTier(tags[i], .NEUTRAL, nsfw: nsfw) } }
                    if adding == tier {
                        HStack {
                            TextField("Tag, like hatsune_miku", text: $newTag)
                                .plainTextEntry()
                                .onSubmit { add(tier) }
                            Button("Add") { add(tier) }.disabled(newTag.isBlank)
                        }
                    } else {
                        Button { adding = tier; newTag = "" } label: { Label("Add a \(tier.label) tag", systemImage: "plus") }
                    }
                } header: {
                    Label(tier.label, systemImage: icon(tier)).foregroundStyle(tier.color)
                }
            }
        }
        .groupedList()
    }

    private func tags(in tier: TagTier) -> [String] {
        let map = nsfw ? model.state.nsfwTagTiers : model.state.sfwTagTiers
        return map.filter { $0.value == tier }.map(\.key).sorted()
    }

    private func add(_ tier: TagTier) {
        for tag in newTag.split(whereSeparator: { $0 == "," || $0.isWhitespace }) {
            model.setTagTier(String(tag), tier, nsfw: nsfw)
        }
        newTag = ""
        adding = nil
    }

    private func icon(_ tier: TagTier) -> String {
        switch tier {
        case .LOVE: "heart.fill"
        case .LIKE: "hand.thumbsup.fill"
        case .NEUTRAL: "circle"
        case .DISLIKE: "hand.thumbsdown.fill"
        case .NEVER: "nosign"
        }
    }
}

// MARK: - Profiles

private struct ProfilesPage: View {
    @Environment(AppModel.self) private var model
    @State private var editing: InterestProfile?

    var body: some View {
        List {
            Section {
                ForEach(model.state.interestProfiles) { p in
                    HStack {
                        Button {
                            var q = p
                            q.isActive.toggle()
                            model.saveProfile(q)
                        } label: {
                            Image(systemName: p.isActive ? "checkmark.circle.fill" : "circle")
                                .foregroundStyle(p.isActive ? Color.rotatoAccent : .secondary)
                                .font(.title3)
                        }
                        .buttonStyle(.plain)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(p.name)
                            Text(summary(p)).font(.caption).foregroundStyle(.secondary).lineLimit(2)
                        }
                        Spacer()
                        Button("Edit") { editing = p }.buttonStyle(.borderless)
                    }
                }
                .onDelete { idx in for i in idx { model.deleteProfile(model.state.interestProfiles[i].id) } }
                Button { editing = InterestProfile(name: "") } label: { Label("New profile", systemImage: "plus") }
            } footer: {
                Text("Active profiles steer Discover: posts with their tags come first, and their excluded tags are hidden like Never tags.")
            }
        }
        .groupedList()
        .sheet(item: $editing) { p in ProfileEditor(profile: p) }
    }

    private func summary(_ p: InterestProfile) -> String {
        var parts: [String] = []
        if !p.includeTags.isEmpty { parts.append("+ " + p.includeTags.joined(separator: ", ")) }
        if !p.excludeTags.isEmpty { parts.append("− " + p.excludeTags.joined(separator: ", ")) }
        return parts.isEmpty ? "No tags yet" : parts.joined(separator: "  ")
    }
}

private struct ProfileEditor: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State var profile: InterestProfile
    @State private var include = ""
    @State private var exclude = ""

    var body: some View {
        NavigationStack {
            Form {
                TextField("Profile name", text: $profile.name)
                Section("More of") {
                    tagList(\.includeTags)
                    tagField($include) { profile.includeTags.append($0) }
                }
                Section("None of") {
                    tagList(\.excludeTags)
                    tagField($exclude) { profile.excludeTags.append($0) }
                }
                Toggle("Active", isOn: $profile.isActive)
            }
            .navigationTitle(profile.name.isBlank ? "New profile" : profile.name)
            .inlineTitle()
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save") {
                        profile.name = profile.name.trimmingCharacters(in: .whitespaces)
                        model.saveProfile(profile)
                        dismiss()
                    }
                    .disabled(profile.name.isBlank)
                }
            }
        }
    }

    private func tagList(_ key: WritableKeyPath<InterestProfile, [String]>) -> some View {
        ForEach(profile[keyPath: key], id: \.self) { Text($0.replacingOccurrences(of: "_", with: " ")) }
            .onDelete { profile[keyPath: key].remove(atOffsets: $0) }
    }

    private func tagField(_ text: Binding<String>, add: @escaping (String) -> Void) -> some View {
        HStack {
            TextField("Add a tag", text: text)
                .plainTextEntry()
                .onSubmit { commit(text, add) }
            Button("Add") { commit(text, add) }.disabled(text.wrappedValue.isBlank)
        }
    }

    private func commit(_ text: Binding<String>, _ add: (String) -> Void) {
        for t in text.wrappedValue.split(whereSeparator: { $0 == "," || $0.isWhitespace }) {
            let tag = normalizeTag(String(t))
            if !tag.isEmpty { add(tag) }
        }
        text.wrappedValue = ""
    }
}

// MARK: - What Discover learned

private struct LearnedPage: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        let weights = model.state.learnedWeights
        let liked = weights.filter { $0.value > 0 }.sorted { $0.value > $1.value }.prefix(40)
        let disliked = weights.filter { $0.value < 0 }.sorted { $0.value < $1.value }.prefix(40)
        List {
            if weights.isEmpty {
                Text("Discover learns from what you save, set, skip and block. Nothing yet.").foregroundStyle(.secondary)
            }
            if !liked.isEmpty {
                Section("Leaning toward") {
                    FlowLayout(spacing: 6) { ForEach(Array(liked), id: \.key) { chip($0.key) } }.padding(.vertical, 4)
                }
            }
            if !disliked.isEmpty {
                Section("Leaning away from") {
                    FlowLayout(spacing: 6) { ForEach(Array(disliked), id: \.key) { chip($0.key) } }.padding(.vertical, 4)
                }
            }
            if !weights.isEmpty {
                Section {
                    Button("Forget what Discover has learned", role: .destructive) {
                        model.updateState { $0.learnedWeights = [:] }
                        model.showToast("Learned taste reset")
                    }
                } footer: {
                    Text("Hold a tag to give it a tier.")
                }
            }
        }
        .groupedList()
    }

    private func chip(_ tag: String) -> some View {
        TagChip(tag: tag, isNsfw: false) { DiscoverSearchRequest.shared.send(tag) }
    }
}

// MARK: - Co-tags

/// Tags that turn up together in your saved wallpapers: search one to see its companions.
private struct CoTagsPage: View {
    @Environment(AppModel.self) private var model
    @State private var query = ""

    var body: some View {
        let map = coTags
        let keys = map.keys.filter { query.isBlank || $0.contains(normalizeTag(query)) }.sorted { (map[$0]?.count ?? 0) > (map[$1]?.count ?? 0) }
        List {
            Section {
                TextField("Search a tag", text: $query).plainTextEntry()
            }
            if map.isEmpty {
                Text("Save some wallpapers with tags and their companions show up here.").foregroundStyle(.secondary)
            }
            ForEach(keys.prefix(60), id: \.self) { tag in
                VStack(alignment: .leading, spacing: 6) {
                    Text(tag.replacingOccurrences(of: "_", with: " ")).font(.body.weight(.medium))
                    FlowLayout(spacing: 6) {
                        ForEach(map[tag] ?? [], id: \.self) { co in
                            Button(co.replacingOccurrences(of: "_", with: " ")) { query = co }
                                .buttonStyle(.bordered)
                                .controlSize(.small)
                        }
                    }
                }
                .padding(.vertical, 2)
            }
        }
        .groupedList()
    }

    /// For each saved tag (seen at least twice), the tags it most often appears with.
    private var coTags: [String: [String]] {
        var pairs: [String: [String: Int]] = [:]
        var counts: [String: Int] = [:]
        for e in model.entries {
            let tags = Array(Set(e.tags.map(normalizeTag).filter { !$0.isEmpty })).prefix(30)
            for t in tags { counts[t, default: 0] += 1 }
            for a in tags { for b in tags where a != b { pairs[a, default: [:]][b, default: 0] += 1 } }
        }
        var out: [String: [String]] = [:]
        for (tag, n) in counts where n >= 2 {
            let top = (pairs[tag] ?? [:]).filter { $0.value >= 2 }.sorted { $0.value > $1.value }.prefix(8).map(\.key)
            if !top.isEmpty { out[tag] = top }
        }
        return out
    }
}
