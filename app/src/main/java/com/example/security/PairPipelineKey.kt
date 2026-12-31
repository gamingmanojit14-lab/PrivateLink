package com.example.security

import com.example.core.FormatUtils
import com.example.core.FormatUtils.hexToBytes
import com.example.core.FormatUtils.toHex
import java.util.Locale

/**
 * Computes a deterministic Shared Pipeline ID & base key material for any pair of distinct
 * PrivateLink devices.
 *
 * Security model:
 * - Each device MUST keep its own unique Ed25519 identity keypair & 12-digit Contact ID so the
 *   Render signaling server can authenticate and route both peers without ID collisions.
 * - Both devices independently sort (localId, remoteId) and derive the EXACT SAME shared
 *   Pipeline Code (e.g., "PL-8F3A-19C2") and HKDF context bytes used to bind the WebRTC
 *   DataChannel chat session (alongside ephemeral X25519 forward-secret key agreement).
 */
object PairPipelineKey {

    private const val PIPELINE_DOMAIN = "privatelink-shared-pipeline-v1"
    private const val KEY_BOUND_DOMAIN = "privatelink-keybound-pipeline-v1"

    // Standard RFC 8410 Ed25519 SubjectPublicKeyInfo ASN.1 DER prefix (12 bytes) before 32-byte key.
    private val ED25519_SPKI_PREFIX = byteArrayOf(
        0x30, 0x2A, 0x30, 0x05, 0x06, 0x03, 0x2B, 0x65, 0x70, 0x03, 0x21, 0x00
    )

    /** Returns the canonical sorted ordering of two 12-digit Contact IDs. */
    fun canonicalPair(idA: String, idB: String): Pair<String, String> {
        val normA = FormatUtils.normalizeContactId(idA)
        val normB = FormatUtils.normalizeContactId(idB)
        return if (normA <= normB) normA to normB else normB to normA
    }

    /**
     * Human-readable Shared Pipeline Code (identical on Device A and Device B regardless of
     * which device added the other). Format: "PL-XXXX-XXXX".
     */
    fun derivePipelineCode(idA: String, idB: String): String {
        val normA = FormatUtils.normalizeContactId(idA)
        val normB = FormatUtils.normalizeContactId(idB)
        if (!FormatUtils.isValidContactId(normA) || !FormatUtils.isValidContactId(normB)) {
            return "PL-PENDING"
        }
        val (first, second) = if (normA <= normB) normA to normB else normB to normA
        val digest = CryptoEngine.sha256("$PIPELINE_DOMAIN|$first|$second".toByteArray(Charsets.UTF_8))
        val hex = digest.copyOfRange(0, 4).toHex().uppercase(Locale.US)
        return "PL-${hex.substring(0, 4)}-${hex.substring(4, 8)}"
    }

    /**
     * Deterministic 32-byte shared pipeline binding context (identical on both peers).
     * Mixed into DataChannelSessionCrypto's HKDF derivation alongside ephemeral X25519.
     */
    fun derivePipelineContext(idA: String, idB: String): ByteArray {
        val (first, second) = canonicalPair(idA, idB)
        val ikm = "$PIPELINE_DOMAIN|$first|$second".toByteArray(Charsets.UTF_8)
        return CryptoEngine.hkdfSha256(
            ikm = ikm,
            salt = PIPELINE_DOMAIN.toByteArray(Charsets.UTF_8),
            info = "shared-chat-pipeline".toByteArray(Charsets.UTF_8),
            outputLength = 32
        )
    }

    /**
     * Stronger key-bound Pipeline Code ("PK-XXXX-XXXX") derived once BOTH peers' 64-hex Ed25519
     * public keys are known (via manual entry or automatic Render incoming_call sync).
     */
    fun deriveKeyBoundCode(
        idA: String,
        ed25519PublicHexA: String,
        idB: String,
        ed25519PublicHexB: String
    ): String? {
        val normIdA = FormatUtils.normalizeContactId(idA)
        val normIdB = FormatUtils.normalizeContactId(idB)
        val pubA = ed25519PublicHexA.trim().lowercase(Locale.US).replace(" ", "")
        val pubB = ed25519PublicHexB.trim().lowercase(Locale.US).replace(" ", "")
        if (!FormatUtils.isValidContactId(normIdA) || !FormatUtils.isValidContactId(normIdB)) return null
        if (pubA.length != 64 || pubB.length != 64) return null
        if (!pubA.all { it in '0'..'9' || it in 'a'..'f' }) return null
        if (!pubB.all { it in '0'..'9' || it in 'a'..'f' }) return null

        val entryA = "$normIdA:$pubA"
        val entryB = "$normIdB:$pubB"
        val (first, second) = if (entryA <= entryB) entryA to entryB else entryB to entryA
        val digest = CryptoEngine.sha256("$KEY_BOUND_DOMAIN|$first|$second".toByteArray(Charsets.UTF_8))
        val hex = digest.copyOfRange(0, 4).toHex().uppercase(Locale.US)
        return "PK-${hex.substring(0, 4)}-${hex.substring(4, 8)}"
    }

    /**
     * Extracts a raw 32-byte Ed25519 public key (as lowercase hex) from a Base64-encoded RFC 8410
     * DER SPKI public key, and optionally verifies it derives the expected 12-digit Contact ID.
     */
    fun extractRawEd25519HexFromSpkiBase64(
        spkiBase64: String,
        expectedContactId: String? = null
    ): String? = runCatching {
        val clean = spkiBase64.trim()
        if (clean.isEmpty()) return null
        val der = CryptoEngine.decodeBase64(clean)
        if (expectedContactId != null) {
            val derivedId = CryptoEngine.deriveContactIdFromDer(der)
            if (derivedId != FormatUtils.normalizeContactId(expectedContactId)) {
                return null
            }
        }
        val raw = when {
            der.size == 44 && der.copyOfRange(0, 12).contentEquals(ED25519_SPKI_PREFIX) ->
                der.copyOfRange(12, 44)
            der.size == 32 -> der
            else -> return null
        }
        raw.toHex()
    }.getOrNull()

    /** Compact shareable text snippet containing a user's Contact ID and Ed25519 public key. */
    fun formatShareableKeyBundle(contactId: String, ed25519PublicHex: String): String =
        "privatelink://peer?id=${FormatUtils.normalizeContactId(contactId)}&ed=${ed25519PublicHex.trim().lowercase(Locale.US)}"

    /** Parses a pasted Contact ID or `privatelink://peer?id=...&ed=...` bundle into (contactId, edHex). */
    fun parseContactOrBundle(raw: String): Pair<String, String> {
        val trimmed = raw.trim()
        if (trimmed.startsWith("privatelink://peer", ignoreCase = true) && trimmed.contains("?")) {
            val query = trimmed.substringAfter("?")
            val params = query.split("&").mapNotNull { kv ->
                val idx = kv.indexOf("=")
                if (idx > 0) kv.substring(0, idx).lowercase(Locale.US) to kv.substring(idx + 1) else null
            }.toMap()
            val id = FormatUtils.normalizeContactId(params["id"].orEmpty())
            val ed = params["ed"].orEmpty().trim().lowercase(Locale.US)
            return id to ed
        }
        return FormatUtils.normalizeContactId(trimmed) to ""
    }
}
