import Foundation
import AVFoundation

/// Owns the player and the network receiver; the UI just watches it.
@MainActor
final class CastController: ObservableObject {
    @Published var isPlaying = false
    @Published var lastEvent = "Waiting for a cast…"
    @Published var address = NetInfo.localIPv4() ?? "—"

    let player = AVPlayer()
    private let server = CastServer()

    init() {
        server.onPlay = { [weak self] url, title in
            Task { @MainActor in self?.play(url, title: title) }
        }
        server.onStop = { [weak self] in
            Task { @MainActor in self?.stop() }
        }
        server.start()
    }

    func play(_ url: URL, title: String? = nil) {
        let name = title ?? url.lastPathComponent
        player.replaceCurrentItem(with: AVPlayerItem(url: url))
        player.play()
        isPlaying = true
        lastEvent = "Last cast: \(name)"
        server.update(playing: true, title: name, url: url.absoluteString)
    }

    func stop() {
        player.pause()
        player.replaceCurrentItem(with: nil)
        isPlaying = false
        server.update(playing: false, title: nil, url: nil)
    }

    func refreshAddress() {
        address = NetInfo.localIPv4() ?? "—"
    }
}
