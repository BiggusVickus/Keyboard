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
            {"changes": [{"original": "de huis", "replacement": "het huis", "explanation": "huis is a het-word", "optional": false, "topic": "weird"}],
             "is_correct": false, "summary": "One error."}
            ```"""
        val review = ReviewAnswer.decode(answer, "Ik heb de huis.\n")
        assertFalse(review.isCorrect)
        assertEquals("Ik heb het huis.\n", review.revised)
        assertEquals("grammar", review.changes.single().topic)
        assertEquals(0, review.unplacedChanges, "")
    }

    @Test fun garbageIsAnError() {
        try {
            ReviewAnswer.decode("no json here", "x")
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

private fun change(original: String, replacement: String) =
    SentenceReview.Change(original, replacement, explanation = "", optional = false, topic = "grammar")

class ReviewAnswerTests {
    @Test fun changesAreAppliedInOrder() {
        val text = "Ik heb het boek gelezen en het boek was goed."
        val (revised, unplaced) = ReviewAnswer.apply(listOf(change("het boek", "dat boek"), change("het boek", "het verhaal")), text)
        assertEquals("Ik heb dat boek gelezen en het verhaal was goed.", revised)
        assertEquals(0, unplaced, "")
    }

    @Test fun changesThatAreNotFoundAreLeftOut() {
        val (revised, unplaced) = ReviewAnswer.apply(
            listOf(change("", "x"), change("not there", "y"), change("huis", "het huis")), "Ik zie huis.")
        assertEquals("Ik zie het huis.", revised)
        assertEquals(2, unplaced, "")
    }

    @Test fun outOfOrderChangeIsLeftOut() {
        val (revised, unplaced) = ReviewAnswer.apply(listOf(change("b", "B"), change("a", "A")), "a b")
        assertEquals("a B", revised)
        assertEquals(1, unplaced, "")
    }

    @Test fun completedChangesInAPartialAnswer() {
        val partial = """{"changes": [{"original": "a \"quoted\" {brace}", "replacement": "b", "explanation": "x", "optional": false, "topic": "style"},
            {"original": "c", "replacement": "d", "explanation": "y", "optional": true, "topic": "grammar"},
            {"original": "e", "replacem"""
        assertEquals(listOf("a \"quoted\" {brace}", "c"), ReviewAnswer.completedChanges(partial).map { it.original })
    }

    @Test fun completedChangesStopAtTheEndOfTheList() {
        val answer = """```json {"changes": [{"original": "a", "replacement": "b", "explanation": "", "optional": false, "topic": "grammar"}], "is_correct": false, "summary": "{x}"}"""
        assertEquals(1, ReviewAnswer.completedChanges(answer).size, "")
    }

    @Test fun noChangesWhileThinkingOrBeforeTheList() {
        assertTrue(ReviewAnswer.completedChanges("""<think>{"changes": [{"original": "a"}]""").isEmpty())
        assertTrue(ReviewAnswer.completedChanges("""{"chan""").isEmpty())
        assertTrue(ReviewAnswer.completedChanges("").isEmpty())
    }

    @Test fun visibleAnswer() {
        assertEquals("{\"a\"" to false, AiJson.visibleAnswer("<think>hmm</think> {\"a\""))
        assertEquals("" to true, AiJson.visibleAnswer("<think>still going"))
    }

    @Test fun schemaListsChangesFirstWithoutRevisedText() {
        val schema = JSONObject(Assistant.REVIEW_SCHEMA)
        assertEquals(listOf("changes", "is_correct", "summary"), AiJson.strings(schema.getJSONArray("required")))
        assertFalse(schema.getJSONObject("properties").has("revised"))
        assertTrue("models write the fields in the schema's order",
            Assistant.REVIEW_SCHEMA.indexOf("\"changes\"") < Assistant.REVIEW_SCHEMA.indexOf("\"is_correct\""))
        assertTrue(Assistant.REVIEW_FIELDS.startsWith("Fill in the JSON fields in this order:\n- changes"))
    }
}

/** Collects the updates of a streamed answer. */
private suspend fun AiClient.updates(request: AiRequest = AiRequest("", "")): List<AiStreamUpdate> {
    val all = mutableListOf<AiStreamUpdate>()
    stream(request) { all += it }
    return all
}

class StreamingTests {
    private fun claudeEvents(lines: List<String>, stopReason: String = "end_turn"): String {
        val body = mutableListOf("event: message_start", """data: {"type": "message_start", "message": {"id": "msg_1"}}""", "")
        for (line in lines) body += listOf("event: x", "data: $line", "")
        body += listOf("""data: {"type": "message_delta", "delta": {"stop_reason": "$stopReason"}}""", "", """data: {"type": "message_stop"}""", "")
        return body.joinToString("\n")
    }

    private fun claude(body: String, status: Int = 200) =
        ClaudeClient("k", "claude-sonnet-5-5", FakeHttp(ClaudeClient.ENDPOINT to (status to body)))

    @Test fun claudeTextArrivesPieceByPiece() = runBlocking {
        val http = FakeHttp(ClaudeClient.ENDPOINT to (200 to claudeEvents(listOf(
            """{"type": "content_block_start", "index": 0, "content_block": {"type": "thinking", "thinking": ""}}""",
            """{"type": "content_block_delta", "index": 0, "delta": {"type": "thinking_delta", "thinking": ""}}""",
            """{"type": "content_block_start", "index": 1, "content_block": {"type": "text", "text": ""}}""",
            """{"type": "content_block_delta", "index": 1, "delta": {"type": "text_delta", "text": "Huis is "}}""",
            """{"type": "ping"}""",
            """{"type": "content_block_delta", "index": 1, "delta": {"type": "text_delta", "text": "a het-word."}}""",
        ))))
        val all = ClaudeClient("k", "claude-sonnet-5-5", http).updates()
        assertEquals(listOf("", "Huis is ", "Huis is a het-word.", "Huis is a het-word."), all.map { it.text })
        assertTrue(all.first().isThinking)
        assertTrue(JSONObject(http.requests.single().body!!).getBoolean("stream"))
    }

    @Test fun claudeRefusalIsAnError() = runBlocking {
        val body = claudeEvents(listOf("""{"type": "content_block_delta", "index": 0, "delta": {"type": "text_delta", "text": "{\"cha"}}"""), "refusal")
        try {
            claude(body).updates()
            fail("expected an error")
        } catch (e: AiException) {
            assertEquals(AiMessages.REFUSED, e.message)
        }
    }

    @Test fun claudeHttpErrorIsShown() = runBlocking {
        try {
            claude("""{"type": "error", "error": {"type": "overloaded_error", "message": "Overloaded"}}""", status = 529).updates()
            fail("expected an error")
        } catch (e: AiException) {
            assertEquals("Overloaded", e.message)
        }
    }

    @Test fun claudeErrorEventMidStream() = runBlocking {
        try {
            claude("event: error\n" + """data: {"type": "error", "error": {"type": "overloaded_error", "message": "Overloaded"}}""").updates()
            fail("expected an error")
        } catch (e: AiException) {
            assertEquals("Claude: Overloaded", e.message)
        }
    }

    private fun chunks(deltas: List<String>, finish: String = "stop"): String =
        (deltas.map { """data: {"choices": [{"index": 0, "delta": $it, "finish_reason": null}]}""" } +
            """data: {"choices": [{"index": 0, "delta": {}, "finish_reason": "$finish"}]}""" + "data: [DONE]")
            .joinToString("\n\n")

    private fun local(body: String, thinking: Boolean = false) = OpenAiCompatibleClient.create(
        "http://pc:11434/v1", "qwen3:14b", thinking, FakeHttp("http://pc:11434/v1/chat/completions" to (200 to body)))!!

    @Test fun localThinkBlockIsReportedAsThinking() = runBlocking {
        val all = local(chunks(listOf(
            """{"content": "<think>"}""", """{"content": "hmm"}""", """{"content": "</think>\n"}""",
            """{"content": "{\"translation\": "}""", """{"content": "\"Hallo\", \"notes\": \"\"}"}""",
        ))).updates()
        assertEquals(listOf(true, true), all.take(2).map { it.isThinking })
        assertEquals(AiStreamUpdate("""{"translation": "Hallo", "notes": ""}""", isThinking = false), all.last())
    }

    @Test fun localReasoningFieldIsThinking() = runBlocking {
        val all = local(chunks(listOf("""{"reasoning": "Let me see"}""", """{"content": "{}"}""")), thinking = true).updates()
        assertEquals(AiStreamUpdate("", isThinking = true), all.first())
        assertEquals("{}", all.last().text)
    }

    @Test fun localCutOffWhileThinkingSaysSo() = runBlocking {
        try {
            local(chunks(listOf("""{"reasoning": "on and on"}"""), finish = "length"), thinking = true).updates()
            fail("expected an error")
        } catch (e: AiException) {
            assertTrue(e.message!!.contains("Let the model think"))
        }
    }

    @Test fun eachChangeIsReportedWhenItIsComplete() = runBlocking {
        val pieces = listOf(
            """{"changes": [{"original": "woon", "replacement": "woonde", "explanation": "past", "optional": true, """,
            """"topic": "verbForms"}, {"original": "het stad", "replacement": "de stad", """,
            """"explanation": "de-word", "optional": false, "topic": "articles"}], "is_correct": false, "summary": "Two changes."}""",
        )
        val ai = object : AiClient {
            override suspend fun complete(request: AiRequest) = pieces.joinToString("")
            override suspend fun stream(request: AiRequest, onUpdate: suspend (AiStreamUpdate) -> Unit): String {
                onUpdate(AiStreamUpdate("", isThinking = true))
                var text = ""
                for (piece in pieces) {
                    text += piece
                    onUpdate(AiStreamUpdate(text, isThinking = false))
                }
                return text
            }
        }
        val reported = mutableListOf<ReviewProgress>()
        val review = Assistant(ai).check("Ik woon in het stad.", KeyboardLanguage.DUTCH, GrammarLevel.POLISH) { reported += it }
        assertEquals(listOf(true, false, false, false), reported.map { it.isThinking })
        assertEquals(listOf(0, 0, 1, 2), reported.map { it.changes.size })
        assertEquals("Ik woonde in de stad.", review.revised)
        assertEquals("Two changes.", review.summary)
    }

    @Test fun piTakesOverWhenPcFailsBeforeAnswering() = runBlocking {
        val failing = AiClient { throw AiException("boom") }
        val pi = AiClient { "{}" }
        val client = FallbackAiClient(listOf(
            FallbackAiClient.Candidate("pc", failing) { null },
            FallbackAiClient.Candidate("pi", pi) { null },
        ))
        assertEquals("{}", client.updates().last().text)
    }
}
