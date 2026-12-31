import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { fileURLToPath } from "node:url";
import pg from "pg";
import {
  computeFingerprintHex,
  generateUniqueContactIdCandidate,
  isPublicKeyMismatch,
  isValidContactId,
  normalizeSpkiBase64,
  parseEd25519PublicKey,
  REQUEST_TTL_MS,
  sanitizeDisplayName,
} from "./protocol.js";

const { Pool } = pg;
const __dirname = path.dirname(fileURLToPath(import.meta.url));

export function createPool() {
  const connectionString = process.env.DATABASE_URL;
  if (!connectionString) {
    throw new Error("DATABASE_URL environment variable is required.");
  }
  const useSsl = process.env.PG_SSL !== "false";
  const allowSelfSigned = process.env.PG_SSL_ALLOW_SELF_SIGNED === "true";
  return new Pool({
    connectionString,
    ssl: useSsl ? { rejectUnauthorized: !allowSelfSigned } : false,
    max: 15,
    idleTimeoutMillis: 30_000,
    connectionTimeoutMillis: 10_000,
  });
}

export async function withTransaction(pool, fn) {
  const client = await pool.connect();
  try {
    await client.query("BEGIN");
    const result = await fn(client);
    await client.query("COMMIT");
    return result;
  } catch (err) {
    await client.query("ROLLBACK");
    throw err;
  } finally {
    client.release();
  }
}

export async function initializeSchema(pool) {
  const schemaPath = path.join(__dirname, "schema.sql");
  const sql = fs.readFileSync(schemaPath, "utf8");
  await pool.query(sql);
}

export async function checkDbHealth(pool) {
  try {
    const start = Date.now();
    await pool.query("SELECT 1");
    return { healthy: true, latencyMs: Date.now() - start };
  } catch (err) {
    return { healthy: false, error: err.message || "db_error" };
  }
}

async function bumpSyncVersion(client, contactId) {
  const { rows } = await client.query(
    `INSERT INTO sync_state (contact_id, global_version, updated_at)
     VALUES ($1, 2, NOW())
     ON CONFLICT (contact_id)
     DO UPDATE SET global_version = sync_state.global_version + 1, updated_at = NOW()
     RETURNING global_version`,
    [contactId]
  );
  return Number(rows[0].global_version);
}

/**
 * Registers or retrieves a permanent identity using its Ed25519 SPKI public key.
 * - Server ALWAYS generates a globally unique 12-digit Contact ID for new public keys.
 * - Existing public key ALWAYS returns its original permanent Contact ID (never duplicated!).
 */
export async function registerOrFetchIdentity(pool, { ed25519SpkiBase64, x25519PublicHex = "", displayName = "", deviceId = "", deviceLabel = "Android", requestedLegacyContactId = null }) {
  parseEd25519PublicKey(ed25519SpkiBase64);
  const cleanSpki = ed25519SpkiBase64.trim();
  const cleanName = sanitizeDisplayName(displayName);
  const cleanX = typeof x25519PublicHex === "string" ? x25519PublicHex.trim().slice(0, 128) : "";

  return withTransaction(pool, async (client) => {
    const existing = await client.query(
      "SELECT contact_id, fingerprint_hex, version, display_name FROM user_identities WHERE ed25519_spki_base64 = $1",
      [cleanSpki]
    );
    if (existing.rows.length > 0) {
      const row = existing.rows[0];
      if (deviceId) {
        await client.query(
          `INSERT INTO devices (device_id, contact_id, device_label, last_auth_at)
           VALUES ($1, $2, $3, NOW())
           ON CONFLICT (device_id)
           DO UPDATE SET last_auth_at = NOW()
           WHERE devices.contact_id = EXCLUDED.contact_id`,
          [deviceId.slice(0, 64), row.contact_id, sanitizeDisplayName(deviceLabel) || "Android"]
        );
      }
      return {
        contactId: row.contact_id,
        fingerprintHex: row.fingerprint_hex,
        version: Number(row.version),
        created: false,
      };
    }

    // If a client asks to preserve an existing deterministic legacy ID, only allow it if unused.
    let contactId = null;
    if (requestedLegacyContactId && isValidContactId(requestedLegacyContactId)) {
      const taken = await client.query("SELECT 1 FROM user_identities WHERE contact_id = $1", [requestedLegacyContactId]);
      if (taken.rows.length === 0) contactId = requestedLegacyContactId;
    }

    for (let attempt = 0; attempt < 20; attempt++) {
      const candidate = contactId || generateUniqueContactIdCandidate();
      contactId = null;
      const fp = computeFingerprintHex(candidate, cleanSpki);
      try {
        const inserted = await client.query(
          `INSERT INTO user_identities (contact_id, ed25519_spki_base64, x25519_public_hex, fingerprint_hex, display_name, version)
           VALUES ($1, $2, $3, $4, $5, 1)
           RETURNING contact_id, fingerprint_hex, version`,
          [candidate, cleanSpki, cleanX, fp, cleanName]
        );
        await client.query(
          `INSERT INTO sync_state (contact_id, global_version) VALUES ($1, 1) ON CONFLICT (contact_id) DO NOTHING`,
          [candidate]
        );
        if (deviceId) {
          await client.query(
            `INSERT INTO devices (device_id, contact_id, device_label, last_auth_at)
             VALUES ($1, $2, $3, NOW())
             ON CONFLICT (device_id) DO UPDATE SET last_auth_at = NOW()`,
            [deviceId.slice(0, 64), candidate, sanitizeDisplayName(deviceLabel) || "Android"]
          );
        }
        return {
          contactId: inserted.rows[0].contact_id,
          fingerprintHex: inserted.rows[0].fingerprint_hex,
          version: Number(inserted.rows[0].version),
          created: true,
        };
      } catch (err) {
        if (err.code === "23505") continue; // UNIQUE collision — retry with fresh CSPRNG ID
        throw err;
      }
    }
    throw new Error("Unable to allocate unique 12-digit Contact ID after retries.");
  });
}

export async function getIdentityByContactId(pool, contactId) {
  const { rows } = await pool.query(
    `SELECT contact_id, ed25519_spki_base64, x25519_public_hex, fingerprint_hex, display_name, version, updated_at
     FROM user_identities WHERE contact_id = $1`,
    [contactId]
  );
  return rows[0] || null;
}

export async function storeAuthNonce(pool, { nonceId, contactId, challengeBase64, expiresAt }) {
  await pool.query(
    `INSERT INTO auth_nonces (nonce_id, contact_id, challenge_b64, expires_at)
     VALUES ($1, $2, $3, $4)`,
    [nonceId, contactId, challengeBase64, expiresAt]
  );
}

/** Atomically consumes a single-use nonce if unexpired and not yet consumed. */
export async function consumeAuthNonce(pool, nonceId, contactId) {
  const { rows } = await pool.query(
    `UPDATE auth_nonces
     SET consumed_at = NOW()
     WHERE nonce_id = $1
       AND contact_id = $2
       AND consumed_at IS NULL
       AND expires_at > NOW()
     RETURNING challenge_b64`,
    [nonceId, contactId]
  );
  return rows[0]?.challenge_b64 || null;
}

export async function recordDeviceAuth(pool, deviceId, contactId, label = "Android") {
  if (!deviceId) return;
  await pool.query(
    `INSERT INTO devices (device_id, contact_id, device_label, last_auth_at)
     VALUES ($1, $2, $3, NOW())
     ON CONFLICT (device_id)
     DO UPDATE SET last_auth_at = NOW(), device_label = EXCLUDED.device_label
     WHERE devices.contact_id = EXCLUDED.contact_id`,
    [deviceId.slice(0, 64), contactId, sanitizeDisplayName(label) || "Android"]
  );
}

export async function recordProcessedEvent(pool, eventId, contactId, eventType) {
  if (!eventId) return true;
  const { rowCount } = await pool.query(
    `INSERT INTO processed_events (event_id, contact_id, event_type)
     VALUES ($1, $2, $3)
     ON CONFLICT (event_id) DO NOTHING`,
    [eventId.slice(0, 96), contactId, eventType.slice(0, 48)]
  );
  return rowCount > 0;
}

export async function createContactRequest(pool, { fromContactId, toContactId, displayName = "" }) {
  return withTransaction(pool, async (client) => {
    const sender = await client.query(
      "SELECT contact_id, ed25519_spki_base64, x25519_public_hex, fingerprint_hex, display_name FROM user_identities WHERE contact_id = $1",
      [fromContactId]
    );
    const receiver = await client.query(
      "SELECT contact_id, ed25519_spki_base64, x25519_public_hex, fingerprint_hex, display_name FROM user_identities WHERE contact_id = $1",
      [toContactId]
    );
    if (sender.rows.length === 0 || receiver.rows.length === 0) {
      throw new Error("Contact ID not found");
    }
    const s = sender.rows[0];
    const r = receiver.rows[0];

    // Check existing trusted key — NEVER silently overwrite a mismatched public key!
    const existingOut = await client.query(
      "SELECT peer_ed25519_spki_b64, status FROM contact_relationships WHERE owner_contact_id = $1 AND peer_contact_id = $2",
      [fromContactId, toContactId]
    );
    const keyMismatch = existingOut.rows.length > 0 && isPublicKeyMismatch(existingOut.rows[0].peer_ed25519_spki_b64, r.ed25519_spki_base64);
    if (existingOut.rows[0]?.status === "ACCEPTED" && !keyMismatch) {
      return { alreadyAccepted: true, peer: r, sender: s };
    }

    const vSender = await bumpSyncVersion(client, fromContactId);
    const vReceiver = await bumpSyncVersion(client, toContactId);

    await client.query(
      `INSERT INTO contact_relationships
       (owner_contact_id, peer_contact_id, peer_display_name, peer_ed25519_spki_b64, peer_x25519_public_hex, peer_fingerprint_hex, status, key_mismatch_detected, version, updated_at)
       VALUES ($1, $2, $3, $4, $5, $6, 'PENDING_OUT', $7, $8, NOW())
       ON CONFLICT (owner_contact_id, peer_contact_id)
       DO UPDATE SET
         peer_display_name = CASE WHEN contact_relationships.peer_display_name = '' THEN EXCLUDED.peer_display_name ELSE contact_relationships.peer_display_name END,
         peer_ed25519_spki_b64 = CASE WHEN contact_relationships.peer_ed25519_spki_b64 = '' THEN EXCLUDED.peer_ed25519_spki_b64 ELSE contact_relationships.peer_ed25519_spki_b64 END,
         key_mismatch_detected = contact_relationships.key_mismatch_detected OR EXCLUDED.key_mismatch_detected,
         status = CASE WHEN contact_relationships.status = 'ACCEPTED' THEN 'ACCEPTED' ELSE 'PENDING_OUT' END,
         version = EXCLUDED.version,
         updated_at = NOW()`,
      [fromContactId, toContactId, sanitizeDisplayName(displayName) || r.display_name, r.ed25519_spki_base64, r.x25519_public_hex, r.fingerprint_hex, keyMismatch, vSender]
    );

    await client.query(
      `INSERT INTO contact_relationships
       (owner_contact_id, peer_contact_id, peer_display_name, peer_ed25519_spki_b64, peer_x25519_public_hex, peer_fingerprint_hex, status, key_mismatch_detected, version, updated_at)
       VALUES ($1, $2, $3, $4, $5, $6, 'PENDING_IN', FALSE, $7, NOW())
       ON CONFLICT (owner_contact_id, peer_contact_id)
       DO UPDATE SET
         status = CASE WHEN contact_relationships.status = 'ACCEPTED' THEN 'ACCEPTED' ELSE 'PENDING_IN' END,
         version = EXCLUDED.version,
         updated_at = NOW()`,
      [toContactId, fromContactId, s.display_name || fromContactId, s.ed25519_spki_base64, s.x25519_public_hex, s.fingerprint_hex, vReceiver]
    );

    return {
      alreadyAccepted: false,
      keyMismatch,
      sender: s,
      peer: r,
      senderVersion: vSender,
      receiverVersion: vReceiver,
    };
  });
}

export async function respondToContactRequest(pool, { responderContactId, peerContactId, accept }) {
  return withTransaction(pool, async (client) => {
    const newStatus = accept ? "ACCEPTED" : "REJECTED";
    const respId = await client.query(
      "SELECT contact_id, ed25519_spki_base64, x25519_public_hex, fingerprint_hex, display_name FROM user_identities WHERE contact_id = $1",
      [responderContactId]
    );
    const peerId = await client.query(
      "SELECT contact_id, ed25519_spki_base64, x25519_public_hex, fingerprint_hex, display_name FROM user_identities WHERE contact_id = $1",
      [peerContactId]
    );
    if (respId.rows.length === 0 || peerId.rows.length === 0) {
      throw new Error("Identity not found");
    }
    const vResp = await bumpSyncVersion(client, responderContactId);
    const vPeer = await bumpSyncVersion(client, peerContactId);

    const existingResp = await client.query(
      "SELECT peer_ed25519_spki_b64, status FROM contact_relationships WHERE owner_contact_id = $1 AND peer_contact_id = $2 FOR UPDATE",
      [responderContactId, peerContactId]
    );
    if (existingResp.rows.length === 0 || existingResp.rows[0].status !== "PENDING_IN") {
      return { ok: false, error: "no_pending_request" };
    }
    const respKeyMismatch = isPublicKeyMismatch(existingResp.rows[0].peer_ed25519_spki_b64, peerId.rows[0].ed25519_spki_base64);

    await client.query(
      `UPDATE contact_relationships
       SET status = $3, key_mismatch_detected = key_mismatch_detected OR $4, version = $5, updated_at = NOW()
       WHERE owner_contact_id = $1 AND peer_contact_id = $2`,
      [responderContactId, peerContactId, newStatus, respKeyMismatch, vResp]
    );
    await client.query(
      `UPDATE contact_relationships
       SET status = $3, version = $4, updated_at = NOW()
       WHERE owner_contact_id = $1 AND peer_contact_id = $2 AND status = 'PENDING_OUT'`,
      [peerContactId, responderContactId, newStatus, vPeer]
    );
    return {
      ok: true,
      status: newStatus,
      responder: respId.rows[0],
      peer: peerId.rows[0],
      responderVersion: vResp,
      peerVersion: vPeer,
      keyMismatch: respKeyMismatch,
    };
  });
}

export async function createCommunicationRequest(pool, { requestId, fromContactId, toContactId, requestType, metadata = {} }) {
  const reqId = requestId || crypto.randomUUID();
  const expiresAt = new Date(Date.now() + REQUEST_TTL_MS);
  return withTransaction(pool, async (client) => {
    const vFrom = await bumpSyncVersion(client, fromContactId);
    const vTo = await bumpSyncVersion(client, toContactId);
    const { rows } = await client.query(
      `INSERT INTO communication_requests (request_id, from_contact_id, to_contact_id, request_type, status, metadata_json, version, expires_at)
       VALUES ($1, $2, $3, $4, 'PENDING', $5::jsonb, $6, $7)
       ON CONFLICT (request_id) DO NOTHING
       RETURNING *`,
      [reqId, fromContactId, toContactId, requestType, JSON.stringify(metadata || {}), Math.max(vFrom, vTo), expiresAt]
    );
    return rows[0] || null;
  });
}

export async function respondCommunicationRequest(pool, { requestId, responderContactId, accept }) {
  return withTransaction(pool, async (client) => {
    // Expire stale pending requests atomically
    await client.query(
      `UPDATE communication_requests SET status = 'EXPIRED', updated_at = NOW()
       WHERE request_id = $1 AND status = 'PENDING' AND expires_at <= NOW()`,
      [requestId]
    );
    const { rows } = await client.query(
      "SELECT * FROM communication_requests WHERE request_id = $1 FOR UPDATE",
      [requestId]
    );
    if (rows.length === 0) return { error: "not_found" };
    const req = rows[0];
    if (req.to_contact_id !== responderContactId) return { error: "forbidden" };
    if (req.status === "EXPIRED") return { error: "expired", request: req };
    if (req.status !== "PENDING") return { error: "invalid_state", request: req };

    const newStatus = accept ? "ACCEPTED" : "REJECTED";
    const vFrom = await bumpSyncVersion(client, req.from_contact_id);
    const vTo = await bumpSyncVersion(client, req.to_contact_id);
    const ver = Math.max(vFrom, vTo);

    await client.query(
      `UPDATE communication_requests SET status = $2, version = $3, updated_at = NOW() WHERE request_id = $1`,
      [requestId, newStatus, ver]
    );

    let session = null;
    if (accept) {
      const sRes = await client.query(
        `INSERT INTO accepted_sessions (session_id, request_id, initiator_contact_id, receiver_contact_id, session_type, status, version)
         VALUES ($1, $2, $3, $4, $5, 'ACTIVE', $6)
         ON CONFLICT (request_id) DO UPDATE SET status = 'ACTIVE'
         RETURNING *`,
        [`sess-${requestId}`, requestId, req.from_contact_id, req.to_contact_id, req.request_type, ver]
      );
      session = sRes.rows[0];
    }

    return { ok: true, status: newStatus, request: { ...req, status: newStatus }, session, version: ver };
  });
}

/** Verifies an ACTIVE accepted session exists between sender & peer before allowing WebRTC signal relay. */
export async function hasActiveAuthorizedSession(pool, requestId, senderContactId, targetContactId) {
  const { rows } = await pool.query(
    `SELECT s.session_id
     FROM accepted_sessions s
     WHERE (s.request_id = $1 OR s.session_id = $1)
       AND s.status = 'ACTIVE'
       AND ((s.initiator_contact_id = $2 AND s.receiver_contact_id = $3)
         OR (s.initiator_contact_id = $3 AND s.receiver_contact_id = $2))
     LIMIT 1`,
    [requestId, senderContactId, targetContactId]
  );
  return rows.length > 0;
}

export async function endAcceptedSession(pool, requestId, contactId) {
  await pool.query(
    `UPDATE accepted_sessions
     SET status = 'ENDED', ended_at = NOW()
     WHERE (request_id = $1 OR session_id = $1)
       AND (initiator_contact_id = $2 OR receiver_contact_id = $2)`,
    [requestId, contactId]
  );
  await pool.query(
    `UPDATE communication_requests
     SET status = 'ENDED', updated_at = NOW()
     WHERE request_id = $1 AND (from_contact_id = $2 OR to_contact_id = $2)`,
    [requestId, contactId]
  );
}

/**
 * Reconciles missing server-side contact records from an authenticated client recovery payload
 * (e.g., after DB reset/restore) WITHOUT silently overwriting trusted pinned public keys.
 */
export async function reconcileClientRecoveryAndBuildSnapshot(pool, { contactId, lastSyncVersion = 0, localContacts = [] }) {
  return withTransaction(pool, async (client) => {
    const conflicts = [];
    let restoredCount = 0;

    if (Array.isArray(localContacts)) {
      for (const item of localContacts.slice(0, 500)) {
        const peerId = String(item?.contactId || "").trim();
        if (!isValidContactId(peerId) || peerId === contactId) continue;

        const existing = await client.query(
          `SELECT peer_ed25519_spki_b64, version, status, updated_at
           FROM contact_relationships
           WHERE owner_contact_id = $1 AND peer_contact_id = $2`,
          [contactId, peerId]
        );
        const rawSpki = typeof item?.ed25519SpkiBase64 === "string" ? item.ed25519SpkiBase64.trim() : "";
        let incomingSpki = "";
        if (rawSpki) {
          try {
            incomingSpki = normalizeSpkiBase64(rawSpki);
          } catch {
            // Skip invalid/corrupted public key payloads instead of poisoning DB records
            continue;
          }
        }
        const incomingName = sanitizeDisplayName(item?.displayName || "");
        const incomingFp = typeof item?.fingerprintHex === "string" ? item.fingerprintHex.trim().slice(0, 128) : "";
        const incomingStatus = ["PENDING_OUT", "PENDING_IN", "ACCEPTED", "REJECTED"].includes(item?.status)
          ? item.status
          : "ACCEPTED";

        if (existing.rows.length === 0) {
          const nextVer = await bumpSyncVersion(client, contactId);
          await client.query(
            `INSERT INTO contact_relationships
             (owner_contact_id, peer_contact_id, peer_display_name, peer_ed25519_spki_b64, peer_fingerprint_hex, status, version, updated_at)
             VALUES ($1, $2, $3, $4, $5, $6, $7, NOW())`,
            [contactId, peerId, incomingName, incomingSpki, incomingFp, incomingStatus, nextVer]
          );
          restoredCount++;
        } else {
          const row = existing.rows[0];
          if (incomingSpki && isPublicKeyMismatch(row.peer_ed25519_spki_b64, incomingSpki)) {
            conflicts.push({ peerContactId: peerId, reason: "public_key_mismatch" });
            await client.query(
              `UPDATE contact_relationships SET key_mismatch_detected = TRUE, updated_at = NOW()
               WHERE owner_contact_id = $1 AND peer_contact_id = $2`,
              [contactId, peerId]
            );
          }
        }
      }
    }

    const syncRow = await client.query("SELECT global_version FROM sync_state WHERE contact_id = $1", [contactId]);
    const currentVersion = syncRow.rows.length > 0 ? Number(syncRow.rows[0].global_version) : 1;

    // Auto-expire overdue pending communication requests before building snapshot
    await client.query(
      `UPDATE communication_requests SET status = 'EXPIRED', updated_at = NOW()
       WHERE (to_contact_id = $1 OR from_contact_id = $1)
         AND status = 'PENDING' AND expires_at <= NOW()`,
      [contactId]
    );

    const contactsRes = await client.query(
      `SELECT peer_contact_id, peer_display_name, peer_ed25519_spki_b64, peer_x25519_public_hex,
              peer_fingerprint_hex, status, key_mismatch_detected, version, updated_at
       FROM contact_relationships
       WHERE owner_contact_id = $1 AND version >= $2
       ORDER BY updated_at DESC`,
      [contactId, Number(lastSyncVersion) > 0 ? Number(lastSyncVersion) : 0]
    );

    const requestsRes = await client.query(
      `SELECT request_id, from_contact_id, to_contact_id, request_type, status, version, expires_at, updated_at
       FROM communication_requests
       WHERE (to_contact_id = $1 OR from_contact_id = $1)
         AND status IN ('PENDING', 'ACCEPTED')
       ORDER BY updated_at DESC
       LIMIT 100`,
      [contactId]
    );

    return {
      syncVersion: currentVersion,
      restoredCount,
      conflicts,
      contacts: contactsRes.rows.map((r) => ({
        contactId: r.peer_contact_id,
        displayName: r.peer_display_name,
        ed25519SpkiBase64: r.peer_ed25519_spki_b64,
        x25519PublicHex: r.peer_x25519_public_hex,
        fingerprintHex: r.peer_fingerprint_hex,
        status: r.status,
        keyMismatch: r.key_mismatch_detected,
        version: Number(r.version),
        updatedAt: new Date(r.updated_at).getTime(),
      })),
      communicationRequests: requestsRes.rows.map((r) => ({
        requestId: r.request_id,
        fromContactId: r.from_contact_id,
        toContactId: r.to_contact_id,
        requestType: r.request_type,
        status: r.status,
        version: Number(r.version),
        expiresAt: new Date(r.expires_at).getTime(),
        updatedAt: new Date(r.updated_at).getTime(),
      })),
    };
  });
}

export async function purgeExpiredNoncesAndEvents(pool) {
  await pool.query("DELETE FROM auth_nonces WHERE expires_at < NOW() - INTERVAL '5 minutes'");
  await pool.query("DELETE FROM processed_events WHERE processed_at < NOW() - INTERVAL '24 hours'");
}
