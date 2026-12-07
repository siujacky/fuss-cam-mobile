package us.fusscam.app.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONArray
import org.json.JSONObject
import us.fusscam.app.BuildConfig
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

class SessionStore(context: Context) {
    private val appContext = context.applicationContext
    private val securePrefs: SharedPreferences? = createEncryptedPrefs(appContext)
    private val uiPrefs: SharedPreferences =
        appContext.getSharedPreferences("fusscam_ui_prefs", Context.MODE_PRIVATE)

    // RAM-only fallback for secrets when Android Keystore is unavailable — never written to plaintext disk.
    private val memorySecrets = ConcurrentHashMap<String, String>()

    val isSecureStorageAvailable: Boolean
        get() = securePrefs != null

    init {
        // Always remove any legacy plaintext fallback file from earlier builds.
        runCatching { appContext.deleteSharedPreferences(LEGACY_FALLBACK_PREFS) }
    }

    private fun createEncryptedPrefs(context: Context): SharedPreferences? {
        fun open(): SharedPreferences {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            return EncryptedSharedPreferences.create(
                context,
                SECURE_PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        }
        return try {
            open()
        } catch (_: Throwable) {
            // Attempt one clean reset of a corrupted EncryptedSharedPreferences file before falling back to RAM-only.
            runCatching { context.deleteSharedPreferences(SECURE_PREFS_NAME) }
            runCatching { open() }.getOrNull()
        }
    }

    private fun getSecret(key: String): String {
        val sp = securePrefs
        return if (sp != null) {
            sp.getString(key, "") ?: ""
        } else {
            memorySecrets[key] ?: ""
        }
    }

    private fun putSecret(key: String, value: String) {
        val sp = securePrefs
        if (sp != null) {
            sp.edit().putString(key, value).apply()
        } else {
            if (value.isEmpty()) memorySecrets.remove(key) else memorySecrets[key] = value
        }
    }

    private fun removeSecret(key: String) {
        securePrefs?.edit()?.remove(key)?.apply()
        memorySecrets.remove(key)
    }

    var token: String
        get() = getSecret("token")
        set(value) = putSecret("token", value)

    var userHash: String
        get() = getSecret("user_hash")
        set(value) = putSecret("user_hash", value)

    var emailHint: String
        get() = getSecret("email_hint")
        set(value) = putSecret("email_hint", value)

    var serverUrl: String
        get() {
            val stored = securePrefs?.getString("server_url", null)
                ?: uiPrefs.getString("server_url", null)
                ?: DEFAULT_SERVER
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
            securePrefs?.edit()?.putString("server_url", cleaned)?.apply()
        }

    var aspectMode: AspectMode
        get() {
            val raw = uiPrefs.getString("aspect_mode", null)
                ?: securePrefs?.getString("aspect_mode", null)
                ?: "FIT"
            return runCatching { AspectMode.valueOf(raw) }.getOrDefault(AspectMode.FIT)
        }
        set(value) {
            uiPrefs.edit().putString("aspect_mode", value.name).apply()
        }

    var wallLayout: WallLayout
        get() {
            val raw = uiPrefs.getString("wall_layout", null)
                ?: securePrefs?.getString("wall_layout", null)
                ?: "QUAD"
            return runCatching { WallLayout.valueOf(raw) }.getOrDefault(WallLayout.QUAD)
        }
        set(value) {
            uiPrefs.edit().putString("wall_layout", value.name).apply()
        }

    var themeMode: String
        get() = uiPrefs.getString("theme_mode", null)
            ?: securePrefs?.getString("theme_mode", null)
            ?: "system"
        set(value) {
            uiPrefs.edit().putString("theme_mode", value).apply()
        }

    /**
     * Returns a persistent, non-PII random 32-hex device fingerprint for v1.1.0 Email OTP risk scoring.
     */
    @Synchronized
    fun getOrCreateDeviceFp(): String {
        val existing = securePrefs?.getString("device_fp", null)
            ?: uiPrefs.getString("device_fp", null)
            ?: ""
        if (FP_HEX_REGEX.matches(existing)) return existing
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        val fp = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        if (securePrefs != null) {
            securePrefs.edit().putString("device_fp", fp).apply()
        } else {
            uiPrefs.edit().putString("device_fp", fp).apply()
        }
        return fp
    }

    fun clearSession() {
        removeSecret("token")
        removeSecret("user_hash")
        removeSecret("email_hint")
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
        private const val SECURE_PREFS_NAME = "fusscam_secure_prefs"
        private const val LEGACY_FALLBACK_PREFS = "fusscam_prefs_fallback"
        private val FP_HEX_REGEX = Regex("^[0-9a-f]{32}$")
    }
}
