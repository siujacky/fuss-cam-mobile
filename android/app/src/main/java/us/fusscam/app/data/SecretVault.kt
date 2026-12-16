package us.fusscam.app.data

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * An entry that can never be read again: it was written with another key, under another name, or its
 * text is damaged. Any other failure means "the key store did not answer", which says nothing about
 * the entry and must never cause it to be deleted.
 */
class CorruptValueException(cause: Throwable? = null) : Exception(cause)

/** Encrypts one value. The blob is the 12-byte IV followed by the AES-GCM ciphertext and its tag. */
interface ValueCipher {
    fun encrypt(plain: ByteArray, aad: ByteArray): ByteArray

    /** Throws [CorruptValueException] for a damaged entry; anything else means the key store is unavailable. */
    fun decrypt(blob: ByteArray, aad: ByteArray): ByteArray
}

/** AES-256-GCM with a key supplied by [key]. On a device the key never leaves the Android Keystore. */
open class AesGcmValueCipher(private val key: () -> SecretKey) : ValueCipher {
    override fun encrypt(plain: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        // No IV is passed in: the Android Keystore insists on choosing it, and a fresh one per value is what we want.
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(aad)
        val sealed = cipher.doFinal(plain)
        return cipher.iv + sealed
    }

    override fun decrypt(blob: ByteArray, aad: ByteArray): ByteArray {
        if (blob.size < IV_BYTES + TAG_BYTES) throw CorruptValueException()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BYTES * 8, blob, 0, IV_BYTES))
        cipher.updateAAD(aad)
        return try {
            cipher.doFinal(blob, IV_BYTES, blob.size - IV_BYTES)
        } catch (e: AEADBadTagException) {
            throw CorruptValueException(e)
        }
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BYTES = 16
    }
}

/**
 * Where the storage key comes from: found, or made only when nothing can be lost by making it.
 *
 * On older Android (the Fire tablets among them) the key store answers "no such key" for some of its own
 * failures too. A key made at such a moment replaces the real one under the same name for good, and every
 * value saved with the real one becomes unreadable. So when [mayCreate] says values are saved, a missing key
 * is reported as a key-store failure instead: the vault stays closed, its file untouched, and the next start
 * tries again. [onMissing] and [onFound] let the caller count starts without the key.
 */
class StorageKeySource(
    private val find: () -> SecretKey?,
    private val create: () -> SecretKey,
    private val mayCreate: () -> Boolean,
    private val onMissing: () -> Unit = {},
    private val onFound: () -> Unit = {},
) {
    private val lock = Any()

    fun key(): SecretKey = synchronized(lock) {
        val found = find()
        if (found != null) {
            onFound()
            return found
        }
        if (!mayCreate()) {
            onMissing()
            throw IllegalStateException("The storage key is missing while values are saved; it is not replaced")
        }
        create()
    }
}

object StorageKeyPolicy {
    /** App starts in a row without the key, with values saved, after which the key is taken as lost. */
    const val GIVE_UP_AFTER = 3

    /** A new key may be made when nothing is saved, or when the old key has been missing for long enough. */
    fun mayCreate(savedValues: Int, startsWithoutKey: Int): Boolean =
        savedValues == 0 || startsWithoutKey >= GIVE_UP_AFTER
}

/** The app's storage key: AES-256, created inside the Android Keystore and not exportable from it. */
object AndroidStorageKey {
    private const val ALIAS = "fusscam_storage_key_v1"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"

    /** The key, or null when the key store says it has none (which older Android also says for some failures). */
    fun find(): SecretKey? {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (!keyStore.containsAlias(ALIAS)) return null
        // A key that exists but cannot be handed out is a failure to report, never a reason to make a new one.
        return keyStore.getKey(ALIAS, null) as? SecretKey
            ?: throw IllegalStateException("Storage key is present but unavailable")
    }

    fun create(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }
}

/** The small part of SharedPreferences the vault needs, so tests can stand in for it. */
interface KeyValueFile {
    fun names(): Set<String>
    fun get(name: String): String?
    fun put(name: String, value: String)
    fun remove(name: String)
}

class SharedPreferencesFile(private val prefs: SharedPreferences) : KeyValueFile {
    override fun names(): Set<String> = prefs.all.keys.toSet()
    override fun get(name: String): String? = prefs.all[name] as? String
    override fun put(name: String, value: String) = prefs.edit().putString(name, value).apply()
    override fun remove(name: String) = prefs.edit().remove(name).apply()
}

/**
 * The app's secrets (session token, saved LAN cameras, device key id), each encrypted on its own and bound
 * to the name it is stored under.
 *
 * Everything is decrypted once, in [open], and served from memory afterwards. That keeps the rule simple:
 * a key-store failure can stop the vault from opening, but it can never make a stored value look empty,
 * and it never deletes anything.
 */
class SecretVault private constructor(
    private val file: KeyValueFile,
    private val cipher: ValueCipher,
    private val values: MutableMap<String, String>,
) {
    /** Names whose latest value the key store refused to encrypt. They are written at the next [put]. */
    private val unsaved = LinkedHashSet<String>()

    @Synchronized
    fun get(name: String): String = values[name].orEmpty()

    @Synchronized
    fun put(name: String, value: String) {
        if (value.isEmpty()) {
            remove(name)
            return
        }
        values[name] = value
        unsaved.add(name)
        saveUnsaved()
    }

    @Synchronized
    fun remove(name: String) {
        values.remove(name)
        unsaved.remove(name)
        file.remove(name)
    }

    private fun saveUnsaved() {
        for (name in unsaved.toList()) {
            val plain = values[name]
            if (plain != null) {
                val sealed = try {
                    cipher.encrypt(plain.toByteArray(Charsets.UTF_8), name.toByteArray(Charsets.UTF_8))
                } catch (_: Exception) {
                    // The key store refused. The value stays readable in memory and is tried again next time.
                    return
                }
                file.put(name, PREFIX + Base64.getEncoder().encodeToString(sealed))
            }
            unsaved.remove(name)
        }
    }

    companion object {
        private const val PREFIX = "v1:"

        /**
         * Reads every entry. A corrupt entry is dropped, and only once all the others have been read.
         * Any other failure is thrown with the file exactly as it was, so the next start can try again.
         */
        fun open(file: KeyValueFile, cipher: ValueCipher): SecretVault {
            val values = LinkedHashMap<String, String>()
            val corrupt = ArrayList<String>()
            for (name in file.names()) {
                val text = file.get(name) ?: continue
                try {
                    values[name] = unseal(text, name, cipher)
                } catch (_: CorruptValueException) {
                    corrupt.add(name)
                }
            }
            for (name in corrupt) file.remove(name)
            return SecretVault(file, cipher, values)
        }

        private fun unseal(text: String, name: String, cipher: ValueCipher): String {
            if (!text.startsWith(PREFIX)) throw CorruptValueException()
            val blob = try {
                Base64.getDecoder().decode(text.substring(PREFIX.length))
            } catch (e: IllegalArgumentException) {
                throw CorruptValueException(e)
            }
            return String(cipher.decrypt(blob, name.toByteArray(Charsets.UTF_8)), Charsets.UTF_8)
        }
    }
}

/**
 * Opens something that depends on the key store, trying twice. It only ever reports failure; it never
 * deletes or resets anything, because a key store that is slow to answer usually answers a moment later.
 */
internal fun <T : Any> openWithRetry(open: () -> T, pause: () -> Unit): T? =
    try {
        open()
    } catch (_: Throwable) {
        pause()
        try {
            open()
        } catch (_: Throwable) {
            null
        }
    }
