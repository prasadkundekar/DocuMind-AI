# System architecture

```mermaid
flowchart TD
  B[Browser: React] -->|/api| N[nginx or Vite proxy]
  N --> S[Spring Boot backend]
  S -->|app schema| P[(PostgreSQL 18 + pgvector)]
  S -->|private HTTP| A[FastAPI AI service]
  A -->|ai schema| P
  A -.Phase 6.-> L[OpenAI-compatible LLM]
  F[Flyway job] -->|migrations| P
```

## Responsibilities
| Component | Owns | Never does |
|---|---|---|
| Backend | Authentication, authorization, users, documents, collections, conversations, public API | Parsing, embedding, LLM calls |
| AI service | Extraction, chunking, embeddings, retrieval, prompting, LLM calls; `ai` schema | Authenticate end users or read `app` tables |
| PostgreSQL | All persistent state in two schemas | |
| Flyway job | All DDL, as `documind_migrator` | |

The backend decides *who may see what* and sends the AI service an explicit `owner_id` and document filter.
Every retrieval query filters on `owner_id`.

## Network boundary
The AI service publishes no host port and nginx never routes to it. In Compose, `frontend` shares a network only with
the backend (and the database's host-port network, which Phase 9 splits off). From Phase 4, internal endpoints also
require a shared service token.

## Planned document flow (Phases 3-5)
1. Backend validates the upload, stores the file under a generated key on a shared volume and inserts the document row.
2. A job row is created. A backend worker claims it (`FOR UPDATE SKIP LOCKED`) and calls the AI service.
3. The AI service extracts, chunks, embeds and replaces that document's chunks in one transaction (safe to retry).
4. The backend records READY or FAILED. Stale PROCESSING jobs are re-queued.

This is a durable queue without a message broker.

## Planned question flow (Phase 6)
Backend authorizes and resolves the scope, AI service retrieves and asks the LLM, AI service checks that every cited
marker maps to a retrieved chunk, backend persists the message and citations.

## Health model
- Liveness: the process is running; no dependencies.
- Backend readiness: database reachable and migrated. The AI service is excluded so its failure degrades, not stops, the app.
- AI readiness: database reachable, pgvector installed, migrated.
- `/api/v1/system/status` aggregates these for the browser.
