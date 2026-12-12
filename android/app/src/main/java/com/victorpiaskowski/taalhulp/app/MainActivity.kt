package com.victorpiaskowski.taalhulp.app

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.victorpiaskowski.taalhulp.core.AiProvider
import com.victorpiaskowski.taalhulp.core.ClaudeModelOption
import com.victorpiaskowski.taalhulp.core.GrammarLevel
import com.victorpiaskowski.taalhulp.core.KeyboardLanguage
import com.victorpiaskowski.taalhulp.core.OpenAiCompatibleClient
import com.victorpiaskowski.taalhulp.core.TaalhulpSettings
import kotlinx.coroutines.launch

/** The Taalhulp app: turning the keyboard on, and its settings. */
class MainActivity : ComponentActivity() {
    private val resumed = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val store = SettingsStore(this)
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    SettingsScreen(store, resumed.intValue, ::openKeyboardSettings, ::showKeyboardPicker, ::keyboardStatus)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed.intValue++  // re-check whether the keyboard is on after coming back from Android's settings
    }

    private fun openKeyboardSettings() = startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))

    private fun showKeyboardPicker() = (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker()

    /** (turned on in Android's settings, chosen as the current keyboard) */
    private fun keyboardStatus(): Pair<Boolean, Boolean> {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        val enabled = imm.enabledInputMethodList.any { it.packageName == packageName }
        val current = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)?.startsWith("$packageName/") == true
        return enabled to current
    }
}

@Composable
private fun SettingsScreen(
    store: SettingsStore,
    resumed: Int,
    openKeyboardSettings: () -> Unit,
    showKeyboardPicker: () -> Unit,
    keyboardStatus: () -> Pair<Boolean, Boolean>,
) {
    var settings by remember { mutableStateOf(store.load()) }
    fun update(change: (TaalhulpSettings) -> TaalhulpSettings) {
        settings = change(settings)
        store.save(settings)
    }

    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Taalhulp", style = MaterialTheme.typography.headlineMedium)
        SetupSection(resumed, openKeyboardSettings, showKeyboardPicker, keyboardStatus)

        Section("Languages", "The language key switches between the languages that are on. Hold it to switch to another keyboard.") {
            for (language in KeyboardLanguage.entries) {
                CheckRow(language.displayName, language in settings.enabledLanguages) { on ->
                    update { s ->
                        val list = if (on) (s.enabledLanguages + language).distinct()
                                   else s.enabledLanguages.filter { it != language }.ifEmpty { s.enabledLanguages }
                        s.copy(enabledLanguages = list, currentLanguage = if (s.currentLanguage in list) s.currentLanguage else list[0])
                    }
                }
            }
        }

        Section("Typing", "Hold the space bar to move the cursor; rest your finger at the screen edge to keep it moving.") {
            SwitchRow("Auto-capitalisation", settings.autoCapitalize) { on -> update { it.copy(autoCapitalize = on) } }
            SwitchRow("Haptic feedback", settings.haptics) { on -> update { it.copy(haptics = on) } }
            SwitchRow("Key sounds", settings.keySounds) { on -> update { it.copy(keySounds = on) } }
        }

        Section("Grammar", settings.grammarLevel.detail +
            if (settings.ownLanguageToolUrl == null) " Checks use the free public LanguageTool server; add your own to use it first."
            else " Checks go to your server first; if it doesn't answer within 3 seconds, the public server is used.") {
            SwitchRow("Check grammar", settings.grammarCheckEnabled) { on -> update { it.copy(grammarCheckEnabled = on) } }
            for (level in GrammarLevel.entries) {
                RadioRow(level.title, settings.grammarLevel == level) { update { it.copy(grammarLevel = level) } }
            }
            UrlField("Your LanguageTool server (optional)", settings.languageToolUrl, "http://192.168.1.20:8010/v2/check") { v ->
                update { it.copy(languageToolUrl = v) }
            }
        }

        AiSection(settings, ::update)

        Section("Translator", if (settings.translatorUrls.isEmpty())
            "Optional: your own Dutch ↔ English models (Tools/server/translate_server.py). Without them, the AI helper translates."
            else "Dutch ↔ English goes to the main server first, then the backup. German, or both servers off: the AI helper translates.") {
            UrlField("Main server (PC)", settings.translatorUrl, "http://192.168.1.20:8020") { v -> update { it.copy(translatorUrl = v) } }
            UrlField("Backup server (Pi)", settings.translatorBackupUrl, "http://192.168.1.30:8020") { v -> update { it.copy(translatorBackupUrl = v) } }
        }
    }
}

@Composable
private fun SetupSection(resumed: Int, openKeyboardSettings: () -> Unit, showKeyboardPicker: () -> Unit,
                         keyboardStatus: () -> Pair<Boolean, Boolean>) {
    // Re-read each time the app comes back to the front.
    val (enabled, current) = remember(resumed) { keyboardStatus() }
    var tryText by remember { mutableStateOf("") }
    Section("Setup", null) {
        Text(if (enabled) "✓ Taalhulp is turned on." else "1. Turn on Taalhulp in Android's keyboard settings.")
        if (!enabled) Button(onClick = openKeyboardSettings) { Text("Open keyboard settings") }
        Text(if (current) "✓ Taalhulp is the keyboard in use." else "2. Switch to Taalhulp.")
        if (enabled && !current) Button(onClick = showKeyboardPicker) { Text("Choose keyboard") }
        OutlinedTextField(tryText, { tryText = it }, Modifier.fillMaxWidth(), label = { Text("Try it here") }, minLines = 2)
    }
}

@Composable
private fun AiSection(settings: TaalhulpSettings, update: ((TaalhulpSettings) -> TaalhulpSettings) -> Unit) {
    val footer = when (settings.aiProvider) {
        AiProvider.NONE -> "Only LanguageTool is used: no explanations, Is this correct? or Improve."
        AiProvider.CLAUDE -> "Used only when you tap Explain, Is this correct?, Improve or translate. Create an API key at platform.claude.com."
        AiProvider.LOCAL -> "Ollama or LM Studio on your own computer. Start Ollama with OLLAMA_HOST=0.0.0.0 and use the computer's IP or Tailscale address, ending in /v1. The main server is asked first; if it doesn't answer within about 3 seconds (PC off), the backup is used."
    }
    Section("AI helper", footer) {
        for (provider in AiProvider.entries) {
            RadioRow(provider.title, settings.aiProvider == provider) { update { it.copy(aiProvider = provider) } }
        }
        when (settings.aiProvider) {
            AiProvider.CLAUDE -> {
                Dropdown("Model", settings.claudeModel, ClaudeModelOption.ALL.map { it.id }) { id -> update { it.copy(claudeModel = id) } }
                OutlinedTextField(settings.claudeApiKey, { v -> update { it.copy(claudeApiKey = v.trim()) } }, Modifier.fillMaxWidth(),
                    label = { Text("API key (sk-ant-…)") }, singleLine = true, visualTransformation = PasswordVisualTransformation())
            }
            AiProvider.LOCAL -> LocalAiSettings(settings, update)
            AiProvider.NONE -> {}
        }
    }
}

@Composable
private fun LocalAiSettings(settings: TaalhulpSettings, update: ((TaalhulpSettings) -> TaalhulpSettings) -> Unit) {
    val scope = rememberCoroutineScope()
    var newModel by remember { mutableStateOf("") }
    var fetchMessage by remember { mutableStateOf<String?>(null) }

    UrlField("Main server (PC)", settings.localBaseUrl, "http://192.168.1.20:11434/v1") { v -> update { it.copy(localBaseUrl = v) } }
    Dropdown("Model", settings.localModel, settings.localModelChoices) { m -> update { it.copy(localModel = m) } }
    UrlField("Backup server (Pi), optional", settings.localBackupBaseUrl, "http://192.168.1.30:11434/v1") { v ->
        update { it.copy(localBackupBaseUrl = v) }
    }
    if (settings.localBackupBaseUrl.isNotBlank()) {
        Dropdown("Backup model", settings.localBackupModel.ifEmpty { "Same as main" }, listOf("Same as main") + settings.localModelChoices) { m ->
            update { it.copy(localBackupModel = if (m == "Same as main") "" else m) }
        }
    }
    SwitchRow("Let the model think (slower)", settings.localThinking) { on -> update { it.copy(localThinking = on) } }

    HorizontalDivider()
    Text("Models", fontWeight = FontWeight.SemiBold)
    for (model in settings.localModels) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(model, Modifier.weight(1f))
            TextButton(onClick = {
                update { s ->
                    val list = s.localModels - model
                    s.copy(localModels = list,
                        localModel = if (s.localModel == model) list.firstOrNull() ?: "" else s.localModel,
                        localBackupModel = if (s.localBackupModel == model) "" else s.localBackupModel)
                }
            }) { Text("Remove") }
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(newModel, { newModel = it }, Modifier.weight(1f), label = { Text("Add a model, e.g. qwen3.5:9b") }, singleLine = true)
        Button(enabled = newModel.isNotBlank(), onClick = {
            val name = newModel.trim()
            update { s -> s.copy(localModels = (s.localModels + name).distinct(), localModel = s.localModel.ifEmpty { name }) }
            newModel = ""
        }) { Text("Add") }
    }
    OutlinedButton(onClick = {
        scope.launch {
            val found = mutableListOf<String>()
            val problems = mutableListOf<String>()
            for (url in listOf(settings.localBaseUrl, settings.localBackupBaseUrl).filter { it.isNotBlank() }) {
                val client = OpenAiCompatibleClient.create(url, "")
                if (client == null) {
                    problems += "$url isn't a valid URL."
                    continue
                }
                try {
                    found += client.listModels()
                } catch (e: Exception) {
                    problems += e.message ?: "Couldn't reach $url"
                }
            }
            var added = 0
            update { s ->
                val list = (s.localModels + found).distinct()
                added = list.size - s.localModels.size
                s.copy(localModels = list, localModel = s.localModel.ifEmpty { list.firstOrNull() ?: "" })
            }
            fetchMessage = (listOf("Found ${found.distinct().size}, added $added new.") + problems).joinToString("\n")
        }
    }) { Text("Add the models on my servers") }
    fetchMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}

// MARK: - Small building blocks

@Composable
private fun Section(title: String, footer: String?, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        HorizontalDivider()
        Text(title, style = MaterialTheme.typography.titleMedium)
        content()
        footer?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked, onChange)
    }
}

@Composable
private fun CheckRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, onChange)
        Text(label)
    }
}

@Composable
private fun RadioRow(label: String, selected: Boolean, onSelect: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, onSelect)
        Text(label)
    }
}

@Composable
private fun UrlField(label: String, value: String, placeholder: String, onChange: (String) -> Unit) {
    OutlinedTextField(value, { onChange(it.trim()) }, Modifier.fillMaxWidth(), label = { Text(label) },
        placeholder = { Text(placeholder) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
}

@Composable
private fun Dropdown(label: String, selected: String, options: List<String>, onSelect: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label)
        Column {
            OutlinedButton(onClick = { open = true }) { Text(selected.ifEmpty { "Choose…" }) }
            DropdownMenu(open, { open = false }) {
                if (options.isEmpty()) DropdownMenuItem({ Text("Add a model below first") }, onClick = { open = false })
                for (option in options) {
                    DropdownMenuItem({ Text(option) }, onClick = {
                        onSelect(option)
                        open = false
                    })
                }
            }
        }
    }
}
