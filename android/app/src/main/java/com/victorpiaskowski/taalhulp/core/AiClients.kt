package com.victorpiaskowski.taalhulp.core

import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/** Calls the Claude Messages API directly over HTTPS. */
class ClaudeClient(apiKey: String, model: String, private val http: HttpClient = UrlConnectionHttpClient) : AiClient {
    val apiKey = apiKey.trim()
    val model = model.trim()

    override suspend fun complete(request: AiRequest): String {
        if (apiKey.isEmpty()) throw AiException("Add your Claude API key in the Taalhulp app (AI helper).")
        if (model.isEmpty()) throw AiException("Choose a Claude model in the Taalhulp app (AI helper).")
        val response = try {
            http.send(makeRequest(request))
        } catch (e: NetworkException) {
            throw AiException("Can't reach Claude: ${e.description}")
        }
        if (response.status != 200) throw AiException(AiMessages.http(response.status, errorMessage(response.body)))
        return parse(response.body)
    }

    fun makeRequest(request: AiRequest): HttpRequest {
        val body = JSONObject()
            .put("model", model)
            .put("max_tokens", request.maxTokens)
            .put("system", request.system)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", request.prompt)))
        val outputConfig = JSONObject()
        if (supportsEffort(model)) outputConfig.put("effort", request.effort.value)
        request.schema?.let { schema ->
            // Structured output: the answer is guaranteed to be JSON matching the schema.
            outputConfig.put("format", JSONObject().put("type", "json_schema").put("schema", JSONObject(schema)))
        }
        if (outputConfig.length() > 0) body.put("output_config", outputConfig)

        val headers = mutableMapOf(
            "content-type" to "application/json",
            "x-api-key" to apiKey,
            "anthropic-version" to API_VERSION,
        )
        if (supportsServerFallback(model)) {
            // If the model's safety filter declines a (harmless) request, the API retries it on a
            // suitable other model instead of returning a refusal.
            body.put("fallbacks", "default")
            headers["anthropic-beta"] = "server-side-fallback-2026-07-01"
        }
        return HttpRequest(ENDPOINT, "POST", headers, body.toString(), timeoutMs = 60_000)
    }

    companion object {
        const val ENDPOINT = "https://api.anthropic.com/v1/messages"
        const val API_VERSION = "2023-06-01"

        fun supportsEffort(model: String): Boolean = listOf(
            "claude-fable-5", "claude-mythos-5", "claude-opus-5", "claude-sonnet-5", "claude-haiku-5",
            "claude-opus-4-6", "claude-opus-4-7", "claude-opus-4-8", "claude-sonnet-4-6",
        ).any { model.startsWith(it) }

        fun supportsServerFallback(model: String): Boolean =
            model in setOf("claude-fable-5-1", "claude-opus-5-5", "claude-opus-5", "claude-sonnet-5-5")

        fun parse(body: String): String {
            val response = try {
                JSONObject(body)
            } catch (e: Exception) {
                throw AiException(AiMessages.UNREADABLE)
            }
            when (response.optString("stop_reason")) {
                "refusal" -> throw AiException(AiMessages.REFUSED)
                "max_tokens" -> throw AiException(AiMessages.TRUNCATED)
            }
            val content = response.optJSONArray("content") ?: JSONArray()
            // Only text blocks are the answer; thinking and fallback blocks are skipped.
            val text = (0 until content.length())
                .map { content.getJSONObject(it) }
                .filter { it.optString("type") == "text" }
                .joinToString("") { it.optString("text") }
                .trim()
            if (text.isEmpty()) throw AiException(AiMessages.EMPTY)
            return text
        }

        fun errorMessage(body: String): String = try {
            JSONObject(body).getJSONObject("error").optString("message")
        } catch (e: Exception) {
            ""
        }
    }
}

/**
 * Talks to your own server with an OpenAI-style /chat/completions endpoint, such as Ollama on the
 * PC or the Raspberry Pi. Create it with [create], which rejects unusable URLs.
 */
class OpenAiCompatibleClient private constructor(
    val baseUrl: String,
    val model: String,
    /**
     * Let reasoning models think before answering. Off: they answer straight away, many times
     * faster; on a 27B model, thinking can take minutes and use up the whole answer length.
     */
    val thinking: Boolean,
    private val http: HttpClient,
) : AiClient {

    val host: String get() = hostOf(baseUrl)

    override suspend fun complete(request: AiRequest): String {
        if (model.isEmpty()) throw AiException("Choose the local model in the Taalhulp app (AI helper).")
        var response = send(makeRequest(request))
        // "reasoning_effort: none" turns thinking off in Ollama; a server that doesn't know the field
        // may reject it. Then ask again without it.
        if (response.status == 400 && !thinking && response.body.contains("reasoning", ignoreCase = true)) {
            response = send(makeRequest(request, turnOffThinking = false))
        }
        if (response.status != 200) throw AiException(AiMessages.http(response.status, response.body))
        return parse(response.body)
    }

    private suspend fun send(request: HttpRequest): HttpResponse = try {
        http.send(request)
    } catch (e: NetworkException) {
        throw AiException("Can't reach your local AI server at $host: ${e.description}")
    }

    fun makeRequest(request: AiRequest, turnOffThinking: Boolean = true): HttpRequest {
        var system = request.system
        if (request.schema != null) {
            // Local servers don't all support structured output, so ask for the JSON in words.
            system += "\n\nAnswer with only a JSON object (no Markdown, no other text) that follows this JSON Schema:\n${request.schema}"
        }
        val body = JSONObject()
            .put("model", model)
            .put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", system))
                .put(JSONObject().put("role", "user").put("content", request.prompt)))
            .put("temperature", 0.2)
            .put("max_tokens", if (thinking) maxOf(request.maxTokens, THINKING_MAX_TOKENS) else request.maxTokens)
            .put("stream", false)
        if (!thinking && turnOffThinking) body.put("reasoning_effort", "none")
        // Local models can be slow, especially the first request after loading (up to a minute for a
        // 27B model), and much slower while thinking.
        return HttpRequest("$baseUrl/chat/completions", "POST", mapOf("Content-Type" to "application/json"),
            body.toString(), timeoutMs = if (thinking) 600_000 else 180_000)
    }

    /** Null when the server answers a quick check (GET /models), else why not. */
    suspend fun reachabilityProblem(timeoutMs: Int = 2500): String? = try {
        val response = http.send(HttpRequest("$baseUrl/models", timeoutMs = timeoutMs))
        if (response.status == 200) null else "it answered with error ${response.status}. Is the URL right (ending in /v1)?"
    } catch (e: CancellationException) {
        throw e
    } catch (e: NetworkException) {
        e.description
    } catch (e: Exception) {
        e.message ?: "unknown error"
    }

    /** The models installed on the server, sorted by name. */
    suspend fun listModels(): List<String> {
        val response = try {
            http.send(HttpRequest("$baseUrl/models", timeoutMs = 5000))
        } catch (e: NetworkException) {
            throw AiException("Can't reach $host: ${e.description}")
        }
        if (response.status != 200) throw AiException("The server answered with error ${response.status}. Does the URL end in /v1?")
        val data = try {
            JSONObject(response.body).getJSONArray("data")
        } catch (e: Exception) {
            throw AiException(AiMessages.UNREADABLE)
        }
        return (0 until data.length()).map { data.getJSONObject(it).optString("id") }.filter { it.isNotEmpty() }.sorted()
    }

    companion object {
        /** Answer length allowed while thinking: the thinking counts too. */
        const val THINKING_MAX_TOKENS = 16_000

        fun create(baseUrl: String, model: String, thinking: Boolean = false,
                   http: HttpClient = UrlConnectionHttpClient): OpenAiCompatibleClient? {
            val url = usableBaseUrl(baseUrl) ?: return null
            return OpenAiCompatibleClient(url, model.trim(), thinking, http)
        }

        fun parse(body: String): String {
            val choice = try {
                JSONObject(body).getJSONArray("choices").getJSONObject(0)
            } catch (e: Exception) {
                throw AiException(AiMessages.UNREADABLE)
            }
            val message = choice.optJSONObject("message") ?: JSONObject()
            val raw = if (message.isNull("content")) "" else message.optString("content")
            val text = AiJson.stripThinking(raw)
            if (text.isEmpty()) {
                val finishReason = choice.optString("finish_reason")
                val thought = message.optString("reasoning").isNotEmpty() || raw.contains("<think>")
                if (finishReason == "length" && thought) {
                    throw AiException("The model used up the whole answer length thinking. Turn off \"Let the model think\" in the Taalhulp app (AI helper).")
                }
                throw AiException(if (finishReason == "length") AiMessages.TRUNCATED else AiMessages.EMPTY)
            }
            return text
        }
    }
}

/**
 * Tries several AI servers in order, e.g. Ollama on the PC first and on the Raspberry Pi second.
 * A server that doesn't answer a quick check is skipped; one that fails while answering hands the
 * request to the next one.
 */
class FallbackAiClient(private val candidates: List<Candidate>) : AiClient {
    class Candidate(
        val name: String,
        val client: AiClient,
        /** Null when the server is up, else why it can't be used. */
        val problem: suspend () -> String?,
    ) {
        constructor(client: OpenAiCompatibleClient) : this(client.host, client, { client.reachabilityProblem() })
    }

    override suspend fun complete(request: AiRequest): String {
        var firstError: Exception? = null
        val skipped = mutableListOf<String>()
        for (candidate in candidates) {
            val problem = candidate.problem()
            if (problem != null) {
                skipped += "${candidate.name}: $problem"
                continue
            }
            try {
                return candidate.client.complete(request)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (firstError == null) firstError = e
            }
        }
        firstError?.let { throw it }
        throw AiException("Can't reach " + if (skipped.isEmpty()) "your AI server." else skipped.joinToString("\n"))
    }
}

/** Builds the AI client picked in settings. Throws [AiException] when it isn't set up. */
object AiClientFactory {
    fun make(settings: TaalhulpSettings, http: HttpClient = UrlConnectionHttpClient): AiClient = when (settings.aiProvider) {
        AiProvider.NONE -> throw AiException("Choose an AI helper in the Taalhulp app.")
        AiProvider.CLAUDE -> ClaudeClient(settings.claudeApiKey, settings.claudeModel, http)
        AiProvider.LOCAL -> {
            val main = OpenAiCompatibleClient.create(settings.localBaseUrl, settings.localModel, settings.localThinking, http)
                ?: throw AiException("Check the local server URL in the Taalhulp app (AI helper).")
            val candidates = mutableListOf(FallbackAiClient.Candidate(main))
            // The backup (e.g. the Raspberry Pi) answers when the main server (the PC) is off.
            if (settings.localBackupBaseUrl.isNotBlank()) {
                OpenAiCompatibleClient.create(settings.localBackupBaseUrl,
                    settings.localBackupModel.ifBlank { settings.localModel }, settings.localThinking, http)
                    ?.let { candidates += FallbackAiClient.Candidate(it) }
            }
            FallbackAiClient(candidates)
        }
    }
}
