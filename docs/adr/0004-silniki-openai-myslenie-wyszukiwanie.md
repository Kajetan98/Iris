# ADR-0004: Silniki zgodne z OpenAI (DeepSeek, Kimi), tryb myślenia, wyszukiwanie i strumieniowanie

**Status:** zaakceptowana (decyzja Kajetana z 18.12.2026: "lepsza i bardziej inteligentna, jak Kimi czy DeepSeek")
**Data:** 2026-12-18
**Decydujący:** Kajetan

## Kontekst

Inteligencja odpowiedzi IRIS pochodzi z modelu językowego. Host ma dwa silniki (Ollama, Claude API), aplikacja na telefon Claude API albo mały model lokalny. Claude jest drogi przy codziennym używaniu, a mały model lokalny słabo mówi po polsku. DeepSeek i Kimi (Moonshot) udostępniają tańsze modele przez API zgodne z OpenAI. Aplikacje tych firm mają też tryb głębszego myślenia i wyszukiwanie w internecie. IRIS odpowiada dopiero po całej odpowiedzi modelu, co przy mowie wydłuża czas do pierwszego słowa.

## Decyzja

1. Jeden silnik dla API zgodnych z OpenAI (`POST /chat/completions`) z ustawieniami gotowymi dla DeepSeek i Kimi oraz dowolnym adresem (OpenRouter, vLLM, llama.cpp, LM Studio). Nazwa modelu jest zawsze w konfiguracji: dostawcy zmieniają nazwy, więc program żadnej nie zakłada.
2. Tryb myślenia na żądanie ("zastanów się ...") albo zawsze: Claude dostaje wyższy `effort`, inne silniki osobny model rozumujący (`thinking_model`), wszystkie większy limit tokenów i czasu.
3. Wyszukiwanie w internecie jako narzędzie hosta `iris_web_search` (Brave Search API, klucz użytkownika), dostępne dla każdego silnika z narzędziami, domyślnie wyłączone.
4. Strumieniowanie: silnik oddaje tekst w trakcie generowania, a IRIS mówi zdanie po zdaniu.

## Rozważane opcje

- Osobne silniki dla każdego dostawcy: odrzucone, bo API są zgodne, a różnice to adres, klucz i nazwa modelu.
- Wbudowane wyszukiwanie dostawców (np. narzędzie serwerowe Claude, wyszukiwanie Kimi): odrzucone na teraz. Każdy dostawca robi to inaczej, a narzędzie hosta działa tak samo dla wszystkich silników i podlega filtrowi danych wrażliwych.
- Tryb myślenia zawsze włączony: odrzucony jako domyślny, bo wydłuża odpowiedź głosową kilkukrotnie; zostaje jako opcja.

## Konsekwencje

- Wypowiedzi i blok kontekstu trafiają do wybranego dostawcy (DeepSeek, Moonshot): silnik jest zdalny, obowiązuje `send_memory`. Warunki przechowywania danych u tych dostawców są inne niż w Anthropic; użytkownik wybiera je świadomie.
- Zapytanie wyszukiwania (pisane przez model) trafia do Brave. Zapytanie z danymi wrażliwymi jest odrzucane przez host.
- Nowe narzędzie i nowy prompt zmieniają dane treningowe modelu IRIS (ADR-0002).
- Nie potwierdziłem obecnych nazw modeli DeepSeek i Kimi (strony dokumentacji nie były dostępne z sieci, w której powstał kod). Zachowanie silnika sprawdzają testy z zapisanymi odpowiedziami w formacie OpenAI, nie prawdziwe API.
