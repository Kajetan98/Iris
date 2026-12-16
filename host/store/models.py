from __future__ import annotations

from dataclasses import dataclass, field
from datetime import datetime
from typing import Any


@dataclass(frozen=True)
class SessionRow:
    id: int
    started_at: datetime
    ended_at: datetime | None
    last_seen_at: datetime


@dataclass(frozen=True)
class StoredEvent:
    id: int
    session_id: int
    at: datetime
    source: str  # body | host
    type: str
    ts_ms: int | None
    boot_id: str | None
    data: dict[str, Any]
    device: str | None = None


@dataclass(frozen=True)
class DeviceRow:
    id: str
    first_seen_at: datetime
    last_seen_at: datetime
    active: bool


@dataclass(frozen=True)
class Snapshot:
    id: int
    session_id: int
    at: datetime
    self_state: dict[str, Any]
    body: dict[str, Any]


@dataclass(frozen=True)
class Concept:
    """Pojęcie w grafie pamięci (spec, sekcja 9). `strength` to siła w chwili `last_used`."""

    key: str
    label: str
    strength: float
    last_used: datetime
    hits: int
    created_at: datetime
    domains: dict[str, int] = field(default_factory=dict)  # ile razy pojęcie padło w każdej domenie


@dataclass(frozen=True)
class Link:
    """Połączenie pojęć z jednej wypowiedzi; `a` < `b`."""

    a: str
    b: str
    strength: float
    last_used: datetime


@dataclass(frozen=True)
class EpisodeRow:
    """Rozmowa (spec, sekcja 9, "Rozmowy"): czas, liczba wypowiedzi i klucze pojęć, bez tekstu."""

    id: int
    started_at: datetime
    last_at: datetime
    turns: int
    keys: tuple[str, ...] = ()


@dataclass(frozen=True)
class Reminder:
    """Przypomnienie (spec, sekcja 9, "Przypomnienia"). Tekst żyje tylko do dostarczenia."""

    id: int
    created_at: datetime
    due_at: datetime
    text: str
    by: str  # command | tool
