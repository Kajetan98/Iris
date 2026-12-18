"""Wiedza IRIS o sobie w hoście: rozmowy (epizody), przypomnienia, tryb ciszy, raport stanu i narzędzia tury.

Reguły są w host/core/awareness.py, zapis w host/store. Dostarczanie mowy i napisów należy do HostService
(docs/spec.md, sekcje 8, 9 i 12; ADR-0003). Tekst przypomnień nie trafia do zdarzeń ani logów.
"""

from __future__ import annotations

import logging
from collections.abc import Awaitable, Callable, Sequence
from datetime import datetime, timedelta
from typing import TYPE_CHECKING, Any

from host.core import awareness as a
from host.core import memory as m
from host.store.models import EpisodeRow, Reminder

if TYPE_CHECKING:
    from host.api.memory import TurnTools
    from host.api.service import HostService
    from host.brain.llm import ToolCall, ToolResult, ToolSpec

log = logging.getLogger(__name__)

MAX_HISTORY = 5
MAX_HISTORY_QUERY = 200

# Dostarczenie tekstu inicjatywy: kanał ("voice" albo "display") albo None, gdy nie ma komu go powiedzieć.
Deliver = Callable[[str], Awaitable[str | None]]


class Awareness:
    def __init__(self, service: "HostService") -> None:
        self.service = service
        self.config = service.config
        self.clock = service.clock
        self.store = service.store
        self.current: EpisodeRow | None = None
        self._previous: EpisodeRow | None = None  # do bloku kontekstu w pierwszej turze LLM nowej rozmowy
        self._report_previous = False
        self._next_due: datetime | None = None
        self._inflight: set[int] = set()  # przypomnienia w trakcie dostarczania
        self._delivering = False

    @property
    def _guard(self) -> Callable[..., Any]:
        return self.service._store  # błąd bazy jest logowany, host pracuje dalej

    def start(self) -> None:
        self.current = self._guard(self.store.latest_episode)
        self._refresh_due()

    # --- rozmowy (epizody) ---

    def note_turn(self) -> None:
        """Wypowiedź użytkownika: przedłuża rozmowę albo zaczyna nową (spec, sekcja 9)."""
        cfg = self.config.memory
        result = self._guard(self.store.note_episode_turn, self.clock.wall(), cfg.episode_gap_s, cfg.max_episodes)
        if result is None:
            return
        episode, fresh = result
        if fresh:
            older = self._guard(self.store.episodes, 2) or []
            self._previous = older[1] if len(older) > 1 else None
            self._report_previous = self._previous is not None
        self.current = episode

    def on_learned(self, keys: list[str]) -> None:
        if self.current is not None and keys:
            self._guard(self.store.add_episode_concepts, self.current.id, keys)

    def episodes(self, limit: int, *, keys: Sequence[str] | None = None) -> list[a.Episode]:
        """Epizody od najnowszego, z etykietami pojęć od najsilniejszych."""
        rows: list[EpisodeRow] = self._guard(self.store.episodes, limit, keys=keys) or []
        return [self._episode(r) for r in rows]

    def _episode(self, row: EpisodeRow) -> a.Episode:
        concepts = self._guard(self.store.concepts, list(row.keys)) or {}
        now = self.clock.wall()
        ranked = sorted(concepts.values(), key=lambda c: (-m.concept_strength(c, now, self.config.memory), c.key))
        return a.Episode(row.id, row.started_at, row.last_at, row.turns, tuple(c.label for c in ranked))

    def episodes_json(self, limit: int) -> list[dict[str, Any]]:
        """GET /episodes: epizody od najnowszego z pojęciami od najsilniejszych."""
        out = []
        now = self.clock.wall()
        for row in self._guard(self.store.episodes, limit) or []:
            concepts = self._guard(self.store.concepts, list(row.keys)) or {}
            ranked = sorted(concepts.values(), key=lambda c: (-m.concept_strength(c, now, self.config.memory), c.key))
            out.append({"id": row.id, "started_at": row.started_at, "last_at": row.last_at, "turns": row.turns,
                        "concepts": [{"key": c.key, "label": c.label} for c in ranked]})
        return out

    def history(self, query: str | None) -> str:
        keys = None if not query else [k for k, _ in m.heuristic(query, self.config.memory).concepts]
        return a.history_text(self.episodes(MAX_HISTORY, keys=keys), self.clock.wall())

    def notes(self, *, offered: Sequence[str], remote: bool) -> list[str]:
        """Wiersze bloku kontekstu: bieżąca rozmowa, poprzednia (raz) i skrót stanu bez narzędzi (sekcja 12)."""
        now = self.clock.wall()
        lines: list[str] = []
        if self.current is not None:
            lines.append(a.conversation_line(self._episode(self.current), now))
        if self._report_previous and self._previous is not None:
            allowed = self.service.memory.allowed_for(remote)
            lines.append(a.previous_line(self._episode(self._previous), now, with_concepts=allowed))
            self._report_previous = False
        if "iris_status" not in offered:
            lines.append(a.status_line(self.status()))
        return lines

    # --- polecenia hosta: tryb ciszy i przypomnienia ---

    def command(self, text: str) -> str | None:
        """Tryb ciszy albo polecenie przypomnienia; None, gdy wypowiedź trafia dalej (spec, sekcje 8 i 9)."""
        quiet = a.parse_quiet(text)
        if quiet is not None:
            self.set_quiet(quiet)
            return a.QUIET_ON_TEXT if quiet else a.QUIET_OFF_TEXT
        now = self.clock.wall()
        cmd = a.parse_reminder(text, now)
        if cmd is None:
            return None
        log.info("polecenie przypomnienia: %s", cmd.kind)
        if cmd.kind == "list":
            return a.reminder_list_text([r.due_at for r in self.pending()], now)
        if cmd.kind == "cancel":
            return a.reminder_cancel_text(self.cancel_all())
        if cmd.kind == "bad":
            return cmd.reason
        assert cmd.due is not None
        return self.add(cmd.text, cmd.due, by="command")

    def set_quiet(self, on: bool) -> None:
        core = self.service._require_core()
        core.initiative.quiet = on
        self.service._persist([self.service._event("initiative.quiet", on=on)])

    def add(self, text: str, due: datetime, *, by: str) -> str:
        if len(self.pending()) >= self.config.initiative.max_reminders:
            return "Mam już za dużo przypomnień."
        reminder: Reminder | None = self._guard(self.store.add_reminder, due, text, by, self.clock.wall())
        if reminder is None:
            return m.STORE_FAILED_TEXT
        self.service._persist([self.service._event("reminder.set", id=reminder.id, due_at=reminder.due_at.isoformat(), by=by)])
        self._refresh_due()
        return a.reminder_set_text(due, self.clock.wall())

    def remind_tool(self, text: Any, when: Any) -> tuple[str, bool]:
        """Narzędzie `iris_remind`: (wynik, czy błąd)."""
        if not isinstance(text, str) or not isinstance(when, str) or not when.strip():
            return "Argumenty text i when muszą być tekstem.", True
        now = self.clock.wall()
        found = a.find_when(when, now)
        if found is None:
            return f"Nie rozumiem czasu: {when[:60]}. Podaj np. 'za 10 minut' albo 'jutro o 9'.", True
        cmd = a.reminder_command(text.strip().rstrip(".!?").strip(), found.due, now)
        if cmd.kind != "set":
            return cmd.reason, True
        reply = self.add(cmd.text, found.due, by="tool")
        return reply.replace("Dobrze, przypomnę", "Przypomnę"), not reply.startswith("Dobrze")

    def pending(self) -> list[Reminder]:
        return self._guard(self.store.reminders) or []

    def cancel_all(self) -> int:
        count = self._guard(self.store.clear_reminders) or 0
        if count:
            self.service._persist([self.service._event("reminder.cancel", count=count)])
        self._refresh_due()
        return count

    def cancel(self, reminder_id: int) -> bool:
        ok = bool(self._guard(self.store.delete_reminder, reminder_id))
        if ok:
            self.service._persist([self.service._event("reminder.cancel", count=1)])
        self._refresh_due()
        return ok

    # --- dostarczanie przypomnień (spec, sekcja 8) ---

    def _refresh_due(self) -> None:
        pending = self.pending()
        self._next_due = pending[0].due_at if pending else None

    def due_now(self) -> bool:
        return self._next_due is not None and self._next_due <= self.clock.wall() and not self._delivering

    async def deliver_due(self, deliver: Deliver) -> None:
        """Przypomnienia, których termin minął: na aktywne urządzenie albo (bez urządzenia) czekają na
        następną odpowiedź rozmowy. Po `reminder_keep_days` są usuwane."""
        if self._delivering:
            return
        self._delivering = True
        try:
            now = self.clock.wall()
            keep = timedelta(days=self.config.initiative.reminder_keep_days)
            for r in self._guard(self.store.reminders, due_before=now) or []:
                if r.id in self._inflight:
                    continue
                if now - r.due_at > keep:
                    self._guard(self.store.delete_reminder, r.id)
                    self.service._persist([self.service._event("reminder.missed", id=r.id)])
                    continue
                self._inflight.add(r.id)
                try:
                    channel = await deliver(a.reminder_say_text(r.text))
                finally:
                    self._inflight.discard(r.id)
                if channel is None:
                    break  # nie ma komu powiedzieć: reszta też czeka
                self._done(r, channel)
        finally:
            self._delivering = False
            self._refresh_due()

    def late_prefix(self) -> str:
        """Zaległe przypomnienia na początek odpowiedzi rozmowy (spec, sekcja 8); pusty tekst, gdy ich nie ma."""
        now = self.clock.wall()
        parts = []
        for r in self._guard(self.store.reminders, due_before=now) or []:
            if r.id in self._inflight:
                continue
            parts.append(a.reminder_late_text(r.text, r.due_at, now))
            self._done(r, "chat")
        self._refresh_due()
        return " ".join(parts)

    def _done(self, r: Reminder, channel: str) -> None:
        self._guard(self.store.delete_reminder, r.id)  # tekst znika po dostarczeniu
        self.service._persist([self.service._event("initiative.say", reason="reminder", channel=channel, id=r.id)])

    # --- raport stanu ---

    def status(self) -> a.Status:
        service = self.service
        core = service._require_core()
        now = self.clock.wall()
        snap = core.self_snapshot()["self"]
        devices = tuple(
            a.DeviceStatus(d["id"], d["active"], d["connected"], d["batt_pct"], d["link"])
            for d in service.devices()["devices"]
        )
        assistant = service.assistant
        if assistant is None:
            engine = "wyłączony"
        else:
            where = "zdalny" if assistant.engine.remote else "lokalny"
            engine = f"{assistant.cfg.engine}, model {assistant.cfg.model}, {where}"
        guard = self._guard
        latest = guard(self.store.episodes, 2) or []
        current = self._episode(latest[0]) if latest else None
        previous = self._episode(latest[1]) if len(latest) > 1 else None
        if current is not None and (now - current.last_at).total_seconds() > self.config.memory.episode_gap_s:
            current, previous = None, current  # ostatnia rozmowa już się skończyła
        return a.Status(
            now=now,
            uptime_s=self.clock.monotonic() - service._started,
            session=core.continuity.sessions,
            last_downtime_s=core.continuity.last_downtime_s,
            mode=snap["mode"],
            drives=tuple(snap["drives"]),
            devices=devices,
            voice=service.voice_status,
            llm=engine,
            concepts=guard(self.store.concept_count) or 0,
            links=guard(self.store.link_count) or 0,
            forgotten=guard(self.store.forgotten_count) or 0,
            episodes=guard(self.store.episode_count) or 0,
            current=current,
            previous=previous,
            reminders=tuple(r.due_at for r in self.pending()),
            quiet=core.initiative.quiet,
        )

    def tools(self, memory_tools: "TurnTools | None") -> "TurnBox":
        return TurnBox(self, memory_tools)


class TurnBox:
    """Narzędzia jednej tury: pamięć (host/api/memory.py), stan, rozmowy, przypomnienia i wyszukiwanie
    w internecie (ToolBox)."""

    def __init__(self, awareness: Awareness, memory_tools: "TurnTools | None") -> None:
        self.awareness = awareness
        self.memory_tools = memory_tools

    @property
    def recalled(self) -> list[str]:
        return self.memory_tools.recalled if self.memory_tools is not None else []

    def specs(self, *, remote: bool) -> list["ToolSpec"]:
        from host.brain.tools import HISTORY, REMIND, STATUS, WEB_SEARCH

        out = list(self.memory_tools.specs(remote=remote)) if self.memory_tools is not None else []
        if self.memory_tools is not None and self.awareness.service.memory.allowed_for(remote):
            out.append(HISTORY)  # zawiera pojęcia, więc jak iris_recall (spec, sekcja 12)
        out += [STATUS, REMIND]
        if self.awareness.service.search is not None:
            out.append(WEB_SEARCH)
        return out

    async def call(self, call: "ToolCall") -> "ToolResult":
        from host.brain.llm import ToolResult

        if call.name == "iris_status":
            return ToolResult(call.id, call.name, a.status_text(self.awareness.status()))
        if call.name == "iris_history":
            query = call.arguments.get("query")
            if query is not None and (not isinstance(query, str) or len(query) > MAX_HISTORY_QUERY):
                return ToolResult(call.id, call.name, "Argument query musi być tekstem (do 200 znaków).", is_error=True)
            return ToolResult(call.id, call.name, self.awareness.history(query))
        if call.name == "iris_remind":
            text, error = self.awareness.remind_tool(call.arguments.get("text"), call.arguments.get("when"))
            return ToolResult(call.id, call.name, text, is_error=error)
        if call.name == "iris_web_search":
            text, error = await self.web_search(call.arguments.get("query"))
            return ToolResult(call.id, call.name, text, is_error=error)
        if self.memory_tools is not None:
            return await self.memory_tools.call(call)
        return ToolResult(call.id, call.name, f"Nieznane narzędzie: {call.name}.", is_error=True)

    async def web_search(self, query: Any) -> tuple[str, bool]:
        """Wyszukiwanie dla modelu (spec, sekcja 12). Zapytanie i wyniki nie trafiają do zdarzeń ani logów."""
        from host.brain.search import MAX_QUERY, SENSITIVE, SearchError, format_results

        service = self.awareness.service
        if service.search is None:
            return "Wyszukiwanie jest wyłączone.", True
        if not isinstance(query, str) or not query.strip() or len(query) > MAX_QUERY:
            return f"Argument query musi być niepustym tekstem (do {MAX_QUERY} znaków).", True
        if m.is_sensitive(query, self.awareness.config.memory.sensitive_words):
            return SENSITIVE, True
        try:
            results = await service.search.search(query.strip())
        except SearchError as e:
            service._persist([service._event("web.search", ok=False, results=0)])
            log.warning("wyszukiwanie nie działa: %s", e)
            return f"Wyszukiwanie nie działa ({e}).", True
        service._persist([service._event("web.search", ok=True, results=len(results))])
        return format_results(results), False

    async def context(self, text: str, *, remote: bool) -> Sequence[str]:
        return [] if self.memory_tools is None else await self.memory_tools.context(text, remote=remote)

    def notes(self, *, offered: Sequence[str], remote: bool) -> Sequence[str]:
        return self.awareness.notes(offered=offered, remote=remote)
