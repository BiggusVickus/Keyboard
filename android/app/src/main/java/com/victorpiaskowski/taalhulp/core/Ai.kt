package com.victorpiaskowski.taalhulp.core

import org.json.JSONArray
import org.json.JSONObject

/** How hard the model should think. Low is faster and cheaper. */
enum class AiEffort(val value: String) { LOW("low"), MEDIUM("medium") }

/** One question for the AI. */
data class AiRequest(
    val system: String,
    val prompt: String,
    /** A JSON Schema (as JSON text) the answer must follow, or null for a plain-text answer. */
    val schema: String? = null,
    val maxTokens: Int = 2000,
    val effort: AiEffort = AiEffort.LOW,
)

/** Anything that can answer an [AiRequest]: Claude or a local server. */
fun interface AiClient {
    /** The answer text (JSON text when the request has a schema). */
    suspend fun complete(request: AiRequest): String
}

/** Something went wrong; the message is shown to the user as it is. */
class AiException(message: String) : Exception(message)

object AiMessages {
    const val TRUNCATED = "The answer was cut off. Try a shorter text."
    const val EMPTY = "The AI gave an empty answer."
    const val UNREADABLE = "The AI's answer couldn't be read."
    const val REFUSED = "The AI declined to answer this one."

    fun http(status: Int, message: String): String = when (status) {
        401 -> "The API key was not accepted. Check it in the Taalhulp app."
        429 -> "Too many requests right now. Try again in a minute."
        else -> message.ifBlank { "The AI returned error $status." }
    }
}

/** Reading JSON out of model answers. */
object AiJson {
    private val thinking = Regex("<think>.*?</think>", RegexOption.DOT_MATCHES_ALL)

    /** Removes the <think>…</think> block that reasoning models put before their answer. */
    fun stripThinking(text: String): String = text.replace(thinking, "").trim()

    /** The JSON object in a model's answer, ignoring ```json fences and chatter around it. */
    fun extractObject(text: String): JSONObject? {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return try {
            JSONObject(text.substring(start, end + 1))
        } catch (e: Exception) {
            null
        }
    }

    fun decodeObject(text: String): JSONObject =
        extractObject(stripThinking(text)) ?: throw AiException(AiMessages.UNREADABLE)

    fun strings(array: JSONArray?): List<String> =
        if (array == null) emptyList() else (0 until array.length()).map { array.optString(it) }
}
