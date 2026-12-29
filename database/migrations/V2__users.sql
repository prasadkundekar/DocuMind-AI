-- Phase 2: user accounts and refresh token rotation with family-level reuse detection.
-- Default DML privileges for documind_backend are inherited from V1__foundation.sql.
-- documind_ai has no access to the app schema.

CREATE TABLE app.users (
    id            uuid        PRIMARY KEY DEFAULT uuidv7(),
    email         text        NOT NULL,
    password_hash text        NOT NULL,
    display_name  text        NOT NULL,
    role          text        NOT NULL DEFAULT 'USER',
    status        text        NOT NULL DEFAULT 'ACTIVE',
    created_at    timestamptz NOT NULL DEFAULT now(),
    updated_at    timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT chk_users_email_not_blank CHECK (char_length(btrim(email)) BETWEEN 3 AND 254),
    CONSTRAINT chk_users_display_name_len CHECK (char_length(btrim(display_name)) BETWEEN 1 AND 120),
    CONSTRAINT chk_users_role CHECK (role IN ('USER', 'ADMIN')),
    CONSTRAINT chk_users_status CHECK (status IN ('ACTIVE', 'DISABLED', 'LOCKED'))
);

CREATE UNIQUE INDEX uq_users_email_lower ON app.users (lower(email));

CREATE TABLE app.refresh_tokens (
    id             uuid        PRIMARY KEY DEFAULT uuidv7(),
    user_id        uuid        NOT NULL REFERENCES app.users(id) ON DELETE CASCADE,
    token_hash     text        NOT NULL UNIQUE,
    family_id      uuid        NOT NULL,
    replaced_by_id uuid        NULL REFERENCES app.refresh_tokens(id) ON DELETE SET NULL,
    expires_at     timestamptz NOT NULL,
    revoked_at     timestamptz NULL,
    created_at     timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT chk_refresh_tokens_hash_len CHECK (char_length(token_hash) = 64)
);

CREATE INDEX idx_refresh_tokens_user_id ON app.refresh_tokens (user_id);
CREATE INDEX idx_refresh_tokens_family_id ON app.refresh_tokens (family_id);
CREATE INDEX idx_refresh_tokens_active_family ON app.refresh_tokens (family_id) WHERE revoked_at IS NULL;
CREATE INDEX idx_refresh_tokens_expires_at ON app.refresh_tokens (expires_at);

