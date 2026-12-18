"""Silnik zgodny z OpenAI: DeepSeek, Kimi, dowolny adres (spec, sekcja 12; ADR-0004)."""

import asyncio
import json
import logging

import httpx
import pytest

from host.brain import build_engine
from host.brain.llm import (
    LLMConfigError,
    LLMError,
    LLMToolsUnsupported,
    LLMUnavailable,
    Message,
    ToolCall,
    ToolResult,
    ToolSpec,
)
from host.brain.openai_compat import OpenAICompatEngine, api_key
from host.core.config import LLMConfig

URL = "https://api.example.com/v1"
TOOL = ToolSpec("iris_status", "Stan.", {"type": "object", "properties": {}})


def completion(content="Jest 14:05.", finish="stop", tool_calls=None, **message):
    msg = {"role": "assistant", "content": content, **message}
    if tool_calls is not None:
        msg["tool_calls"] = tool_calls
    return {
        "model": "deepseek-test",
        "choices": [{"index": 0, "message": msg, "finish_reason": finish}],
        "usage": {"prompt_tokens": 40, "completion_tokens": 6},
    }


def sse(*chunks, done=True):
    lines = [f"data: {json.dumps(c, ensure_ascii=False)}\n\n" for c in chunks]
    if done:
        lines.append("data: [DONE]\n\n")
    return "".join(lines).encode()


def delta(finish=None, **d):
    return {"model": "deepseek-test", "choices": [{"index": 0, "delta": d, "finish_reason": finish}]}


class Recorder:
    def __init__(self, *responses):
        self.responses = list(responses)
        self.requests = []

    def __call__(self, request):
        self.requests.append(request)
        item = self.responses.pop(0) if len(self.responses) > 1 else self.responses[0]
        if isinstance(item, Exception):
            raise item
        return item

    def body(self, i=-1):
        return json.loads(self.requests[i].content)


def engine(handler, base_url=URL, key="sk-test", **kw):
    sleeps = []

    async def fake_sleep(s):
        sleeps.append(s)

    client = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    return OpenAICompatEngine("deepseek-test", base_url=base_url, provider="deepseek", key=key, client=client,
                              sleep=fake_sleep, **kw), sleeps


def ask(eng, messages=None, **kw):
    msgs = messages or [Message("user", "Która godzina?")]
    return asyncio.run(eng.complete("SYSTEM", msgs, max_tokens=50, **kw))


def test_plain_completion_request_and_reply():
    rec = Recorder(httpx.Response(200, json=completion()))
    eng, _ = engine(rec, temperature=0.3)
    reply = ask(eng)
    req = rec.requests[0]
    assert str(req.url) == URL + "/chat/completions"
    assert req.headers["authorization"] == "Bearer sk-test"
    body = rec.body()
    assert body == {
        "model": "deepseek-test",
        "messages": [{"role": "system", "content": "SYSTEM"}, {"role": "user", "content": "Która godzina?"}],
        "max_tokens": 50,
        "temperature": 0.3,
    }
    assert (reply.text, reply.finish, reply.model) == ("Jest 14:05.", "stop", "deepseek-test")
    assert (reply.usage.input_tokens, reply.usage.output_tokens) == (40, 6)


@pytest.mark.parametrize(
    "reason,finish",
    [("stop", "stop"), ("length", "length"), ("content_filter", "refusal"), ("insufficient_system_resource", "other"), (None, "other")],
)
def test_finish_reason_mapping(reason, finish):
    eng, _ = engine(Recorder(httpx.Response(200, json=completion(finish=reason))))
    assert ask(eng).finish == finish


def test_tool_calls_round_trip_and_raw_echo():
    calls = [{"id": "call_1", "type": "function", "function": {"name": "iris_status", "arguments": "{}"}}]
    first = completion(content=None, finish="tool_calls", tool_calls=calls, reasoning_content="tok myślenia")
    rec = Recorder(httpx.Response(200, json=first), httpx.Response(200, json=completion("Działam.")))
    eng, _ = engine(rec)
    reply = ask(eng, tools=[TOOL])
    assert reply.finish == "tool_use"
    assert reply.tool_calls == (ToolCall("call_1", "iris_status", {}),)
    assert rec.body(0)["tools"] == [
        {"type": "function", "function": {"name": "iris_status", "description": "Stan.", "parameters": {"type": "object", "properties": {}}}}
    ]
    assert "tool_choice" not in rec.body(0)
    history = [
        Message("user", "Jak się masz?"),
        Message("assistant", reply.text, tool_calls=reply.tool_calls, raw=reply.raw),
        Message("user", "", tool_results=(ToolResult("call_1", "iris_status", "Działa od 5 minut."),)),
    ]
    ask(eng, history, tools=[TOOL], allow_calls=False)
    body = rec.body(1)
    assert body["tool_choice"] == "none"
    # Odpowiedź z wywołaniem wraca bez zmian, także z reasoning_content (wymaga tego DeepSeek).
    assert body["messages"][2] == first["choices"][0]["message"]
    assert body["messages"][3] == {"role": "tool", "tool_call_id": "call_1", "content": "Działa od 5 minut."}


def test_tool_call_without_raw_is_serialized():
    rec = Recorder(httpx.Response(200, json=completion()))
    eng, _ = engine(rec)
    msgs = [Message("assistant", "", tool_calls=(ToolCall("c1", "iris_recall", {"query": "pies"}),))]
    ask(eng, msgs)
    sent = rec.body()["messages"][1]
    assert sent["tool_calls"][0]["function"] == {"name": "iris_recall", "arguments": '{"query": "pies"}'}


@pytest.mark.parametrize("arguments", ["nie json", "[1, 2]", ""])
def test_malformed_tool_arguments_become_empty(arguments):
    calls = [{"id": "c", "type": "function", "function": {"name": "iris_status", "arguments": arguments}}]
    eng, _ = engine(Recorder(httpx.Response(200, json=completion(None, "tool_calls", calls))))
    assert ask(eng, tools=[TOOL]).tool_calls == (ToolCall("c", "iris_status", {}),)


def test_thinking_switches_model_tokens_and_timeout():
    seen = []

    def handler(request):
        seen.append(request.extensions["timeout"]["read"])
        return httpx.Response(200, json=completion())

    rec = Recorder(httpx.Response(200, json=completion()))
    eng, _ = engine(lambda r: (rec(r), handler(r))[1], thinking_model="deepseek-think",
                    thinking_extra_tokens=1000, timeout_s=10, thinking_timeout_s=90)
    ask(eng)
    ask(eng, thinking=True)
    assert (rec.body(0)["model"], rec.body(0)["max_tokens"]) == ("deepseek-test", 50)
    assert (rec.body(1)["model"], rec.body(1)["max_tokens"]) == ("deepseek-think", 1050)
    assert seen == [10, 90]


def test_thinking_without_thinking_model_keeps_model():
    rec = Recorder(httpx.Response(200, json=completion()))
    eng, _ = engine(rec)
    ask(eng, thinking=True)
    assert rec.body()["model"] == "deepseek-test"


@pytest.mark.parametrize("status", [401, 403, 404])
def test_auth_and_model_errors_are_config_errors(status):
    rec = Recorder(httpx.Response(status, json={"error": {"message": "Authentication Fails"}}))
    eng, sleeps = engine(rec)
    with pytest.raises(LLMConfigError, match="Authentication Fails"):
        ask(eng)
    assert len(rec.requests) == 1 and sleeps == []


@pytest.mark.parametrize("status", [429, 500, 503])
def test_retryable_status_then_success(status):
    rec = Recorder(httpx.Response(status, json={"error": {"message": "busy"}}), httpx.Response(200, json=completion()))
    eng, sleeps = engine(rec, retries=1)
    assert ask(eng).text == "Jest 14:05."
    assert sleeps == [0.5]


def test_retries_exhausted_and_transport_errors_are_unavailable():
    eng, _ = engine(Recorder(httpx.ConnectError("odmowa")), retries=1)
    with pytest.raises(LLMUnavailable):
        ask(eng)
    eng, _ = engine(Recorder(httpx.ReadTimeout("czas")), retries=0)
    with pytest.raises(LLMUnavailable, match="limit czasu"):
        ask(eng)


def test_400_about_tools_is_tools_unsupported():
    rec = Recorder(httpx.Response(400, json={"error": {"message": "This model does not support tool calls"}}))
    eng, _ = engine(rec)
    with pytest.raises(LLMToolsUnsupported):
        ask(eng, tools=[TOOL])
    with pytest.raises(LLMError) as info:
        ask(eng)  # bez narzędzi ta sama odpowiedź to zwykły błąd
    assert not isinstance(info.value, LLMToolsUnsupported)


@pytest.mark.parametrize("body", [{"choices": []}, {"nic": 1}, {"choices": [{"message": {"content": 5}}]}])
def test_malformed_response_is_llm_error(body):
    eng, _ = engine(Recorder(httpx.Response(200, json=body)))
    with pytest.raises(LLMError):
        ask(eng)


def test_remote_engine_without_key_is_config_error_and_local_works_without_key():
    rec = Recorder(httpx.Response(200, json=completion()))
    eng, _ = engine(rec, key=None)
    with pytest.raises(LLMConfigError, match="DEEPSEEK_API_KEY"):
        ask(eng)
    assert rec.requests == []
    local, _ = engine(rec, base_url="http://127.0.0.1:8080/v1", key=None)
    assert not local.remote
    assert ask(local).text == "Jest 14:05."
    assert "authorization" not in rec.requests[0].headers


def test_api_key_variables():
    assert api_key("deepseek", {"DEEPSEEK_API_KEY": " a ", "IRIS_LLM_API_KEY": "b"}) == "a"
    assert api_key("kimi", {"DEEPSEEK_API_KEY": "a", "IRIS_LLM_API_KEY": "b"}) == "b"
    assert api_key("kimi", {"MOONSHOT_API_KEY": "m"}) == "m"
    assert api_key("openai", {"OPENAI_API_KEY": "x"}) is None


def test_stream_emits_text_and_assembles_reply():
    chunks = sse(
        delta(role="assistant", content=""),
        delta(reasoning_content="myślę"),
        delta(content="Jest "),
        delta(content="14:05. Coś"),
        delta(content=" jeszcze?", finish="stop"),
        {"model": "deepseek-test", "choices": [], "usage": {"prompt_tokens": 9, "completion_tokens": 3}},
    )
    rec = Recorder(httpx.Response(200, content=chunks, headers={"content-type": "text/event-stream"}))
    eng, _ = engine(rec)
    pieces = []

    async def on_text(piece):
        pieces.append(piece)

    reply = ask(eng, on_text=on_text)
    assert rec.body()["stream"] is True
    assert pieces == ["Jest ", "14:05. Coś", " jeszcze?"]
    assert (reply.text, reply.finish, reply.usage.input_tokens, reply.raw) == ("Jest 14:05. Coś jeszcze?", "stop", 9, None)


def test_stream_assembles_tool_calls_by_index():
    chunks = sse(
        delta(content="Sprawdzam."),
        delta(reasoning_content="trzeba sprawdzić"),
        delta(tool_calls=[{"index": 0, "id": "call_a", "type": "function", "function": {"name": "iris_rec", "arguments": ""}}]),
        delta(tool_calls=[{"index": 0, "function": {"name": "all", "arguments": '{"query": '}}]),
        delta(tool_calls=[{"index": 1, "id": "call_b", "function": {"name": "iris_status", "arguments": "{}"}}]),
        delta(tool_calls=[{"index": 0, "function": {"arguments": '"pies"}'}}], finish="tool_calls"),
    )
    eng, _ = engine(Recorder(httpx.Response(200, content=chunks)))

    async def on_text(piece):
        pass

    reply = ask(eng, tools=[TOOL], on_text=on_text)
    assert reply.finish == "tool_use"
    assert reply.tool_calls == (ToolCall("call_a", "iris_recall", {"query": "pies"}), ToolCall("call_b", "iris_status", {}))
    assert reply.raw == {
        "role": "assistant",
        "content": "Sprawdzam.",
        "tool_calls": [
            {"id": "call_a", "type": "function", "function": {"name": "iris_recall", "arguments": '{"query": "pies"}'}},
            {"id": "call_b", "type": "function", "function": {"name": "iris_status", "arguments": "{}"}},
        ],
        "reasoning_content": "trzeba sprawdzić",
    }


def test_stream_error_status_maps_like_plain_request():
    rec = Recorder(httpx.Response(401, json={"error": {"message": "zły klucz"}}))
    eng, _ = engine(rec)

    async def on_text(piece):
        pass

    with pytest.raises(LLMConfigError, match="zły klucz"):
        ask(eng, on_text=on_text)


def test_stream_broken_after_text_is_not_retried():
    class Broken(httpx.AsyncByteStream):
        async def __aiter__(self):
            yield sse(delta(content="Pierwsze zdanie. "), done=False)
            raise httpx.ReadError("przerwane")

    rec = Recorder(httpx.Response(200, stream=Broken()))
    eng, sleeps = engine(rec, retries=2)
    pieces = []

    async def on_text(piece):
        pieces.append(piece)

    with pytest.raises(LLMError) as info:
        ask(eng, on_text=on_text)
    assert not isinstance(info.value, LLMUnavailable)
    assert pieces == ["Pierwsze zdanie. "] and len(rec.requests) == 1 and sleeps == []


def test_stream_broken_before_text_is_retried():
    class Broken(httpx.AsyncByteStream):
        async def __aiter__(self):
            raise httpx.ReadError("przerwane")
            yield b""  # pragma: no cover

    rec = Recorder(httpx.Response(200, stream=Broken()), httpx.Response(200, content=sse(delta(content="Tak.", finish="stop"))))
    eng, sleeps = engine(rec, retries=1)

    async def on_text(piece):
        pass

    assert ask(eng, on_text=on_text).text == "Tak."
    assert sleeps == [0.5]


def test_conversation_and_key_never_reach_logs(caplog):
    caplog.set_level(logging.DEBUG)
    rec = Recorder(httpx.Response(500, json={"error": {"message": "awaria"}}), httpx.Response(200, json=completion("Tajna odpowiedź.")))
    eng, _ = engine(rec, retries=1)
    ask(eng, [Message("user", "Tajne pytanie")])
    assert "Tajne pytanie" not in caplog.text
    assert "Tajna odpowiedź" not in caplog.text
    assert "sk-test" not in caplog.text


def test_build_engine_for_providers(monkeypatch):
    monkeypatch.setenv("DEEPSEEK_API_KEY", "sk-ds")
    monkeypatch.setenv("MOONSHOT_API_KEY", "sk-kimi")
    ds = build_engine(LLMConfig(engine="deepseek", model="deepseek-x", thinking_model="deepseek-y"))
    kimi = build_engine(LLMConfig(engine="kimi", model="kimi-x"))
    other = build_engine(LLMConfig(engine="openai", model="m", base_url="http://localhost:8080/v1"))
    assert isinstance(ds, OpenAICompatEngine) and ds._url == "https://api.deepseek.com/chat/completions"
    assert (ds._key, ds._thinking_model, ds.remote) == ("sk-ds", "deepseek-y", True)
    assert kimi._url == "https://api.moonshot.ai/v1/chat/completions" and kimi._key == "sk-kimi"
    assert not other.remote
    for e in (ds, kimi, other):
        asyncio.run(e.aclose())
