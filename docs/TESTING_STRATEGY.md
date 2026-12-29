# Testing strategy

| Level | Tool | Present now |
|---|---|---|
| Backend unit and web | JUnit, Mockito, MockMvc | status logic, controller, error hiding, AI client |
| Backend integration | Testcontainers, pgvector image | role script, migration, schema isolation |
| AI unit | Pytest | health, request IDs, error hiding |
| AI integration | Pytest, real database | readiness, least privilege (needs DB_PASSWORD) |
| Frontend | Vitest, Testing Library | degraded and unreachable states |
| End to end | smoke.ps1; Playwright from Phase 7 | smoke |

Run all with `.\scripts\test.ps1`; `mvn verify` needs Docker. CI also starts the stack and runs the smoke and AI database tests.

Rules for later phases: every endpoint gets success, validation, unauthenticated and other-user tests; no test calls a
real LLM (stub the HTTP API); retrieval quality is tracked with a small fixed question set (recall@5, citation correctness).
