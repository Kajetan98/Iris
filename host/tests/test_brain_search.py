"""Wyszukiwanie w internecie (spec, sekcja 12, "Wyszukiwanie w internecie"; ADR-0004)."""

from __future__ import annotations

import asyncio
import logging

import httpx
import pytest

from host.api.service import HostService
from host.brain import Assistant
from host.brain.llm import LLMReply, ToolCall, Usage
from host.brain.search import (
    BRAVE_URL,
    HEADER,
    NO_RESULTS,
    SENSITIVE,
    BraveSearch,
    SearchError,
    SearchResult,
    build_search,
    format_results,
    parse_results,
)
from host.brain.tools import WEB_SEARCH
from host.core.clock import ManualClock
from host.core.config import Config, LLMConfig, SearchConfig
from host.store import Store
from host.tests.test_api_awareness import T0, ToolEngine

BRAVE = {
    "web": {
        "results": [
            {"title": "Pogoda <strong>Kraków</strong>", "url": "https://www.pogoda.example.pl/krakow",
             "description": "Jutro &amp; pojutrze: <b>słonecznie</b>,\n do 20 stopni."},
            {"title": "", "url": "https://pusty.example"},
            {"title": "Bez opisu", "url": "https://opis.example/a"},
            "śmieć",
        ]
    }
}


def brave(handler, **cfg):
    client = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    return BraveSearch(SearchConfig(engine="brave", **cfg), "BSA-klucz", client=client)


def test_request_parameters_and_parsing():
    seen = []

    def handler(request):
        seen.append(request)
        return httpx.Response(200, json=BRAVE)

    results = asyncio.run(brave(handler, max_results=3).search("pogoda Kraków"))
    req = seen[0]
    assert str(req.url).startswith(BRAVE_URL)
    assert dict(req.url.params) == {"q": "pogoda Kraków", "count": "3", "search_lang": "pl"}
    assert req.headers["x-subscription-token"] == "BSA-klucz"
    assert results == [
        SearchResult("Pogoda Kraków", "Jutro & pojutrze: słonecznie, do 20 stopni.", "https://www.pogoda.example.pl/krakow"),
        SearchResult("Bez opisu", "", "https://opis.example/a"),
    ]


def test_format_results():
    long = "a" * 400
    text = format_results([SearchResult("T", "Opis.", "https://www.onet.pl/x"), SearchResult("U", long, "https://b.example")])
    lines = text.split("\n")
    assert lines[0] == HEADER
    assert lines[1] == "1. T: Opis. (onet.pl)"
    assert lines[2].startswith("2. U: a") and lines[2].endswith("… (b.example)")
    assert len(lines[2]) == len("2. U: ") + 300 + len(" (b.example)")
    assert format_results([]) == NO_RESULTS
    assert format_results([SearchResult("Sam tytuł", "", "https://c.example")]).endswith("1. Sam tytuł (c.example)")


@pytest.mark.parametrize("body", [{}, {"web": {}}, {"web": {"results": "x"}}, []])
def test_unexpected_body_gives_no_results(body):
    assert parse_results(body, 5) == []


@pytest.mark.parametrize(
    "response,match",
    [(httpx.Response(401, json={}), "401"), (httpx.Response(429, json={}), "429"),
     (httpx.Response(200, content=b"<html>"), "JSON"), (httpx.ConnectError("x"), "połączenia"),
     (httpx.ReadTimeout("x"), "limit czasu")],
)
def test_errors_are_search_errors(response, match):
    def handler(request):
        if isinstance(response, Exception):
            raise response
        return response

    with pytest.raises(SearchError, match=match):
        asyncio.run(brave(handler).search("pogoda"))


def test_build_search_needs_engine_and_key(caplog):
    assert build_search(SearchConfig(), {"BRAVE_API_KEY": "k"}) is None
    with caplog.at_level(logging.WARNING):
        assert build_search(SearchConfig(engine="brave"), {}) is None
    assert "BRAVE_API_KEY" in caplog.text
    s = build_search(SearchConfig(engine="brave"), {"BRAVE_API_KEY": " k "})
    assert isinstance(s, BraveSearch) and s._key == "k"


# --- narzędzie iris_web_search w turze rozmowy ---


class FakeSearch:
    def __init__(self, results=(), error=None):
        self.results, self.error = list(results), error
        self.queries = []

    async def search(self, query):
        self.queries.append(query)
        if self.error:
            raise self.error
        return self.results


def make(engine, search):
    clock = ManualClock(wall=T0)
    cfg = Config.model_validate({"memory": {"infer": "never"}})
    store = Store(clock=clock, memory=cfg.memory)
    service = HostService(cfg, clock, store, assistant=Assistant(engine, LLMConfig(engine="ollama", model="m")),
                          search=search)
    service.start()
    return service, store


def search_call(query):
    return LLMReply("", "tool_use", "scripted", Usage(1, 1), (ToolCall("s1", "iris_web_search", {"query": query}),))


def tool_result(engine):
    return engine.chat_calls[-1][1][-1].tool_results[0]


def test_tool_is_offered_only_with_search():
    engine = ToolEngine(["Dobrze."])
    service, _ = make(engine, None)
    asyncio.run(service.chat("Cześć"))
    assert WEB_SEARCH.name not in engine.offered[0]
    engine = ToolEngine(["Dobrze."])
    service, _ = make(engine, FakeSearch())
    asyncio.run(service.chat("Cześć"))
    assert WEB_SEARCH.name in engine.offered[0]


def test_tool_returns_formatted_results_and_logs_event_without_content(caplog):
    search = FakeSearch([SearchResult("Mecz", "Wygrana 2:1.", "https://sport.example/m")])
    engine = ToolEngine([search_call("wynik meczu Wisły"), "Według sport.example Wisła wygrała."])
    service, store = make(engine, search)
    with caplog.at_level(logging.DEBUG):
        reply = asyncio.run(service.chat("Jak zagrała Wisła?"))
    assert reply["text"] == "Według sport.example Wisła wygrała."
    assert search.queries == ["wynik meczu Wisły"]
    result = tool_result(engine)
    assert not result.is_error and result.content == f"{HEADER}\n1. Mecz: Wygrana 2:1. (sport.example)"
    assert [e.data for e in store.events(types=["web.search"])] == [{"ok": True, "results": 1}]
    assert "Wisły" not in caplog.text and "Wygrana" not in caplog.text


def test_sensitive_query_is_not_sent():
    search = FakeSearch()
    engine = ToolEngine([search_call("leki na moją chorobę"), "Nie wyszukam tego."])
    service, store = make(engine, search)
    asyncio.run(service.chat("Poszukaj"))
    assert search.queries == []
    assert tool_result(engine).is_error and tool_result(engine).content == SENSITIVE
    assert store.events(types=["web.search"]) == []


@pytest.mark.parametrize("query", ["", "   ", "x" * 201, 5])
def test_invalid_query_is_an_error_result(query):
    search = FakeSearch()
    engine = ToolEngine([search_call(query), "Nie wiem."])
    service, _ = make(engine, search)
    asyncio.run(service.chat("Poszukaj"))
    assert search.queries == [] and tool_result(engine).is_error


def test_search_failure_is_an_error_result_and_event():
    engine = ToolEngine([search_call("pogoda"), "Wyszukiwanie nie działa."])
    service, store = make(engine, FakeSearch(error=SearchError("odpowiedź 503")))
    asyncio.run(service.chat("Jaka pogoda?"))
    result = tool_result(engine)
    assert result.is_error and result.content == "Wyszukiwanie nie działa (odpowiedź 503)."
    assert [e.data for e in store.events(types=["web.search"])] == [{"ok": False, "results": 0}]
