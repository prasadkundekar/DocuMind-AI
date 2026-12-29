import logging
import threading
from typing import Protocol

from app.chunking.models import ChunkRecord
from app.embedding.models import EmbeddedChunk, validate_embedding_matrix
from app.embedding.provider import EmbeddingBundle, ModelProvider
from app.errors import ProcessingError, check_abort

logger = logging.getLogger("documind.ai.embedding")


class Embedder(Protocol):
    def embed_chunks(
        self,
        chunks: list[ChunkRecord],
        *,
        bundle: EmbeddingBundle,
        cancel_event: threading.Event | None = None,
        deadline: float | None = None,
    ) -> list[EmbeddedChunk]: ...


class SentenceTransformerEmbedder:
    """
    Bounded-batch, unit-normalized embedding generator with pre-inference
    sequence-limit verification and per-batch cancellation/deadline checks.
    """

    def __init__(
        self,
        model_provider: ModelProvider,
        *,
        batch_size: int = 32,
        expected_dimension: int = 384,
    ) -> None:
        if batch_size < 1:
            raise ValueError("batch_size must be positive.")
        self._model_provider = model_provider
        self._batch_size = batch_size
        self._expected_dimension = expected_dimension

    def embed_chunks(
        self,
        chunks: list[ChunkRecord],
        *,
        bundle: EmbeddingBundle | None = None,
        cancel_event: threading.Event | None = None,
        deadline: float | None = None,
    ) -> list[EmbeddedChunk]:
        if not chunks:
            raise ProcessingError(
                status_code=422,
                title="No readable text",
                code="EMPTY_EXTRACTED_TEXT",
                detail="Document produced no chunks to embed.",
                retryable=False,
            )

        active = bundle or self._model_provider.get_bundle()

        # Verify no chunk will ever be silently truncated by the model before running inference.
        for chunk in chunks:
            total_tokens = active.tokenizer.count_total_tokens(chunk.content)
            if total_tokens > active.effective_sequence_limit:
                raise ProcessingError(
                    status_code=422,
                    title="Extraction limit exceeded",
                    code="EXTRACTION_LIMIT_EXCEEDED",
                    detail="Chunk exceeded effective model sequence limit.",
                    retryable=False,
                )

        embedded: list[EmbeddedChunk] = []
        for start in range(0, len(chunks), self._batch_size):
            check_abort(cancel_event, deadline, stage="embedding")
            batch = chunks[start : start + self._batch_size]
            texts = [c.content for c in batch]
            try:
                raw_vectors = active.model.encode(
                    texts,
                    batch_size=len(texts),
                    normalize_embeddings=True,
                    convert_to_numpy=True,
                    show_progress_bar=False,
                )
                validated = validate_embedding_matrix(
                    raw_vectors,
                    expected_count=len(batch),
                    expected_dimension=self._expected_dimension,
                )
            except ProcessingError:
                raise
            except Exception as exc:
                logger.exception("embedding inference or validation failed")
                raise ProcessingError(
                    status_code=500,
                    title="Embedding failed",
                    code="EMBEDDING_FAILED",
                    detail="Failed to generate document embeddings.",
                    retryable=True,
                ) from exc

            for chunk, vector in zip(batch, validated):
                embedded.append(EmbeddedChunk(chunk=chunk, vector=vector))

        return embedded

