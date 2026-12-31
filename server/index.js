import "dotenv/config";
import http from "node:http";
import express from "express";
import { WebSocketServer, WebSocket } from "ws";
import {
  checkDbHealth,
  consumeAuthNonce,
  createCommunicationRequest,
  createContactRequest,
  createPool,
  endAcceptedSession,
  getIdentityByContactId,
  hasActiveAuthorizedSession,
  initializeSchema,
  purgeExpiredNoncesAndEvents,
  reconcileClientRecoveryAndBuildSnapshot,
  recordDeviceAuth,
  recordProcessedEvent,
  registerOrFetchIdentity,
  respondCommunicationRequest,
  respondToContactRequest,
  storeAuthNonce,
} from "./db.js";
import {
  deriveContactIdFromSpkiBase64,
  generateChallengeNonce,
  isValidContactId,
  makeEvent,
  normalizeSpkiBase64,
  sanitizeId,
  VALID_REQUEST_TYPES,
  VALID_SIGNAL_KINDS,
  verifyEd25519ChallengeSignature,
} from "./protocol.js";

const ALLOWED_ORIGINS = new Set(
  String(process.env.ALLOWED_ORIGINS || "")
    .split(",")
    .map((s) => s.trim())
    .filter(Boolean)
);
const DEDUP_EVENT_TYPES = new Set([
  "contact_request",
  "contact_response",
  "sync_request",
  "communication_request",
  "communication_response",
  "signal",
]);

const PORT = Number(process.env.PORT || 10000);
const MAX_PAYLOAD_BYTES = 64 * 1024;
const HEARTBEAT_SWEEP_MS = 25_000;
const RATE_LIMIT_WINDOW_MS = 10_000;
const RATE_LIMIT_MAX_MSGS = 120;

const app = express();
app.use(express.json({ limit: "32kb" }));

const pool = createPool();

// Live ephemeral presence map (contactId -> Set<WebSocket>)
// NEVER used for permanent data; rebuilt automatically as devices reconnect & authenticate.
const onlineSockets = new Map();

function addOnlineSocket(contactId, ws) {
  let set = onlineSockets.get(contactId);
  if (!set) {
    set = new Set();
    onlineSockets.set(contactId, set);
  }
  set.add(ws);
}

function removeOnlineSocket(contactId, ws) {
  const set = onlineSockets.get(contactId);
  if (!set) return;
  set.delete(ws);
  if (set.size === 0) onlineSockets.delete(contactId);
}

function isOnline(contactId) {
  const set = onlineSockets.get(contactId);
  if (!set) return false;
  for (const s of set) {
    if (s.readyState === WebSocket.OPEN) return true;
  }
  return false;
}

function sendToUser(contactId, jsonString) {
  const set = onlineSockets.get(contactId);
  if (!set) return false;
  let delivered = false;
  for (const s of set) {
    if (s.readyState === WebSocket.OPEN) {
      s.send(jsonString);
      delivered = true;
    }
  }
  return delivered;
}

app.get("/health", async (_req, res) => {
  const db = await checkDbHealth(pool);
  const statusCode = db.healthy ? 200 : 503;
  res.status(statusCode).json({
    ok: db.healthy,
    service: "privatelink-signaling",
    version: "2.0.0",
    db: db.healthy ? "ok" : "unavailable",
    dbLatencyMs: db.latencyMs ?? null,
    onlineCount: onlineSockets.size,
    timestamp: Date.now(),
  });
});

app.get("/", (_req, res) => {
  res.json({
    service: "PrivateLink Self-Recovering P2P Signaling Server",
    wsEndpoint: "/ws",
    healthEndpoint: "/health",
  });
});

const server = http.createServer(app);

// Accept WebSocket connections on /ws (primary v2) and / (legacy compatibility)
const wss = new WebSocketServer({
  noServer: true,
  maxPayload: MAX_PAYLOAD_BYTES,
});

server.on("upgrade", (req, socket, head) => {
  const origin = String(req.headers.origin || "").trim();
  if (ALLOWED_ORIGINS.size > 0 && origin && !ALLOWED_ORIGINS.has(origin)) {
    socket.write("HTTP/1.1 403 Forbidden\r\n\r\n");
    socket.destroy();
    return;
  }
  const pathname = new URL(req.url || "/", "http://localhost").pathname;
  if (pathname !== "/ws" && pathname !== "/") {
    socket.write("HTTP/1.1 404 Not Found\r\n\r\n");
    socket.destroy();
    return;
  }
  wss.handleUpgrade(req, socket, head, (ws) => {
    wss.emit("connection", ws, req, pathname);
  });
});

wss.on("connection", (ws) => {
  ws.isAlive = true;
  ws.authenticatedContactId = null;
  ws.pendingAuth = null; // { nonceId, contactId, spkiBase64, deviceId }
  ws.msgWindowStart = Date.now();
  ws.msgCount = 0;

  ws.on("pong", () => {
    ws.isAlive = true;
  });

  ws.on("message", async (rawData) => {
    ws.isAlive = true;

    // Simple per-connection rate limiter
    const now = Date.now();
    if (now - ws.msgWindowStart > RATE_LIMIT_WINDOW_MS) {
      ws.msgWindowStart = now;
      ws.msgCount = 0;
    }
    if (++ws.msgCount > RATE_LIMIT_MAX_MSGS) {
      ws.send(makeEvent("error", { code: "rate_limited", message: "Too many messages" }));
      return;
    }

    let msg;
    try {
      msg = JSON.parse(rawData.toString("utf8"));
    } catch {
      ws.send(makeEvent("error", { code: "bad_json", message: "Invalid JSON payload" }));
      return;
    }

    const type = String(msg?.type || "");
    const eventId = sanitizeId(msg?.eventId || "", 96);

    try {
      if (ws.authenticatedContactId && eventId && DEDUP_EVENT_TYPES.has(type)) {
        const fresh = await recordProcessedEvent(pool, eventId, ws.authenticatedContactId, type);
        if (!fresh) {
          ws.send(makeEvent("ack", { eventId, duplicate: true }));
          return;
        }
      }

      switch (type) {
        // 1. Server-generated globally unique 12-digit Contact ID registration
        case "register": {
          const spki = normalizeSpkiBase64(String(msg.publicKey || "").trim());
          const reg = await registerOrFetchIdentity(pool, {
            ed25519SpkiBase64: spki,
            x25519PublicHex: msg.x25519PublicHex || "",
            displayName: msg.displayName || "",
            deviceId: sanitizeId(msg.deviceId || "", 64),
            deviceLabel: msg.deviceLabel || "Android",
            requestedLegacyContactId: msg.legacyContactId || null,
          });
          ws.send(
            makeEvent("register_ok", {
              eventId,
              contactId: reg.contactId,
              userId: reg.contactId,
              fingerprintHex: reg.fingerprintHex,
              version: reg.version,
              created: reg.created,
            })
          );
          break;
        }

        // 2. Cryptographic signed-nonce challenge authentication (NEVER trusts token/ID alone)
        case "authenticate":
        case "auth_start": {
          const isLegacy = type === "auth_start";
          if (msg.signature && msg.nonceId) {
            // Step 2 of v2 authenticate
            const pending = ws.pendingAuth;
            if (!pending || pending.nonceId !== msg.nonceId) {
              ws.send(makeEvent("auth_error", { code: "no_challenge", message: "Missing or expired challenge" }));
              return;
            }
            const challengeB64 = await consumeAuthNonce(pool, pending.nonceId, pending.contactId);
            if (!challengeB64) {
              ws.pendingAuth = null;
              ws.send(makeEvent("auth_error", { code: "nonce_expired", message: "Challenge expired or replayed" }));
              return;
            }
            const valid = verifyEd25519ChallengeSignature(pending.spkiBase64, challengeB64, msg.signature);
            ws.pendingAuth = null;
            if (!valid) {
              ws.send(makeEvent("auth_error", { code: "bad_signature", message: "Ed25519 signature invalid" }));
              return;
            }
            ws.authenticatedContactId = pending.contactId;
            addOnlineSocket(pending.contactId, ws);
            await recordDeviceAuth(pool, pending.deviceId, pending.contactId, msg.deviceLabel || "Android");
            ws.send(
              makeEvent("auth_ok", {
                eventId,
                contactId: pending.contactId,
                userId: pending.contactId,
                online: true,
                protocolVersion: 2,
              })
            );
            return;
          }

          // Step 1: issue single-use cryptographic challenge nonce
          const spki = normalizeSpkiBase64(String(msg.publicKey || "").trim());

          let contactId = sanitizeId(msg.contactId || msg.userId || "", 12);
          let identity = isValidContactId(contactId) ? await getIdentityByContactId(pool, contactId) : null;

          if (!identity) {
            // Register identity automatically if public key is new (preserves backward compatibility)
            const reg = await registerOrFetchIdentity(pool, {
              ed25519SpkiBase64: spki,
              displayName: msg.displayName || "",
              deviceId: sanitizeId(msg.deviceId || "", 64),
              requestedLegacyContactId: isLegacy ? deriveContactIdFromSpkiBase64(spki) : null,
            });
            contactId = reg.contactId;
            identity = await getIdentityByContactId(pool, contactId);
          } else if (normalizeSpkiBase64(identity.ed25519_spki_base64) !== spki) {
            ws.send(makeEvent("auth_error", { code: "key_mismatch", message: "Public key does not match Contact ID" }));
            return;
          }

          const { nonceId, challengeBase64, expiresAt } = generateChallengeNonce();
          await storeAuthNonce(pool, { nonceId, contactId, challengeBase64, expiresAt });
          ws.pendingAuth = {
            nonceId,
            contactId,
            spkiBase64: identity.ed25519_spki_base64,
            deviceId: sanitizeId(msg.deviceId || "", 64),
          };
          ws.send(
            makeEvent("auth_challenge", {
              eventId,
              nonceId,
              contactId,
              challenge: challengeBase64,
            })
          );
          break;
        }

        // Legacy step 2 proof verification
        case "auth_proof": {
          const pending = ws.pendingAuth;
          if (!pending || typeof msg.signature !== "string" || msg.signature.trim().length === 0) {
            ws.send(makeEvent("auth_error", { code: "no_challenge", message: "Missing challenge or signature" }));
            return;
          }
          const challengeB64 = await consumeAuthNonce(pool, pending.nonceId, pending.contactId);
          ws.pendingAuth = null;
          if (!challengeB64 || !verifyEd25519ChallengeSignature(pending.spkiBase64, challengeB64, msg.signature)) {
            ws.send(makeEvent("auth_error", { code: "bad_signature", message: "Ed25519 signature invalid" }));
            return;
          }
          ws.authenticatedContactId = pending.contactId;
          addOnlineSocket(pending.contactId, ws);
          await recordDeviceAuth(pool, pending.deviceId, pending.contactId, msg.deviceLabel || "Android");
          ws.send(makeEvent("auth_ok", { contactId: pending.contactId, userId: pending.contactId, online: true }));
          break;
        }

        case "heartbeat":
        case "ping": {
          if (!ws.authenticatedContactId) {
            ws.send(makeEvent("error", { code: "unauthenticated", message: "Authenticate first" }));
            return;
          }
          ws.send(makeEvent("heartbeat_ack", { eventId, online: true }));
          break;
        }

        case "lookup_contact":
        case "lookup": {
          if (!ws.authenticatedContactId) {
            ws.send(makeEvent("error", { code: "unauthenticated", message: "Authenticate first" }));
            return;
          }
          const targetId = sanitizeId(msg.contactId || msg.userId || "", 12);
          if (!isValidContactId(targetId)) {
            ws.send(makeEvent("error", { code: "bad_contact_id", message: "12-digit Contact ID required" }));
            return;
          }
          const identity = await getIdentityByContactId(pool, targetId);
          ws.send(
            makeEvent(type === "lookup_contact" ? "lookup_contact_result" : "lookup_result", {
              eventId,
              contactId: targetId,
              userId: targetId,
              exists: Boolean(identity),
              online: isOnline(targetId),
              publicKey: identity?.ed25519_spki_base64 || "",
              fingerprintHex: identity?.fingerprint_hex || "",
              displayName: identity?.display_name || "",
            })
          );
          break;
        }

        // Contact request & mutual public key exchange
        case "contact_request": {
          if (!ws.authenticatedContactId) {
            ws.send(makeEvent("error", { code: "unauthenticated", message: "Authenticate first" }));
            return;
          }
          const toId = sanitizeId(msg.toContactId || msg.to || "", 12);
          if (!isValidContactId(toId) || toId === ws.authenticatedContactId) {
            ws.send(makeEvent("error", { code: "bad_contact_id", message: "Valid peer Contact ID required" }));
            return;
          }
          const res = await createContactRequest(pool, {
            fromContactId: ws.authenticatedContactId,
            toContactId: toId,
            displayName: msg.displayName || "",
          });
          ws.send(
            makeEvent("ack", {
              eventId,
              action: "contact_request",
              toContactId: toId,
              alreadyAccepted: res.alreadyAccepted,
              keyMismatch: Boolean(res.keyMismatch),
              peerPublicKey: res.peer.ed25519_spki_base64,
              peerFingerprintHex: res.peer.fingerprint_hex,
            })
          );
          if (!res.alreadyAccepted) {
            sendToUser(
              toId,
              makeEvent("contact_request", {
                fromContactId: ws.authenticatedContactId,
                displayName: res.sender.display_name || ws.authenticatedContactId,
                publicKey: res.sender.ed25519_spki_base64,
                fingerprintHex: res.sender.fingerprint_hex,
                version: res.receiverVersion,
              })
            );
          }
          break;
        }

        case "contact_response": {
          if (!ws.authenticatedContactId) {
            ws.send(makeEvent("error", { code: "unauthenticated", message: "Authenticate first" }));
            return;
          }
          const peerId = sanitizeId(msg.peerContactId || msg.to || "", 12);
          const accept = Boolean(msg.accept);
          const res = await respondToContactRequest(pool, {
            responderContactId: ws.authenticatedContactId,
            peerContactId: peerId,
            accept,
          });
          if (!res.ok) {
            ws.send(makeEvent("error", { code: res.error, message: "No pending incoming contact request" }));
            return;
          }
          ws.send(
            makeEvent("contact_response", {
              eventId,
              peerContactId: peerId,
              status: res.status,
              publicKey: res.peer.ed25519_spki_base64,
              fingerprintHex: res.peer.fingerprint_hex,
              keyMismatch: res.keyMismatch,
              version: res.responderVersion,
            })
          );
          sendToUser(
            peerId,
            makeEvent("contact_response", {
              peerContactId: ws.authenticatedContactId,
              status: res.status,
              publicKey: res.responder.ed25519_spki_base64,
              fingerprintHex: res.responder.fingerprint_hex,
              version: res.peerVersion,
            })
          );
          break;
        }

        // Versioned self-recovery synchronization
        case "sync_request": {
          if (!ws.authenticatedContactId) {
            ws.send(makeEvent("error", { code: "unauthenticated", message: "Authenticate first" }));
            return;
          }
          const snapshot = await reconcileClientRecoveryAndBuildSnapshot(pool, {
            contactId: ws.authenticatedContactId,
            lastSyncVersion: Number(msg.lastSyncVersion || 0),
            localContacts: Array.isArray(msg.localContacts) ? msg.localContacts : [],
          });
          ws.send(
            makeEvent("sync_snapshot", {
              eventId,
              ...snapshot,
            })
          );
          break;
        }

        // Permission-based communication requests (chat, audio, video, media_transfer)
        case "communication_request": {
          if (!ws.authenticatedContactId) {
            ws.send(makeEvent("error", { code: "unauthenticated", message: "Authenticate first" }));
            return;
          }
          const toId = sanitizeId(msg.toContactId || msg.to || "", 12);
          const reqType = String(msg.requestType || "chat").toLowerCase();
          if (!isValidContactId(toId) || !VALID_REQUEST_TYPES.has(reqType)) {
            ws.send(makeEvent("error", { code: "bad_request", message: "Invalid target or requestType" }));
            return;
          }
          const reqId = sanitizeId(msg.requestId || "", 64) || undefined;
          const saved = await createCommunicationRequest(pool, {
            requestId: reqId,
            fromContactId: ws.authenticatedContactId,
            toContactId: toId,
            requestType: reqType,
            metadata: msg.metadata || {},
          });
          if (!saved) {
            ws.send(makeEvent("ack", { eventId, action: "communication_request", duplicate: true }));
            return;
          }
          const sender = await getIdentityByContactId(pool, ws.authenticatedContactId);
          const delivered = sendToUser(
            toId,
            makeEvent("communication_request", {
              requestId: saved.request_id,
              fromContactId: ws.authenticatedContactId,
              fromDisplayName: sender?.display_name || ws.authenticatedContactId,
              fromPublicKey: sender?.ed25519_spki_base64 || "",
              requestType: reqType,
              expiresAt: new Date(saved.expires_at).getTime(),
              version: Number(saved.version),
            })
          );
          ws.send(
            makeEvent("ack", {
              eventId,
              action: "communication_request",
              requestId: saved.request_id,
              delivered,
              expiresAt: new Date(saved.expires_at).getTime(),
            })
          );
          break;
        }

        case "communication_response": {
          if (!ws.authenticatedContactId) {
            ws.send(makeEvent("error", { code: "unauthenticated", message: "Authenticate first" }));
            return;
          }
          const reqId = sanitizeId(msg.requestId || "", 64);
          const accept = Boolean(msg.accept);
          const res = await respondCommunicationRequest(pool, {
            requestId: reqId,
            responderContactId: ws.authenticatedContactId,
            accept,
          });
          if (!res.ok) {
            ws.send(makeEvent("error", { code: res.error, message: `Request ${res.error}`, requestId: reqId }));
            return;
          }
          ws.send(
            makeEvent("communication_response", {
              eventId,
              requestId: reqId,
              status: res.status,
              sessionId: res.session?.session_id || null,
              version: res.version,
            })
          );
          sendToUser(
            res.request.from_contact_id,
            makeEvent("communication_response", {
              requestId: reqId,
              peerContactId: ws.authenticatedContactId,
              requestType: res.request.request_type,
              status: res.status,
              sessionId: res.session?.session_id || null,
              version: res.version,
            })
          );
          break;
        }

        // Strict permission-verified WebRTC signaling relay (NO chat/media/file bytes allowed)
        case "signal": {
          if (!ws.authenticatedContactId) {
            ws.send(makeEvent("error", { code: "unauthenticated", message: "Authenticate first" }));
            return;
          }
          const toId = sanitizeId(msg.toContactId || msg.to || "", 12);
          const reqId = sanitizeId(msg.requestId || msg.sessionId || msg.callId || "", 64);
          const kind = String(msg.kind || "").toLowerCase();
          if (!isValidContactId(toId) || !reqId || !VALID_SIGNAL_KINDS.has(kind)) {
            ws.send(makeEvent("error", { code: "bad_signal", message: "Invalid signal envelope" }));
            return;
          }
          if (kind === "hangup" || kind === "cancel") {
            await endAcceptedSession(pool, reqId, ws.authenticatedContactId);
          } else {
            const authorized = await hasActiveAuthorizedSession(pool, reqId, ws.authenticatedContactId, toId);
            if (!authorized) {
              ws.send(makeEvent("error", { code: "not_authorized", message: "Receiver has not accepted this request" }));
              return;
            }
          }
          const relayed = sendToUser(
            toId,
            makeEvent("signal", {
              fromContactId: ws.authenticatedContactId,
              requestId: reqId,
              kind,
              payload: msg.payload || {},
            })
          );
          ws.send(makeEvent("ack", { eventId, action: "signal", kind, delivered: relayed }));
          break;
        }

        // Legacy Render protocol compatibility (keeps older clients working during upgrade)
        case "call_invite": {
          if (!ws.authenticatedContactId) return;
          const to = sanitizeId(msg.to || "", 12);
          const callId = sanitizeId(msg.callId || "", 64);
          const mode = msg.mode === "video" ? "video" : "audio";
          const sender = await getIdentityByContactId(pool, ws.authenticatedContactId);
          const delivered = sendToUser(
            to,
            makeEvent("incoming_call", {
              callId,
              from: ws.authenticatedContactId,
              mode,
              callerPublicKey: sender?.ed25519_spki_base64 || "",
            })
          );
          ws.send(makeEvent(delivered ? "call_ringing" : "call_unavailable", { callId, from: to }));
          break;
        }

        case "call_accept":
        case "call_reject":
        case "call_cancel":
        case "hangup": {
          if (!ws.authenticatedContactId) return;
          const to = sanitizeId(msg.to || "", 12);
          const callId = sanitizeId(msg.callId || "", 64);
          if (!isValidContactId(to) || !callId) return;
          sendToUser(to, makeEvent(type, { from: ws.authenticatedContactId, callId }));
          break;
        }

        case "sdp_offer":
        case "sdp_answer": {
          if (!ws.authenticatedContactId) return;
          const to = sanitizeId(msg.to || "", 12);
          const callId = sanitizeId(msg.callId || "", 64);
          const sdp = typeof msg.description?.sdp === "string" ? msg.description.sdp : "";
          if (!isValidContactId(to) || !callId || !sdp) return;
          sendToUser(
            to,
            makeEvent(type, {
              from: ws.authenticatedContactId,
              callId,
              description: { type: type === "sdp_offer" ? "offer" : "answer", sdp },
            })
          );
          break;
        }

        case "ice_candidate": {
          if (!ws.authenticatedContactId) return;
          const to = sanitizeId(msg.to || "", 12);
          const callId = sanitizeId(msg.callId || "", 64);
          const cand = typeof msg.candidate?.candidate === "string" ? msg.candidate.candidate : "";
          if (!isValidContactId(to) || !callId || !cand || cand.includes(" typ relay ")) return;
          sendToUser(
            to,
            makeEvent("ice_candidate", {
              from: ws.authenticatedContactId,
              callId,
              candidate: {
                candidate: cand,
                sdpMid: String(msg.candidate?.sdpMid || "0").slice(0, 16),
                sdpMLineIndex: Number.isInteger(msg.candidate?.sdpMLineIndex) ? msg.candidate.sdpMLineIndex : 0,
              },
            })
          );
          break;
        }

        default:
          ws.send(makeEvent("error", { code: "unknown_event", message: `Unsupported event type: ${type}` }));
      }
    } catch (err) {
      ws.send(makeEvent("error", { code: "server_error", message: "Request failed safely" }));
    }
  });

  ws.on("close", () => {
    if (ws.authenticatedContactId) {
      removeOnlineSocket(ws.authenticatedContactId, ws);
    }
  });
});

// Keep-alive ping sweep cleans dead TCP sockets left by mobile network drops
const heartbeatInterval = setInterval(() => {
  for (const ws of wss.clients) {
    if (!ws.isAlive) {
      ws.terminate();
      continue;
    }
    ws.isAlive = false;
    ws.ping();
  }
}, HEARTBEAT_SWEEP_MS);

// Periodic cleanup of expired nonces and deduplication rows
const purgeInterval = setInterval(() => {
  purgeExpiredNoncesAndEvents(pool).catch(() => {});
}, 5 * 60_000);

async function start() {
  await initializeSchema(pool);
  server.listen(PORT, () => {
    console.log(`PrivateLink signaling server v2.0 listening on :${PORT} (/ws, /health)`);
  });
}

function shutdown() {
  clearInterval(heartbeatInterval);
  clearInterval(purgeInterval);
  wss.close(() => {
    server.close(() => {
      pool.end().finally(() => process.exit(0));
    });
  });
}

process.on("SIGTERM", shutdown);
process.on("SIGINT", shutdown);

start().catch((err) => {
  console.error("Failed to start server:", err.message);
  process.exit(1);
});
