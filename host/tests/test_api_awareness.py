"""Wiedza o sobie w hoście (docs/spec.md, sekcje 8, 9, 10 i 12; ADR-0003): rozmowy, przypomnienia,
tryb ciszy, komunikaty o stanie urządzenia, narzędzia iris_status, iris_history i iris_remind."""

from __future__ import annotations

import asyncio
import json
from datetime import datetime, timedelta, timezone

from host.api.main import create_app
from host.api.service import HostService
from host.brain import Assistant
from host.brain.llm import LLMReply, ToolCall, Usage
from host.core.clock import ManualClock
from host.core.config import Config, LLMConfig
from host.store import Store
from host.tests.brain_helpers import ScriptedEngine
from host.tests.helpers import local_client
from host.tests.test_api_service import FakeWS, frame, settle
from host.tests.test_brain_voice import FakeSTT, FakeTTS

T0 = datetime(2026, 12, 16, 17, 5, tzinfo=timezone.utc)
LLM_CFG = LLMConfig.model_validate({"engine": "ollama", "model": "m"})
run = asyncio.run


class ToolEngine(ScriptedEngine):
    supports_tools = True

    def __init__(self, replies, *, remote=False):
        super().__init__(replies, remote=remote)
        self.offered = []

    async def complete(self, system, messages, *, max_tokens, tools=(), allow_calls=True):
        self.offered.append([t.name for t in tools] if allow_calls else [])
        return await super().complete(system, messages, max_tokens=max_tokens)


def call(name, **args):
    return LLMReply("", "tool_use", "scripted", Usage(1, 1), (ToolCall("c1", name, args),))


def make(replies=("Dobrze.",), *, engine=None, voice=False, remote=False, **config):
    clock = ManualClock(wall=T0)
    # Pojęcia z wypowiedzi wyciąga heurystyka: zapytania silnika to tylko tury rozmowy.
    config.setdefault("memory", {"infer": "never"})
    cfg = Config.model_validate({"api": {"ack_timeout_s": 0.2}, "brain": {"audio": {"serialize_playback": False}}, **config})
    store = Store(clock=clock, memory=cfg.memory)
    engine = engine or ScriptedEngine(replies, remote=remote)
    kw = {"stt": FakeSTT(), "tts": FakeTTS()} if voice else {}
    service = HostService(cfg, clock, store, assistant=Assistant(engine, LLM_CFG), **kw)
    service.start()
    return service, engine, clock, store


def chat(service, text):
    async def go():
        reply = await service.chat(text)
        await service.memory.drain()
        return reply

    return run(go())


def events(store, type_):
    return [e.data for e in store.events(types=[type_])]


def context(engine, i=-1):
    return engine.chat_calls[i][1][-1].content


async def connect(service, device="laptop", has=("display",)):
    ws = FakeWS()
    task = asyncio.create_task(service.serve_connection(ws, device=device))
    await settle()
    ws.feed_text(frame("device.caps", {"has": list(has)}))
    await settle()
    return ws, task


def actions(ws, type_):
    return [json.loads(t)["body"] for t in ws.sent if json.loads(t)["type"] == type_]


# ---- rozmowy (epizody) ------------------------------------------------------------------------------------


def test_turns_make_episodes_with_learned_concepts():
    service, engine, clock, store = make(["Dobrze."])
    chat(service, "zapamiętaj, że lampa stoi w salonie")
    chat(service, "Jak się masz?")
    assert "Rozmowa: od 17:05, wypowiedź nr 2" in context(engine)
    clock.advance(3600)  # dłużej niż episode_gap_s: nowa rozmowa
    chat(service, "Co słychać?")
    ctx = context(engine)
    assert "Poprzednia rozmowa: dziś o 17:05, 2 wypowiedzi, pojęcia: lampa, salonie, stoi" in ctx
    assert "Rozmowa: od 18:05, wypowiedź nr 1" in ctx
    chat(service, "A teraz?")
    assert "Poprzednia rozmowa" not in context(engine)  # tylko w pierwszej turze nowej rozmowy
    rows = store.episodes(10)
    assert [r.turns for r in rows] == [2, 2] and set(rows[1].keys) == {"lamp", "salon", "sto"}


def test_previous_conversation_concepts_follow_the_memory_policy():
    service, engine, clock, _ = make(["Dobrze."], remote=True)
    chat(service, "zapamiętaj, że lampa stoi w salonie")
    clock.advance(3600)
    chat(service, "Co słychać?")
    ctx = context(engine)
    assert "Poprzednia rozmowa: dziś o 17:05, 1 wypowiedź" in ctx and "lampa" not in ctx


def test_forget_all_clears_conversations():
    service, _, _, store = make()
    chat(service, "zapamiętaj, że lampa stoi w salonie")
    chat(service, "zapomnij wszystko")
    chat(service, "tak")
    assert store.episode_count() == 0


# ---- narzędzia ----------------------------------------------------------------------------------------------


def test_status_tool_reports_host_data():
    engine = ToolEngine([call("iris_status"), "Działam od chwili."])
    service, _, clock, store = make(engine=engine)
    chat(service, "zapamiętaj, że lampa stoi w salonie")
    clock.advance(125)
    assert chat(service, "Jak długo działasz?")["text"] == "Działam od chwili."
    result = engine.calls[1][1][-1].tool_results[0].content
    assert result.startswith("Czas działania: 2 min (uruchomienie nr 1).")
    assert "Pamięć: 3 pojęcia, 3 połączenia, zapomniane z czasem: 0." in result
    assert "Rozmowy: 1 zapamiętana; bieżąca od 17:05, 2 wypowiedzi." in result
    assert "Model językowy: ollama, model m, lokalny." in result and "Tryb ciszy: wyłączony." in result
    assert "IRIS:" not in context(engine, 0)  # z narzędziem stanu skrót nie trafia do bloku kontekstu


def test_without_tools_the_context_has_a_status_line():
    service, engine, _, _ = make(["Dobrze."])
    chat(service, "Kim jesteś?")
    assert "IRIS: działa mniej niż minuta, uruchomienie nr 1, pamięta 0 pojęć i 1 rozmowę, przypomnienia: 0" in context(engine)


def test_history_tool_lists_conversations_by_topic():
    engine = ToolEngine([call("iris_history", query="basen"), "Rozmawialiśmy o basenie wczoraj.", call("iris_history"), "Dobrze."])
    service, _, clock, _ = make(engine=engine)
    chat(service, "zapamiętaj, że w piątki chodzę na basen")
    clock.advance(86400)
    chat(service, "Kiedy mówiłem o basenie?")
    assert engine.calls[1][1][-1].tool_results[0].content == "wczoraj o 17:05, 1 wypowiedź, pojęcia: basen, chodzę, piątki"
    chat(service, "O czym rozmawialiśmy?")
    history = [c for c in engine.calls if c[1][-1].tool_results][-1][1][-1].tool_results[0].content
    assert history.splitlines()[0].startswith("dziś o 17:05, 2 wypowiedzi")


def test_remind_tool_sets_a_reminder():
    engine = ToolEngine([call("iris_remind", text="wyjąć pranie", when="za 10 minut"), "Przypomnę.",
                         call("iris_remind", text="x y", when="kiedyś"), "Nie rozumiem."])
    service, _, _, store = make(engine=engine)
    chat(service, "Daj znać za 10 minut, że trzeba wyjąć pranie")
    assert engine.calls[1][1][-1].tool_results[0].content == "Przypomnę dziś o 17:15."
    assert [(r.text, r.by) for r in store.reminders()] == [("wyjąć pranie", "tool")]
    assert events(store, "reminder.set")[0]["by"] == "tool"
    chat(service, "Daj znać kiedyś")
    bad = engine.calls[3][1][-1].tool_results[0]
    assert bad.is_error and bad.content.startswith("Nie rozumiem czasu: kiedyś.")


# ---- polecenia hosta --------------------------------------------------------------------------------------


def test_reminder_commands_work_without_the_llm():
    service, engine, _, store = make()
    r = chat(service, "Przypomnij mi za 10 minut, że wyjąć pranie.")
    assert (r["text"], r["model"]) == ("Dobrze, przypomnę dziś o 17:15.", None)
    chat(service, "przypomnij mi jutro o 9 o fryzjerze")
    assert chat(service, "jakie mam przypomnienia?")["text"] == "Masz 2 przypomnienia: dziś o 17:15, jutro o 9:00."
    assert chat(service, "Przypomnij mi za 5 sekund test")["text"].startswith("Mogę przypomnieć najwcześniej")
    assert chat(service, "usuń przypomnienia")["text"] == "Usunięte przypomnienia: 2."
    assert store.reminders() == [] and engine.chat_calls == []
    # Bez określenia czasu "przypomnij mi" to pytanie do LLM.
    chat(service, "Przypomnij mi, jak się nazywa stolica Francji")
    assert len(engine.chat_calls) == 1
    # Zdarzenia nie zawierają treści przypomnienia.
    assert all("pranie" not in json.dumps(e.data) for e in store.events())


def test_quiet_mode_commands():
    service, _, _, store = make()
    assert chat(service, "Włącz tryb ciszy.")["text"].startswith("Tryb ciszy włączony.")
    assert service.core.initiative.quiet and events(store, "initiative.quiet") == [{"on": True}]
    assert chat(service, "wyłącz tryb ciszy")["text"] == "Tryb ciszy wyłączony."
    assert not service.core.initiative.quiet


# ---- dostarczanie -----------------------------------------------------------------------------------------


def test_due_reminder_goes_to_a_display_device_and_is_deleted():
    async def scenario():
        service, _, clock, store = make()
        ws, task = await connect(service)
        await service.chat("Przypomnij mi za 10 minut, że wyjąć pranie")
        clock.advance(599)
        service.tick()
        await settle()
        assert actions(ws, "display") == []
        clock.advance(2)
        service.tick()
        await settle(30)
        ws.disconnect()
        await task
        return actions(ws, "display"), store

    shown, store = run(scenario())
    assert shown == [{"turn": "i1", "kind": "reply", "text": "Przypomnienie: wyjąć pranie.", "truncated": False}]
    assert store.reminders() == []
    assert events(store, "initiative.say") == [{"reason": "reminder", "channel": "display", "id": 1}]


def test_due_reminder_is_spoken_on_a_voice_device():
    async def scenario():
        service, _, clock, store = make(voice=True)
        ws, task = await connect(service, has=("mic", "speaker", "display"))
        await service.chat("przypomnij mi za kwadrans o herbacie")
        clock.advance(15 * 60)
        service.tick()
        for _ in range(300):
            if actions(ws, "speak"):
                break
            await asyncio.sleep(0.01)
        speak = next(json.loads(t) for t in ws.sent if json.loads(t)["type"] == "speak")
        ws.feed_text(frame("speak", {"ref": speak["id"], "ok": True}, t="ack"))
        await asyncio.gather(*list(service._background), return_exceptions=True)
        ws.disconnect()
        await task
        return ws, store

    ws, store = run(scenario())
    assert actions(ws, "display")[0]["text"] == "Przypomnienie o herbacie." and ws.sent_bytes
    assert [a["audio_id"] for a in actions(ws, "speak")] == [1]
    assert events(store, "initiative.say")[0]["channel"] == "voice" and store.reminders() == []


def test_reminder_without_a_device_waits_for_the_next_reply_and_expires_later():
    service, engine, clock, store = make(["Dzień dobry."])
    chat(service, "Przypomnij mi za 10 minut, że wyjąć pranie")
    clock.advance(3600)
    run(service.awareness.deliver_due(service._say_initiative))
    assert len(store.reminders()) == 1  # nie było komu powiedzieć
    reply = chat(service, "Dzień dobry")
    assert reply["text"] == "Zaległe przypomnienie z 17:15: wyjąć pranie. Dzień dobry."
    assert store.reminders() == [] and events(store, "initiative.say")[-1]["channel"] == "chat"
    chat(service, "przypomnij mi za 10 minut o czymś")
    clock.advance(8 * 86400)
    run(service.awareness.deliver_due(service._say_initiative))
    assert store.reminders() == [] and events(store, "reminder.missed") == [{"id": 2}]


def test_low_battery_announcement_respects_the_gate_and_quiet_mode():
    async def scenario(quiet=False, announce=True):
        service, _, clock, store = make(initiative={"max_per_hour": 1, "quiet": quiet, "announce": announce})
        ws, task = await connect(service, device="hermes")
        for _ in range(2):  # wejście w battery_low dwa razy: druga zgoda przekracza limit
            for _ in range(12):
                ws.feed_text(frame("body.heartbeat", {"batt_pct": 15, "link_rssi": -58}))
                await settle()
                clock.advance(1)
                service.tick()
            for _ in range(32):
                ws.feed_text(frame("body.heartbeat", {"batt_pct": 30, "link_rssi": -58}))
                await settle()
                clock.advance(1)
                service.tick()
        await settle(30)
        ws.disconnect()
        await task
        return [a["text"] for a in actions(ws, "display")], events(store, "initiative.say")

    shown, said = run(scenario())
    assert shown == ["Bateria urządzenia hermes ma 15%. Warto podłączyć je do ładowania."]
    assert said == [{"reason": "battery_low", "channel": "display"}]
    assert run(scenario(quiet=True)) == ([], [])
    assert run(scenario(announce=False)) == ([], [])


# ---- REST -------------------------------------------------------------------------------------------------


def test_rest_reminders_and_episodes(tmp_path, monkeypatch):
    monkeypatch.delenv("IRIS_TOKEN", raising=False)
    app = create_app(Config.model_validate({"store": {"path": str(tmp_path / "iris.db")}}))
    with local_client(app) as client:
        client.app.state.service.memory.teach("lampa stoi w salonie")
        service = client.app.state.service
        run(service.chat("przypomnij mi za godzinę o praniu"))
        body = client.get("/reminders").json()["reminders"]
        assert [(r["text"], r["by"]) for r in body] == [("o praniu", "command")]
        assert client.delete(f"/reminders/{body[0]['id']}").status_code == 204
        assert client.delete(f"/reminders/{body[0]['id']}").status_code == 404
        assert client.delete("/reminders").status_code == 204
        episodes = client.get("/episodes", params={"limit": 5}).json()["episodes"]
        assert len(episodes) == 1 and episodes[0]["turns"] == 1
        assert client.get("/episodes", params={"limit": 0}).status_code == 422
