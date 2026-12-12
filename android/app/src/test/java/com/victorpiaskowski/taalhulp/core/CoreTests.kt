package com.victorpiaskowski.taalhulp.core

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Answers by URL; URLs not listed behave like a switched-off computer. */
private class FakeHttp(vararg routes: Pair<String, Pair<Int, String>>) : HttpClient {
    val routes = routes.toMap().toMutableMap()
    val requests = mutableListOf<HttpRequest>()

    override suspend fun send(request: HttpRequest): HttpResponse {
        requests += request
        val (status, body) = routes[request.url] ?: throw NetworkException(NetworkException.Reason.TIMED_OUT)
        return HttpResponse(status, body)
    }
}

private fun chat(content: String) =
    JSONObject().put("choices", org.json.JSONArray().put(JSONObject()
        .put("message", JSONObject().put("content", content)).put("finish_reason", "stop"))).toString()

class LayoutTests {
    @Test fun lettersHaveFourRowsWithShiftAndDelete() {
        val layout = KeyboardLayout.make(KeyboardLanguage.DUTCH, KeyboardPage.LETTERS)
        assertEquals(4, layout.rows.size)
        assertEquals(10, layout.rows[0].size)
        assertEquals(KeyKind.Shift, layout.rows[2].first().kind)
        assertEquals(KeyKind.Delete, layout.rows[2].last().kind)
        assertTrue(layout.rows[3].any { it.kind == KeyKind.Space })
    }

    @Test fun germanUmlautComesFirst() {
        assertEquals("ä", KeyboardLayout.letterAlternates("a", KeyboardLanguage.GERMAN).first())
        assertEquals(listOf("é", "ë"), KeyboardLayout.letterAlternates("e", KeyboardLanguage.DUTCH).take(2))
        assertEquals(KeyboardLayout.letterAlternates("e", KeyboardLanguage.DUTCH).distinct(),
            KeyboardLayout.letterAlternates("e", KeyboardLanguage.DUTCH))
    }

    @Test fun periodOffersWebEndingsAndEmailGetsAt() {
        val layout = KeyboardLayout.make(KeyboardLanguage.DUTCH, KeyboardPage.LETTERS, FieldKind.EMAIL)
        val bottom = layout.rows.last().mapNotNull { it.character }
        assertEquals(listOf("@", "."), bottom)
        assertEquals(".nl", layout.rows.last().first { it.character == "." }.alternates.first())
    }

    @Test fun currentWordHandlesJoiners() {
        assertEquals("thu", currentWord("Ik ben thu"))
        assertEquals("", currentWord("Ik ben "))
        assertEquals("zo'n", currentWord("Het is zo'n"))
    }
}

class SettingsTests {
    @Test fun roundTrip() {
        val settings = TaalhulpSettings(currentLanguage = KeyboardLanguage.GERMAN, localModels = listOf("a", "b"),
            localThinking = true, aiProvider = AiProvider.CLAUDE, grammarLevel = GrammarLevel.POLISH)
        assertEquals(settings, TaalhulpSettings.fromJson(settings.toJson()))
    }

    @Test fun missingAndBrokenValuesGetDefaults() {
        val old = TaalhulpSettings.fromJson("""{"localModel": "gemma3:12b", "aiProvider": "SOMETHING_NEW"}""")
        assertEquals("gemma3:12b", old.localModel)
        assertEquals(TaalhulpSettings().aiProvider, old.aiProvider)
        assertEquals(TaalhulpSettings(), TaalhulpSettings.fromJson("not json"))
    }

    @Test fun nextLanguageWraps() {
        val s = TaalhulpSettings(enabledLanguages = listOf(KeyboardLanguage.DUTCH, KeyboardLanguage.ENGLISH), currentLanguage = KeyboardLanguage.ENGLISH)
        assertEquals(KeyboardLanguage.DUTCH, s.nextLanguage())
    }

    @Test fun choicesAndUrls() {
        val s = TaalhulpSettings(localModels = listOf("a", " a "), localModel = "c", localBackupModel = "a",
            translatorUrl = "", translatorBackupUrl = " http://pi:8020 ")
        assertEquals(listOf("a", "c"), s.localModelChoices)
        assertEquals(listOf("http://pi:8020"), s.translatorUrls)
    }
}

class GrammarTests {
    private val reply = """
        {"matches": [
          {"message": "Bedoelt u 'het'?", "shortMessage": "", "offset": 3, "length": 3,
           "replacements": [{"value": "het"}], "sentence": "Ik de huis.",
           "rule": {"id": "DE_HET", "issueType": "grammar", "category": {"id": "GRAMMAR"}}},
          {"message": "Stijl", "offset": 0, "length": 2, "replacements": [],
           "rule": {"id": "STYLE_X", "issueType": "style", "category": {"id": "STYLE"}}},
          {"message": "Out of range", "offset": 50, "length": 3, "replacements": [], "rule": {"id": "X"}}
        ]}
    """

    @Test fun parsesErrorsAndTipsAndSkipsBadOffsets() {
        val issues = LanguageToolClient.parse(reply, "Ik de huis.", GrammarLevel.ERRORS_AND_IMPROVEMENTS)
        assertEquals(2, issues.size)
        assertEquals("de ", issues[0].text)
        assertEquals(listOf("het"), issues[0].replacements)
        assertEquals(GrammarIssue.Kind.TIP, issues[1].kind)
        assertEquals(1, LanguageToolClient.parse(reply, "Ik de huis.", GrammarLevel.ERRORS_ONLY).size)
    }

    @Test fun ownServerFirstThenPublic() = runBlocking {
        val http = FakeHttp(TaalhulpSettings.PUBLIC_LANGUAGE_TOOL_URL to (200 to reply))
        val servers = LanguageToolClient.servers(TaalhulpSettings(languageToolUrl = "http://pc:8010/v2/check"), http)
        val result = GrammarResult.check("Ik de huis.", KeyboardLanguage.DUTCH, GrammarLevel.ERRORS_ONLY, servers)
        assertEquals(listOf("http://pc:8010/v2/check", TaalhulpSettings.PUBLIC_LANGUAGE_TOOL_URL), http.requests.map { it.url })
        assertEquals(1, result.issues.size)
        assertNull(result.warning)
        assertTrue(http.requests.last().body!!.contains("motherTongue=en-US"))
    }

    @Test fun liveIssuesDropChangedTextAndTheWordBeingTyped() {
        val issue = GrammarIssue(3, 2, "de", "", "", listOf("het"), "R", GrammarIssue.Kind.ERROR, "")
        val result = GrammarResult("Ik de huis", KeyboardLanguage.DUTCH, listOf(issue))
        assertEquals(1, result.liveIssues("Ik de huis ").size)
        assertEquals(0, result.liveIssues("Ik het huis ").size)
        assertEquals(0, result.liveIssues("Ik de").size, "still typing 'de'")
        assertEquals(0, result.liveIssues("Ik de huis ", setOf(issue.ignoreKey)).size)
    }
}

private fun assertEquals(expected: Int, actual: Int, message: String) = org.junit.Assert.assertEquals(message, expected.toLong(), actual.toLong())

class LocalAiTests {
    private fun client(http: HttpClient, url: String = "http://pc:11434/v1", thinking: Boolean = false) =
        OpenAiCompatibleClient.create(url, "qwen", thinking, http)!!

    @Test fun thinkingIsOffByDefault() {
        val body = JSONObject(client(FakeHttp()).makeRequest(AiRequest("", "", maxTokens = 2000)).body!!)
        assertEquals("none", body.getString("reasoning_effort"))
        assertEquals(2000, body.getInt("max_tokens"))
    }

    @Test fun thinkingGetsRoomToThink() {
        val request = client(FakeHttp(), thinking = true).makeRequest(AiRequest("", "", maxTokens = 2000))
        val body = JSONObject(request.body!!)
        assertFalse(body.has("reasoning_effort"))
        assertEquals(OpenAiCompatibleClient.THINKING_MAX_TOKENS, body.getInt("max_tokens"))
        assertEquals(600_000, request.timeoutMs)
    }

    @Test fun urlWithOneSlashIsRejected() {
        assertNull(OpenAiCompatibleClient.create("http:/100.93.100.59:11434/v1", "m"))
        assertEquals("http://100.93.100.59:11434/v1", OpenAiCompatibleClient.create("http://100.93.100.59:11434/v1/", "m")!!.baseUrl)
    }

    @Test fun serverThatRejectsReasoningEffortIsAskedAgain() = runBlocking {
        var calls = 0
        val http = HttpClient { request ->
            calls++
            if (JSONObject(request.body!!).has("reasoning_effort")) HttpResponse(400, """{"error": "unknown field reasoning_effort"}""")
            else HttpResponse(200, chat("ok"))
        }
        assertEquals("ok", client(http).complete(AiRequest("", "hi")))
        assertEquals(2, calls)
    }

    @Test fun cutOffWhileThinkingSaysSo() {
        val body = """{"choices": [{"message": {"content": "", "reasoning": "Let me think"}, "finish_reason": "length"}]}"""
        try {
            OpenAiCompatibleClient.parse(body)
            fail("expected an error")
        } catch (e: AiException) {
            assertTrue(e.message!!.contains("Let the model think"))
        }
    }

    @Test fun piTakesOverWhenPcIsOff() = runBlocking {
        val http = FakeHttp(
            "http://pi:11434/v1/models" to (200 to "{}"),
            "http://pi:11434/v1/chat/completions" to (200 to chat("from pi")),
        )
        val settings = TaalhulpSettings(aiProvider = AiProvider.LOCAL, localBaseUrl = "http://pc:11434/v1",
            localBackupBaseUrl = "http://pi:11434/v1", localModel = "big")
        assertEquals("from pi", AiClientFactory.make(settings, http).complete(AiRequest("", "hi")))
        // The backup uses the main model when no backup model is chosen.
        assertEquals("big", JSONObject(http.requests.last().body!!).getString("model"))
    }

    @Test fun pcIsUsedWhenOn() = runBlocking {
        val http = FakeHttp(
            "http://pc:11434/v1/models" to (200 to "{}"),
            "http://pc:11434/v1/chat/completions" to (200 to chat("from pc")),
            "http://pi:11434/v1/models" to (200 to "{}"),
        )
        val settings = TaalhulpSettings(localBaseUrl = "http://pc:11434/v1", localBackupBaseUrl = "http://pi:11434/v1")
        assertEquals("from pc", AiClientFactory.make(settings, http).complete(AiRequest("", "hi")))
        assertTrue(http.requests.none { it.url.contains("pi:") })
    }

    @Test fun bothOffSaysWhy() = runBlocking {
        val settings = TaalhulpSettings(localBaseUrl = "http://pc:11434/v1", localBackupBaseUrl = "http://pi:11434/v1")
        try {
            AiClientFactory.make(settings, FakeHttp()).complete(AiRequest("", "hi"))
            fail("expected an error")
        } catch (e: AiException) {
            assertTrue(e.message!!, e.message!!.contains("pc: no answer (timed out)") && e.message!!.contains("pi: no answer"))
        }
    }

    @Test fun listModels() = runBlocking {
        val http = FakeHttp("http://pc:11434/v1/models" to (200 to """{"data": [{"id": "z"}, {"id": "a"}]}"""))
        assertEquals(listOf("a", "z"), client(http).listModels())
    }
}

class AssistantTests {
    @Test fun decodesReviewWrappedInChatter() {
        val answer = """<think>hmm</think> Sure! ```json
            {"is_correct": false, "revised": "Ik heb het huis.", "summary": "One error.",
             "changes": [{"original": "de", "replacement": "het", "explanation": "huis is a het-word", "optional": false, "topic": "weird"}]}
            ```"""
        val review = Assistant.decodeReview(answer)
        assertFalse(review.isCorrect)
        assertEquals("Ik heb het huis.", review.revised)
        assertEquals("grammar", review.changes.single().topic)
    }

    @Test fun garbageIsAnError() {
        try {
            Assistant.decodeReview("no json here")
            fail("expected an error")
        } catch (e: AiException) {
            assertEquals(AiMessages.UNREADABLE, e.message)
        }
    }

    @Test fun schemasAreValidJsonAndPromptsCarryTheText() {
        JSONObject(Assistant.REVIEW_SCHEMA)
        JSONObject(Assistant.TRANSLATION_SCHEMA)
        val request = Assistant.checkRequest("Ik heb een fiets gekoopt.", KeyboardLanguage.DUTCH, GrammarLevel.ERRORS_ONLY)
        assertTrue(request.prompt.contains("<text>Ik heb een fiets gekoopt.</text>"))
        assertTrue(request.prompt.contains("Only report real errors"))
        assertEquals(4000 + 25 / 2, request.maxTokens)
    }

    @Test fun claudeParsesTextAndRefusal() {
        assertEquals("Hi", ClaudeClient.parse("""{"content": [{"type": "thinking"}, {"type": "text", "text": "Hi"}], "stop_reason": "end_turn"}"""))
        try {
            ClaudeClient.parse("""{"content": [], "stop_reason": "refusal"}""")
            fail("expected an error")
        } catch (e: AiException) {
            assertEquals(AiMessages.REFUSED, e.message)
        }
    }
}

class TranslationTests {
    private val health = """{"ok": true, "pairs": ["nl-en", "en-nl"], "device": "cpu"}"""

    @Test fun serverFallsBackToPi() = runBlocking {
        val http = FakeHttp(
            "http://pi:8020/health" to (200 to health),
            "http://pi:8020/translate" to (200 to """{"translation": "I am hungry."}"""),
        )
        val servers = listOf("http://pc:8020", "http://pi:8020").mapNotNull { TranslationServerClient.create(it, http) }
        val result = TranslationService(servers, null).translate("Ik heb honger.", KeyboardLanguage.DUTCH, KeyboardLanguage.ENGLISH)
        assertEquals(Translation("I am hungry.", ""), result)
    }

    @Test fun germanGoesToTheAi() = runBlocking {
        val http = FakeHttp(
            "http://pc:8020/health" to (200 to health),
            "http://ai/v1/chat/completions" to (200 to chat("""{"translation": "Ich habe Hunger.", "notes": ""}""")),
        )
        val servers = listOfNotNull(TranslationServerClient.create("http://pc:8020", http))
        val assistant = Assistant(OpenAiCompatibleClient.create("http://ai/v1", "m", http = http)!!)
        val result = TranslationService(servers, assistant).translate("Ik heb honger.", KeyboardLanguage.DUTCH, KeyboardLanguage.GERMAN)
        assertEquals("Ich habe Hunger.", result.translation)
        assertTrue(http.requests.none { it.url.endsWith("/translate") })
    }

    @Test fun serversOffWithoutAi() = runBlocking {
        val servers = listOfNotNull(TranslationServerClient.create("http://pc:8020", FakeHttp()))
        try {
            TranslationService(servers, null).translate("Hoi", KeyboardLanguage.DUTCH, KeyboardLanguage.ENGLISH)
            fail("expected an error")
        } catch (e: AiException) {
            assertTrue(e.message!!.contains("translation server"))
        }
    }
}
