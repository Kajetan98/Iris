# ADR-0003: Wiedza o sobie, pamięć rozmów, przypomnienia i inicjatywa

**Status:** zaakceptowana (decyzja Kajetana z 16.12.2026: "bardziej świadomy" znaczy wiedza o sobie, pamięć rozmów, własna inicjatywa, lepsze odpowiedzi)
**Data:** 2026-12-16
**Decydujący:** Kajetan

## Kontekst

IRIS ma model stanu (sekcja 7), potrzeby (sekcja 8), ciągłość (sekcja 9) i pamięć pojęć (ADR-0001), ale model językowy widzi z tego tylko wycinek w bloku kontekstu. Nie wie, jak długo działa, ile rozmów już było, kiedy była ostatnia, jakie urządzenia są połączone ani czy głos działa. Nie pamięta, że rozmowa w ogóle się odbyła: zostają pojęcia bez czasu. Bramka inicjatywy (sekcja 8) istnieje, ale nic jej nie używa, więc IRIS nigdy nie odzywa się sama.

"Świadomość" w tym projekcie znaczy dostęp programu do danych o własnym stanie i przeszłości. Zasada z ADR-0001 zostaje: IRIS nie twierdzi, że coś czuje lub przeżywa.

## Decyzja

1. Raport stanu: narzędzie `iris_status` zwraca to, co host wie o sobie (czas działania, uruchomienia, urządzenia, głos, model, pamięć, rozmowy, przypomnienia, tryb ciszy). Raport składa host z danych; model niczego w nim nie dopowiada.
2. Rozmowy jako epizody: host zapisuje, kiedy rozmowa się odbyła, ile miała wypowiedzi i jakie pojęcia się w niej pojawiły. Treść wypowiedzi nadal nie jest zapisywana. Pojęcia epizodu są kluczami z grafu: zapomniane pojęcie znika też z epizodu. Narzędzie `iris_history` i wiersz "Poprzednia rozmowa" w bloku kontekstu pozwalają nawiązać do wcześniejszych rozmów.
3. Przypomnienia: polecenie "przypomnij mi za 10 minut, że ..." (host, bez LLM) i narzędzie `iris_remind`. Czas rozpoznaje jedna deterministyczna reguła. Tekst przypomnienia jest zapisany do chwili dostarczenia, potem usuwany.
4. Inicjatywa: przypomnienia i komunikaty o stanie aktywnego urządzenia (niska bateria, wysoka temperatura) IRIS mówi sama. Komunikaty o stanie przechodzą przez bramkę inicjatywy, przypomnienia nie (użytkownik sam o nie poprosił). Tryb ciszy włącza i wyłącza polecenie głosowe. Teksty inicjatywy są stałe, bez LLM.
5. Prompt systemowy opisuje nowe możliwości i reguły odpowiedzi dokładniej; zmiany mierzy ocena z `train/` (sekcja 15).

## Rozważane opcje

- Zapis pełnych rozmów (tekst wypowiedzi): odrzucony. Sprzeczny z sekcją 9 i z ADR-0001 (pamięć bez zdań), a dla odpowiedzi "o czym rozmawialiśmy" wystarczą pojęcia i czas.
- Streszczenia rozmów pisane przez LLM: odrzucone na teraz. To zapis zdań, zależny od modelu i trudny do sprawdzenia.
- Inicjatywa z tekstem od LLM: odrzucona. Komunikat o baterii nie potrzebuje modelu, a stały tekst nie zmyśla.
- Bramka także dla przypomnień: odrzucona. Limit 2 na godzinę zgubiłby przypomnienia, o które użytkownik prosił.

## Konsekwencje

- Model dostaje więcej narzędzi, więc tura z narzędziem może trwać dłużej (każda runda to zapytanie do silnika).
- Baza ma nowe tabele (schemat 6). Tekst przypomnień to jedyna treść od użytkownika zapisywana poza grafem; jest usuwany po dostarczeniu albo po `reminder_keep_days`.
- Prompt i narzędzia są częścią danych treningowych modelu IRIS (ADR-0002): zbiór trzeba zbudować od nowa.
- Aplikacja Android (sekcja 14) nie dostaje tych zmian w tym kroku.
