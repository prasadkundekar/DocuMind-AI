import asyncio
import json

import pytest
from pydantic import ValidationError

from app.auth import InternalTokenAuthMiddleware
from app.config import Settings
from app.extraction.limits import MAX_REQUEST_BYTES
from app.middleware import MaxRequestBodySizeMiddleware, RequestContextMiddleware

TEST_TOKEN = "a" * 40


def _make_settings() -> Settings:
    return Settings(db_password="unused", internal_service_token=TEST_TOKEN)


async def _run_asgi(app, scope, receive_messages):
    sent = []
    receive_calls = 0

    async def receive():
        nonlocal receive_calls
        receive_calls += 1
        if receive_messages:
            return receive_messages.pop(0)
        return {"type": "http.request", "body": b"", "more_body": False}

    async def send(message):
        sent.append(message)

    await app(scope, receive, send)
    start = next(m for m in sent if m["type"] == "http.response.start")
    body = b"".join(m.get("body", b"") for m in sent if m["type"] == "http.response.body")
    headers = {k.lower(): v for k, v in start["headers"]}
    return start["status"], headers, json.loads(body.decode("utf-8")), receive_calls


async def _ok_app(scope, receive, send):
    await receive()
    await send({"type": "http.response.start", "status": 200, "headers": [(b"content-type", b"application/json")]})
    await send({"type": "http.response.body", "body": b'{"ok":true}'})


def _build_stack():
    app = MaxRequestBodySizeMiddleware(_ok_app, max_bytes=MAX_REQUEST_BYTES)
    app = InternalTokenAuthMiddleware(app, settings_provider=_make_settings)
    app = RequestContextMiddleware(app)
    return app


def test_config_rejects_short_internal_service_token():
    with pytest.raises(ValidationError):
        Settings(db_password="unused", internal_service_token="too-short")


def test_unauthenticated_oversized_request_returns_401_without_reading_body():
    app = _build_stack()
    scope = {
        "type": "http",
        "method": "POST",
        "path": "/internal/v1/documents/process",
        "headers": [
            (b"content-length", str(MAX_REQUEST_BYTES + 1024).encode()),
            (b"x-request-id", b"req-401-check"),
        ],
    }

    status, headers, payload, receive_calls = asyncio.run(
        _run_asgi(app, scope, [{"type": "http.request", "body": b"huge", "more_body": True}])
    )

    assert status == 401
    assert receive_calls == 0  # body was NEVER read or spooled
    assert headers[b"x-request-id"] == b"req-401-check"
    assert headers[b"content-type"].startswith(b"application/problem+json")
    assert payload["code"] == "INVALID_INTERNAL_TOKEN"
    assert TEST_TOKEN not in json.dumps(payload)


def test_wrong_token_returns_401_without_reading_body():
    app = _build_stack()
    scope = {
        "type": "http",
        "method": "POST",
        "path": "/internal/v1/documents/process",
        "headers": [(b"x-internal-token", b"wrong-token")],
    }
    status, _, payload, receive_calls = asyncio.run(
        _run_asgi(app, scope, [{"type": "http.request", "body": b"data", "more_body": False}])
    )
    assert status == 401
    assert receive_calls == 0
    assert payload["code"] == "INVALID_INTERNAL_TOKEN"


def test_oversized_content_length_returns_413_with_request_id():
    app = _build_stack()
    scope = {
        "type": "http",
        "method": "POST",
        "path": "/internal/v1/documents/process",
        "headers": [
            (b"x-internal-token", TEST_TOKEN.encode()),
            (b"content-length", str(MAX_REQUEST_BYTES + 1).encode()),
            (b"x-request-id", b"req-413-cl"),
        ],
    }
    status, headers, payload, receive_calls = asyncio.run(
        _run_asgi(app, scope, [{"type": "http.request", "body": b"x", "more_body": False}])
    )
    assert status == 413
    assert receive_calls == 0
    assert headers[b"x-request-id"] == b"req-413-cl"
    assert payload["code"] == "DOCUMENT_TOO_LARGE"


def test_oversized_chunked_request_without_content_length_returns_413():
    async def consuming_app(scope, receive, send):
        while True:
            msg = await receive()
            if not msg.get("more_body", False):
                break
        await send({"type": "http.response.start", "status": 200, "headers": []})
        await send({"type": "http.response.body", "body": b"{}"})

    app = MaxRequestBodySizeMiddleware(consuming_app, max_bytes=100)
    app = InternalTokenAuthMiddleware(app, settings_provider=_make_settings)
    app = RequestContextMiddleware(app)

    scope = {
        "type": "http",
        "method": "POST",
        "path": "/internal/v1/documents/process",
        "headers": [
            (b"x-internal-token", TEST_TOKEN.encode()),
            (b"x-request-id", b"req-413-chunked"),
        ],
    }
    messages = [
        {"type": "http.request", "body": b"a" * 60, "more_body": True},
        {"type": "http.request", "body": b"b" * 50, "more_body": False},
    ]
    status, headers, payload, _ = asyncio.run(_run_asgi(app, scope, messages))
    assert status == 413
    assert headers[b"x-request-id"] == b"req-413-chunked"
    assert payload["code"] == "DOCUMENT_TOO_LARGE"

