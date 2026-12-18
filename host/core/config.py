"""Konfiguracja rdzenia. Progi i limity ze specyfikacji (docs/spec.md) to wartości początkowe."""

from __future__ import annotations

import math
import platform
import re
import tomllib
from datetime import time
from pathlib import Path
from typing import Literal

from pydantic import BaseModel, ConfigDict, Field, model_validator


class _Model(BaseModel):
    model_config = ConfigDict(extra="forbid")


class ThresholdRule(_Model):
    """Reguła z histerezą. `below`: wejście przy < enter, wyjście przy >= exit.
    `above`: wejście przy > enter, wyjście przy < exit."""

    direction: Literal["below", "above"]
    enter: float
    exit: float
    enter_hold_s: float = Field(ge=0)
    exit_hold_s: float = Field(ge=0)

    @model_validator(mode="after")
    def _exit_on_return_side(self) -> "ThresholdRule":
        if self.direction == "below" and self.exit < self.enter:
            raise ValueError("dla 'below' próg wyjścia musi być >= progowi wejścia")
        if self.direction == "above" and self.exit > self.enter:
            raise ValueError("dla 'above' próg wyjścia musi być <= progowi wejścia")
        return self


class LinkConfig(_Model):
    timeout_s: float = Field(5.0, gt=0)
    recover_s: float = Field(5.0, ge=0)


class ActiveHours(_Model):
    start: time = time(8, 0)
    end: time = time(22, 0)

    @model_validator(mode="after")
    def _non_empty(self) -> "ActiveHours":
        if self.start == self.end:
            raise ValueError("start i end nie mogą być równe")
        return self

    def contains(self, t: time) -> bool:
        t = t.replace(tzinfo=None)
        if self.start < self.end:
            return self.start <= t < self.end
        return t >= self.start or t < self.end


class DrivesConfig(_Model):
    battery_low: ThresholdRule = ThresholdRule(
        direction="below", enter=20, exit=25, enter_hold_s=10, exit_hold_s=30
    )
    battery_critical: ThresholdRule = ThresholdRule(
        direction="below", enter=10, exit=15, enter_hold_s=10, exit_hold_s=30
    )
    temp_high: ThresholdRule = ThresholdRule(
        direction="above", enter=40, exit=37, enter_hold_s=30, exit_hold_s=60
    )
    long_silence_after_s: float = Field(4 * 3600, gt=0)
    active_hours: ActiveHours = ActiveHours()


class InitiativeConfig(_Model):
    max_per_hour: int = Field(2, ge=0)
    quiet: bool = False
    # Przypomnienia (spec, sekcja 9) i komunikaty o stanie urządzeń (sekcja 8; ADR-0003).
    announce: bool = True  # komunikaty o baterii i temperaturze aktywnego urządzenia
    max_reminders: int = Field(50, ge=0)
    reminder_keep_days: float = Field(7.0, gt=0)


# Rdzenie słów danych wrażliwych: z nimi pamięć nie uczy się sama (spec, sekcja 9).
SENSITIVE_STEMS = [
    # zdrowie
    "zdrow", "chorob", "chory", "chora", "chorzy", "leki", "lekarstw", "lekarz", "leczen", "tętn", "puls",
    "ciśnien", "cukrzyc", "depres", "terapi", "diagnoz", "ciąż", "szpital", "alergi", "nowotw", "onkolog",
    "psychiat",
    # położenie i adres
    "adres", "mieszka", "ulic", "lokalizacj", "gps", "położeni",
    # pieniądze i dokumenty
    "pieniąd", "pieniędz", "zarab", "pensj", "wypłat", "konto", "konta", "bank", "zadłuż", "kredyt",
    "pesel", "hasł", "dowód",
    # przekonania i tożsamość
    "wyzna", "religi", "wierząc", "ateist", "katolik", "polityk", "partii", "partia", "głosuj",
    "orientacj", "seksual",
]


# Domeny pamięci (spec, sekcja 9): kontekst, w którym pojęcie padło. Kolory z logo IRIS.
MEMORY_DOMAINS: list[dict] = [
    {"id": "dom", "name": "Dom", "info": "dom i sterowanie urządzeniami", "rgb": [255, 138, 31]},
    {"id": "czas", "name": "Czas", "info": "przypomnienia, kalendarz, plany", "rgb": [255, 61, 154]},
    {"id": "ty", "name": "Ty", "info": "ludzie, upodobania, praca, zajęcia", "rgb": [42, 212, 255]},
    {"id": "rozmowa", "name": "Rozmowa", "info": "wszystko inne", "rgb": [143, 91, 255]},
]
MEMORY_DOMAIN_IDS = [d["id"] for d in MEMORY_DOMAINS]
DEFAULT_MEMORY_DOMAIN = "rozmowa"

# Rdzenie słów wskazujące domenę (dopasowanie do początku słowa). "rozmowa" nie ma listy: to domena domyślna.
DOMAIN_WORDS: dict[str, list[str]] = {
    "dom": [
        "świat", "swiat", "lamp", "gniazd", "salon", "kuchni", "sypialn", "łazien", "ogrzew", "termostat",
        "rolet", "zapal", "zgaś", "zgas", "włącz", "wlacz", "wyłącz", "wylacz", "przekaźn", "drzwi",
        "zamek", "wentyl", "klimaty", "pokój", "pokoj", "przygaś", "jasnoś", "telewiz", "głośnik",
    ],
    "czas": [
        "przypom", "jutro", "dziś", "dzis", "godzin", "minut", "kalendar", "spotkan", "termin", "notat",
        "plan", "poniedz", "wtor", "środ", "czwart", "piąt", "sobot", "niedziel", "rano", "wieczor",
        "tydzie", "tygodn", "urodzin", "rocznic", "budzik",
    ],
    "ty": [
        "lubi", "uwielbi", "kocha", "prac", "zawod", "zawód", "rodzin", "żon", "mąż", "męż",
        "dzieci", "dzieck", "córk", "syn", "brat", "siostr", "przyjaci", "koleg", "koleżank", "pies", "psa",
        "psem", "kot", "hobby", "imię", "imie", "nazyw", "zainteres", "sport", "muzyk", "książ", "film",
        "studi", "szkoł", "ulubion",
    ],
}

# Słowa pomocnicze pomijane przez heurystykę wyciągania pojęć.
MEMORY_STOP_WORDS = sorted(set(
    "oraz albo lub czy ale jest są był była było będzie żeby aby gdy jak który która które tego tych tym "
    "tej ten ona oni nie się też już tylko bardzo przez pod nad bez dla jako więc bo jestem jesteś mam masz "
    "mój moja moje twój twoja twoje mnie ciebie także proszę możesz można chcę chciałbym chciałabym "
    "the and for with from that this".split()
))


class MemoryConfig(_Model):
    """Pamięć IRIS: graf pojęć (spec, sekcja 9, "Pamięć: graf pojęć")."""

    enabled: bool = True
    infer: Literal["local_only", "always", "never"] = "local_only"
    half_life_days: float = Field(14.0, gt=0)
    initial: float = Field(0.35, gt=0, le=1)
    gain_concept: float = Field(0.4, gt=0, le=1)
    gain_link: float = Field(0.3, gt=0, le=1)
    gain_recall: float = Field(0.15, gt=0, le=1)
    forget_below: float = Field(0.03, ge=0, lt=1)
    prune_every_s: float = Field(600.0, gt=0)
    max_concepts: int = Field(8, ge=1, le=32)
    recall_k: int = Field(8, ge=1, le=50)
    queue_size: int = Field(64, ge=1)
    answer_window_s: float = Field(120.0, gt=0)
    feedback: bool = True  # pochwała i krytyka ostatniej odpowiedzi zmieniają siłę przypomnianych pojęć
    feedback_down: float = Field(0.2, gt=0, le=1)
    episode_gap_s: float = Field(1800.0, gt=0)  # przerwa, po której wypowiedź zaczyna nową rozmowę (sekcja 9)
    max_episodes: int = Field(200, ge=1)
    sensitive_words: list[str] = SENSITIVE_STEMS
    domain_words: dict[str, list[str]] = DOMAIN_WORDS
    stop_words: list[str] = MEMORY_STOP_WORDS
    stream_keepalive_s: float = Field(30.0, gt=0)
    stream_min_interval_s: float = Field(0.5, ge=0)
    stream_max_clients: int = Field(8, ge=1)

    @model_validator(mode="after")
    def _consistent(self) -> "MemoryConfig":
        if not self.forget_below < self.initial:
            raise ValueError("wymagane forget_below < initial (nowe pojęcie nie może od razu zniknąć)")
        unknown = set(self.domain_words) - (set(MEMORY_DOMAIN_IDS) - {DEFAULT_MEMORY_DOMAIN})
        if unknown:
            raise ValueError(f"memory.domain_words: nieznane domeny {sorted(unknown)}")
        return self


class DevicesConfig(_Model):
    max_connected: int = Field(8, ge=1)  # spec, sekcja 1
    # Nazwy urządzeń w komendzie "przełącz na X", np. {"laptop": ["komputer", "laptopa"]}.
    aliases: dict[str, list[str]] = {}

    @model_validator(mode="after")
    def _alias_ids(self) -> "DevicesConfig":
        from host.core.protocol import valid_device_id

        bad = [d for d in self.aliases if not valid_device_id(d)]
        if bad:
            raise ValueError(f"devices.aliases: niepoprawne identyfikatory {bad}")
        return self


class PromptConfig(_Model):
    tolerance: dict[str, float] = {"batt_pct": 5, "temp_c": 2, "rssi": 10}
    min_downtime_s: float = Field(60, ge=0)


class StoreConfig(_Model):
    path: str = "iris.db"


_ORIGIN = re.compile(r"https://[a-z0-9]([a-z0-9.-]*[a-z0-9])?(:[0-9]{1,5})?|http://(localhost|127\.0\.0\.1|\[::1\])(:[0-9]{1,5})?")


class ApiConfig(_Model):
    tick_interval_s: float = Field(1.0, gt=0)
    touch_every_s: float = Field(10.0, gt=0)
    snapshot_every_s: float = Field(300.0, gt=0)
    store_heartbeats: bool = False
    ack_timeout_s: float = Field(2.0, gt=0)
    cors_origins: list[str] = []  # strony, które mogą wołać REST hosta z przeglądarki (spec, sekcja 10)

    @model_validator(mode="after")
    def _origins(self) -> "ApiConfig":
        for origin in self.cors_origins:
            if not _ORIGIN.fullmatch(origin):
                raise ValueError(
                    f"cors_origins: {origin!r} to nie adres strony; podaj https://host[:port] "
                    "(małymi literami, bez ścieżki i bez *) albo http://localhost[:port]"
                )
        return self


DEFAULT_CLAUDE_MODEL = "claude-opus-5-5"

# Adresy API zgodnych z OpenAI (spec, sekcja 12; ADR-0004). Nazwę modelu podaje zawsze użytkownik.
OPENAI_BASE_URLS = {"deepseek": "https://api.deepseek.com", "kimi": "https://api.moonshot.ai/v1"}


class LLMConfig(_Model):
    engine: Literal["none", "ollama", "claude", "openai", "deepseek", "kimi"] = "none"
    model: str | None = None  # dla claude domyślnie claude-opus-5-5; dla pozostałych wymagany
    base_url: str | None = None  # domyślnie: ollama localhost:11434, claude adres API, deepseek i kimi z OPENAI_BASE_URLS
    max_tokens: int = Field(300, gt=0)
    temperature: float | None = Field(None, ge=0, le=2)
    timeout_s: float = Field(30.0, gt=0)
    retries: int = Field(1, ge=0, le=5)
    history_turns: int = Field(10, ge=0)
    send_memory: Literal["always", "local_only", "never"] = "local_only"  # pamięć w zapytaniu (spec, sekcja 12)
    tools: bool = True  # narzędzia pamięci iris_recall i iris_remember (spec, sekcja 12)
    max_tool_rounds: int = Field(2, ge=0, le=5)
    # Tryb myślenia (spec, sekcja 12; ADR-0004): na żądanie ("zastanów się ..."), zawsze albo nigdy.
    thinking: Literal["on_request", "always", "off"] = "on_request"
    thinking_model: str | None = None  # ollama i zgodne z OpenAI: model rozumujący; bez niego ten sam model
    thinking_effort: Literal["low", "medium", "high", "xhigh", "max"] = "high"  # claude
    thinking_extra_tokens: int = Field(6000, ge=0)
    thinking_timeout_s: float = Field(120.0, gt=0)
    stream: bool = True  # tekst w trakcie generowania, mowa zdanie po zdaniu (spec, sekcja 12)
    # Tylko claude:
    effort: Literal["off", "low", "medium", "high", "xhigh", "max"] = "low"  # off = bez parametru
    thinking_headroom_tokens: int = Field(2000, ge=0)
    fallbacks: bool = True

    @model_validator(mode="before")
    @classmethod
    def _renamed_keys(cls, data: object) -> object:
        if isinstance(data, dict):
            if "send_facts" in data:
                raise ValueError("brain.llm.send_facts zastąpiło send_memory (spec, sekcja 12)")
            gone = sorted({"max_facts", "min_inferred_confidence"} & set(data))
            if gone:
                raise ValueError(f"brain.llm: {', '.join(gone)} nie istnieją od zmiany pamięci na graf pojęć")
        return data

    @model_validator(mode="after")
    def _engine_settings(self) -> "LLMConfig":
        if self.engine == "claude":
            if self.temperature is not None:
                raise ValueError("Claude API nie przyjmuje temperature")
            if not self.model:
                self.model = DEFAULT_CLAUDE_MODEL
        elif self.engine != "none" and not self.model:
            raise ValueError("engine wymaga ustawienia model")
        if self.engine in OPENAI_BASE_URLS and not self.base_url:
            self.base_url = OPENAI_BASE_URLS[self.engine]
        if self.engine == "openai" and not self.base_url:
            raise ValueError("engine = \"openai\" wymaga base_url (adres API zgodnego z OpenAI)")
        return self


class STTConfig(_Model):
    engine: Literal["none", "faster-whisper"] = "none"
    model: str | None = None  # nazwa lub repozytorium HF (pobierane) albo ścieżka absolutna / zaczynająca się od "." lub "~"
    model_dir: str | None = None
    local_files_only: bool = False
    language: str = "pl"
    device: str = "cpu"
    compute_type: str = "int8"
    beam_size: int = Field(1, ge=1, le=10)
    vad_filter: bool = True
    cpu_threads: int = Field(0, ge=0)
    min_text_chars: int = Field(2, ge=0)

    @model_validator(mode="after")
    def _model_required(self) -> "STTConfig":
        if self.engine != "none" and not self.model:
            raise ValueError("engine wymaga ustawienia model")
        return self


class TTSConfig(_Model):
    engine: Literal["none", "piper"] = "none"
    voice: str | None = None  # ścieżka do pliku .onnx (obok musi leżeć .onnx.json)
    length_scale: float | None = Field(None, gt=0)
    speaker_id: int | None = Field(None, ge=0)
    volume: float | None = Field(None, gt=0)
    max_chars: int = Field(1000, gt=0)

    @model_validator(mode="after")
    def _voice_required(self) -> "TTSConfig":
        if self.engine != "none" and not self.voice:
            raise ValueError("engine wymaga ustawienia voice")
        return self


OPUS_RATES = (8000, 12000, 16000, 24000, 48000)
OPUS_FRAME_MS = (2.5, 5.0, 10.0, 20.0, 40.0, 60.0)


class AudioConfig(_Model):
    playback_rate_hz: int = 16000
    frame_ms: float = 20.0
    bitrate_bps: int = Field(24000, ge=6000, le=510000)
    max_utterance_s: float = Field(30.0, gt=0)
    min_utterance_ms: float = Field(300.0, ge=0)
    max_speech_s: float = Field(15.0, gt=0)
    max_pending_turns: int = Field(3, ge=1)
    serialize_playback: bool = True  # czekaj na koniec odtwarzania przed wysłaniem kolejnego
    playback_gap_s: float = Field(0.25, ge=0)  # zapas po końcu odtwarzania (dekodowanie i start w ciele)
    body_buffer_bytes: int = Field(49152, gt=0)  # bufor odtwarzania w ciele (firmware: FW_PLAYBACK_BYTES)
    body_max_packets: int = Field(1024, gt=0)    # firmware: FW_PLAYBACK_MAX_PACKETS
    error_clip: str | None = None  # nazwa klipu zapisanego w ciele, odtwarzanego po nieudanej turze

    @model_validator(mode="after")
    def _opus_parameters(self) -> "AudioConfig":
        if self.playback_rate_hz not in OPUS_RATES:
            raise ValueError(f"playback_rate_hz musi być jedną z {OPUS_RATES}")
        if self.frame_ms not in OPUS_FRAME_MS:
            raise ValueError(f"frame_ms musi być jedną z {OPUS_FRAME_MS}")
        # CBR: rozmiar odpowiedzi to przepływność razy czas (+1 pakiet z opróżnienia kodera).
        packets = math.ceil(self.max_speech_s * 1000 / self.frame_ms) + 1
        packet_bytes = math.ceil(self.bitrate_bps * self.frame_ms / 8000)
        if packets * packet_bytes > self.body_buffer_bytes or packets > self.body_max_packets:
            raise ValueError(
                f"max_speech_s={self.max_speech_s:g} przy {self.bitrate_bps} bit/s to {packets} pakietów "
                f"({packets * packet_bytes} B), a bufor ciała ma {self.body_max_packets} pakietów "
                f"i {self.body_buffer_bytes} B: zmniejsz max_speech_s lub bitrate_bps"
            )
        return self


class SearchConfig(_Model):
    """Wyszukiwanie w internecie dla modelu (spec, sekcja 12; ADR-0004). Klucz w zmiennej BRAVE_API_KEY."""

    engine: Literal["none", "brave"] = "none"
    max_results: int = Field(5, ge=1, le=10)
    timeout_s: float = Field(10.0, gt=0)
    lang: str = "pl"


class BrainConfig(_Model):
    llm: LLMConfig = LLMConfig()
    search: SearchConfig = SearchConfig()
    stt: STTConfig = STTConfig()
    tts: TTSConfig = TTSConfig()
    audio: AudioConfig = AudioConfig()


class Config(_Model):
    name: str = "IRIS"
    version: str = "0.1.0"
    host_name: str = Field(default_factory=platform.node)
    sensors: list[str] = ["mic", "imu", "temp", "presence", "gps"]
    link: LinkConfig = LinkConfig()
    devices: DevicesConfig = DevicesConfig()
    drives: DrivesConfig = DrivesConfig()
    initiative: InitiativeConfig = InitiativeConfig()
    prompt: PromptConfig = PromptConfig()
    store: StoreConfig = StoreConfig()
    api: ApiConfig = ApiConfig()
    brain: BrainConfig = BrainConfig()
    memory: MemoryConfig = MemoryConfig()

    @model_validator(mode="before")
    @classmethod
    def _renamed_sections(cls, data: object) -> object:
        if isinstance(data, dict) and "learning" in data:
            raise ValueError("sekcję [learning] zastąpiła [memory]: pamięć to graf pojęć (spec, sekcja 9)")
        return data

    @model_validator(mode="after")
    def _voice_engines_together(self) -> "Config":
        if (self.brain.stt.engine != "none") != (self.brain.tts.engine != "none"):
            raise ValueError("brain.stt i brain.tts trzeba włączać razem")
        return self

    @classmethod
    def load(cls, path: str | Path) -> "Config":
        with open(path, "rb") as f:
            return cls.model_validate(tomllib.load(f))
