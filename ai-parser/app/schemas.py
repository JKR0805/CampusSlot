from __future__ import annotations

from datetime import datetime
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from pydantic import AwareDatetime, BaseModel, Field, field_validator

from app.vocabulary import CANONICAL_AMENITIES, ResourceType


class ParseSearchRequest(BaseModel):
    query: str = Field(min_length=1, max_length=500)
    reference_datetime: AwareDatetime
    timezone: str = Field(min_length=1, max_length=64)

    @field_validator("timezone")
    @classmethod
    def validate_timezone(cls, v: str) -> str:
        try:
            ZoneInfo(v)
        except ZoneInfoNotFoundError as exc:
            raise ValueError(f"Unknown IANA timezone: {v}") from exc
        return v


class ParseSearchResponse(BaseModel):
    resource_type: ResourceType | None = None
    min_capacity: int | None = Field(default=None, gt=0)
    amenities: list[str] = Field(default_factory=list)
    start_time: datetime | None = None
    end_time: datetime | None = None
    warnings: list[str] = Field(default_factory=list)

    @field_validator("amenities")
    @classmethod
    def validate_amenities(cls, items: list[str]) -> list[str]:
        for item in items:
            if item not in CANONICAL_AMENITIES:
                raise ValueError(f"Non-canonical amenity: {item}")
        return items
