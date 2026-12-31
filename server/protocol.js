import crypto from "node:crypto";

export const CONTACT_ID_REGEX = /^[0-9]{12}$/;
export const VALID_REQUEST_TYPES = new Set(["chat", "audio", "video", "media_transfer"]);
export const VALID_SIGNAL_KINDS = new Set(["sdp_offer", "sdp_answer", "ice_candidate", "hangup", "cancel"]);
export const NONCE_TTL_MS = 60_000;
export const REQUEST_TTL_MS = 60_000;

/** Generates a CSPRNG 12-digit Contact ID (zero-padded). DB UNIQUE constraint guarantees uniqueness. */
export function generateUniqueContactIdCandidate() {
  const num = crypto.randomInt(0, 1_000_000_000_000);
  return String(num).padStart(12, "0");
}

/** Deterministic fallback derivation matching legacy clients: SHA256(der) mod 10^12. */
export function deriveContactIdFromSpkiBase64(spkiBase64) {
  const der = Buffer.from(String(spkiBase64).trim(), "base64");
  const digest = crypto.createHash("sha256").update(der).digest();
  const big = BigInt("0x" + digest.toString("hex"));
  return (big % 1_000_000_000_000n).toString().padStart(12, "0");
}

/** Computes canonical SHA-256 fingerprint hex for an Ed25519 SPKI public key. */
export function computeFingerprintHex(contactId, spkiBase64) {
  const der = Buffer.from(String(spkiBase64).trim(), "base64");
  return crypto
    .createHash("sha256")
    .update(Buffer.from(`${contactId}:`, "utf8"))
    .update(der)
    .digest("hex");
}

/** Validates an RFC 8410 DER SPKI Ed25519 public key strictly via Node crypto. */
export function parseEd25519PublicKey(spkiBase64) {
  if (typeof spkiBase64 !== "string" || spkiBase64.trim().length < 20) {
    throw new Error("Invalid Ed25519 SPKI public key");
  }
  const der = Buffer.from(spkiBase64.trim(), "base64");
  const keyObj = crypto.createPublicKey({ key: der, format: "der", type: "spki" });
  if (keyObj.asymmetricKeyType !== "ed25519") {
    throw new Error("Public key must be Ed25519");
  }
  return keyObj;
}

/** Returns canonical single-line Base64 DER SPKI string after verifying Ed25519 key type. */
export function normalizeSpkiBase64(spkiBase64) {
  const keyObj = parseEd25519PublicKey(spkiBase64);
  return keyObj.export({ format: "der", type: "spki" }).toString("base64");
}

/**
 * Verifies an Ed25519 detached signature over the raw challenge nonce bytes.
 * Never treats a bearer token or Contact ID alone as proof of identity.
 */
export function verifyEd25519ChallengeSignature(spkiBase64, challengeBase64, signatureBase64) {
  try {
    const keyObj = parseEd25519PublicKey(spkiBase64);
    const challengeBytes = Buffer.from(String(challengeBase64).trim(), "base64");
    const sigBytes = Buffer.from(String(signatureBase64).trim(), "base64");
    if (challengeBytes.length < 16 || sigBytes.length !== 64) return false;
    return crypto.verify(null, challengeBytes, keyObj, sigBytes);
  } catch {
    return false;
  }
}

export function generateChallengeNonce() {
  return {
    nonceId: crypto.randomUUID(),
    challengeBase64: crypto.randomBytes(32).toString("base64"),
    expiresAt: new Date(Date.now() + NONCE_TTL_MS),
  };
}

export function isValidContactId(id) {
  return typeof id === "string" && CONTACT_ID_REGEX.test(id);
}

export function sanitizeDisplayName(name) {
  if (typeof name !== "string") return "";
  return name.trim().slice(0, 80);
}

export function sanitizeId(id, maxLen = 64) {
  if (typeof id !== "string") return "";
  return id.trim().replace(/[^a-zA-Z0-9._:-]/g, "").slice(0, maxLen);
}

/** Safe JSON envelope helper. Server-owned type and serverTime cannot be overwritten by payload. */
export function makeEvent(type, payload = {}) {
  return JSON.stringify({
    ...payload,
    type,
    serverTime: Date.now(),
  });
}

/** Returns true if an incoming key differs from an already-trusted pinned public key. */
export function isPublicKeyMismatch(existingSpkiB64, incomingSpkiB64) {
  if (!existingSpkiB64 || !incomingSpkiB64) return false;
  return existingSpkiB64.trim() !== incomingSpkiB64.trim();
}
