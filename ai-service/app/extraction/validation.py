import codecs
import stat
import xml.etree.ElementTree as ET
import zipfile
import zlib
from pathlib import Path

from app.errors import ProcessingError
from app.extraction.limits import (
    DOCX_CONTENT_TYPES_MAX_BYTES,
    DOCX_MAIN_CONTENT_TYPE,
    DOCX_MAX_COMPRESSION_RATIO,
    DOCX_MAX_ENTRIES,
    DOCX_MAX_ENTRY_BYTES,
    DOCX_MAX_TOTAL_BYTES,
    DOCX_RATIO_MIN_BYTES,
    MEDIA_DOCX,
    MEDIA_PDF,
    MEDIA_TXT,
    STREAM_CHUNK_BYTES,
)

_REQUIRED_DOCX_ENTRIES = frozenset({"[Content_Types].xml", "_rels/.rels", "word/document.xml"})
_CONTENT_TYPES_NS = "{http://schemas.openxmlformats.org/package/2006/content-types}"


def _is_disallowed_entry_control(ch: str) -> bool:
    code = ord(ch)
    return code <= 0x1F or (0x7F <= code <= 0x9F)


def _validate_zip_entry_name(name: str) -> None:
    if not name or name.startswith("/") or name.startswith("\\"):
        raise ProcessingError(
            status_code=422,
            title="Corrupt document",
            code="CORRUPT_DOCUMENT",
            detail="DOCX archive contains an unsafe entry path.",
            retryable=False,
        )
    if "\\" in name or (len(name) >= 2 and name[1] == ":" and name[0].isalpha()):
        raise ProcessingError(
            status_code=422,
            title="Corrupt document",
            code="CORRUPT_DOCUMENT",
            detail="DOCX archive contains an unsafe entry path.",
            retryable=False,
        )
    if any(_is_disallowed_entry_control(ch) for ch in name):
        raise ProcessingError(
            status_code=422,
            title="Corrupt document",
            code="CORRUPT_DOCUMENT",
            detail="DOCX archive contains an invalid entry name.",
            retryable=False,
        )
    for part in name.rstrip("/").split("/"):
        if part in (".", ".."):
            raise ProcessingError(
                status_code=422,
                title="Corrupt document",
                code="CORRUPT_DOCUMENT",
                detail="DOCX archive contains a path traversal entry.",
                retryable=False,
            )


def _read_bounded_entry(
    zf: zipfile.ZipFile,
    info: zipfile.ZipInfo,
    *,
    per_entry_limit: int,
    remaining_total: int,
    capture_bytes: bool = False,
) -> tuple[int, bytes]:
    """
    Streams actual decompressed bytes from a single ZIP entry without trusting ZipInfo metadata.
    Never calls testzip() or unrestricted read().
    """
    actual_bytes = 0
    captured = bytearray() if capture_bytes else None

    try:
        with zf.open(info, "r") as stream:
            while True:
                chunk = stream.read(STREAM_CHUNK_BYTES)
                if not chunk:
                    break
                actual_bytes += len(chunk)
                if actual_bytes > per_entry_limit:
                    raise ProcessingError(
                        status_code=422,
                        title="Extraction limit exceeded",
                        code="EXTRACTION_LIMIT_EXCEEDED",
                        detail="DOCX entry exceeds the maximum allowed uncompressed size.",
                        retryable=False,
                    )
                if actual_bytes > remaining_total:
                    raise ProcessingError(
                        status_code=422,
                        title="Extraction limit exceeded",
                        code="EXTRACTION_LIMIT_EXCEEDED",
                        detail="DOCX archive exceeds the maximum allowed total uncompressed size.",
                        retryable=False,
                    )
                if actual_bytes > DOCX_RATIO_MIN_BYTES:
                    if info.compress_size <= 0 or (actual_bytes / info.compress_size) > DOCX_MAX_COMPRESSION_RATIO:
                        raise ProcessingError(
                            status_code=422,
                            title="Extraction limit exceeded",
                            code="EXTRACTION_LIMIT_EXCEEDED",
                            detail="DOCX archive exceeds the maximum allowed compression ratio.",
                            retryable=False,
                        )
                if captured is not None:
                    captured.extend(chunk)
    except ProcessingError:
        raise
    except RuntimeError as exc:
        if "encrypted" in str(exc).lower() or "password" in str(exc).lower():
            raise ProcessingError(
                status_code=422,
                title="Encrypted document",
                code="ENCRYPTED_DOCUMENT",
                detail="Password-protected DOCX documents are not supported.",
                retryable=False,
            ) from exc
        raise ProcessingError(
            status_code=422,
            title="Corrupt document",
            code="CORRUPT_DOCUMENT",
            detail="DOCX archive could not be decompressed safely.",
            retryable=False,
        ) from exc
    except (zipfile.BadZipFile, zipfile.LargeZipFile, zlib.error, EOFError, OSError) as exc:
        raise ProcessingError(
            status_code=422,
            title="Corrupt document",
            code="CORRUPT_DOCUMENT",
            detail="DOCX archive is malformed or corrupted.",
            retryable=False,
        ) from exc

    return actual_bytes, bytes(captured) if captured is not None else b""


def _verify_docx_content_types(raw_xml: bytes) -> None:
    try:
        decoded = raw_xml.decode("utf-8-sig")
    except UnicodeDecodeError as exc:
        raise ProcessingError(
            status_code=422,
            title="Corrupt document",
            code="CORRUPT_DOCUMENT",
            detail="DOCX content types metadata is not valid UTF-8.",
            retryable=False,
        ) from exc

    upper = decoded.upper()
    if "<!DOCTYPE" in upper or "<!ENTITY" in upper:
        raise ProcessingError(
            status_code=422,
            title="Corrupt document",
            code="CORRUPT_DOCUMENT",
            detail="DOCX metadata contains disallowed XML declarations.",
            retryable=False,
        )

    try:
        root = ET.fromstring(decoded)
    except ET.ParseError as exc:
        raise ProcessingError(
            status_code=422,
            title="Corrupt document",
            code="CORRUPT_DOCUMENT",
            detail="DOCX content types XML is malformed.",
            retryable=False,
        ) from exc

    found_main = False
    for elem in root.iter():
        if elem.tag in (f"{_CONTENT_TYPES_NS}Override", "Override"):
            part_name = elem.attrib.get("PartName", "")
            content_type = elem.attrib.get("ContentType", "")
            if part_name == "/word/document.xml" and content_type == DOCX_MAIN_CONTENT_TYPE:
                found_main = True
                break
        if elem.tag in (f"{_CONTENT_TYPES_NS}Default", "Default"):
            if elem.attrib.get("ContentType", "") == DOCX_MAIN_CONTENT_TYPE:
                found_main = True
                break

    if not found_main:
        raise ProcessingError(
            status_code=415,
            title="Unsupported media type",
            code="UNSUPPORTED_MEDIA_TYPE",
            detail="File is not a valid WordprocessingML DOCX document.",
            retryable=False,
        )


def validate_pdf_signature(file_path: Path) -> None:
    with file_path.open("rb") as fh:
        header = fh.read(1024)
    if b"%PDF-" not in header:
        raise ProcessingError(
            status_code=415,
            title="Unsupported media type",
            code="UNSUPPORTED_MEDIA_TYPE",
            detail="File content is not a valid PDF document.",
            retryable=False,
        )


def validate_docx_archive(file_path: Path) -> None:
    """
    Validates DOCX ZIP structure, path safety, actual streamed decompression limits,
    required WordprocessingML entries, and [Content_Types].xml before passing to python-docx.
    """
    try:
        with zipfile.ZipFile(file_path, "r") as zf:
            seen_names: set[str] = set()
            total_decompressed = 0
            content_types_bytes: bytes | None = None
            entry_count = 0

            for info in zf.infolist():
                entry_count += 1
                if entry_count > DOCX_MAX_ENTRIES:
                    raise ProcessingError(
                        status_code=422,
                        title="Extraction limit exceeded",
                        code="EXTRACTION_LIMIT_EXCEEDED",
                        detail="DOCX archive exceeds the maximum allowed entry count.",
                        retryable=False,
                    )

                _validate_zip_entry_name(info.filename)

                mode = (info.external_attr >> 16) & 0o170000
                if mode == stat.S_IFLNK:
                    raise ProcessingError(
                        status_code=422,
                        title="Corrupt document",
                        code="CORRUPT_DOCUMENT",
                        detail="DOCX archive must not contain symbolic links.",
                        retryable=False,
                    )

                if info.filename in seen_names:
                    raise ProcessingError(
                        status_code=422,
                        title="Corrupt document",
                        code="CORRUPT_DOCUMENT",
                        detail="DOCX archive contains duplicate entry names.",
                        retryable=False,
                    )
                seen_names.add(info.filename)

                if info.is_dir():
                    continue

                if info.flag_bits & 0x1:
                    raise ProcessingError(
                        status_code=422,
                        title="Encrypted document",
                        code="ENCRYPTED_DOCUMENT",
                        detail="Password-protected DOCX documents are not supported.",
                        retryable=False,
                    )

                remaining_total = DOCX_MAX_TOTAL_BYTES - total_decompressed
                is_content_types = info.filename == "[Content_Types].xml"
                per_entry_limit = (
                    DOCX_CONTENT_TYPES_MAX_BYTES if is_content_types else DOCX_MAX_ENTRY_BYTES
                )

                read_len, captured = _read_bounded_entry(
                    zf,
                    info,
                    per_entry_limit=per_entry_limit,
                    remaining_total=remaining_total,
                    capture_bytes=is_content_types,
                )
                total_decompressed += read_len
                if is_content_types:
                    content_types_bytes = captured
    except ProcessingError:
        raise
    except (zipfile.BadZipFile, zipfile.LargeZipFile, zlib.error, EOFError, OSError) as exc:
        raise ProcessingError(
            status_code=422,
            title="Corrupt document",
            code="CORRUPT_DOCUMENT",
            detail="File is not a valid DOCX archive.",
            retryable=False,
        ) from exc

    if not _REQUIRED_DOCX_ENTRIES.issubset(seen_names) or content_types_bytes is None:
        raise ProcessingError(
            status_code=415,
            title="Unsupported media type",
            code="UNSUPPORTED_MEDIA_TYPE",
            detail="File is not a valid WordprocessingML DOCX document.",
            retryable=False,
        )

    _verify_docx_content_types(content_types_bytes)


def validate_txt_encoding(file_path: Path) -> None:
    """Streams strict UTF-8 decoding and rejects NUL/binary bytes (allows valid UTF-8 starting with 'MZ')."""
    decoder = codecs.getincrementaldecoder("utf-8")(errors="strict")
    try:
        with file_path.open("rb") as fh:
            while True:
                chunk = fh.read(STREAM_CHUNK_BYTES)
                if not chunk:
                    break
                if b"\x00" in chunk:
                    raise ProcessingError(
                        status_code=415,
                        title="Unsupported media type",
                        code="UNSUPPORTED_MEDIA_TYPE",
                        detail="File contains binary data and is not a valid plain text document.",
                        retryable=False,
                    )
                decoded = decoder.decode(chunk, final=False)
                for ch in decoded:
                    code = ord(ch)
                    if ch not in ("\n", "\r", "\t") and (code <= 0x1F or (0x7F <= code <= 0x9F)):
                        raise ProcessingError(
                            status_code=415,
                            title="Unsupported media type",
                            code="UNSUPPORTED_MEDIA_TYPE",
                            detail="File contains binary control bytes and is not valid plain text.",
                            retryable=False,
                        )
            decoder.decode(b"", final=True)
    except ProcessingError:
        raise
    except UnicodeDecodeError as exc:
        raise ProcessingError(
            status_code=422,
            title="Invalid encoding",
            code="INVALID_ENCODING",
            detail="Text file must be valid UTF-8.",
            retryable=False,
        ) from exc


def validate_document_signature(file_path: Path, media_type: str) -> None:
    if media_type == MEDIA_PDF:
        validate_pdf_signature(file_path)
    elif media_type == MEDIA_DOCX:
        validate_docx_archive(file_path)
    elif media_type == MEDIA_TXT:
        validate_txt_encoding(file_path)
    else:
        raise ProcessingError(
            status_code=415,
            title="Unsupported media type",
            code="UNSUPPORTED_MEDIA_TYPE",
            detail="Only PDF, DOCX, and TXT files are supported.",
            retryable=False,
        )

