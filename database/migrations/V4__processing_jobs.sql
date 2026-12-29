-- Phase 4 (Stage 4A): composite owner key on documents, fencing sequence, and processing jobs.
-- Executed by documind_migrator. DML/sequence privileges inherited from V1__foundation.sql.
-- documind_ai has no access to the app schema.

ALTER TABLE app.documents
    ADD CONSTRAINT uq_documents_id_owner UNIQUE (id, owner_id);

-- Strictly monotonic fencing token shared across job attempts and document reprocesses.
-- documind_backend inherits USAGE, SELECT (permits nextval(), denies setval()).
CREATE SEQUENCE app.processing_fence_seq AS bigint START WITH 1 INCREMENT BY 1 NO CYCLE;

CREATE TABLE app.processing_jobs (
    id               uuid        PRIMARY KEY DEFAULT uuidv7(),
    document_id      uuid        NOT NULL,
    owner_id         uuid        NOT NULL,
    state            text        NOT NULL DEFAULT 'PENDING',
    attempts         integer     NOT NULL DEFAULT 0,
    max_attempts     integer     NOT NULL DEFAULT 3,
    fencing_token    bigint      NULL,
    lease_token      uuid        NULL,
    locked_at        timestamptz NULL,
    lease_expires_at timestamptz NULL,
    next_run_at      timestamptz NOT NULL DEFAULT now(),
    last_error       text        NULL,
    error_code       text        NULL,
    completed_at     timestamptz NULL,
    created_at       timestamptz NOT NULL DEFAULT now(),
    updated_at       timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT fk_processing_jobs_document_owner
        FOREIGN KEY (document_id, owner_id)
        REFERENCES app.documents (id, owner_id)
        ON DELETE CASCADE,
    CONSTRAINT chk_jobs_state
        CHECK (state IN ('PENDING', 'RUNNING', 'RETRY_WAIT', 'COMPLETED', 'FAILED')),
    CONSTRAINT chk_jobs_attempts
        CHECK (attempts >= 0 AND max_attempts BETWEEN 1 AND 10),
    CONSTRAINT chk_jobs_fencing_token
        CHECK (fencing_token IS NULL OR fencing_token > 0),
    CONSTRAINT chk_jobs_lease CHECK (
        (state = 'RUNNING'
            AND lease_token IS NOT NULL
            AND locked_at IS NOT NULL
            AND lease_expires_at IS NOT NULL
            AND fencing_token IS NOT NULL)
        OR
        (state <> 'RUNNING'
            AND lease_token IS NULL
            AND locked_at IS NULL
            AND lease_expires_at IS NULL)
    )
);

-- At most one active (queued or running) job per document.
CREATE UNIQUE INDEX uq_processing_jobs_active_doc
    ON app.processing_jobs (document_id)
    WHERE state IN ('PENDING', 'RUNNING', 'RETRY_WAIT');

-- Worker claim index (FOR UPDATE SKIP LOCKED).
CREATE INDEX idx_processing_jobs_claim
    ON app.processing_jobs (state, next_run_at, created_at)
    WHERE state IN ('PENDING', 'RETRY_WAIT');

-- Stale lease reaper index.
CREATE INDEX idx_processing_jobs_stale
    ON app.processing_jobs (lease_expires_at)
    WHERE state = 'RUNNING';

CREATE INDEX idx_processing_jobs_owner_doc
    ON app.processing_jobs (owner_id, document_id);

