import hashlib
import re
from dataclasses import dataclass

from app.chunking.models import ChunkRecord
from app.chunking.tokenizer import ConservativeWordPieceEstimator, Tokenizer
from app.errors import ProcessingError
from app.extraction.limits import MAX_CHUNKS_PER_DOCUMENT
from app.extraction.models import ExtractedDocument

_SENTENCE_SPLIT_RE = re.compile(r"(?<=[.!?])\s+|\n+")
_WORD_SPLIT_RE = re.compile(r"\S+")


@dataclass(frozen=True, slots=True)
class _AtomicUnit:
    text: str
    page_number: int | None
    section: str | None
    separator_before: str = " "


class DocumentChunker:
    """
    Page- and structure-aware chunker.
    Contract:
      - target_tokens: 200 (soft packing target)
      - overlap_tokens: 35 (target/max overlap; actual overlap is in [0, overlap_tokens])
      - max_tokens: 240 (hard ceiling; below all-MiniLM-L6-v2's 256-token limit)
      - Always guarantees forward progress and never duplicates oversized atomic units (> overlap_tokens).
    """

    def __init__(
        self,
        *,
        tokenizer: Tokenizer | None = None,
        target_tokens: int = 200,
        overlap_tokens: int = 35,
        max_tokens: int = 240,
        max_chunks: int = MAX_CHUNKS_PER_DOCUMENT,
        effective_sequence_limit: int | None = None,
    ) -> None:
        if target_tokens <= 0 or max_tokens <= 0 or target_tokens > max_tokens:
            raise ValueError("Invalid chunk token configuration.")
        if overlap_tokens < 0 or overlap_tokens >= target_tokens:
            raise ValueError("overlap_tokens must be in [0, target_tokens).")
        if max_chunks <= 0:
            raise ValueError("max_chunks must be positive.")
        if effective_sequence_limit is not None and effective_sequence_limit < max_tokens:
            raise ValueError("effective_sequence_limit must be at least max_tokens.")

        self.tokenizer: Tokenizer = tokenizer or ConservativeWordPieceEstimator()
        self.target_tokens = target_tokens
        self.overlap_tokens = overlap_tokens
        self.max_tokens = max_tokens
        self.max_chunks = max_chunks
        self.effective_sequence_limit = effective_sequence_limit

    def chunk(self, document: ExtractedDocument) -> list[ChunkRecord]:
        units = self._split_document(document)
        if not units:
            raise ProcessingError(
                status_code=422,
                title="No readable text",
                code="EMPTY_EXTRACTED_TEXT",
                detail="Document produced no chunkable text.",
                retryable=False,
            )

        chunks: list[ChunkRecord] = []
        current: list[_AtomicUnit] = []
        current_section: str | None = None
        count_total_fn = getattr(self.tokenizer, "count_total_tokens", None)

        def flush_current() -> list[_AtomicUnit]:
            content = self._join_units(current)
            if not content or not content.strip():
                return []
            token_count = self.tokenizer.count_tokens(content)
            if token_count <= 0:
                return []
            if token_count > self.max_tokens:
                raise ProcessingError(
                    status_code=422,
                    title="Extraction limit exceeded",
                    code="EXTRACTION_LIMIT_EXCEEDED",
                    detail="Chunk exceeded maximum allowed token limit.",
                    retryable=False,
                )
            if self.effective_sequence_limit is not None and callable(count_total_fn):
                total_tokens = count_total_fn(content)
                if total_tokens > self.effective_sequence_limit:
                    raise ProcessingError(
                        status_code=422,
                        title="Extraction limit exceeded",
                        code="EXTRACTION_LIMIT_EXCEEDED",
                        detail="Chunk exceeded effective model sequence limit.",
                        retryable=False,
                    )
            if len(chunks) >= self.max_chunks:
                raise ProcessingError(
                    status_code=422,
                    title="Extraction limit exceeded",
                    code="EXTRACTION_LIMIT_EXCEEDED",
                    detail=f"Document exceeds the maximum allowed limit of {self.max_chunks} chunks.",
                    retryable=False,
                )

            pages = [u.page_number for u in current if u.page_number is not None]
            if pages:
                page_start: int | None = min(pages)
                page_end: int | None = max(pages)
                if page_start < 1 or page_end < page_start:
                    raise ProcessingError(
                        status_code=422,
                        title="Corrupt document",
                        code="CORRUPT_DOCUMENT",
                        detail="Invalid page span detected during chunking.",
                        retryable=False,
                    )
            else:
                page_start = None
                page_end = None

            sections = [u.section for u in current if u.section is not None]
            section = sections[-1] if sections else None

            chunks.append(
                ChunkRecord(
                    chunk_index=len(chunks),
                    content=content,
                    content_hash=hashlib.sha256(content.encode("utf-8")).hexdigest(),
                    page_start=page_start,
                    page_end=page_end,
                    section=section,
                    token_count=token_count,
                    char_count=len(content),
                )
            )
            return self._compute_overlap(current)

        for unit in units:
            # Reset overlap cleanly when entering a new major section heading.
            if current and unit.section != current_section:
                flush_current()
                current = []
                current_section = unit.section

            if not current:
                current = [unit]
                current_section = unit.section
                continue

            candidate = self._join_units([*current, unit])
            candidate_tokens = self.tokenizer.count_tokens(candidate)
            current_tokens = self.tokenizer.count_tokens(self._join_units(current))

            if candidate_tokens <= self.max_tokens and (
                candidate_tokens <= self.target_tokens or current_tokens == 0
            ):
                current.append(unit)
                continue

            # Flush current chunk and seed next chunk with bounded overlap that still fits `unit`.
            overlap = flush_current()
            while overlap and self.tokenizer.count_tokens(self._join_units([*overlap, unit])) > self.max_tokens:
                overlap.pop(0)

            current = [*overlap, unit]
            current_section = unit.section

        if current:
            flush_current()

        if not chunks:
            raise ProcessingError(
                status_code=422,
                title="No readable text",
                code="EMPTY_EXTRACTED_TEXT",
                detail="Document produced no tokenizable text chunks.",
                retryable=False,
            )

        return chunks

    def _compute_overlap(self, flushed: list[_AtomicUnit]) -> list[_AtomicUnit]:
        if self.overlap_tokens == 0 or len(flushed) <= 1:
            return []

        selected: list[_AtomicUnit] = []
        # Always exclude flushed[0] so the next chunk is guaranteed forward progress.
        for candidate in reversed(flushed[1:]):
            unit_tokens = self.tokenizer.count_tokens(candidate.text)
            # Never duplicate oversized atomic units.
            if unit_tokens > self.overlap_tokens:
                break
            proposed = [candidate, *selected]
            if self.tokenizer.count_tokens(self._join_units(proposed)) > self.overlap_tokens:
                break
            selected = proposed
        return selected

    def _split_document(self, document: ExtractedDocument) -> list[_AtomicUnit]:
        units: list[_AtomicUnit] = []
        for segment in document.segments:
            paragraphs = [p.strip() for p in segment.text.split("\n\n") if p.strip()]
            for p_idx, paragraph in enumerate(paragraphs):
                para_sep = "\n\n" if p_idx > 0 else "\n\n"
                if self.tokenizer.count_tokens(paragraph) <= self.max_tokens:
                    units.append(
                        _AtomicUnit(
                            text=paragraph,
                            page_number=segment.page_number,
                            section=segment.section,
                            separator_before=para_sep,
                        )
                    )
                    continue

                sentences = [s.strip() for s in _SENTENCE_SPLIT_RE.split(paragraph) if s.strip()]
                for s_idx, sentence in enumerate(sentences):
                    sep = para_sep if s_idx == 0 else " "
                    if self.tokenizer.count_tokens(sentence) <= self.max_tokens:
                        units.append(
                            _AtomicUnit(
                                text=sentence,
                                page_number=segment.page_number,
                                section=segment.section,
                                separator_before=sep,
                            )
                        )
                        continue

                    words = _WORD_SPLIT_RE.findall(sentence)
                    for w_idx, word in enumerate(words):
                        w_sep = sep if w_idx == 0 else " "
                        if self.tokenizer.count_tokens(word) <= self.max_tokens:
                            units.append(
                                _AtomicUnit(
                                    text=word,
                                    page_number=segment.page_number,
                                    section=segment.section,
                                    separator_before=w_sep,
                                )
                            )
                        else:
                            for piece in self._hard_split_token(word):
                                units.append(
                                    _AtomicUnit(
                                        text=piece,
                                        page_number=segment.page_number,
                                        section=segment.section,
                                        separator_before=" ",
                                    )
                                )
        return units

    def _hard_split_token(self, token: str) -> list[str]:
        pieces: list[str] = []
        start = 0
        length = len(token)
        while start < length:
            lo = start + 1
            hi = length
            best = start + 1
            while lo <= hi:
                mid = (lo + hi) // 2
                if self.tokenizer.count_tokens(token[start:mid]) <= self.max_tokens:
                    best = mid
                    lo = mid + 1
                else:
                    hi = mid - 1
            pieces.append(token[start:best])
            start = best
        return pieces

    @staticmethod
    def _join_units(units: list[_AtomicUnit]) -> str:
        if not units:
            return ""
        parts = [units[0].text]
        for unit in units[1:]:
            parts.append(unit.separator_before)
            parts.append(unit.text)
        return "".join(parts)

