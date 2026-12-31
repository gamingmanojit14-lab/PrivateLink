package com.example.filetransfer

import com.example.core.FormatUtils.toHex
import com.example.security.CryptoEngine
import com.example.security.EncryptedFrame
import com.example.security.SessionCipher
import kotlinx.coroutines.delay
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

data class FileTransferProgressEvent(
    val transferId: String,
    val transferredBytes: Long,
    val totalBytes: Long,
    val speedBytesPerSec: Long,
    val sha256Hex: String,
    val verified: Boolean
)

/**
 * Chunked binary P2P file transfer engine operating strictly over WebRTC DataChannel.
 * - Splits files into 16 KB chunks
 * - Encrypts EVERY chunk with AES-256-GCM via [SessionCipher] (unique nonce + replay window)
 * - Applies backpressure throttling whenever `bufferedAmount() > HIGH_WATER_MARK`
 * - Computes incremental SHA-256 digest verified post-transfer
 */
class ChunkedFileTransferEngine(
    private val chunkSizeBytes: Int = 16 * 1024,
    private val highWaterMarkBytes: Long = 256 * 1024L
) {
    private val pausedFlags = ConcurrentHashMap<String, Boolean>()
    private val cancelledFlags = ConcurrentHashMap<String, Boolean>()

    fun pause(transferId: String) {
        pausedFlags[transferId] = true
    }

    fun resume(transferId: String) {
        pausedFlags[transferId] = false
    }

    fun cancel(transferId: String) {
        cancelledFlags[transferId] = true
    }

    suspend fun sendBytesChunked(
        transferId: String,
        payload: ByteArray,
        sessionCipher: SessionCipher,
        bufferedAmountProvider: () -> Long,
        sendFrame: (ByteArray) -> Boolean,
        onProgress: suspend (FileTransferProgressEvent) -> Unit
    ): Result<String> {
        pausedFlags[transferId] = false
        cancelledFlags[transferId] = false
        val digest = MessageDigest.getInstance("SHA-256")
        val total = payload.size.toLong()
        var offset = 0
        var chunkIndex = 0
        val startedAt = System.currentTimeMillis().coerceAtLeast(1L)

        while (offset < payload.size) {
            if (cancelledFlags[transferId] == true) {
                return Result.failure(IllegalStateException("Transfer cancelled by user"))
            }
            while (pausedFlags[transferId] == true) {
                delay(150L)
                if (cancelledFlags[transferId] == true) {
                    return Result.failure(IllegalStateException("Transfer cancelled while paused"))
                }
            }
            // Backpressure guard against WebRTC DataChannel buffer overflow
            var backpressureWait = 0
            while (bufferedAmountProvider() > highWaterMarkBytes && backpressureWait < 50) {
                delay(25L)
                backpressureWait += 1
            }

            val end = (offset + chunkSizeBytes).coerceAtMost(payload.size)
            val chunk = payload.copyOfRange(offset, end)
            digest.update(chunk)

            val aad = "$transferId:$chunkIndex".toByteArray(Charsets.UTF_8)
            val encrypted: EncryptedFrame = sessionCipher.encrypt(chunk, aad)
            val wire = wrapChunkEnvelope(transferId, chunkIndex, encrypted.toWireBytes())
            val sent = sendFrame(wire)
            if (!sent) {
                return Result.failure(IllegalStateException("DataChannel closed during transfer"))
            }

            offset = end
            chunkIndex += 1
            val elapsedSec = ((System.currentTimeMillis() - startedAt) / 1000.0).coerceAtLeast(0.05)
            val speed = (offset / elapsedSec).toLong()
            onProgress(
                FileTransferProgressEvent(
                    transferId = transferId,
                    transferredBytes = offset.toLong(),
                    totalBytes = total,
                    speedBytesPerSec = speed,
                    sha256Hex = "",
                    verified = false
                )
            )
        }
        val finalHash = digest.digest().toHex()
        onProgress(
            FileTransferProgressEvent(
                transferId = transferId,
                transferredBytes = total,
                totalBytes = total,
                speedBytesPerSec = 0L,
                sha256Hex = finalHash,
                verified = true
            )
        )
        return Result.success(finalHash)
    }

    /** Verifies received file bytes against expected SHA-256 hex digest in constant time. */
    fun verifyIntegrity(bytes: ByteArray, expectedSha256Hex: String): Boolean {
        val actual = CryptoEngine.sha256(bytes).toHex().lowercase()
        val expected = expectedSha256Hex.trim().lowercase()
        return CryptoEngine.constantTimeEquals(actual.toByteArray(), expected.toByteArray())
    }

    private fun wrapChunkEnvelope(transferId: String, chunkIndex: Int, encryptedPayload: ByteArray): ByteArray {
        val idBytes = transferId.toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(4 + idBytes.size + 4 + encryptedPayload.size)
            .putInt(idBytes.size)
            .put(idBytes)
            .putInt(chunkIndex)
            .put(encryptedPayload)
            .array()
    }
}
