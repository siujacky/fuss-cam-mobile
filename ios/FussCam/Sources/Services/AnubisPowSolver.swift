import CryptoKit
import Foundation

/// Multi-core native Swift CryptoKit SHA-256 Proof-of-Work solver matching fuss-cam.us Anubis gate.
/// Parallelizes across up to 4 tasks with structured cancellation (throws CancellationError on cancel).
enum AnubisPowSolver {
    static func countLeadingZeroBits(_ data: some Sequence<UInt8>) -> Int {
        var bits = 0
        for byte in data {
            if byte == 0 {
                bits += 8
                continue
            }
            var mask: UInt8 = 0x80
            while mask > 0 && (byte & mask) == 0 {
                bits += 1
                mask >>= 1
            }
            break
        }
        return bits
    }

    static func solve(challenge: String, difficulty: Int) async throws -> String {
        let targetBits = max(1, min(24, difficulty))
        let workers = max(1, min(4, ProcessInfo.processInfo.activeProcessorCount))
        let prefix = "\(challenge):"
        let step = UInt64(workers)

        try Task.checkCancellation()

        return try await withThrowingTaskGroup(of: String.self) { group in
            for workerIdx in 0..<workers {
                group.addTask(priority: .userInitiated) {
                    var n = UInt64(workerIdx)
                    while !Task.isCancelled {
                        let candidate = prefix + String(n)
                        let digest = SHA256.hash(data: Data(candidate.utf8))
                        if countLeadingZeroBits(digest) >= targetBits {
                            return String(n)
                        }
                        n &+= step
                    }
                    throw CancellationError()
                }
            }
            guard let winner = try await group.next() else {
                throw CancellationError()
            }
            group.cancelAll()
            return winner
        }
    }
}
