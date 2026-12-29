# Security guidelines

## In place
Generated secrets in an ignored `.env`; least-privilege database roles; host ports bound to 127.0.0.1; unpublished AI
service; backend and AI containers run unprivileged; errors hide internals; request IDs validated before logging.

## Not yet in place
No authentication, rate limiting, TLS or security headers. **Do not expose this build to a network.**

## Required in later phases
- Passwords: Argon2id or BCrypt through Spring Security. Never log passwords or tokens.
- JWT: access token about 15 minutes; verify signature, algorithm, issuer, audience, expiry; rotate refresh tokens and revoke the family on reuse.
- Authorization: derive the user from the token, never from the request body; query by id and owner together.
- Uploads: check extension and file signature, limit size, pages and parse time, store under generated names, never serve inline as HTML.
- AI: service token, owner filter, no document text in logs, treat retrieved text and model output as untrusted.
- Supply chain: commit lock files, enable Dependabot, pin image digests before deployment.
