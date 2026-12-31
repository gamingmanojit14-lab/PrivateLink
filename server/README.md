# PrivateLink Render Signaling Server (v2.0)

Pure P2P WebRTC signaling, signed-nonce Ed25519 authentication, server-generated unique 12-digit Contact IDs, contact synchronization, and permission-gated communication backed by persistent PostgreSQL.

**Never stored on Render/PostgreSQL:** Private keys, chat message bodies, voice notes, images, videos, or transferred files.

## Endpoints
- HTTP Health: `GET /health` (checks PostgreSQL connectivity)
- WebSocket (v2 + legacy compatible): `wss://<your-service>.onrender.com/ws` (legacy `/` also accepted)

## Deploy on Render
1. Push this repository to GitHub.
2. In Render Dashboard: **New → Blueprint** and select this repo using `server/render.yaml` (creates both PostgreSQL and the Node Web Service automatically), **or** create them manually:
   - Create a **PostgreSQL** database on Render.
   - Create a **Web Service** with **Root Directory:** `server`, **Build Command:** `npm install`, **Start Command:** `npm start`, **Health Check Path:** `/health`.
   - Set environment variables: `DATABASE_URL` (Internal Database URL), `PG_SSL=true` (verified TLS is enabled by default; set `PG_SSL_ALLOW_SELF_SIGNED=true` only if your PostgreSQL instance uses a self-signed certificate). Optional: `ALLOWED_ORIGINS` (comma-separated WebSocket upgrade origins when accessed from browser clients).
3. The server automatically applies `schema.sql` idempotently on startup (`CREATE TABLE IF NOT EXISTS`).

## PostgreSQL Backup & Restore
```bash
# Backup
pg_dump "$DATABASE_URL" --no-owner --format=custom --file=privatelink_backup.dump

# Restore
pg_restore --clean --if-exists --no-owner --dbname="$DATABASE_URL" privatelink_backup.dump
```

## Exact WebSocket JSON Protocol (`/ws`)
- `register`: `{ "type": "register", "publicKey": "<b64-der-spki>", "displayName": "Alice", "deviceId": "<uuid>" }` → `register_ok`
- `authenticate` (step 1): `{ "type": "authenticate", "contactId": "123456789012", "publicKey": "<b64>", "deviceId": "<uuid>" }` → `auth_challenge` (`{ nonceId, challenge }`)
- `authenticate` (step 2): `{ "type": "authenticate", "nonceId": "<id>", "signature": "<b64-ed25519-sig>" }` → `auth_ok`
- `heartbeat`: `{ "type": "heartbeat" }` → `heartbeat_ack`
- `lookup_contact`: `{ "type": "lookup_contact", "contactId": "<12-digit>" }` → `lookup_contact_result`
- `contact_request`: `{ "type": "contact_request", "toContactId": "<12-digit>", "displayName": "..." }`
- `contact_response`: `{ "type": "contact_response", "peerContactId": "<12-digit>", "accept": true }`
- `sync_request`: `{ "type": "sync_request", "lastSyncVersion": 0, "localContacts": [...] }` → `sync_snapshot`
- `communication_request`: `{ "type": "communication_request", "requestId": "<id>", "toContactId": "<12-digit>", "requestType": "chat|audio|video|media_transfer" }`
- `communication_response`: `{ "type": "communication_response", "requestId": "<id>", "accept": true }`
- `signal`: `{ "type": "signal", "requestId": "<id>", "toContactId": "<12-digit>", "kind": "sdp_offer|sdp_answer|ice_candidate|hangup|cancel", "payload": {...} }`
