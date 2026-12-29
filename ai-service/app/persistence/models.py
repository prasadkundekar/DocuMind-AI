import threading
import uuid
from dataclasses import dataclass
from datetime import datetime
from enum import Enum
from typing import Protocol

from app.embedding.models import EmbeddedChunk


class IngestionAction(str, Enum):
    REPLACE = "REPLACE"
    REPLAY = "REPLAY"


@dataclass(frozen=True, slots=True)
class ExistingIngestionRow:
    owner_id: uuid.UUID
    fencing_token: int
    active_lease_id: uuid.UUID | None
    embedding_model: str
    chunk_count: int
    last_committed_at: datetime | None


@dataclass(frozen=True, slots=True)
class IngestionRequest:
    document_id: uuid.UUID
    owner_id: uuid.UUID
    fencing_token: int
    lease_token: uuid.UUID
    embedding_model: str
    embedding_dimension: int = 384


@dataclass(frozen=True, slots=True)
class PersistIngestionResult:
    document_id: uuid.UUID
    fencing_token: int
    chunk_count: int
    embedding_model: str
    embedding_dimension: int
    idempotent_replay: bool


class IngestionRepository(Protocol):
    def persist(
        self,
        request: IngestionRequest,
        embedded_chunks: list[EmbeddedChunk],
        *,
        cancel_event: threading.Event | None = None,
        deadline: float | None = None,
    ) -> PersistIngestionResult: ...

