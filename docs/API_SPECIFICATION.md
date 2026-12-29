# API specification

Errors use `application/problem+json`. Every response carries `X-Request-ID`. IDs are UUIDs, times are UTC ISO-8601.

## Implemented (Phase 1)
| Service | Method and path | Response |
|---|---|---|
| Backend | GET /actuator/health/liveness | 200 `{"status":"UP"}` |
| Backend | GET /actuator/health/readiness | 200 or 503 |
| Backend | GET /api/v1/system/status | 200 `{"status":"UP|DEGRADED|DOWN","components":{"backend","database","aiService"}}` |
| AI | GET /health/live | 200 `{"status":"UP"}` |
| AI | GET /health/ready | 200 or 503 `{"status","database"}` |

## Planned public API (backend, Bearer access token unless noted)
| Phase | Endpoints under /api/v1 |
|---|---|
| 2 | POST /auth/register, /auth/login (public); POST /auth/refresh, /auth/logout (cookie); GET /users/me |
| 3 | GET, POST /collections; PATCH, DELETE /collections/{id}; GET, POST /documents (multipart); GET, DELETE /documents/{id}; GET /documents/{id}/content |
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
