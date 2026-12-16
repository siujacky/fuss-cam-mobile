package us.fusscam.app.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import us.fusscam.app.BuildConfig
import java.security.KeyStore
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

class SessionStore(context: Context) : SessionState {
    private val appContext = context.applicationContext
    private val uiPrefs: SharedPreferences =
        appContext.getSharedPreferences("fusscam_ui_prefs", Context.MODE_PRIVATE)
    private val vault: SecretVault? = openVault(appContext)

    // RAM-only fallback for secrets when Android Keystore is unavailable — never written to plaintext disk.
    private val memorySecrets = ConcurrentHashMap<String, String>()

    override val isSecureStorageAvailable: Boolean
        get() = vault != null

    init {
        // Always remove any legacy plaintext fallback file from earlier builds.
        runCatching { appContext.deleteSharedPreferences(LEGACY_FALLBACK_PREFS) }
        // Up to 1.1.x the secrets were kept by the androidx security-crypto library, which Google has since
        // withdrawn. Its file and its master key are not read any more; what is left of them is removed.
        runCatching { appContext.deleteSharedPreferences(LEGACY_SECURE_PREFS) }
        runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(LEGACY_MASTER_KEY_ALIAS) }
    }

    /**
     * Opens the encrypted secrets. When the key store does not answer, even at the second try, this
     * returns null and the secrets live in memory for this run only: the file on disk is left exactly as
     * it is, so the next start finds everything again.
     */
    private fun openVault(context: Context): SecretVault? {
        val file = SharedPreferencesFile(context.getSharedPreferences(VAULT_PREFS, Context.MODE_PRIVATE))
        // Starts in a row at which the key store said the storage key was missing although values were saved.
        val startsWithoutKey = uiPrefs.getInt(KEY_MISSING_STARTS, 0)
        var countedThisStart = false
        var resetThisStart = false
        val source = StorageKeySource(
            find = { AndroidStorageKey.find() },
            create = { AndroidStorageKey.create() },
            mayCreate = { StorageKeyPolicy.mayCreate(file.names().size, startsWithoutKey) },
            onMissing = {
                if (!countedThisStart) {
                    countedThisStart = true
                    uiPrefs.edit().putInt(KEY_MISSING_STARTS, startsWithoutKey + 1).apply()
                }
            },
            onFound = {
                if (!resetThisStart && startsWithoutKey != 0) {
                    resetThisStart = true
                    uiPrefs.edit().remove(KEY_MISSING_STARTS).apply()
                }
            },
        )
        return openWithRetry(
            open = {
                val cipher = AesGcmValueCipher { source.key() }
                // A fresh install has nothing to decrypt, so ask the key store one question it must be able to answer.
                val probe = "probe".toByteArray(Charsets.UTF_8)
                check(cipher.decrypt(cipher.encrypt(probe, probe), probe).contentEquals(probe))
                SecretVault.open(file, cipher)
            },
            pause = { Thread.sleep(150) },
        )
    }

    private fun getSecret(key: String): String = vault?.get(key) ?: memorySecrets[key].orEmpty()

    private fun putSecret(key: String, value: String) {
        val v = vault
        if (v != null) {
            v.put(key, value)
        } else {
            if (value.isEmpty()) memorySecrets.remove(key) else memorySecrets[key] = value
        }
    }

    private fun removeSecret(key: String) {
        vault?.remove(key)
        memorySecrets.remove(key)
    }

    override var token: String
        get() = getSecret("token")
        set(value) = putSecret("token", value)

    override var userHash: String
        get() = getSecret("user_hash")
        set(value) = putSecret("user_hash", value)

    override var emailHint: String
        get() = getSecret("email_hint")
        set(value) = putSecret("email_hint", value)

    override var deviceKeyId: String
        get() = getSecret("device_key_id")
        set(value) = putSecret("device_key_id", value)

    override var deviceKeyExpiresAtMs: Long
        get() = getSecret("device_key_exp_ms").toLongOrNull() ?: 0L
        set(value) = putSecret("device_key_exp_ms", if (value > 0) value.toString() else "")

    override var deviceKeyNote: String
        get() = getSecret("device_key_note")
        set(value) = putSecret("device_key_note", value)

    override var serverUrl: String
        get() {
            val stored = uiPrefs.getString("server_url", null) ?: DEFAULT_SERVER
            val cleaned = stored.trim().trimEnd('/')
            return if (WallStateLogic.isValidServerUrl(cleaned, allowHttpForDebug = BuildConfig.DEBUG)) {
                cleaned
            } else {
                DEFAULT_SERVER
            }
        }
        set(value) {
            val cleaned = value.trim().trimEnd('/')
            require(WallStateLogic.isValidServerUrl(cleaned, allowHttpForDebug = BuildConfig.DEBUG)) {
                "Server URL must use https://"
            }
            uiPrefs.edit().putString("server_url", cleaned).apply()
        }

    var aspectMode: AspectMode
        get() {
            val raw = uiPrefs.getString("aspect_mode", null) ?: "FIT"
            return runCatching { AspectMode.valueOf(raw) }.getOrDefault(AspectMode.FIT)
        }
        set(value) {
            uiPrefs.edit().putString("aspect_mode", value.name).apply()
        }

    var wallLayout: WallLayout
        get() {
            val raw = uiPrefs.getString("wall_layout", null) ?: "QUAD"
            return runCatching { WallLayout.valueOf(raw) }.getOrDefault(WallLayout.QUAD)
        }
        set(value) {
            uiPrefs.edit().putString("wall_layout", value.name).apply()
        }

    var themeMode: String
        get() = uiPrefs.getString("theme_mode", null) ?: "system"
        set(value) {
            uiPrefs.edit().putString("theme_mode", value).apply()
        }

    /**
     * Returns a persistent, non-PII random 32-hex device fingerprint for v1.1.0 Email OTP risk scoring.
     */
    @Synchronized
    override fun getOrCreateDeviceFp(): String {
        val existing = uiPrefs.getString("device_fp", null).orEmpty()
        if (FP_HEX_REGEX.matches(existing)) return existing
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        val fp = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        // A random label for this install, not a secret: it sits with the other plain settings.
        uiPrefs.edit().putString("device_fp", fp).apply()
        return fp
    }

    override fun clearSession() {
        removeSecret("token")
        removeSecret("user_hash")
        removeSecret("email_hint")
        removeSecret("device_key_id")
        removeSecret("device_key_exp_ms")
        removeSecret("device_key_note")
    }

    fun loadLanProfiles(): List<LanRtspProfile> {
        val raw = getSecret("lan_profiles_json")
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val sub = o.optString("subUrl", "").trim()
                val main = o.optString("mainUrl", "").trim()
                if (!WallStateLogic.isValidRtspUrl(sub)) return@mapNotNull null
                val safeMain = if (WallStateLogic.isValidRtspUrl(main, allowEmpty = true)) main else ""
                LanRtspProfile(
                    id = o.optString("id").ifBlank { java.util.UUID.randomUUID().toString() },
                    name = o.optString("name", "LAN Camera").trim().ifBlank { "LAN Camera" },
                    subUrl = sub,
                    mainUrl = safeMain,
                    transport = if (o.optString("transport") == "UDP") RtspTransport.UDP else RtspTransport.TCP,
                    enabledOnWall = o.optBoolean("enabledOnWall", true),
                )
            }
        }.getOrDefault(emptyList())
    }

    fun saveLanProfiles(list: List<LanRtspProfile>) {
        val arr = JSONArray()
        for (p in list) {
            val sub = p.subUrl.trim()
            val main = p.mainUrl.trim()
            if (!WallStateLogic.isValidRtspUrl(sub)) continue
            if (!WallStateLogic.isValidRtspUrl(main, allowEmpty = true)) continue
            arr.put(
                JSONObject()
                    .put("id", p.id)
                    .put("name", p.name.trim())
                    .put("subUrl", sub)
                    .put("mainUrl", main)
                    .put("transport", p.transport.name)
                    .put("enabledOnWall", p.enabledOnWall)
            )
        }
        putSecret("lan_profiles_json", arr.toString())
    }

    companion object {
        const val DEFAULT_SERVER = "https://fuss-cam.us"
        private const val VAULT_PREFS = "fusscam_vault"
        private const val KEY_MISSING_STARTS = "storage_key_missing_starts"
        private const val LEGACY_SECURE_PREFS = "fusscam_secure_prefs"
        private const val LEGACY_MASTER_KEY_ALIAS = "_androidx_security_master_key_"
        private const val LEGACY_FALLBACK_PREFS = "fusscam_prefs_fallback"
        private val FP_HEX_REGEX = Regex("^[0-9a-f]{32}$")
    }
}
