from pathlib import Path

from pypdf import PdfReader
from pypdf.errors import FileNotDecryptedError, PdfReadError

from app.errors import ProcessingError
from app.extraction.limits import MAX_EXTRACTED_CHARS, MAX_PDF_PAGES, MEDIA_PDF
from app.extraction.models import ExtractedDocument, ExtractedSegment
from app.extraction.normalize import normalize_text
from app.extraction.validation import validate_pdf_signature


class PdfExtractor:
    media_type = MEDIA_PDF

    def __init__(
        self,
        *,
        max_pages: int = MAX_PDF_PAGES,
        max_chars: int = MAX_EXTRACTED_CHARS,
    ) -> None:
        self.max_pages = max_pages
        self.max_chars = max_chars

    def extract(self, file_path: Path) -> ExtractedDocument:
        validate_pdf_signature(file_path)

        try:
            reader = PdfReader(str(file_path))
        except (PdfReadError, ValueError, OSError) as exc:
            raise ProcessingError(
                status_code=422,
                title="Corrupt document",
                code="CORRUPT_DOCUMENT",
                detail="PDF file is malformed or could not be parsed.",
                retryable=False,
            ) from exc

        if reader.is_encrypted:
            raise ProcessingError(
                status_code=422,
                title="Encrypted document",
                code="ENCRYPTED_DOCUMENT",
                detail="Password-protected PDF documents are not supported.",
                retryable=False,
            )

        page_count = len(reader.pages)
        if page_count == 0:
            raise ProcessingError(
                status_code=422,
                title="Corrupt document",
                code="CORRUPT_DOCUMENT",
                detail="PDF file contains no pages.",
                retryable=False,
            )
        if page_count > self.max_pages:
            raise ProcessingError(
                status_code=422,
                title="Extraction limit exceeded",
                code="EXTRACTION_LIMIT_EXCEEDED",
                detail=f"PDF exceeds the maximum allowed limit of {self.max_pages} pages.",
                retryable=False,
            )

        segments: list[ExtractedSegment] = []
        total_chars = 0

        for idx, page in enumerate(reader.pages, start=1):
            try:
                raw_text = page.extract_text() or ""
            except FileNotDecryptedError as exc:
                raise ProcessingError(
                    status_code=422,
                    title="Encrypted document",
                    code="ENCRYPTED_DOCUMENT",
                    detail="Password-protected PDF documents are not supported.",
                    retryable=False,
                ) from exc
            except (PdfReadError, ValueError, KeyError, TypeError) as exc:
                raise ProcessingError(
                    status_code=422,
                    title="Corrupt document",
                    code="CORRUPT_DOCUMENT",
                    detail="PDF content could not be extracted.",
                    retryable=False,
                ) from exc

            cleaned = normalize_text(raw_text, dehyphenate_pdf=True)
            if not cleaned:
                continue

            total_chars += len(cleaned)
            if total_chars > self.max_chars:
                raise ProcessingError(
                    status_code=422,
                    title="Extraction limit exceeded",
                    code="EXTRACTION_LIMIT_EXCEEDED",
                    detail=f"Extracted text exceeds the maximum allowed limit of {self.max_chars} characters.",
                    retryable=False,
                )
            segments.append(ExtractedSegment(text=cleaned, page_number=idx, section=None))

        if not segments:
            raise ProcessingError(
                status_code=422,
                title="No readable text",
                code="EMPTY_EXTRACTED_TEXT",
                detail="No readable text was found. Scanned or image-only PDFs are not supported yet.",
                retryable=False,
            )

        return ExtractedDocument(page_count=page_count, segments=segments)

