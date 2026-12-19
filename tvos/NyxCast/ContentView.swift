import SwiftUI
import AVKit

/// Apple's public HLS test stream (bip-bop), kept as a self-test button.
private let testStreamURL = URL(string: "https://devstreaming-cdn.apple.com/videos/streaming/examples/img_bipbop_adv_example_fmp4/master.m3u8")!

struct ContentView: View {
    @StateObject private var cast = CastController()
    @Environment(\.scenePhase) private var scenePhase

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

            VStack(spacing: 36) {
                Text("Nyx Cast")
                    .font(.system(size: 96, weight: .bold, design: .rounded))
                    .foregroundStyle(LinearGradient(colors: [.purple, .cyan],
                                                    startPoint: .leading, endPoint: .trailing))

                VStack(spacing: 12) {
                    Label("Ready to receive", systemImage: "dot.radiowaves.left.and.right")
                        .font(.title2)
                    Text("\(cast.address):\(String(CastServer.port))")
                        .font(.system(.title3, design: .monospaced))
                        .foregroundStyle(.cyan)
                    Text(cast.lastEvent)
                        .font(.headline)
                        .foregroundStyle(.secondary)
                }

                Button {
                    cast.play(testStreamURL, title: "Test video")
                } label: {
                    Label("Play test video", systemImage: "play.fill")
                        .font(.title3)
                        .padding(.horizontal, 30)
                }

                Text(version)
                    .font(.footnote)
                    .foregroundStyle(.tertiary)
            }
        }
        .fullScreenCover(isPresented: $cast.isPlaying, onDismiss: { cast.stop() }) {
            PlayerView(player: cast.player)
                .ignoresSafeArea()
        }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active { cast.refreshAddress() }
        }
    }
}

/// Apple's own full-screen player, so the Siri Remote, scrubbing and
/// the info panel all behave natively.
struct PlayerView: UIViewControllerRepresentable {
    let player: AVPlayer

    func makeUIViewController(context: Context) -> AVPlayerViewController {
        let controller = AVPlayerViewController()
        controller.player = player
        return controller
    }

    func updateUIViewController(_ controller: AVPlayerViewController, context: Context) {
        if controller.player !== player { controller.player = player }
    }
}
