import SwiftUI
import KeyboardCore

/// The ✦ menu. Replaces the top bar while open, with the keys still below: you type into the box
/// here (not into the app), then ask the AI whether it's correct, improve it, or translate it.
struct ToolsPanel: View {
    @ObservedObject var model: KeyboardViewModel

    var body: some View {
        VStack(spacing: 6) {
            HStack(spacing: 6) {
                Image(systemName: "sparkles")
                    .font(.system(size: 15, weight: .medium))
                    .foregroundStyle(.tint)
                Text("Taalhulp")
                    .font(.subheadline.weight(.semibold))
                if model.settings.aiProvider == .none {
                    Text("Choose an AI helper in the Taalhulp app")
                        .font(.caption2)
                        .foregroundStyle(.orange)
                        .lineLimit(1)
                        .minimumScaleFactor(0.8)
                }
                Spacer(minLength: 0)
                BoxButtons(model: model)
                if !model.boxText.isEmpty {
                    Button("Clear", action: model.clearBox)
                        .font(.footnote)
                        .buttonStyle(.plain)
                        .foregroundStyle(.secondary)
                        .frame(height: 28)
                        .contentShape(Rectangle())
                }
                Button(action: model.closePanel) {
                    Image(systemName: "xmark")
                        .frame(width: 30, height: 28)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .foregroundStyle(.secondary)
                .accessibilityLabel("Close tools")
            }
            .frame(height: 28)

            TextBox(text: model.boxText, placeholder: "Type a sentence to check, improve or translate…")
                .frame(height: 64)
                .overlay(alignment: .bottomTrailing) { BoxNote(model: model) }

            HStack(spacing: 6) {
                tool("Is this correct?", systemImage: "checkmark.bubble", enabled: model.boxHasWords) {
                    model.startReview(.check)
                }
                tool("Improve", systemImage: "wand.and.stars", enabled: model.boxHasWords) {
                    model.startReview(.improve)
                }
                tool("Translate", systemImage: "character.bubble", enabled: true) {
                    model.openTranslator()
                }
            }
            .frame(height: 36)
        }
        .padding(.horizontal, 8)
        .padding(.vertical, 6)
    }

    private func tool(_ title: String, systemImage: String, enabled: Bool,
                      action: @escaping @MainActor () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 5) {
                Image(systemName: systemImage)
                    .font(.system(size: 14))
                Text(title)
                    .font(.footnote.weight(.medium))
                    .lineLimit(1)
                    .minimumScaleFactor(0.7)
            }
            .padding(.horizontal, 4)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(RoundedRectangle(cornerRadius: 8).fill(KeyColors.letter))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .disabled(!enabled)
        .opacity(enabled ? 1 : 0.45)
    }
}

/// Paste (what you copied) and Use my text (the app's selection, or its whole text field) fill the
/// box, so you don't have to copy the text you want checked or translated.
struct BoxButtons: View {
    @ObservedObject var model: KeyboardViewModel

    var body: some View {
        HStack(spacing: 10) {
            Button("Paste", action: model.pasteIntoBox)
                .accessibilityHint("Adds the text you copied to the box")
            Button("Use my text", action: model.useFieldText)
                .accessibilityHint("Puts the selected text, or all text in the app's text field, in the box")
        }
        .font(.footnote.weight(.medium))
        .buttonStyle(.plain)
        .foregroundStyle(.tint)
        .lineLimit(1)
        .fixedSize()
    }
}

/// A short note in the corner of the box (reading the app's text, nothing copied, …).
struct BoxNote: View {
    @ObservedObject var model: KeyboardViewModel

    private var note: String? {
        model.boxNote ?? (model.boxReplacesFieldText ? "Your text from the app: the result replaces it" : nil)
    }

    var body: some View {
        if let note {
            Text(note)
                .font(.caption2)
                .foregroundStyle(.secondary)
                .lineLimit(2)
                .padding(.horizontal, 6)
                .padding(.vertical, 3)
                .background(RoundedRectangle(cornerRadius: 6).fill(KeyColors.special))
                .padding(4)
        }
    }
}

/// The keyboard's own text box (the ✦ menu and the translator). The keys type into it; it scrolls,
/// and follows the cursor at the end of the text as you type.
struct TextBox: View {
    let text: String
    let placeholder: String

    private static let endID = "end"

    var body: some View {
        ScrollViewReader { scroller in
            ScrollView(.vertical) {
                VStack(spacing: 0) {
                    content
                        .frame(maxWidth: .infinity, alignment: .leading)
                    Color.clear.frame(height: 1).id(Self.endID)
                }
                .padding(.horizontal, 8)
                .padding(.vertical, 6)
            }
            .onAppear { scroller.scrollTo(Self.endID, anchor: .bottom) }
            .onChange(of: text) { scroller.scrollTo(Self.endID, anchor: .bottom) }
        }
        .font(.callout)
        .background(RoundedRectangle(cornerRadius: 8).fill(KeyColors.letter))
        .clipShape(RoundedRectangle(cornerRadius: 8))
    }

    /// The text with a cursor after it, or the cursor and a hint when empty.
    private var content: Text {
        let cursor = Text("|").foregroundStyle(.tint)
        if text.isEmpty {
            return Text("\(cursor)\(Text(placeholder).foregroundStyle(.secondary))")
        }
        return Text("\(Text(text))\(cursor)")
    }
}
