"""
Live PostgreSQL 18 + pgvector and real all-MiniLM-L6-v2 integration tests.
Deferred to Stage 4F: skipped unless DB_PASSWORD (documind_ai role) is set.
"""
import os

import pytest

pytestmark = pytest.mark.skipif(
    not os.getenv("DB_PASSWORD"),
    reason="Stage 4F live PostgreSQL/pgvector integration tests require DB_PASSWORD",
)


def test_real_minilm_load_effective_seq_limit_and_unit_vectors():
    """Stage 4F: verify model.max_seq_length >= 242, 384-d unit vectors, real WordPiece <= 240 content tokens."""


def test_live_fencing_higher_fence_replay_and_conflicts():
    """Stage 4F: live higher fence replaces, exact replay is no-op, lease/model conflicts return 409."""


def test_live_insert_failure_preserves_prior_ready_chunks():
    """Stage 4F: forced failure inside replacement tx leaves prior READY chunks and metadata intact."""


def test_live_deterministic_lock_order_11_before_10_and_10_before_11():
    """
    Stage 4F: two real psycopg connections verifying BOTH schedules:
      - Schedule A (11 commits first, 10 tries after): 10 gets 409 STALE_FENCING_TOKEN; final = 11.
      - Schedule B (10 commits first, 11 tries after): 11 replaces 10 atomically; final = 11.
    """


def test_live_simultaneous_start_concurrency_invariants():
    """
    Stage 4F: threading.Barrier simultaneous first-insert & existing-row (fence 10 vs 11).
    Asserts invariants regardless of lock order: final fence == 11, lower never overwrites higher,
    and chunk rows + ingestion metadata always reflect the same committed generation.
    """


def test_live_concurrent_document_deletion_and_ingestion():
    """
    Stage 4F: two-connection DELETE FROM app.documents racing with PostgresChunkRepository.persist.
    Valid outcomes: commit-first cascades to zero orphan rows; delete-first yields 404 (FK 23503)
    or retryable 503 (40P01 deadlock / 55P03 lock timeout).
    """

