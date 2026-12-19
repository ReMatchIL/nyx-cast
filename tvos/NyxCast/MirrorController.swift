// Nyx Cast — screen mirror receiver (v0.5: picture + sound).
//
// The phone connects to TCP port 7789 and sends messages framed as
//   [type: UInt8][flags: UInt8][length: UInt32 big-endian][payload]
// type 0 = hello   (payload: width, height, flags as UInt32 BE; flags bit 0 = sound follows)
// type 1 = config  (H.264 SPS + PPS, Annex-B with start codes)
// type 2 = frame   (H.264 access unit, Annex-B)
// type 3 = audio   (PCM 48 kHz stereo s16le, ~20 ms)
// With sound on, every frame is held back by the audio path's latency so lips stay in sync.
// Frames are converted to AVCC and shown right away on an AVSampleBufferDisplayLayer,
// so the Apple TV's hardware decoder does the work with no buffering.

import Foundation
import Network
import AVFoundation
import CoreMedia
import UIKit

final class MirrorController: ObservableObject {
    static let port: UInt16 = 7789

    @Published var isMirroring = false
    @Published var sourceSize = ""

    let displayLayer = AVSampleBufferDisplayLayer()

    private let queue = DispatchQueue(label: "nyxcast.mirror")
    private var listener: NWListener?
    private var current: NWConnection?
    private var format: CMVideoFormatDescription?
    private var sps: Data?
    private var pps: Data?

    private let audio = AudioOut()
    private var videoDelay: TimeInterval = 0
    private let videoOut = DispatchQueue(label: "nyxcast.video")

    init() {
        displayLayer.videoGravity = .resizeAspect
        displayLayer.backgroundColor = UIColor.black.cgColor
        start()
    }

    private func start() {
        do {
            let params = NWParameters.tcp
            params.allowLocalEndpointReuse = true
            if let tcp = params.defaultProtocolStack.transportProtocol as? NWProtocolTCP.Options {
                tcp.noDelay = true
            }
            let l = try NWListener(using: params, on: NWEndpoint.Port(rawValue: Self.port)!)
            l.newConnectionHandler = { [weak self] c in self?.accept(c) }
            l.stateUpdateHandler = { state in NSLog("[NyxCast] mirror listener: \(state)") }
            l.start(queue: queue)
            listener = l
        } catch {
            NSLog("[NyxCast] mirror listener failed: \(error)")
        }
    }

    /// Ends the current mirror session (Menu button on the remote).
    func stop() {
        queue.async {
            self.current?.cancel()
            self.current = nil
            self.resetDecoder()
        }
        DispatchQueue.main.async { self.isMirroring = false }
    }

    // MARK: - Connection

    private func accept(_ connection: NWConnection) {
        // One phone at a time: a new one replaces the old.
        current?.cancel()
        current = connection
        resetDecoder()
        connection.start(queue: queue)
        DispatchQueue.main.async { self.isMirroring = true }
        readMessage(on: connection)
    }

    private func end(_ connection: NWConnection) {
        connection.cancel()
        guard connection === current else { return }
        current = nil
        resetDecoder()
        DispatchQueue.main.async { self.isMirroring = false }
    }

    private func read(_ connection: NWConnection, _ count: Int, _ done: @escaping (Data?) -> Void) {
        if count == 0 { done(Data()); return }
        connection.receive(minimumIncompleteLength: count, maximumLength: count) { data, _, _, _ in
            if let data, data.count == count { done(data) } else { done(nil) }
        }
    }

    private func readMessage(on connection: NWConnection) {
        read(connection, 6) { [weak self] header in
            guard let self else { return }
            guard let header else { self.end(connection); return }
            let type = header[header.startIndex]
            let length = Int(header.be32(at: 2))
            guard length <= 16_000_000 else { self.end(connection); return }

            self.read(connection, length) { payload in
                guard let payload else { self.end(connection); return }
                if connection === self.current {
                    self.handle(type: type, payload: payload)
                }
                self.readMessage(on: connection)
            }
        }
    }

    // MARK: - Decoding

    private func resetDecoder() {
        audio.stop()
        videoDelay = 0
        format = nil
        sps = nil
        pps = nil
        displayLayer.sampleBufferRenderer.flush(removingDisplayedImage: true, completionHandler: nil)
    }

    private func handle(type: UInt8, payload: Data) {
        switch type {
        case 0:
            if payload.count >= 8 {
                let size = "\(payload.be32(at: 0))×\(payload.be32(at: 4))"
                DispatchQueue.main.async { self.sourceSize = size }
            }
            let withSound = payload.count >= 12 && (payload.be32(at: 8) & 1) == 1
            if withSound {
                audio.start()
                videoDelay = audio.latency
                NSLog("[NyxCast] sound on, video delay \(Int(videoDelay * 1000)) ms")
            } else {
                audio.stop()
                videoDelay = 0
            }
        case 1:
            for nal in H264.nalUnits(payload) { absorbParameterSet(nal) }
            rebuildFormat()
        case 2:
            enqueueFrame(payload)
        case 3:
            audio.enqueue(payload)
        default:
            break
        }
    }

    /// Stores SPS / PPS; returns true when the NAL was one of them.
    @discardableResult
    private func absorbParameterSet(_ nal: Data) -> Bool {
        guard let first = nal.first else { return false }
        switch first & 0x1F {
        case 7: sps = nal; return true
        case 8: pps = nal; return true
        default: return false
        }
    }

    private func rebuildFormat() {
        guard let sps, let pps, let f = H264.formatDescription(sps: sps, pps: pps) else { return }
        if let format, CMFormatDescriptionEqual(format, otherFormatDescription: f) { return }
        format = f
    }

    private func enqueueFrame(_ payload: Data) {
        var avcc = Data()
        var sawParameters = false
        for nal in H264.nalUnits(payload) {
            guard let first = nal.first else { continue }
            let kind = first & 0x1F
            if kind == 7 || kind == 8 {
                absorbParameterSet(nal)
                sawParameters = true
                continue
            }
            if kind == 9 { continue } // access unit delimiter
            var len = UInt32(nal.count).bigEndian
            avcc.append(Data(bytes: &len, count: 4))
            avcc.append(nal)
        }
        if sawParameters { rebuildFormat() }
        guard let format, !avcc.isEmpty, let sample = H264.sampleBuffer(avcc: avcc, format: format) else { return }

        if videoDelay > 0 {
            videoOut.asyncAfter(deadline: .now() + videoDelay) { [weak self] in self?.show(sample) }
        } else {
            show(sample)
        }
    }

    private func show(_ sample: CMSampleBuffer) {
        let renderer = displayLayer.sampleBufferRenderer
        if renderer.status == .failed {
            renderer.flush()
        }
        renderer.enqueue(sample)
    }
}

// MARK: - H.264 helpers

enum H264 {
    /// Splits an Annex-B stream on 3- or 4-byte start codes.
    static func nalUnits(_ data: Data) -> [Data] {
        let bytes = [UInt8](data)
        let n = bytes.count
        var units: [Data] = []
        var start = -1
        var i = 0
        while i + 3 <= n {
            var codeLength = 0
            if bytes[i] == 0 && bytes[i + 1] == 0 {
                if bytes[i + 2] == 1 {
                    codeLength = 3
                } else if i + 4 <= n && bytes[i + 2] == 0 && bytes[i + 3] == 1 {
                    codeLength = 4
                }
            }
            if codeLength > 0 {
                if start >= 0 && i > start { units.append(Data(bytes[start..<i])) }
                i += codeLength
                start = i
            } else {
                i += 1
            }
        }
        if start >= 0 && start < n { units.append(Data(bytes[start..<n])) }
        return units
    }

    static func formatDescription(sps: Data, pps: Data) -> CMVideoFormatDescription? {
        var format: CMVideoFormatDescription?
        let spsBytes = [UInt8](sps)
        let ppsBytes = [UInt8](pps)
        let status: OSStatus = spsBytes.withUnsafeBufferPointer { spsBuf in
            ppsBytes.withUnsafeBufferPointer { ppsBuf in
                let pointers: [UnsafePointer<UInt8>] = [spsBuf.baseAddress!, ppsBuf.baseAddress!]
                let sizes: [Int] = [spsBytes.count, ppsBytes.count]
                return CMVideoFormatDescriptionCreateFromH264ParameterSets(
                    allocator: kCFAllocatorDefault,
                    parameterSetCount: 2,
                    parameterSetPointers: pointers,
                    parameterSetSizes: sizes,
                    nalUnitHeaderLength: 4,
                    formatDescriptionOut: &format)
            }
        }
        if status != noErr { NSLog("[NyxCast] format description failed: \(status)") }
        return status == noErr ? format : nil
    }

    static func sampleBuffer(avcc: Data, format: CMVideoFormatDescription) -> CMSampleBuffer? {
        let length = avcc.count
        var block: CMBlockBuffer?
        guard CMBlockBufferCreateWithMemoryBlock(
                allocator: kCFAllocatorDefault,
                memoryBlock: nil,
                blockLength: length,
                blockAllocator: kCFAllocatorDefault,
                customBlockSource: nil,
                offsetToData: 0,
                dataLength: length,
                flags: kCMBlockBufferAssureMemoryNowFlag,
                blockBufferOut: &block) == kCMBlockBufferNoErr,
              let block else { return nil }

        let copied = avcc.withUnsafeBytes { raw -> OSStatus in
            CMBlockBufferReplaceDataBytes(with: raw.baseAddress!, blockBuffer: block,
                                          offsetIntoDestination: 0, dataLength: length)
        }
        guard copied == kCMBlockBufferNoErr else { return nil }

        var sample: CMSampleBuffer?
        var size = length
        guard CMSampleBufferCreateReady(
                allocator: kCFAllocatorDefault,
                dataBuffer: block,
                formatDescription: format,
                sampleCount: 1,
                sampleTimingEntryCount: 0,
                sampleTimingArray: nil,
                sampleSizeEntryCount: 1,
                sampleSizeArray: &size,
                sampleBufferOut: &sample) == noErr,
              let sample else { return nil }

        // Show each frame the moment it arrives: no clock, no buffering.
        if let attachments = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: true),
           CFArrayGetCount(attachments) > 0 {
            let dict = unsafeBitCast(CFArrayGetValueAtIndex(attachments, 0), to: CFMutableDictionary.self)
            CFDictionarySetValue(dict,
                                 Unmanaged.passUnretained(kCMSampleAttachmentKey_DisplayImmediately).toOpaque(),
                                 Unmanaged.passUnretained(kCFBooleanTrue).toOpaque())
        }
        return sample
    }
}

extension Data {
    func be32(at offset: Int) -> UInt32 {
        var value: UInt32 = 0
        for k in 0..<4 {
            value = (value << 8) | UInt32(self[self.index(startIndex, offsetBy: offset + k)])
        }
        return value
    }
}

// MARK: - View

/// Hosts the shared display layer full screen.
final class MirrorLayerView: UIView {
    private let videoLayer: AVSampleBufferDisplayLayer

    init(video: AVSampleBufferDisplayLayer) {
        videoLayer = video
        super.init(frame: .zero)
        backgroundColor = .black
        layer.addSublayer(video)
    }

    required init?(coder: NSCoder) { fatalError("not used") }

    override func layoutSubviews() {
        super.layoutSubviews()
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        videoLayer.frame = bounds
        CATransaction.commit()
    }
}
