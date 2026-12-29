from pathlib import Path

from app.errors import ProcessingError
from app.extraction.limits import MAX_EXTRACTED_CHARS, MEDIA_TXT
from app.extraction.models import ExtractedDocument, ExtractedSegment
from app.extraction.normalize import normalize_text
from app.extraction.validation import validate_txt_encoding


class TxtExtractor:
    media_type = MEDIA_TXT

    def __init__(self, *, max_chars: int = MAX_EXTRACTED_CHARS) -> None:
        self.max_chars = max_chars

    def extract(self, file_path: Path) -> ExtractedDocument:
        validate_txt_encoding(file_path)

        try:
            raw_text = file_path.read_text(encoding="utf-8", errors="strict")
        except UnicodeDecodeError as exc:
            raise ProcessingError(
                status_code=422,
                title="Invalid encoding",
                code="INVALID_ENCODING",
                detail="Text file must be valid UTF-8.",
                retryable=False,
            ) from exc

        cleaned = normalize_text(raw_text)
        if not cleaned:
            raise ProcessingError(
                status_code=422,
                title="No readable text",
                code="EMPTY_EXTRACTED_TEXT",
                detail="Text file contains no readable text.",
                retryable=False,
            )
        if len(cleaned) > self.max_chars:
            raise ProcessingError(
                status_code=422,
                title="Extraction limit exceeded",
                code="EXTRACTION_LIMIT_EXCEEDED",
                detail=f"Extracted text exceeds the maximum allowed limit of {self.max_chars} characters.",
                retryable=False,
            )

        return ExtractedDocument(
            page_count=None,
            segments=[ExtractedSegment(text=cleaned, page_number=None, section=None)],
        )

