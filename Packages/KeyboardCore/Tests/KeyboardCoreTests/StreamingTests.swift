import XCTest
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
@testable import KeyboardCore

private func change(_ original: String, _ replacement: String) -> SentenceReview.Change {
    SentenceReview.Change(original: original, replacement: replacement, explanation: "", optional: false, topic: "grammar")
}

final class ReviewAnswerTests: XCTestCase {
    func testChangesAreAppliedInOrder() {
        let text = "Ik heb het boek gelezen en het boek was goed."
        let (revised, unplaced) = ReviewAnswer.apply([change("het boek", "dat boek"), change("het boek", "het verhaal")], to: text)
        XCTAssertEqual(revised, "Ik heb dat boek gelezen en het verhaal was goed.", "the second change is looked for after the first")
        XCTAssertEqual(unplaced, 0)
    }

    func testChangesThatAreNotFoundAreLeftOut() {
        let (revised, unplaced) = ReviewAnswer.apply([change("", "x"), change("not there", "y"), change("huis", "het huis")],
                                                     to: "Ik zie huis.")
        XCTAssertEqual(revised, "Ik zie het huis.")
        XCTAssertEqual(unplaced, 2)
    }

    func testOutOfOrderChangeIsLeftOut() {
        let (revised, unplaced) = ReviewAnswer.apply([change("b", "B"), change("a", "A")], to: "a b")
        XCTAssertEqual(revised, "a B")
        XCTAssertEqual(unplaced, 1)
    }

    func testDecodeBuildsTheRevisedText() throws {
        let answer = """
            {"changes": [{"original": "het stad", "replacement": "de stad", "explanation": "stad is a de-word.",
              "optional": false, "topic": "articles"}], "is_correct": false, "summary": "One error."}
            """
        let review = try ReviewAnswer.decode(answer, for: "Ik woon in het stad.\n")
        XCTAssertEqual(review.revised, "Ik woon in de stad.\n")
        XCTAssertFalse(review.isCorrect)
        XCTAssertEqual(review.summary, "One error.")
        XCTAssertEqual(review.unplacedChanges, 0)
    }

    func testCompletedChangesInAPartialAnswer() {
        let partial = """
            {"changes": [{"original": "a \\"quoted\\" {brace}", "replacement": "b", "explanation": "x", "optional": false, "topic": "style"},
            {"original": "c", "replacement": "d", "explanation": "y", "optional": true, "topic": "grammar"},
            {"original": "e", "replacem
            """
        let changes = ReviewAnswer.completedChanges(in: partial)
        XCTAssertEqual(changes.map(\.original), ["a \"quoted\" {brace}", "c"], "the unfinished third change is not shown yet")
    }

    func testCompletedChangesStopAtTheEndOfTheList() {
        let answer = #"```json {"changes": [{"original": "a", "replacement": "b", "explanation": "", "optional": false, "topic": "grammar"}], "is_correct": false, "summary": "{x}"}"#
        XCTAssertEqual(ReviewAnswer.completedChanges(in: answer).count, 1)
    }

    func testNoChangesWhileThinkingOrBeforeTheList() {
        XCTAssertEqual(ReviewAnswer.completedChanges(in: #"<think>{"changes": [{"original": "a"}]"#), [])
        XCTAssertEqual(ReviewAnswer.completedChanges(in: #"{"chan"#), [])
        XCTAssertEqual(ReviewAnswer.completedChanges(in: ""), [])
    }

    func testVisibleAnswer() {
        XCTAssertEqual(AIJSON.visibleAnswer("<think>hmm</think> {\"a\"").text, "{\"a\"")
        XCTAssertFalse(AIJSON.visibleAnswer("<think>hmm</think> {").isThinking)
        XCTAssertTrue(AIJSON.visibleAnswer("<think>still going").isThinking)
        XCTAssertEqual(AIJSON.visibleAnswer("<think>still going").text, "")
    }
}

/// Collects the updates of a stream.
private func updates(of stream: AsyncThrowingStream<AIStreamUpdate, Error>) async throws -> [AIStreamUpdate] {
    var all: [AIStreamUpdate] = []
    for try await update in stream { all.append(update) }
    return all
}

final class ClaudeStreamingTests: XCTestCase {
    private func events(_ lines: [String], stopReason: String = "end_turn") -> String {
        var body = ["event: message_start", #"data: {"type": "message_start", "message": {"id": "msg_1"}}"#, ""]
        for line in lines { body += ["event: x", "data: \(line)", ""] }
        body += [#"data: {"type": "message_delta", "delta": {"stop_reason": "\#(stopReason)"}}"#, "",
                 #"data: {"type": "message_stop"}"#, ""]
        return body.joined(separator: "\n")
    }

    func testTextArrivesPieceByPiece() async throws {
        let http = FakeHTTPClient(json: events([
            #"{"type": "content_block_start", "index": 0, "content_block": {"type": "thinking", "thinking": ""}}"#,
            #"{"type": "content_block_delta", "index": 0, "delta": {"type": "thinking_delta", "thinking": ""}}"#,
            #"{"type": "content_block_start", "index": 1, "content_block": {"type": "text", "text": ""}}"#,
            #"{"type": "content_block_delta", "index": 1, "delta": {"type": "text_delta", "text": "Huis is "}}"#,
            #"{"type": "ping"}"#,
            #"{"type": "content_block_delta", "index": 1, "delta": {"type": "text_delta", "text": "a het-word."}}"#,
        ]))
        let client = ClaudeClient(apiKey: "k", model: "claude-sonnet-5-5", http: http)
        let all = try await updates(of: client.stream(AIRequest(system: "", prompt: "")))
        XCTAssertEqual(all.map(\.text), ["", "Huis is ", "Huis is a het-word.", "Huis is a het-word."])
        XCTAssertEqual(all.first?.isThinking, true)
        XCTAssertEqual(http.lastBodyJSON?["stream"] as? Bool, true)
    }

    func testRefusalEndsTheStreamWithAnError() async {
        let http = FakeHTTPClient(json: events([
            #"{"type": "content_block_delta", "index": 0, "delta": {"type": "text_delta", "text": "{\"cha"}}"#,
        ], stopReason: "refusal"))
        await assertThrows(AIError.refused) {
            _ = try await updates(of: ClaudeClient(apiKey: "k", model: "claude-opus-5-5", http: http).stream(AIRequest(system: "", prompt: "")))
        }
    }

    func testHTTPErrorIsShown() async {
        let http = FakeHTTPClient(status: 529, json: #"{"type": "error", "error": {"type": "overloaded_error", "message": "Overloaded"}}"#)
        await assertThrows(AIError.http(status: 529, message: "Overloaded")) {
            _ = try await updates(of: ClaudeClient(apiKey: "k", model: "claude-opus-5-5", http: http).stream(AIRequest(system: "", prompt: "")))
        }
    }

    func testErrorEventMidStream() async {
        let http = FakeHTTPClient(json: "event: error\n" + #"data: {"type": "error", "error": {"type": "overloaded_error", "message": "Overloaded"}}"#)
        await assertThrows(AIError.unavailable("Claude: Overloaded")) {
            _ = try await updates(of: ClaudeClient(apiKey: "k", model: "claude-opus-5-5", http: http).stream(AIRequest(system: "", prompt: "")))
        }
    }
}

final class LocalStreamingTests: XCTestCase {
    private func chunks(_ deltas: [String], finish: String = "stop") -> String {
        var body = deltas.map { #"data: {"choices": [{"index": 0, "delta": \#($0), "finish_reason": null}]}"# + "\n" }
        body.append(#"data: {"choices": [{"index": 0, "delta": {}, "finish_reason": "\#(finish)"}]}"# + "\n")
        body.append("data: [DONE]\n")
        return body.joined(separator: "\n")
    }

    func testThinkBlockIsReportedAsThinking() async throws {
        let http = FakeHTTPClient(json: chunks([
            #"{"content": "<think>"}"#, #"{"content": "hmm"}"#, #"{"content": "</think>\n"}"#,
            #"{"content": "{\"translation\": "}"#, #"{"content": "\"Hallo\", \"notes\": \"\"}"}"#,
        ]))
        let client = try XCTUnwrap(OpenAICompatibleClient(baseURLString: "http://pc:11434/v1", model: "qwen3:14b", http: http))
        let all = try await updates(of: client.stream(AIRequest(system: "", prompt: "")))
        XCTAssertEqual(all.prefix(2).map(\.isThinking), [true, true])
        XCTAssertEqual(all.last, AIStreamUpdate(text: #"{"translation": "Hallo", "notes": ""}"#, isThinking: false))
        XCTAssertEqual(http.lastBodyJSON?["stream"] as? Bool, true)
    }

    func testReasoningFieldIsThinking() async throws {
        let http = FakeHTTPClient(json: chunks([#"{"reasoning": "Let me see"}"#, #"{"content": "{}"}"#]))
        let client = try XCTUnwrap(OpenAICompatibleClient(baseURLString: "http://pc:11434/v1", model: "m", thinking: true, http: http))
        let all = try await updates(of: client.stream(AIRequest(system: "", prompt: "")))
        XCTAssertEqual(all.first, AIStreamUpdate(text: "", isThinking: true))
        XCTAssertEqual(all.last?.text, "{}")
    }

    func testCutOffWhileThinkingSaysSo() async {
        let http = FakeHTTPClient(json: chunks([#"{"reasoning": "on and on"}"#], finish: "length"))
        let client = OpenAICompatibleClient(baseURLString: "http://pc:11434/v1", model: "m", thinking: true, http: http)!
        do {
            _ = try await updates(of: client.stream(AIRequest(system: "", prompt: "")))
            XCTFail("expected an error")
        } catch {
            XCTAssertTrue((error as? AIError)?.errorDescription?.contains("Let the model think") ?? false)
        }
    }
}

/// An AI that writes its answer in the given pieces.
private struct StreamingAI: AIClient {
    let pieces: [String]

    func complete(_ request: AIRequest) async throws -> String { pieces.joined() }

    func stream(_ request: AIRequest) -> AsyncThrowingStream<AIStreamUpdate, Error> {
        AsyncThrowingStream { continuation in
            continuation.yield(AIStreamUpdate(text: "", isThinking: true))
            var text = ""
            for piece in pieces {
                text += piece
                continuation.yield(AIStreamUpdate(text: text, isThinking: false))
            }
            continuation.finish()
        }
    }
}

final class AssistantStreamingTests: XCTestCase {
    @MainActor
    func testEachChangeIsReportedWhenItIsComplete() async throws {
        let ai = StreamingAI(pieces: [
            #"{"changes": [{"original": "woon", "replacement": "woonde", "explanation": "past", "optional": true, "#,
            #""topic": "verbForms"}, {"original": "het stad", "replacement": "de stad", "#,
            #""explanation": "de-word", "optional": false, "topic": "articles"}], "is_correct": false, "summary": "Two changes."}"#,
        ])
        var reported: [ReviewProgress] = []
        let review = try await Assistant(client: ai).check("Ik woon in het stad.", language: .dutch, level: .polish) {
            reported.append($0)
        }
        XCTAssertEqual(reported.map(\.isThinking), [true, false, false, false])
        XCTAssertEqual(reported.map(\.changes.count), [0, 0, 1, 2], "each change shows as soon as it is complete")
        XCTAssertEqual(review.revised, "Ik woonde in de stad.")
        XCTAssertEqual(review.summary, "Two changes.")
    }

    func testRequestsListChangesFirstWithoutRevisedText() throws {
        let schema = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(Assistant.reviewSchema.utf8)) as? [String: Any])
        XCTAssertEqual(schema["required"] as? [String], ["changes", "is_correct", "summary"])
        XCTAssertNil((schema["properties"] as? [String: Any])?["revised"])
        let firstProperty = Assistant.reviewSchema.range(of: "\"changes\"")!.lowerBound
        XCTAssertLessThan(firstProperty, Assistant.reviewSchema.range(of: "\"is_correct\"")!.lowerBound,
                          "models write the fields in the schema's order")
        XCTAssertTrue(Assistant.reviewFields.hasPrefix("Fill in the JSON fields in this order:\n- changes"))
    }
}

/// The PC's server breaks before answering: the Pi takes over.
private struct FailingAI: AIClient {
    func complete(_ request: AIRequest) async throws -> String { throw AIError.http(status: 500, message: "boom") }
}

final class FallbackStreamingTests: XCTestCase {
    func testNextServerTakesOverWhenTheFirstFailsBeforeAnswering() async throws {
        let client = FallbackAIClient([
            .init(name: "pc", client: FailingAI(), problem: { nil }),
            .init(name: "pi", client: StreamingAI(pieces: ["{}"]), problem: { nil }),
        ])
        let all = try await updates(of: client.stream(AIRequest(system: "", prompt: "")))
        XCTAssertEqual(all.last?.text, "{}")
    }

    func testSwitchedOffServerIsSkipped() async throws {
        let client = FallbackAIClient([
            .init(name: "pc", client: FailingAI(), problem: { "off" }),
            .init(name: "pi", client: StreamingAI(pieces: ["{", "}"]), problem: { nil }),
        ])
        let all = try await updates(of: client.stream(AIRequest(system: "", prompt: "")))
        XCTAssertEqual(all.map(\.text), ["", "{", "{}"])
    }
}
