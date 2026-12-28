from __future__ import annotations

import hmac
import os

from fastapi import Depends, FastAPI, Header, HTTPException, status

from app.parser import parse_query
from app.schemas import ParseSearchRequest, ParseSearchResponse

app = FastAPI(title="CampusSlot AI Query Parser", version="0.1.0")


def verify_internal_token(x_internal_token: str | None = Header(default=None, alias="X-Internal-Token")) -> None:
    expected = os.getenv("INTERNAL_TOKEN", "campusslot_internal_dev_token")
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
