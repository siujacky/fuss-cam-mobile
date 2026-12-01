import Foundation

struct UserProfile: Equatable {
    let userHash: String
    let emailHint: String
    let isVip: Bool
    let isOwner: Bool
    let allowTurn: Bool
    let allowWsFmp4: Bool
    let dailyMinutesLimit: Int
    let usedSecToday: Int
    let remainingSecToday: Int
}

struct CameraItem: Identifiable, Equatable {
    var id: String { camId }
    let camId: String
    let label: String
    let role: String
    let scope: String
    let streamModes: String
    let allowedChannels: String
    let online: Bool

    var isNvr: Bool { streamModes.contains("nvr") }
    var supportsWebRtc: Bool { streamModes.contains("webrtc") }
}

struct NvrChannel: Identifiable, Equatable, Codable {
    var id: String { name }
    let name: String
    let res: String
    let online: Bool
    let audio: Bool

    init(name: String, res: String = "", online: Bool = true, audio: Bool = false) {
        self.name = name
        self.res = res
        self.online = online
        self.audio = audio
    }
}

struct IceServerEntry: Equatable {
    let urls: [String]
    let username: String?
    let credential: String?
}

struct IceConfig: Equatable {
    let mode: String
    let vipTurn: Bool
    let remainingSec: Int
    let iceServers: [IceServerEntry]
}

struct LiveWatcher: Identifiable, Equatable {
    var id: String { "\(camId):\(peerId)" }
    let camId: String
    let camLabel: String
    let isNvr: Bool
    let peerId: String
    let viewerHashPrefix: String
    let viewerHint: String
    let isOwner: Bool
    let plane: String
    let mode: String
    let channel: String
    let connectedAtMs: Double
}

struct ShareItem: Identifiable, Equatable {
    var id: String { shareId }
    let shareId: String
    let recipientPrefix: String
    let recipientHint: String
    let claimed: Bool
    let claimedPrefix: String?
    let claimedHint: String
    let scope: String
    let allowedChannels: String
    let allowOwnerVip: Bool
}

struct ShareCreateResult: Equatable {
    let shareId: String
    let inviteCode: String
    let inviteUrl: String
    let delivered: Bool
    let provider: String
}

enum RtspTransport: String, Codable, CaseIterable {
    case tcp = "TCP"
    case udp = "UDP"
}

struct LanRtspProfile: Identifiable, Codable, Equatable {
    var id: String = UUID().uuidString
    var name: String
    var subUrl: String
    var mainUrl: String = ""
    var transport: RtspTransport = .tcp
    var enabledOnWall: Bool = true

    func url(preferHd: Bool) -> String {
        let m = mainUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        if preferHd && !m.isEmpty { return m }
        return subUrl.trimmingCharacters(in: .whitespacesAndNewlines)
    }
}

enum WallLayout: String, CaseIterable {
    case single = "1×1"
    case quad = "2×2"
    case nine = "3×3"
    case sixteen = "4×4"

    var cols: Int {
        switch self {
        case .single: return 1
        case .quad: return 2
        case .nine: return 3
        case .sixteen: return 4
        }
    }

    var maxTiles: Int { cols * cols }

    var next: WallLayout {
        switch self {
        case .single: return .quad
        case .quad: return .nine
        case .nine: return .sixteen
        case .sixteen: return .single
        }
    }
}

enum AspectMode: String, CaseIterable {
    case fit = "Fit"
    case fill = "Fill"

    var toggled: AspectMode { self == .fit ? .fill : .fit }
}

enum WallSource: Identifiable, Equatable {
    case cloudWebRtc(camera: CameraItem, initialChannel: String = "")
    case localRtsp(profile: LanRtspProfile)

    var id: String {
        switch self {
        case .cloudWebRtc(let cam, _): return "cloud:\(cam.camId)"
        case .localRtsp(let p): return "rtsp:\(p.id)"
        }
    }

    var title: String {
        switch self {
        case .cloudWebRtc(let cam, _): return cam.label
        case .localRtsp(let p): return p.name
        }
    }
}

enum WallStateLogic {
    static func preferredChannel(channels: [NvrChannel], preferHd: Bool, requested: String = "") -> String {
        if !requested.isEmpty && channels.contains(where: { $0.name == requested }) {
            return requested
        }
        let online = channels.filter { $0.online }
        let pool = online.isEmpty ? channels : online
        guard let first = pool.first else { return requested }
        if preferHd {
            return pool.first(where: { !$0.name.lowercased().hasSuffix("_sub") })?.name ?? first.name
        } else {
            return pool.first(where: { $0.name.lowercased().hasSuffix("_sub") })?.name ?? first.name
        }
    }

    static func parseQrCode(_ raw: String) -> (kind: String, code: String) {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if let range = trimmed.range(of: "#claim=") {
            return ("claim", String(trimmed[range.upperBound...]).trimmingCharacters(in: .whitespacesAndNewlines))
        }
        if let range = trimmed.range(of: "#share=") {
            return ("share", String(trimmed[range.upperBound...]).trimmingCharacters(in: .whitespacesAndNewlines))
        }
        return ("raw", trimmed)
    }

    static func boundedBackoffSeconds(attempt: Int) -> Double {
        let clamped = max(0, min(4, attempt))
        return min(20.0, Double(2 << clamped))
    }
}
