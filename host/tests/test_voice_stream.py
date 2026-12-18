"""Odpowiedź mówiona zdanie po zdaniu (docs/spec.md, sekcja 12, "Strumieniowanie"; ADR-0004)."""

from __future__ import annotations

import asyncio
from datetime import datetime, timedelta, timezone

import pytest

from host.api.service import ChatDisabled, HostService
from host.brain import Assistant
from host.brain.llm import LLMError
from host.brain.speech import SpeechError
from host.brain.voice import VoicePipeline
from host.core.clock import ManualClock
from host.core.config import AudioConfig, Config, LLMConfig
from host.store import Store
from host.tests.audio_helpers import header, opus_packets
from host.tests.brain_helpers import ScriptedEngine
from host.tests.test_api_devices import actions, caps_frame, connect
from host.tests.test_api_voice import say, until
from host.tests.test_brain_voice import FakeSTT, FakeTTS, feed

run = asyncio.run
T0 = datetime(2026, 12, 18, 10, 0, tzinfo=timezone.utc)


class StreamRig:
    """Potok z `respond_stream`: odpowiedź to lista fragmentów oddawanych z przerwą."""

    def __init__(self, chunks, *, audio=None, tts=None, error=None, gap=0.02):
        self.chunks, self.error, self.gap = list(chunks), error, gap
        self.events = []
        self.captions = []

        async def respond(text):
            raise AssertionError("tura strumieniowa nie używa respond")

        async def respond_stream(text, on_sentence):
            for chunk in self.chunks:
                self.events.append(("chunk", chunk))
                await on_sentence(chunk)
                await asyncio.sleep(self.gap)
            if self.error is not None:
                raise self.error
            self.events.append(("done", None))
            return " ".join(self.chunks)

        async def send_frame(frame):
            await asyncio.sleep(0)
            self.events.append(("frame", header(frame)[1]))

        async def announce(audio_id):
            self.events.append(("speak", audio_id))

        async def replying(text, truncated):
            self.captions.append((text, truncated))

        async def fake_sleep(seconds):
            pass

        self.pipeline = VoicePipeline(
            stt=FakeSTT(), tts=tts or FakeTTS(), respond=respond, send_frame=send_frame, announce=announce,
            audio=audio or AudioConfig(), sleep=fake_sleep, replying=replying, respond_stream=respond_stream,
        )

    def utter(self):
        feed(self.pipeline, 7, opus_packets(440, 1.0), ())
        return run(self.pipeline.on_utterance_end(7, 1000))

    def speaks(self):
        return [e[1] for e in self.events if e[0] == "speak"]


def test_first_sentence_is_spoken_before_the_reply_ends():
    rig = StreamRig(["Pierwsze zdanie.", "Drugie zdanie.", "Trzecie."])
    turn = rig.utter()
    assert rig.speaks() == [1, 2, 3]
    first_speak = rig.events.index(("speak", 1))
    assert first_speak < rig.events.index(("done", None))
    # ramki każdego zdania mają własne audio_id i idą przed jego speak
    frames = [e[1] for e in rig.events if e[0] == "frame"]
    assert sorted(set(frames)) == [1, 2, 3] and frames == sorted(frames)
    assert rig.captions == [
        ("Pierwsze zdanie.", False),
        ("Pierwsze zdanie. Drugie zdanie.", False),
        ("Pierwsze zdanie. Drugie zdanie. Trzecie.", False),
    ]
    assert turn.reply == "Pierwsze zdanie. Drugie zdanie. Trzecie."
    assert (turn.spoken.audio_id, turn.spoken.sentences, turn.spoken.shortened) == (3, 3, False)
    assert turn.spoken.duration_s == pytest.approx(3.0, abs=0.05)


def test_speech_limit_counts_for_the_whole_reply():
    rig = StreamRig(["Raz.", "Dwa.", "Trzy.", "Cztery."], audio=AudioConfig(max_speech_s=2.5))
    turn = rig.utter()
    assert rig.speaks() == [1, 2]
    assert rig.captions == [("Raz.", False), ("Raz. Dwa.", False), ("Raz. Dwa.", True)]
    assert turn.spoken.shortened and turn.spoken.sentences == 2
    assert turn.reply == "Raz. Dwa. Trzy. Cztery."  # odpowiedź tury jest pełna, mowa skrócona


def test_long_first_sentence_is_cut_to_the_limit():
    tts = FakeTTS(by_text={"Bardzo długie zdanie.": 4.0})
    rig = StreamRig(["Bardzo długie zdanie.", "Dalej."], audio=AudioConfig(max_speech_s=2.0), tts=tts)
    turn = rig.utter()
    assert rig.speaks() == [1]
    assert rig.captions == [("Bardzo długie zdanie.", True)]
    assert turn.spoken.duration_s == pytest.approx(2.0, abs=0.05)


def test_reply_error_after_a_sentence_keeps_what_was_said():
    rig = StreamRig(["Zaczynam odpowiedź."], error=LLMError("przerwane"))
    with pytest.raises(LLMError):
        rig.utter()
    assert rig.speaks() == [1]


def test_speech_error_stops_the_reply():
    class BrokenTTS(FakeTTS):
        async def synthesize(self, text):
            raise SpeechError("synteza nie działa")

    rig = StreamRig(["Jeden.", "Dwa.", "Trzy."], tts=BrokenTTS(), gap=0.05)
    with pytest.raises(SpeechError):
        rig.utter()
    assert rig.speaks() == []
    assert ("done", None) not in rig.events  # odpowiedź przerwana przy następnym fragmencie
    assert [e for e in rig.events if e[0] == "chunk"] == [("chunk", "Jeden."), ("chunk", "Dwa.")]


def test_empty_stream_is_a_speech_error():
    rig = StreamRig([" "])
    with pytest.raises(SpeechError):
        rig.utter()


# --- HostService ---


class StreamEngine(ScriptedEngine):
    supports_stream = True

    async def complete(self, system, messages, *, max_tokens, on_text=None, **kw):
        reply = await super().complete(system, messages, max_tokens=max_tokens)
        if on_text is not None:
            for word in reply.text.split(" "):
                await on_text(word + " ")
                await asyncio.sleep(0.01)
        return reply


def service_with(engine, *, stream=True, voice=True):
    clock = ManualClock(wall=T0)
    cfg = Config.model_validate({
        "brain": {"audio": {"serialize_playback": False}, "llm": {"engine": "ollama", "model": "m", "stream": stream}},
        "api": {"ack_timeout_s": 0.05}, "memory": {"infer": "never"},
    })
    kw = {"stt": FakeSTT(), "tts": FakeTTS(0.5)} if voice else {}
    service = HostService(cfg, clock, Store(clock=clock, memory=cfg.memory),
                          assistant=Assistant(engine, cfg.brain.llm), **kw)
    service.start()
    return service, clock


def test_voice_turn_streams_sentences_with_captions():
    async def scenario():
        service, _ = service_with(StreamEngine(["Jest dziesiąta. Coś jeszcze?"]))
        ws, task = await connect(service, "telefon")
        ws.feed_text(caps_frame(has=["mic", "speaker", "display"]))
        say(ws, 3, opus_packets(440, 1.0))
        await until(lambda: service._voice_tasks)
        await asyncio.gather(*list(service._voice_tasks))
        assert [a["body"] for a in actions(ws, "speak")] == [{"audio_id": 1}, {"audio_id": 2}]
        assert [a["body"] for a in actions(ws, "display")] == [
            {"turn": 3, "kind": "heard", "text": "Jak się masz"},
            {"turn": 3, "kind": "reply", "text": "Jest dziesiąta.", "truncated": False},
            {"turn": 3, "kind": "reply", "text": "Jest dziesiąta. Coś jeszcze?", "truncated": False},
        ]
        ws.disconnect()
        await task

    run(scenario())


def test_stream_off_keeps_one_reply_audio():
    async def scenario():
        service, _ = service_with(StreamEngine(["Jest dziesiąta. Coś jeszcze?"]), stream=False)
        assert service.voice._respond_stream is None
        ws, task = await connect(service, "telefon")
        ws.feed_text(caps_frame(has=["mic", "speaker"]))
        say(ws, 3, opus_packets(440, 1.0))
        await until(lambda: service._voice_tasks)
        await asyncio.gather(*list(service._voice_tasks))
        assert [a["body"] for a in actions(ws, "speak")] == [{"audio_id": 1}]
        ws.disconnect()
        await task

    run(scenario())


def test_engines_without_stream_use_the_whole_reply_path():
    service, _ = service_with(ScriptedEngine(["Dobrze."]))
    assert service.voice._respond_stream is None


def collect(service, text):
    said = []

    async def on_sentence(chunk):
        said.append(chunk)

    reply = run(service.chat(text, on_sentence=on_sentence))
    return reply, said


def test_chat_with_sentences_puts_late_reminders_first():
    service, clock = service_with(StreamEngine(["Dobrze. To wszystko."]), voice=False)
    service.store.add_reminder(T0 - timedelta(minutes=5), "wyjąć pranie", "command", T0 - timedelta(hours=1))
    reply, said = collect(service, "Jak leci?")
    assert said[0].startswith("Zaległe przypomnienie") and "wyjąć pranie" in said[0]
    assert said[1:] == ["Dobrze.", "To wszystko."]
    assert reply["text"] == " ".join(said)
    assert service.store.reminders() == []


def test_chat_local_command_is_one_chunk():
    service, _ = service_with(StreamEngine(["Nie powinno być użyte."]), voice=False)
    reply, said = collect(service, "włącz tryb ciszy")
    assert said == [reply["text"]] and reply["model"] is None


def test_chat_without_llm_keeps_late_reminders():
    clock = ManualClock(wall=T0)
    service = HostService(Config(), clock, Store(clock=clock))
    service.start()
    service.store.add_reminder(T0 - timedelta(minutes=5), "wyjąć pranie", "command", T0)

    async def on_sentence(chunk):
        raise AssertionError("bez LLM nic nie jest mówione")

    with pytest.raises(ChatDisabled):
        run(service.chat("Jak leci?", on_sentence=on_sentence))
    assert len(service.store.reminders()) == 1


def test_next_sentence_is_synthesized_during_playback():
    """Synteza zdania 2 kończy się przed czekaniem na koniec odtwarzania zdania 1."""
    events = []

    class LoggingTTS(FakeTTS):
        async def synthesize(self, text):
            events.append(("tts", text))
            return await super().synthesize(text)

    rig = StreamRig(["Jeden.", "Dwa."], tts=LoggingTTS(), audio=AudioConfig(serialize_playback=True), gap=0)

    async def sleep(seconds):
        events.append(("wait", round(seconds, 2)))
        await asyncio.sleep(0.05)

    rig.pipeline._sleep = sleep
    rig.utter()
    assert events.index(("tts", "Dwa.")) < events.index(("wait", 1.25))
    assert [e for e in events if e[0] == "wait"] == [("wait", 1.25), ("wait", 1.25)]
