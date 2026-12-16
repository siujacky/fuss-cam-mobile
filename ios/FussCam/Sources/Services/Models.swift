import Foundation

enum RecWindow: String, CaseIterable, Identifiable, Equatable, Hashable {
    case none = "none"
    case hours24 = "24h"
    case days7 = "7d"
    case days30 = "30d"
    case all = "all"

    var id: String { rawValue }

    var wireValue: String { rawValue }

    var hours: Int {
        switch self {
        case .none: return 0
        case .hours24: return 24
        case .days7: return 168
        case .days30: return 720
        case .all: return -1
        }
    }

    var allowRecordings: Bool { self != .none }

    var label: String {
        switch self {
        case .none: return "Off (Live only)"
        case .hours24: return "24 hours"
        case .days7: return "1 week"
        case .days30: return "1 month"
        case .all: return "All recordings"
        }
    }

    var shortLabel: String {
        switch self {
        case .none: return "Off"
        case .hours24: return "24h"
        case .days7: return "1 week"
        case .days30: return "1 month"
        case .all: return "All"
        }
    }

    var compactLabel: String {
        switch self {
        case .none: return "Off"
        case .hours24: return "24h"
        case .days7: return "1w"
        case .days30: return "1m"
        case .all: return "All"
        }
    }

    var historyBadge: String {
        switch self {
        case .none: return "Live only"
        case .hours24: return "Last 24h"
        case .days7: return "Last 1w"
        case .days30: return "Last 1m"
        case .all: return "All History"
        }
    }

    var rank: Int {
        switch self {
        case .none: return 0
        case .hours24: return 1
        case .days7: return 2
        case .days30: return 3
        case .all: return 4
        }
    }

    static func fromWireOrNull(_ raw: String?) -> RecWindow? {
        switch raw?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() {
        case "none", "off": return .none
        case "24h", "1d": return .hours24
        case "7d", "1w": return .days7
        case "30d", "1m": return .days30
        case "all": return .all
        default: return nil
        }
    }

    static func fromHoursOrNull(_ hours: Int?) -> RecWindow? {
        guard let h = hours else { return nil }
        if h < 0 { return .all }
        if h == 0 { return .none }
        if h <= 24 { return .hours24 }
        if h <= 168 { return .days7 }
        if h <= 720 { return .days30 }
        return .all
    }

    static func resolve(
        rawWindow: String?,
        rawHours: Int?,
        allowRecordings: Bool?,
        isOwner: Bool = false
    ) -> RecWindow {
        if allowRecordings == false { return .none }
        if let w = fromWireOrNull(rawWindow) { return w }
        if let w = fromHoursOrNull(rawHours) { return w }
        if isOwner || allowRecordings == true { return .all }
        return .none
    }

    static func filterOptions(for allowed: RecWindow) -> [RecWindow] {
        switch allowed {
        case .none: return []
        case .hours24: return [.hours24]
        case .days7: return [.hours24, .days7]
        case .days30: return [.hours24, .days7, .days30]
        case .all: return [.hours24, .days7, .days30, .all]
        }
    }
}

enum ShareDuration: String, CaseIterable, Identifiable, Equatable, Hashable {
    case forever
    case hours24
    case days7
    case days30

    var id: String { rawValue }

    var expiresInHours: Int? {
        switch self {
        case .forever: return nil
        case .hours24: return 24
        case .days7: return 168
        case .days30: return 720
        }
    }

    var label: String {
        switch self {
        case .forever: return "All (Until revoked)"
        case .hours24: return "24 hours"
        case .days7: return "1 week"
        case .days30: return "1 month"
        }
    }

    var shortLabel: String {
        switch self {
        case .forever: return "Until revoked"
        case .hours24: return "24 hours"
        case .days7: return "1 week"
        case .days30: return "1 month"
        }
    }
}

enum RecZoomLevel: String, CaseIterable, Identifiable, Equatable {
    case hours24 = "24h"
    case hours6 = "6h"
    case hour1 = "1h"
    case min15 = "15m"

    var id: String { rawValue }

    var label: String { rawValue }

    var windowSec: Double {
        switch self {
        case .hours24: return 24 * 3600.0
        case .hours6: return 6 * 3600.0
        case .hour1: return 3600.0
        case .min15: return 15 * 60.0
        }
    }
}

enum RecTransportMode: Equatable {
    case p2pDc
    case vipRelay
    case connecting

    var label: String {
        switch self {
        case .p2pDc: return "P2P $0"
        case .vipRelay: return "VIP Relay"
        case .connecting: return "Connecting…"
        }
    }
}

struct RecordingSpan: Identifiable, Equatable {
    var id: String { "\(startIso)_\(Int64(durationSec * 1000))" }
    let startIso: String
    let durationSec: Double
    let tier: String
    let startEpochMs: Int64

    var endEpochMs: Int64 {
        startEpochMs + Int64(durationSec * 1000.0)
    }
}

struct RecDaysResult: Equatable {
    let reqId: String
    let channel: String
    let ok: Bool
    let dates: [String]
    let tzOffset: String
    let totalSpans: Int
    let error: String
}

struct RecTimelineResult: Equatable {
    let reqId: String
    let channel: String
    let date: String
    let ok: Bool
    let tzOffset: String
    let spans: [RecordingSpan]
    let error: String
}

struct RecMeta: Equatable {
    let reqId: String
    let channel: String
    let startIso: String
    let durationSec: Double
    let mime: String
    let hasAudio: Bool
    let download: Bool
    let chunkSize: Int
}

struct FrpbFrame: Equatable {
    let reqId: String
    let payload: Data
}

/// Whether recorded clips are fetched with sound after one would not play on this phone.
///
/// A clip with sound that fails is fetched once more without sound, since the phone may not play
/// the camera's sound format. If that copy plays, sound was the cause, and later pieces skip sound
/// so that each one does not fail first. A clip without sound that fails is final.
struct ClipSoundFallback {
    private(set) var withSound = true
    private var retryingWithoutSound = false

    /// True when the clip that failed should be fetched again, without sound.
    mutating func shouldRetryWithoutSound(failedClipHadSound: Bool) -> Bool {
        retryingWithoutSound = failedClipHadSound
        return failedClipHadSound
    }

    mutating func clipPlaying(hadSound: Bool) {
        if retryingWithoutSound && !hadSound {
            withSound = false
        }
        retryingWithoutSound = false
    }

    /// Back to sound, e.g. after going live or switching channel.
    mutating func reset() {
        withSound = true
        retryingWithoutSound = false
    }
}

struct RecTimelineUIState: Equatable {
    var loadingDays: Bool = false
    var loadingTimeline: Bool = false
    var loadingClip: Bool = false
    var exportingClip: Bool = false
    var availableDates: [String] = []
    var selectedDate: String? = nil
    var spans: [RecordingSpan] = []
    var totalSpans: Int = 0
    var isPlayingRecording: Bool = false
    var activeClipURL: URL? = nil
    var activeClipStartIso: String? = nil
    var activeClipStartEpochMs: Int64? = nil
    var activeClipDurationSec: Double = 0.0
    var activeClipHasAudio: Bool = false
    var activeClipSeq: UInt64 = 0
    var downloadProgressBytes: Int64 = 0
    var exportedClipURL: URL? = nil
    var exportSeq: UInt64 = 0
    var dataChannelOpen: Bool = false
    var transportMode: RecTransportMode = .connecting
    var statusNotice: String? = nil
    var noticeIsError: Bool = false
    var noticeSeq: UInt64 = 0
}

enum RecProtocol {
    static let dataChannelLabel = "fuss-rec"
    static let maxClipBytes: Int64 = 32 * 1024 * 1024
    // The link program on the NVR reads a whole clip under one 25 s limit, so playback pieces stay
    // at 20 s or less until every NVR runs the updated one.
    static let defaultPlayDurationSec: Double = 20.0
    static let autoAdvanceDurationSec: Double = 20.0
    static let exportClipDurationSec: Double = 30.0
    /// Footage can begin up to this long after a span's listed start (see `safeStartMs`).
    static let safeStartMarginMs: Int64 = 1_000

    private static let fmtLock = NSLock()

    private static let isoFormatterBasic: ISO8601DateFormatter = {
        let f = ISO8601DateFormatter()
        f.formatOptions = [.withInternetDateTime]
        f.timeZone = TimeZone(secondsFromGMT: 0)
        return f
    }()

    private static let isoFormatterFractional: ISO8601DateFormatter = {
        let f = ISO8601DateFormatter()
        f.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        f.timeZone = TimeZone(secondsFromGMT: 0)
        return f
    }()

    private static let shortDateFormatter: DateFormatter = {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "MMM d"
        return f
    }()

    private static func isValidDateString(_ s: String) -> Bool {
        guard s.count == 10 else { return false }
        guard let range = s.range(of: "^\\d{4}-\\d{2}-\\d{2}$", options: .regularExpression) else { return false }
        return range == s.startIndex..<s.endIndex
    }

    private static func strictBool(_ raw: Any?) -> Bool? {
        guard let num = raw as? NSNumber else { return nil }
        guard CFGetTypeID(num) == CFBooleanGetTypeID() else { return nil }
        return num.boolValue
    }

    private static func strictInt(_ raw: Any?) -> Int? {
        guard let num = raw as? NSNumber, CFGetTypeID(num) != CFBooleanGetTypeID() else { return nil }
        let d = num.doubleValue
        guard d.isFinite, d >= -1_000_000_000.0, d <= 1_000_000_000.0, d.rounded(.towardZero) == d else {
            return nil
        }
        return Int(d)
    }

    private static func strictInt64(_ raw: Any?) -> Int64? {
        guard let num = raw as? NSNumber, CFGetTypeID(num) != CFBooleanGetTypeID() else { return nil }
        let d = num.doubleValue
        guard d.isFinite else { return nil }
        return num.int64Value
    }

    private static func strictDouble(_ raw: Any?) -> Double? {
        if let str = raw as? String, let d = Double(str), d.isFinite {
            return d
        }
        guard let num = raw as? NSNumber, CFGetTypeID(num) != CFBooleanGetTypeID() else { return nil }
        let d = num.doubleValue
        return d.isFinite ? d : nil
    }

    static func localTzOffsetMin(for date: Date = Date()) -> Int {
        TimeZone.current.secondsFromGMT(for: date) / 60
    }

    static func parseIso8601UtcMs(_ iso: String?) -> Int64? {
        guard let raw = iso?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty else { return nil }
        fmtLock.lock()
        let date = isoFormatterFractional.date(from: raw) ?? isoFormatterBasic.date(from: raw)
        fmtLock.unlock()
        guard let d = date else { return nil }
        return Int64((d.timeIntervalSince1970 * 1000.0).rounded())
    }

    static func formatIso8601Utc(_ epochMs: Int64) -> String {
        let d = Date(timeIntervalSince1970: Double(epochMs) / 1000.0)
        fmtLock.lock()
        let str = isoFormatterBasic.string(from: d)
        fmtLock.unlock()
        return str
    }

    static func localDayBoundsEpochMs(dateStr: String, tzOffsetMin: Int) -> (startMs: Int64, endMs: Int64)? {
        let clean = dateStr.trimmingCharacters(in: .whitespacesAndNewlines)
        guard isValidDateString(clean) else { return nil }
        let parts = clean.split(separator: "-")
        guard parts.count == 3,
              let year = Int(parts[0]),
              let month = Int(parts[1]),
              let day = Int(parts[2]) else { return nil }
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = TimeZone(secondsFromGMT: 0)!
        let comps = DateComponents(year: year, month: month, day: day, hour: 0, minute: 0, second: 0)
        guard let utcMidnight = cal.date(from: comps) else { return nil }
        let utcMidnightMs = Int64((utcMidnight.timeIntervalSince1970 * 1000.0).rounded())
        let startMs = utcMidnightMs - Int64(tzOffsetMin) * 60_000
        return (startMs, startMs + 86_400_000)
    }

    static func formatLocalTimeHms(_ epochMs: Int64, tzOffsetMin: Int) -> String {
        let shiftedSec = Int64(floor(Double(epochMs) / 1000.0)) + Int64(tzOffsetMin) * 60
        let daySec = ((shiftedSec % 86400) + 86400) % 86400
        let h = Int(daySec / 3600)
        let m = Int((daySec % 3600) / 60)
        let s = Int(daySec % 60)
        return String(format: "%02d:%02d:%02d", h, m, s)
    }

    static func formatLocalTimeHm(_ epochMs: Int64, tzOffsetMin: Int) -> String {
        let shiftedSec = Int64(floor(Double(epochMs) / 1000.0)) + Int64(tzOffsetMin) * 60
        let daySec = ((shiftedSec % 86400) + 86400) % 86400
        let h = Int(daySec / 3600)
        let m = Int((daySec % 3600) / 60)
        return String(format: "%02d:%02d", h, m)
    }

    static func formatDateChipLabel(
        _ dateStr: String,
        nowMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000.0),
        tzOffsetMin: Int? = nil
    ) -> String {
        let clean = dateStr.trimmingCharacters(in: .whitespacesAndNewlines)
        let tz = tzOffsetMin ?? localTzOffsetMin(for: Date(timeIntervalSince1970: Double(nowMs) / 1000.0))
        guard let bounds = localDayBoundsEpochMs(dateStr: clean, tzOffsetMin: tz) else { return dateStr }
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = TimeZone(secondsFromGMT: tz * 60) ?? TimeZone(secondsFromGMT: 0)!
        let nowDate = Date(timeIntervalSince1970: Double(nowMs) / 1000.0)
        let targetDate = Date(timeIntervalSince1970: Double(bounds.startMs) / 1000.0)
        if cal.isDate(targetDate, inSameDayAs: nowDate) { return "Today" }
        if let yesterday = cal.date(byAdding: .day, value: -1, to: nowDate),
           cal.isDate(targetDate, inSameDayAs: yesterday) {
            return "Yesterday"
        }
        fmtLock.lock()
        shortDateFormatter.timeZone = cal.timeZone
        let label = shortDateFormatter.string(from: targetDate)
        fmtLock.unlock()
        return label
    }

    static func earliestAllowedEpochMs(
        window: RecWindow,
        nowMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000.0)
    ) -> Int64? {
        switch window {
        case .all: return nil
        case .none: return Int64.max
        default: return nowMs - Int64(window.hours) * 3_600_000
        }
    }

    static func effectiveWindow(allowed: RecWindow, selectedFilter: RecWindow) -> RecWindow {
        selectedFilter.rank <= allowed.rank ? selectedFilter : allowed
    }

    static func filterDates(
        _ dates: [String],
        window: RecWindow,
        nowMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000.0),
        tzOffsetMin: Int? = nil
    ) -> [String] {
        var seen = Set<String>()
        var valid: [String] = []
        for raw in dates {
            let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            if isValidDateString(trimmed) && !seen.contains(trimmed) {
                seen.insert(trimmed)
                valid.append(trimmed)
            }
        }
        if window == .none { return [] }
        guard let earliest = earliestAllowedEpochMs(window: window, nowMs: nowMs) else {
            return valid
        }
        let tz = tzOffsetMin ?? localTzOffsetMin(for: Date(timeIntervalSince1970: Double(nowMs) / 1000.0))
        return valid.filter { d in
            guard let bounds = localDayBoundsEpochMs(dateStr: d, tzOffsetMin: tz) else { return false }
            return bounds.endMs > earliest
        }
    }

    static func filterSpans(
        _ spans: [RecordingSpan],
        window: RecWindow,
        nowMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000.0)
    ) -> [RecordingSpan] {
        if window == .none { return [] }
        guard let earliest = earliestAllowedEpochMs(window: window, nowMs: nowMs) else {
            return spans
        }
        return spans.compactMap { span in
            let endMs = span.endEpochMs
            if endMs <= earliest { return nil }
            if span.startEpochMs >= earliest {
                return span
            }
            let clippedDur = Double(max(1000, endMs - earliest)) / 1000.0
            return RecordingSpan(
                startIso: formatIso8601Utc(earliest),
                durationSec: clippedDur,
                tier: span.tier,
                startEpochMs: earliest
            )
        }
    }

    static func clampEpochMs(
        _ epochMs: Int64,
        window: RecWindow,
        nowMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000.0)
    ) -> Int64? {
        if window == .none { return nil }
        guard let earliest = earliestAllowedEpochMs(window: window, nowMs: nowMs) else {
            return epochMs
        }
        return max(epochMs, earliest)
    }

    /// The moment to ask the NVR for when playback should begin at `requestedMs`.
    ///
    /// The NVR lists span starts cut down to whole seconds, so footage listed at 10:00:00 may only
    /// begin at 10:00:00.27, and asking for an earlier moment gets "no footage". So this is the
    /// later of the requested second and one second after the start of the span that holds it; a
    /// moment in a gap moves to one second into the next span. Spans too short for that are skipped.
    /// Returns nil when nothing is recorded at or after `requestedMs`.
    static func safeStartMs(requestedMs: Int64, spans: [RecordingSpan]) -> Int64? {
        let wholeSeconds = requestedMs >= 0 ? requestedMs / 1000 : (requestedMs - 999) / 1000
        let requestedSecondMs = wholeSeconds * 1000
        for span in spans.sorted(by: { $0.startEpochMs < $1.startEpochMs }) {
            let earliestSafeMs = span.startEpochMs + safeStartMarginMs
            if earliestSafeMs >= span.endEpochMs || requestedMs >= span.endEpochMs { continue }
            return max(requestedSecondMs, earliestSafeMs)
        }
        return nil
    }

    /// Where the piece after one that started at `pieceStartMs` and lasted `pieceDurationSec` should
    /// start: straight after it while the recording goes on, else one second into the next span.
    /// Always at least a second later than `pieceStartMs`, so playback never asks for the same piece
    /// again. Returns nil when nothing is recorded after it.
    static func nextPieceStartMs(pieceStartMs: Int64, pieceDurationSec: Double, spans: [RecordingSpan]) -> Int64? {
        let durationMs = pieceDurationSec.isFinite ? pieceDurationSec * 1000.0 : 0.0
        let stepMs = Int64(min(max(durationMs, 1000.0), 86_400_000.0))
        return safeStartMs(requestedMs: pieceStartMs + stepMs, spans: spans)
    }

    /// Shown over the player, in place of a black picture, when a fetched clip cannot be played.
    static func clipFailedMessage(_ reason: String) -> String {
        let detail = String(reason.trimmingCharacters(in: .whitespacesAndNewlines).prefix(80))
        let what = detail.isEmpty
            ? "This recording could not be played"
            : "This recording could not be played (\(detail))"
        return "\(what). Pick another moment, or go live."
    }

    static func buildRecDaysPayload(
        reqId: String,
        channel: String,
        tzOffsetMin: Int = localTzOffsetMin()
    ) -> [String: Any] {
        var obj: [String: Any] = [
            "type": "rec_days",
            "req_id": reqId.trimmingCharacters(in: .whitespacesAndNewlines),
            "tz_offset_min": tzOffsetMin,
        ]
        let cleanCh = channel.trimmingCharacters(in: .whitespacesAndNewlines)
        if !cleanCh.isEmpty { obj["channel"] = cleanCh }
        return obj
    }

    static func buildRecTimelinePayload(
        reqId: String,
        channel: String,
        date: String,
        tzOffsetMin: Int = localTzOffsetMin()
    ) -> [String: Any] {
        var obj: [String: Any] = [
            "type": "rec_timeline",
            "req_id": reqId.trimmingCharacters(in: .whitespacesAndNewlines),
            "date": date.trimmingCharacters(in: .whitespacesAndNewlines),
            "tz_offset_min": tzOffsetMin,
        ]
        let cleanCh = channel.trimmingCharacters(in: .whitespacesAndNewlines)
        if !cleanCh.isEmpty { obj["channel"] = cleanCh }
        return obj
    }

    static func buildRecPlayPayload(
        reqId: String,
        channel: String,
        startIso: String,
        durationSec: Double = defaultPlayDurationSec,
        audio: Bool = true,
        download: Bool = false
    ) -> [String: Any] {
        let clamped = max(1.0, min(300.0, durationSec))
        var obj: [String: Any] = [
            "type": "rec_play",
            "req_id": reqId.trimmingCharacters(in: .whitespacesAndNewlines),
            "start": startIso.trimmingCharacters(in: .whitespacesAndNewlines),
            "audio": audio,
            "download": download,
        ]
        if clamped.rounded(.towardZero) == clamped {
            obj["duration"] = Int(clamped)
        } else {
            obj["duration"] = (clamped * 100.0).rounded() / 100.0
        }
        let cleanCh = channel.trimmingCharacters(in: .whitespacesAndNewlines)
        if !cleanCh.isEmpty { obj["channel"] = cleanCh }
        return obj
    }

    static func buildRecAbortPayload(reqId: String) -> [String: Any] {
        [
            "type": "rec_abort",
            "req_id": reqId.trimmingCharacters(in: .whitespacesAndNewlines),
        ]
    }

    static func parseRecDaysResult(_ msg: [String: Any]) -> RecDaysResult {
        let rawDates = (msg["dates"] as? [String]) ?? []
        var unique = Set<String>()
        var dates: [String] = []
        for raw in rawDates {
            let clean = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            if isValidDateString(clean) && !unique.contains(clean) {
                unique.insert(clean)
                dates.append(clean)
            }
        }
        dates.sort(by: >)
        return RecDaysResult(
            reqId: ((msg["req_id"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
            channel: ((msg["channel"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
            ok: strictBool(msg["ok"]) ?? false,
            dates: dates,
            tzOffset: ((msg["tz_offset"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
            totalSpans: strictInt(msg["total_spans"]) ?? 0,
            error: ((msg["error"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        )
    }

    static func parseRecTimelineResult(_ msg: [String: Any]) -> RecTimelineResult {
        let rawSpans = (msg["spans"] as? [[String: Any]]) ?? []
        var spans: [RecordingSpan] = []
        for s in rawSpans {
            let startIso = ((s["start"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            guard let startMs = parseIso8601UtcMs(startIso) else { continue }
            guard let dur = strictDouble(s["duration"]), dur > 0.0 else { continue }
            let rawTier = ((s["tier"] as? String) ?? "ssd").trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            let tier = rawTier.isEmpty ? "ssd" : rawTier
            spans.append(RecordingSpan(startIso: startIso, durationSec: dur, tier: tier, startEpochMs: startMs))
        }
        spans.sort { $0.startEpochMs < $1.startEpochMs }
        return RecTimelineResult(
            reqId: ((msg["req_id"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
            channel: ((msg["channel"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
            date: ((msg["date"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
            ok: strictBool(msg["ok"]) ?? false,
            tzOffset: ((msg["tz_offset"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
            spans: spans,
            error: ((msg["error"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        )
    }

    static func parseRecMeta(_ msg: [String: Any]) -> RecMeta {
        let mimeRaw = ((msg["mime"] as? String) ?? "video/mp4").trimmingCharacters(in: .whitespacesAndNewlines)
        return RecMeta(
            reqId: ((msg["req_id"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
            channel: ((msg["channel"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
            startIso: ((msg["start"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
            durationSec: max(0.0, strictDouble(msg["duration"]) ?? 0.0),
            mime: mimeRaw.isEmpty ? "video/mp4" : mimeRaw,
            hasAudio: strictBool(msg["has_audio"]) ?? false,
            download: strictBool(msg["download"]) ?? false,
            chunkSize: max(1024, strictInt(msg["chunk_size"]) ?? 16384)
        )
    }

    static func parseFrpbFrame(_ data: Data) -> FrpbFrame? {
        guard data.count >= 6 else { return nil }
        let b0 = data[data.startIndex]
        let b1 = data[data.index(data.startIndex, offsetBy: 1)]
        let b2 = data[data.index(data.startIndex, offsetBy: 2)]
        let b3 = data[data.index(data.startIndex, offsetBy: 3)]
        guard b0 == 0x46, b1 == 0x52, b2 == 0x50, b3 == 0x42 else { return nil }
        let reqIdLen = Int(data[data.index(data.startIndex, offsetBy: 4)])
        guard (1...48).contains(reqIdLen) else { return nil }
        let payloadOffset = 5 + reqIdLen
        guard payloadOffset <= data.count else { return nil }
        let idStart = data.index(data.startIndex, offsetBy: 5)
        let idEnd = data.index(data.startIndex, offsetBy: payloadOffset)
        guard let reqId = String(data: data[idStart..<idEnd], encoding: .ascii),
              !reqId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            return nil
        }
        let payload = Data(data[idEnd...])
        return FrpbFrame(reqId: reqId, payload: payload)
    }

    static func parseShareItem(_ s: [String: Any]) -> ShareItem? {
        guard let shareId = s["share_id"] as? String, !shareId.isEmpty else { return nil }
        let explicitAllowRec = strictBool(s["allow_recordings"])
        let rawWindow = s["rec_window"] as? String
        let rawHours = strictInt(s["rec_window_hours"])
        let resolvedWindow = RecWindow.resolve(
            rawWindow: rawWindow,
            rawHours: rawHours,
            allowRecordings: explicitAllowRec,
            isOwner: false
        )
        let allowRec = (explicitAllowRec ?? resolvedWindow.allowRecordings) && resolvedWindow != .none
        let resolvedHours = allowRec ? (rawHours ?? resolvedWindow.hours) : 0
        let rawExpires = strictInt64(s["expires_at"])
        let expiresAtMs = rawExpires.flatMap { $0 > 0 ? $0 : nil }
        let scopeRaw = (s["scope"] as? String) ?? "view"
        let chRaw = (s["allowed_channels"] as? String) ?? "*"
        return ShareItem(
            shareId: shareId,
            recipientPrefix: (s["recipient_prefix"] as? String) ?? "",
            recipientHint: (s["recipient_hint"] as? String) ?? "",
            claimed: strictBool(s["claimed"]) ?? false,
            claimedPrefix: s["claimed_prefix"] as? String,
            claimedHint: (s["claimed_hint"] as? String) ?? "",
            scope: scopeRaw.isEmpty ? "view" : scopeRaw,
            allowedChannels: chRaw.isEmpty ? "*" : chRaw,
            allowOwnerVip: strictBool(s["allow_owner_vip"]) ?? false,
            allowRecordings: allowRec,
            recWindow: allowRec ? resolvedWindow : .none,
            recWindowHours: resolvedHours,
            expiresAtMs: expiresAtMs
        )
    }

    static func formatExpirySummary(
        _ expiresAtMs: Int64?,
        nowMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000.0)
    ) -> String {
        guard let exp = expiresAtMs, exp > 0 else { return "Until revoked" }
        let diffMs = exp - nowMs
        if diffMs <= 0 { return "Expired" }
        let totalHours = (diffMs + 3_599_999) / 3_600_000
        if totalHours < 24 {
            return "Expires in \(totalHours)h"
        } else if totalHours < 24 * 31 {
            return "Expires in \((totalHours + 23) / 24)d"
        } else {
            let d = Date(timeIntervalSince1970: Double(exp) / 1000.0)
            fmtLock.lock()
            shortDateFormatter.timeZone = TimeZone.current
            let s = shortDateFormatter.string(from: d)
            fmtLock.unlock()
            return "Expires \(s)"
        }
    }

    static func formatBytes(_ bytes: Int64) -> String {
        if bytes < 1024 { return "\(bytes) B" }
        if bytes < 1024 * 1024 {
            return String(format: "%.0f KB", locale: Locale(identifier: "en_US_POSIX"), Double(bytes) / 1024.0)
        }
        return String(format: "%.1f MB", locale: Locale(identifier: "en_US_POSIX"), Double(bytes) / (1024.0 * 1024.0))
    }

    static func friendlyError(_ errorCode: String, fallbackMsg: String = "") -> String {
        switch errorCode.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() {
        case "rec_window_exceeded": return "Outside your allowed recording history window"
        case "rec_forbidden": return "Recording access not permitted on this share"
        case "channel_not_allowed": return "Channel not permitted"
        case "publisher_offline": return "NVR offline"
        case "recordings_unsupported": return "Recordings unavailable on this device"
        case "rate_limited": return "Too fast — please wait a moment"
        default:
            let fb = fallbackMsg.trimmingCharacters(in: .whitespacesAndNewlines)
            if !fb.isEmpty { return fb }
            let clean = errorCode.trimmingCharacters(in: .whitespacesAndNewlines).replacingOccurrences(of: "_", with: " ")
            if clean.isEmpty { return "Recording request failed" }
            return clean.prefix(1).uppercased() + clean.dropFirst()
        }
    }
}

enum ShareScope: String, CaseIterable, Equatable, Hashable {
    case view = "view"
    case viewAudio = "view_audio"
    case viewPtz = "view_ptz"
    case viewAudioPtz = "view_audio_ptz"

    var label: String {
        switch self {
        case .view: return "Video Only"
        case .viewAudio: return "Video + Audio"
        case .viewPtz: return "Video + PTZ"
        case .viewAudioPtz: return "Video + Audio + PTZ"
        }
    }

    var allowsAudio: Bool {
        self == .viewAudio || self == .viewAudioPtz
    }

    var allowsPtz: Bool {
        self == .viewPtz || self == .viewAudioPtz
    }

    static func fromWire(_ raw: String?) -> ShareScope {
        switch raw?.trimmingCharacters(in: .whitespacesAndNewlines) {
        case "view_audio": return .viewAudio
        case "view_ptz": return .viewPtz
        case "view_audio_ptz": return .viewAudioPtz
        default: return .view
        }
    }

    static func displayLabel(_ scope: String?) -> String {
        switch scope?.trimmingCharacters(in: .whitespacesAndNewlines) {
        case "owner": return "Owner"
        case "view_audio": return ShareScope.viewAudio.label
        case "view_ptz": return ShareScope.viewPtz.label
        case "view_audio_ptz": return ShareScope.viewAudioPtz.label
        default: return ShareScope.view.label
        }
    }

    static func allowsPtz(scope: String?, role: String? = nil) -> Bool {
        return role == "owner" || scope == "owner" || scope == "view_ptz" || scope == "view_audio_ptz"
    }
}

enum PtzDirection: String, CaseIterable, Equatable {
    case left = "left"
    case right = "right"
    case up = "up"
    case down = "down"
    case upLeft = "up_left"
    case upRight = "up_right"
    case downLeft = "down_left"
    case downRight = "down_right"
}

enum PtzSpeed: Double, CaseIterable, Identifiable, Equatable {
    case slow = 0.3
    case normal = 0.6
    case fast = 1.0

    var id: Double { rawValue }

    var label: String {
        switch self {
        case .slow: return "Slow"
        case .normal: return "Normal"
        case .fast: return "Fast"
        }
    }
}

struct PtzCaps: Equatable {
    let ptz: Bool
    let presets: Int
    let home: Bool
    let setHome: Bool
    let calibrate: Bool
    let absRel: Bool

    init(
        ptz: Bool = false,
        presets: Int = 0,
        home: Bool = true,
        setHome: Bool = false,
        calibrate: Bool = false,
        absRel: Bool = false
    ) {
        self.ptz = ptz
        self.presets = presets
        self.home = home
        self.setHome = setHome
        self.calibrate = calibrate
        self.absRel = absRel
    }
}

struct PtzPreset: Identifiable, Equatable {
    var id: Int { token }
    let token: Int
    let name: String
    let pan: Double
    let tilt: Double

    init(token: Int, name: String, pan: Double = 0.0, tilt: Double = 0.0) {
        self.token = token
        self.name = name
        self.pan = pan
        self.tilt = tilt
    }
}

struct PtzResult: Equatable {
    let reqId: String
    let channel: String
    let action: String
    let ok: Bool
    let error: String
    let msg: String
    let pan: Double?
    let tilt: Double?
    let calibrating: Bool?
    let token: Int?
    let presets: [PtzPreset]?
}

struct EffectivePtzCaps: Equatable {
    let supported: Bool
    let presetsCount: Int
    let home: Bool
    let setHome: Bool
    let calibrate: Bool
    let absRel: Bool

    init(
        supported: Bool = false,
        presetsCount: Int = 0,
        home: Bool = false,
        setHome: Bool = false,
        calibrate: Bool = false,
        absRel: Bool = false
    ) {
        self.supported = supported
        self.presetsCount = presetsCount
        self.home = home
        self.setHome = setHome
        self.calibrate = calibrate
        self.absRel = absRel
    }
}

struct PtzUIState: Equatable {
    var pan: Double? = nil
    var tilt: Double? = nil
    var calibrating: Bool = false
    var presets: [PtzPreset] = []
    var activeDir: PtzDirection? = nil
    var statusNotice: String? = nil
    var noticeIsError: Bool = false
    var noticeSeq: UInt64 = 0

    var formattedPosition: String? {
        guard let p = pan, let t = tilt else { return nil }
        return String(format: "Pan %+.2f · Tilt %+.2f", locale: Locale(identifier: "en_US_POSIX"), p, t)
    }
}

enum PtzProtocol {
    static let defaultMoveTimeoutMs = 1800
    static let moveHeartbeatIntervalNs: UInt64 = 900_000_000
    static let maxPresets = 8

    static let validActions: Set<String> = [
        "move",
        "stop",
        "home",
        "set_home",
        "abs",
        "rel",
        "preset_list",
        "preset_goto",
        "preset_set",
        "preset_remove",
        "status",
        "calibrate",
        "calibrate_abort",
    ]

    private static func strictBool(_ raw: Any?) -> Bool? {
        guard let num = raw as? NSNumber else { return nil }
        guard CFGetTypeID(num) == CFBooleanGetTypeID() else { return nil }
        return num.boolValue
    }

    private static func strictDouble(_ raw: Any?) -> Double? {
        if let str = raw as? String, let d = Double(str), d.isFinite {
            return d
        }
        guard let num = raw as? NSNumber, CFGetTypeID(num) != CFBooleanGetTypeID() else { return nil }
        let d = num.doubleValue
        return d.isFinite ? d : nil
    }

    private static func strictInt(_ raw: Any?) -> Int? {
        guard let num = raw as? NSNumber, CFGetTypeID(num) != CFBooleanGetTypeID() else { return nil }
        let d = num.doubleValue
        guard d.isFinite, d >= -1_000_000_000.0, d <= 1_000_000_000.0, d.rounded(.towardZero) == d else {
            return nil
        }
        return Int(d)
    }

    private static func round2(_ v: Double) -> Double {
        (v * 100.0).rounded() / 100.0
    }

    private static func round3(_ v: Double) -> Double {
        (v * 1000.0).rounded() / 1000.0
    }

    static func resolveCanPtz(role: String, scope: String, explicitCanPtz: Bool? = nil) -> Bool {
        if let explicit = explicitCanPtz { return explicit }
        return ShareScope.allowsPtz(scope: scope, role: role)
    }

    static func parseCameraItem(_ c: [String: Any]) -> CameraItem? {
        guard let id = c["cam_id"] as? String, !id.isEmpty else { return nil }
        let roleRaw = (c["role"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let role = roleRaw.isEmpty ? "owner" : roleRaw
        let defaultScope = role == "owner" ? "owner" : "view"
        let scopeRaw = (c["scope"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let scope = scopeRaw.isEmpty ? defaultScope : scopeRaw
        let isOwner = role == "owner" || scope == "owner"
        let explicitCanPtz = strictBool(c["can_ptz"])
        let explicitAllowRec = strictBool(c["allow_recordings"])
        let rawRecWindow = (c["rec_window"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
        let rawRecHours = strictInt(c["rec_window_hours"])
        let resolvedWindow = RecWindow.resolve(
            rawWindow: (rawRecWindow?.isEmpty == false) ? rawRecWindow : nil,
            rawHours: rawRecHours,
            allowRecordings: explicitAllowRec,
            isOwner: isOwner
        )
        let allowRec = (explicitAllowRec ?? (isOwner || resolvedWindow.allowRecordings)) && resolvedWindow != .none
        let resolvedHours = allowRec ? (rawRecHours ?? resolvedWindow.hours) : 0
        let labelRaw = (c["label"] as? String) ?? ""
        let modesRaw = (c["stream_modes"] as? String) ?? ""
        let chRaw = (c["allowed_channels"] as? String) ?? ""
        return CameraItem(
            camId: id,
            label: labelRaw.isEmpty ? "Camera" : labelRaw,
            role: role,
            scope: scope,
            streamModes: modesRaw.isEmpty ? "webrtc" : modesRaw,
            allowedChannels: chRaw.isEmpty ? "*" : chRaw,
            online: strictBool(c["online"]) ?? false,
            canPtz: resolveCanPtz(role: role, scope: scope, explicitCanPtz: explicitCanPtz),
            allowRecordings: allowRec,
            recWindow: allowRec ? resolvedWindow : .none,
            recWindowHours: resolvedHours
        )
    }

    static func parseNvrChannels(_ raw: [[String: Any]]) -> [NvrChannel] {
        raw.compactMap { c in
            guard let name = (c["name"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
                  !name.isEmpty else { return nil }
            return NvrChannel(
                name: name,
                res: (c["res"] as? String) ?? "",
                online: strictBool(c["online"]) ?? true,
                audio: strictBool(c["audio"]) ?? false,
                ptz: strictBool(c["ptz"]) ?? false,
                ptzPresets: strictBool(c["ptz_presets"]) ?? false,
                ptzCal: strictBool(c["ptz_cal"]) ?? false,
                recording: strictBool(c["recording"]) ?? false,
                streamRole: ((c["stream_role"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            )
        }
    }

    static func parsePtzCaps(_ msg: [String: Any]) -> PtzCaps {
        let presets = max(0, min(32, strictInt(msg["presets"]) ?? 0))
        let home = strictBool(msg["home"]) ?? true
        return PtzCaps(
            ptz: strictBool(msg["ptz"]) ?? false,
            presets: presets,
            home: home,
            setHome: strictBool(msg["set_home"]) ?? false,
            calibrate: strictBool(msg["calibrate"]) ?? false,
            absRel: strictBool(msg["abs_rel"]) ?? false
        )
    }

    static func parsePtzResult(_ msg: [String: Any]) -> PtzResult {
        var presets: [PtzPreset]? = nil
        if let rawPresets = msg["presets"] as? [[String: Any]] {
            var byToken: [Int: PtzPreset] = [:]
            for p in rawPresets {
                guard let tok = strictInt(p["token"]), (1...maxPresets).contains(tok) else { continue }
                let rawName = (p["name"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
                let name = rawName.isEmpty ? "Preset \(tok)" : rawName
                let pan = strictDouble(p["pan"]) ?? 0.0
                let tilt = strictDouble(p["tilt"]) ?? 0.0
                byToken[tok] = PtzPreset(token: tok, name: name, pan: pan, tilt: tilt)
                if byToken.count >= maxPresets { break }
            }
            presets = byToken.values.sorted { $0.token < $1.token }
        }
        let rawTok = strictInt(msg["token"])
        let token = rawTok.flatMap { (1...maxPresets).contains($0) ? $0 : nil }
        return PtzResult(
            reqId: ((msg["req_id"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
            channel: ((msg["channel"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
            action: ((msg["action"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
            ok: strictBool(msg["ok"]) ?? false,
            error: ((msg["error"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
            msg: ((msg["msg"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
            pan: strictDouble(msg["pan"]),
            tilt: strictDouble(msg["tilt"]),
            calibrating: strictBool(msg["calibrating"]),
            token: token,
            presets: presets
        )
    }

    static func resolveEffectiveCaps(
        channels: [NvrChannel],
        activeChannel: String,
        directCaps: PtzCaps?
    ) -> EffectivePtzCaps {
        if !channels.isEmpty {
            guard let ch = channels.first(where: { $0.name == activeChannel }), ch.ptz else {
                return EffectivePtzCaps()
            }
            return EffectivePtzCaps(
                supported: true,
                presetsCount: ch.ptzPresets ? maxPresets : 0,
                home: true,
                setHome: true,
                calibrate: ch.ptzCal,
                absRel: true
            )
        }
        guard let c = directCaps, c.ptz else {
            return EffectivePtzCaps()
        }
        return EffectivePtzCaps(
            supported: true,
            presetsCount: max(0, min(maxPresets, c.presets)),
            home: c.home,
            setHome: c.setHome,
            calibrate: c.calibrate,
            absRel: c.absRel
        )
    }

    static func buildCommandPayload(
        action: String,
        reqId: String,
        channel: String? = nil,
        dir: PtzDirection? = nil,
        speed: Double? = nil,
        timeoutMs: Int? = nil,
        token: Int? = nil,
        pan: Double? = nil,
        tilt: Double? = nil,
        dx: Double? = nil,
        dy: Double? = nil
    ) -> [String: Any]? {
        guard validActions.contains(action) else { return nil }
        var obj: [String: Any] = [
            "type": "ptz",
            "action": action,
        ]
        let cleanReq = reqId.trimmingCharacters(in: .whitespacesAndNewlines)
        if !cleanReq.isEmpty {
            obj["req_id"] = cleanReq
        }
        let cleanCh = (channel ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if !cleanCh.isEmpty {
            obj["channel"] = cleanCh
        }
        switch action {
        case "move":
            guard let d = dir else { return nil }
            obj["dir"] = d.rawValue
            obj["speed"] = round2(max(0.1, min(1.0, speed ?? PtzSpeed.normal.rawValue)))
            obj["timeout_ms"] = max(300, min(2500, timeoutMs ?? defaultMoveTimeoutMs))
        case "home":
            obj["speed"] = round2(max(0.1, min(1.0, speed ?? 0.8)))
        case "abs":
            guard let p = pan, let t = tilt, p.isFinite, t.isFinite else { return nil }
            obj["pan"] = round3(max(-1.0, min(1.0, p)))
            obj["tilt"] = round3(max(-1.0, min(1.0, t)))
            obj["speed"] = round2(max(0.1, min(1.0, speed ?? 0.8)))
        case "rel":
            guard let x = dx, let y = dy, x.isFinite, y.isFinite else { return nil }
            obj["dx"] = round3(max(-1.0, min(1.0, x)))
            obj["dy"] = round3(max(-1.0, min(1.0, y)))
            obj["speed"] = round2(max(0.1, min(1.0, speed ?? PtzSpeed.normal.rawValue)))
        case "preset_goto":
            guard let tok = token, (1...maxPresets).contains(tok) else { return nil }
            obj["token"] = tok
            obj["speed"] = round2(max(0.1, min(1.0, speed ?? 0.8)))
        case "preset_remove":
            guard let tok = token, (1...maxPresets).contains(tok) else { return nil }
            obj["token"] = tok
        case "preset_set":
            if let tok = token {
                guard (1...maxPresets).contains(tok) else { return nil }
                obj["token"] = tok
            }
        default:
            break
        }
        return obj
    }

    static func friendlyError(_ errorCode: String, fallbackMsg: String = "") -> String {
        switch errorCode.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() {
        case "calibrating": return "Camera is calibrating…"
        case "ptz_forbidden": return "PTZ permission denied"
        case "owner_only": return "Owner permission required"
        case "camera_unreachable": return "Camera unreachable"
        case "publisher_offline": return "Camera offline"
        case "rate_limited": return "Too fast — rate limited"
        case "channel_not_allowed": return "Channel not permitted"
        case "invalid_token": return "Invalid preset slot"
        case "preset_not_found": return "Preset slot is empty"
        case "unsupported", "ptz_unsupported": return "PTZ unsupported on this channel"
        default:
            let fb = fallbackMsg.trimmingCharacters(in: .whitespacesAndNewlines)
            if !fb.isEmpty { return fb }
            let clean = errorCode.trimmingCharacters(in: .whitespacesAndNewlines).replacingOccurrences(of: "_", with: " ")
            if clean.isEmpty { return "PTZ command failed" }
            return clean.prefix(1).uppercased() + clean.dropFirst()
        }
    }
}

struct OtpGateResult: Equatable {
    let challenge: String
    let difficulty: Int
    let turnstileSiteKey: String?
    let spikeActive: Bool
}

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
    let canPtz: Bool
    let allowRecordings: Bool
    let recWindow: RecWindow
    let recWindowHours: Int

    init(
        camId: String,
        label: String,
        role: String,
        scope: String,
        streamModes: String,
        allowedChannels: String,
        online: Bool,
        canPtz: Bool? = nil,
        allowRecordings: Bool? = nil,
        recWindow: RecWindow? = nil,
        recWindowHours: Int? = nil
    ) {
        self.camId = camId
        self.label = label
        self.role = role
        self.scope = scope
        self.streamModes = streamModes
        self.allowedChannels = allowedChannels
        self.online = online
        self.canPtz = canPtz ?? ShareScope.allowsPtz(scope: scope, role: role)
        let owner = role == "owner" || scope == "owner"
        let resolvedWin = recWindow ?? (owner ? .all : (allowRecordings == true ? .all : .none))
        let resolvedAllow = (allowRecordings ?? (owner || resolvedWin.allowRecordings)) && resolvedWin != .none
        self.allowRecordings = resolvedAllow
        self.recWindow = resolvedAllow ? resolvedWin : .none
        self.recWindowHours = resolvedAllow ? (recWindowHours ?? resolvedWin.hours) : 0
    }

    var isOwner: Bool { role == "owner" || scope == "owner" }
    var isNvr: Bool { streamModes.contains("nvr") }
    var supportsWebRtc: Bool { streamModes.contains("webrtc") }
    var supportsRecordingsDevice: Bool { isNvr || streamModes.contains("rec") }
    var canAccessRecordings: Bool {
        supportsRecordingsDevice && (isOwner || (allowRecordings && recWindow != .none))
    }
}

struct NvrChannel: Identifiable, Equatable, Codable {
    var id: String { name }
    let name: String
    let res: String
    let online: Bool
    let audio: Bool
    let ptz: Bool
    let ptzPresets: Bool
    let ptzCal: Bool
    let recording: Bool
    let streamRole: String

    enum CodingKeys: String, CodingKey {
        case name
        case res
        case online
        case audio
        case ptz
        case ptzPresets = "ptz_presets"
        case ptzCal = "ptz_cal"
        case recording
        case streamRole = "stream_role"
    }

    init(
        name: String,
        res: String = "",
        online: Bool = true,
        audio: Bool = false,
        ptz: Bool = false,
        ptzPresets: Bool = false,
        ptzCal: Bool = false,
        recording: Bool = false,
        streamRole: String = ""
    ) {
        self.name = name
        self.res = res
        self.online = online
        self.audio = audio
        self.ptz = ptz
        self.ptzPresets = ptzPresets
        self.ptzCal = ptzCal
        self.recording = recording
        self.streamRole = streamRole
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.name = try c.decode(String.self, forKey: .name)
        self.res = try c.decodeIfPresent(String.self, forKey: .res) ?? ""
        self.online = try c.decodeIfPresent(Bool.self, forKey: .online) ?? true
        self.audio = try c.decodeIfPresent(Bool.self, forKey: .audio) ?? false
        self.ptz = try c.decodeIfPresent(Bool.self, forKey: .ptz) ?? false
        self.ptzPresets = try c.decodeIfPresent(Bool.self, forKey: .ptzPresets) ?? false
        self.ptzCal = try c.decodeIfPresent(Bool.self, forKey: .ptzCal) ?? false
        self.recording = try c.decodeIfPresent(Bool.self, forKey: .recording) ?? false
        self.streamRole = try c.decodeIfPresent(String.self, forKey: .streamRole) ?? ""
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
    let allowRecordings: Bool
    let recWindow: RecWindow
    let recWindowHours: Int
    let expiresAtMs: Int64?

    init(
        shareId: String,
        recipientPrefix: String,
        recipientHint: String,
        claimed: Bool,
        claimedPrefix: String?,
        claimedHint: String,
        scope: String,
        allowedChannels: String,
        allowOwnerVip: Bool,
        allowRecordings: Bool = false,
        recWindow: RecWindow = .none,
        recWindowHours: Int = 0,
        expiresAtMs: Int64? = nil
    ) {
        self.shareId = shareId
        self.recipientPrefix = recipientPrefix
        self.recipientHint = recipientHint
        self.claimed = claimed
        self.claimedPrefix = claimedPrefix
        self.claimedHint = claimedHint
        self.scope = scope
        self.allowedChannels = allowedChannels
        self.allowOwnerVip = allowOwnerVip
        self.allowRecordings = allowRecordings
        self.recWindow = recWindow
        self.recWindowHours = recWindowHours
        self.expiresAtMs = expiresAtMs
    }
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

    private static func matchesRegex(_ value: String, pattern: String) -> Bool {
        guard let range = value.range(of: pattern, options: .regularExpression) else { return false }
        return range == value.startIndex..<value.endIndex
    }

    static func isValidCamId(_ camId: String) -> Bool {
        matchesRegex(camId, pattern: "^[0-9a-f]{16,64}$")
    }

    static func isValidShareId(_ shareId: String) -> Bool {
        matchesRegex(shareId, pattern: "^[0-9a-f]{12,64}$")
    }

    static func isValidServerUrl(_ raw: String) -> Bool {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty,
              trimmed.rangeOfCharacter(from: .whitespacesAndNewlines) == nil,
              trimmed.rangeOfCharacter(from: .controlCharacters) == nil,
              let comps = URLComponents(string: trimmed),
              comps.scheme?.lowercased() == "https",
              let host = comps.host, !host.isEmpty,
              comps.user == nil, comps.password == nil,
              comps.query == nil, comps.fragment == nil else {
            return false
        }
        return true
    }

    static func isValidRtspUrl(_ raw: String, allowEmpty: Bool = false) -> Bool {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.isEmpty { return allowEmpty }
        guard trimmed.rangeOfCharacter(from: .whitespacesAndNewlines) == nil,
              trimmed.rangeOfCharacter(from: .controlCharacters) == nil else {
            return false
        }
        let lower = trimmed.lowercased()
        let afterScheme: Substring
        if lower.hasPrefix("rtsp://") {
            afterScheme = trimmed.dropFirst(7)
        } else if lower.hasPrefix("rtsps://") {
            afterScheme = trimmed.dropFirst(8)
        } else {
            return false
        }
        let stopChars = CharacterSet(charactersIn: "/?#")
        let authority: String
        if let stopIdx = afterScheme.rangeOfCharacter(from: stopChars)?.lowerBound {
            authority = String(afterScheme[..<stopIdx])
        } else {
            authority = String(afterScheme)
        }
        let hostPort: String
        if let atIdx = authority.lastIndex(of: "@") {
            hostPort = String(authority[authority.index(after: atIdx)...])
        } else {
            hostPort = authority
        }
        guard !hostPort.isEmpty else { return false }
        if hostPort.hasPrefix("[") {
            guard let endIdx = hostPort.firstIndex(of: "]"),
                  hostPort.distance(from: hostPort.startIndex, to: endIdx) > 1 else {
                return false
            }
            return true
        }
        let host = hostPort.split(separator: ":", maxSplits: 1, omittingEmptySubsequences: false).first.map(String.init) ?? ""
        return !host.isEmpty
    }

    static func maskRtspPassword(_ raw: String) -> String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let schemeRange = trimmed.range(of: "://") else { return trimmed }
        let afterScheme = trimmed[schemeRange.upperBound...]
        let stopChars = CharacterSet(charactersIn: "/?#")
        let authority: Substring
        let suffix: Substring
        if let stopIdx = afterScheme.rangeOfCharacter(from: stopChars)?.lowerBound {
            authority = afterScheme[..<stopIdx]
            suffix = afterScheme[stopIdx...]
        } else {
            authority = afterScheme
            suffix = ""
        }
        guard let atIdx = authority.lastIndex(of: "@") else { return trimmed }
        let userInfo = authority[..<atIdx]
        let hostPart = authority[authority.index(after: atIdx)...]
        let maskedUserInfo: String
        if let colonIdx = userInfo.firstIndex(of: ":") {
            maskedUserInfo = String(userInfo[...colonIdx]) + "••••"
        } else {
            maskedUserInfo = String(userInfo)
        }
        return String(trimmed[..<schemeRange.upperBound]) + maskedUserInfo + "@" + String(hostPart) + String(suffix)
    }

    static func parseQrCode(_ raw: String) -> (kind: String, code: String) {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return ("invalid", "") }

        if trimmed.contains("://") {
            guard let comps = URLComponents(string: trimmed),
                  comps.scheme?.lowercased() == "https",
                  comps.host?.lowercased() == "fuss-cam.us",
                  (comps.port == nil || comps.port == 443),
                  let rawFrag = comps.percentEncodedFragment else {
                return ("invalid", "")
            }
            let kind: String
            let rawVal: Substring
            if rawFrag.hasPrefix("claim=") {
                kind = "claim"
                rawVal = rawFrag.dropFirst(6)
            } else if rawFrag.hasPrefix("share=") {
                kind = "share"
                rawVal = rawFrag.dropFirst(6)
            } else {
                return ("invalid", "")
            }
            let beforeAmp = rawVal.split(separator: "&", maxSplits: 1, omittingEmptySubsequences: false).first.map(String.init) ?? ""
            guard let decoded = beforeAmp.removingPercentEncoding?.trimmingCharacters(in: .whitespacesAndNewlines),
                  matchesRegex(decoded, pattern: "^[A-Za-z0-9-]{6,24}$") else {
                return ("invalid", "")
            }
            return (kind, decoded)
        }

        if matchesRegex(trimmed, pattern: "^[A-Za-z0-9-]{6,24}$") {
            return ("raw", trimmed)
        }
        return ("invalid", "")
    }

    static func boundedBackoffSeconds(attempt: Int) -> Double {
        let clamped = max(0, min(4, attempt))
        return min(20.0, Double(2 << clamped))
    }
}

// MARK: - UDCP v1 Unified Device Control Protocol Models

struct UdcpControls: Equatable {
    var chime: Bool = false
    var siren: Bool = false
    var floodlight: Bool = false
    var irMode: [String] = []
    var frontLed: [String] = []
    var aiDetect: Bool = false
    var speakIp: Bool = false
    var ptz: Bool = false
    var talk: Bool = false
    var bleSetup: Bool = false
    var snapshot: Bool = false
    var otaStatus: Bool = false
    var reboot: Bool = false
    var factoryReset: Bool = false
}

struct UdcpDeviceCaps: Equatable {
    var proto: String = "udcp/1"
    var channel: String = ""
    var deviceClass: String = "camera"
    var platform: String = ""
    var model: String = ""
    var firmware: String = ""
    var features: [String] = []
    var controls: UdcpControls = UdcpControls()
}

struct UdcpDeviceState: Equatable {
    var channel: String = ""
    var ts: Int64 = 0
    var deviceClass: String? = nil
    var irMode: String? = nil
    var frontLed: String? = nil
    var floodlight: Bool? = nil
    var siren: Bool? = nil
    var aiDetect: Bool? = nil
    var speakIp: Bool? = nil
    var bleSetup: Bool? = nil
    var batteryPct: Int? = nil
    var charging: Bool? = nil
    var wifiRssi: Int? = nil
    var lteRssi: Int? = nil
    var lteCarrier: String? = nil
    var storagePct: Int? = nil
    var uptimeSec: Int64? = nil
}

struct UdcpCtrlResult: Equatable {
    var reqId: String = ""
    var channel: String = ""
    var action: String = ""
    var ok: Bool = false
    var error: String = ""
    var msg: String = ""
    var state: UdcpDeviceState? = nil
}

struct UdcpCamEvent: Identifiable, Equatable {
    var id: String
    var ts: Int64
    var iso: String
    var channel: String
    var event: String
    var detail: String
    var clipHint: String
}

enum UdcpProtocol {
    static let protoVersion = "udcp/1"

    static func parseDeviceCaps(_ msg: [String: Any]) -> UdcpDeviceCaps {
        let c = (msg["controls"] as? [String: Any]) ?? [:]
        let feats = (msg["features"] as? [String]) ?? []
        return UdcpDeviceCaps(
            proto: (msg["proto"] as? String) ?? protoVersion,
            channel: ((msg["channel"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
            deviceClass: ((msg["device_class"] as? String) ?? "camera").trimmingCharacters(in: .whitespacesAndNewlines).lowercased(),
            platform: ((msg["platform"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
            model: ((msg["model"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
            firmware: ((msg["firmware"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
            features: feats,
            controls: UdcpControls(
                chime: (c["chime"] as? Bool) ?? false,
                siren: (c["siren"] as? Bool) ?? false,
                floodlight: (c["floodlight"] as? Bool) ?? false,
                irMode: (c["ir_mode"] as? [String]) ?? [],
                frontLed: (c["front_led"] as? [String]) ?? [],
                aiDetect: (c["ai_detect"] as? Bool) ?? false,
                speakIp: (c["speak_ip"] as? Bool) ?? false,
                ptz: (c["ptz"] as? Bool) ?? false,
                talk: (c["talk"] as? Bool) ?? false,
                bleSetup: (c["ble_setup"] as? Bool) ?? false,
                snapshot: (c["snapshot"] as? Bool) ?? false,
                otaStatus: (c["ota_status"] as? Bool) ?? false,
                reboot: (c["reboot"] as? Bool) ?? false,
                factoryReset: (c["factory_reset"] as? Bool) ?? false
            )
        )
    }

    static func parseDeviceState(_ msg: [String: Any]) -> UdcpDeviceState {
        UdcpDeviceState(
            channel: ((msg["channel"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
            ts: (msg["ts"] as? NSNumber)?.int64Value ?? 0,
            deviceClass: (msg["device_class"] as? String),
            irMode: (msg["ir_mode"] as? String),
            frontLed: (msg["front_led"] as? String),
            floodlight: (msg["floodlight"] as? Bool),
            siren: (msg["siren"] as? Bool),
            aiDetect: (msg["ai_detect"] as? Bool),
            speakIp: (msg["speak_ip"] as? Bool),
            bleSetup: (msg["ble_setup"] as? Bool),
            batteryPct: (msg["battery_pct"] as? NSNumber)?.intValue,
            charging: (msg["charging"] as? Bool),
            wifiRssi: (msg["wifi_rssi"] as? NSNumber)?.intValue,
            lteRssi: (msg["lte_rssi"] as? NSNumber)?.intValue,
            lteCarrier: (msg["lte_carrier"] as? String),
            storagePct: (msg["storage_pct"] as? NSNumber)?.intValue,
            uptimeSec: (msg["uptime_sec"] as? NSNumber)?.int64Value
        )
    }

    static func parseCtrlResult(_ msg: [String: Any]) -> UdcpCtrlResult {
        let stObj = msg["state"] as? [String: Any]
        return UdcpCtrlResult(
            reqId: (msg["req_id"] as? String) ?? "",
            channel: ((msg["channel"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
            action: (msg["action"] as? String) ?? "",
            ok: (msg["ok"] as? Bool) ?? false,
            error: (msg["error"] as? String) ?? "",
            msg: (msg["msg"] as? String) ?? "",
            state: stObj.map { parseDeviceState($0) }
        )
    }

    static func parseCamEvent(_ msg: [String: Any]) -> UdcpCamEvent {
        UdcpCamEvent(
            id: (msg["id"] as? String) ?? UUID().uuidString,
            ts: (msg["ts"] as? NSNumber)?.int64Value ?? 0,
            iso: (msg["iso"] as? String) ?? "",
            channel: ((msg["channel"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
            event: ((msg["event"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
            detail: ((msg["detail"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
            clipHint: ((msg["clip_hint"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        )
    }

    static func buildCtrlPayload(action: String, reqId: String, channel: String = "", params: [String: Any] = [:]) -> [String: Any] {
        var obj: [String: Any] = [
            "type": "device_ctrl",
            "req_id": reqId,
            "action": action,
            "params": params,
        ]
        if !channel.isEmpty { obj["channel"] = channel }
        return obj
    }

    static func deviceClassLabel(_ deviceClass: String) -> String {
        switch deviceClass.lowercased() {
        case "doorbell": return "Doorbell"
        case "lightbulb": return "4G Bulb"
        case "nvr": return "NVR Hub"
        default: return "Camera"
        }
    }

    static func friendlyError(_ error: String, fallback: String = "") -> String {
        switch error {
        case "ctrl_forbidden": return "Control permission not enabled on this share"
        case "owner_only": return "Owner permission required"
        case "ctrl_unsupported": return "Control not supported on this device"
        case "confirm_required": return "Explicit RESET confirmation required"
        case "channel_not_allowed": return "Channel not permitted on this share"
        case "rate_limited": return "Too fast — control rate limited"
        case "publisher_offline": return "Device is currently offline"
        case "camera_unreachable": return "Device did not respond"
        default: return fallback.isEmpty ? "Control failed" : fallback
        }
    }
}
