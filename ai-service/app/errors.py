import threading
import time

from fastapi.responses import JSONResponse


class RequestAbortedError(Exception):
    """Raised when the client disconnects before processing finishes (internal log status: 499)."""


def check_abort(
    cancel_event: threading.Event | None,
    deadline: float | None,
    *,
    stage: str = "processing",
) -> None:
    """Cooperative cancellation and deadline check invoked across worker-thread boundaries."""
    if cancel_event is not None and cancel_event.is_set():
        raise RequestAbortedError(f"Request cancelled during {stage}.")
    if deadline is not None and time.monotonic() >= deadline:
        raise ProcessingError(
            status_code=504,
            title="Processing timeout",
            code="PROCESSING_TIMEOUT",
            detail="Document processing exceeded the allowed time limit.",
            retryable=True,
        )


class ProcessingError(Exception):
    """Structured domain error mapped directly to RFC 9457 application/problem+json."""

    def __init__(
        self,
        *,
        status_code: int,
        title: str,
        code: str,
        detail: str,
        retryable: bool = False,
    ) -> None:
        super().__init__(detail)
        self.status_code = status_code
        self.title = title
        self.code = code
        self.detail = detail
        self.retryable = retryable

    def to_problem_dict(self) -> dict[str, object]:
        return {
            "title": self.title,
            "status": self.status_code,
            "code": self.code,
            "detail": self.detail,
            "retryable": self.retryable,
        }

    def to_response(self) -> JSONResponse:
        return JSONResponse(
            content=self.to_problem_dict(),
            status_code=self.status_code,
            media_type="application/problem+json",
        )


def problem_response(
    *,
    status_code: int,
    title: str,
    code: str,
    detail: str,
    retryable: bool = False,
) -> JSONResponse:
    return JSONResponse(
        content={
            "title": title,
            "status": status_code,
            "code": code,
            "detail": detail,
            "retryable": retryable,
        },
        status_code=status_code,
        media_type="application/problem+json",
    )

