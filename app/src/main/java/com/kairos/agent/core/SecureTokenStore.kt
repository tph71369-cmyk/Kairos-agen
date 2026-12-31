package com.kairos.agent.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Hardware-backed Android Keystore AES/GCM/NoPadding encrypted token store
 * for user-supplied Cloud TTS relay API tokens. Never stores secrets in plaintext
 * or in exported backup JSON files.
 */
class SecureTokenStore(
    context: Context,
    private val keyAlias: String = DEFAULT_KEY_ALIAS
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun saveToken(key: String, plainToken: String): Boolean {
        val clean = plainToken.trim()
        if (clean.isEmpty()) {
            clearToken(key)
            return true
        }
        return runCatching {
            val secretKey = getOrCreateKey()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(clean.toByteArray(Charsets.UTF_8))
            prefs.edit()
                .putString("${key}_iv", Base64.encodeToString(iv, Base64.NO_WRAP))
                .putString("${key}_ct", Base64.encodeToString(ciphertext, Base64.NO_WRAP))
                .apply()
            true
        }.onFailure { err ->
            DebugLog.error("SecureTokenStore", "Failed to encrypt token ($key): ${err.message}")
        }.getOrDefault(false)
    }

    fun readToken(key: String): String {
        val ivB64 = prefs.getString("${key}_iv", null) ?: return ""
        val ctB64 = prefs.getString("${key}_ct", null) ?: return ""
        return runCatching {
            val iv = Base64.decode(ivB64, Base64.NO_WRAP)
            val ct = Base64.decode(ctB64, Base64.NO_WRAP)
            val secretKey = getOrCreateKey()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        }.onFailure { err ->
            DebugLog.warn("SecureTokenStore", "Failed to decrypt token ($key): ${err.message}")
        }.getOrDefault("")
    }

    fun hasToken(key: String): Boolean =
        !prefs.getString("${key}_ct", null).isNullOrBlank()

    fun clearToken(key: String) {
        prefs.edit()
            .remove("${key}_iv")
            .remove("${key}_ct")
            .apply()
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = ks.getEntry(keyAlias, null) as? KeyStore.SecretKeyEntry
        if (existing != null) return existing.secretKey
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        kg.init(spec)
        return kg.generateKey()
    }

    companion object {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val DEFAULT_KEY_ALIAS = "kairos_cloud_tts_token_key"
        private const val PREFS_NAME = "kairos_secure_tokens"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        const val KEY_CLOUD_CALL_TOKEN = "cloud_call_api_token"
    }
}
