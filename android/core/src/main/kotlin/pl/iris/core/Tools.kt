package pl.iris.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Narzędzia pamięci dla modelu (docs/spec.md, sekcja 12, "Narzędzia pamięci"); port host/brain/tools.py. */

val RECALL_TOOL = ToolSpec(
    name = "iris_recall",
    description = "Przypomnij sobie, co pamięć IRIS kojarzy z tematem: pasujące pojęcia z wcześniejszych rozmów i pojęcia " +
        "z nimi powiązane, od najsilniejszych. Użyj, gdy rozmowa dotyczy czegoś, o czym użytkownik mógł już " +
        "wcześniej mówić, albo gdy pyta, co pamiętasz na dany temat. Wynik to pojęcia, nie zdania.",
    parameters = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("query") {
                put("type", "string")
                put("description", "Temat albo zdanie, np. 'pies' lub 'lampa w salonie'.")
            }
        }
        putJsonArray("required") { add("query") }
        put("additionalProperties", false)
    },
)

val REMEMBER_TOOL = ToolSpec(
    name = "iris_remember",
    description = "Zapisz w pamięci IRIS pojęcia z jednego zdania, tylko gdy użytkownik wprost prosi o zapamiętanie " +
        "czegoś. Rozmowy uczą pamięć same, więc nie używaj tego dla zwykłych wypowiedzi. Liczby i dane wrażliwe " +
        "nie są zapisywane.",
    parameters = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("text") {
                put("type", "string")
                put("description", "Co zapamiętać, jednym zdaniem.")
            }
            putJsonObject("domain") {
                put("type", "string")
                putJsonArray("enum") { MEMORY_DOMAIN_IDS.forEach { add(it) } }
                put("description", "Opcjonalnie: dom, czas, ty albo rozmowa.")
            }
        }
        putJsonArray("required") { add("text") }
        put("additionalProperties", false)
    },
)

val STATUS_TOOL = ToolSpec(
    name = "iris_status",
    description = "Sprawdź własny stan w aplikacji na telefonie: wersję, jak długo działasz i które to uruchomienie, " +
        "jaki model językowy odpowiada, czy działa głos, ile pojęć i rozmów pamiętasz, przypomnienia i czy działają " +
        "powiadomienia. Użyj, gdy użytkownik pyta o ciebie albo twój stan. Opisuj tylko to, co zwróci narzędzie.",
    parameters = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {}
        put("additionalProperties", false)
    },
)

val HISTORY_TOOL = ToolSpec(
    name = "iris_history",
    description = "Sprawdź, kiedy rozmawialiście i jakie pojęcia wtedy padły (bez treści wypowiedzi). Bez argumentu: " +
        "ostatnie rozmowy. Z argumentem query: rozmowy, w których padło to pojęcie. Użyj, gdy użytkownik pyta " +
        "o wcześniejsze rozmowy, np. 'o czym ostatnio rozmawialiśmy' albo 'kiedy mówiłem o basenie'.",
    parameters = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("query") {
                put("type", "string")
                put("description", "Opcjonalnie: temat, np. 'basen'.")
            }
        }
        put("additionalProperties", false)
    },
)

val REMIND_TOOL = ToolSpec(
    name = "iris_remind",
    description = "Ustaw przypomnienie, gdy użytkownik prosi, żeby mu o czymś przypomnieć. Aplikacja pokaże je " +
        "w podanym czasie jako powiadomienie, a przy otwartej aplikacji powie je na głos. Czas podaj po polsku tak, " +
        "jak padł, np. 'za 10 minut', 'o 18:30', 'jutro o 9'.",
    parameters = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("text") {
                put("type", "string")
                put("description", "O czym przypomnieć, krótko, np. 'wyjąć pranie'.")
            }
            putJsonObject("when") {
                put("type", "string")
                put("description", "Kiedy, np. 'za 10 minut' albo 'jutro o 9'.")
            }
        }
        putJsonArray("required") {
            add("text")
            add("when")
        }
        put("additionalProperties", false)
    },
)

/** Narzędzia jednej tury rozmowy. */
interface ToolBox {
    /** Narzędzia, które wolno dać temu silnikowi (polityka `sendMemory`). */
    fun specs(remote: Boolean): List<ToolSpec>

    /** Wykonanie narzędzia; błąd zwraca jako wynik z `isError`. */
    suspend fun call(call: ToolCall): ToolResult

    /** Pojęcia do bloku kontekstu, gdy model nie dostaje `iris_recall`. */
    suspend fun context(text: String, remote: Boolean): List<String>

    /** Wiersze o rozmowie i stanie IRIS do bloku kontekstu; [offered] to nazwy narzędzi tej tury. */
    fun notes(offered: List<String>, remote: Boolean): List<String> = emptyList()
}

internal fun JsonObject.stringArg(key: String): String? =
    (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
