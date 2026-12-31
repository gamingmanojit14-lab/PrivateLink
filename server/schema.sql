-- PrivateLink Persistent PostgreSQL Schema (v2.0)
-- Enforces global uniqueness for server-generated 12-digit Contact IDs,
-- public-key ownership, versioned sync snapshots, and permission-gated sessions.
-- Private keys, chat message bodies, voice notes, and transferred files are NEVER stored here.

CREATE TABLE IF NOT EXISTS user_identities (
    contact_id          VARCHAR(12) PRIMARY KEY CHECK (contact_id ~ '^[0-9]{12}$'),
    ed25519_spki_base64 TEXT        NOT NULL UNIQUE,
    x25519_public_hex   TEXT        NOT NULL DEFAULT '',
    fingerprint_hex     VARCHAR(128) NOT NULL,
    display_name        VARCHAR(80) NOT NULL DEFAULT '',
    version             BIGINT      NOT NULL DEFAULT 1,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS devices (
    device_id    VARCHAR(64) PRIMARY KEY,
    contact_id   VARCHAR(12) NOT NULL REFERENCES user_identities(contact_id) ON DELETE CASCADE,
    device_label VARCHAR(80) NOT NULL DEFAULT 'Android',
    last_auth_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    created_at   TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_devices_contact_id ON devices(contact_id);

CREATE TABLE IF NOT EXISTS auth_nonces (
    nonce_id      VARCHAR(64) PRIMARY KEY,
    contact_id    VARCHAR(12) NOT NULL,
    challenge_b64 TEXT        NOT NULL,
    expires_at    TIMESTAMPTZ NOT NULL,
    consumed_at   TIMESTAMPTZ,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_auth_nonces_expires ON auth_nonces(expires_at);

CREATE TABLE IF NOT EXISTS contact_relationships (
    owner_contact_id        VARCHAR(12) NOT NULL REFERENCES user_identities(contact_id) ON DELETE CASCADE,
    peer_contact_id         VARCHAR(12) NOT NULL,
    peer_display_name       VARCHAR(80) NOT NULL DEFAULT '',
    peer_ed25519_spki_b64   TEXT        NOT NULL DEFAULT '',
    peer_x25519_public_hex  TEXT        NOT NULL DEFAULT '',
    peer_fingerprint_hex    VARCHAR(128) NOT NULL DEFAULT '',
    status                  VARCHAR(24) NOT NULL CHECK (status IN ('PENDING_OUT', 'PENDING_IN', 'ACCEPTED', 'REJECTED', 'BLOCKED')),
    key_mismatch_detected   BOOLEAN     NOT NULL DEFAULT FALSE,
    version                 BIGINT      NOT NULL DEFAULT 1,
    created_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (owner_contact_id, peer_contact_id)
);

CREATE INDEX IF NOT EXISTS idx_contact_rel_owner_ver ON contact_relationships(owner_contact_id, version);

CREATE TABLE IF NOT EXISTS communication_requests (
    request_id       VARCHAR(64) PRIMARY KEY,
    from_contact_id  VARCHAR(12) NOT NULL,
    to_contact_id    VARCHAR(12) NOT NULL,
    request_type     VARCHAR(24) NOT NULL CHECK (request_type IN ('chat', 'audio', 'video', 'media_transfer')),
    status           VARCHAR(24) NOT NULL CHECK (status IN ('PENDING', 'ACCEPTED', 'REJECTED', 'EXPIRED', 'ENDED')),
    metadata_json    JSONB       NOT NULL DEFAULT '{}'::jsonb,
    version          BIGINT      NOT NULL DEFAULT 1,
    expires_at       TIMESTAMPTZ NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_comm_req_to_status ON communication_requests(to_contact_id, status);
CREATE INDEX IF NOT EXISTS idx_comm_req_from_status ON communication_requests(from_contact_id, status);
CREATE INDEX IF NOT EXISTS idx_comm_req_expires ON communication_requests(expires_at);

CREATE TABLE IF NOT EXISTS accepted_sessions (
    session_id            VARCHAR(64) PRIMARY KEY,
    request_id            VARCHAR(64) NOT NULL UNIQUE REFERENCES communication_requests(request_id) ON DELETE CASCADE,
    initiator_contact_id  VARCHAR(12) NOT NULL,
    receiver_contact_id   VARCHAR(12) NOT NULL,
    session_type          VARCHAR(24) NOT NULL CHECK (session_type IN ('chat', 'audio', 'video', 'media_transfer')),
    status                VARCHAR(24) NOT NULL CHECK (status IN ('ACTIVE', 'ENDED')),
    version               BIGINT      NOT NULL DEFAULT 1,
    started_at            TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    ended_at              TIMESTAMPTZ
);

CREATE INDEX IF NOT EXISTS idx_sessions_peers ON accepted_sessions(initiator_contact_id, receiver_contact_id, status);

CREATE TABLE IF NOT EXISTS sync_state (
    contact_id     VARCHAR(12) PRIMARY KEY REFERENCES user_identities(contact_id) ON DELETE CASCADE,
    global_version BIGINT      NOT NULL DEFAULT 1,
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- Atomic deduplication record for client events sent across reconnects
CREATE TABLE IF NOT EXISTS processed_events (
    event_id      VARCHAR(96) PRIMARY KEY,
    contact_id    VARCHAR(12) NOT NULL,
    event_type    VARCHAR(48) NOT NULL,
    processed_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_processed_events_time ON processed_events(processed_at);
