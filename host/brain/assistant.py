"""Fasada rozmowy: historia, kontekst, polityka pamięci, narzędzia i wywołanie silnika."""

from __future__ import annotations

import asyncio
import logging
import re
from collections.abc import Awaitable, Callable, Sequence
from dataclasses import dataclass
from datetime import datetime
from typing import Any

from host.brain.llm import (
    LLMEngine,
    LLMError,
    LLMRefusal,
    LLMReply,
    LLMToolsUnsupported,
    Message,
    ToolCall,
    ToolResult,
    ToolSpec,
    Usage,
)
from host.brain.prompt import SYSTEM_PROMPT, clean_for_speech, render_user_turn
from host.brain.tools import RECALL, ToolBox
from host.core.config import LLMConfig

log = logging.getLogger(__name__)

# Tryb myślenia na żądanie (spec, sekcja 12): wypowiedź zaczyna się od jednej z fraz.
_THINK = re.compile(
    r"^\s*(?:iris[\s,:]+)?(?:zastanów\s+się|pomyśl\s+dobrze|pomyśl\s+dokładnie|przemyśl|rozważ)\b", re.IGNORECASE
)
# Koniec zdania: znak końca z odstępem po nim albo koniec wiersza; skróty nie kończą zdania.
_ABBREVIATIONS = frozenset({"np", "m.in", "itd", "itp", "tzw", "dr", "ok", "godz", "ul", "tj", "por", "wg", "nr", "zob", "ds"})
OnSentence = Callable[[str], Awaitable[None]]


def wants_thinking(text: str) -> bool:
    """Czy wypowiedź prosi o tryb myślenia ("zastanów się ...", "pomyśl dobrze ...")."""
    return _THINK.match(text) is not None


class SentenceSplitter:
    """Dzieli tekst przychodzący kawałkami na zdania (spec, sekcja 12, "Strumieniowanie")."""

    def __init__(self) -> None:
        self._buf = ""

    def feed(self, piece: str) -> list[str]:
        self._buf += piece
        out: list[str] = []
        start = 0
        i = 0
        while i < len(self._buf):
            ch = self._buf[i]
            end = None
            if ch == "\n":
                end = i + 1
            elif ch in ".!?…" and i + 1 < len(self._buf) and self._buf[i + 1].isspace():
                word = self._buf[start:i].rsplit(None, 1)[-1].lower() if self._buf[start:i].strip() else ""
                if not (ch == "." and (word in _ABBREVIATIONS or word.isdigit())):
                    end = i + 1
            if end is not None:
                sentence = self._buf[start:end].strip()
                if sentence:
                    out.append(sentence)
                start = end
            i += 1
        self._buf = self._buf[start:]
        return out

    def flush(self) -> list[str]:
        rest, self._buf = self._buf.strip(), ""
        return [rest] if rest else []


@dataclass(frozen=True)
class Answer:
    text: str
    truncated: bool  # silnik uciął odpowiedź na max_tokens
    model: str
    usage: Usage
    tool_rounds: int = 0  # ile dodatkowych zapytań do silnika zajęły narzędzia


class Assistant:
    def __init__(self, engine: LLMEngine, cfg: LLMConfig) -> None:
        self.engine = engine
        self.cfg = cfg
        self._history: list[Message] = []
        self._lock = asyncio.Lock()
        # Model, który odrzucił narzędzia, do końca sesji dostaje pamięć w bloku kontekstu (spec, sekcja 12).
        self._tools_ok = bool(getattr(engine, "supports_tools", False))

    @property
    def history(self) -> list[Message]:
        return list(self._history)

    def reset(self) -> None:
        self._history.clear()

    async def aclose(self) -> None:
        await self.engine.aclose()

    async def ask(
        self,
        text: str,
        *,
        state: dict[str, Any],
        now: datetime | None = None,
        tools: ToolBox | None = None,
        on_sentence: OnSentence | None = None,
    ) -> Answer:
        """Odpowiedź na wypowiedź. `state` to wynik HostCore.prompt_slice(), `tools` to narzędzia pamięci
        tej tury (bez nich model nie dostaje pamięci).

        Rzuca LLMError (w tym LLMUnavailable, LLMRefusal); historia zmienia się tylko po sukcesie.
        Do historii trafia tylko wypowiedź i końcowa odpowiedź, bez wywołań i wyników narzędzi.

        `on_sentence` dostaje odpowiedź zdanie po zdaniu (oczyszczone do mowy): w trakcie generowania, gdy silnik
        strumieniuje (`brain.llm.stream`), inaczej po całej odpowiedzi. Odpowiedź to wtedy wszystkie zdania,
        także te z rund zakończonych wywołaniem narzędzia (spec, sekcja 12).
        """
        text = text.strip()
        if not text:
            raise ValueError("pusta wypowiedź")
        remote = self.engine.remote
        thinking = bool(getattr(self.engine, "supports_thinking", False)) and (
            self.cfg.thinking == "always" or (self.cfg.thinking == "on_request" and wants_thinking(text))
        )
        stream = on_sentence is not None and self.cfg.stream and bool(getattr(self.engine, "supports_stream", False))
        spoken: list[str] = []
        splitter = SentenceSplitter()

        async def emit(sentences: list[str]) -> None:
            for sentence in sentences:
                cleaned = clean_for_speech(sentence)
                if cleaned and on_sentence is not None:
                    spoken.append(cleaned)
                    await on_sentence(cleaned)

        async def on_text(piece: str) -> None:
            await emit(splitter.feed(piece))

        streamed = on_text if stream else None
        async with self._lock:
            specs = self._specs(tools, remote)
            memory = await self._context(tools, text, specs, remote)
            notes = self._notes(tools, specs, remote)
            messages = [*self._history, Message("user", render_user_turn(text, state, now, memory, notes))]
            rounds = 0
            while True:
                offer = specs if rounds < self.cfg.max_tool_rounds else []
                try:
                    # Po ostatniej rundzie definicje zostają (API wymaga ich przy blokach narzędzi
                    # w historii), ale silnik dostaje zakaz wywołań.
                    reply = await self._complete(
                        messages, offer or (specs if rounds else []), final=not offer, thinking=thinking, on_text=streamed
                    )
                    if stream:
                        await emit(splitter.flush())  # reszta rundy, także przed wywołaniem narzędzia
                except LLMToolsUnsupported:
                    log.info("model nie obsługuje narzędzi, pamięć trafi do bloku kontekstu")
                    self._tools_ok = False
                    specs = []
                    memory = await self._context(tools, text, specs, remote)
                    notes = self._notes(tools, specs, remote)
                    messages = [*self._history, Message("user", render_user_turn(text, state, now, memory, notes))]
                    continue
                if reply.finish == "tool_use" and reply.tool_calls and offer and tools is not None:
                    results = [await _run(tools, c, offer) for c in reply.tool_calls]
                    messages += [
                        Message("assistant", reply.text, tool_calls=reply.tool_calls, raw=reply.raw),
                        Message("user", "", tool_results=tuple(results)),
                    ]
                    rounds += 1
                    continue
                break
            if reply.finish == "refusal":
                raise LLMRefusal("silnik odmówił odpowiedzi")
            if on_sentence is not None and not stream:
                await emit([*splitter.feed(reply.text), *splitter.flush()])
            answer = " ".join(spoken) if on_sentence is not None else clean_for_speech(reply.text)
            if not answer:
                raise LLMError("silnik zwrócił pustą odpowiedź")
            if reply.finish == "length":
                log.warning("odpowiedź ucięta na max_tokens=%d", self.cfg.max_tokens)
            self._remember(text, answer)
            return Answer(answer, reply.finish == "length", reply.model, reply.usage, rounds)

    def _specs(self, tools: ToolBox | None, remote: bool) -> list[ToolSpec]:
        if tools is None or not self.cfg.tools or not self._tools_ok or self.cfg.max_tool_rounds == 0:
            return []
        return list(tools.specs(remote=remote))

    async def _context(
        self, tools: ToolBox | None, text: str, specs: Sequence[ToolSpec], remote: bool
    ) -> Sequence[str]:
        """Pojęcia w bloku kontekstu, gdy model nie dostaje `iris_recall`."""
        if tools is None or any(s.name == RECALL.name for s in specs):
            return ()
        return await tools.context(text, remote=remote)

    @staticmethod
    def _notes(tools: ToolBox | None, specs: Sequence[ToolSpec], remote: bool) -> Sequence[str]:
        notes = getattr(tools, "notes", None)  # skrzynka bez notatek (np. starsze testy) nic nie dokleja
        return () if notes is None else notes(offered=[s.name for s in specs], remote=remote)

    async def _complete(
        self, messages: list[Message], tools: Sequence[ToolSpec], *, final: bool = False, thinking: bool = False,
        on_text: Callable[[str], Awaitable[None]] | None = None,
    ) -> LLMReply:
        # Dodatkowe argumenty tylko wtedy, gdy są potrzebne: prostsze silniki (i atrapy w testach) ich nie znają.
        extra: dict[str, Any] = {}
        if tools:
            extra.update(tools=tools, allow_calls=not final)
        if thinking:
            extra["thinking"] = True
        if on_text is not None:
            extra["on_text"] = on_text
        return await self.engine.complete(SYSTEM_PROMPT, messages, max_tokens=self.cfg.max_tokens, **extra)  # type: ignore[call-arg]

    def _remember(self, user_text: str, answer: str) -> None:
        # W historii tylko czysta wypowiedź: kontekst dotyczy jednej tury i szybko się starzeje.
        self._history += [Message("user", user_text), Message("assistant", answer)]
        keep = self.cfg.history_turns * 2
        self._history = self._history[-keep:] if keep else []


async def _run(tools: ToolBox, call: ToolCall, offered: Sequence[ToolSpec]) -> ToolResult:
    """Wywołanie narzędzia; nieoferowane narzędzie i wyjątek dają wynik z błędem, tura trwa dalej."""
    if call.name not in {s.name for s in offered}:
        return ToolResult(call.id, call.name, f"Nieznane narzędzie: {call.name}.", is_error=True)
    try:
        return await tools.call(call)
    except Exception:  # noqa: BLE001 - narzędzie nie może przerwać rozmowy
        log.exception("błąd narzędzia %s", call.name)
        return ToolResult(call.id, call.name, "Błąd narzędzia.", is_error=True)
