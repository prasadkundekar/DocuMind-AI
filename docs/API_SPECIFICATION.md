# API specification

Errors use `application/problem+json`. Every response carries `X-Request-ID`. IDs are UUIDs, times are UTC ISO-8601.

## Implemented (Phase 1)
| Service | Method and path | Response |
|---|---|---|
| Backend | GET /actuator/health/liveness | 200 `{"status":"UP"}` (public) |
| Backend | GET /actuator/health/readiness | 200 or 503 (public) |
| Backend | GET /api/v1/system/status | 200 `{"status":"UP|DEGRADED|DOWN","components":{"backend","database","aiService"}}` (public, no sensitive infrastructure details) |
| AI | GET /health/live | 200 `{"status":"UP"}` |
| AI | GET /health/ready | 200 or 503 `{"status","database"}` |

## Implemented (Phase 2 / 2.1 — unit/MockMvc verified; live PostgreSQL integration pending)
| Method and path | Auth / Protection | Request | Response |
|---|---|---|---|
| GET /api/v1/auth/csrf | Public (no DB/AI calls) | — | 204 No Content + non-HttpOnly `XSRF-TOKEN` cookie |
| POST /api/v1/auth/register | Public + Origin check | `{email, password (8–72 chars / ≤72 UTF-8 bytes), displayName}` (no `role` field; always `USER`) | 201 `{accessToken, tokenType:"Bearer", expiresIn, user}` + `Set-Cookie: documind_refresh` (`HttpOnly`, `SameSite=Lax`, `Path=/api/v1/auth`, `Secure` in prod); 400 validation; 409 duplicate email |
| POST /api/v1/auth/login | Public + Origin check | `{email, password}` | 200 same payload + `Set-Cookie`; 401 generic invalid credentials; 403 `code:"ACCOUNT_UNAVAILABLE"` |
| POST /api/v1/auth/refresh | Refresh cookie + double-submit CSRF (`X-XSRF-TOKEN`) + Origin check | — | 200 same payload + rotated `Set-Cookie`; 401 clears cookie (revokes entire token family on reuse); 403 `code:"ACCOUNT_UNAVAILABLE"` or CSRF/origin failure |
| POST /api/v1/auth/logout | Refresh cookie + double-submit CSRF (`X-XSRF-TOKEN`) + Origin check | — | 204 revokes token family + clears cookie |
| GET /api/v1/users/me | `Authorization: Bearer` + active user DB check | — | 200 `{id, email, displayName, role, status, createdAt}`; 401 missing/invalid/expired/deleted; 403 `code:"ACCOUNT_UNAVAILABLE"` |

## Implemented (Phase 3 / Stage 3B — unit/MockMvc verified; live PostgreSQL integration pending)
| Method and path | Auth / Protection | Request | Response |
|---|---|---|---|
| POST /api/v1/collections | `Bearer` JWT + active user check | `{name (1–100 code points, trimmed), description? (≤500 code points)}` | 201 `{id, name, description, documentCount:0, createdAt, updatedAt}`; 400 validation; 409 duplicate name (case-insensitive per owner) |
| GET /api/v1/collections | `Bearer` JWT + active user check | `?page=0&size=20&sort=name,asc` (`size` 1–100; allowlisted sort: `name`, `createdAt`, `updatedAt`) | 200 `{content:[...], page, size, totalElements, totalPages}` |
| GET /api/v1/collections/{id} | `Bearer` JWT + active user check | — | 200 collection DTO with `documentCount`; 404 if missing or owned by another user |
| PATCH /api/v1/collections/{id} | `Bearer` JWT + active user check | `{name?, description?}` (no `ownerId`) | 200 updated DTO (no-op if unchanged); 400 validation; 404 not found/not owned; 409 duplicate name |
| DELETE /api/v1/collections/{id} | `Bearer` JWT + active user check | — | 204 (documents kept with `collection_id = null`); 404 not found/not owned |

**`PATCH /api/v1/collections/{id}` `description` semantics:**
- Omitted `description`: preserves the existing description.
- Explicit `description: null`: preserves the existing description.
- Empty or whitespace-only `description` (e.g. `""` or `"   "`): clears the description to `null`.
- Non-empty `description`: replaces the existing description (trimmed).

## Planned public API (backend, Bearer access token unless noted)
| Phase | Endpoints under /api/v1 |
|---|---|
| 3 (Stage 3C) | GET, POST /documents (multipart); GET, PATCH, DELETE /documents/{id}; GET /documents/{id}/content |
| 4 | POST /documents/{id}/reprocess |
| 5 | POST /search `{query, collectionId?, documentIds?, limit<=20}` |
| 6 | GET, POST /conversations; GET, DELETE /conversations/{id}; POST /conversations/{id}/messages `{content}` |
| 7 | GET /dashboard/statistics |

Lists use `?page=0&size=20` (max 100). Another user's resource returns 404, not 403.

## Planned internal contract (backend to AI service)
Header `X-Internal-Token` and `X-Request-ID`. JSON fields are camelCase.

- `POST /internal/v1/documents/{documentId}/process` `{ownerId, storageKey, mediaType}` returns `{pageCount, chunkCount, embeddingModel}`. Idempotent. 422 `{code}` for unreadable, encrypted or empty files.
- `POST /internal/v1/search` `{ownerId, documentIds?, query, limit}` returns `{results:[{chunkId, documentId, pageStart, pageEnd, section, content, score}]}`
- `POST /internal/v1/answer` `{ownerId, documentIds?, question, history:[{role,content}]}` returns `{answer, grounded, citations:[{marker, chunkId, documentId, pageStart, pageEnd, snippet}], model}`

`documentIds` omitted means all of the owner's documents; an empty list means none.
