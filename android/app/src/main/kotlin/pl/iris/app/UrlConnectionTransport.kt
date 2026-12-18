package pl.iris.app

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import pl.iris.core.HttpGet
import pl.iris.core.HttpResponse
import pl.iris.core.HttpTransport
import pl.iris.core.TransportException

/**
 * Transport HTTP z platformy (HttpURLConnection), bez dodatkowych bibliotek. Treść żądania i odpowiedzi
 * (rozmowa, klucz API) nie jest logowana.
 */
class UrlConnectionTransport : HttpTransport, HttpGet {
    override suspend fun post(url: String, headers: Map<String, String>, body: String, timeoutMs: Long): HttpResponse =
        try {
            runInterruptible(Dispatchers.IO) { execute(url, headers, body, timeoutMs.toInt()) }
        } catch (e: IOException) {
            throw TransportException("błąd sieci: ${e.javaClass.simpleName}", e)
        }

    /**
     * Odpowiedź strumieniowa (SSE): wiersze trafiają do [onLine] w trakcie. `readTimeout` to najdłuższa przerwa między
     * fragmentami; anulowanie tury zamyka połączenie.
     */
    override suspend fun postStream(
        url: String,
        headers: Map<String, String>,
        body: String,
        timeoutMs: Long,
        onLine: suspend (String) -> Unit,
    ): HttpResponse = withContext(Dispatchers.IO) {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = minOf(timeoutMs.toInt(), 15_000)
            connection.readTimeout = timeoutMs.toInt()
            connection.doOutput = true
            connection.instanceFollowRedirects = false
            for ((k, v) in headers) connection.setRequestProperty(k, v)
            connection.setRequestProperty("accept", "text/event-stream")
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            if (status !in 200..299) {
                val text = connection.errorStream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
                return@withContext HttpResponse(status, text)
            }
            coroutineScope {
                // Odczyt blokuje wątek; anulowanie zamyka połączenie, więc readLine kończy się wyjątkiem.
                val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        connection.disconnect()
                    }
                }
                try {
                    connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            onLine(line)
                        }
                    }
                } finally {
                    watcher.cancel()
                }
            }
            HttpResponse(status, "")
        } catch (e: IOException) {
            throw TransportException("błąd sieci: ${e.javaClass.simpleName}", e)
        } finally {
            connection.disconnect()
        }
    }

    override suspend fun get(url: String, timeoutMs: Long): HttpResponse = get(url, emptyMap(), timeoutMs)

    override suspend fun get(url: String, headers: Map<String, String>, timeoutMs: Long): HttpResponse =
        try {
            runInterruptible(Dispatchers.IO) {
                val connection = URL(url).openConnection() as HttpURLConnection
                try {
                    connection.connectTimeout = timeoutMs.toInt()
                    connection.readTimeout = timeoutMs.toInt()
                    for ((k, v) in headers) connection.setRequestProperty(k, v)
                    connection.instanceFollowRedirects = true // pliki wydań GitHuba są przekierowane na inny host
                    val status = connection.responseCode
                    val stream = if (status >= 400) connection.errorStream else connection.inputStream
                    HttpResponse(status, stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty())
                } finally {
                    connection.disconnect()
                }
            }
        } catch (e: IOException) {
            throw TransportException("błąd sieci: ${e.javaClass.simpleName}", e)
        }

    private fun execute(url: String, headers: Map<String, String>, body: String, timeoutMs: Int): HttpResponse {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = minOf(timeoutMs, 15_000)
            connection.readTimeout = timeoutMs
            connection.doOutput = true
            connection.instanceFollowRedirects = false
            for ((k, v) in headers) connection.setRequestProperty(k, v)
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            val stream = if (status >= 400) connection.errorStream else connection.inputStream
            val text = stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
            return HttpResponse(status, text)
        } finally {
            connection.disconnect()
        }
    }
}
