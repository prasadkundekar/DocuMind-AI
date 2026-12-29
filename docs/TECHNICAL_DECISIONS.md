# Technical decisions

| # | Decision | Reason | Trade-off |
|---|---|---|---|
| 1 | One database, two schemas, three runtime/migration roles | Vector access for the AI service without access to user data | One database to scale |
| 2 | Flyway runs as its own Compose job | Neither application holds DDL rights | Start migrations before running a service on the host |
| 3 | Java 21, Spring Boot 4.1.4 | Current supported line, mature patch release | Many tutorials still show Boot 3 |
| 4 | JDBC now, JPA in Phase 2 | No entities exist yet | |
| 5 | Spring Security added in Phase 2 | Adding it early would lock endpoints with no authentication design | Phase 1 has only health and status endpoints |
| 6 | Job table instead of a broker | Durable, retryable, enough for this scale | Polling delay |
| 7 | Browser learns AI health through the backend | AI service stays private | Backend makes one extra call |
| 8 | Chunks of about 200 tokens with about 40 overlap, measured with the model's tokenizer | all-MiniLM-L6-v2 truncates beyond 256 word pieces | More chunks |
| 9 | Hybrid retrieval: HNSW + PostgreSQL full text, merged by Reciprocal Rank Fusion | No extra search engine; ranks need no score calibration | Full text is not true BM25 |
| 10 | HNSW with iterative index scans for owner-filtered queries | Filtered approximate search can otherwise return too few rows | Tune with real data |
| 11 | Page numbers nullable; section heading for DOCX and TXT | These formats have no reliable pages | Citations differ by format |
| 12 | Access token in memory, rotating refresh token in HttpOnly SameSite cookie | Limits token theft through XSS | Needs CSRF care on refresh and logout |
| 13 | Same-origin `/api` proxy | No CORS configuration | Proxy required in every environment |

## Changes to the proposed structure
- Dockerfiles live beside each service (simple build context); `infrastructure/docker` holds database bootstrap.
- `tests/` holds cross-service smoke tests; unit and integration tests live in each service.

## Risks
| Risk | Mitigation |
|---|---|
| Prompt injection inside uploaded documents | Treat chunks as data, no tools for the LLM, render output without raw HTML |
| Ungrounded or invented citations | Validate markers against retrieved chunks; refuse when retrieval is weak; evaluation set |
| Cross-user leakage | Owner filter in every query, two-user tests |
| Large Python image and slow model load | CPU-only PyTorch, cache the model in the image, readiness waits for load |
| Malicious files (zip bombs, huge PDFs) | Size, page and time limits; unprivileged container |
| Document text sent to a third-party LLM | State it in the UI; allow a local OpenAI-compatible server |
