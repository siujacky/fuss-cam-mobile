import CryptoKit
import Foundation

/// Native Swift CryptoKit SHA-256 Proof-of-Work solver matching fuss-cam.us Anubis gate.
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

    static func solve(challenge: String, difficulty: Int) async -> String {
        let targetBits = max(1, min(24, difficulty))
        return await Task.detached(priority: .userInitiated) {
            let prefix = "\(challenge):"
            var n: UInt64 = 0
            while !Task.isCancelled {
                let candidate = prefix + String(n)
                let digest = SHA256.hash(data: Data(candidate.utf8))
                if countLeadingZeroBits(digest) >= targetBits {
                    return String(n)
                }
                n &+= 1
            }
            return "0"
        }.value
    }
}
