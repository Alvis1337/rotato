import AuthenticationServices
import RotatoKit
import SwiftUI

/// MyAnimeList: sign in (or read a public list by name), which statuses and scores count, and
/// what the list drives: Discover's general feed and anime collections.
struct MALSettingsView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.webAuthenticationSession) private var webAuth
    @State private var publicName = ""
    @State private var clientId = ""
    @State private var showClientId = false
    @State private var buildingAnime = false

    var body: some View {
        let mal = model.mal
        Form {
            Section {
                if mal.isLoggedIn {
                    LabeledContent("Signed in as", value: mal.username.isEmpty ? "MyAnimeList user" : mal.username)
                } else if !mal.publicUsername.isBlank {
                    LabeledContent("Public list", value: mal.publicUsername)
                }
                if mal.isLinked {
                    LabeledContent("Shows", value: "\(mal.entries.count)")
                    Button {
                        Task { await model.refreshMal() }
                    } label: {
                        HStack {
                            Label("Refresh my list", systemImage: "arrow.clockwise")
                            if model.malBusy { Spacer(); ProgressView() }
                        }
                    }
                    .disabled(model.malBusy)
                    Button("Disconnect", role: .destructive) { model.signOutMal() }
                } else {
                    Button {
                        Task { await signIn() }
                    } label: {
                        HStack {
                            Label("Sign in to MyAnimeList", systemImage: "person.crop.circle.badge.checkmark")
                            if model.malBusy { Spacer(); ProgressView() }
                        }
                    }
                    .disabled(model.malBusy)
                }
                if let err = model.malError {
                    Label(err, systemImage: "exclamationmark.triangle").font(.caption).foregroundStyle(.orange)
                }
            } header: {
                Text("Account")
            } footer: {
                Text("Your list steers Discover toward shows you watch and powers anime collections. Rotato only reads it.")
            }

            if !mal.isLinked {
                Section {
                    TextField("MyAnimeList username", text: $publicName).plainTextEntry()
                    Button("Use this public list") {
                        let name = publicName.trimmingCharacters(in: .whitespaces)
                        guard !name.isEmpty else { return }
                        model.updateMal { $0.publicUsername = name }
                        Task { await model.refreshMal() }
                    }
                    .disabled(publicName.isBlank || model.malBusy)
                } header: {
                    Text("Or read a public list")
                } footer: {
                    Text("No sign-in needed when your list is public on MyAnimeList.")
                }
            }

            Section {
                ForEach(MalState.allStatuses, id: \.self) { status in
                    Toggle(malStatusLabel(status), isOn: Binding(
                        get: { mal.filterStatuses.contains(status) },
                        set: { on in
                            var s = mal.filterStatuses.filter { $0 != status }
                            if on { s.append(status) }
                            model.setMalStatuses(MalState.allStatuses.filter(s.contains))
                        }
                    ))
                }
                Picker("Lowest score", selection: Binding(get: { mal.filterMinScore }, set: { v in model.updateMal { $0.filterMinScore = v } })) {
                    Text("Any").tag(0)
                    ForEach(5...10, id: \.self) { Text("\($0)+").tag($0) }
                }
            } header: {
                Text("Which shows count")
            } footer: {
                Text("Shows you scored below the lowest score are left out of Discover. Unscored shows count only with Any.")
            }

            Section("Use my list") {
                Toggle("In Discover's feed", isOn: Binding(
                    get: { model.settings.filters.useMalFilter },
                    set: { v in model.updateSettings { $0.filters.useMalFilter = v } }
                ))
                Button { buildingAnime = true } label: { Label("New anime collection", systemImage: "sparkles.tv") }
                if model.collections.contains(where: \.isMalManaged) {
                    Button { Task { await model.syncAnimeCollections() } } label: {
                        Label("Refresh anime collections", systemImage: "arrow.clockwise")
                    }
                }
            }

            Section {
                DisclosureGroup("Client ID", isExpanded: $showClientId) {
                    TextField("Your MyAnimeList client ID", text: $clientId).plainTextEntry()
                    Button("Save") { model.updateMal { $0.customClientId = clientId.trimmingCharacters(in: .whitespaces) } }
                }
            } footer: {
                Text(model.malClient.hasClientId && mal.customClientId.isBlank
                     ? "This build has a client ID. Only change it to use your own MyAnimeList app (redirect URL rotato://callback)."
                     : "Create an app at myanimelist.net/apiconfig with redirect URL rotato://callback and paste its client ID here.")
            }
        }
        .navigationTitle("MyAnimeList")
        .inlineTitle()
        .onAppear { clientId = mal.customClientId; showClientId = !model.malClient.hasClientId }
        .sheet(isPresented: $buildingAnime) { AnimeCollectionBuilder(existing: nil) }
    }

    private func signIn() async {
        do {
            let url = try model.malClient.authURL()
            let callback = try await webAuth.authenticate(using: url, callbackURLScheme: MALClient.callbackScheme)
            guard let code = MALClient.code(in: callback) else { model.malError = "MyAnimeList didn't finish signing in."; return }
            await model.finishMalSignIn(code: code)
        } catch let e as ASWebAuthenticationSessionError where e.code == .canceledLogin {
            return
        } catch {
            model.malError = error.localizedDescription
        }
    }
}
