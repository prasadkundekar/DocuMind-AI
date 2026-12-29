import logging
import re
from typing import Any, Protocol

from app.errors import ProcessingError

logger = logging.getLogger("documind.ai.tokenizer")

_WORDPIECE_APPROX_RE = re.compile(r"\w+|[^\w\s]", re.UNICODE)

SPECIAL_TOKEN_OVERHEAD = 2  # [CLS] + [SEP]
UNBOUNDED_TOKENIZER_MAX_LENGTH = 1_000_000


class Tokenizer(Protocol):
    def count_tokens(self, text: str) -> int: ...


class ConservativeWordPieceEstimator:
    """
    Deterministic Stage 4B tokenizer estimator approximating WordPiece splitting.
    Long alphanumeric runs are over-counted conservatively so chunks stay below
    all-MiniLM-L6-v2's 256-token ceiling.

    Retained for Stage 4B unit-test compatibility only; Stage 4C persistence
    always uses MiniLMTokenizer wrapping the real all-MiniLM-L6-v2 WordPiece tokenizer.
    """

    def count_tokens(self, text: str) -> int:
        if not text:
            return 0
        total = 0
        for piece in _WORDPIECE_APPROX_RE.findall(text):
            if len(piece) <= 6:
                total += 1
            else:
                # Approximate subword splits for longer words/identifiers/URLs.
                total += (len(piece) + 4) // 5
        return total


class MiniLMTokenizer:
    """
    Adapter around the real sentence-transformers/all-MiniLM-L6-v2 WordPiece tokenizer.
      - count_tokens() counts CONTENT tokens only (add_special_tokens=False, truncation=False).
      - count_total_tokens() counts FULL model input tokens including [CLS] and [SEP]
        (add_special_tokens=True, truncation=False).
    """

    def __init__(self, hf_tokenizer: Any) -> None:
        self._tokenizer = hf_tokenizer

    def count_tokens(self, text: str) -> int:
        if not text:
            return 0
        return self._encode_len(text, add_special_tokens=False)

    def count_total_tokens(self, text: str) -> int:
        if not text:
            return SPECIAL_TOKEN_OVERHEAD
        return self._encode_len(text, add_special_tokens=True)

    def _encode_len(self, text: str, *, add_special_tokens: bool) -> int:
        try:
            ids = self._tokenizer.encode(
                text,
                add_special_tokens=add_special_tokens,
                truncation=False,
            )
            return len(ids)
        except ProcessingError:
            raise
        except Exception as exc:
            logger.exception("tokenizer encoding failed")
            raise ProcessingError(
                status_code=503,
                title="Model unavailable",
                code="MODEL_UNAVAILABLE",
                detail="Tokenizer is temporarily unavailable.",
                retryable=True,
            ) from exc

