package com.example.security

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.crypto.util.SubjectPublicKeyInfoFactory
import org.bouncycastle.util.encoders.Base64
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class KeyPairBytes(
    val publicKey: ByteArray,
    val privateKey: ByteArray
)

data class EncryptedFrame(
    val sequenceNumber: Long,
    val nonce: ByteArray,      // 12-byte strictly unique nonce
    val ciphertext: ByteArray  // AES-256-GCM ciphertext + 128-bit auth tag
) {
    /** Wire format: [seq(8) || nonce(12) || ciphertext] */
    fun toWireBytes(): ByteArray =
        ByteBuffer.allocate(8 + nonce.size + ciphertext.size)
            .putLong(sequenceNumber)
            .put(nonce)
            .put(ciphertext)
            .array()

    companion object {
        fun fromWireBytes(bytes: ByteArray): EncryptedFrame {
            require(bytes.size > 8 + 12 + 16) { "Encrypted frame too short" }
            val buf = ByteBuffer.wrap(bytes)
            val seq = buf.long
            val nonce = ByteArray(12).also { buf.get(it) }
            val ciphertext = ByteArray(buf.remaining()).also { buf.get(it) }
            return EncryptedFrame(seq, nonce, ciphertext)
        }
    }
}

/**
 * Pure JVM Applied Cryptography Engine powered by BouncyCastle + JCE AES-256-GCM.
 * Provides:
 * - X25519 (RFC 7748) Diffie-Hellman key agreement
 * - Ed25519 (RFC 8032) identity signing & challenge-response authentication
 * - HKDF-SHA-256 session key derivation & rotation
 * - AES-256-GCM authenticated encryption with deterministic counter+random unique nonces
 * - SHA-256 identity fingerprints and chunked file integrity verification
 */
object CryptoEngine {

    private val secureRandom = SecureRandom()
    private const val AES_KEY_SIZE_BYTES = 32
    private const val GCM_NONCE_SIZE_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"

    /** Generates a cryptographically strong, non-sequential 12-digit Contact ID (no leading 0). */
    fun generateContactId12(): String {
        val sb = StringBuilder(12)
        sb.append(1 + secureRandom.nextInt(9))
        repeat(11) {
            sb.append(secureRandom.nextInt(10))
        }
        return sb.toString()
    }

    /** Generates a fresh 256-bit cryptographically random secret. */
    fun generateRandomSecret(byteCount: Int = 32): ByteArray =
        ByteArray(byteCount).also { secureRandom.nextBytes(it) }

    /** Generates an Ed25519 identity signing key pair (32-byte pub, 32-byte seed priv). */
    fun generateEd25519KeyPair(): KeyPairBytes {
        val priv = Ed25519PrivateKeyParameters(secureRandom)
        val pub = priv.generatePublicKey()
        return KeyPairBytes(publicKey = pub.encoded, privateKey = priv.encoded)
    }

    /** Derives the Ed25519 public key from a 32-byte private seed. */
    fun deriveEd25519Public(privateKey: ByteArray): ByteArray {
        require(privateKey.size == 32) { "Ed25519 private key must be 32 bytes" }
        return Ed25519PrivateKeyParameters(privateKey, 0).generatePublicKey().encoded
    }

    /** Signs a server challenge or payload using Ed25519 without ever revealing the secret. */
    fun ed25519Sign(privateKey: ByteArray, message: ByteArray): ByteArray {
        val signer = Ed25519Signer()
        signer.init(true, Ed25519PrivateKeyParameters(privateKey, 0))
        signer.update(message, 0, message.size)
        return signer.generateSignature()
    }

    /** Verifies an Ed25519 signature. */
    fun ed25519Verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (publicKey.size != 32 || signature.size != 64) return false
        return runCatching {
            val verifier = Ed25519Signer()
            verifier.init(false, Ed25519PublicKeyParameters(publicKey, 0))
            verifier.update(message, 0, message.size)
            verifier.verifySignature(signature)
        }.getOrDefault(false)
    }

    /** Encodes a 32-byte raw Ed25519 public key into standard RFC 8410 X.509 DER SPKI bytes (44 bytes). */
    fun ed25519PublicKeyToDerSpki(rawPublicKey: ByteArray): ByteArray {
        require(rawPublicKey.size == 32) { "Ed25519 raw public key must be 32 bytes" }
        val spki = SubjectPublicKeyInfoFactory.createSubjectPublicKeyInfo(
            Ed25519PublicKeyParameters(rawPublicKey, 0)
        )
        return spki.getEncoded("DER")
    }

    /** Returns Base64 (single-line, no wrap) of the RFC 8410 DER SPKI Ed25519 public key. */
    fun ed25519PublicKeyToSpkiBase64(rawPublicKey: ByteArray): String =
        Base64.toBase64String(ed25519PublicKeyToDerSpki(rawPublicKey))

    /**
     * Exact server-matching Contact ID derivation:
     * SHA256(publicKeyDER) mod 1,000,000,000,000, zero-padded to 12 digits.
     */
    fun deriveContactIdFromEd25519Spki(rawPublicKey: ByteArray): String {
        val der = ed25519PublicKeyToDerSpki(rawPublicKey)
        return deriveContactIdFromDer(der)
    }

    /** Exact server-matching Contact ID derivation from an already-encoded DER SPKI byte array. */
    fun deriveContactIdFromDer(publicKeyDer: ByteArray): String {
        val digest = sha256(publicKeyDer)
        val numeric = BigInteger(1, digest).mod(CONTACT_ID_MODULUS)
        return numeric.toString().padStart(12, '0')
    }

    private val CONTACT_ID_MODULUS: BigInteger = BigInteger.valueOf(1_000_000_000_000L)

    fun encodeBase64(bytes: ByteArray): String = Base64.toBase64String(bytes)

    fun decodeBase64(value: String): ByteArray = Base64.decode(value.trim())

    /** Generates an X25519 Diffie-Hellman key pair (32-byte pub, 32-byte priv). */
    fun generateX25519KeyPair(): KeyPairBytes {
        val priv = X25519PrivateKeyParameters(secureRandom)
        val pub = priv.generatePublicKey()
        return KeyPairBytes(publicKey = pub.encoded, privateKey = priv.encoded)
    }

    /** Computes the 32-byte X25519 shared secret with a peer's X25519 public key. */
    fun x25519Agree(myPrivateKey: ByteArray, peerPublicKey: ByteArray): ByteArray {
        val agreement = X25519Agreement()
        agreement.init(X25519PrivateKeyParameters(myPrivateKey, 0))
        val secret = ByteArray(agreement.agreementSize)
        agreement.calculateAgreement(X25519PublicKeyParameters(peerPublicKey, 0), secret, 0)
        return secret
    }

    /** Derives a domain-separated key via HKDF-SHA-256. */
    fun hkdfSha256(
        ikm: ByteArray,
        salt: ByteArray,
        info: ByteArray,
        outputLength: Int = AES_KEY_SIZE_BYTES
    ): ByteArray {
        val hkdf = HKDFBytesGenerator(SHA256Digest())
        hkdf.init(HKDFParameters(ikm, salt, info))
        val out = ByteArray(outputLength)
        hkdf.generateBytes(out, 0, outputLength)
        return out
    }

    /** Rotates a current session key forward via HKDF-SHA-256 (ratchet step). */
    fun rotateSessionKey(currentKey: ByteArray, epoch: Long): ByteArray {
        val info = "privatelink-session-rotate-v1:$epoch".toByteArray(Charsets.UTF_8)
        return hkdfSha256(currentKey, salt = ByteArray(32), info = info, outputLength = 32)
    }

    /** Computes SHA-256 digest of input bytes. */
    fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    /** Constant-time byte array comparison to resist timing side-channels. */
    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean =
        MessageDigest.isEqual(a, b)

    /** Builds a deterministic, QR-verifiable SHA-256 fingerprint combining Contact ID + Ed25519 pubkey. */
    fun identityFingerprintHex(contactId: String, ed25519PublicKey: ByteArray): String {
        val combined = "$contactId:".toByteArray(Charsets.UTF_8) + ed25519PublicKey
        return sha256(combined).joinToString("") { "%02x".format(it) }
    }

    /** Encrypts plaintext using AES-256-GCM with an explicit 12-byte nonce and optional AAD. */
    fun aesGcmEncrypt(
        key: ByteArray,
        nonce: ByteArray,
        plaintext: ByteArray,
        associatedData: ByteArray? = null
    ): ByteArray {
        require(key.size == AES_KEY_SIZE_BYTES) { "AES-256 key must be 32 bytes" }
        require(nonce.size == GCM_NONCE_SIZE_BYTES) { "GCM nonce must be 12 bytes" }
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
        if (associatedData != null) cipher.updateAAD(associatedData)
        return cipher.doFinal(plaintext)
    }

    /** Decrypts AES-256-GCM ciphertext verifying tag authenticity. */
    fun aesGcmDecrypt(
        key: ByteArray,
        nonce: ByteArray,
        ciphertext: ByteArray,
        associatedData: ByteArray? = null
    ): ByteArray {
        require(key.size == AES_KEY_SIZE_BYTES) { "AES-256 key must be 32 bytes" }
        require(nonce.size == GCM_NONCE_SIZE_BYTES) { "GCM nonce must be 12 bytes" }
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
        if (associatedData != null) cipher.updateAAD(associatedData)
        return cipher.doFinal(ciphertext)
    }
}

/**
 * Per-session symmetric cipher enforcing strictly unique nonces (4-byte salt + 8-byte monotonic counter)
 * and a 64-message sliding window replay protector.
 */
class SessionCipher(
    initialKey: ByteArray,
    private val sessionId: String
) {
    private val cipherLock = Any()
    private var activeKey: ByteArray = initialKey.copyOf()
    private val sendCounter = AtomicLong(0L)
    private var noncePrefix: ByteArray = deriveNoncePrefix(initialKey, 1L)
    private val replayLock = Any()
    private var highestSeqReceived: Long = -1L
    private var replayBitmap: Long = 0L

    var keyEpoch: Long = 1L
        private set

    private fun deriveNoncePrefix(key: ByteArray, epoch: Long): ByteArray =
        CryptoEngine.hkdfSha256(
            ikm = key,
            salt = "$sessionId:$epoch".toByteArray(Charsets.UTF_8),
            info = "privatelink-nonce-prefix-v1".toByteArray(Charsets.UTF_8),
            outputLength = 4
        )

    fun encrypt(plaintext: ByteArray, aad: ByteArray? = null): EncryptedFrame = synchronized(cipherLock) {
        val seq = sendCounter.getAndIncrement()
        val nonce = ByteBuffer.allocate(12).put(noncePrefix).putLong(seq).array()
        val ciphertext = CryptoEngine.aesGcmEncrypt(activeKey, nonce, plaintext, aad)
        EncryptedFrame(seq, nonce, ciphertext)
    }

    fun decrypt(frame: EncryptedFrame, aad: ByteArray? = null): ByteArray = synchronized(cipherLock) {
        checkReplay(frame.sequenceNumber)
        val plaintext = CryptoEngine.aesGcmDecrypt(activeKey, frame.nonce, frame.ciphertext, aad)
        recordReplay(frame.sequenceNumber)
        plaintext
    }

    fun rotateKey() = synchronized(cipherLock) {
        keyEpoch += 1L
        val next = CryptoEngine.rotateSessionKey(activeKey, keyEpoch)
        val nextPrefix = deriveNoncePrefix(next, keyEpoch)
        activeKey.fill(0)
        noncePrefix.fill(0)
        activeKey = next
        noncePrefix = nextPrefix
        sendCounter.set(0L)
        synchronized(replayLock) {
            highestSeqReceived = -1L
            replayBitmap = 0L
        }
    }

    fun wipe() = synchronized(cipherLock) {
        activeKey.fill(0)
        noncePrefix.fill(0)
    }

    private fun checkReplay(seq: Long) {
        synchronized(replayLock) {
            if (seq < 0) throw SecurityException("Negative sequence number rejected")
            if (highestSeqReceived == -1L || seq > highestSeqReceived) return
            val diff = highestSeqReceived - seq
            if (diff >= 64L) throw SecurityException("Replay rejected: packet outside sliding window ($seq)")
            val mask = 1L shl diff.toInt()
            if ((replayBitmap and mask) != 0L) {
                throw SecurityException("Replay rejected: duplicate sequence number ($seq)")
            }
        }
    }

    private fun recordReplay(seq: Long) {
        synchronized(replayLock) {
            if (highestSeqReceived == -1L) {
                highestSeqReceived = seq
                replayBitmap = 1L
                return
            }
            if (seq > highestSeqReceived) {
                val shift = seq - highestSeqReceived
                replayBitmap = if (shift >= 64L) 1L else (replayBitmap shl shift.toInt()) or 1L
                highestSeqReceived = seq
            } else {
                val diff = highestSeqReceived - seq
                if (diff < 64L) {
                    val mask = 1L shl diff.toInt()
                    replayBitmap = replayBitmap or mask
                }
            }
        }
    }
}
