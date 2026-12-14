import AVFoundation
import Observation
import RotatoKit
import SwiftUI
#if os(iOS)
import UIKit
#else
import AppKit
#endif

/// Owns one looping player: plays while its page is current, reports progress and each full
/// play-through, and runs at 2x while held.
@MainActor
@Observable
final class VideoController {
    private(set) var player: AVQueuePlayer?
    /// How far through the clip playback is, 0 to 1.
    private(set) var progress: Double = 0
    private(set) var blocked = false
    @ObservationIgnored var onPlayedThrough: (() -> Void)?

    @ObservationIgnored private var looper: AVPlayerLooper?
    @ObservationIgnored private var timeObserver: Any?
    @ObservationIgnored private var endObserver: NSObjectProtocol?
    @ObservationIgnored private var playing = false
    @ObservationIgnored private var fast = false

    func load(_ url: URL, muted: Bool) {
        guard player == nil else { return }
        // A blocked post's video is never requested, even if one slipped into a list.
        if BlockedImageGate.shared.refuses(url.absoluteString) { blocked = true; return }
        let asset = AVURLAsset(url: url, options: ["AVURLAssetHTTPHeaderFieldsKey": HTTP.imageHeaders(for: url.absoluteString)])
        let item = AVPlayerItem(asset: asset)
        let p = AVQueuePlayer()
        p.isMuted = muted
        looper = AVPlayerLooper(player: p, templateItem: item)
        timeObserver = p.addPeriodicTimeObserver(forInterval: CMTime(value: 1, timescale: 4), queue: .main) { [weak self] t in
            MainActor.assumeIsolated {
                guard let self, let item = self.player?.currentItem else { return }
                let total = item.duration.seconds
                if total.isFinite, total > 0 { self.progress = min(max(t.seconds / total, 0), 1) }
            }
        }
        // The looper plays copies of the item; each reaching its end is one full play.
        endObserver = NotificationCenter.default.addObserver(forName: AVPlayerItem.didPlayToEndTimeNotification, object: nil, queue: .main) { [weak self] note in
            MainActor.assumeIsolated {
                guard let self, let ended = note.object as? AVPlayerItem,
                      self.player?.items().contains(where: { $0 === ended }) == true || self.player?.currentItem === ended else { return }
                self.progress = 1
                self.onPlayedThrough?()
            }
        }
        player = p
        apply()
    }

    func setPlaying(_ on: Bool) { playing = on; apply() }
    func setFast(_ on: Bool) { fast = on; apply() }
    func setMuted(_ on: Bool) { player?.isMuted = on }

    private func apply() {
        guard let player else { return }
        if playing { player.rate = fast ? 2 : 1 } else { player.pause() }
    }

    func tearDown() {
        if let timeObserver { player?.removeTimeObserver(timeObserver) }
        if let endObserver { NotificationCenter.default.removeObserver(endObserver) }
        timeObserver = nil
        endObserver = nil
        player?.pause()
        looper = nil
        player = nil
    }
}

/// A looping video that plays only while its page is current. Hold anywhere on it to play at
/// 2x; letting go returns to normal speed. `onPlayedThrough` fires each time it reaches the end
/// (the slideshow uses it to move on), `onProgress` a few times a second.
struct LoopingVideo: View {
    let url: URL
    let playing: Bool
    var muted = false
    var onPlayedThrough: (() -> Void)?
    var onProgress: ((Double) -> Void)?
    @State private var controller = VideoController()
    @GestureState private var holding = false

    var body: some View {
        // Keep the latest callback: the slideshow's state lives in the view that made it.
        let _ = { controller.onPlayedThrough = onPlayedThrough }()
        ZStack {
            if controller.blocked {
                Label("Hidden by a Never tag", systemImage: "eye.slash").foregroundStyle(.secondary)
            } else {
                PlayerSurface(player: controller.player)
            }
            if holding {
                VStack {
                    Label("2x", systemImage: "forward.fill")
                        .font(.caption.bold())
                        .padding(.horizontal, 10).padding(.vertical, 6)
                        .background(.ultraThinMaterial, in: Capsule())
                        .padding(.top, 70)
                    Spacer()
                }
                .transition(.opacity)
            }
        }
        .contentShape(Rectangle())
        .simultaneousGesture(
            LongPressGesture(minimumDuration: 0.3)
                .sequenced(before: DragGesture(minimumDistance: 0))
                .updating($holding) { value, state, _ in
                    if case .second(true, _) = value { state = true }
                }
        )
        .onAppear {
            controller.onPlayedThrough = onPlayedThrough
            controller.load(url, muted: muted)
            controller.setPlaying(playing)
        }
        .onDisappear { controller.tearDown() }
        .onChange(of: playing) { _, p in controller.setPlaying(p) }
        .onChange(of: muted) { _, m in controller.setMuted(m) }
        .onChange(of: holding) { _, h in controller.setFast(h) }
        .onChange(of: controller.progress) { _, p in onProgress?(p) }
    }
}

#if os(iOS)
/// An AVPlayerLayer without system controls, so taps and holds reach the viewer.
struct PlayerSurface: UIViewRepresentable {
    let player: AVPlayer?

    final class LayerView: UIView {
        override class var layerClass: AnyClass { AVPlayerLayer.self }
        var playerLayer: AVPlayerLayer { layer as! AVPlayerLayer }
    }

    func makeUIView(context: Context) -> LayerView {
        let v = LayerView()
        v.playerLayer.videoGravity = .resizeAspect
        v.backgroundColor = .black
        return v
    }

    func updateUIView(_ v: LayerView, context: Context) {
        if v.playerLayer.player !== player { v.playerLayer.player = player }
    }
}
#else
struct PlayerSurface: NSViewRepresentable {
    let player: AVPlayer?

    func makeNSView(context: Context) -> NSView {
        let v = NSView()
        v.wantsLayer = true
        let layer = AVPlayerLayer()
        layer.videoGravity = .resizeAspect
        v.layer = layer
        return v
    }

    func updateNSView(_ v: NSView, context: Context) {
        if let layer = v.layer as? AVPlayerLayer, layer.player !== player { layer.player = player }
    }
}
#endif
