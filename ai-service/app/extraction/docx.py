from pathlib import Path
from typing import Iterator

from docx import Document
from docx.document import Document as DocumentObject
from docx.oxml.table import CT_Tbl
from docx.oxml.text.paragraph import CT_P
from docx.table import Table
from docx.text.paragraph import Paragraph

from app.errors import ProcessingError
from app.extraction.limits import MAX_EXTRACTED_CHARS, MEDIA_DOCX
from app.extraction.models import ExtractedDocument, ExtractedSegment
from app.extraction.normalize import normalize_text
from app.extraction.validation import validate_docx_archive


def _iter_block_items(doc: DocumentObject) -> Iterator[Paragraph | Table]:
    body = doc.element.body
    for child in body.iterchildren():
        if isinstance(child, CT_P):
            yield Paragraph(child, doc)
        elif isinstance(child, CT_Tbl):
            yield Table(child, doc)


def _is_heading_style(paragraph: Paragraph) -> bool:
    style_name = (paragraph.style.name if paragraph.style is not None else "") or ""
    lowered = style_name.strip().lower()
    return lowered.startswith("heading") or lowered == "title"


class DocxExtractor:
    media_type = MEDIA_DOCX

    def __init__(self, *, max_chars: int = MAX_EXTRACTED_CHARS) -> None:
        self.max_chars = max_chars

    def extract(self, file_path: Path) -> ExtractedDocument:
        # Strict bounded decompression + WordprocessingML content-type validation BEFORE python-docx.
        validate_docx_archive(file_path)

        try:
            doc = Document(str(file_path))
        except Exception as exc:
            raise ProcessingError(
                status_code=422,
                title="Corrupt document",
                code="CORRUPT_DOCUMENT",
                detail="DOCX file could not be parsed.",
                retryable=False,
            ) from exc

        segments: list[ExtractedSegment] = []
        current_section: str | None = None
        total_chars = 0

        for block in _iter_block_items(doc):
            if isinstance(block, Paragraph):
                cleaned = normalize_text(block.text)
                if not cleaned:
                    continue
                if _is_heading_style(block):
                    current_section = cleaned[:200]
                text = cleaned
            else:
                rows: list[str] = []
                for row in block.rows:
                    cells = [normalize_text(cell.text) for cell in row.cells]
                    line = " | ".join(cell for cell in cells if cell)
                    if line:
                        rows.append(line)
                text = normalize_text("\n".join(rows))
                if not text:
                    continue

            total_chars += len(text)
            if total_chars > self.max_chars:
                raise ProcessingError(
                    status_code=422,
                    title="Extraction limit exceeded",
                    code="EXTRACTION_LIMIT_EXCEEDED",
                    detail=f"Extracted text exceeds the maximum allowed limit of {self.max_chars} characters.",
                    retryable=False,
                )
            segments.append(
                ExtractedSegment(text=text, page_number=None, section=current_section)
            )

        if not segments:
            raise ProcessingError(
                status_code=422,
                title="No readable text",
                code="EMPTY_EXTRACTED_TEXT",
                detail="DOCX file contains no readable text.",
                retryable=False,
            )

        return ExtractedDocument(page_count=None, segments=segments)

