import threading
import uuid
from contextlib import contextmanager
from datetime import datetime, timezone

import numpy as np
import psycopg
import pytest

from app.chunking.models import ChunkRecord
from app.embedding.models import EmbeddedChunk
from app.errors import ProcessingError, RequestAbortedError
from app.persistence.chunk_repository import PostgresChunkRepository
from app.persistence.models import IngestionRequest

DOC_ID = uuid.UUID("01950f3a-0000-7000-8000-000000000001")
OWNER_ID = uuid.UUID("01950f3a-0000-7000-8000-000000000002")
OTHER_OWNER = uuid.UUID("01950f3a-0000-7000-8000-000000000099")
LEASE_1 = uuid.UUID("01950f3a-0000-7000-8000-000000000011")
LEASE_2 = uuid.UUID("01950f3a-0000-7000-8000-000000000012")
MODEL_A = "sentence-transformers/all-MiniLM-L6-v2"
MODEL_B = "sentence-transformers/other-model"


def _make_chunks(count: int = 2, prefix: str = "chunk") -> list[EmbeddedChunk]:
    vec = np.zeros(384, dtype=np.float32)
    vec[0] = 1.0
    out: list[EmbeddedChunk] = []
    for i in range(count):
        content = f"{prefix} {i}"
        out.append(
            EmbeddedChunk(
                chunk=ChunkRecord(
                    chunk_index=i,
                    content=content,
                    content_hash=f"{i:064x}"[-64:],
                    page_start=1,
                    page_end=1,
                    section="Sec",
                    token_count=2,
                    char_count=len(content),
                ),
                vector=vec.copy(),
            )
        )
    return out


class FakeDiag:
    def __init__(self, constraint_name: str | None) -> None:
        self.constraint_name = constraint_name


class FakePgError(psycopg.Error):
    def __init__(self, sqlstate: str, constraint_name: str | None = None) -> None:
        self._sqlstate = sqlstate
        self._diag = FakeDiag(constraint_name)
        super().__init__(f"fake pg error {sqlstate}")

    @property
    def sqlstate(self):
        return self._sqlstate

    @property
    def diag(self):
        return self._diag


class FakeState:
    """In-memory transactional state simulating ai.document_ingestions + ai.document_chunks."""

    def __init__(self) -> None:
        self.ingestions: dict[uuid.UUID, dict] = {}
        self.chunks: dict[uuid.UUID, list[dict]] = {}


class FakeCursor:
    def __init__(self, conn: "FakeConnection") -> None:
        self._conn = conn
        self._one = None
        self.rowcount = 0

    def __enter__(self):
        return self

    def __exit__(self, *args):
        return False

    def execute(self, sql: str, params=None) -> None:
        self._conn.sql_log.append(sql.strip())
        self._one = None
        self.rowcount = 0

        if sql.startswith("SET LOCAL "):
            return

        if self._conn.on_execute is not None:
            override = self._conn.on_execute(sql, params, self._conn)
            if override == "SKIP_NORMAL":
                return

        if "FROM ai.document_ingestions" in sql and "FOR UPDATE" in sql:
            row = self._conn.work_ingestions.get(params["document_id"])
            if row is not None:
                self._one = (
                    row["owner_id"],
                    row["fencing_token"],
                    row["active_lease_id"],
                    row["embedding_model"],
                    row["chunk_count"],
                    row["last_committed_at"],
                )
            return

        if "INSERT INTO ai.document_ingestions" in sql and "ON CONFLICT" in sql:
            doc_id = params["document_id"]
            if self._conn.simulate_first_insert_loser:
                self._conn.simulate_first_insert_loser = False
                # Competitor committed right before us.
                self._conn.work_ingestions[doc_id] = dict(self._conn.competitor_row)
                self._one = None
                return
            if doc_id not in self._conn.work_ingestions:
                self._conn.work_ingestions[doc_id] = {
                    "owner_id": params["owner_id"],
                    "fencing_token": params["fencing_token"],
                    "active_lease_id": params["lease_token"],
                    "embedding_model": params["embedding_model"],
                    "chunk_count": 0,
                    "last_committed_at": None,
                }
                self._one = (doc_id,)
            return

        if "DELETE FROM ai.document_chunks" in sql:
            self._conn.work_chunks.pop(params["document_id"], None)
            self.rowcount = 1
            return

        if "UPDATE ai.document_ingestions" in sql:
            row = self._conn.work_ingestions.get(params["document_id"])
            if (
                row is not None
                and row["owner_id"] == params["owner_id"]
                and row["fencing_token"] == params["expected_fence"]
            ):
                row["fencing_token"] = params["fencing_token"]
                row["active_lease_id"] = params["lease_token"]
                row["embedding_model"] = params["embedding_model"]
                row["chunk_count"] = params["chunk_count"]
                row["last_committed_at"] = datetime.now(timezone.utc)
                self.rowcount = 1
            return

        raise AssertionError(f"Unexpected SQL: {sql}")

    def executemany(self, sql: str, seq) -> None:
        batch = list(seq)
        self._conn.sql_log.append(f"EXECUTEMANY({len(batch)}):{sql.strip().splitlines()[0]}")
        self._conn.insert_calls += 1
        if self._conn.fail_on_insert_call == self._conn.insert_calls:
            raise FakePgError("XX000")
        for params in batch:
            self._conn.work_chunks.setdefault(params["document_id"], []).append(dict(params))
        self.rowcount = len(batch)

    def fetchone(self):
        return self._one


class FakeConnection:
    def __init__(
        self,
        state: FakeState,
        *,
        on_execute=None,
        fail_on_insert_call: int | None = None,
        simulate_first_insert_loser: bool = False,
        competitor_row: dict | None = None,
    ) -> None:
        self._state = state
        self.work_ingestions = {k: dict(v) for k, v in state.ingestions.items()}
        self.work_chunks = {k: [dict(r) for r in v] for k, v in state.chunks.items()}
        self.sql_log: list[str] = []
        self.committed = False
        self.rolled_back = False
        self.closed = False
        self.on_execute = on_execute
        self.fail_on_insert_call = fail_on_insert_call
        self.insert_calls = 0
        self.simulate_first_insert_loser = simulate_first_insert_loser
        self.competitor_row = competitor_row

    def cursor(self):
        return FakeCursor(self)

    def commit(self) -> None:
        self._state.ingestions = {k: dict(v) for k, v in self.work_ingestions.items()}
        self._state.chunks = {k: [dict(r) for r in v] for k, v in self.work_chunks.items()}
        self.committed = True

    def rollback(self) -> None:
        self.work_ingestions = {k: dict(v) for k, v in self._state.ingestions.items()}
        self.work_chunks = {k: [dict(r) for r in v] for k, v in self._state.chunks.items()}
        self.rolled_back = True


def _repo(state: FakeState, connections: list[FakeConnection], **conn_kwargs) -> PostgresChunkRepository:
    @contextmanager
    def provider():
        conn = FakeConnection(state, **conn_kwargs)
        connections.append(conn)
        try:
            yield conn
        finally:
            conn.closed = True

    return PostgresChunkRepository(provider, insert_batch_size=2)


def _req(fence: int = 10, lease: uuid.UUID = LEASE_1, owner: uuid.UUID = OWNER_ID, model: str = MODEL_A):
    return IngestionRequest(
        document_id=DOC_ID,
        owner_id=owner,
        fencing_token=fence,
        lease_token=lease,
        embedding_model=model,
    )


def test_first_insert_executes_for_update_first_with_no_unlocked_precheck():
    state = FakeState()
    conns: list[FakeConnection] = []
    repo = _repo(state, conns)

    res = repo.persist(_req(fence=10), _make_chunks(3, "gen10"))
    assert res.idempotent_replay is False
    assert res.fencing_token == 10
    assert res.chunk_count == 3
    assert conns[0].committed is True
    assert conns[0].closed is True
    # First non-SET statement MUST be SELECT ... FOR UPDATE (no unlocked pre-check).
    non_set = [s for s in conns[0].sql_log if not s.startswith("SET LOCAL")]
    assert "FOR UPDATE" in non_set[0]
    assert len(state.chunks[DOC_ID]) == 3


def test_higher_fence_after_commit_replaces_chunks_and_is_not_replay():
    state = FakeState()
    conns: list[FakeConnection] = []
    repo = _repo(state, conns)

    first = repo.persist(_req(fence=10, lease=LEASE_1, model=MODEL_A), _make_chunks(2, "old"))
    assert first.idempotent_replay is False
    old_ts = state.ingestions[DOC_ID]["last_committed_at"]

    second = repo.persist(_req(fence=11, lease=LEASE_2, model=MODEL_B), _make_chunks(4, "new"))
    assert second.idempotent_replay is False
    assert second.fencing_token == 11
    assert second.chunk_count == 4
    assert second.embedding_model == MODEL_B
    assert state.ingestions[DOC_ID]["fencing_token"] == 11
    assert state.ingestions[DOC_ID]["active_lease_id"] == LEASE_2
    assert state.ingestions[DOC_ID]["last_committed_at"] >= old_ts
    assert [r["content"] for r in state.chunks[DOC_ID]] == [f"new {i}" for i in range(4)]


def test_exact_replay_performs_zero_mutations_and_preserves_state():
    state = FakeState()
    conns: list[FakeConnection] = []
    repo = _repo(state, conns)

    repo.persist(_req(fence=10, lease=LEASE_1, model=MODEL_A), _make_chunks(2, "v1"))
    original_ts = state.ingestions[DOC_ID]["last_committed_at"]

    replay = repo.persist(_req(fence=10, lease=LEASE_1, model=MODEL_A), _make_chunks(5, "ignored"))
    assert replay.idempotent_replay is True
    assert replay.chunk_count == 2
    assert replay.fencing_token == 10
    assert state.ingestions[DOC_ID]["last_committed_at"] == original_ts
    assert [r["content"] for r in state.chunks[DOC_ID]] == ["v1 0", "v1 1"]
    assert conns[1].committed is False
    assert conns[1].rolled_back is True
    assert conns[1].closed is True
    assert not any("DELETE" in s or "INSERT" in s or "UPDATE " in s for s in conns[1].sql_log)


@pytest.mark.parametrize(
    "bad_req,expected_code",
    [
        (_req(fence=9, lease=LEASE_1, model=MODEL_A), "STALE_FENCING_TOKEN"),
        (_req(fence=10, lease=LEASE_2, model=MODEL_A), "STALE_FENCING_TOKEN"),
        (_req(fence=10, lease=LEASE_1, model=MODEL_B), "INGESTION_MODEL_CONFLICT"),
        (_req(fence=11, lease=LEASE_2, owner=OTHER_OWNER), "STALE_FENCING_TOKEN"),
    ],
)
def test_fence_lease_model_and_owner_conflicts_reject_without_mutation(bad_req, expected_code):
    state = FakeState()
    conns: list[FakeConnection] = []
    repo = _repo(state, conns)
    repo.persist(_req(fence=10, lease=LEASE_1, model=MODEL_A), _make_chunks(2, "kept"))

    with pytest.raises(ProcessingError) as exc:
        repo.persist(bad_req, _make_chunks(3, "bad"))
    assert exc.value.status_code == 409
    assert exc.value.code == expected_code
    assert exc.value.retryable is False
    assert conns[1].rolled_back is True
    assert conns[1].closed is True
    assert [r["content"] for r in state.chunks[DOC_ID]] == ["kept 0", "kept 1"]


def test_first_insert_race_retries_select_for_update_and_classifies_competitor():
    state = FakeState()
    conns: list[FakeConnection] = []
    competitor = {
        "owner_id": OWNER_ID,
        "fencing_token": 11,
        "active_lease_id": LEASE_2,
        "embedding_model": MODEL_A,
        "chunk_count": 2,
        "last_committed_at": datetime.now(timezone.utc),
    }
    repo = _repo(state, conns, simulate_first_insert_loser=True, competitor_row=competitor)

    with pytest.raises(ProcessingError) as exc:
        repo.persist(_req(fence=10, lease=LEASE_1), _make_chunks(2, "stale"))
    assert exc.value.status_code == 409
    assert exc.value.code == "STALE_FENCING_TOKEN"
    assert conns[0].rolled_back is True
    assert conns[0].closed is True


def test_mid_batch_insert_failure_rolls_back_and_preserves_old_committed_chunks():
    state = FakeState()
    conns: list[FakeConnection] = []
    seed_repo = _repo(state, conns)
    seed_repo.persist(_req(fence=10), _make_chunks(2, "stable"))
    old_meta = dict(state.ingestions[DOC_ID])

    failing_repo = _repo(state, conns, fail_on_insert_call=2)  # batch_size=2, 4 chunks -> fail batch 2
    with pytest.raises(ProcessingError) as exc:
        failing_repo.persist(_req(fence=11, lease=LEASE_2), _make_chunks(4, "partial"))
    assert exc.value.status_code == 503
    assert exc.value.code == "DATABASE_UNAVAILABLE"
    assert conns[1].committed is False
    assert conns[1].rolled_back is True
    assert conns[1].closed is True
    assert state.ingestions[DOC_ID] == old_meta
    assert [r["content"] for r in state.chunks[DOC_ID]] == ["stable 0", "stable 1"]


@pytest.mark.parametrize(
    "sqlstate,constraint,expected_status,expected_code,expected_retryable",
    [
        ("23503", "fk_doc_ingestions_document_owner", 404, "DOCUMENT_NOT_FOUND", False),
        ("23503", "fk_document_chunks_document_owner", 404, "DOCUMENT_NOT_FOUND", False),
        ("23503", "some_unrelated_fk", 503, "DATABASE_UNAVAILABLE", True),
        ("40P01", None, 503, "DATABASE_UNAVAILABLE", True),  # deadlock MUST be retryable 503, never 404
        ("55P03", None, 503, "DATABASE_UNAVAILABLE", True),  # lock timeout MUST be retryable 503, never 404
        ("40001", None, 503, "DATABASE_UNAVAILABLE", True),
        ("57014", None, 503, "DATABASE_UNAVAILABLE", True),
    ],
)
def test_sqlstate_error_mapping(sqlstate, constraint, expected_status, expected_code, expected_retryable):
    def boom(sql, params, conn):
        if "INSERT INTO ai.document_ingestions" in sql:
            raise FakePgError(sqlstate, constraint)
        return None

    state = FakeState()
    conns: list[FakeConnection] = []
    repo = _repo(state, conns, on_execute=boom)
    with pytest.raises(ProcessingError) as exc:
        repo.persist(_req(fence=10), _make_chunks(1))
    assert exc.value.status_code == expected_status
    assert exc.value.code == expected_code
    assert exc.value.retryable is expected_retryable
    assert conns[0].rolled_back is True
    assert conns[0].closed is True


def test_cancel_event_before_delete_and_before_commit_rolls_back():
    cancel = threading.Event()
    state = FakeState()
    conns: list[FakeConnection] = []

    def cancel_on_update(sql, params, conn):
        if "UPDATE ai.document_ingestions" in sql:
            cancel.set()
        return None

    repo = _repo(state, conns, on_execute=cancel_on_update)
    with pytest.raises(RequestAbortedError):
        repo.persist(_req(fence=10), _make_chunks(1), cancel_event=cancel)
    assert conns[0].committed is False
    assert conns[0].rolled_back is True
    assert conns[0].closed is True
    assert DOC_ID not in state.ingestions
    assert DOC_ID not in state.chunks

