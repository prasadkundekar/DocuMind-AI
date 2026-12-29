import glob
import hashlib
import os
import tempfile
import threading
import time
import uuid

import anyio
import numpy as np
import pytest
from fastapi.testclient import TestClient

from app import main
from app.config import Settings, get_settings
from app.embedding.embedder import SentenceTransformerEmbedder
from app.embedding.provider import ModelProvider
from app.errors import ProcessingError, RequestAbortedError
from app.extraction.limits import MEDIA_DOCX, MEDIA_PDF, MEDIA_TXT
from app.middleware import RequestContextMiddleware
from app.persistence.models import IngestionRequest, PersistIngestionResult
from app.pipeline import DocumentProcessingPipeline
from app.routers import internal as internal_router
from tests.fixtures import TEST_TOKEN, build_docx_bytes, build_pdf_bytes


def _temp_intake_files() -> set[str]:
    return set(glob.glob(os.path.join(tempfile.gettempdir(), "documind-intake-*.part")))


class FakeTokenizer:
    model_max_length = 512

    def encode(self, text: str, *, add_special_tokens: bool = True, truncation: bool = False):
        n = len(text.split())
        return [1] * (n + (2 if add_special_tokens else 0))


class FakeModel:
    max_seq_length = 256
    tokenizer = FakeTokenizer()

    def get_sentence_embedding_dimension(self) -> int:
        return 384

    def encode(self, texts, *, batch_size, normalize_embeddings, convert_to_numpy, show_progress_bar):
        vec = np.zeros((len(texts), 384), dtype=np.float32)
        vec[:, 0] = 1.0
        return vec


class FakeRepository:
    def __init__(self, *, error: Exception | None = None, replay: bool = False) -> None:
        self.error = error
        self.replay = replay
        self.calls: list[tuple[IngestionRequest, int]] = []

    def persist(self, request: IngestionRequest, embedded_chunks, *, cancel_event=None, deadline=None):
        if self.error is not None:
            raise self.error
        self.calls.append((request, len(embedded_chunks)))
        return PersistIngestionResult(
            document_id=request.document_id,
            fencing_token=request.fencing_token,
            chunk_count=len(embedded_chunks),
            embedding_model=request.embedding_model,
            embedding_dimension=request.embedding_dimension,
            idempotent_replay=self.replay,
        )


def _make_fake_pipeline(repo: FakeRepository | None = None) -> tuple[DocumentProcessingPipeline, FakeRepository]:
    active_repo = repo or FakeRepository()
    provider = ModelProvider(model_factory=lambda *_: FakeModel())
    embedder = SentenceTransformerEmbedder(provider, batch_size=32)
    pipeline = DocumentProcessingPipeline(
        model_provider=provider,
        embedder=embedder,
        repository=active_repo,
    )
    return pipeline, active_repo


@pytest.fixture
def client():
    pipeline, _ = _make_fake_pipeline()
    main.app.dependency_overrides[get_settings] = lambda: Settings(
        db_password="unused",
        internal_service_token=TEST_TOKEN,
    )
    main.app.dependency_overrides[internal_router.get_pipeline] = lambda: pipeline
    main.app.state.processing_semaphore = None
    yield TestClient(main.app)
    main.app.dependency_overrides.clear()
    main.app.state.processing_semaphore = None


def _form_data(
    media_type: str,
    content: bytes,
    *,
    filename: str = "sample.pdf",
    sha_override: str | None = None,
    fencing_token: str = "1",
):
    return {
        "document_id": str(uuid.uuid4()),
        "owner_id": str(uuid.uuid4()),
        "filename": filename,
        "media_type": media_type,
        "sha256": sha_override or hashlib.sha256(content).hexdigest(),
        "fencing_token": fencing_token,
        "lease_token": str(uuid.uuid4()),
    }


def test_process_pdf_docx_and_txt_return_bounded_persisted_summary(client):
    before = _temp_intake_files()
    headers = {"X-Internal-Token": TEST_TOKEN, "X-Request-ID": "proc-123"}

    pdf_bytes = build_pdf_bytes(["Hello page one.", "Hello page two."])
    res_pdf = client.post(
        "/internal/v1/documents/process",
        headers=headers,
        data=_form_data(MEDIA_PDF, pdf_bytes, filename="report.pdf", fencing_token="7"),
        files={"file": ("report.pdf", pdf_bytes, MEDIA_PDF)},
    )
    assert res_pdf.status_code == 200
    assert res_pdf.headers["X-Request-ID"] == "proc-123"
    body = res_pdf.json()
    assert body["status"] == "PERSISTED"
    assert body["pageCount"] == 2
    assert body["chunkCount"] >= 1
    assert body["totalTokens"] >= 1
    assert body["embeddingModel"] == "sentence-transformers/all-MiniLM-L6-v2"
    assert body["embeddingDimension"] == 384
    assert body["fencingToken"] == 7
    assert body["idempotentReplay"] is False
    assert isinstance(body["processingMs"], int) and body["processingMs"] >= 0
    assert "chunks" not in body
    assert "embeddings" not in body

    docx_bytes = build_docx_bytes(headings_and_paragraphs=[("Heading 1", "Scope"), (None, "Body text.")])
    res_docx = client.post(
        "/internal/v1/documents/process",
        headers=headers,
        data=_form_data(MEDIA_DOCX, docx_bytes, filename="spec.docx"),
        files={"file": ("spec.docx", docx_bytes, MEDIA_DOCX)},
    )
    assert res_docx.status_code == 200
    assert res_docx.json()["pageCount"] is None
    assert res_docx.json()["status"] == "PERSISTED"

    txt_bytes = "Simple UTF-8 notes.".encode("utf-8")
    res_txt = client.post(
        "/internal/v1/documents/process",
        headers=headers,
        data=_form_data(MEDIA_TXT, txt_bytes, filename="notes.txt"),
        files={"file": ("notes.txt", txt_bytes, MEDIA_TXT)},
    )
    assert res_txt.status_code == 200
    assert res_txt.json()["pageCount"] is None
    assert _temp_intake_files() == before


@pytest.mark.parametrize(
    "err,expected_status,expected_code",
    [
        (ProcessingError(status_code=404, title="Missing", code="DOCUMENT_NOT_FOUND", detail="Gone"), 404, "DOCUMENT_NOT_FOUND"),
        (ProcessingError(status_code=409, title="Stale", code="STALE_FENCING_TOKEN", detail="Stale"), 409, "STALE_FENCING_TOKEN"),
        (ProcessingError(status_code=409, title="Model", code="INGESTION_MODEL_CONFLICT", detail="Conflict"), 409, "INGESTION_MODEL_CONFLICT"),
        (ProcessingError(status_code=503, title="Model", code="MODEL_UNAVAILABLE", detail="Down", retryable=True), 503, "MODEL_UNAVAILABLE"),
        (ProcessingError(status_code=503, title="DB", code="DATABASE_UNAVAILABLE", detail="Down", retryable=True), 503, "DATABASE_UNAVAILABLE"),
        (ProcessingError(status_code=504, title="Timeout", code="PROCESSING_TIMEOUT", detail="Slow", retryable=True), 504, "PROCESSING_TIMEOUT"),
    ],
)
def test_endpoint_maps_stage4c_errors_and_cleans_temp_files(err, expected_status, expected_code):
    before = _temp_intake_files()
    pipeline, _ = _make_fake_pipeline(FakeRepository(error=err))
    main.app.dependency_overrides[get_settings] = lambda: Settings(
        db_password="unused",
        internal_service_token=TEST_TOKEN,
    )
    main.app.dependency_overrides[internal_router.get_pipeline] = lambda: pipeline
    main.app.state.processing_semaphore = None
    try:
        client = TestClient(main.app)
        txt_bytes = b"Some valid text."
        res = client.post(
            "/internal/v1/documents/process",
            headers={"X-Internal-Token": TEST_TOKEN},
            data=_form_data(MEDIA_TXT, txt_bytes, filename="notes.txt"),
            files={"file": ("notes.txt", txt_bytes, MEDIA_TXT)},
        )
        assert res.status_code == expected_status
        assert res.json()["code"] == expected_code
        assert _temp_intake_files() == before
    finally:
        main.app.dependency_overrides.clear()
        main.app.state.processing_semaphore = None


def test_concurrency_gate_returns_503_service_busy_when_saturated():
    sem = threading.BoundedSemaphore(1)
    assert sem.acquire(blocking=False) is True
    main.app.state.processing_semaphore = sem
    pipeline, _ = _make_fake_pipeline()
    main.app.dependency_overrides[get_settings] = lambda: Settings(
        db_password="unused",
        internal_service_token=TEST_TOKEN,
    )
    main.app.dependency_overrides[internal_router.get_pipeline] = lambda: pipeline
    try:
        client = TestClient(main.app)
        txt_bytes = b"Queued text."
        res = client.post(
            "/internal/v1/documents/process",
            headers={"X-Internal-Token": TEST_TOKEN},
            data=_form_data(MEDIA_TXT, txt_bytes, filename="notes.txt"),
            files={"file": ("notes.txt", txt_bytes, MEDIA_TXT)},
        )
        assert res.status_code == 503
        assert res.json()["code"] == "SERVICE_BUSY"
        assert res.json()["retryable"] is True
    finally:
        sem.release()
        main.app.dependency_overrides.clear()
        main.app.state.processing_semaphore = None


def test_checksum_mismatch_bad_media_type_and_bad_fields_cleanup_temp_files(client):
    before = _temp_intake_files()
    headers = {"X-Internal-Token": TEST_TOKEN}
    txt_bytes = b"Legitimate content."

    mismatch = client.post(
        "/internal/v1/documents/process",
        headers=headers,
        data=_form_data(MEDIA_TXT, txt_bytes, filename="notes.txt", sha_override="0" * 64),
        files={"file": ("notes.txt", txt_bytes, MEDIA_TXT)},
    )
    assert mismatch.status_code == 422
    assert mismatch.json()["code"] == "CHECKSUM_MISMATCH"

    spoof = client.post(
        "/internal/v1/documents/process",
        headers=headers,
        data=_form_data(MEDIA_PDF, txt_bytes, filename="spoof.pdf"),
        files={"file": ("spoof.pdf", txt_bytes, MEDIA_PDF)},
    )
    assert spoof.status_code == 415

    bad_uuid = _form_data(MEDIA_TXT, txt_bytes, filename="notes.txt")
    bad_uuid["document_id"] = "not-a-uuid"
    invalid = client.post(
        "/internal/v1/documents/process",
        headers=headers,
        data=bad_uuid,
        files={"file": ("notes.txt", txt_bytes, MEDIA_TXT)},
    )
    assert invalid.status_code == 400
    assert _temp_intake_files() == before


def test_oversized_file_limit_cleans_up_temp_files(client, monkeypatch):
    before = _temp_intake_files()
    headers = {"X-Internal-Token": TEST_TOKEN}
    from app import intake

    monkeypatch.setattr(intake, "stage_upload_file", _wrap_small_limit(intake.stage_upload_file, 10))
    monkeypatch.setattr(internal_router, "stage_upload_file", intake.stage_upload_file)

    big_txt = b"x" * 11
    too_large = client.post(
        "/internal/v1/documents/process",
        headers=headers,
        data=_form_data(MEDIA_TXT, big_txt, filename="big.txt"),
        files={"file": ("big.txt", big_txt, MEDIA_TXT)},
    )
    assert too_large.status_code == 413
    assert too_large.json()["code"] == "DOCUMENT_TOO_LARGE"
    assert _temp_intake_files() == before


def test_client_disconnect_cleans_temp_file_stops_processing_and_sends_no_499(monkeypatch):
    from starlette.requests import ClientDisconnect, Request
    from app.intake import stage_upload_file

    before = _temp_intake_files()
    pipeline_called = False

    def spy_process_and_persist(self, *args, **kwargs):
        nonlocal pipeline_called
        pipeline_called = True
        raise AssertionError("pipeline.process_and_persist must not run after client disconnect")

    monkeypatch.setattr(DocumentProcessingPipeline, "process_and_persist", spy_process_and_persist)

    class DisconnectingUpload:
        closed = False

        async def read(self, size: int) -> bytes:
            raise ClientDisconnect()

        async def close(self) -> None:
            self.closed = True

    async def exercise_intake():
        scope = {"type": "http", "method": "POST", "path": "/internal/v1/documents/process", "headers": []}

        async def receive():
            return {"type": "http.request", "body": b"", "more_body": False}

        request = Request(scope, receive)
        upload = DisconnectingUpload()
        with pytest.raises(RequestAbortedError):
            async with stage_upload_file(request, upload, expected_sha256="0" * 64):
                spy_process_and_persist(DocumentProcessingPipeline())
        assert upload.closed is True

    anyio.run(exercise_intake)
    assert pipeline_called is False
    assert _temp_intake_files() == before

    async def aborting_app(scope, receive, send):
        raise RequestAbortedError("disconnected")

    async def exercise_middleware():
        sent = []
        app = RequestContextMiddleware(aborting_app)
        scope = {"type": "http", "method": "POST", "path": "/internal/v1/documents/process", "headers": []}

        async def receive():
            return {"type": "http.request", "body": b"", "more_body": False}

        async def send(message):
            sent.append(message)

        await app(scope, receive, send)
        return sent

    assert anyio.run(exercise_middleware) == []


def test_external_task_cancellation_signals_worker_waits_for_exit_before_cleanup():
    """
    Verifies that external CancelScope/task-group cancellation triggers cancel_event via
    the watcher's finally block AND waits (abandon_on_cancel=False) for the worker thread
    to finish and observe cancellation before releasing the semaphore or unlinking temp_path.
    """
    import io
    from starlette.datastructures import UploadFile
    from starlette.requests import Request
    from types import SimpleNamespace

    before = _temp_intake_files()
    worker_started = threading.Event()
    worker_observed_cancel = threading.Event()
    temp_exists_at_exit: list[bool] = []
    worker_exited = threading.Event()

    class BlockingPipeline:
        def process_and_persist(self, file_path, metadata, *, cancel_event, inference_deadline, commit_deadline):
            worker_started.set()
            # Wait until external cancellation triggers cancel_event.
            assert cancel_event.wait(timeout=3.0), "cancel_event was not set on external cancellation"
            worker_observed_cancel.set()
            time.sleep(0.05)  # prove caller waits for thread exit before cleanup
            temp_exists_at_exit.append(file_path.exists())
            worker_exited.set()
            raise RequestAbortedError("cancelled")

    async def scenario():
        settings = Settings(
            db_password="unused",
            internal_service_token=TEST_TOKEN,
            disconnect_poll_interval_seconds=0.5,
        )
        sem = threading.BoundedSemaphore(1)
        state = SimpleNamespace(processing_semaphore=sem, model_provider=None)
        app_obj = SimpleNamespace(state=state)
        scope = {
            "type": "http",
            "method": "POST",
            "path": "/internal/v1/documents/process",
            "headers": [],
            "app": app_obj,
        }

        async def receive():
            return {"type": "http.request", "body": b"", "more_body": False}

        request = Request(scope, receive)
        content = b"hello world"
        upload = UploadFile(file=io.BytesIO(content), filename="notes.txt")
        sha = hashlib.sha256(content).hexdigest()

        cancel_scope = anyio.CancelScope()

        async def run_endpoint():
            with pytest.raises(RequestAbortedError):
                with cancel_scope:
                    await internal_router.process_document(
                        request=request,
                        file=upload,
                        document_id=str(uuid.uuid4()),
                        owner_id=str(uuid.uuid4()),
                        filename="notes.txt",
                        media_type=MEDIA_TXT,
                        sha256=sha,
                        fencing_token=1,
                        lease_token=str(uuid.uuid4()),
                        settings=settings,
                        pipeline=BlockingPipeline(),
                    )

        async def trigger_external_cancel():
            while not worker_started.is_set():
                await anyio.sleep(0.01)
            cancel_scope.cancel()

        async with anyio.create_task_group() as tg:
            tg.start_soon(run_endpoint)
            tg.start_soon(trigger_external_cancel)

        assert worker_observed_cancel.is_set()
        assert worker_exited.is_set()
        assert temp_exists_at_exit == [True]
        # Semaphore must be released cleanly after worker exited.
        assert sem.acquire(blocking=False) is True
        sem.release()

    anyio.run(scenario)
    assert _temp_intake_files() == before


def _wrap_small_limit(orig, limit: int):
    def wrapper(request, upload, *, expected_sha256: str, max_file_bytes: int = limit):
        return orig(request, upload, expected_sha256=expected_sha256, max_file_bytes=limit)

    return wrapper
