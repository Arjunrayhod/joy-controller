package inc.`fun`.joyride

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties.*
import android.util.Base64
import java.security.Key
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

/**
 * Securely stores the user's Gemini API key (encrypted with AndroidKeyStore AES-GCM)
 * along with the selected Gemini Live model and configurable session timeout.
 */
class GeminiAuthStore(context: Context) {
    companion object {
        private const val PREFS_NAME = "gemini_auth"
        private const val KEY_ALIAS = "joyride.gemini.apikey"
        private const val PREF_ENCRYPTED_KEY = "encrypted_api_key"
        private const val PREF_MODEL = "gemini_model"
        private const val PREF_FALLBACK_MODEL = "gemini_fallback_model"
        private const val PREF_TIMEOUT_MINUTES = "session_timeout_minutes"
        private const val PREF_LIVE_SCREEN_SHARE = "live_screen_share"

        const val DEFAULT_MODEL = "gemini-2.5-flash-native-audio-preview-12-2025"
        const val DEFAULT_FALLBACK_MODEL = "gemini-2.0-flash-live-001"

        val AVAILABLE_MODELS = listOf(
            "gemini-2.5-flash-native-audio-preview-12-2025",
            "gemini-2.0-flash-live-001",
            "gemini-2.5-flash-preview-native-audio-dialog",
        )

        val TIMEOUT_OPTIONS_MINUTES = listOf(0, 10, 30, 60)
    }

    private val store = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    val hasApiKey: Boolean
        get() = !getApiKey().isNullOrBlank()

    private fun getOrCreateKey(): Key {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return keys.getKey(KEY_ALIAS, null) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(KEY_ALIAS, PURPOSE_ENCRYPT or PURPOSE_DECRYPT)
                    .setBlockModes(BLOCK_MODE_GCM)
                    .setEncryptionPaddings(ENCRYPTION_PADDING_NONE)
                    .build()
            )
            generateKey()
        }
    }

    fun saveApiKey(apiKey: String) {
        val trimmed = apiKey.trim()
        require(trimmed.isNotEmpty()) { "API key cannot be empty" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val encrypted = cipher.iv + cipher.doFinal(trimmed.toByteArray(Charsets.UTF_8))
        store.edit()
            .putString(PREF_ENCRYPTED_KEY, Base64.encodeToString(encrypted, Base64.NO_WRAP))
            .apply()
    }

    fun getApiKey(): String? {
        val encoded = store.getString(PREF_ENCRYPTED_KEY, null) ?: return null
        return runCatching {
            val data = Base64.decode(encoded, Base64.NO_WRAP)
            if (data.size <= 12) return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, data.copyOf(12)))
            String(cipher.doFinal(data, 12, data.size - 12), Charsets.UTF_8)
        }.getOrNull()
    }

    fun clearApiKey() {
        store.edit().remove(PREF_ENCRYPTED_KEY).apply()
        runCatching {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(KEY_ALIAS)
        }
    }

    var selectedModel: String
        get() = store.getString(PREF_MODEL, DEFAULT_MODEL)?.takeIf { it.isNotBlank() } ?: DEFAULT_MODEL
        set(value) {
            store.edit().putString(PREF_MODEL, value.trim().ifEmpty { DEFAULT_MODEL }).apply()
        }

    var fallbackModel: String
        get() = store.getString(PREF_FALLBACK_MODEL, DEFAULT_FALLBACK_MODEL)?.takeIf { it.isNotBlank() }
            ?: DEFAULT_FALLBACK_MODEL
        set(value) {
            store.edit().putString(PREF_FALLBACK_MODEL, value.trim().ifEmpty { DEFAULT_FALLBACK_MODEL }).apply()
        }

    /** Session timeout in minutes. 0 means unlimited (no auto-stop). */
    var sessionTimeoutMinutes: Int
        get() = store.getInt(PREF_TIMEOUT_MINUTES, 0).coerceAtLeast(0)
        set(value) {
            store.edit().putInt(PREF_TIMEOUT_MINUTES, value.coerceAtLeast(0)).apply()
        }

    /** When true, streams ~1 FPS JPEG frames continuously instead of on-demand only. */
    var liveScreenShare: Boolean
        get() = store.getBoolean(PREF_LIVE_SCREEN_SHARE, false)
        set(value) {
            store.edit().putBoolean(PREF_LIVE_SCREEN_SHARE, value).apply()
        }
}
