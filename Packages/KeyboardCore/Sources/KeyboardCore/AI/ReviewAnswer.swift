import Foundation

/// The AI's answer to "Is this correct?" and "Improve":
///
///     {"changes": [{"original": …, "replacement": …, …}, …], "is_correct": …, "summary": …}
///
/// The changes come first, so they can be shown while the answer is still arriving, and the
/// corrected text is built here from them instead of being written out by the AI.
public enum ReviewAnswer {
    private struct Decoded: Decodable {
        let changes: [SentenceReview.Change]
        let isCorrect: Bool
        let summary: String

        enum CodingKeys: String, CodingKey {
            case changes, summary
            case isCorrect = "is_correct"
        }
    }

    /// The whole answer, with `revised` built from the changes.
    public static func decode(_ answer: String, for text: String) throws -> SentenceReview {
        let decoded = try AIJSON.decode(Decoded.self, from: answer)
        let (revised, unplaced) = apply(decoded.changes, to: text)
        return SentenceReview(isCorrect: decoded.isCorrect, revised: revised, summary: decoded.summary,
                              changes: decoded.changes, unplacedChanges: unplaced)
    }

    /// Applies the changes in order: each `original` is looked for after the previous change.
    /// One that isn't found (empty, misquoted, or out of order) is left out and counted.
    public static func apply(_ changes: [SentenceReview.Change], to text: String) -> (revised: String, unplaced: Int) {
        var revised = ""
        var rest = text[...]
        var unplaced = 0
        for change in changes {
            guard !change.original.isEmpty, let range = rest.range(of: change.original) else {
                unplaced += 1
                continue
            }
            revised += rest[..<range.lowerBound]
            revised += change.replacement
            rest = rest[range.upperBound...]
        }
        revised += rest
        return (revised, unplaced)
    }

    /// The changes in an answer that is still arriving: every object in the "changes" list that
    /// is already complete. Works on the bytes, as everything that structures JSON is ASCII.
    public static func completedChanges(in answer: String) -> [SentenceReview.Change] {
        let bytes = Array(AIJSON.visibleAnswer(answer).text.utf8)
        guard let listStart = startOfChanges(in: bytes) else { return [] }
        var changes: [SentenceReview.Change] = []
        var depth = 0
        var inString = false
        var escaped = false
        var objectStart: Int?
        for index in (listStart + 1)..<bytes.count {
            let byte = bytes[index]
            if inString {
                if escaped { escaped = false }
                else if byte == UInt8(ascii: "\\") { escaped = true }
                else if byte == UInt8(ascii: "\"") { inString = false }
                continue
            }
            switch byte {
            case UInt8(ascii: "\""):
                inString = true
            case UInt8(ascii: "{"), UInt8(ascii: "["):
                if depth == 0, byte == UInt8(ascii: "{") { objectStart = index }
                depth += 1
            case UInt8(ascii: "}"), UInt8(ascii: "]"):
                guard depth > 0 else { return changes }  // the end of the list
                depth -= 1
                if depth == 0, byte == UInt8(ascii: "}"), let start = objectStart {
                    if let change = try? JSONDecoder().decode(SentenceReview.Change.self, from: Data(bytes[start...index])) {
                        changes.append(change)
                    }
                    objectStart = nil
                }
            default:
                break
            }
        }
        return changes
    }

    /// Where the `[` that opens the "changes" list is, or nil when it hasn't arrived yet.
    private static func startOfChanges(in bytes: [UInt8]) -> Int? {
        let key = Array("\"changes\"".utf8)
        guard bytes.count >= key.count,
              let keyStart = (0...(bytes.count - key.count)).first(where: { bytes[$0..<($0 + key.count)].elementsEqual(key) })
        else { return nil }
        var index = keyStart + key.count
        while index < bytes.count, [UInt8(ascii: " "), UInt8(ascii: "\n"), UInt8(ascii: "\r"), UInt8(ascii: "\t"),
                                    UInt8(ascii: ":")].contains(bytes[index]) {
            index += 1
        }
        return index < bytes.count && bytes[index] == UInt8(ascii: "[") ? index : nil
    }
}
