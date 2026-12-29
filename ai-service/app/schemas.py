from pydantic import BaseModel, Field


class DocumentProcessResponse(BaseModel):
    """Bounded Stage 4C summary returned after atomic embedding + pgvector persistence."""

    documentId: str
    status: str = "PERSISTED"
    pageCount: int | None = None
    chunkCount: int = Field(gt=0)
    totalTokens: int = Field(gt=0)
    embeddingModel: str
    embeddingDimension: int = Field(gt=0)
    fencingToken: int = Field(ge=1)
    sha256: str
    idempotentReplay: bool = False
    processingMs: int = Field(ge=0)

