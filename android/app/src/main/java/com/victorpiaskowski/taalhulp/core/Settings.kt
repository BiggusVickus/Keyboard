package com.victorpiaskowski.taalhulp.core

import org.json.JSONArray
import org.json.JSONObject

/** How picky the grammar check should be. */
enum class GrammarLevel(val title: String, val detail: String) {
    ERRORS_ONLY("Errors only", "Only flags real mistakes (de/het, word order, verb forms…). Correct sentences are left alone."),
    ERRORS_AND_IMPROVEMENTS("Errors + optional tips", "Also suggests a better word now and then, clearly marked as optional."),
    POLISH("Polish", "Also suggests more natural, native-sounding phrasing. Most suggestions will be optional.");

    val showsImprovements: Boolean get() = this != ERRORS_ONLY
}

/** Which AI answers Explain, Is this correct?, Improve and (other languages in) the translator. */
enum class AiProvider(val title: String) {
    NONE("None"),
    CLAUDE("Claude"),
    LOCAL("Local LLM"),
}

data class ClaudeModelOption(val id: String, val name: String, val note: String) {
    companion object {
        val ALL = listOf(
            ClaudeModelOption("claude-haiku-5-5", "Haiku 5.5", "Cheapest and fastest"),
            ClaudeModelOption("claude-sonnet-5-5", "Sonnet 5.5", "Recommended balance"),
            ClaudeModelOption("claude-opus-5-5", "Opus 5.5", "Most careful explanations"),
            ClaudeModelOption("claude-fable-5-1", "Fable 5.1", "Most capable, most expensive"),
        )
        const val DEFAULT_ID = "claude-sonnet-5-5"
    }
}

/** Everything the user can configure. The keyboard and the app read the same copy. */
data class TaalhulpSettings(
    // Languages
    val enabledLanguages: List<KeyboardLanguage> = listOf(KeyboardLanguage.DUTCH, KeyboardLanguage.ENGLISH, KeyboardLanguage.GERMAN),
    val currentLanguage: KeyboardLanguage = KeyboardLanguage.DUTCH,
    // Typing
    val autoCapitalize: Boolean = true,
    val haptics: Boolean = true,
    val keySounds: Boolean = true,
    // Grammar
    val grammarCheckEnabled: Boolean = true,
    val grammarLevel: GrammarLevel = GrammarLevel.ERRORS_AND_IMPROVEMENTS,
    /** Your own LanguageTool server, e.g. "http://192.168.1.20:8010/v2/check". Empty = none. */
    val languageToolUrl: String = "",
    // Translator
    val translateFrom: KeyboardLanguage = KeyboardLanguage.ENGLISH,
    val translateTo: KeyboardLanguage = KeyboardLanguage.DUTCH,
    /** Your own translation servers (Tools/server/translate_server.py), main (PC) and backup (Pi). */
    val translatorUrl: String = "",
    val translatorBackupUrl: String = "",
    // AI
    val aiProvider: AiProvider = AiProvider.LOCAL,
    val claudeModel: String = ClaudeModelOption.DEFAULT_ID,
    val claudeApiKey: String = "",
    /** OpenAI-compatible server (Ollama), e.g. "http://192.168.1.20:11434/v1". Tried first. */
    val localBaseUrl: String = "http://192.168.1.20:11434/v1",
    val localModel: String = "qwen3:14b",
    /** Used when the main server doesn't answer (PC off). Empty = no backup. */
    val localBackupBaseUrl: String = "",
    /** Empty = same model as the main server. */
    val localBackupModel: String = "",
    /** Models offered in the Model dropdowns. */
    val localModels: List<String> = emptyList(),
    /** Let reasoning models (Qwen) think first: minutes instead of seconds on a big model. */
    val localThinking: Boolean = false,
) {
    /** The language after [currentLanguage] in the enabled list (wraps around). */
    fun nextLanguage(): KeyboardLanguage {
        val languages = enabledLanguages.ifEmpty { KeyboardLanguage.entries }
        val index = languages.indexOf(currentLanguage)
        return if (index < 0) languages[0] else languages[(index + 1) % languages.size]
    }

    /** Your own LanguageTool server, if one is set (the public one typed in doesn't count). */
    val ownLanguageToolUrl: String?
        get() = languageToolUrl.trim().takeIf { it.isNotEmpty() && it != PUBLIC_LANGUAGE_TOOL_URL }

    /** The translation servers that are filled in, main first. */
    val translatorUrls: List<String>
        get() = listOf(translatorUrl, translatorBackupUrl).map { it.trim() }.filter { it.isNotEmpty() }

    /** What the Model dropdowns offer: your list plus whatever is selected now. */
    val localModelChoices: List<String>
        get() = (localModels + localModel + localBackupModel).map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    fun toJson(): String = JSONObject().apply {
        put("enabledLanguages", JSONArray(enabledLanguages.map { it.code }))
        put("currentLanguage", currentLanguage.code)
        put("autoCapitalize", autoCapitalize)
        put("haptics", haptics)
        put("keySounds", keySounds)
        put("grammarCheckEnabled", grammarCheckEnabled)
        put("grammarLevel", grammarLevel.name)
        put("languageToolUrl", languageToolUrl)
        put("translateFrom", translateFrom.code)
        put("translateTo", translateTo.code)
        put("translatorUrl", translatorUrl)
        put("translatorBackupUrl", translatorBackupUrl)
        put("aiProvider", aiProvider.name)
        put("claudeModel", claudeModel)
        put("claudeApiKey", claudeApiKey)
        put("localBaseUrl", localBaseUrl)
        put("localModel", localModel)
        put("localBackupBaseUrl", localBackupBaseUrl)
        put("localBackupModel", localBackupModel)
        put("localModels", JSONArray(localModels))
        put("localThinking", localThinking)
    }.toString()

    companion object {
        /** The free public server: used when you have no server of your own, or yours can't be reached. */
        const val PUBLIC_LANGUAGE_TOOL_URL = "https://api.languagetool.org/v2/check"

        /** Missing or unreadable values get their defaults, so a new setting never wipes the others. */
        fun fromJson(json: String?): TaalhulpSettings {
            val d = TaalhulpSettings()
            val o = try {
                if (json.isNullOrBlank()) return d else JSONObject(json)
            } catch (e: Exception) {
                return d
            }
            fun string(key: String, default: String) = if (o.has(key) && !o.isNull(key)) o.optString(key, default) else default
            fun bool(key: String, default: Boolean) = if (o.has(key)) o.optBoolean(key, default) else default
            fun language(key: String, default: KeyboardLanguage) = KeyboardLanguage.fromCode(o.optString(key)) ?: default
            fun strings(key: String): List<String>? = o.optJSONArray(key)?.let { array -> (0 until array.length()).map { array.optString(it) } }

            return TaalhulpSettings(
                enabledLanguages = strings("enabledLanguages")?.mapNotNull { KeyboardLanguage.fromCode(it) }?.ifEmpty { null } ?: d.enabledLanguages,
                currentLanguage = language("currentLanguage", d.currentLanguage),
                autoCapitalize = bool("autoCapitalize", d.autoCapitalize),
                haptics = bool("haptics", d.haptics),
                keySounds = bool("keySounds", d.keySounds),
                grammarCheckEnabled = bool("grammarCheckEnabled", d.grammarCheckEnabled),
                grammarLevel = GrammarLevel.entries.firstOrNull { it.name == o.optString("grammarLevel") } ?: d.grammarLevel,
                languageToolUrl = string("languageToolUrl", d.languageToolUrl),
                translateFrom = language("translateFrom", d.translateFrom),
                translateTo = language("translateTo", d.translateTo),
                translatorUrl = string("translatorUrl", d.translatorUrl),
                translatorBackupUrl = string("translatorBackupUrl", d.translatorBackupUrl),
                aiProvider = AiProvider.entries.firstOrNull { it.name == o.optString("aiProvider") } ?: d.aiProvider,
                claudeModel = string("claudeModel", d.claudeModel),
                claudeApiKey = string("claudeApiKey", d.claudeApiKey),
                localBaseUrl = string("localBaseUrl", d.localBaseUrl),
                localModel = string("localModel", d.localModel),
                localBackupBaseUrl = string("localBackupBaseUrl", d.localBackupBaseUrl),
                localBackupModel = string("localBackupModel", d.localBackupModel),
                localModels = strings("localModels") ?: d.localModels,
                localThinking = bool("localThinking", d.localThinking),
            )
        }
    }
}
