from dataclasses import dataclass


@dataclass(frozen=True, slots=True)
class ChunkRecord:
    chunk_index: int
    content: str
    content_hash: str
    page_start: int | None
    page_end: int | None
    section: str | None
    token_count: int
    char_count: int

