import RotatoKit
import SwiftUI

/// Three steps from a show on the user's MyAnimeList to a wallpaper collection
/// (AnimeCollectionBuilder on Android): pick a show, check how image sites tag it and which
/// characters to include with a live preview, then name it and decide how it's used.
struct AnimeCollectionBuilder: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    /// Editing an anime collection instead of making one.
    let existing: WallpaperCollection?

    private enum Step { case pick, look, finish }
    @State private var step: Step = .pick
    @State private var pickedTitle: String?
    @State private var seriesTag = ""
    @State private var characters: [String] = []
    @State private var together = false
    @State private var name = ""
    @State private var fillCount = 25
    @State private var autoAdd = false
    @State private var sourceKey = ""
    @State private var nsfwOff = false
    @State private var minResolution: MinResolution = .ANY
    @State private var aspectRatio: AspectRatio = .ANY
    @State private var started = false
    @State private var saving = false

    private var picked: MalAnimeEntry? {
        pickedTitle.map { t in model.mal.entries.first { $0.title == t } ?? MalAnimeEntry(title: t) }
    }

    var body: some View {
        NavigationStack {
            Group {
                switch step {
                case .pick: AnimePickStep(onPick: choose) { shows, rotate in
                    Task { await model.quickStartAnime(shows, addToRotation: rotate) }
                    dismiss()
                }
                case .look:
                    if let entry = picked {
                        AnimeLookStep(entry: entry, seriesTag: $seriesTag, characters: $characters, together: $together)
                    }
                case .finish: finishStep
                }
            }
            .navigationTitle(title)
            .inlineTitle()
            .toolbar { toolbar }
            .safeAreaInset(edge: .bottom) { bottomBar }
        }
        .onAppear(perform: start)
    }

    private var title: String {
        switch step {
        case .pick: "New anime collection"
        case .look: picked?.displayTitle ?? ""
        case .finish: "Almost done"
        }
    }

    @ToolbarContentBuilder
    private var toolbar: some ToolbarContent {
        ToolbarItem(placement: .cancellationAction) {
            if step == .finish || (step == .look && existing == nil) {
                Button("Back") { step = step == .finish ? .look : .pick }
            } else {
                Button("Cancel") { dismiss() }
            }
        }
    }

    @ViewBuilder
    private var bottomBar: some View {
        if step == .look {
            HStack {
                Text(characters.isEmpty ? "Any art of the show" : "\(characters.count) character\(characters.count == 1 ? "" : "s") picked")
                    .font(.footnote).foregroundStyle(.secondary)
                Spacer()
                Button("Next") { step = .finish }.buttonStyle(.borderedProminent)
            }
            .padding().background(.bar)
        } else if step == .finish {
            HStack {
                Spacer()
                Button {
                    save()
                } label: {
                    if saving { ProgressView() } else { Text(existing == nil ? "Create collection" : "Save changes") }
                }
                .buttonStyle(.borderedProminent)
                .disabled(name.isBlank || picked == nil || saving)
            }
            .padding().background(.bar)
        }
    }

    private func start() {
        guard !started else { return }
        started = true
        if let c = existing, let cfg = c.malConfig {
            step = .look
            pickedTitle = cfg.animeTitle
            seriesTag = cfg.animeQuery
            characters = cfg.characterTags
            together = !cfg.matchAny && cfg.characterTags.count > 1
            name = c.name
            fillCount = cfg.fillCount
            autoAdd = cfg.autoAddToLibrary || c.useAsRotation
            sourceKey = model.sources.first { $0.pluginId == cfg.sourcePluginId && $0.instanceId == cfg.sourceInstanceId }?.id ?? ""
            nsfwOff = cfg.nsfwOverride == false
            minResolution = cfg.minResolution
            aspectRatio = cfg.aspectRatio
        } else if model.mal.isLinked {
            Task { await model.malClient.refreshIfStale(maxAge: 3600); model.reload() }
        }
    }

    private func choose(_ entry: MalAnimeEntry) {
        if pickedTitle != entry.title { seriesTag = ""; characters = [] }
        pickedTitle = entry.title
        if existing == nil || name.isBlank { name = entry.displayTitle }
        step = .look
    }

    private var finishStep: some View {
        Form {
            Section("Collection name") { TextField("Name", text: $name) }
            Section("How many to start with") {
                Picker("Images", selection: $fillCount) {
                    ForEach([(10, "A few"), (25, "A good mix"), (50, "Plenty"), (100, "Loads")], id: \.0) { option in
                        Text("\(option.1) · \(option.0)").tag(option.0)
                    }
                }
                .pickerStyle(.inline)
                .labelsHidden()
            }
            Section {
                Toggle("Use as wallpapers", isOn: $autoAdd)
            } footer: {
                Text("Adds this collection to your wallpaper rotation.")
            }
            Section("More options") {
                Picker("Search", selection: $sourceKey) {
                    Text("All my sources").tag("")
                    ForEach(model.enabledSources) { s in Text(sourceLabel(s)).tag(s.id) }
                }
                if model.settings.effectiveNsfw {
                    Toggle("Keep it safe for work", isOn: $nsfwOff)
                }
                Picker("Min resolution", selection: $minResolution) {
                    ForEach(MinResolution.allCases, id: \.self) { Text($0.label).tag($0) }
                }
                Picker("Shape", selection: $aspectRatio) {
                    ForEach(AspectRatio.allCases, id: \.self) { Text($0.label).tag($0) }
                }
            }
        }
    }

    private func sourceLabel(_ s: SourceConfig) -> String {
        let n = model.manifest(for: s)?.name ?? s.pluginId.capitalized
        return s.instanceId.isEmpty ? n : "\(n) r/\(s.instanceId)"
    }

    private func save() {
        guard let entry = picked else { return }
        let source = model.sources.first { $0.id == sourceKey }
        let config = MalCollectionConfig(
            animeTitle: entry.title,
            animeQuery: normalizeBooruQuery(seriesTag.isBlank ? AnimeTagResolver.fallbackQuery(entry) : seriesTag),
            characterTags: characters,
            sourcePluginId: source?.pluginId,
            sourceInstanceId: source?.instanceId ?? "",
            fillCount: fillCount,
            matchAny: characters.count > 1 && !together,
            autoAddToLibrary: autoAdd,
            nsfwOverride: nsfwOff ? false : nil,
            minResolution: minResolution,
            aspectRatio: aspectRatio,
            useMalFilter: existing?.malConfig?.useMalFilter ?? false
        )
        saving = true
        let finalName = name.trimmingCharacters(in: .whitespaces)
        Task {
            if let existing { await model.updateAnimeCollection(existing, name: finalName, config: config) }
            else { await model.createAnimeCollection(name: finalName, config: config) }
            saving = false
            dismiss()
        }
    }
}

// MARK: Pick a show

private enum ShowSort: String, CaseIterable { case favourites = "Favourites", az = "A–Z", newest = "Newest" }

private struct AnimePickStep: View {
    @Environment(AppModel.self) private var model
    let onPick: (MalAnimeEntry) -> Void
    let onQuickStart: ([MalAnimeEntry], Bool) -> Void
    @State private var query = ""
    @State private var status: String?
    @State private var sort: ShowSort = .favourites
    @State private var quickRotate = false

    var body: some View {
        let entries = model.mal.entries
        if entries.isEmpty {
            ContentUnavailableView {
                Label(model.mal.isLinked ? "Your MyAnimeList hasn't loaded yet" : "Connect MyAnimeList first", systemImage: "sparkles.tv")
            } description: {
                Text(model.mal.isLinked ? "Pull your list and pick any show you've watched." : "Sign in under Settings › MyAnimeList and your shows will appear here.")
            } actions: {
                if model.mal.isLinked {
                    if model.malBusy { ProgressView() } else { Button("Load my list") { Task { await model.refreshMal() } }.buttonStyle(.borderedProminent) }
                } else {
                    NavigationLink("Open MyAnimeList settings") { MALSettingsView() }.buttonStyle(.borderedProminent)
                }
            }
        } else {
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    Text("Pick a show you love and Rotato gathers its art from your sources into a collection you can rotate through.")
                        .font(.subheadline).foregroundStyle(.secondary)
                    filters(entries)
                    let favourites = Array(entries.filter { $0.score >= 8 }.sorted { $0.score > $1.score }.prefix(3))
                    if favourites.count >= 2 && query.isBlank && status == nil { quickStart(favourites) }
                    let shown = self.shown(entries)
                    if shown.isEmpty {
                        Text("Nothing on your list matches \"\(query)\".").foregroundStyle(.secondary).padding(.vertical, 24)
                    }
                    LazyVGrid(columns: [GridItem(.adaptive(minimum: 104), spacing: 10)], spacing: 12) {
                        ForEach(shown) { e in
                            Button { onPick(e) } label: { poster(e) }.buttonStyle(.plain)
                        }
                    }
                }
                .padding()
            }
            .searchable(text: $query, prompt: "Search your list")
        }
    }

    private func filters(_ entries: [MalAnimeEntry]) -> some View {
        let statuses = entries.map(\.status).filter { !$0.isEmpty }.reduce(into: [String]()) { if !$0.contains($1) { $0.append($1) } }
        return ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                if statuses.count > 1 {
                    chip("All", status == nil) { status = nil }
                    ForEach(statuses, id: \.self) { s in chip(malStatusLabel(s), status == s) { status = status == s ? nil : s } }
                    Divider().frame(height: 20)
                }
                ForEach(ShowSort.allCases, id: \.self) { s in
                    if !(s == .newest && !entries.contains { $0.year > 0 }) && !(s == .favourites && !entries.contains { $0.score > 0 }) {
                        chip(s.rawValue, sort == s) { sort = s }
                    }
                }
            }
        }
    }

    private func chip(_ label: String, _ on: Bool, _ action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(label).font(.subheadline)
                .padding(.horizontal, 12).padding(.vertical, 6)
                .background(on ? Color.accentColor.opacity(0.2) : Color.secondary.opacity(0.12), in: Capsule())
        }
        .buttonStyle(.plain)
    }

    private func shown(_ entries: [MalAnimeEntry]) -> [MalAnimeEntry] {
        let q = query.trimmingCharacters(in: .whitespaces)
        let list = entries.filter { e in
            (status == nil || e.status == status) && (q.isEmpty || [e.displayTitle, e.title, e.japaneseTitle].contains { $0.localizedCaseInsensitiveContains(q) }
                || e.synonyms.contains { $0.localizedCaseInsensitiveContains(q) })
        }
        switch sort {
        case .favourites: return list.sorted { $0.score != $1.score ? $0.score > $1.score : $0.displayTitle.lowercased() < $1.displayTitle.lowercased() }
        case .az: return list.sorted { $0.displayTitle.lowercased() < $1.displayTitle.lowercased() }
        case .newest: return list.sorted { $0.year > $1.year }
        }
    }

    private func quickStart(_ favourites: [MalAnimeEntry]) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Label("Quick start", systemImage: "sparkles").font(.headline)
            Text("One tap makes a collection for each of your top shows: \(favourites.map(\.displayTitle).joined(separator: ", ")).")
                .font(.footnote)
            Toggle("Add them to my wallpaper rotation", isOn: $quickRotate).font(.footnote)
            Button("Make \(favourites.count)") { onQuickStart(favourites, quickRotate) }.buttonStyle(.borderedProminent)
        }
        .padding()
        .background(Color.accentColor.opacity(0.12), in: RoundedRectangle(cornerRadius: 18))
    }

    private func poster(_ e: MalAnimeEntry) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Color.secondary.opacity(0.15)
                .aspectRatio(0.68, contentMode: .fit)
                .overlay {
                    if !e.picture.isEmpty { RemoteImage(e.picture, maxPixel: 400) } else { Image(systemName: "sparkles.tv").font(.title).foregroundStyle(.secondary) }
                }
                .clipShape(RoundedRectangle(cornerRadius: 12))
                .overlay(alignment: .topLeading) {
                    HStack(spacing: 4) {
                        if e.score > 0 { pill("★ \(e.score)") }
                        if e.status == "watching" { pill("Watching") }
                    }
                    .padding(6)
                }
            Text(e.displayTitle).font(.caption.weight(.semibold)).lineLimit(2)
            if let original = e.originalTitle { Text(original).font(.caption2).foregroundStyle(.secondary).lineLimit(1) }
        }
    }

    private func pill(_ text: String) -> some View {
        Text(text).font(.caption2.weight(.semibold)).foregroundStyle(.white)
            .padding(.horizontal, 6).padding(.vertical, 3)
            .background(.black.opacity(0.55), in: Capsule())
    }
}

// MARK: How sites tag it, characters, preview

private struct AnimeLookStep: View {
    @Environment(AppModel.self) private var model
    let entry: MalAnimeEntry
    @Binding var seriesTag: String
    @Binding var characters: [String]
    @Binding var together: Bool
    @State private var series: [TagMatch]?
    @State private var cast: [TagMatch] = []
    @State private var castLoading = false
    @State private var customTag = ""
    @State private var showCustom = false
    @State private var characterSearch = ""
    @State private var characterResults: [TagMatch] = []
    @State private var preview: [Wallpaper]?

    private var query: String { characters.isEmpty ? seriesTag : characters.joined(separator: " ") }
    private var matchAny: Bool { characters.count > 1 && !together }

    var body: some View {
        Form {
            Section {
                HStack(spacing: 14) {
                    if !entry.picture.isEmpty {
                        RemoteImage(entry.picture, maxPixel: 300).frame(width: 64, height: 94).clipShape(RoundedRectangle(cornerRadius: 10))
                    }
                    VStack(alignment: .leading, spacing: 3) {
                        Text(entry.displayTitle).font(.headline)
                        if let o = entry.originalTitle { Text(o).font(.caption).foregroundStyle(.secondary) }
                        let meta = [entry.year > 0 ? "\(entry.year)" : nil, entry.status.isEmpty ? nil : malStatusLabel(entry.status),
                                    entry.score > 0 ? "You rated it \(entry.score)" : nil].compactMap { $0 }
                        if !meta.isEmpty { Text(meta.joined(separator: " · ")).font(.caption2).foregroundStyle(.secondary) }
                    }
                }
            }

            Section {
                if let found = series {
                    let options = found.map { ($0.name, "\($0.label) · \(compact($0.postCount))") }
                        + (seriesTag.isEmpty || found.contains { $0.name == seriesTag } ? [] : [(seriesTag, seriesTag.replacingOccurrences(of: "_", with: " "))])
                    FlowLayout(spacing: 8) {
                        ForEach(options, id: \.0) { option in
                            chip(option.1, seriesTag == option.0) { seriesTag = option.0; characters = [] }
                        }
                        chip("Use another tag", showCustom) { showCustom.toggle() }
                    }
                    .padding(.vertical, 4)
                    if found.isEmpty {
                        Text("Couldn't confirm a tag for this show, so Rotato will search for \"\(seriesTag.replacingOccurrences(of: "_", with: " "))\". Check the preview below.")
                            .font(.caption).foregroundStyle(.secondary)
                    }
                    if showCustom {
                        HStack {
                            TextField("e.g. my_hero_academia", text: $customTag).plainTextEntry()
                            Button("Use") {
                                seriesTag = normalizeBooruQuery(customTag); characters = []; showCustom = false
                            }
                            .disabled(customTag.isBlank)
                        }
                    }
                } else {
                    HStack(spacing: 8) { ProgressView(); Text("Looking it up…").font(.caption) }
                }
            } header: {
                Text("How image sites tag it")
            } footer: {
                Text("Sites tag a series once, usually under its own name, so seasons and subtitles are dropped.")
            }

            Section {
                if castLoading { HStack(spacing: 8) { ProgressView(); Text("Finding the cast…").font(.caption) } }
                let chips = (cast.map(\.name) + characters).reduce(into: [String]()) { if !$0.contains($1) { $0.append($1) } }
                if !chips.isEmpty {
                    FlowLayout(spacing: 8) {
                        ForEach(chips, id: \.self) { tag in
                            let on = characters.contains(tag)
                            chip(characterLabel(tag), on) { if on { characters.removeAll { $0 == tag } } else { characters.append(tag) } }
                        }
                    }
                    .padding(.vertical, 4)
                } else if !castLoading {
                    Text("No cast list found. You can still search for a character below.").font(.caption).foregroundStyle(.secondary)
                }
                TextField("Add someone else", text: $characterSearch).plainTextEntry()
                if !characterResults.isEmpty {
                    FlowLayout(spacing: 8) {
                        ForEach(characterResults) { m in
                            chip("\(characterLabel(m.name)) · \(compact(m.postCount))", characters.contains(m.name)) {
                                if !characters.contains(m.name) { characters.append(m.name) }
                                characterSearch = ""
                            }
                        }
                    }
                    .padding(.vertical, 4)
                }
                if characters.count > 1 {
                    Picker("Pictures with", selection: $together) {
                        Text("Any of them").tag(false)
                        Text("All together").tag(true)
                    }
                    .pickerStyle(.segmented)
                }
            } header: {
                Text("Only certain characters?")
            } footer: {
                Text("Optional. Leave empty for any art of the show.")
            }

            Section {
                if let items = preview, !query.isEmpty {
                    if items.isEmpty {
                        Text(characters.isEmpty ? "Nothing found with this tag on your sources. Try another tag above."
                             : "Nothing found for this mix. Try fewer characters or \"Any of them\".")
                            .font(.callout).foregroundStyle(.red)
                    } else {
                        LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 6), count: 3), spacing: 6) {
                            ForEach(items) { wp in
                                Color.secondary.opacity(0.15).aspectRatio(0.75, contentMode: .fit)
                                    .overlay { RemoteImage(wp.thumbUrl, maxPixel: 300) }
                                    .clipShape(RoundedRectangle(cornerRadius: 8))
                                    .nsfwBlur(wp.isNsfw, key: wp.key)
                            }
                        }
                    }
                } else {
                    HStack(spacing: 8) { ProgressView(); Text("Loading a preview…").font(.caption) }
                }
            } header: {
                Text("Preview")
            } footer: {
                Text("A sample of what your sources have right now.")
            }
        }
        .task(id: entry.title) {
            let found = await AnimeTagResolver.seriesTags(entry)
            series = found
            if seriesTag.isEmpty { seriesTag = found.first?.name ?? AnimeTagResolver.fallbackQuery(entry) }
        }
        .task(id: seriesTag) {
            guard !seriesTag.isEmpty else { return }
            castLoading = true
            cast = await AnimeTagResolver.characters(seriesTag)
            castLoading = false
        }
        .task(id: characterSearch) {
            let text = characterSearch.trimmingCharacters(in: .whitespaces)
            guard text.count >= 2 else { characterResults = []; return }
            try? await Task.sleep(nanoseconds: 300_000_000)
            if Task.isCancelled { return }
            characterResults = await AnimeTagResolver.search(text)
        }
        .task(id: "\(query)|\(matchAny)") {
            guard !query.isEmpty else { return }
            preview = nil
            try? await Task.sleep(nanoseconds: 350_000_000)
            if Task.isCancelled { return }
            let db = model.db, q = query, any = matchAny
            let items = await MalCollections.preview(tags: q, matchAny: any, db: db)
            if !Task.isCancelled { preview = items }
        }
    }

    private func chip(_ label: String, _ on: Bool, _ action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 4) {
                if on { Image(systemName: "checkmark.circle.fill").font(.caption) }
                Text(label).font(.subheadline)
            }
            .padding(.horizontal, 10).padding(.vertical, 6)
            .background(on ? Color.accentColor.opacity(0.2) : Color.secondary.opacity(0.12), in: Capsule())
        }
        .buttonStyle(.plain)
    }

    private func characterLabel(_ tag: String) -> String {
        // "kamado_tanjirou_(kimetsu_no_yaiba)" → "Kamado Tanjirou"
        let base = tag.replacingOccurrences(of: "_\\(.*\\)$", with: "", options: .regularExpression)
        return TagMatch(name: base, postCount: 0).label
    }

    private func compact(_ n: Int) -> String {
        n >= 1_000_000 ? String(format: "%.1fM", Double(n) / 1e6) : n >= 1000 ? "\(n / 1000)k" : "\(n)"
    }
}
