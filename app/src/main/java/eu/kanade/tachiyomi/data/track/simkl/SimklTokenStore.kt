package eu.kanade.tachiyomi.data.track.simkl

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import eu.kanade.tachiyomi.data.track.simkl.dto.SimklOAuth
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Keystore-backed storage for the Simkl grant and the in-flight PKCE values.
 *
 * `androidx.security:security-crypto` is deprecated in favour of using the Android Keystore
 * directly, so the payload is encrypted here with an AES-256-GCM key that never leaves the
 * Keystore. Simkl treats the refresh token as a secret worth six months of access.
 */
class SimklTokenStore(context: Context, private val json: Json) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _loggedIn = MutableStateFlow(load()?.isRefreshExpired == false)
    val loggedIn: StateFlow<Boolean> = _loggedIn.asStateFlow()

    fun load(): SimklOAuth? {
        val stored = prefs.getString(KEY_TOKEN, null) ?: return null
        return runCatching { json.decodeFromString<SimklOAuth>(decrypt(stored)) }
            .onFailure { logcat(LogPriority.ERROR, it) { "Unable to read the stored Simkl token" } }
            .getOrNull()
    }

    fun save(oauth: SimklOAuth) {
        prefs.edit().putString(KEY_TOKEN, encrypt(json.encodeToString(oauth))).apply()
        _loggedIn.value = true
    }

    fun clear() {
        prefs.edit().remove(KEY_TOKEN).apply()
        _loggedIn.value = false
    }

    /** A grant is usable while its 180-day refresh window is open. */
    fun hasUsableGrant(): Boolean = load()?.isRefreshExpired == false

    fun savePkce(verifier: String, state: String) {
        prefs.edit()
            .putString(KEY_VERIFIER, encrypt(verifier))
            .putString(KEY_STATE, encrypt(state))
            .apply()
    }

    /** Returns and clears the pending PKCE values, so a replay cannot reuse them. */
    fun consumePkce(): Pair<String, String>? {
        val verifier = prefs.getString(KEY_VERIFIER, null)?.let(::decrypt) ?: return null
        val state = prefs.getString(KEY_STATE, null)?.let(::decrypt) ?: return null
        prefs.edit().remove(KEY_VERIFIER).remove(KEY_STATE).apply()
        return verifier to state
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val payload = cipher.iv + cipher.doFinal(plain.toByteArray())
        return Base64.getEncoder().encodeToString(payload)
    }

    private fun decrypt(encoded: String): String {
        val payload = Base64.getDecoder().decode(encoded)
        val iv = payload.copyOfRange(0, IV_SIZE)
        val body = payload.copyOfRange(IV_SIZE, payload.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(body))
    }

    private companion object {
        const val PREFS_NAME = "simkl_oauth_v2"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "anikku_simkl_token"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_SIZE = 12
        const val KEY_TOKEN = "grant"
        const val KEY_VERIFIER = "pkce_verifier"
        const val KEY_STATE = "pkce_state"
    }
}
