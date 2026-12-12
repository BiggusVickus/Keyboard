import UIKit
import os
import KeyboardCore

/// Something that is loading, done, or failed (AI answers, translations).
enum LoadState<Value: Equatable>: Equatable {
    case idle
    case loading
    case loaded(Value)
    case failed(String)
}

/// What is shown instead of (or on top of) the keys.
enum Panel: Equatable {
    case none
    /// Details of one grammar issue, with Accept / Explain / Ignore.
    case issue(GrammarIssue)
    /// The ✦ menu above the keys: a text box you type into, then Is this correct?, Improve or Translate.
    case tools
    /// The AI's answer to "Is this correct?" or "Improve".
    case review(ReviewRequest)
    /// The translator bar above the keys; typing goes into it instead of the app.
    /// It shares its text box with the ✦ menu.
    case translator
}

/// A shortcut you typed and what it will become.
struct ExpansionOffer: Equatable {
    let typed: String
    let text: String
}

struct ReviewRequest: Equatable {
    enum Mode: Equatable {
        case check
        case improve
    }

    let mode: Mode
    /// What was typed in the ✦ menu's text box.
    let text: String
}

enum GrammarStatus: Equatable {
    case idle
    case checking
    /// LanguageTool couldn't be used; the text says why.
    case warning(String)
}

/// The keyboard's state and actions. SwiftUI views read from it; key presses call into it.
@MainActor
final class KeyboardViewModel: ObservableObject {
    @Published private(set) var settings: TaalhulpSettings
    @Published var page: KeyboardPage = .letters
    @Published private(set) var shift: ShiftState = .off
    @Published var showsGlobe = false
    @Published private(set) var hasFullAccess = false
    @Published private(set) var traits = FieldTraits()
    @Published private(set) var hasText = false

    // Suggestion bar (milestone 2)
    @Published private(set) var suggestions: [Suggestion] = []
    @Published private(set) var isTypingWord = false
    /// Your own shortcut (Settings → Text expansions) matches the word being typed. Shown above the
    /// keys; space or punctuation expands it unless you tap ✕ first.
    @Published private(set) var expansionOffer: ExpansionOffer?

    // Grammar (milestones 3–4)
    @Published private(set) var issues: [GrammarIssue] = []
    @Published private(set) var grammarStatus: GrammarStatus = .idle

    // Panels and AI (milestone 4b)
    @Published private(set) var panel: Panel = .none
    @Published private(set) var explanation: LoadState<String> = .idle
    @Published private(set) var review: LoadState<SentenceReview> = .idle
    /// While the AI is writing its review: thinking, or the changes it has written so far.
    @Published private(set) var reviewProgress: ReviewProgress?

    // The text box of the ✦ menu and the translator (milestone 5)
    @Published private(set) var boxText = ""
    @Published private(set) var translation: LoadState<Translation> = .idle
    /// The box holds the app's own text (Use my text): Insert then replaces it in the app instead
    /// of adding a second copy. Only while the box still holds exactly that text.
    @Published private(set) var boxSource: ReviewTarget?
    /// A short note on the box: reading the app's text, nothing copied, and so on.
    @Published private(set) var boxNote: String?

    /// Called when the keyboard needs a different height (the translator is taller).
    var onPanelChange: ((Panel) -> Void)?

    /// Touches on the key area. Separate from the model so a key press only redraws the keys.
    private(set) lazy var touches = KeyTouchHandler(model: self)
    let feedback = KeyFeedback()

    private weak var controller: UIInputViewController?
    private let proxy: ProxyDocument
    private let engine: TypingEngine
    private let buffer: TextBuffer
    private let bufferEngine: TypingEngine
    private let store = SettingsStore()
    private let learnedWordsStore = LearnedWordsStore()
    private let learningLog = LearningLogStore()
    private let spellChecker: SystemSpellChecker
    private let autocorrector: Autocorrector
    private let grammarChecker = GrammarChecker()
    private let touchProfileStore = TouchProfileStore()

    private var lastAutocorrection: Autocorrection?
    /// The shortcut you tapped ✕ on; it stays as typed until you start another word.
    private var declinedExpansionWord: String?
    private var grammarResult: GrammarResult?
    private var ignoredIssues: Set<String> = []

    private var deleteRepeatTask: Task<Void, Never>?
    private var grammarTask: Task<Void, Never>?
    private var aiTask: Task<Void, Never>?
    private var translateTask: Task<Void, Never>?
    private var readTask: Task<Void, Never>?
    /// Suggestions and grammar are refreshed just after a key press is drawn, not before.
    private var textAnalysisPending = false
    private var cachedLayout: (key: LayoutKey, layout: KeyboardLayout)?

    private struct LayoutKey: Equatable {
        let language: KeyboardLanguage
        let page: KeyboardPage
        let showsGlobe: Bool
        let field: FieldKind
    }

    private static let log = Logger(subsystem: "Taalhulp.keyboard", category: "keyboard")

    /// Characters after which the word before them is autocorrected, like the system keyboard.
    private static let wordEndingPunctuation: Set<String> = [".", ",", "!", "?", ";", ":"]

    init(controller: UIInputViewController) {
        self.controller = controller
        self.settings = SettingsStore().load()
        let proxy = ProxyDocument(controller: controller)
        let buffer = TextBuffer()
        let spellChecker = SystemSpellChecker()
        self.proxy = proxy
        self.engine = TypingEngine(document: proxy)
        self.buffer = buffer
        self.bufferEngine = TypingEngine(document: buffer)
        self.spellChecker = spellChecker
        self.autocorrector = Autocorrector(checker: spellChecker)
    }

    // MARK: - What the views show

    var isTranslating: Bool { panel == .translator }

    /// The ✦ menu and the translator have their own text box: keys type into it, not into the app.
    var typesIntoBox: Bool { panel == .tools || panel == .translator }

    /// Is this correct? and Improve need some words in the box.
    var boxHasWords: Bool { boxText.contains(where: \.isLetter) }

    /// Insert puts the result in place of the app's text the box came from (Use my text).
    var boxReplacesFieldText: Bool { boxSource?.text == boxText }

    /// The translator types in its source language; otherwise the keyboard's current language.
    var layoutLanguage: KeyboardLanguage {
        isTranslating ? settings.translateFrom : settings.currentLanguage
    }

    var layout: KeyboardLayout {
        let key = LayoutKey(language: layoutLanguage, page: page, showsGlobe: showsGlobe,
                            field: typesIntoBox ? .text : traits.kind)
        if let cachedLayout, cachedLayout.key == key { return cachedLayout.layout }
        let layout = KeyboardLayout.make(language: key.language, page: key.page, showsGlobe: key.showsGlobe,
                                         field: key.field)
        cachedLayout = (key, layout)
        return layout
    }

    func keyCapStyle(trackpad: Bool) -> KeyCapStyle {
        KeyCapStyle(
            shift: shift,
            spaceLabel: layoutLanguage.spaceBarLabel,
            languageLabel: layoutLanguage.shortLabel,
            returnLabel: isTranslating ? "Translate"
                : typesIntoBox ? ReturnKeyStyle.default.label(for: layoutLanguage)
                : traits.returnKey.label(for: layoutLanguage),
            returnProminent: isTranslating || (!typesIntoBox && traits.returnKey.isProminent),
            returnEnabled: returnKeyEnabled,
            hidesLabels: trackpad
        )
    }

    /// Holding the space bar moves the app's cursor (not while typing into the box).
    var trackpadAvailable: Bool { !typesIntoBox }

    var returnKeyEnabled: Bool {
        typesIntoBox || !traits.enablesReturnKeyAutomatically || hasText
    }

    private var context: String { proxy.documentContextBeforeInput ?? "" }
    private var activeEngine: TypingEngine { typesIntoBox ? bufferEngine : engine }
    private var languageHelpAllowed: Bool { traits.wantsLanguageHelp && !typesIntoBox }
    private var grammarAllowed: Bool { languageHelpAllowed && settings.grammarCheckEnabled }

    // MARK: - Events from the controller

    func reloadSettings() {
        settings = store.load()
        hasFullAccess = controller?.hasFullAccess ?? false
        engine.autoCapitalize = settings.autoCapitalize
        bufferEngine.autoCapitalize = settings.autoCapitalize
        autocorrector.mode = settings.autocorrect
        autocorrector.language = settings.currentLanguage
        autocorrector.learnedWords = learnedWordsStore.load()
        feedback.hapticsEnabled = settings.hapticFeedback
        feedback.soundsEnabled = settings.keySounds
        feedback.hasFullAccess = hasFullAccess
        feedback.prepare()
        let profile = settings.touchModel == .custom ? touchProfileStore.load() : nil
        touches.hitTester = KeyHitTester(kind: settings.touchModel, profile: profile)
        reportToApp(trainedTaps: profile?.samples.count ?? 0)
        grammarResult = nil
        updateTraits()
        engine.updateAutoCapitalization()
        syncShift()
        // Suggestions need the spell checker, whose first use loads a dictionary. Do it just after
        // the keyboard is on screen instead of holding up its first frame.
        scheduleTextAnalysis()
    }

    func textDidChange() {
        updateTraits()
        engine.updateAutoCapitalization()
        syncShift()
        // Coalesced with the update scheduled by the key press itself.
        if !typesIntoBox { scheduleTextAnalysis() }
    }

    /// Contacts and text shortcuts from iOS (Settings → General → Keyboard → Text Replacement).
    func useLexicon(_ lexicon: UILexicon) {
        var names: Set<String> = []
        var shortcuts: [String: String] = [:]
        for entry in lexicon.entries {
            if entry.userInput == entry.documentText {
                names.insert(entry.documentText.lowercased())
            } else {
                shortcuts[entry.userInput.lowercased()] = entry.documentText
            }
        }
        spellChecker.extraWords = names
        autocorrector.shortcuts = shortcuts
    }

    /// Reads what the text field wants: return key, e-mail/URL keys, capitalisation…
    private func updateTraits() {
        guard let proxy = controller?.textDocumentProxy else { return }
        let newTraits = FieldTraits(
            kind: Self.fieldKind(proxy.keyboardType ?? .default),
            returnKey: Self.returnKeyStyle(proxy.returnKeyType ?? .default),
            capitalization: Self.capitalization(proxy.autocapitalizationType ?? .sentences),
            allowsAutocorrection: (proxy.autocorrectionType ?? .default) != .no,
            enablesReturnKeyAutomatically: proxy.enablesReturnKeyAutomatically ?? false
        )
        if newTraits != traits { traits = newTraits }
        engine.capitalizationMode = newTraits.capitalization
        if hasText != proxy.hasText { hasText = proxy.hasText }
    }

    // MARK: - Keys

    func tap(_ key: Key) {
        switch key.kind {
        case .character(let character):
            if Self.wordEndingPunctuation.contains(character) { autocorrectCurrentWord() }
            activeEngine.type(character)
            // Like iOS: typing an apostrophe on the number page jumps back to letters.
            if character == "'" { page = .letters }
        case .shift:
            activeEngine.shiftTapped()
        case .delete:
            break // handled by deletePressed / deleteReleased
        case .space:
            autocorrectCurrentWord()
            activeEngine.space()
            if page != .letters { page = .letters }
        case .returnKey:
            if isTranslating {
                translateNow()
            } else if typesIntoBox {
                bufferEngine.newline()
            } else {
                guard returnKeyEnabled else { return }
                autocorrectCurrentWord()
                engine.newline()
            }
        case .globe:
            controller?.advanceToNextInputMode()
        case .languageSwitch:
            switchLanguage()
        case .page(let newPage):
            page = newPage
        }
        afterEdit()
    }

    /// A long-press alternate such as é, ß, ¡ or ".nl" was picked.
    func insertAlternate(_ text: String) {
        if text.count > 1, text.hasPrefix(".") {
            // Web endings go in as they are: ".com", never ".COM".
            activeEngine.insertLiteral(text)
        } else {
            activeEngine.type(text)
        }
        afterEdit()
    }

    /// The space bar became a trackpad: lay out the text around the cursor for the floating cursor.
    func makeTrackpadSession(size: CGSize) -> TrackpadSession? {
        guard trackpadAvailable, size.width > 40 else { return nil }
        return TrackpadSession(before: proxy.documentContextBeforeInput ?? "",
                               after: proxy.documentContextAfterInput ?? "", size: size)
    }

    /// Near the edge of the text the trackpad knows: read what iOS shows around the cursor now.
    func extendTrackpadText(_ session: TrackpadSession) {
        session.extend(before: proxy.documentContextBeforeInput ?? "",
                       after: proxy.documentContextAfterInput ?? "")
    }

    /// Moves the app's cursor along with the trackpad (UTF-16 units).
    func moveCursor(by offset: Int) {
        proxy.adjustTextPosition(byCharacterOffset: offset)
    }

    /// Delete removes one character immediately, then repeats while held.
    func deletePressed() {
        activeEngine.deleteBackward()
        afterEdit()

        deleteRepeatTask?.cancel()
        deleteRepeatTask = Task { [weak self] in
            try? await Task.sleep(for: .milliseconds(450))
            while !Task.isCancelled {
                guard let self else { return }
                self.activeEngine.deleteBackward()
                self.feedback.deleteRepeat()
                self.afterEdit()
                try? await Task.sleep(for: .milliseconds(80))
            }
        }
    }

    func deleteReleased() {
        deleteRepeatTask?.cancel()
        deleteRepeatTask = nil
    }

    // MARK: - Suggestions (milestone 2)

    func pick(_ suggestion: Suggestion) {
        let word = TextEditing.currentWord(before: context)
        switch suggestion.kind {
        case .revert:
            guard let last = lastAutocorrection else { return }
            if word.isEmpty, context.hasSuffix(last.replacement + " ") {
                TextEditing.replaceLast(last.replacement.count + 1, with: last.original + " ", in: proxy)
            } else if word == last.replacement {
                TextEditing.replaceLast(word.count, with: last.original, in: proxy)
            }
            learn(last.original)
            lastAutocorrection = nil
            engine.noteExternalEdit()
        case .typed:
            learn(word)
            engine.space()
        case .correction, .completion:
            TextEditing.replaceLast(word.count, with: suggestion.text, in: proxy)
            engine.noteExternalEdit()
            engine.space()
        }
        afterEdit()
        buttonFeedback()
    }

    private func autocorrectCurrentWord() {
        guard !typesIntoBox, !TextEditing.isInsideWord(after: proxy.documentContextAfterInput) else { return }
        if expandCurrentWord() { return }
        guard languageHelpAllowed else { return }
        let word = TextEditing.currentWord(before: context)
        // You said no to expanding this shortcut; don't "correct" it either.
        guard word != declinedExpansionWord else { return }
        // Leave a word alone if the user just went back to it after an autocorrection.
        guard !word.isEmpty, lastAutocorrection?.replacement != word,
              let fixed = autocorrector.autocorrection(for: word)
        else { return }
        TextEditing.replaceLast(word.count, with: fixed, in: proxy)
        lastAutocorrection = Autocorrection(original: word, replacement: fixed)
    }

    // MARK: - Text expansions

    /// Tapped the expansion above the keys: expand right away.
    func acceptExpansion() {
        _ = expandCurrentWord()
        engine.noteExternalEdit()
        afterEdit()
        buttonFeedback()
    }

    /// Tapped ✕: keep the shortcut as typed.
    func declineExpansion() {
        declinedExpansionWord = TextEditing.currentWord(before: context)
        expansionOffer = nil
        buttonFeedback()
        updateSuggestions()
    }

    /// Replaces the shortcut before the cursor with its expansion. Undo is offered like an autocorrection.
    private func expandCurrentWord() -> Bool {
        let word = TextEditing.currentWord(before: context)
        guard word != declinedExpansionWord,
              let expansion = TextExpander.match(word, in: settings.textExpansions)
        else { return false }
        let text = TextExpander.expandedText(for: word, using: expansion)
        TextEditing.replaceLast(word.count, with: text, in: proxy)
        lastAutocorrection = Autocorrection(original: word, replacement: text)
        expansionOffer = nil
        return true
    }

    private func updatePendingExpansion() {
        let word = typesIntoBox ? "" : TextEditing.currentWord(before: context)
        if word != declinedExpansionWord { declinedExpansionWord = nil }
        let match = word == declinedExpansionWord ? nil : TextExpander.match(word, in: settings.textExpansions)
        let offer = match.map { ExpansionOffer(typed: word, text: TextExpander.expandedText(for: word, using: $0)) }
        if offer != expansionOffer { expansionOffer = offer }
    }

    private func updateSuggestions() {
        updatePendingExpansion()
        let word = languageHelpAllowed ? TextEditing.currentWord(before: context) : ""
        isTypingWord = !word.isEmpty
        guard languageHelpAllowed, settings.autocorrect != .off else {
            suggestions = []
            return
        }
        if word.isEmpty {
            // Right after an autocorrection, offer to undo it.
            if let last = lastAutocorrection, context.hasSuffix(last.replacement + " ") {
                suggestions = [Suggestion(text: last.original, kind: .revert)]
            } else {
                suggestions = []
            }
        } else {
            suggestions = autocorrector.suggestions(for: word, undoing: lastAutocorrection)
        }
    }

    private func learn(_ word: String) {
        guard !word.isEmpty else { return }
        learnedWordsStore.learn(word, language: settings.currentLanguage)
        autocorrector.learnedWords[settings.currentLanguage, default: []].insert(word.lowercased())
    }

    // MARK: - Grammar (milestones 3–4)

    func openIssue(_ issue: GrammarIssue) {
        aiTask?.cancel()
        explanation = .idle
        setPanel(.issue(issue))
        buttonFeedback()
    }

    func accept(_ issue: GrammarIssue, replacement: String) {
        let current = context
        if issue.range.substring(in: current) == issue.text,
           TextEditing.replace(issue.range, in: current, with: replacement, document: proxy) {
            addToLearningLog(original: issue.text, corrected: replacement, topic: issue.topic,
                             explanation: issue.englishExplanation(language: settings.currentLanguage),
                             sentence: issue.sentence)
        }
        grammarResult = nil  // the offsets have changed; check again
        engine.noteExternalEdit()
        closePanel()
    }

    func ignore(_ issue: GrammarIssue) {
        ignoredIssues.insert(issue.ignoreKey)
        closePanel()
    }

    func explainWithAI(_ issue: GrammarIssue) {
        let assistant: Assistant
        do {
            assistant = try makeAssistant()
        } catch {
            explanation = .failed(Self.message(for: error))
            return
        }
        explanation = .loading
        let language = settings.currentLanguage
        aiTask?.cancel()
        aiTask = Task { [weak self] in
            do {
                let text = try await assistant.explain(issue, language: language)
                guard !Task.isCancelled else { return }
                self?.explanation = .loaded(text)
            } catch {
                guard !Task.isCancelled else { return }
                self?.explanation = .failed(Self.message(for: error))
            }
        }
    }

    private func scheduleGrammarCheck() {
        grammarTask?.cancel()
        guard grammarAllowed else {
            grammarResult = nil
            grammarStatus = .idle
            return
        }
        let language = settings.currentLanguage
        let level = settings.grammarLevel
        let servers = hasFullAccess ? LanguageToolClient.servers(for: settings) : []
        let checker = grammarChecker
        grammarTask = Task { [weak self] in
            // Wait for a pause in typing; the public LanguageTool server allows about 20 checks a minute.
            try? await Task.sleep(for: .milliseconds(1200))
            guard let self, !Task.isCancelled else { return }
            let text = self.context
            guard text.contains(where: \.isLetter) else { return }
            if self.grammarResult?.text == text, self.grammarResult?.language == language { return }

            if !servers.isEmpty { self.grammarStatus = .checking }
            let result = await checker.check(text, language: language, level: level, servers: servers)
            guard !Task.isCancelled else { return }
            self.grammarResult = result
            self.grammarStatus = result.warning.map(GrammarStatus.warning) ?? .idle
            self.refreshLiveIssues()
        }
    }

    private func refreshLiveIssues() {
        guard grammarAllowed, let result = grammarResult, result.language == settings.currentLanguage else {
            if !issues.isEmpty { issues = [] }
            return
        }
        let live = result.liveIssues(in: context, ignoring: ignoredIssues)
        if live != issues { issues = live }
    }

    // MARK: - Tools: Is this correct? / Improve (milestone 4b)

    /// ✦ opens the menu with an empty text box; keys type into it until the menu is closed.
    func openTools() {
        if panel == .tools {
            closePanel()
        } else {
            aiTask?.cancel()
            review = .idle
            explanation = .idle
            setBoxText("")
            page = .letters
            setPanel(.tools)
            syncShift()
        }
        buttonFeedback()
    }

    /// The back arrow in the review panel and the translator: the menu again, with the box text kept
    /// (coming from the translator, whatever is in its box now).
    func backToTools() {
        aiTask?.cancel()
        translateTask?.cancel()
        review = .idle
        translation = .idle
        boxText = buffer.text
        page = .letters
        setPanel(.tools)
        bufferEngine.noteExternalEdit()
        syncShift()
        buttonFeedback()
    }

    func clearBox() {
        setBoxText("")
        syncShift()
        buttonFeedback()
    }

    /// Checks or improves what was typed in the box.
    func startReview(_ mode: ReviewRequest.Mode) {
        let text = buffer.text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard text.contains(where: \.isLetter) else { return }
        aiTask?.cancel()
        setPanel(.review(ReviewRequest(mode: mode, text: text)))
        buttonFeedback()

        let assistant: Assistant
        do {
            assistant = try makeAssistant()
        } catch {
            review = .failed(Self.message(for: error))
            return
        }
        review = .loading
        reviewProgress = nil
        let language = settings.currentLanguage
        let level = settings.grammarLevel
        aiTask = Task { [weak self] in
            // Each change shows in the panel as soon as the AI has written it.
            let showProgress: @MainActor (ReviewProgress) -> Void = { progress in
                guard !Task.isCancelled else { return }
                self?.reviewProgress = progress
            }
            do {
                let result = mode == .check
                    ? try await assistant.check(text, language: language, level: level, onProgress: showProgress)
                    : try await assistant.improve(text, language: language, onProgress: showProgress)
                guard !Task.isCancelled else { return }
                self?.review = .loaded(result)
            } catch {
                guard !Task.isCancelled else { return }
                self?.review = .failed(Self.message(for: error))
            }
        }
    }

    /// Puts the AI's version (the text as typed, if it was already right) into the app: in place of
    /// the app's text when the box came from Use my text, otherwise at the cursor.
    func insertReviewed(_ result: SentenceReview, for request: ReviewRequest) {
        guard putIntoApp(result.revised) else {
            review = .failed(Self.fieldChangedMessage)
            return
        }
        for change in result.changes where !change.optional {
            addToLearningLog(original: change.original, corrected: change.replacement, topic: change.grammarTopic,
                             explanation: change.explanation,
                             sentence: FullText.sentence(containing: change.original, in: request.text))
        }
        grammarResult = nil
        closePanel()
    }

    // MARK: - Translator (milestone 5)

    /// Opens the translator with the menu's box text already filled in, and translates it.
    func openTranslator() {
        translateTask?.cancel()
        translation = .idle
        boxText = buffer.text
        page = .letters
        setPanel(.translator)
        bufferEngine.noteExternalEdit()
        syncShift()
        buttonFeedback()
        translateNow()
    }

    /// Cycles the source or target language, skipping the one on the other side.
    func cycleTranslationLanguage(source: Bool) {
        var latest = store.load()
        let other = source ? latest.translateTo : latest.translateFrom
        let current = source ? latest.translateFrom : latest.translateTo
        let all = KeyboardLanguage.allCases
        var index = all.firstIndex(of: current) ?? 0
        repeat { index = (index + 1) % all.count } while all[index] == other
        if source { latest.translateFrom = all[index] } else { latest.translateTo = all[index] }
        saveTranslatorLanguages(latest)
    }

    func swapTranslationLanguages() {
        var latest = store.load()
        (latest.translateFrom, latest.translateTo) = (latest.translateTo, latest.translateFrom)
        if case .loaded(let result) = translation {
            // Swapping after a translation: continue from the translated text.
            setBoxText(result.translation)
        }
        saveTranslatorLanguages(latest)
    }

    /// Puts the translation into the app: in place of the app's text when the box came from Use my
    /// text, otherwise at the cursor.
    func insertTranslation() {
        guard case .loaded(let result) = translation else { return }
        guard putIntoApp(result.translation) else {
            translation = .failed(Self.fieldChangedMessage)
            return
        }
        closePanel()
    }

    // MARK: - Filling the box: Paste and Use my text

    private static let fieldChangedMessage = "The text in the app changed in the meantime. Tap Use my text again."

    /// Adds the copied text to the box (the ✦ menu or the translator).
    func pasteIntoBox() {
        buttonFeedback()
        guard hasFullAccess else {
            // iOS only lets keyboards with Full Access read what was copied.
            boxNote = "Paste needs Full Access (Settings → General → Keyboard → Keyboards → Taalhulp)."
            return
        }
        guard let copied = UIPasteboard.general.string, !copied.isEmpty else {
            boxNote = "Nothing copied yet."
            return
        }
        let current = buffer.text
        let separator = current.isEmpty || current.last?.isWhitespace == true ? "" : " "
        setBoxText(current + separator + copied)
        syncShift()
        if isTranslating { translateNow() }
    }

    /// Puts the app's text in the box: the selection, or the whole text field when nothing is
    /// selected. Insert then replaces it in the app.
    func useFieldText() {
        buttonFeedback()
        readTask?.cancel()
        boxNote = "Reading your text…"
        readTask = Task { [weak self] in
            guard let self else { return }
            var log: [String] = []
            let target = await FullText.readTarget(self.proxy, log: { log.append($0) }) {
                try? await Task.sleep(for: .milliseconds(30))
            }
            self.store.saveTextReadLog(log)
            self.engine.noteExternalEdit()  // reading moves the app's cursor to the end of the text
            guard !Task.isCancelled, self.typesIntoBox else { return }
            guard let target else {
                self.boxNote = "Couldn't read the whole text. Select the part you want, then try again."
                return
            }
            guard target.text.contains(where: \.isLetter) else {
                self.boxNote = "There's no text in the app's text field yet."
                return
            }
            self.setBoxText(target.text)
            self.boxSource = target
            self.syncShift()
            if self.isTranslating { self.translateNow() }
        }
    }

    /// Puts `text` into the app: in place of the app's text the box came from (Use my text), or at
    /// the cursor. False, and nothing changed, when the app's text changed in the meantime.
    private func putIntoApp(_ text: String) -> Bool {
        guard let source = boxSource, buffer.text == source.text else {
            insertIntoApp(text)
            return true
        }
        // The AI trims the text: keep the space or new line the original ended with.
        var trailing = ""
        for character in source.text.reversed() {
            guard character.isWhitespace else { break }
            trailing.insert(character, at: trailing.startIndex)
        }
        let replacement = text.last?.isWhitespace == true ? text : text + trailing
        let replaced = switch source {
        case .selection(let original): FullText.replaceSelection(original, with: replacement, in: proxy)
        case .wholeText(let original): FullText.replace(original, with: replacement, in: proxy)
        }
        if replaced { engine.noteExternalEdit() }
        return replaced
    }

    private func saveTranslatorLanguages(_ latest: TaalhulpSettings) {
        store.save(latest)
        settings = latest
        translateNow()
    }

    private func scheduleTranslation() {
        translateTask?.cancel()
        guard !buffer.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            translation = .idle
            return
        }
        translateTask = Task { [weak self] in
            try? await Task.sleep(for: .milliseconds(1200))
            guard !Task.isCancelled else { return }
            await self?.runTranslation()
        }
    }

    private func translateNow() {
        translateTask?.cancel()
        translateTask = Task { [weak self] in await self?.runTranslation() }
    }

    private func runTranslation() async {
        let text = buffer.text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else {
            translation = .idle
            return
        }
        guard let service = makeTranslationService() else { return }
        translation = .loading
        do {
            let result = try await service.translate(text, from: settings.translateFrom, to: settings.translateTo)
            guard !Task.isCancelled,
                  buffer.text.trimmingCharacters(in: .whitespacesAndNewlines) == text
            else { return }
            translation = .loaded(result)
        } catch {
            guard !Task.isCancelled else { return }
            translation = .failed(Self.message(for: error))
        }
    }

    // MARK: - Panels

    func closePanel() {
        aiTask?.cancel()
        translateTask?.cancel()
        readTask?.cancel()
        boxNote = nil
        explanation = .idle
        review = .idle
        setPanel(.none)
        page = .letters
        engine.updateAutoCapitalization()
        syncShift()
        textChanged()
    }

    private func setPanel(_ newPanel: Panel) {
        guard newPanel != panel else { return }
        panel = newPanel
        // The ✦ menu and the translator are taller than the suggestion bar.
        onPanelChange?(newPanel)
    }

    /// Replaces everything in the menu / translator text box; the cursor goes to the end.
    private func setBoxText(_ text: String) {
        buffer.text = text
        boxText = text
        boxSource = nil
        boxNote = nil
        bufferEngine.noteExternalEdit()
    }

    /// Inserts at the app's cursor, with a space first if it would otherwise stick to the word before.
    private func insertIntoApp(_ text: String) {
        let needsSpace = context.last.map { !$0.isWhitespace } ?? false
        proxy.insertText((needsSpace ? " " : "") + text)
        engine.noteExternalEdit()
    }

    // MARK: - Helpers

    /// Tells the app which build is running and which touch map is in use (Settings → Touch map),
    /// and logs it for Xcode's console.
    private func reportToApp(trainedTaps: Int) {
        let report = KeyboardReport(build: BuildInfo.executableDate, touchModel: settings.touchModel,
                                    trainedTaps: trainedTaps)
        store.saveKeyboardReport(report)
        let build = report.build.map { $0.formatted(date: .abbreviated, time: .standard) } ?? "unknown"
        Self.log.notice("Keyboard build \(build, privacy: .public), touch map \(report.touchModel.rawValue, privacy: .public), \(trainedTaps) trained taps, Full Access \(self.hasFullAccess)")
    }

    /// After every key: refresh whatever depends on the text. Shift updates at once; suggestions
    /// and grammar (spell checking takes a few milliseconds) wait until the key press is on screen.
    private func afterEdit() {
        syncShift()
        if typesIntoBox {
            boxText = buffer.text
            boxNote = nil
            if isTranslating { scheduleTranslation() }
        } else {
            if let proxy = controller?.textDocumentProxy, hasText != proxy.hasText { hasText = proxy.hasText }
            scheduleTextAnalysis()
        }
    }

    private func scheduleTextAnalysis() {
        guard !textAnalysisPending else { return }
        textAnalysisPending = true
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            self.textAnalysisPending = false
            if !self.typesIntoBox { self.textChanged() }
        }
    }

    private func textChanged() {
        if let proxy = controller?.textDocumentProxy, hasText != proxy.hasText { hasText = proxy.hasText }
        updateSuggestions()
        refreshLiveIssues()
        scheduleGrammarCheck()
    }

    private func switchLanguage() {
        if isTranslating {
            cycleTranslationLanguage(source: true)
            return
        }
        // Reload first so we don't overwrite changes made in the app meanwhile.
        var latest = store.load()
        latest.currentLanguage = settings.currentLanguage
        latest.currentLanguage = latest.nextLanguage()
        store.save(latest)
        settings = latest
        autocorrector.language = latest.currentLanguage
        lastAutocorrection = nil
        grammarResult = nil
    }

    private func makeAssistant() throws -> Assistant {
        Assistant(client: try AIClientFactory.make(settings, hasFullAccess: hasFullAccess))
    }

    /// Your translation servers first (PC, then Pi), then the AI helper. Nil (with the reason shown)
    /// when nothing can translate.
    private func makeTranslationService() -> TranslationService? {
        let servers = hasFullAccess ? settings.translatorURLs.compactMap { TranslationServerClient(urlString: $0) } : []
        do {
            return TranslationService(servers: servers, assistant: try makeAssistant())
        } catch {
            if servers.isEmpty {
                translation = .failed(Self.message(for: error))
                return nil
            }
            return TranslationService(servers: servers, assistant: nil, assistantError: error)
        }
    }

    private func addToLearningLog(original: String, corrected: String, topic: GrammarTopic,
                                  explanation: String, sentence: String) {
        guard settings.keepLearningLog, original != corrected else { return }
        learningLog.add(LearningEntry(language: settings.currentLanguage, topic: topic, original: original,
                                      corrected: corrected, explanation: explanation, sentence: sentence))
    }

    private func syncShift() {
        let current = activeEngine.shift
        if shift != current { shift = current }
    }

    /// Taps on the suggestion bar, chips and panels (keys get theirs from `KeyTouchHandler`).
    private func buttonFeedback() {
        feedback.buttonTap()
    }

    private static func message(for error: Error) -> String {
        if let error = error as? LocalizedError, let text = error.errorDescription { return text }
        if let error = error as? URLError {
            return error.code == .notConnectedToInternet ? "No internet connection." : "Network error. Try again."
        }
        return "Something went wrong. Try again."
    }

    // MARK: - UIKit → KeyboardCore

    private static func fieldKind(_ type: UIKeyboardType) -> FieldKind {
        switch type {
        case .emailAddress: .email
        case .URL: .url
        case .webSearch: .webSearch
        default: .text
        }
    }

    private static func returnKeyStyle(_ type: UIReturnKeyType) -> ReturnKeyStyle {
        switch type {
        case .go: .go
        case .google, .yahoo, .search: .search
        case .join: .join
        case .next: .next
        case .route: .route
        case .send: .send
        case .done: .done
        case .emergencyCall: .emergencyCall
        case .continue: .continue
        case .default: .default
        @unknown default: .default
        }
    }

    private static func capitalization(_ type: UITextAutocapitalizationType) -> AutocapitalizationMode {
        switch type {
        case .none: .none
        case .words: .words
        case .sentences: .sentences
        case .allCharacters: .allCharacters
        @unknown default: .sentences
        }
    }
}
