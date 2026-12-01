package us.fusscam.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Multi-core native SHA-256 Proof-of-Work solver matching fuss-cam.us Anubis gate:
 * finds integer nonce where SHA-256("$challenge:$nonce") has >= difficulty leading zero bits.
 */
object AnubisPowSolver {
    fun countLeadingZeroBits(bytes: ByteArray): Int {
        var bits = 0
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            if (v == 0) {
                bits += 8
                continue
            }
            var mask = 0x80
            while (mask > 0 && (v and mask) == 0) {
                bits++
                mask = mask shr 1
            }
            break
        }
        return bits
    }

    suspend fun solve(challenge: String, difficulty: Int): String = coroutineScope {
        val targetBits = difficulty.coerceIn(1, 24)
        val workers = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
        val found = AtomicBoolean(false)
        val result = AtomicReference<String?>(null)
        val prefix = "$challenge:"

        val jobs = (0 until workers).map { workerIdx ->
            async(Dispatchers.Default) {
                val md = MessageDigest.getInstance("SHA-256")
                var n = workerIdx.toLong()
                while (isActive && !found.get()) {
                    md.reset()
                    val digest = md.digest((prefix + n.toString()).toByteArray(Charsets.UTF_8))
                    if (countLeadingZeroBits(digest) >= targetBits) {
                        if (found.compareAndSet(false, true)) {
                            result.set(n.toString())
                        }
                        break
                    }
                    n += workers
                }
            }
        }
        jobs.forEach { it.await() }
        result.get() ?: error("PoW cancelled before finding nonce")
    }
}
