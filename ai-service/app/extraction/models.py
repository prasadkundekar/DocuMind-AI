from dataclasses import dataclass
from pathlib import Path
from typing import Protocol


@dataclass(frozen=True, slots=True)
class ExtractedSegment:
    text: str
    page_number: int | None = None
    section: str | None = None


@dataclass(frozen=True, slots=True)
class ExtractedDocument:
    page_count: int | None
    segments: list[ExtractedSegment]


class DocumentExtractor(Protocol):
    media_type: str

    def extract(self, file_path: Path) -> ExtractedDocument: ...

