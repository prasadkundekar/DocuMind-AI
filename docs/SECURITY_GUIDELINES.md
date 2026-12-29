# Security guidelines

## In place
Generated secrets in an ignored `.env` (DB passwords and 256-bit Base64 `JWT_SECRET`); least-privilege database roles; host ports bound to 127.0.0.1; unpublished AI
service; backend and AI containers run unprivileged; errors hide internals (`application/problem+json`); request IDs validated before logging.

Phase 2 authentication & authorization protections:
- Passwords hashed with BCrypt (strength 12); never logged or returned. Registration never accepts a client `role` field (always `USER`).
- JWT access tokens signed with HS256 using a validated ≥256-bit `JWT_SECRET` (15 min TTL); decoder enforces algorithm `HS256`, issuer, audience, expiry, and UUID subject.
- Every protected request checks user existence and `ACTIVE` status in PostgreSQL (and loads the authoritative role from DB), so disabled/locked/deleted accounts lose access immediately.
- Refresh tokens are CSPRNG 256-bit values stored only as SHA-256 digests (`app.refresh_tokens`), rotated atomically inside one transaction with `PESSIMISTIC_WRITE` (`FOR UPDATE`) and conditional update; revocation on reuse, expiry, disabled/locked user, or concurrent race executes in the same locked transaction with `noRollbackFor` on expected auth exceptions (avoiding nested `REQUIRES_NEW` self-deadlock), while unexpected exceptions still roll back.
- Refresh cookie is `HttpOnly`, `SameSite=Lax`, `Path=/api/v1/auth`, `Secure` (defaults to `true`; `false` only in local HTTP dev). Access tokens live strictly in memory (never `localStorage`/`sessionStorage`).
- Cross-origin abuse protection: canonical path validation (rejects `%`, `;`, `//`, `..`, `\`, and trailing slashes on `/api/v1/auth`), `PathPatternRequestMatcher` routing, `Origin`/`Referer` validation on all state-changing `/api/v1/auth/**` requests (rejects `Origin: null` and untrusted origins; permits requests with neither header for non-browser clients), plus double-submit CSRF (`XSRF-TOKEN` / `X-XSRF-TOKEN`, bootstrapped via `GET /api/v1/auth/csrf`) on `/auth/refresh` and `/auth/logout`.
- `RequestIdFilter` runs at highest precedence so `401`/`403` security responses include `X-Request-ID`. `ActiveUserCheckFilter` skips public endpoints so stale bearer tokens cannot block health, CSRF bootstrap, or logout. Disabled/locked accounts return explicit `code: "ACCOUNT_UNAVAILABLE"`, triggering immediate frontend session clearing without affecting ordinary 403 permission errors.

## Not yet in place
No rate limiting, TLS, or HTTP security headers (CSP, HSTS, X-Frame-Options, etc.). **Do not expose this build to a public network.**

## Required in later phases
- Authorization (Phases 3+): derive the user from the token, never from the request body; query by id and owner together.
- Uploads: check extension and file signature, limit size, pages and parse time, store under generated names, never serve inline as HTML.
- AI: service token, owner filter, no document text in logs, treat retrieved text and model output as untrusted.
- Supply chain: commit lock files, enable Dependabot, pin image digests before deployment.
