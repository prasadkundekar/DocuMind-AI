# Testing strategy

| Level | Tool | Present now |
|---|---|---|
| Backend unit and web | JUnit, Mockito, MockMvc, Spring Security Test | status logic, controller, error hiding, AI client, JWT secret/claim validation, auth service (registration, login, rotation, reuse/concurrency, logout), auth/user controllers (CSRF, Origin, RBAC, disabled/locked JWT check) |
| Backend integration | Testcontainers, pgvector image | role script, V1/V2 migrations, schema isolation, case-insensitive email uniqueness (deferred until Docker stage) |
| AI unit | Pytest | health, request IDs, error hiding |
| AI integration | Pytest, real database | readiness, least privilege (needs DB_PASSWORD) |
| Frontend | Vitest, Testing Library | status page states, login/register validation, password toggle, in-memory token check, protected routes |
| End to end | smoke.ps1; Playwright from Phase 7 | smoke |

Run all with `.\scripts\test.ps1`; `mvn verify` needs Docker. CI also starts the stack and runs the smoke and AI database tests.

Rules for later phases: every endpoint gets success, validation, unauthenticated and other-user tests; no test calls a
real LLM (stub the HTTP API); retrieval quality is tracked with a small fixed question set (recall@5, citation correctness).
