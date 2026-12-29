import logging
import re
import uuid
from contextlib import asynccontextmanager

from fastapi import Depends, FastAPI, Request
from fastapi.responses import JSONResponse

from app.config import Settings, get_settings
from app.database import database_is_ready
from app.logging_config import configure_logging, request_id_var

logger = logging.getLogger("documind.ai")
_SAFE_ID = re.compile(r"[A-Za-z0-9-]{1,64}")


@asynccontextmanager
async def lifespan(_: FastAPI):
    configure_logging(get_settings().log_level)  # also fails fast on missing configuration
    yield


app = FastAPI(title="DocuMind AI Service", version="0.1.0", lifespan=lifespan)


@app.middleware("http")
async def request_context(request: Request, call_next):
    incoming = request.headers.get("X-Request-ID", "")
    request_id = incoming if _SAFE_ID.fullmatch(incoming) else str(uuid.uuid4())
    token = request_id_var.set(request_id)
    try:
        try:
            response = await call_next(request)
        except Exception:
            logger.exception("unhandled error")
            response = JSONResponse(
                {"title": "Internal server error", "status": 500},
                status_code=500,
                media_type="application/problem+json",
            )
        response.headers["X-Request-ID"] = request_id
        return response
    finally:
        request_id_var.reset(token)


@app.get("/health/live")
def live() -> dict[str, str]:
    return {"status": "UP"}


@app.get("/health/ready")
def ready(settings: Settings = Depends(get_settings)) -> JSONResponse:
    up = database_is_ready(settings)
    state = "UP" if up else "DOWN"
    return JSONResponse({"status": state, "database": state}, status_code=200 if up else 503)
