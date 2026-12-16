package pl.iris.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.iris.core.Conversation
import pl.iris.core.MEMORY_DOMAINS
import pl.iris.core.Episode
import pl.iris.core.MemoryView
import pl.iris.core.Reminder
import pl.iris.core.atLabel
import pl.iris.core.describeEpisode
import java.time.ZoneId
import java.time.ZonedDateTime
import pl.iris.core.Texts

/**
 * "Pamięć IRIS" (spec, sekcja 14): przypomnienia z usuwaniem, ostatnie rozmowy i pojęcia od najsilniejszych
 * z usuwaniem pojedynczym, liczbą zapomnianych i eksportem.
 */
@Composable
fun MemoryScreen(
    conversation: Conversation,
    exactAlarms: Boolean,
    onAllowExact: () -> Unit,
    exportNotice: String?,
    onExport: () -> Unit,
    onBack: () -> Unit,
) {
    var view by remember { mutableStateOf<MemoryView?>(null) }
    var reminders by remember { mutableStateOf<List<Reminder>>(emptyList()) }
    var episodes by remember { mutableStateOf<List<Episode>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    suspend fun load() {
        try {
            val (v, r, e) = withContext(Dispatchers.IO) {
                Triple(conversation.memory(), conversation.reminders(), conversation.episodes(10))
            }
            view = v
            reminders = r
            episodes = e
            error = null
        } catch (_: Exception) {
            error = "Nie udało się wczytać pamięci."
        }
    }
    LaunchedEffect(Unit) { load() }
    val now = ZonedDateTime.now(ZoneId.systemDefault())

    Column(
        Modifier
            .fillMaxSize()
            .background(IrisColors.Bg)
            .safeDrawingPadding()
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Pamięć IRIS", color = IrisColors.Ink, fontFamily = FontFamily.Serif, fontSize = 24.sp)
        val current = view
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                Text(
                    "IRIS pamięta pojęcia z rozmów. Pojęcie rośnie, gdy wraca w rozmowie, i słabnie, gdy nie wraca, aż zostaje zapomniane. " +
                        "Liczby i dane wrażliwe nie są zapisywane. Naucz ją czegoś, mówiąc: zapamiętaj, że ...",
                    color = IrisColors.Ink2,
                    fontSize = 14.sp,
                )
            }
            if (error != null) item { Text(error.orEmpty(), color = IrisColors.Warn) }

            item { Section("Przypomnienia") }
            if (reminders.isEmpty()) {
                item { Text("Brak. Powiedz np.: przypomnij mi za 10 minut, że wyjąć pranie.", color = IrisColors.Ink2, fontSize = 14.sp) }
            } else if (!exactAlarms) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            "System nie pozwala na dokładne alarmy, więc przypomnienie może przyjść kilka minut później.",
                            color = IrisColors.Warn,
                            fontSize = 14.sp,
                        )
                        OutlinedButton(onClick = onAllowExact) { Text("Zezwól na dokładne alarmy") }
                    }
                }
            }
            items(reminders, key = { "r${it.id}" }) { r ->
                Card(title = r.text, meta = atLabel(r.dueAt, now)) {
                    scope.launch {
                        withContext(Dispatchers.IO) { conversation.cancelReminder(r.id) }
                        load()
                    }
                }
            }

            item { Section("Rozmowy") }
            if (episodes.isEmpty()) item { Text("Jeszcze nie było rozmów.", color = IrisColors.Ink2, fontSize = 14.sp) }
            items(episodes, key = { "e${it.id}" }) { e ->
                Text(describeEpisode(e, now, withConcepts = true), color = IrisColors.Ink, fontSize = 14.sp)
            }

            item { Section("Pojęcia") }
            when {
                current == null -> item { Text("Wczytuję pamięć.", color = IrisColors.Ink2) }
                current.concepts.isEmpty() -> item { Text("IRIS jeszcze nic nie pamięta.", color = IrisColors.Ink2) }
                else -> items(current.concepts, key = { it.concept.key }) { item ->
                    Card(title = item.concept.label, meta = Texts.conceptMeta(item), dot = domainColor(item.domain)) {
                        scope.launch {
                            withContext(Dispatchers.IO) { conversation.forget(item.concept.key) }
                            load()
                        }
                    }
                }
            }
            if (current != null && current.forgotten > 0) {
                item { Text("Zapomniane z czasem: ${current.forgotten}.", color = IrisColors.Ink2, fontSize = 14.sp) }
            }
            if (!current?.concepts.isNullOrEmpty()) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "Eksport zapisuje całą pamięć do pliku JSON, który wskażesz. Plik nie jest szyfrowany i zawiera dane osobiste, więc trzymaj go w bezpiecznym miejscu.",
                            color = IrisColors.Ink2,
                            fontSize = 14.sp,
                        )
                        if (exportNotice != null) Text(exportNotice, color = IrisColors.Ink)
                        OutlinedButton(onClick = onExport) { Text("Eksportuj do pliku") }
                    }
                }
            }
        }
        OutlinedButton(onClick = onBack) { Text("Zamknij") }
    }
}

@Composable
private fun Section(title: String) {
    Text(title, color = IrisColors.Ink, fontFamily = FontFamily.Serif, fontSize = 18.sp, modifier = Modifier.padding(top = 8.dp))
}

/** Wiersz listy z przyciskiem "Usuń"; [dot] to kolor domeny pojęcia jak na kuli pamięci w przeglądarce. */
@Composable
private fun Card(title: String, meta: String, dot: Color? = null, onDelete: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .border(1.dp, IrisColors.Line, RoundedCornerShape(12.dp))
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (dot != null) Box(Modifier.size(10.dp).background(dot, CircleShape))
        Column(Modifier.weight(1f)) {
            Text(title, color = IrisColors.Ink)
            Text(meta, color = IrisColors.Ink2, fontSize = 14.sp)
        }
        OutlinedButton(onClick = onDelete) { Text("Usuń") }
    }
}

private fun domainColor(id: String): Color {
    val rgb = (MEMORY_DOMAINS.firstOrNull { it.id == id } ?: MEMORY_DOMAINS.last()).rgb
    return Color(rgb[0], rgb[1], rgb[2])
}
