from __future__ import annotations

import hmac
import json
import logging
import os
import time
import uuid
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager

from fastapi import Depends, FastAPI, Header, HTTPException, Request, Response, status

from app.parser import parse_query
from app.schemas import ParseSearchRequest, ParseSearchResponse

logger = logging.getLogger("campusslot.ai_parser")
if not logger.handlers:
    handler = logging.StreamHandler()
    handler.setFormatter(logging.Formatter("%(message)s"))
    logger.addHandler(handler)
logger.setLevel(logging.INFO)


def _log_json(level: str, event: str, **fields: object) -> None:
    payload = {"service": "campusslot-ai-parser", "level": level, "event": event, **fields}
    logger.info(json.dumps(payload, default=str))


@asynccontextmanager
async def lifespan(_app: FastAPI) -> AsyncIterator[None]:
    _log_json("INFO", "startup", status="ready")
    yield
    _log_json("INFO", "shutdown", status="graceful_exit")


app = FastAPI(title="CampusSlot AI Query Parser", version="0.1.0", lifespan=lifespan)


@app.middleware("http")
async def request_correlation_middleware(request: Request, call_next) -> Response:  # type: ignore[no-untyped-def]
    request_id = request.headers.get("X-Request-Id") or str(uuid.uuid4())
    started = time.perf_counter()
    response: Response = await call_next(request)
    duration_ms = round((time.perf_counter() - started) * 1000, 2)
    response.headers["X-Request-Id"] = request_id
    if request.url.path != "/health":
        _log_json(
            "INFO",
            "http_request",
            requestId=request_id,
            method=request.method,
            path=request.url.path,
            status=response.status_code,
            durationMs=duration_ms,
        )
    return response


def verify_internal_token(
    x_internal_token: str | None = Header(default=None, alias="X-Internal-Token"),
) -> None:
    expected = os.getenv("INTERNAL_TOKEN", "").strip()
    if not expected:
        raise HTTPException(
            status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
            detail="INTERNAL_TOKEN is not configured",
        )
    if not x_internal_token or not hmac.compare_digest(x_internal_token, expected):
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="Invalid or missing X-Internal-Token",
        )


@app.get("/health")
def health() -> dict[str, str]:
    return {"status": "ok"}


@app.post(
    "/v1/parse-search",
    response_model=ParseSearchResponse,
    dependencies=[Depends(verify_internal_token)],
)
def parse_search(request: ParseSearchRequest) -> ParseSearchResponse:
    return parse_query(request)
