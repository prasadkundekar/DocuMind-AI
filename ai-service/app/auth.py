import hmac
import logging
from typing import Callable

from starlette.types import ASGIApp, Receive, Scope, Send

from app.config import Settings
from app.errors import problem_response

logger = logging.getLogger("documind.ai.auth")

INTERNAL_TOKEN_HEADER = b"x-internal-token"
EXEMPT_PATHS = frozenset({"/health/live", "/health/ready"})


def verify_internal_token(provided: str | None, expected: str) -> bool:
    if not provided or not expected:
        return False
    return hmac.compare_digest(provided.encode("utf-8"), expected.encode("utf-8"))


class InternalTokenAuthMiddleware:
    """
    Pure ASGI middleware that authenticates /internal/* requests BEFORE Starlette
    reads, parses, or spools any multipart request body.
    """

    def __init__(self, app: ASGIApp, settings_provider: Callable[[], Settings]) -> None:
        self.app = app
        self.settings_provider = settings_provider

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return

        path = scope.get("path", "")
        if path in EXEMPT_PATHS or not path.startswith("/internal/"):
            await self.app(scope, receive, send)
            return

        provided: str | None = None
        for name, value in scope.get("headers", ()):
            if name.lower() == INTERNAL_TOKEN_HEADER:
                provided = value.decode("latin-1")
                break

        expected = self.settings_provider().internal_service_token.get_secret_value()
        if not verify_internal_token(provided, expected):
            logger.warning("rejected unauthorized internal request")
            response = problem_response(
                status_code=401,
                title="Unauthorized",
                code="INVALID_INTERNAL_TOKEN",
                detail="Invalid or missing internal service token.",
                retryable=False,
            )
            await response(scope, receive, send)
            return

        await self.app(scope, receive, send)

