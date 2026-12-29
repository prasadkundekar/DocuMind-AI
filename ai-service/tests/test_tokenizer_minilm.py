import pytest
from pydantic import ValidationError

from app.chunking.chunker import DocumentChunker
from app.chunking.tokenizer import MiniLMTokenizer, SPECIAL_TOKEN_OVERHEAD
from app.config import Settings
from app.errors import ProcessingError
from app.extraction.models import ExtractedDocument, ExtractedSegment


class FakeWordPieceTokenizer:
    """Deterministic WordPiece-like fake counting subword tokens without downloading a model."""

    def __init__(self, *, fail: bool = False, strip_chars: str = "") -> None:
        self.fail = fail
        self.strip_chars = strip_chars
        self.calls: list[tuple[bool, bool]] = []

    def encode(self, text: str, *, add_special_tokens: bool = True, truncation: bool = False):
        self.calls.append((add_special_tokens, truncation))
        if self.fail:
            raise RuntimeError("tokenizer boom")
        cleaned = "".join(ch for ch in text if ch not in self.strip_chars)
        tokens: list[int] = []
        for word in cleaned.split():
            if len(word) <= 5:
                tokens.append(1)
            else:
                tokens.extend([2] * ((len(word) + 4) // 5))
        if add_special_tokens:
            return [101, *tokens, 102]
        return tokens


def test_minilm_tokenizer_separates_content_and_special_tokens():
    fake = FakeWordPieceTokenizer()
    tok = MiniLMTokenizer(fake)

    assert tok.count_tokens("hello world") == 2
    assert tok.count_total_tokens("hello world") == 2 + SPECIAL_TOKEN_OVERHEAD
    assert fake.calls == [(False, False), (True, False)]

    assert tok.count_tokens("") == 0
    assert tok.count_total_tokens("") == SPECIAL_TOKEN_OVERHEAD


def test_minilm_tokenizer_wraps_errors_as_503_model_unavailable():
    tok = MiniLMTokenizer(FakeWordPieceTokenizer(fail=True))
    with pytest.raises(ProcessingError) as exc:
        tok.count_tokens("hello")
    assert exc.value.status_code == 503
    assert exc.value.code == "MODEL_UNAVAILABLE"
    assert exc.value.retryable is True


def test_settings_enforce_approved_token_and_embedding_limits():
    token = "x" * 40
    ok = Settings(db_password="unused", internal_service_token=token)
    assert ok.embedding_max_content_tokens == 240
    assert ok.embedding_max_seq_tokens == 256
    assert ok.embedding_dimension == 384

    for bad_kwargs in (
        {"embedding_max_content_tokens": 0},
        {"embedding_max_content_tokens": 241},
        {"embedding_max_content_tokens": 254},
        {"embedding_dimension": 768},
        {"embedding_max_seq_tokens": 128},
        {"embedding_model_name": "   "},
        {"embedding_batch_size": 0},
        {"embedding_batch_size": 129},
        {"max_concurrent_jobs": 0},
    ):
        with pytest.raises(ValidationError):
            Settings(db_password="unused", internal_service_token=token, **bad_kwargs)


def test_chunker_persists_content_tokens_and_enforces_effective_sequence_limit():
    fake = FakeWordPieceTokenizer()
    tok = MiniLMTokenizer(fake)
    chunker = DocumentChunker(
        tokenizer=tok,
        target_tokens=200,
        overlap_tokens=35,
        max_tokens=240,
        effective_sequence_limit=256,
    )
    text = " ".join(f"w{i}" for i in range(420))
    chunks = chunker.chunk(ExtractedDocument(page_count=2, segments=[ExtractedSegment(text=text, page_number=1)]))

    assert len(chunks) >= 2
    for chunk in chunks:
        assert 1 <= chunk.token_count <= 240
        assert chunk.token_count == tok.count_tokens(chunk.content)
        assert tok.count_total_tokens(chunk.content) == chunk.token_count + SPECIAL_TOKEN_OVERHEAD
        assert tok.count_total_tokens(chunk.content) <= 256


def test_chunker_rejects_text_that_tokenizes_to_zero_tokens():
    tok = MiniLMTokenizer(FakeWordPieceTokenizer(strip_chars="★"))
    chunker = DocumentChunker(tokenizer=tok, target_tokens=20, overlap_tokens=5, max_tokens=24)
    with pytest.raises(ProcessingError) as exc:
        chunker.chunk(ExtractedDocument(page_count=None, segments=[ExtractedSegment(text="★ ★ ★")]))
    assert exc.value.status_code == 422
    assert exc.value.code == "EMPTY_EXTRACTED_TEXT"


def test_chunker_fails_closed_when_total_tokens_exceed_effective_sequence_limit():
    class InflatedSpecialTokenizer:
        def count_tokens(self, text: str) -> int:
            return len(text.split())

        def count_total_tokens(self, text: str) -> int:
            return len(text.split()) + 20

    chunker = DocumentChunker(
        tokenizer=InflatedSpecialTokenizer(),
        target_tokens=10,
        overlap_tokens=0,
        max_tokens=10,
        effective_sequence_limit=25,
    )
    with pytest.raises(ProcessingError) as exc:
        chunker.chunk(ExtractedDocument(page_count=None, segments=[ExtractedSegment(text="a b c d e f g")]))
    assert exc.value.status_code == 422
    assert exc.value.code == "EXTRACTION_LIMIT_EXCEEDED"

