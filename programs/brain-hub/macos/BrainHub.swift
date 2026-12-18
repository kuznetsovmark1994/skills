import AppKit
import Foundation
import ServiceManagement

// Brain Hub for macOS: one menu-bar icon with two statuses.
//   1. Proxy    — local Xray (LaunchAgent) with loopback HTTP listeners; we verify the public exit IP.
//   2. Recorder — microphone + system audio (Core Audio tap) into 2-minute WAV chunks in a local inbox.
// Delivery of the chunks is a separate concern: Syncthing on the inbox folder, or uploader.py.
// This is a deliberately minimal front end; the capture/storage code is the production part.

private let bundleID = Bundle.main.bundleIdentifier ?? "org.example.brainhub"
private let support = FileManager.default.homeDirectoryForCurrentUser
    .appending(path: "Library/Application Support/Brain Hub")
private let domain = "gui/\(getuid())"
private let xrayService = "\(domain)/\(bundleID).xray"
private let xrayAgent = FileManager.default.homeDirectoryForCurrentUser
    .appending(path: "Library/LaunchAgents/\(bundleID).xray.plist")
private let recordingEnabledKey = "recordingEnabled"

private struct CommandResult {
    let code: Int32
    let output: String
}

private func run(_ path: String, _ args: [String], environment: [String: String]? = nil) -> CommandResult {
    let process = Process()
    let output = Pipe()
    process.executableURL = URL(filePath: path)
    process.arguments = args
    if let environment { process.environment = environment }
    process.standardOutput = output
    process.standardError = FileHandle.nullDevice
    do {
        try process.run()
        let data = output.fileHandleForReading.readDataToEndOfFile()
        process.waitUntilExit()
        return CommandResult(code: process.terminationStatus, output: String(decoding: data, as: UTF8.self))
    } catch {
        return CommandResult(code: -1, output: "")
    }
}

private func currentProxyStatus(_ config: HubConfig) -> ProxyStatus {
    guard run("/bin/launchctl", ["print", xrayService]).code == 0 else { return .stopped }
    let routes = config.ports.map { port in
        let trace = run("/usr/bin/curl", [
            "-qfsS", "--noproxy", "", "--proxy", "http://127.0.0.1:\(port)",
            "--connect-timeout", "8", "--max-time", "12", "https://1.1.1.1/cdn-cgi/trace",
        ])
        return ProxyStatus.verifiedTrace(trace.output, code: trace.code, expectedIP: config.exitIP)
    }
    return ProxyStatus.combined(routes, expectedIP: config.exitIP)
}

private func setProxy(enabled: Bool) -> Bool {
    if enabled {
        guard run("/bin/launchctl", ["enable", xrayService]).code == 0 else { return false }
        if run("/bin/launchctl", ["print", xrayService]).code == 0 { return true }
        return run("/bin/launchctl", ["bootstrap", domain, xrayAgent.path]).code == 0
    }
    guard run("/bin/launchctl", ["disable", xrayService]).code == 0 else { return false }
    return run("/bin/launchctl", ["bootout", xrayService]).code == 0
        || run("/bin/launchctl", ["print", xrayService]).code != 0
}

@MainActor
private final class Hub: NSObject, NSApplicationDelegate, NSMenuDelegate {
    private let menu = NSMenu()
    private var item: NSStatusItem?
    private let recorder = AudioRecorder()
    private var config = HubConfig.load(from: support)
    private var proxy: ProxyStatus = .checking
    private var proxyCheckRunning = false
    private var timers: [Timer] = []
    private var sleeping = false
    private var uploader: Process?

    private var recordingEnabled: Bool {
        get { UserDefaults.standard.bool(forKey: recordingEnabledKey) }
        set { UserDefaults.standard.set(newValue, forKey: recordingEnabledKey) }
    }

    func applicationDidFinishLaunching(_ notification: Notification) {
        item = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        item?.button?.image = NSImage(systemSymbolName: "brain", accessibilityDescription: "Brain Hub")
        menu.delegate = self
        item?.menu = menu
        rebuildMenu()
        schedule(every: ProxyStatus.interval) { [weak self] in self?.checkProxy() }
        schedule(every: 1) { [weak self] in self?.tickRecorder() }
        schedule(every: 30) { [weak self] in self?.ensureUploader() }
        let center = NSWorkspace.shared.notificationCenter
        center.addObserver(self, selector: #selector(willSleep), name: NSWorkspace.willSleepNotification, object: nil)
        center.addObserver(self, selector: #selector(didWake), name: NSWorkspace.didWakeNotification, object: nil)
        checkProxy()
    }

    func applicationWillTerminate(_ notification: Notification) {
        timers.forEach { $0.invalidate() }
        recorder.stop()
        uploader?.terminate()
    }

    private func schedule(every seconds: TimeInterval, _ block: @escaping @MainActor () -> Void) {
        let timer = Timer(timeInterval: seconds, repeats: true) { _ in MainActor.assumeIsolated { block() } }
        RunLoop.main.add(timer, forMode: .common)
        timers.append(timer)
    }

    // MARK: proxy

    private func checkProxy() {
        guard !proxyCheckRunning else { return }
        proxyCheckRunning = true
        let config = self.config
        Task.detached {
            let status = currentProxyStatus(config)
            await MainActor.run {
                self.proxy = status
                self.proxyCheckRunning = false
                self.rebuildMenu()
            }
        }
    }

    private var routeSnapshot: ProxyRouteSnapshot? {
        let path = support.appending(path: "Private/proxy-route.json")
        return try? JSONDecoder().decode(ProxyRouteSnapshot.self, from: Data(contentsOf: path))
    }

    // MARK: recorder

    private func tickRecorder() {
        let now = Date()
        let midnight = Calendar.current.startOfDay(for: now).addingTimeInterval(86_400)
        recorder.tick(permitted: recordingEnabled && !sleeping, cutoff: midnight)
    }

    /// Optional: if config.json has uploadURL or uploadDir, keep uploader.py running on the inbox.
    private func ensureUploader() {
        guard uploader?.isRunning != true,
              let script = Bundle.main.url(forResource: "uploader", withExtension: "py") else { return }
        var env = ProcessInfo.processInfo.environment
        let raw = (try? JSONSerialization.jsonObject(with: Data(contentsOf: support.appending(path: "config.json")))) as? [String: Any]
        if let url = raw?["uploadURL"] as? String { env["UPLOAD_URL"] = url }
        if let token = raw?["uploadToken"] as? String { env["UPLOAD_TOKEN"] = token }
        if let dir = raw?["uploadDir"] as? String { env["UPLOAD_DIR"] = dir }
        guard env["UPLOAD_URL"] != nil || env["UPLOAD_DIR"] != nil else { return }
        let process = Process()
        process.executableURL = URL(filePath: "/usr/bin/python3")
        process.arguments = [script.path, "--inbox", RecordingPaths.inbox.path]
        process.environment = env
        process.standardOutput = FileHandle.nullDevice
        process.standardError = FileHandle.nullDevice
        try? process.run()
        uploader = process
    }

    @objc private func willSleep() { sleeping = true; recorder.sleep() }
    @objc private func didWake() { sleeping = false; recorder.wake(); checkProxy() }

    // MARK: menu

    func menuWillOpen(_ menu: NSMenu) { rebuildMenu() }

    private func rebuildMenu() {
        menu.removeAllItems()
        menu.addItem(withTitle: "Прокси — \(proxy.displayName(route: routeSnapshot))", action: nil, keyEquivalent: "")
        menu.addItem(withTitle: "Запись — \(recorder.menuStatus)", action: nil, keyEquivalent: "")
        menu.addItem(.separator())
        let record = NSMenuItem(title: "Записывать звук", action: #selector(toggleRecording), keyEquivalent: "")
        record.state = recordingEnabled ? .on : .off
        record.target = self
        menu.addItem(record)
        let proxyToggle = NSMenuItem(title: proxy == .stopped ? "Включить прокси" : "Выключить прокси",
                                     action: #selector(toggleProxy), keyEquivalent: "")
        proxyToggle.target = self
        menu.addItem(proxyToggle)
        let open = NSMenuItem(title: "Открыть папку записей", action: #selector(openInbox), keyEquivalent: "")
        open.target = self
        menu.addItem(open)
        menu.addItem(.separator())
        menu.addItem(withTitle: "Выйти", action: #selector(NSApplication.terminate(_:)), keyEquivalent: "q")
    }

    @objc private func toggleRecording() {
        recordingEnabled.toggle()
        tickRecorder()
        rebuildMenu()
    }

    @objc private func toggleProxy() {
        _ = setProxy(enabled: proxy == .stopped)
        proxy = .checking
        checkProxy()
    }

    @objc private func openInbox() {
        try? RecordingPaths.createDirectory(RecordingPaths.inbox)
        NSWorkspace.shared.open(RecordingPaths.inbox)
    }
}

// Login item: `Brain Hub --enable-login` / `--disable-login` (SMAppService.mainApp).
if CommandLine.arguments.count == 2 {
    do {
        switch CommandLine.arguments[1] {
        case "--enable-login": try SMAppService.mainApp.register()
        case "--disable-login": try SMAppService.mainApp.unregister()
        case "--login-status": print(SMAppService.mainApp.status.rawValue)
        default: exit(2)
        }
        exit(0)
    } catch {
        exit(1)
    }
}

let application = NSApplication.shared
private let hub = Hub()
application.setActivationPolicy(.accessory)
application.delegate = hub
application.run()
