import Darwin
import Foundation

enum RecordingPaths {
    static let root = FileManager.default.homeDirectoryForCurrentUser
        .appending(path: "Library/Application Support/Brain Hub/Recordings")
    static let health = root.appending(path: "status.json")
    static let inbox = root.appending(path: "inbox")

    static func createDirectory(_ url: URL) throws {
        try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true,
                                                attributes: [.posixPermissions: 0o700])
    }
}

private extension Data {
    mutating func appendLE<T: FixedWidthInteger>(_ value: T) {
        var littleEndian = value.littleEndian
        Swift.withUnsafeBytes(of: &littleEndian) { append(contentsOf: $0) }
    }
}

final class RecordingWAV {
    static let rate = 16_000
    static let bytesPerFrame = 4
    static let chunkFrames = 120 * rate
    private static let headerBytes: UInt64 = 44

    private let url: URL
    private let inbox: URL
    private let handle: FileHandle
    private(set) var frames = 0

    init(spool: URL, inbox: URL, startedAt: Date) throws {
        let utc = DateFormatter()
        utc.locale = Locale(identifier: "en_US_POSIX")
        utc.timeZone = TimeZone(secondsFromGMT: 0)
        utc.dateFormat = "yyyyMMdd'T'HHmmss'Z'"
        // Name format shared with the Windows recorder: <host>_<UTC>_<id>_st.wav (L=mic, R=system).
        let name = "win_mac_\(utc.string(from: startedAt))_\(UUID().uuidString.prefix(8))_st.wav"
        url = spool.appending(path: name + ".part")
        self.inbox = inbox
        guard FileManager.default.createFile(atPath: url.path, contents: Self.header(frames: 0),
                                             attributes: [.posixPermissions: 0o600]) else {
            throw CocoaError(.fileWriteUnknown)
        }
        handle = try FileHandle(forUpdating: url)
    }

    deinit { try? handle.close() }

    func append(_ interleaved: ArraySlice<Int16>) throws {
        precondition(interleaved.count.isMultiple(of: 2))
        let offset = Self.headerBytes + UInt64(frames * Self.bytesPerFrame)
        try handle.truncate(atOffset: offset)
        try handle.seek(toOffset: offset)
        // The macOS architectures used by Brain Hub are little-endian.
        let pcm = interleaved.withUnsafeBytes { Data($0) }
        try handle.write(contentsOf: pcm)
        try handle.synchronize()
        frames += interleaved.count / 2
    }

    func publish() throws -> String? {
        guard frames > 0 else {
            try FileManager.default.removeItem(at: url)
            return nil
        }
        return try Self.finish(url, handle: handle, frames: frames, inbox: inbox)
    }

    static func recover(spool: URL, inbox: URL) throws -> String? {
        var last: String?
        let files = try FileManager.default.contentsOfDirectory(
            at: spool, includingPropertiesForKeys: [.isRegularFileKey],
            options: [.skipsHiddenFiles]
        ).sorted { $0.lastPathComponent < $1.lastPathComponent }
        for path in files where path.lastPathComponent.hasPrefix("win_mac_") &&
            path.lastPathComponent.hasSuffix("_st.wav.part") {
            let handle = try FileHandle(forUpdating: path)
            defer { try? handle.close() }
            let bytes = try handle.seekToEnd()
            guard bytes >= headerBytes else { continue }
            try handle.seek(toOffset: 0)
            guard try handle.read(upToCount: 12)?.prefix(4) == Data("RIFF".utf8) else { continue }
            let frames = Int((bytes - headerBytes) / UInt64(bytesPerFrame))
            guard frames > 0, frames <= chunkFrames else { continue }
            last = try finish(path, handle: handle, frames: frames, inbox: inbox)
        }
        return last
    }

    private static func finish(_ path: URL, handle: FileHandle, frames: Int, inbox: URL) throws -> String {
        try handle.truncate(atOffset: headerBytes + UInt64(frames * bytesPerFrame))
        try handle.seek(toOffset: 0)
        try handle.write(contentsOf: header(frames: frames))
        try handle.synchronize()
        let destination = inbox.appending(path: path.deletingPathExtension().lastPathComponent)
        // Both directories are in the same private runtime, so readers see a complete WAV.
        try FileManager.default.moveItem(at: path, to: destination)
        return destination.lastPathComponent
    }

    private static func header(frames: Int) -> Data {
        let bytes = UInt32(frames * bytesPerFrame)
        var data = Data("RIFF".utf8)
        data.appendLE(36 + bytes)
        data.append(contentsOf: "WAVEfmt ".utf8)
        data.appendLE(UInt32(16))
        data.appendLE(UInt16(1))
        data.appendLE(UInt16(2))
        data.appendLE(UInt32(rate))
        data.appendLE(UInt32(rate * bytesPerFrame))
        data.appendLE(UInt16(bytesPerFrame))
        data.appendLE(UInt16(16))
        data.append(contentsOf: "data".utf8)
        data.appendLE(bytes)
        return data
    }
}

struct RecordingLevels: Encodable {
    var micFrames = 0
    var systemFrames = 0
    var micPeak: Float = 0
    var systemPeak: Float = 0
    var micAt: Double?
    var systemAt: Double?
    var micSignalAt: Double?
    var systemSignalAt: Double?
    var checkpointAt: Double?
    var lastFile: String?
    var storageError: Bool = false
    var droppedPackets = 0
}

// Storage and converters are owned by queue. Callback threads only submit copies.
final class RecordingSession: @unchecked Sendable {
    let startedAt: Date
    let hostStart: Double
    private let limit: Int
    private let spool: URL
    private let inbox: URL
    private let queue = DispatchQueue(label: "org.example.brainhub.recorder.storage")
    private let buffers = DispatchSemaphore(value: 512)
    private let stateLock = NSLock()
    private var snapshot = RecordingLevels()
    private var droppedPackets = 0
    private var levels = RecordingLevels()
    private var seconds: [Int: [Int16]] = [:]
    private var written = 0
    private var available = 0
    private var segment: RecordingWAV?

    init(root: URL, startedAt: Date, hostStart: Double, cutoff: Date) throws {
        self.startedAt = startedAt
        self.hostStart = hostStart
        limit = max(0, Int(cutoff.timeIntervalSince(startedAt) * Double(RecordingWAV.rate)))
        spool = root.appending(path: "spool")
        inbox = root.appending(path: "inbox")
        try RecordingPaths.createDirectory(spool)
        try RecordingPaths.createDirectory(inbox)
        levels.lastFile = try RecordingWAV.recover(spool: spool, inbox: inbox)
        publishLevels()
    }

    func submit(_ samples: [Float], at seconds: Double, sampleRate: Double, system: Bool) {
        guard buffers.wait(timeout: .now()) == .success else {
            stateLock.withLock { droppedPackets += 1 }
            return
        }
        queue.async {
            defer { self.buffers.signal() }
            self.place(samples, at: seconds, sampleRate: sampleRate, system: system)
        }
    }

    func readLevels() -> RecordingLevels {
        stateLock.withLock {
            var value = snapshot
            value.droppedPackets = droppedPackets
            return value
        }
    }

    func checkpoint(at hostNow: Double) {
        queue.async {
            // Let packets from the two input clocks arrive before closing the second.
            let stableSeconds = max(0, Int(hostNow - self.hostStart - 0.6))
            self.flush(upTo: min(stableSeconds * RecordingWAV.rate, self.available))
        }
    }

    func finish() -> RecordingLevels {
        queue.sync {
            flush(upTo: available)
            if !levels.storageError {
                do {
                    try publishSegment()
                } catch {
                    levels.storageError = true
                }
            }
            publishLevels()
        }
        return readLevels()
    }

    private func publishLevels() {
        stateLock.withLock { snapshot = levels }
    }

    private func place(_ samples: [Float], at timestamp: Double, sampleRate: Double, system: Bool) {
        guard sampleRate.isFinite, sampleRate >= 8_000, !samples.isEmpty, timestamp.isFinite else { return }
        let rate = RecordingWAV.rate
        let first = Int(((timestamp - hostStart) * Double(rate)).rounded())
        let outputCount = Int((Double(samples.count) * Double(rate) / sampleRate).rounded())
        let begin = max(written, first, 0)
        let end = min(limit, first + outputCount)
        guard begin < end else { return }
        // Keep the current chunk in memory if the disk is temporarily unavailable.
        guard end <= written + 2 * RecordingWAV.chunkFrames else {
            stateLock.withLock { droppedPackets += 1 }
            return
        }
        let lane = system ? 1 : 0
        var peak: Float = 0
        var frame = begin
        let ratio = sampleRate / Double(rate)
        while frame < end {
            let second = frame / rate
            let stop = min(end, (second + 1) * rate)
            var block = seconds.removeValue(forKey: second) ?? [Int16](repeating: 0, count: rate * 2)
            for index in frame..<stop {
                // Average the input interval when downsampling to attenuate high-frequency aliases.
                let from = min(samples.count - 1, Int(Double(index - first) * ratio))
                let to = min(samples.count, max(from + 1, Int(Double(index - first + 1) * ratio)))
                let sum = samples[from..<to].reduce(Float(0), +)
                let value = sum.isFinite ? max(-1, min(1, sum / Float(to - from))) : 0
                peak = max(peak, abs(value))
                block[(index % rate) * 2 + lane] = Int16(value * 32_767)
            }
            seconds[second] = block
            frame = stop
        }
        available = max(available, end)
        let at = Date().timeIntervalSince1970
        if system {
            levels.systemFrames += end - begin
            levels.systemAt = at
            levels.systemPeak = peak
            if peak > 0.0005 { levels.systemSignalAt = at }
        } else {
            levels.micFrames += end - begin
            levels.micAt = at
            levels.micPeak = peak
            if peak > 0.0005 { levels.micSignalAt = at }
        }
    }

    private func flush(upTo end: Int) {
        do {
            let rate = RecordingWAV.rate
            while written < end {
                if segment?.frames == RecordingWAV.chunkFrames { try publishSegment() }
                if segment == nil {
                    let timestamp = startedAt.addingTimeInterval(Double(written) / Double(rate))
                    segment = try RecordingWAV(spool: spool, inbox: inbox, startedAt: timestamp)
                }
                let second = written / rate
                let offset = written % rate
                let count = min(end - written, rate - offset)
                let block = seconds[second] ?? [Int16](repeating: 0, count: rate * 2)
                try segment?.append(block[offset * 2..<(offset + count) * 2])
                written += count
                if written.isMultiple(of: rate) { seconds.removeValue(forKey: second) }
                levels.checkpointAt = Date().timeIntervalSince1970
            }
            if segment?.frames == RecordingWAV.chunkFrames { try publishSegment() }
            levels.storageError = false
        } catch {
            levels.storageError = true
        }
        publishLevels()
    }

    private func publishSegment() throws {
        if let name = try segment?.publish() { levels.lastFile = name }
        segment = nil
    }
}
