# Verification report (29 December 2026, Linux build environment)

## Executed and passed
- PostgreSQL 18.7 with pgvector: role script, a vector distance query, permission-denial checks.
- Flyway 12.4.0 CLI: V1 applied, second run a no-op.
- AI service: 10 pytest tests including database integration; live readiness request returned 200.
- Frontend: 2 Vitest tests, type check, production build; `npm audit` reported 0 vulnerabilities.
- `docker compose config`; actionlint on the CI workflow; PowerShell 7.4 parse of all scripts.
- `setup.ps1` run twice (creates, then keeps `.env`).
- `smoke.ps1` against a stub HTTP server only.

## NOT verified
- **The Spring Boot backend was not compiled or tested** (Maven Central unreachable). Some names were checked against
  upstream sources at the pinned versions; that is not a substitute for `mvn verify`.
- No Docker image was built or container started (no Docker daemon). Image tags were not confirmed against a registry,
  and `pgvector/pgvector:pg18` may carry a different pgvector version from the one tested.
- The CI workflow has not run. Nothing was run on Windows or Windows PowerShell 5.1.
