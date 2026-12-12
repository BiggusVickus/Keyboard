package com.victorpiaskowski.taalhulp.core

/** The languages the keyboard can type in. */
enum class KeyboardLanguage(
    val code: String,
    /** Name shown in settings and on the space bar. */
    val displayName: String,
    /** English name, for the translator and AI prompts. */
    val englishName: String,
    /** Language code LanguageTool expects. */
    val languageToolCode: String,
) {
    ENGLISH("en", "English", "English", "en-US"),
    GERMAN("de", "Deutsch", "German", "de-DE"),
    DUTCH("nl", "Nederlands", "Dutch", "nl");

    /** Short label on the language key. */
    val shortLabel: String get() = code.uppercase()

    companion object {
        fun fromCode(code: String?): KeyboardLanguage? = entries.firstOrNull { it.code == code }
    }
}

enum class KeyboardPage { LETTERS, NUMBERS, SYMBOLS }

/** What the text field is for: e-mail and web address fields get extra keys next to the space bar. */
enum class FieldKind { TEXT, EMAIL, URL }

sealed interface KeyKind {
    /** Types a character. Stored lowercase; shift makes it uppercase. */
    data class Character(val text: String) : KeyKind
    data object Shift : KeyKind
    data object Delete : KeyKind
    data object Space : KeyKind
    data object Return : KeyKind
    /** Switches between EN / DE / NL; long-press opens Android's keyboard picker. */
    data object LanguageSwitch : KeyKind
    /** Switches between the letter, number and symbol pages. */
    data class Page(val page: KeyboardPage) : KeyKind
}

/** One key. [width] is relative: 1 = a normal letter key. */
data class Key(
    val kind: KeyKind,
    val width: Float = 1f,
    /** Offered when the key is long-pressed (e → é ë è …). */
    val alternates: List<String> = emptyList(),
    /** Position in the layout, so two identical keys still differ. */
    val id: String,
) {
    val character: String? get() = (kind as? KeyKind.Character)?.text
}

/** A full keyboard page: rows of keys. Same layouts as the iPhone version. */
class KeyboardLayout(val rows: List<List<Key>>) {
    companion object {
        fun make(language: KeyboardLanguage, page: KeyboardPage, field: FieldKind = FieldKind.TEXT): KeyboardLayout {
            val charRows = when (page) {
                KeyboardPage.LETTERS -> LETTER_ROWS
                KeyboardPage.NUMBERS -> NUMBER_ROWS
                KeyboardPage.SYMBOLS -> SYMBOL_ROWS
            }
            val rows = charRows.mapIndexed { rowIndex, chars ->
                val row = chars.mapIndexed { index, char ->
                    Key(KeyKind.Character(char), alternates = alternates(char, language, page), id = "$rowIndex-$index-$char")
                }.toMutableList()
                // The last character row gets shift (or the page toggle) on the left and delete on the right.
                if (rowIndex == charRows.lastIndex) {
                    row.add(0, when (page) {
                        KeyboardPage.LETTERS -> Key(KeyKind.Shift, 1.4f, id = "shift")
                        KeyboardPage.NUMBERS -> Key(KeyKind.Page(KeyboardPage.SYMBOLS), 1.4f, id = "to-symbols")
                        KeyboardPage.SYMBOLS -> Key(KeyKind.Page(KeyboardPage.NUMBERS), 1.4f, id = "to-numbers")
                    })
                    row.add(Key(KeyKind.Delete, 1.4f, id = "delete"))
                }
                row.toList()
            }.toMutableList()

            val bottom = mutableListOf(
                Key(KeyKind.Page(if (page == KeyboardPage.LETTERS) KeyboardPage.NUMBERS else KeyboardPage.LETTERS), 1.4f, id = "page-toggle"),
                Key(KeyKind.LanguageSwitch, 1.1f, id = "language"),
                Key(KeyKind.Space, 5f, id = "space"),
            )
            if (page == KeyboardPage.LETTERS) {
                for (char in extraBottomKeys(field)) {
                    bottom.add(Key(KeyKind.Character(char), alternates = alternates(char, language, page), id = "extra-$char"))
                }
            }
            bottom.add(Key(KeyKind.Return, 2f, id = "return"))
            rows.add(bottom)
            return KeyboardLayout(rows)
        }

        /** A period sits right of the space bar; long-press it for .com, .nl … */
        fun extraBottomKeys(field: FieldKind): List<String> = when (field) {
            FieldKind.TEXT -> listOf(".")
            FieldKind.EMAIL -> listOf("@", ".")
            FieldKind.URL -> listOf(".", "/")
        }

        /** All three languages use plain QWERTY. German umlauts and ß are on long-press. */
        val LETTER_ROWS: List<List<String>> = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm").map { row -> row.map { it.toString() } }

        val NUMBER_ROWS: List<List<String>> = listOf(
            listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
            listOf("-", "/", ":", ";", "(", ")", "€", "&", "@", "\""),
            listOf(".", ",", "?", "!", "'"),
        )

        val SYMBOL_ROWS: List<List<String>> = listOf(
            listOf("[", "]", "{", "}", "#", "%", "^", "*", "+", "="),
            listOf("_", "\\", "|", "~", "<", ">", "$", "£", "¥", "•"),
            listOf(".", ",", "?", "!", "'"),
        )

        fun alternates(char: String, language: KeyboardLanguage, page: KeyboardPage): List<String> = when (page) {
            KeyboardPage.LETTERS -> if (char == ".") urlEndings(language) else letterAlternates(char, language)
            else -> SYMBOL_ALTERNATES[char].orEmpty()
        }

        /** Accents in the usual order, with the ones a language uses most moved to the front. */
        fun letterAlternates(char: String, language: KeyboardLanguage): List<String> {
            val preferred = when (language to char) {
                KeyboardLanguage.GERMAN to "a" -> listOf("ä")
                KeyboardLanguage.GERMAN to "o" -> listOf("ö")
                KeyboardLanguage.GERMAN to "u" -> listOf("ü")
                KeyboardLanguage.GERMAN to "s" -> listOf("ß")
                // Dutch: diaeresis (ë, ï) and acute accents for stress (één, dát) are the common ones.
                KeyboardLanguage.DUTCH to "e" -> listOf("é", "ë")
                KeyboardLanguage.DUTCH to "i" -> listOf("ï", "í", "ij")
                KeyboardLanguage.DUTCH to "o" -> listOf("ó", "ö")
                KeyboardLanguage.DUTCH to "a" -> listOf("á", "ä")
                KeyboardLanguage.DUTCH to "u" -> listOf("ú", "ü")
                KeyboardLanguage.DUTCH to "y" -> listOf("ij")
                else -> emptyList()
            }
            return (preferred + LETTER_ACCENTS[char].orEmpty()).distinct()
        }

        val LETTER_ACCENTS: Map<String, List<String>> = mapOf(
            "a" to listOf("à", "á", "â", "ä", "æ", "ã", "å", "ā"),
            "c" to listOf("ç", "ć", "č"),
            "e" to listOf("è", "é", "ê", "ë", "ē", "ė", "ę"),
            "i" to listOf("î", "ï", "í", "ī", "į", "ì"),
            "l" to listOf("ł"),
            "n" to listOf("ñ", "ń"),
            "o" to listOf("ô", "ö", "ò", "ó", "œ", "ø", "ō", "õ"),
            "s" to listOf("ß", "ś", "š"),
            "u" to listOf("û", "ü", "ù", "ú", "ū"),
            "y" to listOf("ÿ"),
            "z" to listOf("ž", "ź", "ż"),
        )

        val SYMBOL_ALTERNATES: Map<String, List<String>> = mapOf(
            "0" to listOf("°"),
            "-" to listOf("–", "—", "•"),
            "/" to listOf("\\"),
            "€" to listOf("$", "£", "¥", "₩", "₽", "¢", "₹"),
            "$" to listOf("€", "£", "¥", "₩", "₽", "¢", "₹"),
            "&" to listOf("§"),
            "\"" to listOf("„", "“", "”", "«", "»"),
            "'" to listOf("‘", "’", "‚", "`"),
            "." to listOf("…"),
            "?" to listOf("¿"),
            "!" to listOf("¡"),
            "%" to listOf("‰"),
            "=" to listOf("≠", "≈"),
        )

        /** The most common web address endings, starting with the language's own country. */
        fun urlEndings(language: KeyboardLanguage): List<String> = when (language) {
            KeyboardLanguage.DUTCH -> listOf(".nl", ".com", ".be", ".eu", ".org", ".net")
            KeyboardLanguage.GERMAN -> listOf(".de", ".com", ".at", ".ch", ".eu", ".org")
            KeyboardLanguage.ENGLISH -> listOf(".com", ".org", ".net", ".co.uk", ".io", ".edu")
        }
    }
}

/** The word directly before the cursor: "Ik ben thu" → "thu". Empty right after a space. */
fun currentWord(before: CharSequence): String {
    var start = before.length
    while (start > 0) {
        val c = before[start - 1]
        if (c.isLetterOrDigit()) {
            start--
        } else if ((c == '\'' || c == '’' || c == '-') && start < before.length && start >= 2 && before[start - 2].isLetterOrDigit()) {
            start--
        } else {
            break
        }
    }
    return before.substring(start)
}
