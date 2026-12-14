import CoreGraphics
import Foundation
#if os(iOS)
import MediaPlayer
import UIKit
#endif

/// What the Music app says is playing.
public struct PlayingTrack: Sendable {
    public var artist: String
    public var album: String
    public var title: String
    public var art: CGImage?

    public init(artist: String, album: String, title: String, art: CGImage?) {
        self.artist = artist; self.album = album; self.title = title; self.art = art
    }
}

/// Now playing mode (NowPlaying on Android): while music plays, the wallpaper is the album art,
/// or a wallpaper from the collection tied to that artist. iOS only lets apps see what the Music
/// app (Apple Music and the music library) is playing, and only with media library access, so
/// other players don't count. It applies each time rotation runs.
public enum NowPlaying {
    /// The Music app's current track while it's playing, or nil.
    @MainActor
    public static func current() -> PlayingTrack? {
        #if os(iOS)
        guard MPMediaLibrary.authorizationStatus() == .authorized else { return nil }
        let player = MPMusicPlayerController.systemMusicPlayer
        guard player.playbackState == .playing, let item = player.nowPlayingItem else { return nil }
        let art = item.artwork?.image(at: CGSize(width: 1200, height: 1200))?.cgImage
        return PlayingTrack(artist: item.artist ?? "", album: item.albumTitle ?? "", title: item.title ?? "", art: art)
        #else
        return nil
        #endif
    }

    public enum Decision: Sendable {
        case collection(String)
        case albumArt(CGImage)
    }

    /// What the playing track calls for, given the rules. Nil = rotate as usual.
    public static func decide(_ track: PlayingTrack?, db: RotatoDatabase = .shared) -> Decision? {
        let s = db.read(DataFiles.contextRules)
        guard s.nowPlayingEnabled, let track else { return nil }
        if !track.artist.isBlank, track.artist != s.lastArtist {
            db.update(DataFiles.contextRules) { $0.lastArtist = track.artist }
        }
        if let rule = NowPlayingRules.rule(for: track.artist, in: s.artistRules),
           db.read(DataFiles.collections).contains(where: { $0.id == rule.collectionId }) {
            return .collection(rule.collectionId)
        }
        if s.albumArt, let art = track.art { return .albumArt(art) }
        return nil
    }

    /// The cover, sharp and centred a little above the middle, over a blurred, darkened copy of
    /// itself filling the screen. Written to the Rendered folder for `screen`.
    public static func renderAlbumArt(_ art: CGImage, for screen: WallpaperScreen, settings: RotatoSettings) throws -> URL {
        let size = WallpaperRenderer.screenSize(settings)
        let w = Int(size.width), h = Int(size.height)
        guard let ctx = CGContext(
            data: nil, width: w, height: h, bitsPerComponent: 8, bytesPerRow: 0,
            space: CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue
        ) else { throw RotationFailure.unreadable("album art") }
        ctx.interpolationQuality = .high
        // Background: the cover filling the screen, blurred and dimmed.
        let side = max(size.width, size.height)
        if let soft = WallpaperRenderer.applyingEffects(art, WallpaperEffects(blur: 2, dimPercent: 45)) {
            ctx.draw(soft, in: CGRect(x: (size.width - side) / 2, y: (size.height - side) / 2, width: side, height: side))
        }
        // Foreground: the middle square of the cover with rounded corners and a soft shadow.
        let cover = min(size.width, size.height) * 0.72
        let cx = size.width / 2
        let cyTop = size.height * 0.44
        let rect = CGRect(x: cx - cover / 2, y: size.height - cyTop - cover / 2, width: cover, height: cover)
        let radius = cover * 0.045
        ctx.saveGState()
        ctx.setShadow(offset: CGSize(width: 0, height: -cover * 0.02), blur: cover * 0.05, color: CGColor(gray: 0, alpha: 0.45))
        ctx.addPath(CGPath(roundedRect: rect, cornerWidth: radius, cornerHeight: radius, transform: nil))
        ctx.setFillColor(CGColor(gray: 0, alpha: 1))
        ctx.fillPath()
        ctx.restoreGState()
        ctx.saveGState()
        ctx.addPath(CGPath(roundedRect: rect, cornerWidth: radius, cornerHeight: radius, transform: nil))
        ctx.clip()
        let s = min(art.width, art.height)
        let square = art.cropping(to: CGRect(x: (art.width - s) / 2, y: (art.height - s) / 2, width: s, height: s)) ?? art
        ctx.draw(square, in: rect)
        ctx.restoreGState()
        guard let image = ctx.makeImage() else { throw RotationFailure.unreadable("album art") }
        let out = RotatoPaths.rendered.appendingPathComponent("\(screen.rawValue).jpg")
        try WallpaperRenderer.writeJPEG(image, to: out)
        return out
    }
}
