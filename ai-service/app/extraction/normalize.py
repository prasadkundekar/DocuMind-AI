import re
import unicodedata

_PDF_HYPHEN_RE = re.compile(r"(?<=[A-Za-z])-\n(?=[A-Za-z])")
_HORIZONTAL_WS_RE = re.compile(r"[ \t]+")
_TRAILING_WS_RE = re.compile(r"[ \t]+\n")
_LEADING_WS_RE = re.compile(r"\n[ \t]+")
_MULTI_NEWLINE_RE = re.compile(r"\n{3,}")


def _is_disallowed_control(ch: str) -> bool:
    code = ord(ch)
    if ch in ("\n", "\t"):
        return False
    return code <= 0x1F or (0x7F <= code <= 0x9F)


def normalize_text(text: str, *, dehyphenate_pdf: bool = False) -> str:
    """
    Unicode NFC normalization, line-ending standardization, ISO control removal
    (preserving newlines and tabs), optional conservative PDF line-break de-hyphenation,
    and whitespace collapsing.
    """
    if not text:
        return ""

    normalized = unicodedata.normalize("NFC", text)
    normalized = normalized.replace("\r\n", "\n").replace("\r", "\n")

    if any(_is_disallowed_control(ch) for ch in normalized):
        normalized = "".join(ch for ch in normalized if not _is_disallowed_control(ch))

    if dehyphenate_pdf:
        normalized = _PDF_HYPHEN_RE.sub("", normalized)

    normalized = _HORIZONTAL_WS_RE.sub(" ", normalized)
    normalized = _TRAILING_WS_RE.sub("\n", normalized)
    normalized = _LEADING_WS_RE.sub("\n", normalized)
    normalized = _MULTI_NEWLINE_RE.sub("\n\n", normalized)
    return normalized.strip()

