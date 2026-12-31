from __future__ import annotations

import hmac
import json
import logging
import os
import time
import uuid
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager

import httpx
from fastapi import Depends, FastAPI, Header, HTTPException, Request, Response, status

from app.openrouter import load_openrouter_config, parse_query_with_fallback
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
async def lifespan(app_instance: FastAPI) -> AsyncIterator[None]:
    cfg = load_openrouter_config()
    app_instance.state.http_client = httpx.AsyncClient()
    _log_json(
        "INFO",
        "startup",
        status="ready",
        openrouterEnabled=cfg.is_enabled,
        openrouterModel=cfg.model if cfg.is_enabled else None,
    )
    try:
        yield
    finally:
        await app_instance.state.http_client.aclose()
        _log_json("INFO", "shutdown", status="graceful_exit")


app = FastAPI(title="CampusSlot AI Query Parser", version="0.1.0", lifespan=lifespan)


@app.middleware("http")
async def request_correlation_middleware(request: Request, call_next) -> Response:  # type: ignore[no-untyped-def]
    request_id = request.headers.get("X-Request-Id") or str(uuid.uuid4())
    request.state.request_id = request_id
    started = time.perf_counter()
    response: Response = await call_next(request)
    duration_ms = round((time.perf_counter() - started) * 1000, 2)
    response.headers["X-Request-Id"] = request_id
    if request.url.path != "/health":
        extra: dict[str, object] = {}
        parser_engine = response.headers.get("X-Parser-Engine")
        if parser_engine:
            extra["parserEngine"] = parser_engine
        _log_json(
            "INFO",
            "http_request",
            requestId=request_id,
            method=request.method,
            path=request.url.path,
            status=response.status_code,
            durationMs=duration_ms,
            **extra,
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
async def parse_search(
    request: ParseSearchRequest,
    raw_request: Request,
    response: Response,
) -> ParseSearchResponse:
    http_client: httpx.AsyncClient | None = getattr(raw_request.app.state, "http_client", None)
    started = time.perf_counter()
    result, engine, fallback_reason = await parse_query_with_fallback(request, client=http_client)
    response.headers["X-Parser-Engine"] = engine
    if engine == "fallback" and fallback_reason and fallback_reason != "openrouter_not_configured":
        _log_json(
            "WARNING",
            "openrouter_fallback",
            requestId=getattr(raw_request.state, "request_id", raw_request.headers.get("X-Request-Id")),
            reason=fallback_reason,
            durationMs=round((time.perf_counter() - started) * 1000, 2),
        )
    return result
