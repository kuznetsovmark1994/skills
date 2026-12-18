import AVFoundation
import CoreAudio
import Foundation

private func audioHostSeconds() -> Double {
    AVAudioTime.seconds(forHostTime: AudioGetCurrentHostTime())
}

private struct AudioCaptureError: Error {
    let stage: String
    let code: OSStatus
}

private func checkedAudio(_ result: OSStatus, _ stage: String) throws {
    if result != noErr { throw AudioCaptureError(stage: stage, code: result) }
}

private func defaultDevice(_ selector: AudioObjectPropertySelector) -> AudioObjectID {
    var property = AudioObjectPropertyAddress(mSelector: selector, mScope: kAudioObjectPropertyScopeGlobal,
                                             mElement: kAudioObjectPropertyElementMain)
    var device = AudioObjectID(kAudioObjectUnknown)
    var size = UInt32(MemoryLayout<AudioObjectID>.size)
    let result = AudioObjectGetPropertyData(AudioObjectID(kAudioObjectSystemObject), &property, 0, nil, &size, &device)
    return result == noErr ? device : AudioObjectID(kAudioObjectUnknown)
}

private func microphoneTap(_ session: RecordingSession) -> AVAudioNodeTapBlock {
    { @Sendable [weak session] buffer, time in
        guard let session, let channels = buffer.floatChannelData, buffer.frameLength > 0 else { return }
        let count = Int(buffer.frameLength)
        let channelCount = Int(buffer.format.channelCount)
        guard channelCount > 0 else { return }
        let rate = buffer.format.sampleRate
        let timestamp = time.isHostTimeValid ? AVAudioTime.seconds(forHostTime: time.hostTime)
            : audioHostSeconds() - Double(count) / rate
        if channelCount == 1 {
            session.submit(Array(UnsafeBufferPointer(start: channels[0], count: count)),
                           at: timestamp, sampleRate: rate, system: false)
            return
        }
        var mono = [Float](repeating: 0, count: count)
        for channel in 0..<channelCount {
            for frame in 0..<count {
                mono[frame] += channels[channel][frame] / Float(channelCount)
            }
        }
        session.submit(mono, at: timestamp, sampleRate: rate, system: false)
    }
}

private final class SystemAudioTap {
    private var tap = AudioObjectID(kAudioObjectUnknown)
    private var device = AudioObjectID(kAudioObjectUnknown)
    private var io: AudioDeviceIOProcID?
    private var started = false

    init(session: RecordingSession) throws {
        do {
            let description = CATapDescription(monoGlobalTapButExcludeProcesses: [])
            description.name = "Brain Hub System Audio"
            description.isPrivate = true
            description.muteBehavior = .unmuted
            try checkedAudio(AudioHardwareCreateProcessTap(description, &tap), "create_tap")

            var format = AudioStreamBasicDescription()
            var size = UInt32(MemoryLayout<AudioStreamBasicDescription>.size)
            var formatProperty = AudioObjectPropertyAddress(
                mSelector: kAudioTapPropertyFormat, mScope: kAudioObjectPropertyScopeGlobal,
                mElement: kAudioObjectPropertyElementMain)
            try checkedAudio(AudioObjectGetPropertyData(tap, &formatProperty, 0, nil, &size, &format),
                             "tap_format")
            guard format.mFormatID == kAudioFormatLinearPCM,
                  format.mFormatFlags & kAudioFormatFlagIsFloat != 0,
                  format.mBitsPerChannel == 32, format.mChannelsPerFrame == 1,
                  format.mSampleRate >= 8000 else {
                throw AudioCaptureError(stage: "tap_format", code: kAudioHardwareUnsupportedOperationError)
            }

            let properties: [String: Any] = [
                kAudioAggregateDeviceNameKey: "Brain Hub Capture",
                kAudioAggregateDeviceUIDKey: UUID().uuidString,
                kAudioAggregateDeviceIsPrivateKey: true,
                kAudioAggregateDeviceTapAutoStartKey: true,
                kAudioAggregateDeviceTapListKey: [[kAudioSubTapUIDKey: description.uuid.uuidString,
                                                  kAudioSubTapDriftCompensationKey: true]],
            ]
            try checkedAudio(AudioHardwareCreateAggregateDevice(properties as CFDictionary, &device),
                             "create_audio_device")
            let rate = format.mSampleRate
            try checkedAudio(AudioDeviceCreateIOProcIDWithBlock(&io, device, nil) {
                @Sendable [weak session] now, input, time, _, _ in
                guard let session, input.pointee.mNumberBuffers > 0 else { return }
                let buffer = input.pointee.mBuffers
                let count = Int(buffer.mDataByteSize) / MemoryLayout<Float>.size
                guard buffer.mNumberChannels == 1, count > 0, let data = buffer.mData else { return }
                let timestamp = time.pointee.mFlags.contains(.hostTimeValid)
                    ? AVAudioTime.seconds(forHostTime: time.pointee.mHostTime)
                    : AVAudioTime.seconds(forHostTime: now.pointee.mHostTime) - Double(count) / rate
                let samples = UnsafeBufferPointer(start: data.assumingMemoryBound(to: Float.self), count: count)
                session.submit(Array(samples), at: timestamp, sampleRate: rate, system: true)
            }, "system_callback")
            try checkedAudio(AudioDeviceStart(device, io), "start_system_audio")
            started = true
        } catch {
            stop()
            throw error
        }
    }

    deinit { stop() }

    func stop() {
        if let io {
            if started { AudioDeviceStop(device, io) }
            AudioDeviceDestroyIOProcID(device, io)
            self.io = nil
        }
        started = false
        if device != kAudioObjectUnknown {
            AudioHardwareDestroyAggregateDevice(device)
            device = kAudioObjectUnknown
        }
        if tap != kAudioObjectUnknown {
            AudioHardwareDestroyProcessTap(tap)
            tap = kAudioObjectUnknown
        }
    }
}

@MainActor
final class AudioRecorder {
    private struct Health: Encodable {
        let updatedAt: Double
        let state: String
        let startedAt: Double?
        let detail: String?
        let levels: RecordingLevels
    }

    private var engine: AVAudioEngine?
    private var system: SystemAudioTap?
    private var session: RecordingSession?
    private var unfinishedSession: RecordingSession?
    private var levels = RecordingLevels()
    private var detail: String?
    private var state = "disabled"
    private var requestingMicrophone = false
    private var sleeping = false
    private var retryAt = Date.distantPast
    private var retrySystemAt = Date.distantPast
    private var inputID = AudioObjectID(kAudioObjectUnknown)
    private var outputID = AudioObjectID(kAudioObjectUnknown)
    private var systemStartedAt = Date.distantFuture

    var menuStatus: String {
        if levels.storageError { return "ошибка сохранения записи" }
        switch state {
        case "recording": return "запись · микрофон и системный звук"
        case "microphone_only": return "запись микрофона · ожидается системный звук"
        case "microphone_permission": return "ожидается доступ к микрофону"
        case "audio_error": return "ошибка захвата · повторное подключение"
        case "starting": return "запускается захват звука"
        default: return "выключен"
        }
    }

    func tick(permitted: Bool, cutoff: Date) {
        let now = Date()
        if let unfinishedSession, now >= retryAt {
            levels = unfinishedSession.finish()
            if levels.storageError {
                retryAt = now.addingTimeInterval(10)
            } else {
                self.unfinishedSession = nil
            }
            publish()
        }
        guard permitted, now < cutoff, !sleeping else {
            stop()
            return
        }
        guard unfinishedSession == nil else { return }
        defer { publish() }
        switch AVCaptureDevice.authorizationStatus(for: .audio) {
        case .authorized:
            break
        case .notDetermined:
            state = "microphone_permission"
            if !requestingMicrophone {
                requestingMicrophone = true
                Task {
                    _ = await AVCaptureDevice.requestAccess(for: .audio)
                    requestingMicrophone = false
                }
            }
            return
        default:
            stop()
            state = "microphone_permission"
            return
        }
        let input = defaultDevice(kAudioHardwarePropertyDefaultInputDevice)
        let output = defaultDevice(kAudioHardwarePropertyDefaultOutputDevice)
        if let session {
            levels = session.readLevels()
            let elapsed = now.timeIntervalSince1970 - (levels.micAt ?? session.startedAt.timeIntervalSince1970)
            if input != inputID || elapsed > 12 || engine?.isRunning != true || session.startedAt >= now {
                stop()
            }
        }
        if session == nil {
            guard now >= retryAt else { return }
            do {
                try startMicrophone(now: now, cutoff: cutoff)
                inputID = input
                outputID = output
                retrySystemAt = .distantPast
            } catch {
                retryAt = now.addingTimeInterval(10)
                state = "audio_error"
                detail = "microphone_start"
                return
            }
        }
        guard let session else { return }
        if output != outputID {
            system?.stop()
            system = nil
            outputID = output
            retrySystemAt = .distantPast
        }
        if system == nil, now >= retrySystemAt {
            do {
                systemStartedAt = now
                system = try SystemAudioTap(session: session)
                detail = nil
            } catch let error as AudioCaptureError {
                detail = "\(error.stage):\(error.code)"
                retrySystemAt = now.addingTimeInterval(15)
            } catch {
                detail = "system_audio_start"
                retrySystemAt = now.addingTimeInterval(15)
            }
        }
        session.checkpoint(at: audioHostSeconds())
        levels = session.readLevels()
        let bothInputs = system != nil && now.timeIntervalSince1970 - (levels.systemAt ?? 0) < 5 &&
            (levels.systemSignalAt ?? 0) >= systemStartedAt.timeIntervalSince1970
        state = levels.checkpointAt == nil ? "starting" : bothInputs ? "recording" : "microphone_only"
    }

    func sleep() {
        sleeping = true
        stop()
    }

    func wake() {
        sleeping = false
        retryAt = .distantPast
    }

    func stop() {
        guard state != "disabled" || session != nil else { return }
        system?.stop()
        system = nil
        if let engine {
            engine.stop()
            engine.inputNode.removeTap(onBus: 0)
            self.engine = nil
        }
        if let session {
            levels = session.finish()
            if levels.storageError {
                unfinishedSession = session
                retryAt = Date().addingTimeInterval(10)
            }
            self.session = nil
        }
        state = "disabled"
        detail = nil
        publish()
    }

    private func startMicrophone(now: Date, cutoff: Date) throws {
        let capture = try RecordingSession(root: RecordingPaths.root, startedAt: now,
                                          hostStart: audioHostSeconds(), cutoff: cutoff)
        let candidate = AVAudioEngine()
        let input = candidate.inputNode
        let format = input.outputFormat(forBus: 0)
        guard format.sampleRate >= 8000, format.channelCount > 0, !format.isInterleaved,
              format.commonFormat == .pcmFormatFloat32 else {
            throw AudioCaptureError(stage: "microphone_format", code: kAudioHardwareUnsupportedOperationError)
        }
        input.installTap(onBus: 0, bufferSize: 1_024, format: format, block: microphoneTap(capture))
        do {
            try candidate.start()
        } catch {
            input.removeTap(onBus: 0)
            throw error
        }
        engine = candidate
        session = capture
    }

    private func publish() {
        let health = Health(updatedAt: Date().timeIntervalSince1970, state: state,
                            startedAt: session?.startedAt.timeIntervalSince1970, detail: detail, levels: levels)
        do {
            try RecordingPaths.createDirectory(RecordingPaths.root)
            try JSONEncoder().encode(health).write(to: RecordingPaths.health, options: .atomic)
        } catch {
            if session == nil { detail = "local_status_write" }
        }
    }
}
