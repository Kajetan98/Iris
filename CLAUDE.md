# IRIS

Asystent głosowy po polsku. IRIS to osobny program na hoście (Python) z własnym stanem ("self") i pamięcią (graf pojęć), który działa bez LLM. Urządzenia (HERMES na STM32L476, przeglądarka, komputer, Raspberry Pi) łączą się z nim jako wejście i wyjście; żadne nie jest ciałem IRIS (spec, sekcja 0, i `docs/adr/0001-pamiec-jako-graf-pojec.md`). LLM jest opcjonalny i wywoływany tylko przy rozmowie.

## Cel

- Warstwa stanu (stan urządzeń `body`, self, drives, continuity, pamięć) działa bez LLM, STT i TTS.
- LLM, STT i TTS są w module `host/brain` i można je wyłączyć bez wpływu na resztę.
- Źródłem prawdy dla protokołu jest `docs/spec.md`. Kod ma być z nim zgodny, a nie odwrotnie.

## Decyzje

- Host: Python 3.11+, FastAPI, SQLite.
- Łącze ciało-host: WebSocket, ramki JSON. Audio jako ramki binarne (Opus).
- Firmware: C (HAL/LL), FreeRTOS do rozważenia po pierwszym działającym prototypie.
- LLM: adapter z wymiennym silnikiem (Ollama lokalnie, Claude API opcjonalnie).
- STT: faster-whisper. TTS: Piper (polskie głosy), do zweryfikowania jakości. `piper-tts` ma licencję GPL-3.0-or-later: sprawdź zgodność przed dystrybucją hosta.
- Pełny model `self` istnieje tylko na hoście. Wyjątek: aplikacja Android bez hosta ma tylko pamięć (graf pojęć, spec, sekcja 14).
- Nazwy `body` i "ciało" w protokole są historyczne i oznaczają aktywne urządzenie. Zdarzenia z czujników nie uczą pamięci.
- Android: Kotlin, Gradle (`android/`), moduł `core` (czysty Kotlin/JVM, testowany tutaj) i `app` (Android, budowany w CI). Mowa z systemu (odpowiedź zdanie po zdaniu), model przez Claude API albo API zgodne z OpenAI (DeepSeek, Kimi, inne; `OpenAiEngine`) z telefonu (klucze wpisywane w aplikacji, wyszukiwanie z kluczem Brave) albo lokalny model `.litertlm` przez LiteRT-LM (`android/app`, `LiteRtGenerator`; port `LocalGenerator` w `core`). Hasło wybudzające "Hej Iris" / "Irysku": Vosk offline (`WakeWordListener`, model polski pobierany na żądanie), przy otwartej aplikacji albo w tle (`ListenService`, usługa pierwszoplanowa z mikrofonem).

## Ograniczenia

- STM32L476: ok. 1 MB flash, 128 KB RAM. Firmware nie parsuje dużych JSON-ów i nie trzyma historii.
- Dane z HERMES (tętno, lokalizacja) to dane o zdrowiu i położeniu. Do LLM w chmurze trafia tylko wycinek potrzebny do zapytania.
- IRIS jest programem. Opisy stanu pochodzą z danych, nie z odczuwania, i dotyczą urządzenia ("bateria urządzenia hermes: 15%"), nie IRIS. Prompty systemowe nie mogą twierdzić inaczej.
- Pamięć nie trzyma liczb (wartości z czujników, numery, adresy). Wypowiedź z danymi wrażliwymi nie uczy pamięci automatycznie (spec, sekcja 9).

## Zasady pracy

- Najpierw plan modułu, potem kod. Przed zmianą protokołu zaktualizuj `docs/spec.md`.
- Jeden moduł na sesję, z testami jednostkowymi, commit po każdym kroku.
- Nie dodawaj zależności bez pytania.
- Reguły potrzeb (drives) są deterministyczne i mają histerezę. Nie używaj LLM do ich obliczania.
- Każde zdarzenie i akcja ma typ zdefiniowany w spec. Nieznany typ jest logowany i odrzucany, nie powoduje awarii.
- Progi liczbowe w spec to wartości początkowe. Trzymaj je w konfiguracji, nie w kodzie.

## Układ repozytorium

```
docs/spec.md     protokół i model stanu
host/core/       body, self, drives, continuity
host/store/      SQLite, zapis zdarzeń i stanu
host/api/        WebSocket i REST
host/brain/      adapter LLM, STT, TTS
host/tests/
firmware/        STM32L476
sim/             symulator ciała
client/          program na komputer i Raspberry Pi
android/         aplikacja Android bez hosta (Kotlin: core, app)
train/           dostrajanie własnego modelu IRIS (zbiór danych, ocena, LoRA)
```

## Komendy

- zależności: `pip install pydantic fastapi uvicorn websockets pytest httpx anthropic`; głos: `pip install faster-whisper piper-tts av numpy`; program na komputer: `pip install sounddevice av numpy` (plus systemowe `libportaudio2`)
- testy: `pytest host/tests`
- serwer: `uvicorn host.api.main:app --reload` (konfiguracja TOML ze zmiennej `IRIS_CONFIG`, bez niej wartości domyślne; baza `iris.db` w bieżącym katalogu)
- uwierzytelnianie: token w zmiennej `IRIS_TOKEN` (16-128 znaków `A-Za-z0-9_-`, np. `python -c "import secrets; print(secrets.token_urlsafe(32))"`), ta sama zmienna dla hosta, symulatora i portu POSIX. REST: nagłówek `Authorization: Bearer $IRIS_TOKEN`; `/ws`: podprotokoły `iris` i `token.$IRIS_TOKEN`. Bez tokenu host przyjmuje tylko połączenia z tego komputera (`local_refusal` w `host/api/auth.py`): nagłówki proxy dają 401, inny adres nadawcy, obcy `Host` i obcy `Origin` 403 (`/ws`: 4003); `host.api.serve` z adresem innym niż pętla zwrotna nie startuje bez tokenu. W testach API bez tokenu używaj `local_client` z `host/tests/helpers.py`. Telefon przez tunel HTTPS (Tailscale, Cloudflare): `README.md`
- LLM (domyślnie wyłączony), w pliku z `IRIS_CONFIG`: `[brain.llm]` z `engine = "ollama"` i `model = "..."` albo `engine = "claude"` (model domyślnie `claude-opus-5-5`, klucz w zmiennej `ANTHROPIC_API_KEY`, nie w pliku; opcje: `base_url`, `send_memory`, `tools`, `max_tool_rounds`, `max_tokens`, `effort`; lista w `host/core/config.py`) albo silnik zgodny z OpenAI (`host/brain/openai_compat.py`, ADR-0004): `engine = "deepseek"` (`DEEPSEEK_API_KEY`), `"kimi"` (`MOONSHOT_API_KEY`), `"openai"` z `base_url` (`IRIS_LLM_API_KEY`), `model` zawsze wymagany. Tryb myślenia `thinking` (`on_request`, `always`, `off`; frazy w `host/brain/assistant.py`), `thinking_model`, `thinking_effort`; strumień `stream` (zdania mówione w trakcie). Wyszukiwanie `[brain.search]` z `engine = "brave"` i kluczem `BRAVE_API_KEY` (`host/brain/search.py`, narzędzie `iris_web_search` w `TurnBox`)
- głos (domyślnie wyłączony): `[brain.stt]` z `engine = "faster-whisper"` i `model` (nazwa, repozytorium HF albo katalog) oraz `[brain.tts]` z `engine = "piper"` i `voice` (plik `.onnx` z `.onnx.json` obok). Modele Whispera pobiera Hugging Face; głosy Pipera trzeba pobrać ręcznie. Opcje `[brain.audio]`: `error_clip` (klip z ciała odtwarzany po nieudanej turze), `max_speech_s` (dla całej odpowiedzi, także mówionej zdanie po zdaniu), `max_pending_turns`, `playback_gap_s` (odstęp po końcu odtwarzania przed kolejnym zdaniem). Błąd ładowania modeli wyłącza głos (`/health`: `voice` = `error`), host działa dalej
- pamięć (spec, sekcja 9; ADR-0001): graf pojęć z zanikiem (okres połowiczny 14 dni). Reguły w `host/core/memory.py` (czyste funkcje: siła, nauka, przypomnienie, zapominanie, heurystyka i filtr liczb oraz danych wrażliwych, polecenia), zapis w `host/store/store.py` (tabele `concepts`, `concept_domains`, `concept_links`, `memory_meta`; schemat 6: migracja faktów do grafu, stara tabela jako `facts_v3`, przeliczenie kluczy po zmianie `stem`), obsługa w `host/api/memory.py` (polecenia "zapamiętaj, że ...", "zapomnij ...", "zapomnij wszystko", "co o mnie wiesz", reakcje "dzięki"/"to nie tak", nauka z rozmowy w tle, narzędzia tury). Narzędzia LLM `iris_recall` i `iris_remember`: `host/brain/tools.py`, pętla w `host/brain/assistant.py`. REST `/memory`, strumień `/memory/stream`. Ustawienia `[memory]` w `host/core/config.py`. Pojęcia tylko w tabelach grafu, nigdy w zdarzeniach ani logach
- wiedza o sobie i inicjatywa (spec, sekcje 8, 9 i 12; ADR-0003): reguły w `host/core/awareness.py` (czas "za 10 minut"/"jutro o 9", polecenia przypomnień i trybu ciszy, opisy epizodów, raport stanu, komunikaty o baterii), obsługa w `host/api/awareness.py` (epizody rozmów, przypomnienia, narzędzia `iris_status`, `iris_history`, `iris_remind`, wiersze bloku kontekstu), dostarczanie inicjatywy w `HostService._say_initiative` (mowa albo napis na aktywnym urządzeniu, zaległe przypomnienia na początku odpowiedzi). Tabele `episodes`, `episode_concepts`, `reminders` (schemat 6). Tekst przypomnień tylko w `reminders`, usuwany po dostarczeniu; nigdy w zdarzeniach ani logach
- samotest toru głosowego na prawdziwych modelach: `python -m host.brain.selftest --config iris.toml` (kod wyjścia 0 przy zgodności transkrypcji)
- rozmowa tekstowa (wymaga `[brain.llm]`, inaczej 501): `curl -s localhost:8000/chat -H 'content-type: application/json' -d '{"text":"Cześć"}'`
- firmware (rdzeń C99 i klient WebSocket, natywnie, bez sprzętu): `make -C firmware test` (ASan i UBSan), `make -C firmware valgrind`, `make -C firmware lint`; testy zgodności z hostem są w `host/tests/test_firmware.py` i `host/tests/test_firmware_posix.py`. Budżet RAM i limity buforów: `firmware/core/fw_config.h`
- ciało w C z prawdziwym hostem (port POSIX): `make -C firmware posix`, potem `firmware/build/hermes --url ws://localhost:8000/ws [--device laptop]` (komendy na stdin jak w symulatorze, `help` je wypisuje; `sayopus plik` wysyła pakiety Opus z pliku: 2 B długości big-endian i dane; `--audio-out katalog` zapisuje odtwarzane audio w tym samym formacie; tylko `ws://`, bez TLS)
- klient w przeglądarce: `http://localhost:8000/app/` (na komputerze z hostem). Ten sam klient, wdrażany z `vercel.json` na `https://iris-asystent.vercel.app/app/`, łączy się z innym hostem (pole "Adres hosta" w ustawieniach); host wymienia taką stronę w `[api] cors_origins` (spec, sekcje 1 i 10). Telefon i inne komputery wymagają HTTPS: `python -m host.api.serve --host 0.0.0.0 --port 8000 --tls-port 8443 --certfile cert.pem --keyfile key.pem` (jeden stan, zwykły port dla HERMES), certyfikat np. `openssl req -x509 -newkey rsa:2048 -nodes -keyout key.pem -out cert.pem -days 365 -subj /CN=iris -addext subjectAltName=IP:<adres hosta>`. Instalacja jako aplikacja (PWA) wymaga certyfikatu zaufanego na telefonie. Testy: `pytest host/tests/test_browser.py` (Node i Playwright z Chromium)
- urządzenia: kilka może być połączonych (`/ws?device=<id>`, bez parametru `hermes`), aktywne jest jedno; `curl -s localhost:8000/devices`, przełączenie `curl -s -X POST localhost:8000/devices/laptop/activate` (z tokenem dodaj `-H "Authorization: Bearer $IRIS_TOKEN"`) albo komenda `activate` w symulatorze i porcie POSIX
- przełączanie głosem albo przez `/chat`: "przełącz na laptop" (host rozpoznaje bez LLM; odmiany nazw w `[devices.aliases]`, np. `pi-kuchnia = ["kuchnię"]`)
- program na komputer i Raspberry Pi: `python -m client.desktop --url ws://<host>:8000/ws --device laptop` (Enter zaczyna i kończy wypowiedź; `--vad` bez rąk, po głośności i bez słowa wybudzającego; `--list-devices`, `--input-device`, `--output-device`; token z `IRIS_TOKEN`)
- aplikacja Android: testy rdzenia `cd android && ./gradlew :core:test` (JDK 17+, Maven Central; Android SDK nie jest potrzebny do `core`). Wyrażenia regularne w `core` działają na Androidzie w ICU, nie w silniku JVM: bez `(?U)` i bez `\s`, `\w`, `\d`, `\b` (klasy z `PyText.kt`); pilnuje tego `AndroidRegexTest`, CI kompiluje je w ICU (`android/tools/icu_regex_check.cpp`) i przed wydaniem uruchamia APK w emulatorze (`android/tools/emulator_smoke.sh`). Pamięć to ten sam graf pojęć co na hoście (`MemoryKeeper`, `SqliteMemoryStore` z migracją tabeli `facts`); rozmowy, przypomnienia i raport stanu jak na hoście (`Awareness.kt`, `AwarenessKeeper.kt`, `Journal.kt`; alarmy i powiadomienia w `app/.../ReminderAlarms.kt`, spec, sekcja 14); zgodność z Pythonem pilnują wektory `android/core/src/test/resources/memory_vectors.json`, po zmianie reguł w `host/core/memory.py` regeneruj je: `python -m host.tests.make_android_vectors`. APK: workflow `android` buduje `:app:assembleDebug` i publikuje wydanie `android-latest`; `:app` jest włączany tylko tam, gdzie jest Android SDK (`ANDROID_HOME` albo `android/local.properties`), podpis kluczem prywatnym z rotacją z klucza debug, gdy są sekrety `IRIS_RELEASE_KEYSTORE` i `IRIS_RELEASE_PASSWORD` (spec, sekcja 14, "Podpis"; bez nich tylko publiczny klucz debug i ostrzeżenie), a logi CI są dostępne przez adnotacje (`gh api repos/<repo>/check-runs/<id>/annotations`)
- model IRIS (spec, sekcja 15; ADR-0002): `python -m train.dataset --out train/data/iris.jsonl [--teacher-config plik.toml --n 300]` buduje zbiór prawdziwą ścieżką hosta (`train/run.py`; przykłady wzorcowe w `train/scenarios.py`), `python -m train.evaluate --config plik.toml [--no-tools]` ocenia silnik z `[brain.llm]` regułami z `train/checks.py`, `python -m train.finetune --base <model> --data ... --out ... --merge` dostraja LoRA (wymaga GPU i `pip install -r train/requirements.txt`; host tych bibliotek nie używa). Dane tylko syntetyczne, nigdy rozmowy ani pamięć użytkownika. Po zmianie `SYSTEM_PROMPT`, narzędzi albo bloku kontekstu zbiór i model trzeba zbudować od nowa. Testy: `host/tests/test_train.py`
- symulator ciała: `python -m sim.body --url ws://localhost:8000/ws [--device laptop]` (komendy na stdin, `help` je wypisuje; `say [ms]` wysyła ton 440 Hz, `sayfile plik.wav` nagranie, obie jako Opus (wymagają `av` i `numpy`); scenariusze: `--script sim/scenarios/low_battery.txt`)

## Kolejność prac

1. `docs/spec.md`
2. `host/core`
3. `host/store`
4. `host/api`
5. `sim/`
6. `host/brain`
7. `firmware/`

Kroki 1-5 nie wymagają sprzętu ani LLM.
