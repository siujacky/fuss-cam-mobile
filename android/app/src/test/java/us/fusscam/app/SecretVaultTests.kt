package us.fusscam.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import us.fusscam.app.data.AesGcmValueCipher
import us.fusscam.app.data.KeyValueFile
import us.fusscam.app.data.SecretVault
import us.fusscam.app.data.StorageKeyPolicy
import us.fusscam.app.data.StorageKeySource
import us.fusscam.app.data.ValueCipher
import us.fusscam.app.data.openWithRetry
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class SecretVaultTests {

    /** Stands in for the SharedPreferences file. */
    private class MemoryFile(val map: MutableMap<String, String> = LinkedHashMap()) : KeyValueFile {
        override fun names(): Set<String> = map.keys.toSet()
        override fun get(name: String): String? = map[name]
        override fun put(name: String, value: String) { map[name] = value }
        override fun remove(name: String) { map.remove(name) }
    }

    private fun newKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    /** The real envelope code, with a key that lives in the test instead of the Android Keystore. */
    private fun realCipher(key: SecretKey = newKey()): ValueCipher = AesGcmValueCipher { key }

    @Test
    fun secretVaultRoundTripsAndNeverStoresPlainText() {
        val file = MemoryFile()
        val key = newKey()
        val vault = SecretVault.open(file, realCipher(key))
        vault.put("token", "abc")
        assertEquals("abc", vault.get("token"))
        assertEquals("", vault.get("missing"))

        val stored = file.map.getValue("token")
        assertTrue(stored.startsWith("v1:"))
        assertFalse(stored.contains("abc"))

        // What was written can be read back after a restart, with the same key.
        assertEquals("abc", SecretVault.open(file, realCipher(key)).get("token"))

        // An empty value is a removal.
        vault.put("token", "")
        assertEquals("", vault.get("token"))
        assertNull(file.map["token"])
    }

    @Test
    fun secretVaultDropsOnlyTheEntryThatIsCorrupt() {
        val file = MemoryFile()
        val key = newKey()
        SecretVault.open(file, realCipher(key)).put("token", "abc")
        // The token's text under another name: values are bound to the name they were stored under.
        file.map["user_hash"] = file.map.getValue("token")
        file.map["x"] = "v1:AAAA"
        file.map["y"] = "not-a-vault-value"

        val vault = SecretVault.open(file, realCipher(key))
        assertEquals("abc", vault.get("token"))
        assertEquals("", vault.get("user_hash"))
        assertEquals("", vault.get("x"))
        assertEquals("", vault.get("y"))
        assertEquals(setOf("token"), file.map.keys)
    }

    @Test
    fun aKeyStoreFailureAtOpenLeavesTheFileUntouched() {
        val file = MemoryFile()
        val key = newKey()
        SecretVault.open(file, realCipher(key)).apply {
            put("token", "abc")
            put("lan_profiles_json", "[]")
        }
        file.map["damaged"] = "v1:AAAA"
        val before = LinkedHashMap(file.map)

        // The key store answering "not now" is not the same as an entry being damaged.
        val busy = object : ValueCipher {
            override fun encrypt(plain: ByteArray, aad: ByteArray): ByteArray = throw IllegalStateException("key store busy")
            override fun decrypt(blob: ByteArray, aad: ByteArray): ByteArray = throw IllegalStateException("key store busy")
        }
        try {
            SecretVault.open(file, busy)
            fail("open must not succeed while the key store is failing")
        } catch (_: IllegalStateException) {
        }
        assertEquals(before, file.map)

        // At the next start, with the key store back, everything is still there.
        val vault = SecretVault.open(file, realCipher(key))
        assertEquals("abc", vault.get("token"))
        assertEquals("[]", vault.get("lan_profiles_json"))
    }

    @Test
    fun aFailedWriteKeepsTheValueAndIsRetried() {
        val file = MemoryFile()
        val key = newKey()
        val real = realCipher(key)
        var failures = 1
        val flaky = object : ValueCipher {
            override fun encrypt(plain: ByteArray, aad: ByteArray): ByteArray {
                if (failures > 0) {
                    failures--
                    throw IllegalStateException("key store busy")
                }
                return real.encrypt(plain, aad)
            }
            override fun decrypt(blob: ByteArray, aad: ByteArray): ByteArray = real.decrypt(blob, aad)
        }
        val vault = SecretVault.open(file, flaky)

        vault.put("token", "abc")
        assertEquals("abc", vault.get("token"))
        assertNull(file.map["token"])

        vault.put("user_hash", "h")
        assertEquals(setOf("token", "user_hash"), file.map.keys)
        val reopened = SecretVault.open(file, realCipher(key))
        assertEquals("abc", reopened.get("token"))
        assertEquals("h", reopened.get("user_hash"))
    }

    @Test
    fun openWithRetryTriesTwiceAndNeverWipes() {
        fun run(results: List<Boolean>): Triple<String?, Int, Int> {
            var calls = 0
            var pauses = 0
            val value = openWithRetry(
                open = {
                    val ok = results[calls]
                    calls++
                    if (ok) "vault" else throw IllegalStateException("key store busy")
                },
                pause = { pauses++ },
            )
            return Triple(value, calls, pauses)
        }
        assertEquals(Triple("vault", 1, 0), run(listOf(true)))
        assertEquals(Triple("vault", 2, 1), run(listOf(false, true)))
        assertEquals(Triple<String?, Int, Int>(null, 2, 1), run(listOf(false, false)))
    }

    @Test
    fun aKeyStoreThatSaysTheKeyIsMissingWhileValuesAreSavedGetsNoNewKey() {
        // On older Android the key store answers "no such key" for some of its own failures too. A new key made
        // then would replace the real one for good, and every saved value would become unreadable.
        val key = newKey()
        val file = MemoryFile()
        SecretVault.open(file, realCipher(key)).apply {
            put("token", "abc")
            put("lan_profiles_json", "[{}]")
        }
        val before = LinkedHashMap(file.map)
        var created = 0
        var missingReported = 0
        val confused = StorageKeySource(
            find = { null },
            create = { created++; newKey() },
            mayCreate = { StorageKeyPolicy.mayCreate(savedValues = file.names().size, startsWithoutKey = 0) },
            onMissing = { missingReported++ },
        )
        try {
            SecretVault.open(file, AesGcmValueCipher { confused.key() })
            fail("the vault must not open without its key")
        } catch (e: Exception) {
            assertFalse("a missing key is not a damaged value", e is us.fusscam.app.data.CorruptValueException)
        }
        assertEquals("no key is made while values are saved", 0, created)
        assertTrue(missingReported > 0)
        assertEquals("the file is untouched", before, file.map)

        // At the next start the key store answers properly: everything is still there.
        val sane = StorageKeySource(find = { key }, create = { error("must not be called") }, mayCreate = { false })
        val reopened = SecretVault.open(file, AesGcmValueCipher { sane.key() })
        assertEquals("abc", reopened.get("token"))
        assertEquals("[{}]", reopened.get("lan_profiles_json"))
    }

    @Test
    fun aStorageKeyIsMadeOnlyWhenNothingCanBeLost() {
        assertTrue("a fresh install", StorageKeyPolicy.mayCreate(savedValues = 0, startsWithoutKey = 0))
        assertFalse(StorageKeyPolicy.mayCreate(savedValues = 2, startsWithoutKey = 0))
        assertFalse(StorageKeyPolicy.mayCreate(savedValues = 2, startsWithoutKey = StorageKeyPolicy.GIVE_UP_AFTER - 1))
        assertTrue("the key is taken as lost in the end", StorageKeyPolicy.mayCreate(savedValues = 2, startsWithoutKey = StorageKeyPolicy.GIVE_UP_AFTER))

        var created = 0
        var found = 0
        val existing = newKey()
        val source = StorageKeySource(find = { existing }, create = { created++; newKey() }, mayCreate = { true }, onFound = { found++ })
        assertSame("a key that is found is used as it is", existing, source.key())
        assertEquals(0, created)
        assertEquals(1, found)

        val made = newKey()
        assertSame(made, StorageKeySource(find = { null }, create = { created++; made }, mayCreate = { true }).key())
        assertEquals(1, created)
    }
}
