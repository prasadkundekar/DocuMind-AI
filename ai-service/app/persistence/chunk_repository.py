import logging
import threading
import uuid
from contextlib import AbstractContextManager
from typing import Any, Callable

import psycopg

from app.embedding.models import EmbeddedChunk, format_pgvector_literal
from app.errors import ProcessingError, RequestAbortedError, check_abort
from app.persistence.models import (
    ExistingIngestionRow,
    IngestionAction,
    IngestionRequest,
    PersistIngestionResult,
)

logger = logging.getLogger("documind.ai.persistence")

DOCUMENT_OWNER_FK_CONSTRAINTS = frozenset(
    {
        "fk_doc_ingestions_document_owner",
        "fk_document_chunks_document_owner",
    }
)

_MAX_FIRST_INSERT_ATTEMPTS = 3

_SELECT_INGESTION_FOR_UPDATE_SQL = """
SELECT owner_id, fencing_token, active_lease_id, embedding_model, chunk_count, last_committed_at
FROM ai.document_ingestions
WHERE document_id = %(document_id)s
FOR UPDATE
"""

_INSERT_INGESTION_DO_NOTHING_SQL = """
INSERT INTO ai.document_ingestions (
    document_id, owner_id, fencing_token, active_lease_id,
    embedding_model, chunk_count, last_committed_at, updated_at
)
VALUES (
    %(document_id)s, %(owner_id)s, %(fencing_token)s, %(lease_token)s,
    %(embedding_model)s, 0, NULL, now()
)
ON CONFLICT (document_id) DO NOTHING
RETURNING document_id
"""

_DELETE_CHUNKS_SQL = """
DELETE FROM ai.document_chunks
WHERE document_id = %(document_id)s
  AND owner_id = %(owner_id)s
"""

_INSERT_CHUNK_SQL = """
INSERT INTO ai.document_chunks (
    document_id, owner_id, chunk_index, content, content_hash,
    page_start, page_end, section, token_count, char_count,
    embedding, embedding_model, embedding_dimension
)
VALUES (
    %(document_id)s, %(owner_id)s, %(chunk_index)s, %(content)s, %(content_hash)s,
    %(page_start)s, %(page_end)s, %(section)s, %(token_count)s, %(char_count)s,
    %(embedding)s::vector(384), %(embedding_model)s, 384
)
"""

_UPDATE_INGESTION_FINAL_SQL = """
UPDATE ai.document_ingestions
SET fencing_token     = %(fencing_token)s,
    active_lease_id   = %(lease_token)s,
    embedding_model   = %(embedding_model)s,
    chunk_count       = %(chunk_count)s,
    last_committed_at = now(),
    updated_at        = now()
WHERE document_id = %(document_id)s
  AND owner_id = %(owner_id)s
  AND fencing_token = %(expected_fence)s
"""


def _coerce_uuid(value: Any) -> uuid.UUID | None:
    if value is None:
        return None
    if isinstance(value, uuid.UUID):
        return value
    return uuid.UUID(str(value))


def classify_ingestion_state(
    existing: ExistingIngestionRow,
    request: IngestionRequest,
) -> IngestionAction:
    """
    Evaluates the UNMODIFIED locked ai.document_ingestions row BEFORE any mutation.
    Eliminates the post-UPDATE RETURNING replay bug: a higher fencing_token always
    triggers REPLACE regardless of prior last_committed_at or chunk_count.
    """
    if existing.owner_id != request.owner_id:
        raise ProcessingError(
            status_code=409,
            title="Stale fencing token",
            code="STALE_FENCING_TOKEN",
            detail="Document ingestion request was superseded or rejected.",
            retryable=False,
        )

    if request.fencing_token < existing.fencing_token:
        raise ProcessingError(
            status_code=409,
            title="Stale fencing token",
            code="STALE_FENCING_TOKEN",
            detail="Document ingestion request was superseded by a newer attempt.",
            retryable=False,
        )

    if request.fencing_token == existing.fencing_token:
        if request.lease_token != existing.active_lease_id:
            raise ProcessingError(
                status_code=409,
                title="Stale fencing token",
                code="STALE_FENCING_TOKEN",
                detail="Lease token does not match the active ingestion generation.",
                retryable=False,
            )
        if request.embedding_model != existing.embedding_model:
            raise ProcessingError(
                status_code=409,
                title="Ingestion model conflict",
                code="INGESTION_MODEL_CONFLICT",
                detail="Changing the embedding model requires a new processing job with a higher fencing token.",
                retryable=False,
            )
        if existing.last_committed_at is not None and existing.chunk_count > 0:
            return IngestionAction.REPLAY
        # Defensive incomplete row for the exact same (fence, lease, model).
        return IngestionAction.REPLACE

    # request.fencing_token > existing.fencing_token: ALWAYS a new ingestion generation.
    return IngestionAction.REPLACE


def _rollback_quietly(conn: Any) -> None:
    try:
        conn.rollback()
    except Exception:
        logger.warning("rollback failed after ingestion error", exc_info=True)


def _translate_db_error(exc: psycopg.Error) -> ProcessingError:
    sqlstate = getattr(exc, "sqlstate", None)
    diag = getattr(exc, "diag", None)
    constraint_name = getattr(diag, "constraint_name", None) if diag is not None else None

    if sqlstate == "23503" and constraint_name in DOCUMENT_OWNER_FK_CONSTRAINTS:
        return ProcessingError(
            status_code=404,
            title="Document not found",
            code="DOCUMENT_NOT_FOUND",
            detail="Document no longer exists or ownership could not be verified.",
            retryable=False,
        )

    if sqlstate in ("40P01", "55P03"):
        logger.warning("retryable database lock conflict during ingestion (sqlstate=%s)", sqlstate)
    else:
        logger.exception("database failure during ingestion (sqlstate=%s)", sqlstate)

    return ProcessingError(
        status_code=503,
        title="Database unavailable",
        code="DATABASE_UNAVAILABLE",
        detail="Document persistence failed due to a temporary database error.",
        retryable=True,
    )


class PostgresChunkRepository:
    """
    Authoritative, single-transaction fenced persistence for ai.document_ingestions
    and ai.document_chunks. Performs NO unlocked pre-check: every outcome (PERSISTED,
    idempotent replay, or 409 rejection) is decided inside SELECT ... FOR UPDATE.
    """

    def __init__(
        self,
        connection_provider: Callable[[], AbstractContextManager[Any]],
        *,
        insert_batch_size: int = 100,
        statement_timeout_ms: int = 30_000,
        lock_timeout_ms: int = 5_000,
        embedding_dimension: int = 384,
    ) -> None:
        if insert_batch_size < 1:
            raise ValueError("insert_batch_size must be positive.")
        if statement_timeout_ms < 1_000:
            raise ValueError("statement_timeout_ms must be at least 1000.")
        if lock_timeout_ms < 500:
            raise ValueError("lock_timeout_ms must be at least 500.")
        self._connection_provider = connection_provider
        self._insert_batch_size = insert_batch_size
        self._statement_timeout_ms = int(statement_timeout_ms)
        self._lock_timeout_ms = int(lock_timeout_ms)
        self._embedding_dimension = embedding_dimension

    def persist(
        self,
        request: IngestionRequest,
        embedded_chunks: list[EmbeddedChunk],
        *,
        cancel_event: threading.Event | None = None,
        deadline: float | None = None,
    ) -> PersistIngestionResult:
        if not embedded_chunks:
            raise ProcessingError(
                status_code=422,
                title="No readable text",
                code="EMPTY_EXTRACTED_TEXT",
                detail="Cannot persist an empty chunk list.",
                retryable=False,
            )

        check_abort(cancel_event, deadline, stage="persistence")

        with self._connection_provider() as conn:
            try:
                with conn.cursor() as cur:
                    cur.execute(f"SET LOCAL statement_timeout = '{self._statement_timeout_ms}ms'")
                    cur.execute(f"SET LOCAL lock_timeout = '{self._lock_timeout_ms}ms'")

                    existing_row: ExistingIngestionRow | None = None
                    expected_fence = request.fencing_token
                    locked = False

                    for _ in range(_MAX_FIRST_INSERT_ATTEMPTS):
                        cur.execute(
                            _SELECT_INGESTION_FOR_UPDATE_SQL,
                            {"document_id": request.document_id},
                        )
                        raw = cur.fetchone()
                        if raw is not None:
                            existing_row = ExistingIngestionRow(
                                owner_id=_coerce_uuid(raw[0]),  # type: ignore[arg-type]
                                fencing_token=int(raw[1]),
                                active_lease_id=_coerce_uuid(raw[2]),
                                embedding_model=str(raw[3]),
                                chunk_count=int(raw[4]),
                                last_committed_at=raw[5],
                            )
                            locked = True
                            break

                        cur.execute(
                            _INSERT_INGESTION_DO_NOTHING_SQL,
                            {
                                "document_id": request.document_id,
                                "owner_id": request.owner_id,
                                "fencing_token": request.fencing_token,
                                "lease_token": request.lease_token,
                                "embedding_model": request.embedding_model,
                            },
                        )
                        inserted = cur.fetchone()
                        if inserted is not None:
                            expected_fence = request.fencing_token
                            locked = True
                            break

                    if not locked:
                        _rollback_quietly(conn)
                        raise ProcessingError(
                            status_code=503,
                            title="Database unavailable",
                            code="DATABASE_UNAVAILABLE",
                            detail="Could not acquire ingestion lock due to concurrent activity.",
                            retryable=True,
                        )

                    if existing_row is not None:
                        action = classify_ingestion_state(existing_row, request)
                        if action is IngestionAction.REPLAY:
                            _rollback_quietly(conn)
                            return PersistIngestionResult(
                                document_id=request.document_id,
                                fencing_token=existing_row.fencing_token,
                                chunk_count=existing_row.chunk_count,
                                embedding_model=existing_row.embedding_model,
                                embedding_dimension=self._embedding_dimension,
                                idempotent_replay=True,
                            )
                        expected_fence = existing_row.fencing_token

                    check_abort(cancel_event, deadline, stage="pre-write")

                    cur.execute(
                        _DELETE_CHUNKS_SQL,
                        {
                            "document_id": request.document_id,
                            "owner_id": request.owner_id,
                        },
                    )

                    for start in range(0, len(embedded_chunks), self._insert_batch_size):
                        check_abort(cancel_event, deadline, stage="chunk-insert")
                        batch = embedded_chunks[start : start + self._insert_batch_size]
                        params = [
                            {
                                "document_id": request.document_id,
                                "owner_id": request.owner_id,
                                "chunk_index": item.chunk.chunk_index,
                                "content": item.chunk.content,
                                "content_hash": item.chunk.content_hash,
                                "page_start": item.chunk.page_start,
                                "page_end": item.chunk.page_end,
                                "section": item.chunk.section,
                                "token_count": item.chunk.token_count,
                                "char_count": item.chunk.char_count,
                                "embedding": format_pgvector_literal(
                                    item.vector,
                                    expected_dimension=self._embedding_dimension,
                                ),
                                "embedding_model": request.embedding_model,
                            }
                            for item in batch
                        ]
                        cur.executemany(_INSERT_CHUNK_SQL, params)

                    cur.execute(
                        _UPDATE_INGESTION_FINAL_SQL,
                        {
                            "document_id": request.document_id,
                            "owner_id": request.owner_id,
                            "expected_fence": expected_fence,
                            "fencing_token": request.fencing_token,
                            "lease_token": request.lease_token,
                            "embedding_model": request.embedding_model,
                            "chunk_count": len(embedded_chunks),
                        },
                    )
                    if cur.rowcount != 1:
                        _rollback_quietly(conn)
                        raise ProcessingError(
                            status_code=409,
                            title="Stale fencing token",
                            code="STALE_FENCING_TOKEN",
                            detail="Document ingestion request was superseded before commit.",
                            retryable=False,
                        )

                    check_abort(cancel_event, deadline, stage="pre-commit")

                conn.commit()
                return PersistIngestionResult(
                    document_id=request.document_id,
                    fencing_token=request.fencing_token,
                    chunk_count=len(embedded_chunks),
                    embedding_model=request.embedding_model,
                    embedding_dimension=self._embedding_dimension,
                    idempotent_replay=False,
                )
            except (ProcessingError, RequestAbortedError):
                _rollback_quietly(conn)
                raise
            except psycopg.Error as exc:
                _rollback_quietly(conn)
                raise _translate_db_error(exc) from exc
            except Exception:
                _rollback_quietly(conn)
                raise

