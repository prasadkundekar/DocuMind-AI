import hashlib
import hmac
import logging
import os
import re
import tempfile
import uuid
from contextlib import asynccontextmanager
from dataclasses import dataclass
from pathlib import Path
from typing import AsyncIterator

import anyio
from fastapi import Request, UploadFile
from starlette.requests import ClientDisconnect

from app.errors import ProcessingError, RequestAbortedError
from app.extraction.limits import MAX_FILE_BYTES, STREAM_CHUNK_BYTES, SUPPORTED_MEDIA_TYPES

logger = logging.getLogger("documind.ai.intake")

_SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
_MAX_FILENAME_CODE_POINTS = 255


@dataclass(frozen=True, slots=True)
class ProcessMetadata:
    document_id: uuid.UUID
    owner_id: uuid.UUID
    filename: str
    media_type: str
    sha256: str
    fencing_token: int
    lease_token: uuid.UUID


def _parse_uuid(raw: str, field_name: str) -> uuid.UUID:
    try:
        return uuid.UUID(raw.strip())
    except (ValueError, AttributeError) as exc:
        raise ProcessingError(
            status_code=400,
            title="Invalid request",
            code="INVALID_REQUEST",
            detail=f"Invalid {field_name}.",
            retryable=False,
        ) from exc


def validate_metadata(
    *,
    document_id: str,
    owner_id: str,
    filename: str,
    media_type: str,
    sha256: str,
    fencing_token: int,
    lease_token: str,
) -> ProcessMetadata:
    parsed_doc_id = _parse_uuid(document_id, "document_id")
    parsed_owner_id = _parse_uuid(owner_id, "owner_id")
    parsed_lease = _parse_uuid(lease_token, "lease_token")

    cleaned_name = filename.strip()
    if not cleaned_name or len(cleaned_name) > _MAX_FILENAME_CODE_POINTS:
        raise ProcessingError(
            status_code=400,
            title="Invalid request",
            code="INVALID_REQUEST",
            detail="Invalid filename length.",
            retryable=False,
        )
    if any(ch in cleaned_name for ch in ("/", "\\", "\x00")):
        raise ProcessingError(
            status_code=400,
            title="Invalid request",
            code="INVALID_REQUEST",
            detail="Filename contains disallowed characters.",
            retryable=False,
        )

    cleaned_media = media_type.strip().lower()
    if cleaned_media not in SUPPORTED_MEDIA_TYPES:
        raise ProcessingError(
            status_code=415,
            title="Unsupported media type",
            code="UNSUPPORTED_MEDIA_TYPE",
            detail="Only PDF, DOCX, and TXT files are supported.",
            retryable=False,
        )

    cleaned_sha = sha256.strip().lower()
    if not _SHA256_RE.fullmatch(cleaned_sha):
        raise ProcessingError(
            status_code=400,
            title="Invalid request",
            code="INVALID_REQUEST",
            detail="Invalid sha256 digest format.",
            retryable=False,
        )

    if fencing_token < 1:
        raise ProcessingError(
            status_code=400,
            title="Invalid request",
            code="INVALID_REQUEST",
            detail="fencing_token must be positive.",
            retryable=False,
        )

    return ProcessMetadata(
        document_id=parsed_doc_id,
        owner_id=parsed_owner_id,
        filename=cleaned_name,
        media_type=cleaned_media,
        sha256=cleaned_sha,
        fencing_token=fencing_token,
        lease_token=parsed_lease,
    )


def _unlink_quietly(path: Path) -> None:
    try:
        os.unlink(path)
    except FileNotFoundError:
        pass
    except OSError:
        logger.warning("failed to remove temporary upload file", exc_info=True)


@asynccontextmanager
async def stage_upload_file(
    request: Request,
    upload: UploadFile,
    *,
    expected_sha256: str,
    max_file_bytes: int = MAX_FILE_BYTES,
) -> AsyncIterator[Path]:
    """
    Streams an UploadFile in 64 KiB chunks into a dedicated temporary file while enforcing
    max_file_bytes (25 MiB) and verifying incremental SHA-256 via constant-time comparison.
    Unconditionally deletes the temporary file on exit (success, error, or disconnect).
    """
    fd, raw_path = tempfile.mkstemp(prefix="documind-intake-", suffix=".part")
    temp_path = Path(raw_path)
    digest = hashlib.sha256()
    total_bytes = 0

    try:
        with os.fdopen(fd, "wb") as out:
            while True:
                if await request.is_disconnected():
                    raise RequestAbortedError("Upload cancelled before completion.")
                try:
                    chunk = await upload.read(STREAM_CHUNK_BYTES)
                except ClientDisconnect as exc:
                    raise RequestAbortedError("Upload cancelled before completion.") from exc

                if not chunk:
                    break
                total_bytes += len(chunk)
                if total_bytes > max_file_bytes:
                    raise ProcessingError(
                        status_code=413,
                        title="File too large",
                        code="DOCUMENT_TOO_LARGE",
                        detail="File exceeds the maximum allowed size of 25 MiB.",
                        retryable=False,
                    )
                digest.update(chunk)
                out.write(chunk)

        if total_bytes == 0:
            raise ProcessingError(
                status_code=400,
                title="Invalid request",
                code="INVALID_REQUEST",
                detail="Uploaded file must not be empty.",
                retryable=False,
            )

        actual_sha256 = digest.hexdigest()
        if not hmac.compare_digest(actual_sha256, expected_sha256):
            raise ProcessingError(
                status_code=422,
                title="Checksum mismatch",
                code="CHECKSUM_MISMATCH",
                detail="Uploaded file checksum does not match declared sha256.",
                retryable=False,
            )

        yield temp_path
    finally:
        try:
            with anyio.CancelScope(shield=True):
                await upload.close()
        finally:
            _unlink_quietly(temp_path)

