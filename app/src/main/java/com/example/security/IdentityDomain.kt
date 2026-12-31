package com.example.security

import com.example.core.FormatUtils.toHex
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * Separated Cryptographic Identity Domains:
 * 1) Account Auth Secret   — proves ownership for local unlock / challenge derivation (never transmitted raw)
 * 2) Recovery Secret       — completely separate secret used only to restore account identity
 * 3) Device Private Keys   — Ed25519 signing + X25519 agreement keys kept inside Keystore-wrapped storage
 * 4) Ephemeral Session Key — rotated per session via HKDF-SHA-256
 */
data class LocalIdentityBundle(
    val contactId: String,
    val displayName: String,
    val authSecretHex: String,
    val recoverySecretHex: String,
    val ed25519PublicHex: String,
    val ed25519PrivateHex: String,
    val x25519PublicHex: String,
    val x25519PrivateHex: String,
    val fingerprintHex: String,
    val createdAt: Long
) {
    companion object {
        fun generate(displayName: String): LocalIdentityBundle {
            val authSecret = CryptoEngine.generateRandomSecret(32)
            val recoverySecret = CryptoEngine.generateRandomSecret(32)
            val ed = CryptoEngine.generateEd25519KeyPair()
            val x = CryptoEngine.generateX25519KeyPair()
            val contactId = CryptoEngine.deriveContactIdFromEd25519Spki(ed.publicKey)
            val fp = CryptoEngine.identityFingerprintHex(contactId, ed.publicKey)
            return LocalIdentityBundle(
                contactId = contactId,
                displayName = displayName.trim(),
                authSecretHex = authSecret.toHex(),
                recoverySecretHex = recoverySecret.toHex(),
                ed25519PublicHex = ed.publicKey.toHex(),
                ed25519PrivateHex = ed.privateKey.toHex(),
                x25519PublicHex = x.publicKey.toHex(),
                x25519PrivateHex = x.privateKey.toHex(),
                fingerprintHex = fp,
                createdAt = System.currentTimeMillis()
            )
        }
    }
}

/**
 * Time-limited, one-time-use QR pairing token.
 * Contains ONLY public identity data + expiring nonce — NEVER raw private keys.
 */
data class PairingToken(
    val tokenId: String,
    val contactId: String,
    val ed25519PublicHex: String,
    val fingerprintHex: String,
    val createdAtMillis: Long,
    val expiresAtMillis: Long,
    val consumed: Boolean = false
) {
    fun isExpired(nowMillis: Long = System.currentTimeMillis()): Boolean = nowMillis >= expiresAtMillis

    fun remainingSeconds(nowMillis: Long = System.currentTimeMillis()): Long =
        ((expiresAtMillis - nowMillis) / 1000L).coerceAtLeast(0L)

    /** Safe QR payload with zero private keys or secrets. */
    fun toQrPayload(): String =
        "privatelink://pair?v=1&t=$tokenId&id=$contactId&fp=${fingerprintHex.take(32)}&exp=$expiresAtMillis"
}

class QrPairingManager {
    private val random = SecureRandom()
    private val activeTokens = ConcurrentHashMap<String, PairingToken>()
    private val ttlMillis = 5 * 60 * 1000L // 5 minutes strict TTL

    fun issueToken(contactId: String, ed25519PublicHex: String, fingerprintHex: String): PairingToken {
        val now = System.currentTimeMillis()
        activeTokens.entries.removeIf { it.value.isExpired(now) || it.value.consumed }
        val bytes = ByteArray(16).also { random.nextBytes(it) }
        val tokenId = bytes.toHex()
        val token = PairingToken(
            tokenId = tokenId,
            contactId = contactId,
            ed25519PublicHex = ed25519PublicHex,
            fingerprintHex = fingerprintHex,
            createdAtMillis = now,
            expiresAtMillis = now + ttlMillis
        )
        activeTokens[tokenId] = token
        return token
    }

    /** Validates and atomically consumes a one-time pairing token after explicit primary-device approval. */
    fun consumeWithApproval(tokenIdOrPayload: String, userApproved: Boolean): Result<PairingToken> {
        if (!userApproved) {
            return Result.failure(SecurityException("Explicit approval on primary device is required."))
        }
        val tokenId = if (tokenIdOrPayload.contains("t=")) {
            tokenIdOrPayload.substringAfter("t=").substringBefore("&").trim()
        } else {
            tokenIdOrPayload.trim()
        }
        if (tokenId.isBlank()) {
            return Result.failure(IllegalArgumentException("Pairing token is empty."))
        }
        var failure: Throwable? = null
        val consumedToken = activeTokens.compute(tokenId) { _, existing ->
            when {
                existing == null -> {
                    failure = IllegalArgumentException("Pairing token not recognized on this device.")
                    null
                }
                existing.consumed -> {
                    failure = IllegalStateException("Pairing token already consumed.")
                    existing
                }
                existing.isExpired() -> {
                    failure = IllegalStateException("Pairing token expired.")
                    existing
                }
                else -> existing.copy(consumed = true)
            }
        }
        return if (failure != null || consumedToken == null) {
            Result.failure(failure ?: IllegalStateException("Pairing token unavailable."))
        } else {
            Result.success(consumedToken)
        }
    }
}
