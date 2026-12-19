import SwiftUI
import AVKit

/// Apple's public HLS test stream (bip-bop). Swapped for real casts in v0.2.
private let testStreamURL = URL(string: "https://devstreaming-cdn.apple.com/videos/streaming/examples/img_bipbop_adv_example_fmp4/master.m3u8")!

struct ContentView: View {
    @State private var isPlaying = false

    private var version: String {
        let v = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "?"
        let b = Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String ?? "?"
        return "v\(v) (\(b))"
    }

    var body: some View {
        ZStack {
            LinearGradient(colors: [Color(red: 0.05, green: 0.03, blue: 0.12), .black],
                           startPoint: .top, endPoint: .bottom)
                .ignoresSafeArea()

            VStack(spacing: 40) {
                Text("Nyx Cast")
                    .font(.system(size: 96, weight: .bold, design: .rounded))
                    .foregroundStyle(LinearGradient(colors: [.purple, .cyan],
                                                    startPoint: .leading, endPoint: .trailing))
                Text("Pipeline test · \(version)")
                    .font(.title3)
                    .foregroundStyle(.secondary)

                Button {
                    isPlaying = true
                } label: {
                    Label("Play test video", systemImage: "play.fill")
                        .font(.title2)
                        .padding(.horizontal, 40)
                }
            }
        }
        .fullScreenCover(isPresented: $isPlaying) {
            PlayerView(url: testStreamURL)
                .ignoresSafeArea()
        }
    }
}

/// Apple's own full-screen player, so the Siri Remote, scrubbing and
/// the info panel all behave natively.
struct PlayerView: UIViewControllerRepresentable {
    let url: URL

    func makeUIViewController(context: Context) -> AVPlayerViewController {
        let controller = AVPlayerViewController()
        let player = AVPlayer(url: url)
        controller.player = player
        player.play()
        return controller
    }

    func updateUIViewController(_ controller: AVPlayerViewController, context: Context) {}

    static func dismantleUIViewController(_ controller: AVPlayerViewController, coordinator: ()) {
        controller.player?.pause()
    }
}
