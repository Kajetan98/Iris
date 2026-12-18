package pl.iris.core

import java.io.File
import java.lang.reflect.Modifier
import java.util.regex.Pattern
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Wyrażenia regularne rdzenia działają też na Androidzie, gdzie java.util.regex to ICU: flaga (?U)
 * (UNICODE_CHARACTER_CLASS) i CANON_EQ rzucają tam wyjątek, choć JVM je przyjmuje. Test sprawdza wszystkie
 * wyrażenia z pól najwyższego poziomu (`private val X = Regex(...)`); ze zmienną IRIS_REGEX_DUMP zapisuje je
 * do pliku, który CI kompiluje w ICU (android/tools/icu_regex_check.cpp).
 */
class AndroidRegexTest {
    private val inlineU = Regex("\\(\\?[a-zA-Z]*U")

    private fun patterns(): List<Pair<String, Pattern>> {
        val root = File("build/classes/kotlin/main")
        return root.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }.flatMap { f ->
            val name = f.relativeTo(root).path.removeSuffix(".class").replace(File.separatorChar, '.')
            val cls = Class.forName(name, false, javaClass.classLoader)
            cls.declaredFields.filter { it.type == Regex::class.java && Modifier.isStatic(it.modifiers) }.map { field ->
                field.isAccessible = true
                "${cls.simpleName}.${field.name}" to (field.get(null) as Regex).toPattern()
            }
        }.sortedBy { it.first }.toList()
    }

    @Test
    fun `wyrazenia nie uzywaja flag nieobslugiwanych na Androidzie`() {
        val all = patterns()
        assertTrue(all.size >= 20, "znaleziono tylko ${all.size} wyrażeń: zmienił się układ klas?")
        val bad = all.filter { (_, p) ->
            p.flags() and (Pattern.UNICODE_CHARACTER_CLASS or Pattern.CANON_EQ) != 0 || inlineU.containsMatchIn(p.pattern())
        }
        assertTrue(bad.isEmpty(), "flaga (?U) albo CANON_EQ nie działa na Androidzie (użyj klas z PyText.kt): ${bad.map { it.first }}")

        System.getenv("IRIS_REGEX_DUMP")?.let { out ->
            File(out).writeText(
                all.joinToString("") { (name, p) ->
                    "${p.flags()}\t${p.pattern().toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }}\t$name\n"
                },
            )
        }
    }
}
