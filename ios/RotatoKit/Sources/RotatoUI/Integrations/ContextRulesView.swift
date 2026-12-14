import RotatoKit
import SwiftUI

/// Picks a collection id, or none.
private struct CollectionChoice: View {
    @Environment(AppModel.self) private var model
    let title: String
    let noneLabel: String
    @Binding var selection: String

    var body: some View {
        Picker(title, selection: $selection) {
            Text(noneLabel).tag("")
            ForEach(model.visibleCollections) { c in Text(c.name).tag(c.id) }
        }
    }
}

/// Rain, snow, clear skies and so on each rotate from their own collection (WeatherRules on Android).
struct WeatherRulesView: View {
    @Environment(AppModel.self) private var model
    @State private var search = ""
    @State private var results: [WeatherPlace] = []
    @State private var searching = false

    var body: some View {
        let s = model.contextRules
        Form {
            Section {
                Toggle("Weather rules", isOn: Binding(get: { s.weatherEnabled }, set: { on in
                    model.updateContextRules { $0.weatherEnabled = on }
                    if on { Task { await model.refreshWeather() } }
                }))
                if let kind = s.cachedKind, s.cachedAt > 0 {
                    LabeledContent("Now") {
                        Text("\(kind.label), \(Int(s.cachedTemp.rounded()))°")
                    }
                }
            } footer: {
                Text("Weather comes from Open-Meteo (free, no account) at most every 30 minutes and is checked each time your rotation shortcut runs. Weather wins over place rules; a seasonal schedule in its dates wins over both.")
            }

            Section("Where") {
                Toggle("Use my location", isOn: Binding(get: { s.useDeviceLocation }, set: { on in
                    model.updateContextRules { $0.useDeviceLocation = on }
                    if on { Task { await model.refreshWeather() } }
                }))
                if let p = s.weatherPlace { LabeledContent("Place", value: p.name) }
                if !s.useDeviceLocation {
                    TextField("Search for a town or city", text: $search).onSubmit { Task { await find() } }
                    if searching { ProgressView() }
                    ForEach(results, id: \.self) { p in
                        Button(p.name) {
                            model.updateContextRules { $0.weatherPlace = p; $0.cachedAt = 0 }
                            results = []; search = ""
                            Task { await model.refreshWeather() }
                        }
                    }
                }
            }

            Section {
                ForEach(WeatherKind.allCases) { kind in
                    CollectionChoice(title: kind.label, noneLabel: "No rule", selection: Binding(
                        get: { s.weatherRules[kind.rawValue] ?? "" },
                        set: { id in model.updateContextRules { $0.weatherRules[kind.rawValue] = id.isEmpty ? nil : id } }
                    ))
                }
                CollectionChoice(title: "Any other weather", noneLabel: "Leave rotation as it is", selection: Binding(
                    get: { s.weatherOtherwise }, set: { id in model.updateContextRules { $0.weatherOtherwise = id } }
                ))
            } header: {
                Text("Collections")
            }
        }
        .navigationTitle("Weather")
        .inlineTitle()
    }

    private func find() async {
        searching = true
        results = await WeatherRules.searchPlaces(search)
        searching = false
    }
}

/// Which collection to rotate from depends on where you are (PlaceRules on Android). iOS keeps
/// the Wi-Fi name from apps, so a Shortcuts automation tells Rotato where you are.
struct PlaceRulesView: View {
    @Environment(AppModel.self) private var model
    @State private var newName = ""

    var body: some View {
        let s = model.contextRules
        Form {
            Section {
                Toggle("Place rules", isOn: Binding(get: { s.placeEnabled }, set: { on in model.updateContextRules { $0.placeEnabled = on } }))
                LabeledContent("You're at", value: s.currentPlace.isBlank ? "Not told yet" : s.currentPlace)
            } footer: {
                Text("Checked each time your rotation shortcut runs.")
            }

            Section("Places") {
                ForEach(s.placeRules) { rule in
                    CollectionChoice(title: rule.name, noneLabel: "No collection", selection: Binding(
                        get: { rule.collectionId },
                        set: { id in model.updateContextRules { st in
                            if let i = st.placeRules.firstIndex(where: { $0.id == rule.id }) { st.placeRules[i].collectionId = id }
                        } }
                    ))
                }
                .onDelete { idx in model.updateContextRules { $0.placeRules.remove(atOffsets: idx) } }
                HStack {
                    TextField("Add a place (Home, Work…)", text: $newName)
                    Button("Add") {
                        let n = newName.trimmingCharacters(in: .whitespaces)
                        guard !n.isEmpty, !s.placeRules.contains(where: { $0.name.caseInsensitiveCompare(n) == .orderedSame }) else { return }
                        model.updateContextRules { $0.placeRules.append(PlaceRule(name: n, collectionId: model.visibleCollections.first?.id ?? "")) }
                        newName = ""
                    }
                    .disabled(newName.isBlank)
                }
                CollectionChoice(title: "Everywhere else", noneLabel: "Leave rotation as it is", selection: Binding(
                    get: { s.placeElsewhere }, set: { id in model.updateContextRules { $0.placeElsewhere = id } }
                ))
            }

            Section {
                Text("1. In Shortcuts › Automation, make a new automation: \"Wi-Fi\" (when joining your home network) or \"Arrive\" at a location.")
                Text("2. Add Rotato's \"Set Rotato Place\" action and type the place's name exactly as above.")
                Text("3. For leaving, make a \"Leave\" or Wi-Fi disconnect automation with the place \"\(PlaceRules.elsewhere)\".")
                Text("Set them to run immediately so they don't ask each time.")
            } header: {
                Text("Telling Rotato where you are")
            }
            .font(.footnote)
        }
        .navigationTitle("Places")
        .inlineTitle()
    }
}

/// Album art (or an artist's collection) while music plays (NowPlaying on Android).
struct NowPlayingRulesView: View {
    @Environment(AppModel.self) private var model
    @State private var newArtist = ""
    @State private var track: PlayingTrack?

    var body: some View {
        let s = model.contextRules
        Form {
            Section {
                Toggle("Now playing", isOn: Binding(get: { s.nowPlayingEnabled }, set: { on in
                    if on {
                        Task {
                            if await model.requestMusicAccess() { model.updateContextRules { $0.nowPlayingEnabled = true } }
                            else { model.showToast("Allow Media & Apple Music for Rotato in Settings to use this") }
                        }
                    } else {
                        model.updateContextRules { $0.nowPlayingEnabled = false }
                    }
                }))
                Toggle("Album art for other music", isOn: Binding(get: { s.albumArt }, set: { v in model.updateContextRules { $0.albumArt = v } }))
                    .disabled(!s.nowPlayingEnabled)
                if let track {
                    LabeledContent("Playing", value: [track.title, track.artist].filter { !$0.isEmpty }.joined(separator: " · "))
                }
            } footer: {
                Text("While the Music app plays, each rotation shows the album art over a blurred copy of itself, or a wallpaper from the artist's collection below. When the music stops, rotation carries on. iOS only shares what the Music app plays, so Spotify and other players don't count.")
            }

            Section("Artists") {
                ForEach(s.artistRules) { rule in
                    CollectionChoice(title: rule.artist, noneLabel: "No collection", selection: Binding(
                        get: { rule.collectionId },
                        set: { id in model.updateContextRules { st in
                            if let i = st.artistRules.firstIndex(where: { $0.id == rule.id }) { st.artistRules[i].collectionId = id }
                        } }
                    ))
                }
                .onDelete { idx in model.updateContextRules { $0.artistRules.remove(atOffsets: idx) } }
                HStack {
                    TextField(s.lastArtist.isEmpty ? "Artist" : s.lastArtist, text: $newArtist)
                    Button("Add") {
                        let a = newArtist.isBlank ? s.lastArtist : newArtist.trimmingCharacters(in: .whitespaces)
                        guard !a.isEmpty else { return }
                        model.updateContextRules { $0.artistRules.append(ArtistRule(artist: a, collectionId: model.visibleCollections.first?.id ?? "")) }
                        newArtist = ""
                    }
                    .disabled(newArtist.isBlank && s.lastArtist.isEmpty)
                }
            }
        }
        .navigationTitle("Now playing")
        .inlineTitle()
        .onAppear { if s.nowPlayingEnabled { track = model.currentTrack() } }
    }
}

/// MyAnimeList and the rules that switch collections with the weather, place and music.
struct IntegrationsView: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        let s = model.contextRules
        Form {
            Section {
                NavigationLink { MALSettingsView() } label: {
                    LabeledContent("MyAnimeList", value: model.mal.isLinked ? "\(model.mal.entries.count) shows" : "Not connected")
                }
            }
            Section {
                NavigationLink { WeatherRulesView() } label: { LabeledContent("Weather", value: s.weatherEnabled ? "On" : "Off") }
                NavigationLink { PlaceRulesView() } label: { LabeledContent("Places", value: s.placeEnabled ? "On" : "Off") }
                NavigationLink { NowPlayingRulesView() } label: { LabeledContent("Now playing", value: s.nowPlayingEnabled ? "On" : "Off") }
            } header: {
                Text("Rotation rules")
            } footer: {
                Text("Each rule switches which collection your rotation shortcut draws from. Their collections are downloaded ahead of time.")
            }
        }
        .navigationTitle("Integrations")
        .inlineTitle()
    }
}
