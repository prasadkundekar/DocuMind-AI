import hashlib

import pytest

from app.chunking.chunker import DocumentChunker
from app.errors import ProcessingError
from app.extraction.models import ExtractedDocument, ExtractedSegment


class WordTokenizer:
    def count_tokens(self, text: str) -> int:
        return len(text.split())


def test_chunker_respects_hard_cap_overlap_bounds_and_page_spans():
    tok = WordTokenizer()
    chunker = DocumentChunker(tokenizer=tok, target_tokens=20, overlap_tokens=6, max_tokens=24)

    segments = [
        ExtractedSegment(text=" ".join(f"p1w{i}" for i in range(15)) + ".", page_number=1),
        ExtractedSegment(text=" ".join(f"p2w{i}" for i in range(25)) + ".", page_number=2),
        ExtractedSegment(text=" ".join(f"p3w{i}" for i in range(15)) + ".", page_number=3),
    ]
    chunks = chunker.chunk(ExtractedDocument(page_count=3, segments=segments))

    assert len(chunks) >= 2
    for idx, chunk in enumerate(chunks):
        assert chunk.chunk_index == idx
        assert 1 <= chunk.token_count <= 24
        assert chunk.char_count == len(chunk.content)
        assert chunk.content_hash == hashlib.sha256(chunk.content.encode("utf-8")).hexdigest()
        assert chunk.page_start is not None and chunk.page_end is not None
        assert 1 <= chunk.page_start <= chunk.page_end <= 3

    # Verify overlap bound [0, overlap_tokens] and forward progress between consecutive chunks.
    for prev, curr in zip(chunks, chunks[1:]):
        assert curr.content != prev.content
        prev_words = prev.content.split()
        curr_words = curr.content.split()
        overlap = 0
        max_possible = min(len(prev_words), len(curr_words))
        for k in range(max_possible, 0, -1):
            if prev_words[-k:] == curr_words[:k]:
                overlap = k
                break
        assert 0 <= overlap <= 6


def test_chunker_does_not_duplicate_oversized_atomic_unit_and_resets_on_section_change():
    tok = WordTokenizer()
    chunker = DocumentChunker(tokenizer=tok, target_tokens=20, overlap_tokens=5, max_tokens=25)

    # First paragraph is a single 15-token sentence (> overlap_tokens=5) -> must NOT duplicate into next chunk.
    seg1 = ExtractedSegment(text=" ".join(f"s{i}" for i in range(15)), page_number=None, section="Intro")
    seg2 = ExtractedSegment(text=" ".join(f"t{i}" for i in range(12)), page_number=None, section="Intro")
    seg3 = ExtractedSegment(text=" ".join(f"u{i}" for i in range(10)), page_number=None, section="Appendix")

    chunks = chunker.chunk(ExtractedDocument(page_count=None, segments=[seg1, seg2, seg3]))

    assert len(chunks) == 3
    assert chunks[0].page_start is None and chunks[0].page_end is None
    assert chunks[0].section == "Intro"
    assert "s0" not in chunks[1].content
    assert chunks[1].section == "Intro"
    assert chunks[2].section == "Appendix"
    assert "t0" not in chunks[2].content


def test_chunker_handles_unbroken_token_and_enforces_max_chunks():
    chunker = DocumentChunker(target_tokens=200, overlap_tokens=35, max_tokens=240)
    huge_word = "A" * 3000
    chunks = chunker.chunk(
        ExtractedDocument(page_count=None, segments=[ExtractedSegment(text=huge_word)])
    )
    assert len(chunks) > 1
    assert all(1 <= c.token_count <= 240 for c in chunks)

    tiny_cap = DocumentChunker(tokenizer=WordTokenizer(), target_tokens=2, overlap_tokens=0, max_tokens=2, max_chunks=2)
    with pytest.raises(ProcessingError) as exc:
        tiny_cap.chunk(
            ExtractedDocument(page_count=None, segments=[ExtractedSegment(text="one two three four five six")])
        )
    assert exc.value.code == "EXTRACTION_LIMIT_EXCEEDED"

