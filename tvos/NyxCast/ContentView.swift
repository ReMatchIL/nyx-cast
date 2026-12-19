import SwiftUI
import AVKit

/// Apple's public HLS test stream (bip-bop), kept as a self-test button.
private let testStreamURL = URL(string: "https://devstreaming-cdn.apple.com/videos/streaming/examples/img_bipbop_adv_example_fmp4/master.m3u8")!

struct ContentView: View {
    @StateObject private var cast = CastController()
    @StateObject private var mirror = MirrorController()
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
                    Text("Screen mirror on port \(String(MirrorController.port))")
                        .font(.callout)
                        .foregroundStyle(.secondary)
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
        // One cover for both modes: a mirror session wins over a cast.
        .fullScreenCover(isPresented: showingCover, onDismiss: {
            cast.stop()
            mirror.stop()
        }) {
            if mirror.isMirroring {
                MirrorScreen(mirror: mirror)
            } else {
                PlayerView(player: cast.player)
                    .ignoresSafeArea()
            }
        }
        .onChange(of: mirror.isMirroring) { _, mirroring in
            if mirroring { cast.player.pause() }
        }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active { cast.refreshAddress() }
        }
    }

    private var showingCover: Binding<Bool> {
        Binding(
            get: { cast.isPlaying || mirror.isMirroring },
            set: { shown in
                if !shown {
                    cast.stop()
                    mirror.stop()
                }
            })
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

/// Full-screen mirror of the phone. Menu on the Siri Remote ends it.
struct MirrorScreen: View {
    @ObservedObject var mirror: MirrorController

    var body: some View {
        MirrorLayerRepresentable(layer: mirror.displayLayer)
            .ignoresSafeArea()
            .background(Color.black)
            .focusable()
            .onExitCommand { mirror.stop() }
    }
}

struct MirrorLayerRepresentable: UIViewRepresentable {
    let layer: AVSampleBufferDisplayLayer

    func makeUIView(context: Context) -> MirrorLayerView {
        MirrorLayerView(video: layer)
    }

    func updateUIView(_ view: MirrorLayerView, context: Context) {}
}
