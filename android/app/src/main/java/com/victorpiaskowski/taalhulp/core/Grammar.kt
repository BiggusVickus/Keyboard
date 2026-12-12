package com.victorpiaskowski.taalhulp.core

import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.net.URLEncoder

/** One thing the grammar check found. Offsets are in UTF-16 units, like Kotlin string indices. */
data class GrammarIssue(
    val offset: Int,
    val length: Int,
    /** The words the issue is about. */
    val text: String,
    /** The checker's own message, in the language of the text. */
    val message: String,
    val shortMessage: String,
    /** Possible fixes, best first. */
    val replacements: List<String>,
    val ruleId: String,
    val kind: Kind,
    /** The sentence the issue is in, for Explain. */
    val sentence: String,
) {
    enum class Kind {
        /** Wrong: red chip. */
        ERROR,
        /** Optional: what you wrote is also correct. Blue chip. */
        TIP,
    }

    val end: Int get() = offset + length

    /** Ignore hides every issue with the same rule and text until the keyboard closes. */
    val ignoreKey: String get() = "$ruleId|$text"
}

/** Talks to a LanguageTool server (yours, or the free public one). API: https://languagetool.org/http-api/ */
class LanguageToolClient(val endpoint: String, private val timeoutMs: Int = 10_000, private val http: HttpClient = UrlConnectionHttpClient) {

    suspend fun check(text: String, language: KeyboardLanguage, level: GrammarLevel): List<GrammarIssue> {
        val fields = mutableListOf("text" to text, "language" to language.languageToolCode)
        // Lets LanguageTool spot English "false friends" in Dutch and German.
        if (language != KeyboardLanguage.ENGLISH) fields += "motherTongue" to "en-US"
        // "picky" turns on extra style rules; only wanted at the Polish level.
        if (level == GrammarLevel.POLISH) fields += "level" to "picky"
        val body = fields.joinToString("&") { (key, value) -> "$key=${URLEncoder.encode(value, "UTF-8")}" }
        val response = http.send(HttpRequest(endpoint, "POST", mapOf(
            "Content-Type" to "application/x-www-form-urlencoded; charset=utf-8",
            "Accept" to "application/json",
        ), body, timeoutMs))
        when (response.status) {
            200 -> {}
            429 -> throw GrammarCheckException("LanguageTool is busy, trying again soon")
            else -> throw GrammarCheckException("LanguageTool error ${response.status}")
        }
        return parse(response.body, text, level)
    }

    companion object {
        /**
         * Your own server first (if set), then the free public server as a backup. Yours gets a short
         * timeout, so when it's off or out of reach the check quickly moves on to the public one.
         */
        fun servers(settings: TaalhulpSettings, http: HttpClient = UrlConnectionHttpClient): List<LanguageToolClient> {
            val own = settings.ownLanguageToolUrl?.let { usableBaseUrl(it) }?.let { LanguageToolClient(it, 3000, http) }
            return listOfNotNull(own, LanguageToolClient(TaalhulpSettings.PUBLIC_LANGUAGE_TOOL_URL, 10_000, http))
        }

        fun parse(body: String, text: String, level: GrammarLevel): List<GrammarIssue> {
            val matches = JSONObject(body).optJSONArray("matches") ?: return emptyList()
            return (0 until matches.length()).mapNotNull { index ->
                val match = matches.getJSONObject(index)
                val offset = match.optInt("offset", -1)
                val length = match.optInt("length", 0)
                if (offset < 0 || length <= 0 || offset + length > text.length) return@mapNotNull null
                val rule = match.optJSONObject("rule") ?: JSONObject()
                val category = rule.optJSONObject("category")?.optString("id")
                val issueKind = kind(rule.optString("issueType").ifEmpty { null }, category)
                if (issueKind == GrammarIssue.Kind.TIP && !level.showsImprovements) return@mapNotNull null
                val replacements = match.optJSONArray("replacements")
                GrammarIssue(
                    offset = offset,
                    length = length,
                    text = text.substring(offset, offset + length),
                    message = match.optString("message"),
                    shortMessage = match.optString("shortMessage"),
                    replacements = (0 until (replacements?.length() ?: 0)).map { replacements!!.getJSONObject(it).optString("value") }.take(5),
                    ruleId = rule.optString("id"),
                    kind = issueKind,
                    sentence = match.optString("sentence").ifEmpty { text },
                )
            }
        }

        /** Style and register suggestions are optional tips; everything else is an error. */
        fun kind(issueType: String?, categoryId: String?): GrammarIssue.Kind {
            val tipTypes = setOf("style", "register", "locale-violation")
            val tipCategories = setOf("STYLE", "REDUNDANCY", "COLLOQUIALISMS", "PLAIN_ENGLISH", "GENDER_NEUTRALITY")
            return if (issueType in tipTypes || categoryId in tipCategories) GrammarIssue.Kind.TIP else GrammarIssue.Kind.ERROR
        }
    }
}

class GrammarCheckException(message: String) : Exception(message)

/** The outcome of checking one piece of text. */
data class GrammarResult(
    val text: String,
    val language: KeyboardLanguage,
    val issues: List<GrammarIssue>,
    /** Set when LanguageTool couldn't be used. */
    val warning: String? = null,
) {
    /**
     * The issues that still fit [context] (the text before the cursor now), so chips never point at
     * text that has since changed, and not the word that is still being typed.
     */
    fun liveIssues(context: CharSequence, ignored: Set<String> = emptySet()): List<GrammarIssue> {
        val wordStart = context.length - currentWord(context).length
        val typing = wordStart < context.length
        return issues.filter { issue ->
            issue.ignoreKey !in ignored &&
                issue.end <= context.length &&
                context.substring(issue.offset, issue.end) == issue.text &&
                !(typing && issue.end > wordStart)
        }
    }

    companion object {
        /** Asks each server in turn until one answers. */
        suspend fun check(text: String, language: KeyboardLanguage, level: GrammarLevel,
                          servers: List<LanguageToolClient>): GrammarResult {
            var warning: String? = null
            for (server in servers) {
                try {
                    return GrammarResult(text, language, server.check(text, language, level))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: GrammarCheckException) {
                    warning = e.message
                } catch (e: Exception) {
                    warning = "Grammar check unavailable (no connection)"
                }
            }
            return GrammarResult(text, language, emptyList(), warning)
        }
    }
}
