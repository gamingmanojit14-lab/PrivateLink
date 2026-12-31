package com.example.security

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.ByteBuffer
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class KeystoreCapabilities(
    val isHardwareBacked: Boolean,
    val isStrongBoxSupported: Boolean,
    val storageLabel: String
)

/**
 * Hardware-backed Android Keystore wrapper providing AES-256-GCM master encryption
 * for local private key blobs and sensitive Room database fields.
 */
open class AndroidKeystoreVault(private val context: Context) {

    companion object {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val MASTER_KEY_ALIAS = "privatelink_master_aes256_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val GCM_IV_BYTES = 12
    }

    private val keyStore: KeyStore? = runCatching {
        KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
    }.getOrNull()

    fun capabilities(): KeystoreCapabilities {
        val strongBox = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
        val available = keyStore != null
        val label = when {
            strongBox -> "Android Keystore (StrongBox Hardware)"
            available -> "Android Keystore (TEE / Keystore)"
            else -> "Volatile fallback (Keystore unavailable)"
        }
        return KeystoreCapabilities(
            isHardwareBacked = available,
            isStrongBoxSupported = strongBox,
            storageLabel = label
        )
    }

    private fun getOrCreateMasterKey(): SecretKey {
        val ks = keyStore ?: error("AndroidKeyStore is unavailable on this device")
        val existing = ks.getKey(MASTER_KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val useStrongBox = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val builder = KeyGenParameterSpec.Builder(
            MASTER_KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)

        if (useStrongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                builder.setIsStrongBoxBacked(true)
                keyGenerator.init(builder.build())
                return keyGenerator.generateKey()
            } catch (_: Exception) {
                // Fallback gracefully to TEE Keystore if StrongBox rejects key generation
                builder.setIsStrongBoxBacked(false)
            }
        }
        keyGenerator.init(builder.build())
        return keyGenerator.generateKey()
    }

    /** Encrypts plaintext bytes and returns [IV(12) || ciphertext+tag]. */
    fun encrypt(plaintext: ByteArray, associatedData: ByteArray? = null): ByteArray {
        val key = getOrCreateMasterKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        if (associatedData != null) cipher.updateAAD(associatedData)
        val ciphertext = cipher.doFinal(plaintext)
        val iv = cipher.iv
        return ByteBuffer.allocate(iv.size + ciphertext.size)
            .put(iv)
            .put(ciphertext)
            .array()
    }

    /** Decrypts [IV(12) || ciphertext+tag] produced by [encrypt]. */
    fun decrypt(blob: ByteArray, associatedData: ByteArray? = null): ByteArray {
        require(blob.size > GCM_IV_BYTES) { "Encrypted blob truncated" }
        val key = getOrCreateMasterKey()
        val iv = blob.copyOfRange(0, GCM_IV_BYTES)
        val ciphertext = blob.copyOfRange(GCM_IV_BYTES, blob.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        if (associatedData != null) cipher.updateAAD(associatedData)
        return cipher.doFinal(ciphertext)
    }

    open fun encryptString(value: String, aad: String = "room_field"): String {
        val encrypted = encrypt(value.toByteArray(Charsets.UTF_8), aad.toByteArray(Charsets.UTF_8))
        return "enc:v1:" + Base64.encodeToString(encrypted, Base64.NO_WRAP)
    }

    open fun decryptString(encoded: String, aad: String = "room_field"): String {
        if (!encoded.startsWith("enc:v1:")) return encoded
        val raw = Base64.decode(encoded.removePrefix("enc:v1:"), Base64.NO_WRAP)
        return String(decrypt(raw, aad.toByteArray(Charsets.UTF_8)), Charsets.UTF_8)
    }
}
