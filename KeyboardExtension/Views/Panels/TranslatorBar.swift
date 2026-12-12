import SwiftUI
import KeyboardCore

/// Replaces the top bar while translating. Typing goes into the box here instead of the app (it starts
/// with the text from the ✦ menu); Insert puts the translation into the app, ‹ goes back to the menu.
struct TranslatorBar: View {
    @ObservedObject var model: KeyboardViewModel

    private var from: KeyboardLanguage { model.settings.translateFrom }
    private var to: KeyboardLanguage { model.settings.translateTo }

    var body: some View {
        VStack(spacing: 6) {
            HStack(spacing: 6) {
                Button(action: model.backToTools) {
                    Image(systemName: "chevron.left")
                        .font(.system(size: 16, weight: .semibold))
                        .frame(width: 30, height: 26)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .foregroundStyle(.tint)
                .accessibilityLabel("Back to tools")
                languageButton(from) { model.cycleTranslationLanguage(source: true) }
                Button(action: model.swapTranslationLanguages) {
                    Image(systemName: "arrow.left.arrow.right")
                        .frame(width: 30, height: 26)
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Swap languages")
                languageButton(to) { model.cycleTranslationLanguage(source: false) }
                Spacer(minLength: 0)
                BoxButtons(model: model)
                Button(action: model.closePanel) {
                    Image(systemName: "xmark")
                        .frame(width: 30, height: 26)
                }
                .buttonStyle(.plain)
                .foregroundStyle(.secondary)
                .accessibilityLabel("Close translator")
            }

            // What you're typing.
            TextBox(text: model.boxText, placeholder: "Type in \(from.englishName)…")
                .frame(height: 48)
                .overlay(alignment: .bottomTrailing) { BoxNote(model: model) }

            // The translation.
            HStack(spacing: 8) {
                result
                    .frame(maxWidth: .infinity, alignment: .leading)
                Button(model.boxReplacesFieldText ? "Replace" : "Insert", action: model.insertTranslation)
                    .buttonStyle(.borderedProminent)
                    .controlSize(.small)
                    .disabled(!isLoaded)
            }
            .frame(minHeight: 40)
        }
        .padding(.horizontal, 8)
        .padding(.vertical, 6)
    }

    private var isLoaded: Bool {
        if case .loaded = model.translation { return true }
        return false
    }

    @ViewBuilder
    private var result: some View {
        switch model.translation {
        case .idle:
            Text("The \(to.englishName) translation appears here.")
                .font(.footnote)
                .foregroundStyle(.secondary)
        case .loading:
            ProgressView().controlSize(.small)
        case .loaded(let translation):
            VStack(alignment: .leading, spacing: 1) {
                Text(translation.translation)
                    .font(.callout.weight(.medium))
                    .lineLimit(2)
                if !translation.notes.isEmpty {
                    Text(translation.notes)
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                }
            }
        case .failed(let message):
            Text(message)
                .font(.caption)
                .foregroundStyle(.orange)
                .lineLimit(2)
        }
    }

    private func languageButton(_ language: KeyboardLanguage, action: @escaping @MainActor () -> Void) -> some View {
        Button(action: action) {
            Text(language.shortLabel)
                .font(.footnote.weight(.semibold))
                .frame(width: 38, height: 26)
                .background(RoundedRectangle(cornerRadius: 6).fill(KeyColors.special))
        }
        .buttonStyle(.plain)
        .accessibilityLabel("\(language.englishName). Tap to change.")
    }
}
