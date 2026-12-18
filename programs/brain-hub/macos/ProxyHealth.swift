import Foundation

/// Written by proxy_failover.py: which path new Xray connections use right now.
struct ProxyRouteSnapshot: Decodable {
    enum Mode: String, Decodable {
        case direct
        case ssh
    }

    let mode: Mode
    let checked_at: TimeInterval

    func usesSSH(at now: Date) -> Bool {
        let age = now.timeIntervalSince1970 - checked_at
        return mode == .ssh && (0...60).contains(age)
    }
}

/// Brain Hub settings: ~/Library/Application Support/Brain Hub/config.json
/// { "exitIP": "203.0.113.10", "ports": [18081, 18083] }
struct HubConfig: Decodable {
    var exitIP: String = "203.0.113.10"
    var ports: [Int] = [18081, 18083]

    static func load(from support: URL) -> HubConfig {
        let path = support.appending(path: "config.json")
        return (try? JSONDecoder().decode(HubConfig.self, from: Data(contentsOf: path))) ?? HubConfig()
    }
}

enum ProxyStatus: Equatable {
    case checking
    case stopped
    case unavailable
    case partly(Int)  // index of the listener that failed
    case verified(String)

    static let interval: TimeInterval = 60

    var title: String {
        switch self {
        case .checking: return "проверяю выход"
        case .stopped: return "остановлен"
        case .unavailable: return "выход не подтверждён"
        case .partly(let index): return "порт №\(index + 1): выход не подтверждён"
        case .verified(let ip): return "\(ip) · работает"
        }
    }

    func displayName(route: ProxyRouteSnapshot?, at now: Date = .now) -> String {
        guard case .verified = self, route?.usesSSH(at: now) == true else { return title }
        return "\(title) · через SSH"
    }

    /// Cloudflare trace through the proxy must show the expected public IP.
    static func verifiedTrace(_ output: String, code: Int32, expectedIP: String) -> Bool {
        let fields = Set(output.split(whereSeparator: \.isNewline))
        return code == 0 && fields.contains("ip=\(expectedIP)"[...])
    }

    static func combined(_ routes: [Bool], expectedIP: String) -> Self {
        guard !routes.isEmpty else { return .unavailable }
        if routes.allSatisfy({ $0 }) { return .verified(expectedIP) }
        if routes.allSatisfy({ !$0 }) { return .unavailable }
        return .partly(routes.firstIndex(of: false) ?? 0)
    }
}
