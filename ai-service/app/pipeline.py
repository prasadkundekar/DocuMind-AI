import threading
from dataclasses import dataclass
from pathlib import Path

from app.chunking.chunker import DocumentChunker
from app.chunking.models import ChunkRecord
from app.embedding.embedder import SentenceTransformerEmbedder
from app.embedding.provider import ModelProvider
from app.errors import check_abort
from app.extraction.models import DocumentExtractor
from app.extraction.registry import get_extractor
from app.intake import ProcessMetadata
from app.persistence.models import IngestionRepository, IngestionRequest, PersistIngestionResult


@dataclass(frozen=True, slots=True)
class ProcessedDocument:
    page_count: int | None
    chunks: list[ChunkRecord]
    total_tokens: int


@dataclass(frozen=True, slots=True)
class PersistedDocumentSummary:
    page_count: int | None
    chunk_count: int
    total_tokens: int
    embedding_model: str
    embedding_dimension: int
    fencing_token: int
    idempotent_replay: bool


class DocumentProcessingPipeline:
    """
    Stage 4B/4C document processing pipeline:
      - process(): extract + normalize + chunk (kept for Stage 4B compatibility & tests)
      - process_and_persist(): extract -> real MiniLM WordPiece chunk -> bounded batch
        embed -> single atomic fenced PostgreSQL/pgvector commit.
    """

    def __init__(
        self,
        *,
        extractors: dict[str, DocumentExtractor] | None = None,
        chunker: DocumentChunker | None = None,
        model_provider: ModelProvider | None = None,
        embedder: SentenceTransformerEmbedder | None = None,
        repository: IngestionRepository | None = None,
        max_content_tokens: int = 240,
        target_tokens: int = 200,
        overlap_tokens: int = 35,
    ) -> None:
        self.extractors = extractors
        self.chunker = chunker
        self.model_provider = model_provider
        self.embedder = embedder
        self.repository = repository
        self.max_content_tokens = max_content_tokens
        self.target_tokens = target_tokens
        self.overlap_tokens = overlap_tokens

    def process(self, file_path: Path, media_type: str) -> ProcessedDocument:
        extractor = get_extractor(media_type, self.extractors)
        extracted = extractor.extract(file_path)
        active_chunker = self.chunker or DocumentChunker(
            target_tokens=self.target_tokens,
            overlap_tokens=self.overlap_tokens,
            max_tokens=self.max_content_tokens,
        )
        chunks = active_chunker.chunk(extracted)
        total_tokens = sum(c.token_count for c in chunks)
        return ProcessedDocument(
            page_count=extracted.page_count,
            chunks=chunks,
            total_tokens=total_tokens,
        )

    def process_and_persist(
        self,
        file_path: Path,
        metadata: ProcessMetadata,
        *,
        cancel_event: threading.Event | None = None,
        inference_deadline: float | None = None,
        commit_deadline: float | None = None,
    ) -> PersistedDocumentSummary:
        if self.model_provider is None or self.embedder is None or self.repository is None:
            raise RuntimeError("Stage 4C dependencies (model_provider, embedder, repository) are required.")

        check_abort(cancel_event, inference_deadline, stage="pre-extraction")
        extractor = get_extractor(metadata.media_type, self.extractors)
        extracted = extractor.extract(file_path)

        check_abort(cancel_event, inference_deadline, stage="pre-chunking")
        bundle = self.model_provider.get_bundle()
        active_chunker = self.chunker or DocumentChunker(
            tokenizer=bundle.tokenizer,
            target_tokens=self.target_tokens,
            overlap_tokens=self.overlap_tokens,
            max_tokens=self.max_content_tokens,
            effective_sequence_limit=bundle.effective_sequence_limit,
        )
        chunks = active_chunker.chunk(extracted)
        total_tokens = sum(c.token_count for c in chunks)

        check_abort(cancel_event, inference_deadline, stage="pre-embedding")
        embedded_chunks = self.embedder.embed_chunks(
            chunks,
            bundle=bundle,
            cancel_event=cancel_event,
            deadline=inference_deadline,
        )

        check_abort(cancel_event, commit_deadline, stage="pre-persistence")
        request = IngestionRequest(
            document_id=metadata.document_id,
            owner_id=metadata.owner_id,
            fencing_token=metadata.fencing_token,
            lease_token=metadata.lease_token,
            embedding_model=bundle.model_name,
            embedding_dimension=bundle.dimension,
        )
        persisted: PersistIngestionResult = self.repository.persist(
            request,
            embedded_chunks,
            cancel_event=cancel_event,
            deadline=commit_deadline,
        )
        return PersistedDocumentSummary(
            page_count=extracted.page_count,
            chunk_count=persisted.chunk_count,
            total_tokens=total_tokens,
            embedding_model=persisted.embedding_model,
            embedding_dimension=persisted.embedding_dimension,
            fencing_token=persisted.fencing_token,
            idempotent_replay=persisted.idempotent_replay,
        )

