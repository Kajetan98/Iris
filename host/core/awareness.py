"""Wiedza IRIS o sobie: czas w przypomnieniach, rozmowy (epizody), raport stanu, tryb ciszy.

Czyste funkcje bez bazy i bez LLM (docs/spec.md, sekcje 8, 9 i 12; ADR-0003). Zapis należy do host/store,
wykonanie do host/api.
"""

from __future__ import annotations

import re
from collections.abc import Sequence
from dataclasses import dataclass, field
from datetime import date, datetime, timedelta
from typing import Literal

from host.core.memory import plural

MONTHS = [
    "stycznia", "lutego", "marca", "kwietnia", "maja", "czerwca",
    "lipca", "sierpnia", "września", "października", "listopada", "grudnia",
]

MIN_REMINDER_S = 10
MAX_REMINDER_DAYS = 30
MIN_REMINDER_CHARS = 2
MAX_REMINDER_CHARS = 200

# ---- liczby i godziny słowami ---------------------------------------------------------------------------

_NUMBER_WORDS = {
    "jeden": 1, "jedna": 1, "jedną": 1, "jednego": 1, "dwa": 2, "dwie": 2, "trzy": 3, "cztery": 4, "pięć": 5,
    "sześć": 6, "siedem": 7, "osiem": 8, "dziewięć": 9, "dziesięć": 10, "piętnaście": 15, "dwadzieścia": 20,
    "trzydzieści": 30, "czterdzieści": 40, "czterdzieści pięć": 45, "pięćdziesiąt": 50,
}
_HOUR_WORDS = {
    "pierwszej": 1, "drugiej": 2, "trzeciej": 3, "czwartej": 4, "piątej": 5, "szóstej": 6, "siódmej": 7,
    "ósmej": 8, "dziewiątej": 9, "dziesiątej": 10, "jedenastej": 11, "dwunastej": 12, "trzynastej": 13,
    "czternastej": 14, "piętnastej": 15, "szesnastej": 16, "siedemnastej": 17, "osiemnastej": 18,
    "dziewiętnastej": 19, "dwudziestej": 20, "dwudziestej pierwszej": 21, "dwudziestej drugiej": 22,
    "dwudziestej trzeciej": 23,
}


def _alternatives(words: Sequence[str]) -> str:
    """Alternatywa regex, dłuższe frazy najpierw ("czterdzieści pięć" przed "czterdzieści")."""
    return "|".join(re.escape(w) for w in sorted(words, key=len, reverse=True))


_NUM = rf"(?:\d{{1,3}}|{_alternatives(list(_NUMBER_WORDS))})"
_UNIT = r"(?P<unit>sekund[ęy]?|minut[ęy]?|godzin[ęy]?|dni|dzień|tygodni[e]?|tydzień)"
_DAY = r"(?:dziś|dzisiaj|jutro|pojutrze)"
_HOUR = rf"(?:\d{{1,2}}|{_alternatives(list(_HOUR_WORDS))})"
_MINUTE = rf"(?:\d{{2}}|{_alternatives(list(_NUMBER_WORDS))})"

_RELATIVE = re.compile(
    rf"\bza\s+(?:(?P<half>pół\s+godziny)|(?P<quarter>kwadrans)|(?P<oneandhalf>półtorej\s+godziny)|"
    rf"(?:(?P<n>{_NUM})\s+)?{_UNIT})\b",
    re.IGNORECASE,
)
_ABSOLUTE = re.compile(
    rf"(?:\b(?P<day1>{_DAY})\s+)?\bo\s+(?:godzinie\s+)?(?P<h>{_HOUR})(?![\w])"
    rf"(?:(?:[:.]|\s+)(?P<m>{_MINUTE})(?![\w]))?(?:\s+(?P<day2>{_DAY})\b)?",
    re.IGNORECASE,
)
_UNIT_SECONDS = {"sekund": 1, "minut": 60, "godzin": 3600, "dni": 86400, "dzień": 86400, "tydzień": 604800,
                 "tygodni": 604800}


def _number(word: str) -> int:
    word = re.sub(r"\s+", " ", word.lower())
    return int(word) if word.isdigit() else _NUMBER_WORDS[word]


def _hour(word: str) -> int:
    word = re.sub(r"\s+", " ", word.lower())
    return int(word) if word.isdigit() else _HOUR_WORDS[word]


@dataclass(frozen=True)
class When:
    due: datetime
    start: int  # zakres określenia czasu w tekście
    end: int


def find_when(text: str, now: datetime) -> When | None:
    """Pierwsze określenie czasu w tekście ("za 10 minut", "jutro o 18:30"), liczone od `now` (czas lokalny).
    None, gdy tekst go nie zawiera albo godzina jest niepoprawna."""
    rel = _RELATIVE.search(text)
    ab = _ABSOLUTE.search(text)
    for match in sorted((m for m in (rel, ab) if m is not None), key=lambda m: m.start()):
        due = _relative(match, now) if match.re is _RELATIVE else _absolute(match, now)
        if due is not None:
            return When(due, match.start(), match.end())
    return None


def _relative(m: re.Match[str], now: datetime) -> datetime | None:
    if m.group("half"):
        return now + timedelta(minutes=30)
    if m.group("quarter"):
        return now + timedelta(minutes=15)
    if m.group("oneandhalf"):
        return now + timedelta(minutes=90)
    unit = m.group("unit").lower()
    base = next(v for k, v in _UNIT_SECONDS.items() if unit.startswith(k))
    n = _number(m.group("n")) if m.group("n") else 1
    return now + timedelta(seconds=n * base)


def _absolute(m: re.Match[str], now: datetime) -> datetime | None:
    hour = _hour(m.group("h"))
    minute = _number(m.group("m")) if m.group("m") else 0
    if not (0 <= hour <= 23 and 0 <= minute <= 59):
        return None
    day = (m.group("day1") or m.group("day2") or "").lower()
    offset = {"jutro": 1, "pojutrze": 2}.get(day, 0)
    due = now.replace(hour=hour, minute=minute, second=0, microsecond=0) + timedelta(days=offset)
    if not day and due <= now:
        due += timedelta(days=1)  # godzina bez dnia, która już minęła, to jutro
    return due


# ---- opisy dni i godzin ---------------------------------------------------------------------------------


def _local(dt: datetime, now: datetime) -> datetime:
    return dt.astimezone(now.tzinfo) if now.tzinfo is not None else dt


def day_label(dt: datetime, now: datetime) -> str:
    """"dziś", "wczoraj", "jutro", "3 dni temu" albo data, w strefie `now`."""
    d: date = _local(dt, now).date()
    diff = (d - now.date()).days
    named = {0: "dziś", -1: "wczoraj", -2: "przedwczoraj", 1: "jutro", 2: "pojutrze"}
    if diff in named:
        return named[diff]
    if -6 <= diff < 0:
        return f"{-diff} dni temu"
    label = f"{d.day} {MONTHS[d.month - 1]}"
    return label if d.year == now.year else f"{label} {d.year}"


def at_label(dt: datetime, now: datetime) -> str:
    """"dziś o 18:30"."""
    local = _local(dt, now)
    return f"{day_label(dt, now)} o {local.hour}:{local.minute:02d}"


def clock_label(dt: datetime, now: datetime) -> str:
    local = _local(dt, now)
    return f"{local.hour}:{local.minute:02d}"


def duration_label(seconds: float) -> str:
    """"2 h 5 min", "3 d 4 h", "mniej niż minuta"."""
    s = int(seconds)
    if s < 60:
        return "mniej niż minuta"
    minutes = s // 60
    if minutes < 60:
        return f"{minutes} min"
    hours, minutes = divmod(minutes, 60)
    if hours < 24:
        return f"{hours} h {minutes} min"
    days, hours = divmod(hours, 24)
    return f"{days} d {hours} h"


# ---- polecenia: przypomnienia i tryb ciszy --------------------------------------------------------------

_PREFIX = re.compile(r"^\s*(?:iris[\s,:]+)?przypomnij(?:\s+mi|\s+się)?\b[\s,]*", re.IGNORECASE)
_CONJUNCTION = re.compile(r"^(?:że|żeby|aby|abym|bym)\b[\s,]*", re.IGNORECASE)
_LIST = re.compile(
    r"^(?:iris[\s,:]+)?(?:jakie\s+mam\s+przypomnienia|moje\s+przypomnienia|pokaż\s+przypomnienia|"
    r"lista\s+przypomnień|czy\s+mam\s+(?:jakieś\s+)?przypomnienia)[\s?.!]*$",
    re.IGNORECASE,
)
_CANCEL = re.compile(
    r"^(?:iris[\s,:]+)?(?:usuń|anuluj|skasuj)\s+(?:wszystkie\s+|moje\s+)?przypomnienia[\s.!]*$", re.IGNORECASE
)
_QUIET_ON = re.compile(r"^(?:iris[\s,:]+)?(?:włącz\s+tryb\s+ciszy|tryb\s+ciszy|bądź\s+cicho)[\s.!]*$", re.IGNORECASE)
_QUIET_OFF = re.compile(r"^(?:iris[\s,:]+)?wyłącz\s+tryb\s+ciszy[\s.!]*$", re.IGNORECASE)


@dataclass(frozen=True)
class ReminderCommand:
    kind: Literal["set", "list", "cancel", "bad"]
    due: datetime | None = None
    text: str = ""
    reason: str = ""  # dla "bad": odpowiedź dla użytkownika


def parse_reminder(text: str, now: datetime, *, require_prefix: bool = True) -> ReminderCommand | None:
    """Polecenie przypomnienia albo None (wypowiedź trafia dalej, np. do LLM).

    `require_prefix=False` służy narzędziu `iris_remind`, które dostaje osobno treść i czas."""
    stripped = text.strip()
    if _LIST.match(stripped):
        return ReminderCommand("list")
    if _CANCEL.match(stripped):
        return ReminderCommand("cancel")
    prefix = _PREFIX.match(stripped)
    if require_prefix and prefix is None:
        return None
    when = find_when(stripped, now)
    if when is None:
        return None  # "przypomnij mi, jak się nazywa ..." to pytanie do LLM
    content = stripped[: when.start] + " " + stripped[when.end:]
    content = _PREFIX.sub("", content) if prefix is not None else content
    content = re.sub(r"\s+", " ", content).strip(" ,;:-")
    content = _CONJUNCTION.sub("", content).strip(" ,;:-")
    content = content.rstrip(".!?…").strip()
    return reminder_command(content, when.due, now)


def reminder_command(content: str, due: datetime, now: datetime) -> ReminderCommand:
    """Sprawdza treść i termin przypomnienia (spec, sekcja 9)."""
    if not (MIN_REMINDER_CHARS <= len(content) <= MAX_REMINDER_CHARS):
        return ReminderCommand("bad", reason="Powiedz, o czym przypomnieć, np.: przypomnij mi za 10 minut, że wyjąć pranie.")
    delta = (due - now).total_seconds()
    if delta < MIN_REMINDER_S or delta > MAX_REMINDER_DAYS * 86400:
        return ReminderCommand("bad", reason="Mogę przypomnieć najwcześniej za 10 sekund i najpóźniej za 30 dni.")
    return ReminderCommand("set", due, content)


def parse_quiet(text: str) -> bool | None:
    """True: włącz tryb ciszy, False: wyłącz, None: inna wypowiedź."""
    stripped = text.strip()
    if _QUIET_OFF.match(stripped):
        return False
    if _QUIET_ON.match(stripped):
        return True
    return None


def reminder_set_text(due: datetime, now: datetime) -> str:
    return f"Dobrze, przypomnę {at_label(due, now)}."


def reminder_list_text(dues: Sequence[datetime], now: datetime) -> str:
    if not dues:
        return "Nie masz przypomnień."
    word = plural(len(dues), "przypomnienie", "przypomnienia", "przypomnień")
    return f"Masz {len(dues)} {word}: {', '.join(at_label(d, now) for d in dues)}."


def reminder_cancel_text(count: int) -> str:
    return f"Usunięte przypomnienia: {count}." if count else "Nie masz przypomnień."


def reminder_say_text(text: str) -> str:
    """Tekst dostarczanego przypomnienia: "Przypomnienie o ..." albo "Przypomnienie: ..."."""
    sep = " " if text.lower().startswith("o ") else ": "
    return f"Przypomnienie{sep}{text}."


def reminder_late_text(text: str, due: datetime, now: datetime) -> str:
    sep = " " if text.lower().startswith("o ") else ": "
    return f"Zaległe przypomnienie z {clock_label(due, now) if day_label(due, now) == 'dziś' else at_label(due, now)}{sep}{text}."


QUIET_ON_TEXT = "Tryb ciszy włączony. Komunikaty o stanie urządzeń są wstrzymane, przypomnienia działają."
QUIET_OFF_TEXT = "Tryb ciszy wyłączony."


# ---- rozmowy (epizody) ----------------------------------------------------------------------------------


@dataclass(frozen=True)
class Episode:
    id: int
    started_at: datetime
    last_at: datetime
    turns: int
    labels: tuple[str, ...] = field(default=())  # pojęcia, od najsilniejszych


def continues(last: Episode | None, now: datetime, gap_s: float) -> bool:
    """Czy wypowiedź w chwili `now` przedłuża epizod `last` (spec, sekcja 9)."""
    return last is not None and (now - last.last_at).total_seconds() <= gap_s


def turns_text(n: int) -> str:
    return f"{n} {plural(n, 'wypowiedź', 'wypowiedzi', 'wypowiedzi')}"


MAX_EPISODE_LABELS = 6


def describe_episode(ep: Episode, now: datetime, *, with_concepts: bool) -> str:
    """"wczoraj o 18:20, 6 wypowiedzi, pojęcia: kawa, basen"."""
    out = f"{at_label(ep.started_at, now)}, {turns_text(ep.turns)}"
    if with_concepts and ep.labels:
        out += ", pojęcia: " + ", ".join(ep.labels[:MAX_EPISODE_LABELS])
    return out


def history_text(episodes: Sequence[Episode], now: datetime) -> str:
    if not episodes:
        return "Nie pamiętam takiej rozmowy."
    return "\n".join(describe_episode(e, now, with_concepts=True) for e in episodes)


# ---- raport stanu ---------------------------------------------------------------------------------------


@dataclass(frozen=True)
class DeviceStatus:
    id: str
    active: bool
    connected: bool
    batt_pct: float | None = None
    link: str | None = None


@dataclass(frozen=True)
class Status:
    """Dane raportu stanu (narzędzie `iris_status`), zebrane przez host/api."""

    now: datetime
    uptime_s: float
    session: int
    last_downtime_s: int
    mode: str
    drives: tuple[str, ...]
    devices: tuple[DeviceStatus, ...]
    voice: str  # disabled | ready | error
    llm: str  # np. "ollama, model bielik, lokalny"
    concepts: int
    links: int
    forgotten: int
    episodes: int
    current: Episode | None
    previous: Episode | None
    reminders: tuple[datetime, ...]
    quiet: bool


MODE_LABELS = {"nominal": "normalny", "saving": "oszczędzanie energii",
               "offline": "brak łączności z aktywnym urządzeniem"}
DRIVE_LABELS = {
    "battery_low": "niski poziom baterii urządzenia",
    "battery_critical": "krytycznie niski poziom baterii urządzenia",
    "link_lost": "utrata łączności z urządzeniem",
    "temp_high": "wysoka temperatura urządzenia",
    "long_silence": "długi czas bez rozmowy",
}
_VOICE = {"ready": "włączony", "disabled": "wyłączony", "error": "błąd ładowania modeli mowy"}
_LINK = {"ok": "sprawne", "lost": "utracone", "unknown": "nieznane"}


def _device_line(d: DeviceStatus) -> str:
    parts = ["aktywne" if d.active else "nieaktywne", "połączone" if d.connected else "niepołączone"]
    if d.batt_pct is not None:
        parts.append(f"bateria {d.batt_pct:g}%")
    if d.link is not None and d.connected:
        parts.append(f"łącze {_LINK.get(d.link, d.link)}")
    return f"{d.id} ({', '.join(parts)})"


def status_text(s: Status) -> str:
    """Raport stanu dla modelu: jeden wiersz na temat, tylko dane z hosta (spec, sekcja 12)."""
    restart = f"uruchomienie nr {s.session}"
    if s.session > 1:
        restart += f", przerwa przed nim: {duration_label(s.last_downtime_s)}"
    lines = [
        f"Czas działania: {duration_label(s.uptime_s)} ({restart}).",
        f"Tryb pracy: {MODE_LABELS.get(s.mode, s.mode)}. Aktywne potrzeby: "
        + (", ".join(DRIVE_LABELS.get(d, d) for d in s.drives) or "brak") + ".",
        "Urządzenia: " + ("; ".join(_device_line(d) for d in s.devices) or "żadne się jeszcze nie połączyło") + ".",
        f"Głos: {_VOICE.get(s.voice, s.voice)}. Model językowy: {s.llm}.",
        f"Pamięć: {s.concepts} {plural(s.concepts, 'pojęcie', 'pojęcia', 'pojęć')}, "
        f"{s.links} {plural(s.links, 'połączenie', 'połączenia', 'połączeń')}, zapomniane z czasem: {s.forgotten}.",
    ]
    talk = f"Rozmowy: {s.episodes} {plural(s.episodes, 'zapamiętana', 'zapamiętane', 'zapamiętanych')}"
    if s.current is not None:
        talk += f"; bieżąca od {clock_label(s.current.started_at, s.now)}, {turns_text(s.current.turns)}"
    if s.previous is not None:
        talk += f"; poprzednia {at_label(s.previous.started_at, s.now)}"
    lines.append(talk + ".")
    if s.reminders:
        lines.append(f"Przypomnienia: {len(s.reminders)}, najbliższe {at_label(min(s.reminders), s.now)}.")
    else:
        lines.append("Przypomnienia: brak.")
    lines.append(f"Tryb ciszy: {'włączony' if s.quiet else 'wyłączony'}.")
    return "\n".join(lines)


def status_line(s: Status) -> str:
    """Skrót raportu do bloku kontekstu, gdy model nie dostaje narzędzi."""
    return (
        f"IRIS: działa {duration_label(s.uptime_s)}, uruchomienie nr {s.session}, pamięta "
        f"{s.concepts} {plural(s.concepts, 'pojęcie', 'pojęcia', 'pojęć')} i "
        f"{s.episodes} {plural(s.episodes, 'rozmowę', 'rozmowy', 'rozmów')}, przypomnienia: {len(s.reminders)}"
    )


def conversation_line(current: Episode, now: datetime) -> str:
    return f"Rozmowa: od {clock_label(current.started_at, now)}, wypowiedź nr {current.turns}"


def previous_line(previous: Episode, now: datetime, *, with_concepts: bool) -> str:
    return "Poprzednia rozmowa: " + describe_episode(previous, now, with_concepts=with_concepts)


def initiative_text(drive: str, device: str, *, batt_pct: float | None, temp_c: float | None) -> str | None:
    """Stały komunikat o stanie urządzenia (spec, sekcja 8) albo None, gdy brak danych do niego."""
    if drive == "battery_low" and batt_pct is not None:
        return f"Bateria urządzenia {device} ma {batt_pct:g}%. Warto podłączyć je do ładowania."
    if drive == "battery_critical" and batt_pct is not None:
        return f"Bateria urządzenia {device} ma tylko {batt_pct:g}%. Podłącz je do ładowania."
    if drive == "temp_high" and temp_c is not None:
        return f"Urządzenie {device} ma wysoką temperaturę: {temp_c:g} °C."
    return None
