package de.fridgetrack.app.data

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import javax.crypto.AEADBadTagException
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.KeyStoreException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Keystore-backed AES-GCM encryption for the API/session token.
 *
 * The raw key is generated inside AndroidKeyStore and never leaves it. Only
 * Base64(iv || ciphertext) is persisted in SharedPreferences. Legacy plaintext
 * `api_token` values are migrated once on first access and deleted immediately.
 */
class TokenCipher(
    private val prefs: SharedPreferences,
    private val legacyKey: String = FridgeRepository.KEY_API_TOKEN
) {
    private val storePrefKey = "api_token_encrypted"

    @Synchronized
    fun loadToken(): String {
        migrateLegacyToken()
        val encoded = prefs.getString(storePrefKey, "").orEmpty()
        if (encoded.isBlank()) return ""
        return runCatching { decrypt(encoded) }.getOrElse { error ->
            // Only drop the token on definite authentication failure (tampered
            // ciphertext or permanently invalidated key). Transient Keystore
            // errors must not silently sign the user out.
            if (isTokenLoss(error)) clearToken()
            ""
        }
    }

    @Synchronized
    fun saveToken(token: String) {
        val trimmed = token.trim()
        prefs.edit().remove(legacyKey).apply()
        if (trimmed.isEmpty()) {
            clearToken()
            return
        }
        val encoded = runCatching { encrypt(trimmed) }.getOrElse { error ->
            if (isKeyFailure(error)) {
                // The cached/invalidated key can no longer be used; delete it and
                // regenerate once before giving up.
                deleteKeyAlias()
                val retried = runCatching { encryptWithFreshKey(trimmed) }.getOrNull()
                if (retried != null) {
                    prefs.edit().putString(storePrefKey, retried).apply()
                    return
                }
            }
            clearToken()
            return
        }
        prefs.edit().putString(storePrefKey, encoded).apply()
    }

    @Synchronized
    fun clearToken() {
        deleteKeyAlias()
        prefs.edit()
            .remove(storePrefKey)
            .remove(legacyKey)
            .apply()
    }

    /** One-time migration of a legacy plaintext token into Keystore-backed storage. */
    private fun migrateLegacyToken() {
        val legacy = prefs.getString(legacyKey, "").orEmpty()
        if (legacy.isBlank()) return
        if (prefs.contains(storePrefKey)) {
            // Encrypted store already exists; discard the leftover plaintext copy.
            prefs.edit().remove(legacyKey).apply()
            return
        }
        val encoded = runCatching { encrypt(legacy.trim()) }.getOrNull()
        prefs.edit()
            .apply {
                if (encoded != null) putString(storePrefKey, encoded)
                remove(legacyKey)
            }
            .apply()
    }

    private fun loadKeyStore(): KeyStore =
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private fun deleteKeyAlias() {
        runCatching { loadKeyStore().deleteEntry(KEY_ALIAS) }
    }

    private fun isTokenLoss(error: Throwable): Boolean {
        var current: Throwable? = error
        val seen = HashSet<Throwable>()
        while (current != null && seen.add(current)) {
            if (current is AEADBadTagException ||
                current is KeyPermanentlyInvalidatedException
            ) return true
            current = current.cause
        }
        return false
    }

    private fun isKeyFailure(error: Throwable): Boolean {
        var current: Throwable? = error
        val seen = HashSet<Throwable>()
        while (current != null && seen.add(current)) {
            if (current is KeyPermanentlyInvalidatedException ||
                current is InvalidKeyException ||
                current is KeyStoreException
            ) return true
            current = current.cause
        }
        return false
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = loadKeyStore()
        (runCatching { keyStore.getKey(KEY_ALIAS, null) }.getOrNull() as? SecretKey)?.let { return it }
        // No usable key (or the alias is broken): clear the alias and generate one key,
        // with a single delete+generate recovery if generation still fails.
        return runCatching {
            deleteKeyAlias()
            generateKey()
        }.getOrElse { error ->
            if (!isKeyFailure(error)) throw error
            deleteKeyAlias()
            generateKey()
        }
    }

    private fun generateKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    /** Force a fresh keystore key once, then encrypt with it. */
    private fun encryptWithFreshKey(plain: String): String {
        deleteKeyAlias()
        val key = generateKey()
        return encryptWithKey(plain, key)
    }

    private fun encrypt(plain: String): String = encryptWithKey(plain, getOrCreateKey())

    private fun encryptWithKey(plain: String, key: SecretKey): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + ciphertext.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String): String {
        val combined = Base64.decode(encoded, Base64.NO_WRAP)
        require(combined.size > GCM_IV_LENGTH_BYTES) { "Ungültiger verschlüsselter Token" }
        val iv = combined.copyOfRange(0, GCM_IV_LENGTH_BYTES)
        val ciphertext = combined.copyOfRange(GCM_IV_LENGTH_BYTES, combined.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        val spec = GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv)
        val initError = runCatching {
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), spec)
        }.exceptionOrNull()
        if (initError != null) {
            if (!isKeyFailure(initError)) throw initError
            // Key is invalidated/unusable: delete the alias and regenerate once.
            // A fresh key cannot decrypt old ciphertext, so loadToken() clears the
            // stale ciphertext while leaving a healthy key for the next saveToken().
            deleteKeyAlias()
            generateKey()
            throw initError
        }
        return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "fridgetrack_api_token_key"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_LENGTH_BYTES = 12
        private const val GCM_TAG_LENGTH_BITS = 128
    }
}
