import threading
import time

import anyio
from fastapi import APIRouter, Depends, File, Form, Request, UploadFile

from app.config import Settings, get_settings
from app.database import open_db_connection
from app.embedding.embedder import SentenceTransformerEmbedder
from app.embedding.provider import ModelProvider
from app.errors import ProcessingError, RequestAbortedError
from app.intake import stage_upload_file, validate_metadata
from app.persistence.chunk_repository import PostgresChunkRepository
from app.pipeline import DocumentProcessingPipeline
from app.schemas import DocumentProcessResponse

router = APIRouter(prefix="/internal/v1", tags=["internal"])


def _get_or_create_model_provider(request: Request, settings: Settings) -> ModelProvider:
    provider: ModelProvider | None = getattr(request.app.state, "model_provider", None)
    if provider is None:
        provider = ModelProvider(
            model_name=settings.embedding_model_name,
            expected_dimension=settings.embedding_dimension,
            max_content_tokens=settings.embedding_max_content_tokens,
            local_files_only=settings.embedding_local_files_only,
        )
        request.app.state.model_provider = provider
    return provider


def _get_or_create_semaphore(request: Request, settings: Settings) -> threading.BoundedSemaphore:
    sem: threading.BoundedSemaphore | None = getattr(request.app.state, "processing_semaphore", None)
    if sem is None:
        sem = threading.BoundedSemaphore(settings.max_concurrent_jobs)
        request.app.state.processing_semaphore = sem
    return sem


def get_pipeline(
    request: Request,
    settings: Settings = Depends(get_settings),
) -> DocumentProcessingPipeline:
    model_provider = _get_or_create_model_provider(request, settings)
    embedder = SentenceTransformerEmbedder(
        model_provider,
        batch_size=settings.embedding_batch_size,
        expected_dimension=settings.embedding_dimension,
    )
    repository = PostgresChunkRepository(
        lambda: open_db_connection(settings),
        insert_batch_size=settings.db_insert_batch_size,
        statement_timeout_ms=settings.db_statement_timeout_ms,
        lock_timeout_ms=settings.db_lock_timeout_ms,
        embedding_dimension=settings.embedding_dimension,
    )
    return DocumentProcessingPipeline(
        model_provider=model_provider,
        embedder=embedder,
        repository=repository,
        max_content_tokens=settings.embedding_max_content_tokens,
    )


@router.post("/documents/process", response_model=DocumentProcessResponse)
async def process_document(
    request: Request,
    file: UploadFile = File(...),
    document_id: str = Form(...),
    owner_id: str = Form(...),
    filename: str = Form(...),
    media_type: str = Form(...),
    sha256: str = Form(...),
    fencing_token: int = Form(...),
    lease_token: str = Form(...),
    settings: Settings = Depends(get_settings),
    pipeline: DocumentProcessingPipeline = Depends(get_pipeline),
) -> DocumentProcessResponse:
    metadata = validate_metadata(
        document_id=document_id,
        owner_id=owner_id,
        filename=filename,
        media_type=media_type,
        sha256=sha256,
        fencing_token=fencing_token,
        lease_token=lease_token,
    )

    started = time.monotonic()
    semaphore = _get_or_create_semaphore(request, settings)
    if not semaphore.acquire(blocking=False):
        raise ProcessingError(
            status_code=503,
            title="Service busy",
            code="SERVICE_BUSY",
            detail="AI processing capacity is currently busy. Please retry.",
            retryable=True,
        )

    try:
        async with stage_upload_file(request, file, expected_sha256=metadata.sha256) as temp_path:
            if await request.is_disconnected():
                raise RequestAbortedError("Request cancelled before processing began.")

            cancel_event = threading.Event()
            worker_done = anyio.Event()
            commit_deadline = started + settings.processing_deadline_seconds
            inference_deadline = commit_deadline - settings.commit_deadline_reserve_seconds

            def run_worker():
                return pipeline.process_and_persist(
                    temp_path,
                    metadata,
                    cancel_event=cancel_event,
                    inference_deadline=inference_deadline,
                    commit_deadline=commit_deadline,
                )

            async def disconnect_watcher() -> None:
                try:
                    while not worker_done.is_set():
                        if await request.is_disconnected():
                            cancel_event.set()
                            return
                        with anyio.move_on_after(settings.disconnect_poll_interval_seconds):
                            await worker_done.wait()
                finally:
                    # Also fires immediately on external server/task-group cancellation.
                    if not worker_done.is_set():
                        cancel_event.set()

            try:
                async with anyio.create_task_group() as tg:
                    tg.start_soon(disconnect_watcher)
                    try:
                        # abandon_on_cancel=False ensures AnyIO waits for the worker thread to exit
                        # before releasing the semaphore or unlinking temp_path.
                        summary = await anyio.to_thread.run_sync(run_worker, abandon_on_cancel=False)
                    finally:
                        worker_done.set()
            except BaseExceptionGroup as eg:
                if len(eg.exceptions) == 1:
                    raise eg.exceptions[0] from None
                raise
    finally:
        semaphore.release()

    elapsed_ms = max(0, int((time.monotonic() - started) * 1000))
    return DocumentProcessResponse(
        documentId=str(metadata.document_id),
        status="PERSISTED",
        pageCount=summary.page_count,
        chunkCount=summary.chunk_count,
        totalTokens=summary.total_tokens,
        embeddingModel=summary.embedding_model,
        embeddingDimension=summary.embedding_dimension,
        fencingToken=summary.fencing_token,
        sha256=metadata.sha256,
        idempotentReplay=summary.idempotent_replay,
        processingMs=elapsed_ms,
    )

