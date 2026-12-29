# Database schema

## Roles
| Role | Rights |
|---|---|
| postgres | Bootstrap only (roles, extension, schemas) |
| documind_migrator | Owns `app`, `ai`, `flyway`; runs DDL |
| documind_backend | DML on `app` only |
| documind_ai | DML on `ai` only |

Implemented now (V1, V2 — live PostgreSQL execution of V2 pending Docker stage):
- **V1:** default DML privileges and one read-only `system_metadata` marker table in `app` and `ai`.
- **app.users** (V2): `id uuid PK DEFAULT uuidv7()`, `email text NOT NULL` + unique index `uq_users_email_lower` on `lower(email)`, `password_hash`, `display_name` (1–120 chars), `role CHECK ('USER','ADMIN') DEFAULT 'USER'`, `status CHECK ('ACTIVE','DISABLED','LOCKED') DEFAULT 'ACTIVE'`, `created_at`, `updated_at`.
- **app.refresh_tokens** (V2): `id uuid PK DEFAULT uuidv7()`, `user_id FK -> app.users(id) ON DELETE CASCADE`, `token_hash text UNIQUE` (64-char SHA-256 hex), `family_id uuid`, `replaced_by_id uuid NULL FK -> app.refresh_tokens(id) ON DELETE SET NULL`, `expires_at`, `revoked_at`, `created_at`. Indexes on `user_id`, `family_id`, partial active `family_id WHERE revoked_at IS NULL`, and `expires_at`.

Everything below is the plan; each phase adds its own migration and never edits an applied one.

## Planned tables
- **app.collections** (V3): id, owner_id FK, name, unique(owner_id, name)
- **app.documents** (V3): id, owner_id FK, collection_id FK null on delete set null, filename, media_type, size_bytes, sha256, storage_key unique, status check(...), failure_reason, page_count, created_at, updated_at
- **app.processing_jobs** (V4): id, document_id FK cascade, state, attempts, locked_at, last_error
- **ai.document_chunks** (V5): id, document_id FK app.documents on delete cascade, owner_id, chunk_index, content, page_start null, page_end null, section null, token_count, embedding vector(384), embedding_model, tsv tsvector generated; unique(document_id, chunk_index)
- **app.conversations**, **app.messages** (V6): owner_id, title; conversation_id, role, content, created_at
- **app.message_citations** (V6): message_id FK cascade, document_id null on delete set null, filename, page_start, page_end, snippet

Citations snapshot filename and snippet so history stays readable after re-processing or deletion.
Deleting a document must also delete the snippet text if the user asks for full erasure (decide in Phase 6).

## Indexes (V5)
- HNSW on `embedding vector_cosine_ops`
- GIN on `tsv`
- btree on `(owner_id, document_id)`

The cross-schema foreign key needs no runtime grant: PostgreSQL checks it with the table owner's rights.
