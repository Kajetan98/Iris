"""Wiedza o sobie (docs/spec.md, sekcje 8, 9 i 12; ADR-0003): czas, przypomnienia, epizody, raport stanu."""

from __future__ import annotations

from datetime import datetime, timedelta, timezone

import pytest

from host.core import awareness as a
from host.store import Store

CET = timezone(timedelta(hours=1))
NOW = datetime(2026, 12, 16, 17, 5, tzinfo=CET)  # środa


def at(text: str) -> str | None:
    cmd = a.parse_reminder(text, NOW)
    if cmd is None:
        return None
    if cmd.kind != "set":
        return cmd.kind
    return f"set {a.at_label(cmd.due, NOW)} | {cmd.text}"


@pytest.mark.parametrize(("text", "expected"), [
    ("Przypomnij mi za 10 minut, że wyjąć pranie.", "set dziś o 17:15 | wyjąć pranie"),
    ("przypomnij mi o wyjęciu prania o 18:30", "set dziś o 18:30 | o wyjęciu prania"),
    ("Przypomnij mi jutro o 9, żeby zadzwonić do mamy", "set jutro o 9:00 | zadzwonić do mamy"),
    ("przypomnij mi o 16 zadzwonić", "set jutro o 16:00 | zadzwonić"),  # godzina już minęła
    ("przypomnij mi dziś o 16 zadzwonić", "bad"),  # wprost dziś, ale w przeszłości
    ("przypomnij mi o ósmej o leku", "set jutro o 8:00 | o leku"),
    ("przypomnij mi o dwudziestej pierwszej trzydzieści wyłączyć piekarnik", "set dziś o 21:30 | wyłączyć piekarnik"),
    ("Iris, przypomnij mi za pół godziny o spotkaniu", "set dziś o 17:35 | o spotkaniu"),
    ("Przypomnij mi za kwadrans o herbacie", "set dziś o 17:20 | o herbacie"),
    ("przypomnij mi za półtorej godziny wyjść", "set dziś o 18:35 | wyjść"),
    ("przypomnij mi za dwie godziny wyjść z psem", "set dziś o 19:05 | wyjść z psem"),
    ("przypomnij mi za czterdzieści pięć minut wyjść", "set dziś o 17:50 | wyjść"),
    ("przypomnij mi za godzinę o praniu", "set dziś o 18:05 | o praniu"),
    ("przypomnij mi za tydzień o przeglądzie", "set 23 grudnia o 17:05 | o przeglądzie"),
    ("przypomnij o 7.45 jutro budzik", "set jutro o 7:45 | budzik"),
    ("przypomnij mi pojutrze o 10:00 o fryzjerze", "set pojutrze o 10:00 | o fryzjerze"),
    ("przypomnij mi za 5 sekund test", "bad"),
    ("przypomnij mi za 40 dni coś", "bad"),
    ("przypomnij mi za 10 minut", "bad"),  # bez treści
    ("Przypomnij mi, jak się nazywa stolica Francji", None),  # bez czasu: pytanie do LLM
    ("przypomnij mi o 25 coś", None),
    ("Za 10 minut wyjmij pranie", None),  # bez "przypomnij"
    ("jakie mam przypomnienia?", "list"),
    ("Moje przypomnienia", "list"),
    ("Usuń wszystkie przypomnienia", "cancel"),
    ("anuluj przypomnienia.", "cancel"),
])
def test_reminder_commands(text, expected):
    got = at(text)
    if expected == "bad":
        assert got is not None and got.startswith("bad")
    else:
        assert got == expected


def test_reminder_command_checks_text_and_range_for_the_tool():
    assert a.reminder_command("x", NOW + timedelta(hours=1), NOW).kind == "bad"
    assert a.reminder_command("pranie", NOW + timedelta(days=31), NOW).kind == "bad"
    ok = a.reminder_command("pranie", NOW + timedelta(hours=1), NOW)
    assert (ok.kind, ok.text) == ("set", "pranie")
    when = a.find_when("jutro o 9", NOW)
    assert when is not None and when.due == datetime(2026, 12, 17, 9, 0, tzinfo=CET)
    assert a.find_when("kiedyś", NOW) is None


def test_reminder_texts():
    assert a.reminder_set_text(NOW + timedelta(minutes=10), NOW) == "Dobrze, przypomnę dziś o 17:15."
    assert a.reminder_list_text([], NOW) == "Nie masz przypomnień."
    two = [NOW + timedelta(hours=1), NOW + timedelta(days=1)]
    assert a.reminder_list_text(two, NOW) == "Masz 2 przypomnienia: dziś o 18:05, jutro o 17:05."
    assert a.reminder_say_text("wyjąć pranie") == "Przypomnienie: wyjąć pranie."
    assert a.reminder_say_text("o spotkaniu") == "Przypomnienie o spotkaniu."
    assert a.reminder_late_text("o leku", NOW - timedelta(hours=1), NOW) == "Zaległe przypomnienie z 16:05 o leku."
    assert a.reminder_late_text("lek", NOW - timedelta(days=1), NOW) == "Zaległe przypomnienie z wczoraj o 17:05: lek."
    assert a.reminder_cancel_text(3) == "Usunięte przypomnienia: 3."


@pytest.mark.parametrize(("text", "expected"), [
    ("Włącz tryb ciszy.", True), ("tryb ciszy", True), ("Bądź cicho!", True), ("IRIS, wyłącz tryb ciszy", False),
    ("co to jest tryb ciszy", None), ("cicho", None),
])
def test_quiet_commands(text, expected):
    assert a.parse_quiet(text) is expected


def test_day_labels_use_the_local_day_of_now():
    utc = timezone.utc
    assert a.day_label(datetime(2026, 12, 16, 23, 30, tzinfo=utc), NOW) == "jutro"  # 0:30 czasu lokalnego
    assert a.day_label(NOW - timedelta(days=2), NOW) == "przedwczoraj"
    assert a.day_label(NOW - timedelta(days=5), NOW) == "5 dni temu"
    assert a.day_label(NOW - timedelta(days=9), NOW) == "7 grudnia"
    assert a.day_label(datetime(2025, 3, 1, tzinfo=CET), NOW) == "1 marca 2025"
    assert a.duration_label(30) == "mniej niż minuta" and a.duration_label(7500) == "2 h 5 min"


def test_episode_description_and_continuation():
    ep = a.Episode(3, NOW - timedelta(days=1, minutes=45), NOW - timedelta(days=1), 6, ("kawa", "basen"))
    assert a.describe_episode(ep, NOW, with_concepts=True) == "wczoraj o 16:20, 6 wypowiedzi, pojęcia: kawa, basen"
    assert a.describe_episode(ep, NOW, with_concepts=False) == "wczoraj o 16:20, 6 wypowiedzi"
    assert a.turns_text(1) == "1 wypowiedź"
    assert a.continues(ep, ep.last_at + timedelta(minutes=30), 1800)
    assert not a.continues(ep, ep.last_at + timedelta(minutes=31), 1800) and not a.continues(None, NOW, 1800)
    assert a.history_text([], NOW) == "Nie pamiętam takiej rozmowy."


def status(**kw):
    base = dict(
        now=NOW, uptime_s=7500, session=14, last_downtime_s=11400, mode="saving", drives=("battery_low",),
        devices=(a.DeviceStatus("hermes", True, True, 15, "ok"), a.DeviceStatus("laptop", False, False)),
        voice="ready", llm="ollama, model bielik, lokalny", concepts=132, links=240, forgotten=12, episodes=37,
        current=a.Episode(40, NOW - timedelta(minutes=10), NOW, 4),
        previous=a.Episode(39, NOW - timedelta(days=1, minutes=45), NOW - timedelta(days=1), 6),
        reminders=(NOW + timedelta(hours=2), NOW + timedelta(minutes=25)), quiet=False,
    )
    base.update(kw)
    return a.Status(**base)


def test_status_report_lists_only_host_data():
    assert a.status_text(status()).splitlines() == [
        "Czas działania: 2 h 5 min (uruchomienie nr 14, przerwa przed nim: 3 h 10 min).",
        "Tryb pracy: oszczędzanie energii. Aktywne potrzeby: niski poziom baterii urządzenia.",
        "Urządzenia: hermes (aktywne, połączone, bateria 15%, łącze sprawne); laptop (nieaktywne, niepołączone).",
        "Głos: włączony. Model językowy: ollama, model bielik, lokalny.",
        "Pamięć: 132 pojęcia, 240 połączeń, zapomniane z czasem: 12.",
        "Rozmowy: 37 zapamiętanych; bieżąca od 16:55, 4 wypowiedzi; poprzednia wczoraj o 16:20.",
        "Przypomnienia: 2, najbliższe dziś o 17:30.",
        "Tryb ciszy: wyłączony.",
    ]
    first = a.status_text(status(session=1, devices=(), current=None, previous=None, reminders=(), episodes=0, quiet=True))
    assert "uruchomienie nr 1)" in first and "żadne się jeszcze nie połączyło" in first
    assert "Przypomnienia: brak." in first and "Tryb ciszy: włączony." in first
    assert a.status_line(status()) == "IRIS: działa 2 h 5 min, uruchomienie nr 14, pamięta 132 pojęcia i 37 rozmów, przypomnienia: 2"


def test_initiative_texts():
    assert a.initiative_text("battery_low", "hermes", batt_pct=15, temp_c=None) == \
        "Bateria urządzenia hermes ma 15%. Warto podłączyć je do ładowania."
    assert a.initiative_text("battery_critical", "hermes", batt_pct=4.5, temp_c=None) == \
        "Bateria urządzenia hermes ma tylko 4.5%. Podłącz je do ładowania."
    assert a.initiative_text("temp_high", "hermes", batt_pct=None, temp_c=41) == "Urządzenie hermes ma wysoką temperaturę: 41 °C."
    assert a.initiative_text("battery_low", "hermes", batt_pct=None, temp_c=None) is None
    assert a.initiative_text("link_lost", "hermes", batt_pct=10, temp_c=None) is None


# ---- zapis ------------------------------------------------------------------------------------------------


def test_episodes_in_the_store(tmp_path):
    from host.core import memory as m
    from host.core.config import MemoryConfig

    store = Store(tmp_path / "iris.db")
    cfg = MemoryConfig()
    plan = m.plan_learn(m.heuristic("Lampa stoi w salonie", cfg), {}, {}, NOW, cfg)
    store.save_memory(plan.concepts, plan.links)
    ep, fresh = store.note_episode_turn(NOW, 1800, keep=3)
    assert fresh and ep.turns == 1
    store.add_episode_concepts(ep.id, ["lamp", "salon", "nieznane"])
    ep2, fresh2 = store.note_episode_turn(NOW + timedelta(minutes=20), 1800, keep=3)
    assert (ep2.id, ep2.turns, fresh2) == (ep.id, 2, False)
    later, fresh3 = store.note_episode_turn(NOW + timedelta(hours=2), 1800, keep=3)
    assert fresh3 and later.id != ep.id
    assert [e.keys for e in store.episodes(10)] == [(), ("lamp", "salon")]
    assert [e.id for e in store.episodes(10, keys=["salon"])] == [ep.id] and store.episodes(10, keys=[]) == []
    store.delete_concepts(["lamp"])  # zapomniane pojęcie znika też z rozmowy
    assert store.episodes(10)[1].keys == ("salon",)
    for h in range(3, 6):
        store.note_episode_turn(NOW + timedelta(hours=2 * h), 1800, keep=3)
    assert store.episode_count() == 3 and store.latest_episode().started_at == NOW + timedelta(hours=10)
    store.clear_memory()
    assert store.episode_count() == 0
    store.close()


def test_reminders_in_the_store(tmp_path):
    store = Store(tmp_path / "iris.db")
    late = store.add_reminder(NOW + timedelta(hours=2), "pranie", "command", NOW)
    soon = store.add_reminder(NOW + timedelta(minutes=5), "o leku", "tool", NOW)
    assert [r.id for r in store.reminders()] == [soon.id, late.id]
    assert [r.text for r in store.reminders(due_before=NOW + timedelta(minutes=10))] == ["o leku"]
    assert store.delete_reminder(soon.id) and not store.delete_reminder(soon.id)
    assert store.clear_reminders() == 1 and store.reminders() == []
    store.close()
