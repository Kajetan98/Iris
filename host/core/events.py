"""Zdarzenia wewnętrzne hosta (docs/spec.md, sekcja 4)."""

from __future__ import annotations

from datetime import datetime
from typing import Any, Literal

from pydantic import BaseModel, Field

HostEventType = Literal[
    "link.lost",
    "link.restored",
    "drive.enter",
    "drive.exit",
    "host.start",
    "host.stop",
    "action.sent",
    "action.ack",
    "device.switch",
    "memory.learn",
    "memory.forget",
    "memory.recall",
    "reminder.set",
    "reminder.cancel",
    "reminder.missed",
    "initiative.say",
    "initiative.quiet",
    "web.search",
]


class HostEvent(BaseModel):
    type: HostEventType
    at: datetime
    data: dict[str, Any] = Field(default_factory=dict)
    device: str | None = None  # urządzenie, którego dotyczy zdarzenie (spec, sekcja 4)
