package us.fusscam.app.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONArray
import org.json.JSONObject

class SessionStore(context: Context) {
    private val prefs: SharedPreferences = createPrefs(context)

    private fun createPrefs(context: Context): SharedPreferences {
        return try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                "fusscam_secure_prefs",
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        } catch (_: Throwable) {
            // Graceful fallback for Fire OS devices with legacy keystore quirks
            context.getSharedPreferences("fusscam_prefs_fallback", Context.MODE_PRIVATE)
        }
    }

    var token: String
        get() = prefs.getString("token", "") ?: ""
        set(value) = prefs.edit().putString("token", value).apply()

    var userHash: String
        get() = prefs.getString("user_hash", "") ?: ""
        set(value) = prefs.edit().putString("user_hash", value).apply()

    var emailHint: String
        get() = prefs.getString("email_hint", "") ?: ""
        set(value) = prefs.edit().putString("email_hint", value).apply()

    var serverUrl: String
        get() = prefs.getString("server_url", DEFAULT_SERVER) ?: DEFAULT_SERVER
        set(value) = prefs.edit().putString("server_url", value.trim().trimEnd('/')).apply()

    var aspectMode: AspectMode
        get() = runCatching { AspectMode.valueOf(prefs.getString("aspect_mode", "FIT") ?: "FIT") }
            .getOrDefault(AspectMode.FIT)
        set(value) = prefs.edit().putString("aspect_mode", value.name).apply()

    var wallLayout: WallLayout
        get() = runCatching { WallLayout.valueOf(prefs.getString("wall_layout", "QUAD") ?: "QUAD") }
            .getOrDefault(WallLayout.QUAD)
        set(value) = prefs.edit().putString("wall_layout", value.name).apply()

    var themeMode: String
        get() = prefs.getString("theme_mode", "system") ?: "system"
        set(value) = prefs.edit().putString("theme_mode", value).apply()

    fun clearSession() {
        prefs.edit()
            .remove("token")
            .remove("user_hash")
            .remove("email_hint")
            .apply()
    }

    fun loadLanProfiles(): List<LanRtspProfile> {
        val raw = prefs.getString("lan_profiles_json", "") ?: ""
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val sub = o.optString("subUrl", "").trim()
                if (sub.isEmpty()) return@mapNotNull null
                LanRtspProfile(
                    id = o.optString("id").ifBlank { java.util.UUID.randomUUID().toString() },
                    name = o.optString("name", "LAN Camera"),
                    subUrl = sub,
                    mainUrl = o.optString("mainUrl", ""),
                    transport = if (o.optString("transport") == "UDP") RtspTransport.UDP else RtspTransport.TCP,
                    enabledOnWall = o.optBoolean("enabledOnWall", true),
                )
            }
        }.getOrDefault(emptyList())
    }

    fun saveLanProfiles(list: List<LanRtspProfile>) {
        val arr = JSONArray()
        for (p in list) {
            arr.put(
                JSONObject()
                    .put("id", p.id)
                    .put("name", p.name)
                    .put("subUrl", p.subUrl)
                    .put("mainUrl", p.mainUrl)
                    .put("transport", p.transport.name)
                    .put("enabledOnWall", p.enabledOnWall)
            )
        }
        prefs.edit().putString("lan_profiles_json", arr.toString()).apply()
    }

    companion object {
        const val DEFAULT_SERVER = "https://fuss-cam.us"
    }
}
