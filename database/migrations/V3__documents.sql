-- Phase 3 (Stage 3A): collections and documents tables.
-- Default DML privileges for documind_backend are inherited from V1__foundation.sql.
-- documind_ai has no access to the app schema.

CREATE TABLE app.collections (
    id          uuid        PRIMARY KEY DEFAULT uuidv7(),
    owner_id    uuid        NOT NULL REFERENCES app.users(id) ON DELETE CASCADE,
    name        text        NOT NULL,
    description text        NULL,
    created_at  timestamptz NOT NULL DEFAULT now(),
    updated_at  timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT chk_collections_name_len CHECK (char_length(btrim(name)) BETWEEN 1 AND 100),
    CONSTRAINT chk_collections_description_len CHECK (description IS NULL OR char_length(description) <= 500),
    -- Target for composite FK enforcing same-owner collection assignment on app.documents.
    CONSTRAINT uq_collections_id_owner UNIQUE (id, owner_id)
);

CREATE UNIQUE INDEX uq_collections_owner_name_lower ON app.collections (owner_id, lower(name));
CREATE INDEX idx_collections_owner_id ON app.collections (owner_id);

CREATE TABLE app.documents (
    id             uuid        PRIMARY KEY DEFAULT uuidv7(),
    owner_id       uuid        NOT NULL REFERENCES app.users(id) ON DELETE CASCADE,
    collection_id  uuid        NULL,
    filename       text        NOT NULL,
    media_type     text        NOT NULL,
    size_bytes     bigint      NOT NULL,
    sha256         text        NOT NULL,
    storage_key    text        NOT NULL UNIQUE,
    status         text        NOT NULL DEFAULT 'UPLOADED',
    failure_reason text        NULL,
    page_count     integer     NULL,
    created_at     timestamptz NOT NULL DEFAULT now(),
    updated_at     timestamptz NOT NULL DEFAULT now(),
    -- PostgreSQL 15+ (and 18) column-scoped ON DELETE SET NULL preserves owner_id.
    -- MATCH SIMPLE (default) permits collection_id IS NULL while enforcing owner match when non-null.
    CONSTRAINT fk_documents_collection_owner
        FOREIGN KEY (collection_id, owner_id)
        REFERENCES app.collections (id, owner_id)
        ON DELETE SET NULL (collection_id),
    CONSTRAINT uq_documents_owner_sha256 UNIQUE (owner_id, sha256),
    CONSTRAINT chk_documents_filename_len CHECK (char_length(btrim(filename)) BETWEEN 1 AND 255),
    CONSTRAINT chk_documents_media_type CHECK (media_type IN (
        'application/pdf',
        'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
        'text/plain'
    )),
    CONSTRAINT chk_documents_size_bytes CHECK (size_bytes > 0 AND size_bytes <= 26214400),
    CONSTRAINT chk_documents_sha256_hex CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_documents_status CHECK (status IN ('UPLOADED', 'PROCESSING', 'READY', 'FAILED')),
    CONSTRAINT chk_documents_page_count CHECK (page_count IS NULL OR page_count > 0)
);

CREATE INDEX idx_documents_owner_created ON app.documents (owner_id, created_at DESC);
CREATE INDEX idx_documents_owner_collection ON app.documents (owner_id, collection_id);
CREATE INDEX idx_documents_owner_status ON app.documents (owner_id, status);

