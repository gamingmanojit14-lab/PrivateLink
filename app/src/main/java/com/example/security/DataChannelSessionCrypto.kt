package com.example.security

import com.example.core.FormatUtils.hexToBytes
import com.example.core.FormatUtils.toHex

/**
 * Pure P2P ephemeral X25519 key-agreement framing performed directly inside the DTLS-protected
 * WebRTC DataChannel (zero custom signaling server events required).
 *
 * Wire envelope:
 * - 0x01 || "<callId>:<x25519PubHex>"   -> ephemeral public key hello
 * - 0x02 || EncryptedFrame.toWireBytes() -> AES-256-GCM encrypted payload (with replay window)
 */
class DataChannelSessionCrypto(
    val callId: String,
    private val pairContext: ByteArray? = null
) {
    companion object {
        const val FRAME_HELLO: Byte = 0x01
        const val FRAME_CIPHERTEXT: Byte = 0x02
        const val PING_PREFIX = "__PL_PING__:"
        const val PONG_PREFIX = "__PL_PONG__:"
    }

    private val lock = Any()
    private val pairContextCopy: ByteArray? = pairContext?.copyOf()
    private var localKeyPair: KeyPairBytes? = CryptoEngine.generateX25519KeyPair()
    private var sessionCipher: SessionCipher? = null

    val isReady: Boolean
        get() = synchronized(lock) { sessionCipher != null }

    val keyEpoch: Long
        get() = synchronized(lock) { sessionCipher?.keyEpoch ?: 1L }

    fun buildHelloPacket(): ByteArray? = synchronized(lock) {
        val kp = localKeyPair ?: return null
        val payload = "$callId:${kp.publicKey.toHex()}".toByteArray(Charsets.UTF_8)
        ByteArray(1 + payload.size).apply {
            this[0] = FRAME_HELLO
            System.arraycopy(payload, 0, this, 1, payload.size)
        }
    }

    /** Processes a peer FRAME_HELLO packet and derives the shared AES-256-GCM SessionCipher. */
    fun acceptRemoteHello(rawFrame: ByteArray): Result<Unit> = synchronized(lock) {
        if (rawFrame.size < 2 || rawFrame[0] != FRAME_HELLO) {
            return Result.failure(IllegalArgumentException("Invalid hello frame"))
        }
        val text = String(rawFrame, 1, rawFrame.size - 1, Charsets.UTF_8)
        val sep = text.indexOf(':')
        if (sep <= 0) return Result.failure(IllegalArgumentException("Malformed hello payload"))
        val remoteCallId = text.substring(0, sep)
        if (remoteCallId != callId) {
            return Result.failure(SecurityException("Hello callId mismatch"))
        }
        val kp = localKeyPair ?: return Result.success(Unit)
        return runCatching {
            val remotePub = text.substring(sep + 1).hexToBytes()
            require(remotePub.size == 32) { "X25519 public key must be 32 bytes" }
            if (remotePub.all { it == 0.toByte() }) {
                throw SecurityException("Rejected low-order X25519 peer public key")
            }
            val shared = CryptoEngine.x25519Agree(kp.privateKey, remotePub)
            if (shared.all { it == 0.toByte() }) {
                shared.fill(0)
                throw SecurityException("Rejected low-order X25519 peer public key")
            }
            val saltBytes = if (pairContextCopy != null) {
                callId.toByteArray(Charsets.UTF_8) + pairContextCopy
            } else {
                callId.toByteArray(Charsets.UTF_8)
            }
            val key = CryptoEngine.hkdfSha256(
                ikm = shared,
                salt = saltBytes,
                info = "privatelink-dc-e2ee-v1".toByteArray(Charsets.UTF_8),
                outputLength = 32
            )
            shared.fill(0)
            kp.privateKey.fill(0)
            localKeyPair = null
            sessionCipher?.wipe()
            sessionCipher = SessionCipher(key, callId)
            key.fill(0)
        }
    }

    fun encryptText(text: String, aad: ByteArray? = null): ByteArray? = synchronized(lock) {
        val cipher = sessionCipher ?: return null
        val wire = cipher.encrypt(text.toByteArray(Charsets.UTF_8), aad).toWireBytes()
        ByteArray(1 + wire.size).apply {
            this[0] = FRAME_CIPHERTEXT
            System.arraycopy(wire, 0, this, 1, wire.size)
        }
    }

    fun decryptText(rawFrame: ByteArray, aad: ByteArray? = null): Result<String> = synchronized(lock) {
        if (rawFrame.size < 2 || rawFrame[0] != FRAME_CIPHERTEXT) {
            return Result.failure(IllegalArgumentException("Invalid ciphertext frame"))
        }
        val cipher = sessionCipher ?: return Result.failure(IllegalStateException("X25519 session not ready"))
        return runCatching {
            val body = rawFrame.copyOfRange(1, rawFrame.size)
            val frame = EncryptedFrame.fromWireBytes(body)
            String(cipher.decrypt(frame, aad), Charsets.UTF_8)
        }
    }

    fun rotateKey() = synchronized(lock) {
        sessionCipher?.rotateKey()
    }

    fun wipe() = synchronized(lock) {
        pairContextCopy?.fill(0)
        localKeyPair?.privateKey?.fill(0)
        localKeyPair = null
        sessionCipher?.wipe()
        sessionCipher = null
    }
}
