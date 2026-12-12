package com.victorpiaskowski.taalhulp.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.IOException
import kotlin.coroutines.coroutineContext
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.UnknownHostException

data class HttpRequest(
    val url: String,
    val method: String = "GET",
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null,
    val timeoutMs: Int = 10_000,
)

data class HttpResponse(val status: Int, val body: String)

/** Sends one HTTP request. The real one uses HttpURLConnection; tests pass a fake. */
fun interface HttpClient {
    suspend fun send(request: HttpRequest): HttpResponse

    /**
     * Sends the request and hands over the body line by line as it arrives (streamed AI answers).
     * Only a 200 answer is streamed (its body comes back empty); any other comes back whole.
     * This default reads the whole body first; fakes in tests use it.
     */
    suspend fun stream(request: HttpRequest, onLine: suspend (String) -> Unit): HttpResponse {
        val response = send(request)
        if (response.status != 200) return response
        for (line in response.body.lines()) onLine(line)
        return HttpResponse(200, "")
    }
}

/** A request that never got an answer, with the reason in words that point to the fix. */
class NetworkException(val reason: Reason, cause: Throwable? = null) : IOException(reason.name, cause) {
    enum class Reason { TIMED_OUT, REFUSED, HOST_NOT_FOUND, OTHER }

    val description: String
        get() = when (reason) {
            Reason.TIMED_OUT -> "no answer (timed out). Is the computer on, and Tailscale on on the phone?"
            Reason.REFUSED -> "the computer refused the connection. Is the server running, and listening on 0.0.0.0?"
            Reason.HOST_NOT_FOUND -> "the address wasn't found. Check the server URL in the Taalhulp app."
            Reason.OTHER -> "network error (${cause?.javaClass?.simpleName ?: "unknown"}). Is the computer on and the server running?"
        }
}

object UrlConnectionHttpClient : HttpClient {
    override suspend fun send(request: HttpRequest): HttpResponse =
        exchange(request) { status, reader -> HttpResponse(status, reader?.readText() ?: "") }

    /** While streaming, the read timeout is the longest pause between two lines, not the whole answer. */
    override suspend fun stream(request: HttpRequest, onLine: suspend (String) -> Unit): HttpResponse =
        exchange(request) { status, reader ->
            if (status != 200) return@exchange HttpResponse(status, reader?.readText() ?: "")
            while (reader != null) {
                coroutineContext.ensureActive()
                onLine(reader.readLine() ?: break)
            }
            HttpResponse(200, "")
        }

    private suspend fun <T> exchange(request: HttpRequest, read: suspend (Int, BufferedReader?) -> T): T = withContext(Dispatchers.IO) {
        val connection = try {
            URL(request.url).openConnection() as HttpURLConnection
        } catch (e: Exception) {
            throw NetworkException(NetworkException.Reason.HOST_NOT_FOUND, e)
        }
        // Closing the keyboard's panel cancels the request: drop the connection at once instead of
        // reading on until the answer ends.
        val onCancel = coroutineContext[Job]?.invokeOnCompletion { connection.disconnect() }
        try {
            connection.requestMethod = request.method
            connection.connectTimeout = request.timeoutMs
            connection.readTimeout = request.timeoutMs
            request.headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            if (request.body != null) {
                connection.doOutput = true
                connection.outputStream.use { it.write(request.body.toByteArray(Charsets.UTF_8)) }
            }
            val status = connection.responseCode
            val stream = if (status >= 400) connection.errorStream else connection.inputStream
            val reader = stream?.bufferedReader(Charsets.UTF_8)
            if (reader == null) read(status, null) else reader.use { read(status, it) }
        } catch (e: SocketTimeoutException) {
            throw NetworkException(NetworkException.Reason.TIMED_OUT, e)
        } catch (e: NoRouteToHostException) {
            throw NetworkException(NetworkException.Reason.TIMED_OUT, e)
        } catch (e: ConnectException) {
            throw NetworkException(NetworkException.Reason.REFUSED, e)
        } catch (e: UnknownHostException) {
            throw NetworkException(NetworkException.Reason.HOST_NOT_FOUND, e)
        } catch (e: IOException) {
            throw NetworkException(NetworkException.Reason.OTHER, e)
        } finally {
            onCancel?.dispose()
            connection.disconnect()
        }
    }
}

/**
 * The base URL of one of your own servers, or null when it isn't usable. "http:/host" (one slash)
 * parses without a host, so it is rejected here instead of failing later with a confusing error.
 */
fun usableBaseUrl(text: String): String? {
    val trimmed = text.trim().trimEnd('/')
    val uri = try {
        URI(trimmed)
    } catch (e: Exception) {
        return null
    }
    if (uri.scheme != "http" && uri.scheme != "https") return null
    if (uri.host.isNullOrEmpty()) return null
    return trimmed
}

/** The host of a URL, for messages ("Can't reach 192.168.1.20"). */
fun hostOf(url: String): String = try {
    URI(url).host ?: url
} catch (e: Exception) {
    url
}
