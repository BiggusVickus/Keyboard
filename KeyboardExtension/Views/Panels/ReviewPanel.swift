import SwiftUI
import KeyboardCore

/// The AI's answer to "Is this correct?" or "Improve" for the text typed in the ✦ menu, with a button
/// to insert it into the app, and ‹ to go back to the menu and edit the text.
struct ReviewPanel: View {
    @ObservedObject var model: KeyboardViewModel
    let request: ReviewRequest

    var body: some View {
        PanelCard(onClose: model.closePanel) {
            Button(action: model.backToTools) {
                Image(systemName: "chevron.left")
                    .font(.system(size: 16, weight: .semibold))
                    .frame(width: 28, height: 28)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .foregroundStyle(.tint)
            .accessibilityLabel("Back to tools")
            Text(request.mode == .check ? "Is this correct?" : "Improve")
                .font(.subheadline.weight(.semibold))
            if case .loaded(let result) = model.review, request.mode == .check {
                Badge(text: result.isCorrect ? "Correct" : "Not quite",
                      color: result.isCorrect ? .green : KeyColors.error)
            }
        } content: {
            switch model.review {
            case .idle, .loading:
                let found = model.reviewProgress?.changes ?? []
                if found.isEmpty {
                    Text("“\(request.text)”").font(.callout).foregroundStyle(.secondary).lineLimit(3)
                }
                HStack(spacing: 6) {
                    ProgressView().controlSize(.small)
                    Text(progressLine)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                // The changes so far, while the AI is still going through the text.
                ForEach(Array(found.enumerated()), id: \.offset) { _, change in
                    changeRow(change)
                }
            case .failed(let message):
                Text(message)
                    .font(.callout)
                    .foregroundStyle(.orange)
                    .fixedSize(horizontal: false, vertical: true)
            case .loaded(let result):
                resultView(result)
            }
        } actions: {
            if case .loaded(let result) = model.review {
                Button(insertLabel(result)) { model.insertReviewed(result, for: request) }
                    .buttonStyle(.borderedProminent)
            }
            Spacer(minLength: 0)
            Button("Done", action: model.closePanel)
                .buttonStyle(.bordered)
        }
        .controlSize(.small)
    }

    private func insertLabel(_ result: SentenceReview) -> String {
        // Use my text: the result goes in place of the app's text.
        let verb = model.boxReplacesFieldText ? "Replace with" : "Insert"
        guard result.revised != request.text else { return model.boxReplacesFieldText ? "Keep" : "Insert" }
        return "\(verb) \(request.mode == .check ? "corrected" : "improved")"
    }

    @ViewBuilder
    private func resultView(_ result: SentenceReview) -> some View {
        Text(result.summary)
            .font(.callout.weight(.medium))
            .fixedSize(horizontal: false, vertical: true)

        if result.revised != request.text {
            Text(result.revised)
                .font(.callout)
                .padding(8)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(RoundedRectangle(cornerRadius: 6).fill(KeyColors.letter))
                .fixedSize(horizontal: false, vertical: true)
        }

        if result.unplacedChanges > 0 {
            let count = result.unplacedChanges
            Text("\(count) change\(count == 1 ? "" : "s") below couldn't be found in your text, so \(count == 1 ? "it isn't" : "they aren't") in the version above.")
                .font(.caption)
                .foregroundStyle(.orange)
                .fixedSize(horizontal: false, vertical: true)
        }

        ForEach(Array(result.changes.enumerated()), id: \.offset) { _, change in
            changeRow(change)
        }
    }

    /// "Asking Claude…", "Claude is thinking…", or how many changes it has found so far.
    private var progressLine: String {
        let name = model.settings.aiProvider.title
        guard let progress = model.reviewProgress else { return "Asking \(name)…" }
        if progress.isThinking { return "\(name) is thinking…" }
        let count = progress.changes.count
        return count == 0 ? "\(name) is going through your text…" : "\(count) change\(count == 1 ? "" : "s") so far…"
    }

    private func changeRow(_ change: SentenceReview.Change) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            HStack(spacing: 4) {
                Text(change.original).strikethrough()
                Image(systemName: "arrow.right").font(.caption2)
                Text(change.replacement).fontWeight(.semibold)
                if change.optional {
                    Badge(text: "optional", color: KeyColors.tip)
                }
            }
            .font(.caption)
            Text(change.explanation)
                .font(.caption)
                .foregroundStyle(.secondary)
                .fixedSize(horizontal: false, vertical: true)
        }
    }
}
