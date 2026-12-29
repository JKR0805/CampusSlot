from __future__ import annotations

import re
from datetime import date, datetime, time, timedelta
from zoneinfo import ZoneInfo

from app.schemas import ParseSearchRequest, ParseSearchResponse
from app.vocabulary import (
    AMENITY_PATTERNS,
    INJECTION_PATTERNS,
    RESOURCE_TYPE_PATTERNS,
    UNSUPPORTED_TERMS,
    ResourceType,
)

WEEKDAYS: dict[str, int] = {
    "monday": 0,
    "mon": 0,
    "tuesday": 1,
    "tue": 1,
    "tues": 1,
    "wednesday": 2,
    "wed": 2,
    "thursday": 3,
    "thu": 3,
    "thur": 3,
    "thurs": 3,
    "friday": 4,
    "fri": 4,
    "saturday": 5,
    "sat": 5,
    "sunday": 6,
    "sun": 6,
}

MONTHS: dict[str, int] = {
    "jan": 1,
    "january": 1,
    "feb": 2,
    "february": 2,
    "mar": 3,
    "march": 3,
    "apr": 4,
    "april": 4,
    "may": 5,
    "jun": 6,
    "june": 6,
    "jul": 7,
    "july": 7,
    "aug": 8,
    "august": 8,
    "sep": 9,
    "sept": 9,
    "september": 9,
    "oct": 10,
    "october": 10,
    "nov": 11,
    "november": 11,
    "dec": 12,
    "december": 12,
}

_WEEKDAY_RE = r"(?:monday|tuesday|wednesday|thursday|friday|saturday|sunday|mon|tues|tue|wed|thurs|thur|thu|fri|sat|sun)"
_MONTH_RE = r"(?:january|february|march|april|may|june|july|august|september|october|november|december|jan|feb|mar|apr|jun|jul|aug|sept|sep|oct|nov|dec)"

_CONTROL_CHARS = re.compile(r"[\x00-\x1f\x7f]+")
_CAMPUS_OPEN = time(9, 0)
_CAMPUS_CLOSE = time(18, 0)


def parse_query(req: ParseSearchRequest) -> ParseSearchResponse:
    cleaned = _CONTROL_CHARS.sub(" ", req.query).strip()
    lower = cleaned.lower()
    warnings: list[str] = []

    # Detect prompt-injection / SQL / script patterns safely and ignore them
    for pat in INJECTION_PATTERNS:
        if re.search(pat, lower, flags=re.IGNORECASE):
            warnings.append("ignored_unrecognized_input")
            break

    tz = ZoneInfo(req.timezone)
    ref_dt = req.reference_datetime.astimezone(tz)
    ref_date = ref_dt.date()

    resource_type = _extract_resource_type(lower)
    amenities = _extract_amenities(lower)
    min_capacity = _extract_capacity(lower, resource_type)
    _collect_unsupported_terms(lower, warnings)

    target_date = _extract_date(lower, ref_date, warnings)
    time_range = _extract_time_range(lower, warnings)

    start_time: datetime | None = None
    end_time: datetime | None = None

    if time_range is not None:
        t_start, t_end = time_range
        if target_date is None:
            target_date = ref_date
            if datetime.combine(target_date, t_end, tzinfo=tz) <= ref_dt:
                target_date = ref_date + timedelta(days=1)

        candidate_start = datetime.combine(target_date, t_start, tzinfo=tz)
        candidate_end = datetime.combine(target_date, t_end, tzinfo=tz)

        if candidate_end <= candidate_start:
            warnings.append("invalid_time_range")
        elif (candidate_end - candidate_start) > timedelta(hours=9):
            warnings.append("duration_exceeds_max_9h")
        else:
            start_time = candidate_start
            end_time = candidate_end
            if t_start < _CAMPUS_OPEN or t_end > _CAMPUS_CLOSE:
                warnings.append("outside_operating_hours: campus hours are 09:00-18:00")

    return ParseSearchResponse(
        resource_type=resource_type,
        min_capacity=min_capacity,
        amenities=amenities,
        start_time=start_time,
        end_time=end_time,
        warnings=warnings,
    )


def _extract_resource_type(lower: str) -> ResourceType | None:
    for pattern, rtype in RESOURCE_TYPE_PATTERNS:
        if re.search(pattern, lower):
            return rtype
    return None


def _extract_amenities(lower: str) -> list[str]:
    found: list[str] = []
    for pattern, canonical in AMENITY_PATTERNS:
        if canonical not in found and re.search(pattern, lower):
            found.append(canonical)
    return found


def _extract_capacity(lower: str, resource_type: ResourceType | None) -> int | None:
    if resource_type == ResourceType.LAB_SEAT:
        return 1

    patterns = [
        r"\b(?:with|for|at\s+least|minimum|min|seating|holds?)\s+(\d{1,4})\s*(?:free\s+|available\s+)?(?:pcs?|computers?|desktops?|people|students?|persons?|seats?|attendees?|users?|capacity)?\b",
        r"\b(\d{1,4})\s*(?:free\s+|available\s+)?(?:pcs?|computers?|desktops?|people|students?|persons?|seats?|attendees?)\b",
        r"\bcapacity\s*(?:of\s*|>=?\s*|:?\s*)(\d{1,4})\b",
    ]
    for pat in patterns:
        match = re.search(pat, lower)
        if match:
            val = int(match.group(1))
            if 0 < val <= 2000:
                return val
    return None


def _collect_unsupported_terms(lower: str, warnings: list[str]) -> None:
    for term in UNSUPPORTED_TERMS:
        if re.search(rf"\b{re.escape(term)}\b", lower):
            warnings.append(f"unrecognized_term: {term}")


def _extract_date(lower: str, ref_date: date, warnings: list[str]) -> date | None:
    # ISO date YYYY-MM-DD
    iso = re.search(r"\b(\d{4})-(\d{2})-(\d{2})\b", lower)
    if iso:
        try:
            return date(int(iso.group(1)), int(iso.group(2)), int(iso.group(3)))
        except ValueError:
            warnings.append("invalid_date")
            return None

    # Day after tomorrow / tomorrow / today
    if re.search(r"\bday\s+after\s+tomorrow\b", lower):
        return ref_date + timedelta(days=2)
    if re.search(r"\btomorrow\b", lower):
        return ref_date + timedelta(days=1)
    if re.search(r"\btoday\b", lower):
        return ref_date

    # Explicit "next <weekday>": following calendar week (Mon..Sun after current ISO week)
    m_next = re.search(rf"\bnext\s+({_WEEKDAY_RE})\b", lower)
    if m_next:
        word = m_next.group(1)
        target_wd = WEEKDAYS[word]
        current_week_monday = ref_date - timedelta(days=ref_date.weekday())
        next_week_monday = current_week_monday + timedelta(days=7)
        resolved = next_week_monday + timedelta(days=target_wd)
        current_week_candidate = current_week_monday + timedelta(days=target_wd)
        if current_week_candidate > ref_date:
            warnings.append(
                f"ambiguous_relative_date: 'next {word.capitalize()}' interpreted as "
                f"{resolved.isoformat()}, not {current_week_candidate.isoformat()}"
            )
        return resolved

    # Explicit "this <weekday>": weekday within current ISO week; advance if already past
    m_this = re.search(rf"\bthis\s+({_WEEKDAY_RE})\b", lower)
    if m_this:
        word = m_this.group(1)
        target_wd = WEEKDAYS[word]
        current_week_monday = ref_date - timedelta(days=ref_date.weekday())
        resolved = current_week_monday + timedelta(days=target_wd)
        if resolved < ref_date:
            resolved += timedelta(days=7)
            warnings.append(
                f"ambiguous_relative_date: 'this {word.capitalize()}' already passed this week; "
                f"interpreted as {resolved.isoformat()}"
            )
        return resolved

    # "DDth of this month" / "DDth of next month" / "on (the) DDth"
    m_this_month = re.search(r"\b(?:the\s+)?(\d{1,2})(?:st|nd|rd|th)?\s+of\s+this\s+month\b", lower)
    if m_this_month:
        return _resolve_month_day(ref_date.month, int(m_this_month.group(1)), ref_date, warnings)
    m_next_month = re.search(r"\b(?:the\s+)?(\d{1,2})(?:st|nd|rd|th)?\s+of\s+next\s+month\b", lower)
    if m_next_month:
        next_m = 1 if ref_date.month == 12 else ref_date.month + 1
        next_y = ref_date.year + 1 if ref_date.month == 12 else ref_date.year
        try:
            return date(next_y, next_m, int(m_next_month.group(1)))
        except ValueError:
            warnings.append("invalid_date")
            return None

    # "DD Month" or "Month DD"
    m_dm = re.search(rf"\b(\d{{1,2}})(?:st|nd|rd|th)?\s+({_MONTH_RE})\b", lower)
    if m_dm:
        return _resolve_month_day(MONTHS[m_dm.group(2)], int(m_dm.group(1)), ref_date, warnings)
    m_md = re.search(rf"\b({_MONTH_RE})\s+(\d{{1,2}})(?:st|nd|rd|th)?\b", lower)
    if m_md:
        return _resolve_month_day(MONTHS[m_md.group(1)], int(m_md.group(2)), ref_date, warnings)

    # "on (the) 30th" (ordinal day of current/next month)
    m_ord = re.search(r"\bon\s+(?:the\s+)?(\d{1,2})(?:st|nd|rd|th)\b", lower)
    if m_ord:
        return _resolve_month_day(ref_date.month, int(m_ord.group(1)), ref_date, warnings)

    # Bare weekday (next upcoming occurrence, including today)
    m_bare = re.search(rf"\b(?:on\s+)?({_WEEKDAY_RE})\b", lower)
    if m_bare:
        target_wd = WEEKDAYS[m_bare.group(1)]
        delta = (target_wd - ref_date.weekday()) % 7
        return ref_date + timedelta(days=delta)

    return None


def _resolve_month_day(month: int, day: int, ref_date: date, warnings: list[str]) -> date | None:
    try:
        candidate = date(ref_date.year, month, day)
        if candidate < ref_date:
            candidate = date(ref_date.year + 1, month, day)
        return candidate
    except ValueError:
        warnings.append("invalid_date")
        return None


def _extract_time_range(lower: str, warnings: list[str]) -> tuple[time, time] | None:
    # Mask ISO dates (YYYY-MM-DD) so "02-10" is never mistaken for a time range
    sanitized = re.sub(r"\b\d{4}-\d{2}-\d{2}\b", " ", lower)
    # Pattern 1: "from 2:30 pm to 4:30 pm", "between 2pm and 3pm", "2 to 4 pm", "14:00 - 16:00"
    range_pat = re.compile(
        r"\b(?:(?:from|between)\s+)?(\d{1,2})(?::(\d{2}))?\s*(am|pm)?\s*(?:to|and|-|–|until|till)\s*"
        r"(\d{1,2})(?::(\d{2}))?\s*(am|pm)?\b"
    )
    for match in range_pat.finditer(sanitized):
        h1, m1_s, mer1, h2, m2_s, mer2 = match.groups()
        # Avoid matching capacity or date numbers like "2026-12"
        if int(h1) > 23 or int(h2) > 23:
            continue
        m1 = int(m1_s) if m1_s else 0
        m2 = int(m2_s) if m2_s else 0
        if m1 > 59 or m2 > 59:
            continue
        # Guard against matching stray "30 to 40 people" when no colon/meridian/from keyword
        if not mer1 and not mer2 and not m1_s and not m2_s and not re.match(r"^(?:from|between)\b", match.group(0)):
            # Only accept bare integer ranges if they look like plausible clock hours (<=12 or 24h <=23)
            trailing = sanitized[match.end() : match.end() + 15]
            if re.match(r"^\s*(?:pcs?|computers?|people|students?|seats?|persons?|attendees?)\b", trailing):
                continue

        # Propagate meridian: "2 to 4 pm" -> both pm
        if not mer1 and mer2:
            if int(h1) <= int(h2) or int(h2) == 12:
                mer1 = mer2
            else:
                # e.g. "11 to 1 pm" -> 11 am to 1 pm
                mer1 = "am" if mer2 == "pm" else "pm"
        elif mer1 and not mer2:
            mer2 = mer1

        t1 = _to_time(int(h1), m1, mer1)
        t2 = _to_time(int(h2), m2, mer2)
        if t1 is None or t2 is None:
            warnings.append("invalid_time_range")
            return None
        return (t1, t2)

    # Pattern 2: "at 3pm for 2 hours"
    dur_pat = re.compile(
        r"\b(?:at|from)\s+(\d{1,2})(?::(\d{2}))?\s*(am|pm)?\s+for\s+(\d+(?:\.\d+)?)\s*(hours?|hrs?|minutes?|mins?)\b"
    )
    m_dur = dur_pat.search(lower)
    if m_dur:
        h1, m1_s, mer1, amt_s, unit = m_dur.groups()
        t1 = _to_time(int(h1), int(m1_s) if m1_s else 0, mer1)
        if t1 is None:
            warnings.append("invalid_time_range")
            return None
        amt = float(amt_s)
        delta = timedelta(hours=amt) if unit.startswith("h") else timedelta(minutes=amt)
        dummy_start = datetime.combine(date(2000, 1, 1), t1)
        dummy_end = dummy_start + delta
        if dummy_end.date() != dummy_start.date():
            warnings.append("duration_exceeds_max_9h")
            return None
        return (t1, dummy_end.time())

    return None


def _to_time(hour: int, minute: int, meridian: str | None) -> time | None:
    if minute < 0 or minute > 59:
        return None
    if meridian == "am":
        if hour < 1 or hour > 12:
            return None
        hour = 0 if hour == 12 else hour
    elif meridian == "pm":
        if hour < 1 or hour > 12:
            return None
        hour = 12 if hour == 12 else hour + 12
    else:
        if hour < 0 or hour > 23:
            return None
    return time(hour=hour, minute=minute)
