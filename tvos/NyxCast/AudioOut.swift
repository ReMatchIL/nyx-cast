// Nyx Cast — plays the phone's sound during a mirror session (v0.5).
//
// The phone sends raw PCM: 48 kHz, stereo, 16-bit little-endian, ~20 ms per packet.
// We keep a small cushion (60 ms) so Wi-Fi hiccups don't crackle, and cap the queue
// (300 ms) so the delay can never creep up: anything past the cap is dropped.

import AVFoundation

final class AudioOut {
    static let sampleRate = 48_000.0
    private static let prebufferFrames = 2_880   // 60 ms before we start playing
    private static let maxQueuedFrames = 14_400  // 300 ms ceiling

    private let engine = AVAudioEngine()
    private let player = AVAudioPlayerNode()
    private let format = AVAudioFormat(commonFormat: .pcmFormatFloat32,
                                       sampleRate: AudioOut.sampleRate,
                                       channels: 2,
                                       interleaved: false)!

    private let lock = NSLock()
    private var queuedFrames = 0
    private var generation = 0
    private var playing = false
    private var running = false

    init() {
        engine.attach(player)
        engine.connect(player, to: engine.mainMixerNode, format: format)
    }

    /// How far behind real time the sound plays: our cushion + the TV's own output path.
    var latency: TimeInterval {
        let session = AVAudioSession.sharedInstance()
        return Double(Self.prebufferFrames) / Self.sampleRate + session.outputLatency + session.ioBufferDuration
    }

    func start() {
        guard !running else { return }
        let session = AVAudioSession.sharedInstance()
        try? session.setCategory(.playback, mode: .moviePlayback)
        try? session.setActive(true)
        do {
            try engine.start()
            running = true
        } catch {
            NSLog("[NyxCast] audio engine failed: \(error)")
        }
    }

    func stop() {
        lock.lock()
        generation += 1
        queuedFrames = 0
        lock.unlock()
        player.stop()
        engine.stop()
        playing = false
        running = false
    }

    /// Called on the mirror queue for every audio packet.
    func enqueue(_ pcm: Data) {
        guard running else { return }
        let frames = pcm.count / 4
        guard frames > 0 else { return }

        lock.lock()
        let queued = queuedFrames
        let gen = generation
        lock.unlock()
        if queued > Self.maxQueuedFrames { return } // drop: keeps the delay bounded

        guard let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(frames)),
              let channels = buffer.floatChannelData else { return }
        buffer.frameLength = AVAudioFrameCount(frames)
        let left = channels[0]
        let right = channels[1]
        pcm.withUnsafeBytes { raw in
            for i in 0..<frames {
                let l = Int16(littleEndian: raw.loadUnaligned(fromByteOffset: i * 4, as: Int16.self))
                let r = Int16(littleEndian: raw.loadUnaligned(fromByteOffset: i * 4 + 2, as: Int16.self))
                left[i] = Float(l) / 32_768
                right[i] = Float(r) / 32_768
            }
        }

        lock.lock()
        queuedFrames += frames
        let nowQueued = queuedFrames
        lock.unlock()

        player.scheduleBuffer(buffer, completionCallbackType: .dataPlayedBack) { [weak self] _ in
            guard let self else { return }
            self.lock.lock()
            if self.generation == gen { self.queuedFrames -= frames }
            self.lock.unlock()
        }

        if !playing && nowQueued >= Self.prebufferFrames {
            player.play()
            playing = true
        }
    }
}
