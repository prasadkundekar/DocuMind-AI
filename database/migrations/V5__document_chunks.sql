-- Phase 4 (Stage 4A): AI-schema fencing table and pgvector chunk storage.
-- Executed by documind_migrator. DML privileges inherited from V1__foundation.sql.
-- Cross-schema FKs execute with table-owner (documind_migrator) rights; no runtime cross-schema grant needed.
-- documind_backend has no access to the ai schema.

CREATE TABLE ai.document_ingestions (
    document_id       uuid        PRIMARY KEY,
    owner_id          uuid        NOT NULL,
    fencing_token     bigint      NOT NULL DEFAULT 0,
    active_lease_id   uuid        NULL,
    embedding_model   text        NOT NULL,
    chunk_count       integer     NOT NULL DEFAULT 0,
    last_committed_at timestamptz NULL,
    updated_at        timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT fk_doc_ingestions_document_owner
        FOREIGN KEY (document_id, owner_id)
        REFERENCES app.documents (id, owner_id)
        ON DELETE CASCADE,
    CONSTRAINT chk_doc_ingestions_fence CHECK (fencing_token >= 0),
    CONSTRAINT chk_doc_ingestions_model_not_blank CHECK (char_length(btrim(embedding_model)) > 0),
    CONSTRAINT chk_doc_ingestions_chunks CHECK (chunk_count >= 0)
);

CREATE INDEX idx_doc_ingestions_owner ON ai.document_ingestions (owner_id);

CREATE TABLE ai.document_chunks (
    id                  uuid        PRIMARY KEY DEFAULT uuidv7(),
    document_id         uuid        NOT NULL,
    owner_id            uuid        NOT NULL,
    chunk_index         integer     NOT NULL,
    content             text        NOT NULL,
    content_hash        text        NOT NULL,
    page_start          integer     NULL,
    page_end            integer     NULL,
    section             text        NULL,
    token_count         integer     NOT NULL,
    char_count          integer     NOT NULL,
    embedding           vector(384) NOT NULL,
    embedding_model     text        NOT NULL,
    embedding_dimension integer     NOT NULL DEFAULT 384,
    -- Approved multilingual-safe full-text configuration ('simple').
    tsv                 tsvector    GENERATED ALWAYS AS (to_tsvector('simple', content)) STORED,
    created_at          timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT fk_document_chunks_document_owner
        FOREIGN KEY (document_id, owner_id)
        REFERENCES app.documents (id, owner_id)
        ON DELETE CASCADE,
    CONSTRAINT uq_document_chunks_doc_idx UNIQUE (document_id, chunk_index),
    CONSTRAINT chk_chunks_index CHECK (chunk_index >= 0),
    CONSTRAINT chk_chunks_content_not_blank CHECK (char_length(btrim(content)) > 0),
    CONSTRAINT chk_chunks_hash_hex CHECK (content_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_chunks_pages CHECK (
        (page_start IS NULL AND page_end IS NULL)
        OR (page_start IS NOT NULL AND page_end IS NOT NULL AND page_start >= 1 AND page_end >= page_start)
    ),
    CONSTRAINT chk_chunks_token_count CHECK (token_count > 0),
    CONSTRAINT chk_chunks_char_count CHECK (char_count > 0),
    CONSTRAINT chk_chunks_embedding_dim CHECK (embedding_dimension = 384)
);

CREATE INDEX idx_document_chunks_owner_doc
    ON ai.document_chunks (owner_id, document_id);

CREATE INDEX idx_document_chunks_embedding_hnsw
    ON ai.document_chunks USING hnsw (embedding vector_cosine_ops)
    WITH (m = 16, ef_construction = 64);

CREATE INDEX idx_document_chunks_tsv_gin
    ON ai.document_chunks USING gin (tsv);

