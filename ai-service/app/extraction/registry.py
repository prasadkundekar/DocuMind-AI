from app.errors import ProcessingError
from app.extraction.docx import DocxExtractor
from app.extraction.limits import MEDIA_DOCX, MEDIA_PDF, MEDIA_TXT
from app.extraction.models import DocumentExtractor
from app.extraction.pdf import PdfExtractor
from app.extraction.txt import TxtExtractor


def build_default_extractors() -> dict[str, DocumentExtractor]:
    return {
        MEDIA_PDF: PdfExtractor(),
        MEDIA_DOCX: DocxExtractor(),
        MEDIA_TXT: TxtExtractor(),
    }


def get_extractor(
    media_type: str,
    extractors: dict[str, DocumentExtractor] | None = None,
) -> DocumentExtractor:
    registry = extractors if extractors is not None else build_default_extractors()
    extractor = registry.get(media_type)
    if extractor is None:
        raise ProcessingError(
            status_code=415,
            title="Unsupported media type",
            code="UNSUPPORTED_MEDIA_TYPE",
            detail="Only PDF, DOCX, and TXT files are supported.",
            retryable=False,
        )
    return extractor

