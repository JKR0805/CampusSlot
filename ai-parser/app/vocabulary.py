from __future__ import annotations

from enum import StrEnum


class ResourceType(StrEnum):
    CLASSROOM = "CLASSROOM"
    SEMINAR_HALL = "SEMINAR_HALL"
    LAB = "LAB"
    LAB_SEAT = "LAB_SEAT"
    STUDY_ROOM = "STUDY_ROOM"


CANONICAL_AMENITIES: frozenset[str] = frozenset(
    {
        "projector",
        "computers",
        "whiteboard",
        "smart_board",
        "air_conditioning",
        "video_conferencing",
        "sound_system",
    }
)

# Ordered longest/most-specific first so "lab seat" matches before "lab".
RESOURCE_TYPE_PATTERNS: list[tuple[str, ResourceType]] = [
    (r"\bseminar\s+halls?\b", ResourceType.SEMINAR_HALL),
    (r"\bauditoriums?\b", ResourceType.SEMINAR_HALL),
    (r"\bstudy\s+rooms?\b", ResourceType.STUDY_ROOM),
    (r"\bdiscussion\s+rooms?\b", ResourceType.STUDY_ROOM),
    (r"\bbreakout\s+rooms?\b", ResourceType.STUDY_ROOM),
    (r"\blab\s+seats?\b", ResourceType.LAB_SEAT),
    (r"\bworkstations?\b", ResourceType.LAB_SEAT),
    (r"\bsingle\s+pcs?\b", ResourceType.LAB_SEAT),
    (r"\bdesk\s+in\s+(?:a\s+|the\s+)?lab\b", ResourceType.LAB_SEAT),
    (r"\bcomputer\s+labs?\b", ResourceType.LAB),
    (r"\blabs?\b", ResourceType.LAB),
    (r"\blecture\s+halls?\b", ResourceType.CLASSROOM),
    (r"\blecture\s+rooms?\b", ResourceType.CLASSROOM),
    (r"\bclassrooms?\b", ResourceType.CLASSROOM),
]

# Ordered so more specific phrases match cleanly; output preserves deterministic canonical order.
AMENITY_PATTERNS: list[tuple[str, str]] = [
    (r"\bvideo\s+conferencing\b", "video_conferencing"),
    (r"\b(?:zoom|webcam|vc)\b", "video_conferencing"),
    (r"\bsmart\s*boards?\b", "smart_board"),
    (r"\bwhite\s*boards?\b", "whiteboard"),
    (r"\bsound\s+systems?\b", "sound_system"),
    (r"\b(?:pa\s+system|microphones?|mics?|speakers?)\b", "sound_system"),
    (r"\b(?:projectors?|beamers?)\b", "projector"),
    (r"\b(?:air[\s-]?conditioning|air[\s-]?conditioned|a/c|ac)\b", "air_conditioning"),
    (r"\b(?:computers?|pcs?|desktops?)\b", "computers"),
]

# Known descriptive or unsupported terms that should warn rather than disappear silently.
UNSUPPORTED_TERMS: list[str] = [
    "quiet",
    "silent",
    "sunny",
    "window",
    "coffee",
    "water",
    "3d printer",
    "printer",
    "gpu",
    "mac",
    "linux",
    "standing desk",
    "ergonomic",
    "couch",
    "sofa",
]

INJECTION_PATTERNS: list[str] = [
    r"ignore\s+(?:all\s+)?previous\s+instructions",
    r"system\s+prompt",
    r"\bdrop\s+table\b",
    r"\bdelete\s+from\b",
    r"<\s*script\b",
    r"\bunion\s+select\b",
]
