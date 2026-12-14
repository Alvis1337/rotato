import RotatoKit
import SwiftUI
#if os(iOS)
import UIKit
#endif

/// Full-screen swipeable viewer shared by Discover and Collections (FullscreenImage and
/// ViewerChrome on Android). `collectionId` is set when opened from a collection, which adds
/// "Remove from collection". Tap toggles the chrome. From Discover it also has a slideshow /
/// one-handed mode: the bars step aside for a thumb cluster in the bottom corner that can move on
/// by itself. Pictures move on after the chosen interval; videos play all the way through first
/// (hold to play at 2x and get there sooner).
public struct WallpaperViewer: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    let items: [Wallpaper]
    let collectionId: String?
    let slideshowAvailable: Bool
    var onNearEnd: (() -> Void)?
    @State private var index: Int
    @State private var chrome = true
    #if DEBUG
    @State private var expanded = ProcessInfo.processInfo.environment["ROTATO_OPEN_VIEWER"] == "2"
    #else
    @State private var expanded = false
    #endif
    @State private var preview: Wallpaper?
    @State private var slideshow: Bool
    @State private var slidePlaying = true
    @State private var slideProgress: Double = 0
    @State private var videoProgress: Double = 0
    @State private var showSlideSettings = false

    public init(
        items: [Wallpaper], startIndex: Int, collectionId: String? = nil,
        slideshowAvailable: Bool = false, startInSlideshow: Bool = false, onNearEnd: (() -> Void)? = nil
    ) {
        self.items = items
        self.collectionId = collectionId
        self.slideshowAvailable = slideshowAvailable
        self.onNearEnd = onNearEnd
        _index = State(initialValue: min(max(startIndex, 0), max(items.count - 1, 0)))
        _slideshow = State(initialValue: slideshowAvailable && startInSlideshow)
    }

    private var viewer: ViewerSettings { model.settings.viewer }

    /// The slideshow is moving on by itself: a timer for pictures, the end of playback for videos.
    private var slideTimerActive: Bool {
        slideshow && slidePlaying && viewer.slideshowIntervalSecs > 0 && !showSlideSettings && preview == nil
    }

    private var currentIsVideo: Bool { items.indices.contains(index) && items[index].isVideo }

    public var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            TabView(selection: $index) {
                ForEach(Array(items.enumerated()), id: \.offset) { i, wp in
                    WallpaperPage(
                        wallpaper: wp, isCurrent: i == index, exemptBlur: blurExempt,
                        onPlayedThrough: { if i == index && slideTimerActive { advance() } },
                        onProgress: { p in if i == index { videoProgress = p } }
                    )
                    .tag(i)
                }
            }
            .pagingTabs()
            .ignoresSafeArea()
            .simultaneousGesture(SpatialTapGesture().onEnded { tap($0.location) })

            if slideshow {
                slideshowControls
                    .transition(.opacity)
            } else if chrome, items.indices.contains(index) {
                let wp = items[index]
                VStack(alignment: .leading, spacing: 0) {
                    topBar(wp)
                    Spacer()
                    ViewerCard(
                        wallpaper: wp,
                        position: position,
                        expanded: $expanded,
                        onSkip: skip,
                        onSearchTag: { tag in
                            DiscoverSearchRequest.shared.send(tag)
                            dismiss()
                        },
                        onPreview: { preview = wp },
                        extra: collectionId.map { listId in
                            AnyView(Button(role: .destructive) {
                                removeFromCollection(listId)
                            } label: {
                                Label("Remove from this collection", systemImage: "trash")
                                    .font(.subheadline.weight(.medium))
                                    .frame(maxWidth: .infinity)
                                    .padding(.vertical, 12)
                                    .overlay(Capsule().stroke(.red.opacity(0.6)))
                            }
                            .buttonStyle(.plain)
                            .foregroundStyle(.red))
                        }
                    )
                    .padding(.horizontal, 10)
                    .padding(.bottom, 6)
                }
                .transition(.opacity)
            }
        }
        .statusBarHiddenCompat(!chrome || slideshow)
        .preferredColorScheme(.dark)
        .sheet(item: $preview) { wp in ScreenPreview(wallpaper: wp) }
        .sheet(isPresented: $showSlideSettings) { SlideshowSettingsSheet() }
        .onChange(of: index) { _, i in
            slideProgress = 0
            videoProgress = 0
            if !viewer.keepChromeHidden { chrome = true }
            if i >= items.count - 4 { onNearEnd?() }
        }
        // The picture timer: restarts on every page and whenever play/pause or the interval change.
        .task(id: "\(index)|\(items.count)|\(slideTimerActive)|\(viewer.slideshowIntervalSecs)|\(currentIsVideo)") {
            slideProgress = 0
            guard slideTimerActive, !currentIsVideo else { return }
            let total = Double(viewer.slideshowIntervalSecs)
            let step = 0.05
            var elapsed = 0.0
            while elapsed < total {
                try? await Task.sleep(nanoseconds: UInt64(step * 1_000_000_000))
                if Task.isCancelled { return }
                elapsed += step
                slideProgress = min(elapsed / total, 1)
            }
            advance()
        }
    }

    private var position: String? { items.count > 1 ? "\(index + 1) / \(items.count)" : nil }

    private func tap(_ location: CGPoint) {
        // In the slideshow a tap near either edge turns the page; elsewhere taps do nothing there.
        if slideshow {
            guard viewer.tapEdgesToTurn else { return }
            let width = screenWidth
            if location.x < width * 0.2 { back() } else if location.x > width * 0.8 { advance() }
            return
        }
        withAnimation(.easeInOut(duration: 0.2)) {
            if expanded { expanded = false } else { chrome.toggle() }
        }
    }

    private var screenWidth: CGFloat {
        #if os(iOS)
        (UIApplication.shared.connectedScenes.first as? UIWindowScene)?.screen.bounds.width ?? 390
        #else
        430
        #endif
    }

    private func advance() {
        if index < items.count - 1 { withAnimation { index += 1 } } else { onNearEnd?() }
    }

    private func back() {
        if index > 0 { withAnimation { index -= 1 } }
    }

    private func skip() {
        guard items.indices.contains(index) else { return }
        LearnedTaste.record(items[index].tags, .skipped, db: model.db)
        if index < items.count - 1 { withAnimation { index += 1 } } else { dismiss() }
    }

    // MARK: Slideshow

    private var slideshowControls: some View {
        let timed = viewer.slideshowIntervalSecs > 0
        let wp = items.indices.contains(index) ? items[index] : nil
        let left = viewer.controlsOnLeft
        return VStack {
            Spacer()
            HStack {
                if !left { Spacer() }
                VStack(alignment: left ? .leading : .trailing, spacing: 10) {
                    slideButton("xmark", "Exit slideshow", size: 40) { withAnimation { slideshow = false } }
                    slideButton("slider.horizontal.3", "Slideshow settings", size: 40) { showSlideSettings = true }
                    if let wp {
                        if viewer.slideshowActions.contains(ViewerSettings.actionSet) && !wp.isVideo {
                            slideButton("photo.on.rectangle", "Set as wallpaper") { Task { await model.setNow(wp) } }
                        }
                        if viewer.slideshowActions.contains(ViewerSettings.actionSave) {
                            let saved = model.isSaved(wp)
                            slideButton(saved ? "bookmark.fill" : "bookmark", saved ? "Saved" : "Save") {
                                Haptics.tap()
                                model.quickSave(wp)
                            }
                        }
                        if viewer.slideshowActions.contains(ViewerSettings.actionSkip) {
                            slideButton("hand.thumbsdown", "Not for me") { skip() }
                        }
                    }
                    HStack(spacing: 10) {
                        slideButton("chevron.left", "Previous") { back() }
                        if timed {
                            ZStack {
                                slideButton(slidePlaying ? "pause.fill" : "play.fill", slidePlaying ? "Pause" : "Play", size: 64) {
                                    slidePlaying.toggle()
                                }
                                if slidePlaying {
                                    Circle()
                                        .trim(from: 0, to: currentIsVideo ? videoProgress : slideProgress)
                                        .stroke(Color.rotatoAccent, style: StrokeStyle(lineWidth: 3, lineCap: .round))
                                        .rotationEffect(.degrees(-90))
                                        .frame(width: 64, height: 64)
                                        .allowsHitTesting(false)
                                }
                            }
                        }
                        slideButton("chevron.right", "Next", size: timed ? 52 : 64) { advance() }
                    }
                }
                if left { Spacer() }
            }
            .padding(.horizontal, 16)
            .padding(.bottom, 24)
        }
    }

    private func slideButton(_ icon: String, _ label: String, size: CGFloat = 52, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: icon)
                .font(.system(size: size * 0.36, weight: .semibold))
                .foregroundStyle(.white)
                .frame(width: size, height: size)
                .background(.black.opacity(0.45), in: Circle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(label)
    }

    private func topBar(_ wp: Wallpaper) -> some View {
        HStack(alignment: .top, spacing: 10) {
            ImageInfoPills(wallpaper: wp, position: position)
            Spacer(minLength: 0)
            if slideshowAvailable {
                Button { withAnimation { slideshow = true; slidePlaying = true } } label: { circleIcon("play.rectangle") }
                    .buttonStyle(.plain)
                    .accessibilityLabel("Slideshow")
            }
            Button { dismiss() } label: { circleIcon("xmark") }
                .buttonStyle(.plain)
        }
        .padding(.horizontal, 14)
        .padding(.top, 6)
    }

    private var blurExempt: Bool {
        collectionId.flatMap { id in model.collections.first { $0.id == id }?.blurExempt } ?? false
    }

    private func removeFromCollection(_ listId: String) {
        let wp = items[index]
        model.collectionsRepo.remove(wp, from: listId)
        model.afterCollectionsChange()
        model.showToast("Removed")
        if items.count <= 1 { dismiss() }
    }
}

/// Everything about the slideshow, plus the viewer-wide "keep controls hidden" switch.
struct SlideshowSettingsSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Picker("Next picture every", selection: settingBinding(model, \.viewer.slideshowIntervalSecs)) {
                        ForEach(ViewerSettings.intervalOptions, id: \.self) { secs in
                            Text(secs == 0 ? "Off (swipe yourself)" : "\(secs)s").tag(secs)
                        }
                    }
                } footer: {
                    Text("Videos always play all the way through before the slideshow moves on. Hold a video to play it at 2x.")
                }
                Section("Controls on the") {
                    Picker("Side", selection: settingBinding(model, \.viewer.controlsOnLeft)) {
                        Text("Left").tag(true)
                        Text("Right").tag(false)
                    }
                    .pickerStyle(.segmented)
                }
                Section("Buttons") {
                    actionToggle(ViewerSettings.actionSave, "Save")
                    actionToggle(ViewerSettings.actionSkip, "Not for me")
                    actionToggle(ViewerSettings.actionSet, "Set wallpaper")
                }
                Section {
                    Toggle(isOn: settingBinding(model, \.viewer.tapEdgesToTurn)) {
                        VStack(alignment: .leading) {
                            Text("Tap the edges to turn")
                            Text("A tap near the left or right edge goes back or forward").font(.caption).foregroundStyle(.secondary)
                        }
                    }
                    Toggle(isOn: settingBinding(model, \.viewer.keepChromeHidden)) {
                        VStack(alignment: .leading) {
                            Text("Keep controls hidden while swiping")
                            Text("In every viewer: once you tap them away, they stay away on the next image").font(.caption).foregroundStyle(.secondary)
                        }
                    }
                }
            }
            .navigationTitle("Slideshow")
            .inlineTitle()
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
        }
        .presentationDetents([.medium, .large])
    }

    private func actionToggle(_ key: String, _ label: String) -> some View {
        Toggle(label, isOn: Binding(
            get: { model.settings.viewer.slideshowActions.contains(key) },
            set: { on in model.updateSettings { s in if on { s.viewer.slideshowActions.insert(key) } else { s.viewer.slideshowActions.remove(key) } } }
        ))
    }
}

func circleIcon(_ name: String) -> some View {
    Image(systemName: name)
        .font(.system(size: 16, weight: .semibold))
        .foregroundStyle(.white)
        .frame(width: 40, height: 40)
        .background(.ultraThinMaterial, in: Circle())
}

/// One page: a zoomable image or a looping video.
struct WallpaperPage: View {
    @Environment(AppModel.self) private var model
    let wallpaper: Wallpaper
    let isCurrent: Bool
    var exemptBlur = false
    var onPlayedThrough: (() -> Void)?
    var onProgress: ((Double) -> Void)?

    var body: some View {
        Group {
            if wallpaper.isVideo, let url = URL(string: wallpaper.fullUrl) {
                LoopingVideo(url: url, playing: isCurrent, onPlayedThrough: onPlayedThrough, onProgress: onProgress)
            } else {
                ZoomableImage(url: wallpaper.fullUrl.ifBlank(wallpaper.sampleUrl), preview: wallpaper.gridUrl)
            }
        }
    }
}

/// Pinch to zoom, double-tap to toggle 2.5×, drag to pan when zoomed.
struct ZoomableImage: View {
    let url: String
    let preview: String
    @State private var scale: CGFloat = 1
    @State private var lastScale: CGFloat = 1
    @State private var offset: CGSize = .zero
    @State private var lastOffset: CGSize = .zero

    var body: some View {
        RemoteImage(url, preview: preview, maxPixel: 3000, contentMode: .fit)
            .scaleEffect(scale)
            .offset(offset)
            .gesture(
                MagnifyGesture()
                    .onChanged { v in scale = min(max(lastScale * v.magnification, 1), 6) }
                    .onEnded { _ in
                        lastScale = scale
                        if scale <= 1.01 { reset() }
                    }
            )
            .simultaneousGesture(
                DragGesture(minimumDistance: scale > 1 ? 0 : 10000)
                    .onChanged { v in
                        offset = CGSize(width: lastOffset.width + v.translation.width, height: lastOffset.height + v.translation.height)
                    }
                    .onEnded { _ in lastOffset = offset }
            )
            .onTapGesture(count: 2) {
                withAnimation(.spring(duration: 0.3)) {
                    if scale > 1 { reset() } else { scale = 2.5; lastScale = 2.5 }
                }
            }
    }

    private func reset() {
        scale = 1; lastScale = 1; offset = .zero; lastOffset = .zero
    }
}
