package com.victorpiaskowski.taalhulp.ime

import android.content.ClipboardManager
import android.content.SharedPreferences
import android.content.res.Configuration
import android.inputmethodservice.InputMethodService
import android.media.AudioManager
import android.text.InputType
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import com.victorpiaskowski.taalhulp.app.SettingsStore
import com.victorpiaskowski.taalhulp.core.AiClientFactory
import com.victorpiaskowski.taalhulp.core.AiException
import com.victorpiaskowski.taalhulp.core.AiProvider
import com.victorpiaskowski.taalhulp.core.Assistant
import com.victorpiaskowski.taalhulp.core.FieldKind
import com.victorpiaskowski.taalhulp.core.GrammarIssue
import com.victorpiaskowski.taalhulp.core.GrammarResult
import com.victorpiaskowski.taalhulp.core.Key
import com.victorpiaskowski.taalhulp.core.KeyKind
import com.victorpiaskowski.taalhulp.core.KeyboardLanguage
import com.victorpiaskowski.taalhulp.core.KeyboardLayout
import com.victorpiaskowski.taalhulp.core.KeyboardPage
import com.victorpiaskowski.taalhulp.core.LanguageToolClient
import com.victorpiaskowski.taalhulp.core.ReviewProgress
import com.victorpiaskowski.taalhulp.core.SentenceReview
import com.victorpiaskowski.taalhulp.core.TaalhulpSettings
import com.victorpiaskowski.taalhulp.core.Translation
import com.victorpiaskowski.taalhulp.core.TranslationServerClient
import com.victorpiaskowski.taalhulp.core.TranslationService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Something that is loading, done, or failed (AI answers, translations). */
sealed interface LoadState<out T> {
    data object Idle : LoadState<Nothing>
    data object Loading : LoadState<Nothing>
    data class Loaded<T>(val value: T) : LoadState<T>
    data class Failed(val message: String) : LoadState<Nothing>
}

/** The keyboard: keys, grammar chips, the ✦ tools, the review and translator panels. */
class TaalhulpInputMethodService : InputMethodService(), KeyboardView.Listener {

    private sealed interface Panel {
        data object None : Panel
        data object Tools : Panel
        data class Issue(val issue: GrammarIssue) : Panel
        data class Review(val check: Boolean) : Panel
        data object Translator : Panel
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var store: SettingsStore
    private var settingsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var settings = TaalhulpSettings()

    private var ui: Ui? = null
    private var keyboardView: KeyboardView? = null
    private var barHost: FrameLayout? = null
    private var dark = false

    // The text field
    private var page = KeyboardPage.LETTERS
    private var shift = ShiftState.OFF
    private var lastShiftTap = 0L
    private var lastSpaceTap = 0L
    private var field = FieldKind.TEXT
    private var inputType = 0
    /** Grammar help and AI tools: only in ordinary text fields (not passwords, numbers, addresses). */
    private var languageHelp = false
    private var returnAction = EditorInfo.IME_ACTION_NONE
    private var cursor = -1
    private var layout: KeyboardLayout? = null
    private var layoutFor: Triple<KeyboardLanguage, KeyboardPage, FieldKind>? = null

    // Grammar
    private var grammarResult: GrammarResult? = null
    private var issues: List<GrammarIssue> = emptyList()
    private val ignored = mutableSetOf<String>()
    private var grammarWarning: String? = null
    private var checking = false
    private var grammarJob: Job? = null

    // Panels
    private var panel: Panel = Panel.None
    private var aiJob: Job? = null
    private var explanation: LoadState<String> = LoadState.Idle
    private var reviewTarget: ReviewTarget? = null
    private var review: LoadState<SentenceReview> = LoadState.Idle
    /** While the AI is writing its review: thinking, or the changes it has written so far. */
    private var reviewProgress: ReviewProgress? = null

    // Translator: typing goes into its own text instead of the app.
    private val translatorInput = StringBuilder()
    private var translationSource: ReviewTarget? = null
    private var translation: LoadState<Translation> = LoadState.Idle
    private var translateJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        store = SettingsStore(this)
        settings = store.load()
        settingsListener = store.observe {
            settings = store.load()
            refreshKeyboard()
        }
    }

    override fun onDestroy() {
        settingsListener?.let { store.stopObserving(it) }
        scope.cancel()
        super.onDestroy()
    }

    // MARK: - Views

    override fun onCreateInputView(): View {
        dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val ui = Ui(this, dark).also { this.ui = it }
        val keys = KeyboardView(this, ui, this).also { keyboardView = it }
        val bar = FrameLayout(this).also { barHost = it }
        layoutFor = null
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.colors.background)
            addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(keys, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            // Keep the keys above the gesture bar.
            setOnApplyWindowInsetsListener { view, insets ->
                view.setPadding(0, 0, 0, insets.getInsets(WindowInsets.Type.navigationBars()).bottom)
                insets
            }
            refreshKeyboard()
            renderBar()
        }
    }

    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        val nowDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        if (nowDark != dark) setInputView(onCreateInputView())
        settings = store.load()
        inputType = info.inputType
        val inputClass = info.inputType and InputType.TYPE_MASK_CLASS
        val variation = info.inputType and InputType.TYPE_MASK_VARIATION
        val password = (inputClass == InputType.TYPE_CLASS_TEXT && variation in setOf(
            InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)) ||
            (inputClass == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
        field = when {
            inputClass == InputType.TYPE_CLASS_TEXT && variation in setOf(
                InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS) -> FieldKind.EMAIL
            inputClass == InputType.TYPE_CLASS_TEXT && variation == InputType.TYPE_TEXT_VARIATION_URI -> FieldKind.URL
            else -> FieldKind.TEXT
        }
        page = if (inputClass in setOf(InputType.TYPE_CLASS_NUMBER, InputType.TYPE_CLASS_PHONE, InputType.TYPE_CLASS_DATETIME))
            KeyboardPage.NUMBERS else KeyboardPage.LETTERS
        languageHelp = inputClass == InputType.TYPE_CLASS_TEXT && !password && field == FieldKind.TEXT
        returnAction = if (info.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0) EditorInfo.IME_ACTION_NONE
                       else info.imeOptions and EditorInfo.IME_MASK_ACTION
        cursor = info.initialSelEnd
        shift = ShiftState.OFF
        if (!restarting) {
            closePanel(render = false)
            grammarResult = null
            issues = emptyList()
        }
        updateAutoShift()
        refreshKeyboard()
        renderBar()
        scheduleGrammarCheck()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        keyboardView?.reset()
        grammarJob?.cancel()
        aiJob?.cancel()
        translateJob?.cancel()
        ignored.clear()
        panel = Panel.None
    }

    override fun onUpdateSelection(oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int,
                                   candidatesStart: Int, candidatesEnd: Int) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        cursor = newSelEnd
        if (panel == Panel.Translator) return
        updateAutoShift()
        scheduleGrammarCheck()
    }

    private fun refreshKeyboard() {
        val view = keyboardView ?: return
        val language = if (panel == Panel.Translator) settings.translateFrom else settings.currentLanguage
        val wanted = Triple(language, page, field)
        if (wanted != layoutFor || layout == null) {
            layout = KeyboardLayout.make(language, page, field)
            layoutFor = wanted
        }
        val returnLabel = if (panel == Panel.Translator) "Translate" else when (returnAction) {
            EditorInfo.IME_ACTION_GO -> "Go"
            EditorInfo.IME_ACTION_SEARCH -> "Search"
            EditorInfo.IME_ACTION_SEND -> "Send"
            EditorInfo.IME_ACTION_NEXT -> "Next"
            EditorInfo.IME_ACTION_DONE -> "Done"
            else -> "⏎"
        }
        view.update(layout!!, shift, returnLabel, language.displayName, language.shortLabel)
    }

    // MARK: - Keys

    override fun onKeyDown(key: Key) {
        val view = keyboardView ?: return
        if (settings.haptics) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        if (settings.keySounds) {
            val effect = when (key.kind) {
                KeyKind.Delete -> AudioManager.FX_KEYPRESS_DELETE
                KeyKind.Space -> AudioManager.FX_KEYPRESS_SPACEBAR
                KeyKind.Return -> AudioManager.FX_KEYPRESS_RETURN
                else -> AudioManager.FX_KEYPRESS_STANDARD
            }
            (getSystemService(AUDIO_SERVICE) as AudioManager).playSoundEffect(effect, -1f)
        }
    }

    override fun onKey(key: Key) {
        when (val kind = key.kind) {
            is KeyKind.Character -> typeCharacter(kind.text)
            KeyKind.Space -> typeSpace()
            KeyKind.Return -> pressReturn()
            KeyKind.Shift -> tapShift()
            KeyKind.LanguageSwitch -> switchLanguage()
            is KeyKind.Page -> {
                page = kind.page
                updateAutoShift()
                refreshKeyboard()
            }
            KeyKind.Delete -> onDelete()
        }
    }

    private fun shifted(text: String): String =
        if (shift != ShiftState.OFF && page == KeyboardPage.LETTERS) text.uppercase() else text

    private fun typeCharacter(raw: String) {
        val text = shifted(raw)
        lastSpaceTap = 0
        if (panel == Panel.Translator) {
            translatorInput.append(text)
            translatorEdited()
        } else {
            currentInputConnection?.commitText(text, 1)
        }
        if (shift == ShiftState.ONCE) {
            shift = ShiftState.OFF
            refreshKeyboard()
        }
    }

    override fun onAlternate(text: String) = typeCharacter(text)

    private fun typeSpace() {
        if (panel == Panel.Translator) {
            translatorInput.append(' ')
            translatorEdited()
            return
        }
        val connection = currentInputConnection ?: return
        val now = System.currentTimeMillis()
        val before = connection.getTextBeforeCursor(2, 0)?.toString() ?: ""
        // Double space types a full stop, like the iPhone.
        if (now - lastSpaceTap < 700 && before.length == 2 && before[0].isLetterOrDigit() && before[1] == ' ' && field == FieldKind.TEXT) {
            connection.deleteSurroundingText(1, 0)
            connection.commitText(". ", 1)
            lastSpaceTap = 0
        } else {
            connection.commitText(" ", 1)
            lastSpaceTap = now
        }
        // After a number or symbol, space goes back to the letters, like the iPhone.
        if (page != KeyboardPage.LETTERS && field == FieldKind.TEXT && languageHelp) {
            page = KeyboardPage.LETTERS
            refreshKeyboard()
        }
    }

    private fun pressReturn() {
        lastSpaceTap = 0
        if (panel == Panel.Translator) {
            translateNow()
            return
        }
        val connection = currentInputConnection ?: return
        when (returnAction) {
            EditorInfo.IME_ACTION_GO, EditorInfo.IME_ACTION_SEARCH, EditorInfo.IME_ACTION_SEND,
            EditorInfo.IME_ACTION_NEXT, EditorInfo.IME_ACTION_DONE, EditorInfo.IME_ACTION_PREVIOUS ->
                connection.performEditorAction(returnAction)
            else -> connection.commitText("\n", 1)
        }
    }

    override fun onDelete() {
        lastSpaceTap = 0
        if (panel == Panel.Translator) {
            if (translatorInput.isNotEmpty()) {
                // Remove one whole character, also an emoji made of two UTF-16 units.
                val end = translatorInput.length
                val start = if (end >= 2 && Character.isSurrogatePair(translatorInput[end - 2], translatorInput[end - 1])) end - 2 else end - 1
                translatorInput.delete(start, end)
                translatorEdited()
            }
            return
        }
        // A real delete key press: removes the selection, or one character (also emoji).
        sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
    }

    private fun tapShift() {
        val now = System.currentTimeMillis()
        shift = when {
            now - lastShiftTap < 350 -> ShiftState.CAPS
            shift == ShiftState.OFF -> ShiftState.ONCE
            else -> ShiftState.OFF
        }
        lastShiftTap = now
        refreshKeyboard()
    }

    /** Capitalises at the start of a sentence, as the app reports it. */
    private fun updateAutoShift() {
        if (shift == ShiftState.CAPS) return
        val wanted = when {
            !settings.autoCapitalize || page != KeyboardPage.LETTERS || field != FieldKind.TEXT -> false
            panel == Panel.Translator -> translatorInput.isBlank() || translatorInput.trimEnd().lastOrNull() in setOf('.', '!', '?')
            else -> (currentInputConnection?.getCursorCapsMode(inputType) ?: 0) != 0
        }
        val newShift = if (wanted) ShiftState.ONCE else ShiftState.OFF
        if (newShift != shift) {
            shift = newShift
            refreshKeyboard()
        }
    }

    private fun switchLanguage() {
        if (panel == Panel.Translator) {
            cycleTranslationLanguage(source = true)
            return
        }
        settings = settings.copy(currentLanguage = settings.nextLanguage())
        store.save(settings)
        grammarResult = null
        refreshKeyboard()
        scheduleGrammarCheck()
    }

    override fun onLanguageLongPress() {
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker()
    }

    // MARK: - Trackpad

    override fun onTrackpadStart() {
        if (settings.haptics) keyboardView?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    override fun onTrackpadMove(dx: Int, dy: Int) {
        if (panel == Panel.Translator) return
        repeat(kotlin.math.abs(dx)) { sendDownUpKeyEvents(if (dx > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT) }
        repeat(kotlin.math.abs(dy)) { sendDownUpKeyEvents(if (dy > 0) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP) }
        if (settings.haptics && (dx != 0 || dy != 0)) keyboardView?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    override fun onTrackpadEnd() {
        updateAutoShift()
    }

    // MARK: - Grammar

    private val grammarAllowed: Boolean
        get() = settings.grammarCheckEnabled && languageHelp && panel != Panel.Translator

    private fun scheduleGrammarCheck() {
        grammarJob?.cancel()
        if (!grammarAllowed) {
            if (issues.isNotEmpty() || grammarWarning != null) {
                issues = emptyList()
                grammarWarning = null
                renderBar()
            }
            return
        }
        refreshLiveIssues()
        grammarJob = scope.launch {
            // Wait for a pause in typing; the public LanguageTool server allows about 20 checks a minute.
            delay(1200)
            val text = currentInputConnection?.getTextBeforeCursor(3000, 0)?.toString() ?: return@launch
            if (text.none { it.isLetter() }) {
                grammarResult = null
                refreshLiveIssues()
                return@launch
            }
            val language = settings.currentLanguage
            val cached = grammarResult
            if (cached != null && cached.text == text && cached.language == language) return@launch
            checking = true
            renderBar()
            val result = GrammarResult.check(text, language, settings.grammarLevel, LanguageToolClient.servers(settings))
            checking = false
            grammarResult = result
            grammarWarning = result.warning
            refreshLiveIssues()
        }
    }

    private fun refreshLiveIssues() {
        val result = grammarResult
        val context = currentInputConnection?.getTextBeforeCursor(3000, 0)?.toString()
        val live = if (result == null || context == null || result.language != settings.currentLanguage) emptyList()
                   else result.liveIssues(context, ignored)
        if (live != issues) {
            issues = live
            if (panel == Panel.None) renderBar()
        } else if (panel == Panel.None) {
            renderBar()
        }
    }

    private fun accept(issue: GrammarIssue, replacement: String) {
        val connection = currentInputConnection ?: return
        val before = connection.getTextBeforeCursor(3000, 0)?.toString() ?: return
        if (issue.end <= before.length && before.substring(issue.offset, issue.end) == issue.text && cursor >= before.length) {
            val start = cursor - before.length + issue.offset
            connection.beginBatchEdit()
            connection.setSelection(start, start + issue.length)
            connection.commitText(replacement, 1)
            val newCursor = cursor + replacement.length - issue.length
            connection.setSelection(newCursor, newCursor)
            connection.endBatchEdit()
        }
        grammarResult = null  // the offsets have changed; check again
        closePanel()
        scheduleGrammarCheck()
    }

    private fun ignore(issue: GrammarIssue) {
        ignored += issue.ignoreKey
        closePanel()
        refreshLiveIssues()
    }

    private fun explain(issue: GrammarIssue) {
        aiJob?.cancel()
        val assistant = try {
            Assistant(AiClientFactory.make(settings))
        } catch (e: AiException) {
            explanation = LoadState.Failed(e.message ?: "")
            renderBar()
            return
        }
        explanation = LoadState.Loading
        renderBar()
        aiJob = scope.launch {
            explanation = try {
                LoadState.Loaded(assistant.explain(issue, settings.currentLanguage))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LoadState.Failed(message(e))
            }
            renderBar()
        }
    }

    // MARK: - Clipboard and selection

    /** The copied text, or null (with a short message) when nothing is copied. */
    private fun clipboardText(): String? {
        // Android lets the keyboard that is in use read the clipboard.
        val clip = (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
        val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        if (text.isNullOrEmpty()) {
            Toast.makeText(this, "Nothing copied yet.", Toast.LENGTH_SHORT).show()
            return null
        }
        return text
    }

    /** Pastes the copied text into the app's text field, over the selection if there is one. */
    private fun pasteIntoField() {
        val text = clipboardText() ?: return
        currentInputConnection?.commitText(text, 1)
        closePanel()
    }

    /** Selects the whole text field, so the ✦ tools (and the app's Copy/Cut) work on all of it. */
    private fun selectAll() {
        val connection = currentInputConnection ?: return
        if (!connection.performContextMenuAction(android.R.id.selectAll)) {
            FieldText.whole(connection)?.let { connection.setSelection(0, it.length) }
        }
    }

    // MARK: - Panels

    private fun openPanel(newPanel: Panel) {
        panel = newPanel
        explanation = LoadState.Idle
        renderBar()
    }

    private fun closePanel(render: Boolean = true) {
        aiJob?.cancel()
        translateJob?.cancel()
        val wasTranslator = panel == Panel.Translator
        panel = Panel.None
        explanation = LoadState.Idle
        review = LoadState.Idle
        reviewTarget = null
        if (wasTranslator) {
            updateAutoShift()
            refreshKeyboard()
        }
        if (render) {
            renderBar()
            scheduleGrammarCheck()
        }
    }

    /** Checks or improves the selected text, or the whole text field when nothing is selected. */
    private fun startReview(check: Boolean) {
        aiJob?.cancel()
        panel = Panel.Review(check)
        reviewTarget = null
        val assistant = try {
            Assistant(AiClientFactory.make(settings))
        } catch (e: AiException) {
            review = LoadState.Failed(e.message ?: "")
            renderBar()
            return
        }
        val target = currentInputConnection?.let { FieldText.read(it) }
        if (target == null) {
            review = LoadState.Failed("Type some text first, or select the part you want checked.")
            renderBar()
            return
        }
        reviewTarget = target
        review = LoadState.Loading
        reviewProgress = null
        renderBar()
        val language = settings.currentLanguage
        val level = settings.grammarLevel
        // Each change shows in the panel as soon as the AI has written it. The answer is read on a
        // network thread, so the panel is updated on the main thread.
        val showProgress: suspend (ReviewProgress) -> Unit = { progress ->
            withContext(Dispatchers.Main) {
                reviewProgress = progress
                if (panel is Panel.Review) renderBar()
            }
        }
        aiJob = scope.launch {
            review = try {
                LoadState.Loaded(if (check) assistant.check(target.text, language, level, showProgress)
                                 else assistant.improve(target.text, language, showProgress))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LoadState.Failed(message(e))
            }
            renderBar()
        }
    }

    private fun useRevision(result: SentenceReview) {
        val target = reviewTarget ?: return
        val connection = currentInputConnection ?: return
        if (FieldText.replace(connection, target, result.revised)) {
            grammarResult = null
            closePanel()
        } else {
            // The text or selection changed while the AI was working; don't overwrite the wrong thing.
            review = LoadState.Failed("The text changed in the meantime. Close this and try again.")
            renderBar()
        }
    }

    // MARK: - Translator

    private fun openTranslator() {
        grammarJob?.cancel()
        panel = Panel.Translator
        translatorInput.clear()
        translationSource = null
        translation = LoadState.Idle
        page = KeyboardPage.LETTERS
        shift = ShiftState.OFF
        updateAutoShift()
        refreshKeyboard()
        renderBar()
    }

    private fun translatorEdited() {
        translationSource = null
        updateAutoShift()
        renderBar()
        translateJob?.cancel()
        if (translatorInput.isBlank()) {
            translation = LoadState.Idle
            renderBar()
            return
        }
        translateJob = scope.launch {
            delay(1200)
            runTranslation()
        }
    }

    private fun translateNow() {
        translateJob?.cancel()
        translateJob = scope.launch { runTranslation() }
    }

    private suspend fun runTranslation() {
        val text = translatorInput.toString().trim()
        if (text.isEmpty()) return
        val servers = settings.translatorUrls.mapNotNull { TranslationServerClient.create(it) }
        var aiProblem: String? = null
        val assistant = try {
            Assistant(AiClientFactory.make(settings))
        } catch (e: AiException) {
            aiProblem = e.message
            null
        }
        if (servers.isEmpty() && assistant == null) {
            translation = LoadState.Failed(aiProblem ?: "Set up a translator or AI helper in the Taalhulp app.")
            renderBar()
            return
        }
        translation = LoadState.Loading
        renderBar()
        val result = try {
            LoadState.Loaded(TranslationService(servers, assistant, aiProblem).translate(text, settings.translateFrom, settings.translateTo))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LoadState.Failed(message(e))
        }
        if (translatorInput.toString().trim() == text) {
            translation = result
            renderBar()
        }
    }

    /** Puts the selected text, or the whole text field, into the translator, so Insert replaces it. */
    private fun useFieldText() {
        val target = currentInputConnection?.let { FieldText.read(it) }
        if (target == null) {
            translation = LoadState.Failed("Type some text first, or select the part you want translated.")
            renderBar()
            return
        }
        translatorInput.clear()
        translatorInput.append(target.text)
        translationSource = target
        renderBar()
        translateNow()
    }

    /** Adds the copied text to the translator box and translates it right away. */
    private fun pasteIntoTranslator() {
        val text = clipboardText() ?: return
        if (translatorInput.isNotEmpty() && !translatorInput.last().isWhitespace()) translatorInput.append(' ')
        translatorInput.append(text)
        translatorEdited()
        translateNow()
    }

    private fun insertTranslation(result: Translation) {
        val connection = currentInputConnection ?: return
        val source = translationSource
        if (source != null) {
            if (!FieldText.replace(connection, source, result.translation)) {
                translation = LoadState.Failed("The text changed in the meantime. Tap Use my text again.")
                renderBar()
                return
            }
        } else {
            val before = connection.getTextBeforeCursor(1, 0)?.toString() ?: ""
            val needsSpace = before.isNotEmpty() && !before.last().isWhitespace()
            connection.commitText((if (needsSpace) " " else "") + result.translation, 1)
        }
        closePanel()
    }

    private fun cycleTranslationLanguage(source: Boolean) {
        val all = KeyboardLanguage.entries
        val other = if (source) settings.translateTo else settings.translateFrom
        var index = all.indexOf(if (source) settings.translateFrom else settings.translateTo)
        do { index = (index + 1) % all.size } while (all[index] == other)
        settings = if (source) settings.copy(translateFrom = all[index]) else settings.copy(translateTo = all[index])
        store.save(settings)
        refreshKeyboard()
        renderBar()
        translateNow()
    }

    private fun swapTranslationLanguages() {
        val loaded = translation as? LoadState.Loaded
        settings = settings.copy(translateFrom = settings.translateTo, translateTo = settings.translateFrom)
        store.save(settings)
        if (loaded != null) {
            // Swapping after a translation: continue from the translated text.
            translatorInput.clear()
            translatorInput.append(loaded.value.translation)
            translationSource = null
        }
        refreshKeyboard()
        renderBar()
        translateNow()
    }

    // MARK: - Rendering the bar above the keys

    private fun renderBar() {
        val host = barHost ?: return
        val ui = ui ?: return
        host.removeAllViews()
        val content = when (val current = panel) {
            Panel.None -> suggestionBar(ui)
            Panel.Tools -> toolsPanel(ui)
            is Panel.Issue -> issuePanel(ui, current.issue)
            is Panel.Review -> reviewPanel(ui, current.check)
            Panel.Translator -> translatorPanel(ui)
        }
        val margin = ui.dp(6)
        host.addView(content, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(margin, margin, margin, 0)
        })
    }

    private fun closeButton(ui: Ui) = ui.button("✕") { closePanel() }

    private fun suggestionBar(ui: Ui): View {
        val tools = ui.button("✦") { openPanel(Panel.Tools) }
        val chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        if (languageHelp) {
            for (issue in issues.take(8)) {
                val fix = issue.replacements.firstOrNull()
                val label = if (fix != null) "${issue.text} → $fix" else issue.text
                val color = if (issue.kind == GrammarIssue.Kind.ERROR) ui.colors.error else ui.colors.tip
                chips.addView(ui.chip(label, color) { openPanel(Panel.Issue(issue)) },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = ui.dp(6) })
            }
            val status = when {
                checking && issues.isEmpty() -> "Checking…"
                issues.isEmpty() && grammarWarning != null -> grammarWarning
                else -> null
            }
            status?.let { chips.addView(ui.text(it, 13f, ui.colors.secondaryText, maxLines = 1)) }
        }
        return ui.row(8, tools, ui.horizontalScroll(chips)).apply {
            minimumHeight = ui.dp(38)
        }
    }

    private fun toolsPanel(ui: Ui): View {
        val header = ui.row(8, ui.text("✦ Language tools", 15f, bold = true), ui.spacer(), closeButton(ui))
        val buttons = ui.row(8,
            ui.button("Is this correct?") { startReview(check = true) },
            ui.button("Improve") { startReview(check = false) },
            ui.button("Translate") { openTranslator() },
        )
        val editing = ui.row(8,
            ui.button("Select all") { selectAll() },
            ui.button("Paste") { pasteIntoField() },
        )
        val note = ui.text("Works on the selected text, or the whole text field when nothing is selected.", 12f, ui.colors.secondaryText)
        return ui.panel(header, listOf(ui.horizontalScroll(buttons), ui.horizontalScroll(editing), note), null)
    }

    private fun issuePanel(ui: Ui, issue: GrammarIssue): View {
        val isError = issue.kind == GrammarIssue.Kind.ERROR
        val badge = ui.text(if (isError) "● Error" else "● Tip (optional)", 14f, if (isError) ui.colors.error else ui.colors.tip, bold = true)
        val header = ui.row(8, badge, ui.spacer(), closeButton(ui))
        val content = mutableListOf<View>(
            ui.text("“${issue.text}”", 15f, bold = true),
            ui.text(issue.message, 14f),
        )
        if (issue.replacements.isNotEmpty()) {
            val fixes = ui.row(8, *issue.replacements.take(4).map { fix ->
                ui.button("→ ${fix.ifEmpty { "(remove)" }}", prominent = true) { accept(issue, fix) }
            }.toTypedArray())
            content += ui.horizontalScroll(fixes)
        }
        when (val state = explanation) {
            LoadState.Idle -> {}
            LoadState.Loading -> content += ui.text("Asking ${settings.aiProvider.title}…", 13f, ui.colors.secondaryText)
            is LoadState.Loaded -> content += ui.text(state.value, 14f)
            is LoadState.Failed -> content += ui.text(state.message, 13f, ui.colors.warning)
        }
        val actions = mutableListOf<View>()
        if (settings.aiProvider != AiProvider.NONE && explanation == LoadState.Idle) actions += ui.button("Explain") { explain(issue) }
        actions += ui.button("Ignore") { ignore(issue) }
        return ui.panel(header, content, ui.row(8, *actions.toTypedArray()))
    }

    private fun reviewPanel(ui: Ui, check: Boolean): View {
        val title = ui.text(if (check) "Is this correct?" else "Improve", 15f, bold = true)
        val headerViews = mutableListOf<View>(title)
        val loaded = review as? LoadState.Loaded
        if (loaded != null && check) {
            val correct = loaded.value.isCorrect
            headerViews += ui.text(if (correct) "Correct" else "Not quite", 13f, if (correct) ui.colors.correct else ui.colors.error, bold = true)
        }
        headerViews += ui.spacer()
        headerViews += closeButton(ui)
        val header = ui.row(8, *headerViews.toTypedArray())

        val target = reviewTarget
        val content = mutableListOf<View>()
        when (val state = review) {
            LoadState.Idle, LoadState.Loading -> {
                val found = reviewProgress?.changes.orEmpty()
                if (target != null && found.isEmpty()) {
                    val words = target.text.split(Regex("\\s+")).count { it.isNotEmpty() }
                    val what = if (target is ReviewTarget.Selection) "Selected text" else "Whole text"
                    content += ui.text("$what · $words word${if (words == 1) "" else "s"}", 12f, ui.colors.secondaryText, bold = true)
                    content += ui.text("“${target.text}”", 13f, ui.colors.secondaryText, maxLines = 2)
                }
                content += ui.text(progressLine(), 13f, ui.colors.secondaryText)
                // The changes so far, while the AI is still going through the text.
                for (change in found) content += changeRow(ui, change)
            }
            is LoadState.Failed -> content += ui.text(state.message, 14f, ui.colors.warning)
            is LoadState.Loaded -> {
                val result = state.value
                content += ui.text(result.summary, 14f, bold = true)
                if (result.revised != target?.text) content += ui.boxed(ui.text(result.revised, 14f))
                if (result.unplacedChanges > 0) {
                    val count = result.unplacedChanges
                    content += ui.text("$count change${if (count == 1) "" else "s"} below couldn't be found in your text, so " +
                        "${if (count == 1) "it isn't" else "they aren't"} in the version above.", 12f, ui.colors.warning)
                }
                for (change in result.changes) content += changeRow(ui, change)
            }
        }
        val actions = mutableListOf<View>()
        if (loaded != null && target != null && loaded.value.revised != target.text) {
            actions += ui.button(if (target is ReviewTarget.Selection) "Replace selection" else "Replace text", prominent = true) {
                useRevision(loaded.value)
            }
        }
        actions += ui.button("Done") { closePanel() }
        return ui.panel(header, content, ui.row(8, *actions.toTypedArray()), maxHeightDp = 260)
    }

    /** "Asking Claude…", "Claude is thinking…", or how many changes it has found so far. */
    private fun progressLine(): String {
        val name = settings.aiProvider.title
        val progress = reviewProgress ?: return "Asking $name…"
        if (progress.isThinking) return "$name is thinking…"
        val count = progress.changes.size
        return if (count == 0) "$name is going through your text…" else "$count change${if (count == 1) "" else "s"} so far…"
    }

    private fun changeRow(ui: Ui, change: SentenceReview.Change): View {
        val line = ui.row(6,
            ui.strikethrough(ui.text(change.original, 13f, ui.colors.secondaryText, maxLines = 1)),
            ui.text("→", 13f),
            ui.text(change.replacement, 13f, bold = true, maxLines = 1),
        )
        if (change.optional) line.addView(ui.text("optional", 11f, ui.colors.tip))
        return ui.column(2, listOf(line, ui.text(change.explanation, 12f, ui.colors.secondaryText)))
    }

    private fun translatorPanel(ui: Ui): View {
        val header = ui.row(6,
            ui.button(settings.translateFrom.shortLabel) { cycleTranslationLanguage(source = true) },
            ui.button("⇄") { swapTranslationLanguages() },
            ui.button(settings.translateTo.shortLabel) { cycleTranslationLanguage(source = false) },
            ui.spacer(),
            ui.button("Use my text") { useFieldText() },
            closeButton(ui),
        )
        val input = if (translatorInput.isEmpty())
            ui.boxed(ui.text("Type here in ${settings.translateFrom.englishName}…", 14f, ui.colors.secondaryText))
        else ui.boxed(ui.text(translatorInput.toString() + "▏", 14f, maxLines = 4))
        val content = mutableListOf<View>(input)
        when (val state = translation) {
            LoadState.Idle -> content += ui.text("The ${settings.translateTo.englishName} translation appears here.", 13f, ui.colors.secondaryText)
            LoadState.Loading -> content += ui.text("Translating…", 13f, ui.colors.secondaryText)
            is LoadState.Failed -> content += ui.text(state.message, 13f, ui.colors.warning)
            is LoadState.Loaded -> {
                content += ui.text(state.value.translation, 15f, bold = true)
                if (state.value.notes.isNotEmpty()) content += ui.text(state.value.notes, 12f, ui.colors.secondaryText)
            }
        }
        val loaded = translation as? LoadState.Loaded
        val actions = mutableListOf<View>(ui.button("Paste") { pasteIntoTranslator() })
        loaded?.let { actions += ui.button(if (translationSource != null) "Replace" else "Insert", prominent = true) { insertTranslation(it.value) } }
        return ui.panel(header, content, ui.row(8, *actions.toTypedArray()), maxHeightDp = 200)
    }

    private fun message(error: Exception): String = when (error) {
        is AiException -> error.message ?: "Something went wrong. Try again."
        else -> error.message ?: "Something went wrong. Try again."
    }
}
