"""Silnik dla API zgodnych z OpenAI: DeepSeek, Kimi (Moonshot), OpenRouter, vLLM, llama.cpp, LM Studio
(docs/spec.md, sekcja 12, "Silniki zgodne z OpenAI"; ADR-0004).

`POST <base_url>/chat/completions`, z narzędziami, trybem myślenia (osobny model) i strumieniowaniem SSE.
Klucz pochodzi ze zmiennej środowiskowej i nie trafia do logów; treść rozmowy też nie.
"""

from __future__ import annotations

import asyncio
import json
import logging
import os
from collections.abc import Awaitable, Callable, Sequence
from typing import Any
from urllib.parse import urlparse

import httpx

from host.brain.llm import (
    FinishReason,
    LLMConfigError,
    LLMError,
    LLMReply,
    LLMToolsUnsupported,
    LLMUnavailable,
    Message,
    ToolCall,
    ToolSpec,
    Usage,
    with_retries,
)

log = logging.getLogger(__name__)

LOOPBACK_HOSTS = frozenset({"localhost", "127.0.0.1", "::1"})
MAX_ERROR_TEXT = 200
# Zmienne z kluczem według silnika; IRIS_LLM_API_KEY działa dla każdego (spec, sekcja 12).
KEY_VARIABLES = {"deepseek": ("DEEPSEEK_API_KEY",), "kimi": ("MOONSHOT_API_KEY",), "openai": ()}
COMMON_KEY_VARIABLE = "IRIS_LLM_API_KEY"

_FINISH: dict[str | None, FinishReason] = {
    "stop": "stop",
    "length": "length",
    "tool_calls": "tool_use",
    "function_call": "tool_use",
    "content_filter": "refusal",
}

OnText = Callable[[str], Awaitable[None]]


def api_key(engine: str, env: dict[str, str] | None = None) -> str | None:
    env = dict(os.environ) if env is None else env
    for name in (*KEY_VARIABLES.get(engine, ()), COMMON_KEY_VARIABLE):
        value = env.get(name, "").strip()
        if value:
            return value
    return None


class OpenAICompatEngine:
    supports_tools = True
    supports_stream = True
    supports_thinking = True

    def __init__(
        self,
        model: str,
        *,
        base_url: str,
        provider: str = "openai",
        key: str | None = None,
        timeout_s: float = 30.0,
        retries: int = 1,
        temperature: float | None = None,
        thinking_model: str | None = None,
        thinking_extra_tokens: int = 6000,
        thinking_timeout_s: float = 120.0,
        client: httpx.AsyncClient | None = None,
        sleep: Callable[[float], Awaitable[None]] = asyncio.sleep,
    ) -> None:
        self.model = model
        self.provider = provider
        self._url = base_url.rstrip("/") + "/chat/completions"
        self._host = urlparse(base_url).hostname or ""
        self._key = key
        self._timeout = timeout_s
        self._retries = retries
        self._temperature = temperature
        self._thinking_model = thinking_model
        self._thinking_extra = thinking_extra_tokens
        self._thinking_timeout = thinking_timeout_s
        self._sleep = sleep
        self._client = client
        self._owns_client = client is None

    @property
    def remote(self) -> bool:
        return self._host not in LOOPBACK_HOSTS

    async def aclose(self) -> None:
        if self._client is not None and self._owns_client:
            await self._client.aclose()
            self._client = None

    async def complete(
        self,
        system: str,
        messages: Sequence[Message],
        *,
        max_tokens: int,
        tools: Sequence[ToolSpec] = (),
        allow_calls: bool = True,
        thinking: bool = False,
        on_text: OnText | None = None,
    ) -> LLMReply:
        if self.remote and not self._key:
            names = " albo ".join((*KEY_VARIABLES.get(self.provider, ()), COMMON_KEY_VARIABLE))
            raise LLMConfigError(f"brak klucza API (ustaw zmienną środowiskową {names})")
        chat: list[dict[str, Any]] = [{"role": "system", "content": system}]
        for m in messages:
            chat.extend(_messages(m))
        payload: dict[str, Any] = {
            "model": (self._thinking_model or self.model) if thinking else self.model,
            "messages": chat,
            "max_tokens": max_tokens + (self._thinking_extra if thinking else 0),
        }
        if self._temperature is not None:
            payload["temperature"] = self._temperature
        if tools:
            # Definicje zostają także po ostatniej rundzie: historia tury zawiera wywołania narzędzi.
            payload["tools"] = [
                {"type": "function", "function": {"name": t.name, "description": t.description, "parameters": t.parameters}}
                for t in tools
            ]
            if not allow_calls:
                payload["tool_choice"] = "none"
        timeout = self._thinking_timeout if thinking else self._timeout
        if on_text is not None:
            payload["stream"] = True
            emitted = [False]

            async def stream() -> LLMReply:
                return await self._stream(payload, timeout, on_text, emitted)

            # Ponowienie po wypowiedzianym fragmencie powtórzyłoby go użytkownikowi, więc wtedy bez ponowień.
            return await with_retries(stream, self._retries, sleep=self._sleep)
        return await with_retries(lambda: self._post(payload, timeout), self._retries, sleep=self._sleep)

    # --- bez strumienia ---

    def _headers(self) -> dict[str, str]:
        headers = {"content-type": "application/json"}
        if self._key:
            headers["authorization"] = f"Bearer {self._key}"
        return headers

    def _http(self) -> httpx.AsyncClient:
        if self._client is None:
            self._client = httpx.AsyncClient()
        return self._client

    async def _post(self, payload: dict[str, Any], timeout: float) -> LLMReply:
        try:
            response = await self._http().post(self._url, json=payload, headers=self._headers(), timeout=timeout)
        except httpx.TimeoutException:
            raise LLMUnavailable(f"limit czasu {timeout:g} s") from None
        except httpx.TransportError as e:
            raise LLMUnavailable(f"brak połączenia z {self._host}: {type(e).__name__}") from None
        log.debug("%s %s -> %d", self.provider, self._url, response.status_code)  # bez treści
        self._check(response.status_code, _error_text(response), payload)
        try:
            data = response.json()
            choice = data["choices"][0]
            message = choice["message"]
        except (ValueError, KeyError, IndexError, TypeError):
            raise LLMError(f"niepoprawna odpowiedź {self.provider}") from None
        text = message.get("content") or ""
        if not isinstance(text, str):
            raise LLMError(f"niepoprawna odpowiedź {self.provider}")
        calls = _tool_calls(message.get("tool_calls"))
        usage = data.get("usage") if isinstance(data.get("usage"), dict) else {}
        return self._reply(text, choice.get("finish_reason"), calls, str(data.get("model") or payload["model"]),
                           usage, raw=message if calls else None)

    def _check(self, status: int, error: str, payload: dict[str, Any]) -> None:
        if status in (401, 403, 404):
            raise LLMConfigError(f"{self.provider} zwróciło {status} (klucz, model {payload['model']!r} albo adres): {error}")
        if status == 429 or status >= 500:
            raise LLMUnavailable(f"{self.provider} zwróciło {status}: {error}")
        if status == 400 and "tools" in payload and "tool" in error.lower():
            raise LLMToolsUnsupported(f"model {payload['model']!r} nie obsługuje narzędzi")
        if status != 200:
            raise LLMError(f"{self.provider} zwróciło {status}: {error}")

    def _reply(self, text: str, reason: Any, calls: tuple[ToolCall, ...], model: str, usage: dict[str, Any],
               raw: Any) -> LLMReply:
        finish: FinishReason = _FINISH.get(reason if isinstance(reason, str) else None, "other")
        if calls:
            finish = "tool_use"
        return LLMReply(
            text=text,
            finish=finish,
            model=model,
            usage=Usage(_count(usage.get("prompt_tokens")), _count(usage.get("completion_tokens"))),
            tool_calls=calls,
            raw=raw,
        )

    # --- strumień SSE ---

    async def _stream(self, payload: dict[str, Any], timeout: float, on_text: OnText, emitted: list[bool]) -> LLMReply:
        text: list[str] = []
        reasoning: list[str] = []
        parts: dict[int, dict[str, Any]] = {}  # wywołania narzędzi składane z fragmentów po `index`
        reason: Any = None
        model = payload["model"]
        usage: dict[str, Any] = {}
        try:
            async with self._http().stream("POST", self._url, json=payload, headers=self._headers(), timeout=timeout) as response:
                if response.status_code != 200:
                    await response.aread()
                    self._check(response.status_code, _error_text(response), payload)
                async for line in response.aiter_lines():
                    if not line.startswith("data:"):
                        continue
                    data = line[5:].strip()
                    if data == "[DONE]":
                        break
                    try:
                        chunk = json.loads(data)
                    except ValueError:
                        continue
                    if not isinstance(chunk, dict):
                        continue
                    model = str(chunk.get("model") or model)
                    if isinstance(chunk.get("usage"), dict):
                        usage = chunk["usage"]
                    choices = chunk.get("choices") or []
                    if not choices or not isinstance(choices[0], dict):
                        continue
                    choice = choices[0]
                    reason = choice.get("finish_reason") or reason
                    delta = choice.get("delta") or {}
                    if isinstance(delta.get("reasoning_content"), str):
                        reasoning.append(delta["reasoning_content"])
                    for item in delta.get("tool_calls") or []:
                        if isinstance(item, dict):
                            _merge_call(parts, item)
                    piece = delta.get("content")
                    if isinstance(piece, str) and piece:
                        text.append(piece)
                        emitted[0] = True
                        await on_text(piece)
        except httpx.TimeoutException:
            raise (LLMError if emitted[0] else LLMUnavailable)(f"limit czasu {timeout:g} s") from None
        except httpx.TransportError as e:
            raise (LLMError if emitted[0] else LLMUnavailable)(f"przerwane połączenie z {self._host}: {type(e).__name__}") from None
        calls = tuple(_call_from_parts(i, p) for i, p in sorted(parts.items()) if isinstance(p.get("name"), str))
        full = "".join(text)
        raw = None
        if calls:
            raw = {
                "role": "assistant",
                "content": full or None,
                "tool_calls": [
                    {"id": c.id, "type": "function", "function": {"name": c.name, "arguments": parts[i].get("arguments", "")}}
                    for i, c in zip(sorted(parts), calls)
                ],
            }
            if reasoning:
                raw["reasoning_content"] = "".join(reasoning)
        return self._reply(full, reason, calls, model, usage, raw)


def _merge_call(parts: dict[int, dict[str, Any]], item: dict[str, Any]) -> None:
    index = item.get("index", len(parts))
    part = parts.setdefault(index if isinstance(index, int) else len(parts), {})
    if isinstance(item.get("id"), str):
        part["id"] = item["id"]
    fn = item.get("function") or {}
    if isinstance(fn.get("name"), str):
        part["name"] = part.get("name", "") + fn["name"]
    if isinstance(fn.get("arguments"), str):
        part["arguments"] = part.get("arguments", "") + fn["arguments"]


def _call_from_parts(i: int, part: dict[str, Any]) -> ToolCall:
    return ToolCall(str(part.get("id") or f"call_{i}"), part["name"], _arguments(part.get("arguments")))


def _arguments(raw: Any) -> dict[str, Any]:
    if isinstance(raw, dict):
        return raw
    if isinstance(raw, str) and raw.strip():
        try:
            value = json.loads(raw)
        except ValueError:
            return {}
        return value if isinstance(value, dict) else {}
    return {}


def _messages(m: Message) -> list[dict[str, Any]]:
    """Wiadomość w formacie chat/completions: wyniki narzędzi jako role `tool` z `tool_call_id`,
    odpowiedź z wywołaniami odsyłana bez zmian (`raw`, także z `reasoning_content`)."""
    if m.tool_results:
        return [{"role": "tool", "tool_call_id": r.call_id, "content": r.content} for r in m.tool_results]
    if m.role == "assistant" and isinstance(m.raw, dict):
        return [m.raw]
    out: dict[str, Any] = {"role": m.role, "content": m.content}
    if m.tool_calls:
        out["tool_calls"] = [
            {"id": c.id, "type": "function", "function": {"name": c.name, "arguments": json.dumps(c.arguments, ensure_ascii=False)}}
            for c in m.tool_calls
        ]
    return [out]


def _tool_calls(raw: Any) -> tuple[ToolCall, ...]:
    if not isinstance(raw, list):
        return ()
    calls = []
    for i, item in enumerate(raw):
        fn = item.get("function") if isinstance(item, dict) else None
        if not isinstance(fn, dict) or not isinstance(fn.get("name"), str):
            continue
        calls.append(ToolCall(str(item.get("id") or f"call_{i}"), fn["name"], _arguments(fn.get("arguments"))))
    return tuple(calls)


def _count(value: Any) -> int | None:
    return value if isinstance(value, int) and not isinstance(value, bool) else None


def _error_text(response: httpx.Response) -> str:
    try:
        body = response.json()
        error = body.get("error") if isinstance(body, dict) else None
        text = error.get("message") if isinstance(error, dict) else error
    except (ValueError, AttributeError):
        text = None
    if not isinstance(text, str):
        try:
            text = response.text
        except Exception:  # noqa: BLE001 - treść błędu jest tylko pomocnicza
            text = ""
    return text[:MAX_ERROR_TEXT] or "brak opisu"
