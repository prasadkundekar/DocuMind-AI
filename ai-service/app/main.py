from contextlib import asynccontextmanager

from fastapi import Depends, FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from starlette.exceptions import HTTPException as StarletteHTTPException

from app.auth import InternalTokenAuthMiddleware
from app.config import Settings, get_settings
from app.database import database_is_ready
from app.errors import ProcessingError, problem_response
from app.logging_config import configure_logging
from app.middleware import MaxRequestBodySizeMiddleware, RequestContextMiddleware
from app.routers.internal import router as internal_router


@asynccontextmanager
async def lifespan(fastapi_app: FastAPI):
    settings = get_settings()
    configure_logging(settings.log_level)  # fails fast on missing/invalid config
    # Lazy model holder only; NEVER loads weights during startup or health checks.
    fastapi_app.state.model_provider = None
    fastapi_app.state.processing_semaphore = None
    yield


def _resolve_settings() -> Settings:
    provider = app.dependency_overrides.get(get_settings, get_settings)
    return provider()


app = FastAPI(title="DocuMind AI Service", version="0.1.0", lifespan=lifespan)

# Pure ASGI middleware ordering (Starlette executes LIFO — last added runs FIRST):
#   1. RequestContextMiddleware (outermost): X-Request-ID + logging ContextVar + safe 500 handler
#   2. InternalTokenAuthMiddleware (middle): rejects missing/invalid X-Internal-Token BEFORE body parsing
#   3. MaxRequestBodySizeMiddleware (inner): enforces 26 MiB limit before multipart parsing/spooling
app.add_middleware(MaxRequestBodySizeMiddleware)
app.add_middleware(InternalTokenAuthMiddleware, settings_provider=_resolve_settings)
app.add_middleware(RequestContextMiddleware)

app.include_router(internal_router)


@app.exception_handler(ProcessingError)
async def handle_processing_error(_: Request, exc: ProcessingError) -> JSONResponse:
    return exc.to_response()


@app.exception_handler(RequestValidationError)
async def handle_validation_error(_: Request, __: RequestValidationError) -> JSONResponse:
    return problem_response(
        status_code=400,
        title="Invalid request",
        code="INVALID_REQUEST",
        detail="One or more request fields are missing or invalid.",
        retryable=False,
    )


@app.exception_handler(StarletteHTTPException)
async def handle_http_exception(_: Request, exc: StarletteHTTPException) -> JSONResponse:
    return problem_response(
        status_code=exc.status_code,
        title="Request error",
        code="HTTP_ERROR",
        detail=exc.detail if isinstance(exc.detail, str) else "Request could not be completed.",
        retryable=exc.status_code >= 500,
    )


@app.get("/health/live")
def live() -> dict[str, str]:
    return {"status": "UP"}


@app.get("/health/ready")
def ready(settings: Settings = Depends(get_settings)) -> JSONResponse:
    up = database_is_ready(settings)
    state = "UP" if up else "DOWN"
    return JSONResponse({"status": state, "database": state}, status_code=200 if up else 503)
