# Development roadmap

Each phase ends runnable, with tests passing and docs updated. Phase 0 (blueprint) and Phase 1 (foundation) are in this package.

## Phase 0: Blueprint
- **Objectives / features:** requirements, architecture, contracts, plan.
- **Files:** `docs/`. **Dependencies:** none.
- **Steps:** analyze, decide, document.
- **Output:** ten documents. **Acceptance:** you have reviewed and agree with them. **Testing:** review only.

## Phase 1: Foundation
- **Objectives / features:** runnable services, database roles, migrations, health, status page, CI, scripts.
- **Files:** whole repository. **Dependencies:** Phase 0.
- **Steps:** database, services, Compose, tests, scripts.
- **Output:** status page showing three services.
- **Acceptance:** `start.ps1` passes on your machine; `mvn verify` passes; stopping ai-service shows "degraded".
- **Testing:** see TESTING_STRATEGY.md.

## Phase 2: Authentication (implemented; live DB/Docker verification pending)
- **Objectives / features:** accounts, JWT with refresh rotation, per-user isolation, login and register pages.
- **Files:** backend `config/`, `auth/`, `user/`; `V2__users.sql`; frontend `features/auth/`, `features/profile/`, routing.
- **Dependencies:** Phase 1.
- **Steps:** migration, JPA entities, Spring Security chain (health and status public), auth endpoints, CSRF/origin validation, client in-memory token handling, protected routes.
- **Output:** a user can register, log in, stay logged in, view profile and log out.
- **Acceptance:** protected endpoints return 401 without a valid token and 403 for disabled/locked accounts; reused refresh token revokes its family.
- **Testing:** unit/MockMvc/Vitest suites passing; Testcontainers `DatabaseIT` deferred until Docker stage.

## Phase 3: Documents and collections
- **Objectives / features:** upload, list, download, delete, organize.
- **Files:** backend `document/`, `collection/`; `V3__documents.sql`; upload volume; frontend `features/documents/`.
- **Dependencies:** Phase 2.
- **Steps:** storage interface, validation, CRUD, pagination, UI with upload progress.
- **Output:** managed private library.
- **Acceptance:** bad type or over 25 MB rejected; deleting removes row and file; others get 404.
- **Testing:** file signature tests, path traversal, integration tests, UI tests.

## Phase 4: Processing pipeline
- **Objectives / features:** extraction, cleaning, chunking, status and retry.
- **Files:** AI `extraction/`, `chunking/`, `internal` router; backend job worker; `V4__processing_jobs.sql`.
- **Dependencies:** Phase 3.
- **Steps:** service token, parsers with limits, chunker with page metadata, job claim and retry.
- **Output:** documents move to READY or FAILED with a reason.
- **Acceptance:** correct page numbers on fixture PDFs; restart mid-job recovers; scanned PDF fails clearly.
- **Testing:** fixture files per format, chunk boundary tests, failure and retry tests.

## Phase 5: Embeddings and retrieval
- **Objectives / features:** embeddings, pgvector storage, semantic and hybrid search.
- **Files:** AI `embeddings/`, `retrieval/`; `V5__chunks.sql`; search API and UI.
- **Dependencies:** Phase 4.
- **Steps:** load model once, batch embed, transactional replace, HNSW and GIN, RRF.
- **Output:** ranked passages with document and page.
- **Acceptance:** recall@5 baseline recorded; hybrid compared with vector-only; no cross-user results.
- **Testing:** deterministic fake embedder for unit tests; real model and database integration tests.

## Phase 6: RAG and conversations
- **Objectives / features:** grounded answers, citations, history.
- **Files:** AI `rag/`, `llm/`; backend `conversation/`; `V6__conversations.sql`; chat UI.
- **Dependencies:** Phase 5, an OpenAI-compatible endpoint (`LLM_BASE_URL`, `LLM_API_KEY`, `LLM_MODEL`).
- **Steps:** prompt with numbered sources, client with timeout and retry, citation validation, refusal path, persistence.
- **Output:** answers with clickable document and page citations.
- **Acceptance:** every citation maps to a retrieved chunk; unanswerable questions are declined.
- **Testing:** stubbed LLM, injection fixtures, citation parser tests.

## Phase 7: Dashboard and polish
- **Objectives / features:** statistics, empty and error states, accessibility, responsive layout.
- **Files:** backend `dashboard/`, frontend `features/dashboard/`. **Dependencies:** Phase 6.
- **Steps:** aggregate queries, UI, Playwright flows.
- **Output:** complete workflow. **Acceptance:** register to cited answer works end to end.
- **Testing:** Playwright, accessibility checks.

## Phase 8: Hardening and evaluation
- **Objectives / features:** rate limits, headers, limits, metrics, load and retrieval evaluation.
- **Files:** cross-cutting, `tests/`. **Dependencies:** Phase 7.
- **Steps:** threat review, fix, measure. **Output:** published measurements.
- **Acceptance:** targets in requirements measured; no high-severity dependency findings.
- **Testing:** load tests, security tests.

## Phase 9: Deployment
- **Objectives / features:** production Compose, TLS, backups, image publishing, demo.
- **Files:** `infrastructure/`, workflows. **Dependencies:** Phase 8.
- **Steps:** production overrides, secrets, split database network, backup and restore.
- **Output:** public demo. **Acceptance:** clean deploy from tag; restore rehearsed.
- **Testing:** smoke test against the deployment.
