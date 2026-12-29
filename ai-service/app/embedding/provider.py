import logging
import threading
from dataclasses import dataclass
from typing import Any, Callable

from app.chunking.tokenizer import (
    MiniLMTokenizer,
    SPECIAL_TOKEN_OVERHEAD,
    UNBOUNDED_TOKENIZER_MAX_LENGTH,
)
from app.errors import ProcessingError

logger = logging.getLogger("documind.ai.embedding.provider")


@dataclass(frozen=True, slots=True)
class EmbeddingBundle:
    model_name: str
    dimension: int
    effective_sequence_limit: int
    tokenizer: MiniLMTokenizer
    model: Any


def _as_concrete_positive_int(value: Any) -> int | None:
    if isinstance(value, bool) or not isinstance(value, int):
        return None
    if value <= 0:
        return None
    return value


def resolve_effective_sequence_limit(
    model: Any,
    hf_tokenizer: Any,
    *,
    max_content_tokens: int = 240,
    special_token_overhead: int = SPECIAL_TOKEN_OVERHEAD,
) -> int:
    """
    Computes and verifies the effective usable sequence limit across BOTH
    SentenceTransformer.max_seq_length and tokenizer.model_max_length.
    Fails closed with 503 MODEL_UNAVAILABLE if either bound cannot accommodate
    max_content_tokens + special_token_overhead (242 for approved 240 content tokens).
    """
    required = max_content_tokens + special_token_overhead

    model_max_raw = getattr(model, "max_seq_length", None)
    model_max = _as_concrete_positive_int(model_max_raw)
    if model_max is None or model_max < required:
        logger.error("model.max_seq_length=%r is below required %d", model_max_raw, required)
        raise ProcessingError(
            status_code=503,
            title="Model unavailable",
            code="MODEL_UNAVAILABLE",
            detail="Embedding model sequence limit does not meet requirements.",
            retryable=True,
        )

    tok_max_raw = getattr(hf_tokenizer, "model_max_length", None)
    tok_max: int | None = None
    if tok_max_raw is not None:
        parsed_tok_max = _as_concrete_positive_int(tok_max_raw)
        if parsed_tok_max is None:
            logger.error("tokenizer.model_max_length=%r is invalid", tok_max_raw)
            raise ProcessingError(
                status_code=503,
                title="Model unavailable",
                code="MODEL_UNAVAILABLE",
                detail="Tokenizer sequence limit configuration is invalid.",
                retryable=True,
            )
        # HuggingFace uses very large sentinels (e.g. 1e30) to denote no fixed tokenizer limit.
        if parsed_tok_max < UNBOUNDED_TOKENIZER_MAX_LENGTH:
            if parsed_tok_max < required:
                logger.error(
                    "tokenizer.model_max_length=%d is below required %d",
                    parsed_tok_max,
                    required,
                )
                raise ProcessingError(
                    status_code=503,
                    title="Model unavailable",
                    code="MODEL_UNAVAILABLE",
                    detail="Tokenizer sequence limit does not meet requirements.",
                    retryable=True,
                )
            tok_max = parsed_tok_max

    effective = min(model_max, tok_max) if tok_max is not None else model_max
    if effective < required:
        raise ProcessingError(
            status_code=503,
            title="Model unavailable",
            code="MODEL_UNAVAILABLE",
            detail="Effective model sequence limit does not meet requirements.",
            retryable=True,
        )
    return effective


def _default_model_factory(model_name: str, local_files_only: bool) -> Any:
    # Imported strictly inside lazy loader so startup and health checks never pull in torch/transformers.
    from sentence_transformers import SentenceTransformer

    return SentenceTransformer(
        model_name,
        local_files_only=local_files_only,
    )


class ModelProvider:
    """
    Lazy, thread-safe double-checked singleton holder for the MiniLM tokenizer and model.
    Failed loads are never cached so subsequent retries can recover cleanly.
    """

    def __init__(
        self,
        *,
        model_name: str = "sentence-transformers/all-MiniLM-L6-v2",
        expected_dimension: int = 384,
        max_content_tokens: int = 240,
        local_files_only: bool = False,
        model_factory: Callable[[str, bool], Any] | None = None,
    ) -> None:
        self._model_name = model_name
        self._expected_dimension = expected_dimension
        self._max_content_tokens = max_content_tokens
        self._local_files_only = local_files_only
        self._model_factory = model_factory or _default_model_factory
        self._lock = threading.Lock()
        self._bundle: EmbeddingBundle | None = None

    @property
    def is_loaded(self) -> bool:
        return self._bundle is not None

    def get_bundle(self) -> EmbeddingBundle:
        bundle = self._bundle
        if bundle is not None:
            return bundle

        with self._lock:
            if self._bundle is not None:
                return self._bundle

            try:
                model = self._model_factory(self._model_name, self._local_files_only)
                dim_fn = getattr(model, "get_sentence_embedding_dimension", None)
                if not callable(dim_fn):
                    raise ValueError("Model does not expose get_sentence_embedding_dimension().")
                dimension = _as_concrete_positive_int(dim_fn())
                if dimension != self._expected_dimension:
                    raise ValueError(
                        f"Expected embedding dimension {self._expected_dimension}, got {dimension}."
                    )

                hf_tokenizer = getattr(model, "tokenizer", None)
                if hf_tokenizer is None or not callable(getattr(hf_tokenizer, "encode", None)):
                    raise ValueError("Model does not expose a usable tokenizer.encode().")

                effective_limit = resolve_effective_sequence_limit(
                    model,
                    hf_tokenizer,
                    max_content_tokens=self._max_content_tokens,
                    special_token_overhead=SPECIAL_TOKEN_OVERHEAD,
                )

                loaded = EmbeddingBundle(
                    model_name=self._model_name,
                    dimension=dimension,
                    effective_sequence_limit=effective_limit,
                    tokenizer=MiniLMTokenizer(hf_tokenizer),
                    model=model,
                )
            except ProcessingError:
                raise
            except Exception as exc:
                logger.exception("failed to initialize embedding model")
                raise ProcessingError(
                    status_code=503,
                    title="Model unavailable",
                    code="MODEL_UNAVAILABLE",
                    detail="Embedding model is temporarily unavailable.",
                    retryable=True,
                ) from exc

            self._bundle = loaded
            return loaded

