import logging
import re
import uuid

from starlette.types import ASGIApp, Message, Receive, Scope, Send

from app.errors import RequestAbortedError, problem_response
from app.extraction.limits import MAX_REQUEST_BYTES
from app.logging_config import request_id_var

logger = logging.getLogger("documind.ai")
_SAFE_ID = re.compile(r"[A-Za-z0-9-]{1,64}")


class _RequestBodyTooLargeError(Exception):
    """Internal control-flow signal raised by the ASGI streaming byte counter."""


class RequestContextMiddleware:
    """
    Outermost pure ASGI middleware: assigns/echoes X-Request-ID, manages logging ContextVar,
    and converts unhandled exceptions into generic problem+json responses on EVERY route
    (including 401 and 413 short-circuits from inner middlewares).
    """

    def __init__(self, app: ASGIApp) -> None:
        self.app = app

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return

        incoming = ""
        for name, value in scope.get("headers", ()):
            if name.lower() == b"x-request-id":
                incoming = value.decode("latin-1")
                break

        request_id = incoming if _SAFE_ID.fullmatch(incoming) else str(uuid.uuid4())
        token = request_id_var.set(request_id)
        response_started = False

        async def send_with_request_id(message: Message) -> None:
            nonlocal response_started
            if message["type"] == "http.response.start":
                response_started = True
                headers = [
                    (k, v) for (k, v) in message.get("headers", []) if k.lower() != b"x-request-id"
                ]
                headers.append((b"x-request-id", request_id.encode("ascii")))
                message = {**message, "headers": headers}
            await send(message)

        try:
            await self.app(scope, receive, send_with_request_id)
        except RequestAbortedError:
            logger.info("client disconnected; processing aborted (status=499)")
        except Exception:
            logger.exception("unhandled error")
            if not response_started:
                response = problem_response(
                    status_code=500,
                    title="Internal server error",
                    code="INTERNAL_ERROR",
                    detail="An unexpected error occurred.",
                    retryable=True,
                )
                await response(scope, receive, send_with_request_id)
        finally:
            request_id_var.reset(token)


class MaxRequestBodySizeMiddleware:
    """
    Pure ASGI middleware enforcing MAX_REQUEST_BYTES (26 MiB) on /internal/* requests
    both via Content-Length fast-path and streaming receive() byte counting (for chunked
    encoding or missing/spoofed Content-Length headers).
    """

    def __init__(self, app: ASGIApp, max_bytes: int = MAX_REQUEST_BYTES) -> None:
        self.app = app
        self.max_bytes = max_bytes

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return

        path = scope.get("path", "")
        if not path.startswith("/internal/"):
            await self.app(scope, receive, send)
            return

        for name, value in scope.get("headers", ()):
            if name.lower() == b"content-length":
                try:
                    declared = int(value.decode("ascii").strip())
                except ValueError:
                    response = problem_response(
                        status_code=400,
                        title="Invalid request",
                        code="INVALID_REQUEST",
                        detail="Invalid Content-Length header.",
                        retryable=False,
                    )
                    await response(scope, receive, send)
                    return
                if declared < 0:
                    response = problem_response(
                        status_code=400,
                        title="Invalid request",
                        code="INVALID_REQUEST",
                        detail="Invalid Content-Length header.",
                        retryable=False,
                    )
                    await response(scope, receive, send)
                    return
                if declared > self.max_bytes:
                    response = problem_response(
                        status_code=413,
                        title="Request too large",
                        code="DOCUMENT_TOO_LARGE",
                        detail="Request body exceeds the maximum allowed size of 26 MiB.",
                        retryable=False,
                    )
                    await response(scope, receive, send)
                    return
                break

        received_bytes = 0
        response_started = False

        async def bounded_receive() -> Message:
            nonlocal received_bytes
            message = await receive()
            if message["type"] == "http.request":
                body = message.get("body", b"")
                received_bytes += len(body)
                if received_bytes > self.max_bytes:
                    raise _RequestBodyTooLargeError()
            return message

        async def tracking_send(message: Message) -> None:
            nonlocal response_started
            if message["type"] == "http.response.start":
                response_started = True
            await send(message)

        try:
            await self.app(scope, bounded_receive, tracking_send)
        except _RequestBodyTooLargeError:
            if not response_started:
                response = problem_response(
                    status_code=413,
                    title="Request too large",
                    code="DOCUMENT_TOO_LARGE",
                    detail="Request body exceeds the maximum allowed size of 26 MiB.",
                    retryable=False,
                )
                await response(scope, receive, tracking_send)

