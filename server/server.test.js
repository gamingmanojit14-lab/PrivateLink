import test from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import {
  computeFingerprintHex,
  deriveContactIdFromSpkiBase64,
  generateChallengeNonce,
  generateUniqueContactIdCandidate,
  isPublicKeyMismatch,
  isValidContactId,
  makeEvent,
  normalizeSpkiBase64,
  parseEd25519PublicKey,
  verifyEd25519ChallengeSignature,
} from "./protocol.js";

function makeEd25519Pair() {
  const { publicKey, privateKey } = crypto.generateKeyPairSync("ed25519");
  const spkiB64 = publicKey.export({ type: "spki", format: "der" }).toString("base64");
  return { publicKey, privateKey, spkiB64 };
}

test("generateUniqueContactIdCandidate returns valid 12-digit numeric string", () => {
  for (let i = 0; i < 20; i++) {
    const id = generateUniqueContactIdCandidate();
    assert.equal(id.length, 12);
    assert.equal(isValidContactId(id), true);
  }
  assert.equal(isValidContactId("12345"), false);
  assert.equal(isValidContactId("12345678901a"), false);
});

test("signed-nonce Ed25519 challenge verification succeeds and rejects tampering", () => {
  const alice = makeEd25519Pair();
  const bob = makeEd25519Pair();
  const { challengeBase64 } = generateChallengeNonce();
  const challengeBytes = Buffer.from(challengeBase64, "base64");

  const validSig = crypto.sign(null, challengeBytes, alice.privateKey).toString("base64");
  const wrongKeySig = crypto.sign(null, challengeBytes, bob.privateKey).toString("base64");
  const tamperedChallenge = crypto.randomBytes(32).toString("base64");

  assert.equal(verifyEd25519ChallengeSignature(alice.spkiB64, challengeBase64, validSig), true);
  assert.equal(verifyEd25519ChallengeSignature(alice.spkiB64, challengeBase64, wrongKeySig), false);
  assert.equal(verifyEd25519ChallengeSignature(alice.spkiB64, tamperedChallenge, validSig), false);
});

test("parseEd25519PublicKey rejects invalid keys and derives deterministic fingerprint", () => {
  const alice = makeEd25519Pair();
  assert.doesNotThrow(() => parseEd25519PublicKey(alice.spkiB64));
  assert.throws(() => parseEd25519PublicKey("not-a-key"));

  const id = deriveContactIdFromSpkiBase64(alice.spkiB64);
  assert.equal(isValidContactId(id), true);
  const fp1 = computeFingerprintHex(id, alice.spkiB64);
  const fp2 = computeFingerprintHex(id, alice.spkiB64);
  assert.equal(fp1, fp2);
  assert.equal(fp1.length, 64);
});

test("isPublicKeyMismatch detects changed trusted public keys", () => {
  const alice = makeEd25519Pair();
  const mallory = makeEd25519Pair();
  assert.equal(isPublicKeyMismatch(alice.spkiB64, alice.spkiB64), false);
  assert.equal(isPublicKeyMismatch(alice.spkiB64, mallory.spkiB64), true);
  assert.equal(isPublicKeyMismatch("", alice.spkiB64), false);
});

test("makeEvent prevents caller payload from overwriting type or serverTime", () => {
  const before = Date.now();
  const raw = makeEvent("ice_candidate", {
    type: "auth_ok",
    serverTime: 0,
    callId: "call-123",
  });
  const parsed = JSON.parse(raw);
  assert.equal(parsed.type, "ice_candidate");
  assert.ok(parsed.serverTime >= before);
  assert.equal(parsed.callId, "call-123");
});

test("normalizeSpkiBase64 canonicalizes valid Ed25519 SPKI and rejects invalid keys", () => {
  const alice = makeEd25519Pair();
  assert.equal(normalizeSpkiBase64(`  ${alice.spkiB64}\n`), alice.spkiB64);
  const rsaPair = crypto.generateKeyPairSync("rsa", { modulusLength: 2048 });
  const rsaSpki = rsaPair.publicKey.export({ type: "spki", format: "der" }).toString("base64");
  assert.throws(() => normalizeSpkiBase64(rsaSpki));
  assert.throws(() => normalizeSpkiBase64("not-a-valid-key"));
});

