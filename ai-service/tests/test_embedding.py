import threading
import time

import numpy as np
import pytest
from fastapi.testclient import TestClient

from app import main
from app.chunking.models import ChunkRecord
from app.config import Settings, get_settings
from app.embedding.embedder import SentenceTransformerEmbedder
from app.embedding.models import format_pgvector_literal, validate_embedding_matrix
from app.embedding.provider import ModelProvider, resolve_effective_sequence_limit
from app.errors import ProcessingError, RequestAbortedError


def _unit_vectors(count: int, dim: int = 384) -> np.ndarray:
    rng = np.random.default_rng(42)
    mat = rng.standard_normal((count, dim)).astype(np.float32)
    norms = np.linalg.norm(mat, axis=1, keepdims=True)
    return mat / norms


def _chunk(idx: int, text: str = "hello world") -> ChunkRecord:
    return ChunkRecord(
        chunk_index=idx,
        content=text,
        content_hash=f"{idx:064x}"[-64:],
        page_start=1,
        page_end=1,
        section=None,
        token_count=len(text.split()),
        char_count=len(text),
    )


class FakeTokenizer:
    def __init__(self, model_max_length=512) -> None:
        self.model_max_length = model_max_length

    def encode(self, text: str, *, add_special_tokens: bool = True, truncation: bool = False):
        n = len(text.split())
        return [1] * (n + (2 if add_special_tokens else 0))


class FakeModel:
    def __init__(
        self,
        *,
        dim: int = 384,
        max_seq_length=256,
        tok_max_length=512,
        encode_fn=None,
    ) -> None:
        self._dim = dim
        self.max_seq_length = max_seq_length
        self.tokenizer = FakeTokenizer(model_max_length=tok_max_length)
        self.batch_sizes: list[int] = []
        self._encode_fn = encode_fn

    def get_sentence_embedding_dimension(self) -> int:
        return self._dim

    def encode(
        self,
        texts: list[str],
        *,
        batch_size: int,
        normalize_embeddings: bool,
        convert_to_numpy: bool,
        show_progress_bar: bool,
    ):
        assert normalize_embeddings is True
        assert convert_to_numpy is True
        assert show_progress_bar is False
        self.batch_sizes.append(len(texts))
        if self._encode_fn is not None:
            return self._encode_fn(texts)
        return _unit_vectors(len(texts), self._dim)


def test_model_never_loads_at_startup_or_health_checks(monkeypatch):
    load_calls = 0

    def factory(name, local_only):
        nonlocal load_calls
        load_calls += 1
        return FakeModel()

    provider = ModelProvider(model_factory=factory)
    main.app.state.model_provider = provider
    main.app.dependency_overrides[get_settings] = lambda: Settings(
        db_password="unused",
        internal_service_token="t" * 40,
    )
    monkeypatch.setattr(main, "database_is_ready", lambda _: True)
    try:
        client = TestClient(main.app)
        assert client.get("/health/live").status_code == 200
        assert client.get("/health/ready").status_code == 200
        assert load_calls == 0
        assert provider.is_loaded is False
    finally:
        main.app.dependency_overrides.clear()
        main.app.state.model_provider = None


def test_model_provider_is_thread_safe_singleton_and_does_not_cache_failures():
    attempts = 0
    lock = threading.Lock()

    def flaky_factory(name, local_only):
        nonlocal attempts
        with lock:
            attempts += 1
            current = attempts
        if current == 1:
            raise RuntimeError("transient download failure")
        time.sleep(0.05)
        return FakeModel()

    provider = ModelProvider(model_factory=flaky_factory)
    with pytest.raises(ProcessingError) as exc:
        provider.get_bundle()
    assert exc.value.status_code == 503
    assert exc.value.code == "MODEL_UNAVAILABLE"
    assert provider.is_loaded is False

    bundles = []
    errors = []

    def worker():
        try:
            bundles.append(provider.get_bundle())
        except Exception as e:
            errors.append(e)

    threads = [threading.Thread(target=worker) for _ in range(4)]
    for t in threads:
        t.start()
    for t in threads:
        t.join()

    assert errors == []
    assert len(bundles) == 4
    assert all(b is bundles[0] for b in bundles)
    assert attempts == 2  # 1 failed + 1 successful shared load


@pytest.mark.parametrize(
    "model_max,tok_max,expected_ok,expected_limit",
    [
        (256, 512, True, 256),
        (256, 10**30, True, 256),  # HF unbounded sentinel
        (256, 245, True, 245),  # concrete tokenizer limit tighter than model
        (242, None, True, 242),  # exact minimum (240 content + 2 special)
        (241, 512, False, 0),  # model too small
        (None, 512, False, 0),  # missing model.max_seq_length
        (256, 241, False, 0),  # concrete tokenizer too small
        (256, True, False, 0),  # bool rejected
    ],
)
def test_resolve_effective_sequence_limit(model_max, tok_max, expected_ok, expected_limit):
    model = FakeModel(max_seq_length=model_max, tok_max_length=tok_max)
    if expected_ok:
        assert (
            resolve_effective_sequence_limit(model, model.tokenizer, max_content_tokens=240)
            == expected_limit
        )
    else:
        with pytest.raises(ProcessingError) as exc:
            resolve_effective_sequence_limit(model, model.tokenizer, max_content_tokens=240)
        assert exc.value.status_code == 503
        assert exc.value.code == "MODEL_UNAVAILABLE"


def test_model_provider_rejects_wrong_dimension():
    provider = ModelProvider(model_factory=lambda *_: FakeModel(dim=768))
    with pytest.raises(ProcessingError) as exc:
        provider.get_bundle()
    assert exc.value.status_code == 503
    assert exc.value.code == "MODEL_UNAVAILABLE"


def test_embedder_batches_and_validates_vectors():
    fake = FakeModel()
    provider = ModelProvider(model_factory=lambda *_: fake)
    embedder = SentenceTransformerEmbedder(provider, batch_size=32)

    chunks = [_chunk(i, f"chunk {i}") for i in range(75)]
    results = embedder.embed_chunks(chunks)

    assert len(results) == 75
    assert fake.batch_sizes == [32, 32, 11]
    assert all(r.vector.shape == (384,) and r.vector.dtype == np.float32 for r in results)

    # Empty input rejected
    with pytest.raises(ProcessingError) as exc:
        embedder.embed_chunks([])
    assert exc.value.code == "EMPTY_EXTRACTED_TEXT"


def test_embedder_rejects_chunk_over_effective_sequence_limit_before_inference():
    fake = FakeModel(max_seq_length=242, tok_max_length=242)
    provider = ModelProvider(model_factory=lambda *_: fake)
    embedder = SentenceTransformerEmbedder(provider, batch_size=8)

    too_long = " ".join(["word"] * 241)  # 241 + 2 special = 243 > 242
    with pytest.raises(ProcessingError) as exc:
        embedder.embed_chunks([_chunk(0, too_long)])
    assert exc.value.status_code == 422
    assert exc.value.code == "EXTRACTION_LIMIT_EXCEEDED"
    assert fake.batch_sizes == []


@pytest.mark.parametrize(
    "bad_fn",
    [
        lambda texts: _unit_vectors(len(texts) + 1),  # wrong row count
        lambda texts: _unit_vectors(len(texts), dim=128),  # wrong dim
        lambda texts: np.full((len(texts), 384), np.nan, dtype=np.float32),  # NaN
        lambda texts: np.full((len(texts), 384), np.inf, dtype=np.float32),  # Inf
        lambda texts: np.zeros((len(texts), 384), dtype=np.float32),  # zero vector
        lambda texts: _unit_vectors(len(texts)) * 0.5,  # unnormalized
    ],
)
def test_embedder_rejects_invalid_model_outputs(bad_fn):
    provider = ModelProvider(model_factory=lambda *_: FakeModel(encode_fn=bad_fn))
    embedder = SentenceTransformerEmbedder(provider, batch_size=4)
    with pytest.raises(ProcessingError) as exc:
        embedder.embed_chunks([_chunk(0), _chunk(1)])
    assert exc.value.status_code == 500
    assert exc.value.code == "EMBEDDING_FAILED"
    assert exc.value.retryable is True


def test_embedder_checks_cancel_event_and_deadline_between_batches():
    cancel = threading.Event()

    def cancel_after_first(texts):
        cancel.set()
        return _unit_vectors(len(texts))

    fake = FakeModel(encode_fn=cancel_after_first)
    provider = ModelProvider(model_factory=lambda *_: fake)
    embedder = SentenceTransformerEmbedder(provider, batch_size=2)

    with pytest.raises(RequestAbortedError):
        embedder.embed_chunks([_chunk(i) for i in range(6)], cancel_event=cancel)
    assert fake.batch_sizes == [2]

    fake_timeout = FakeModel()
    provider_timeout = ModelProvider(model_factory=lambda *_: fake_timeout)
    embedder_timeout = SentenceTransformerEmbedder(provider_timeout, batch_size=2)
    with pytest.raises(ProcessingError) as exc:
        embedder_timeout.embed_chunks([_chunk(0)], deadline=time.monotonic() - 1)
    assert exc.value.status_code == 504
    assert exc.value.code == "PROCESSING_TIMEOUT"
    assert fake_timeout.batch_sizes == []


def test_format_pgvector_literal_and_matrix_validation():
    vec = _unit_vectors(1)[0]
    literal = format_pgvector_literal(vec)
    assert literal.startswith("[") and literal.endswith("]")
    parts = literal[1:-1].split(",")
    assert len(parts) == 384
    assert all(np.isfinite(float(p)) for p in parts)

    with pytest.raises(ValueError):
        format_pgvector_literal(np.zeros(10, dtype=np.float32))
    bad = vec.copy()
    bad[0] = np.nan
    with pytest.raises(ValueError):
        format_pgvector_literal(bad)
    with pytest.raises(ValueError):
        validate_embedding_matrix(vec, expected_count=1)  # 1D rejected

