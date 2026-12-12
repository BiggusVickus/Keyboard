package com.victorpiaskowski.taalhulp.ime

import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection

/** What "Is this correct?", "Improve" and the translator work on. */
sealed interface ReviewTarget {
    val text: String

    data class Selection(override val text: String) : ReviewTarget
    data class WholeText(override val text: String) : ReviewTarget
}

/**
 * Reading and replacing the text field. Unlike iOS, Android lets a keyboard ask the app for the
 * whole text and the selection directly, so this works in WhatsApp and mail apps in one go.
 */
object FieldText {
    /** Longest text it reads, to keep the AI request and the editing reasonable. */
    private const val MAX = 20_000

    /** The selection if there is one, otherwise the whole field. Null when there are no words. */
    fun read(connection: InputConnection): ReviewTarget? {
        val selected = connection.getSelectedText(0)?.toString()
        if (!selected.isNullOrEmpty() && selected.any { it.isLetter() }) return ReviewTarget.Selection(selected)
        val whole = whole(connection) ?: return null
        return if (whole.any { it.isLetter() }) ReviewTarget.WholeText(whole) else null
    }

    /**
     * The whole text: what the app reports as its full text, or the text before and after the
     * cursor, whichever is longer (apps may cut either one short).
     */
    fun whole(connection: InputConnection): String? {
        val extracted = connection.getExtractedText(ExtractedTextRequest().apply {
            hintMaxChars = MAX
            hintMaxLines = 10_000
        }, 0)
        val fromExtracted = extracted?.text?.toString()?.takeIf { extracted.startOffset == 0 }
        val before = connection.getTextBeforeCursor(MAX, 0)?.toString()
        val fromAround = before?.let { it + (connection.getTextAfterCursor(MAX, 0)?.toString() ?: "") }
        return listOfNotNull(fromExtracted, fromAround).maxByOrNull { it.length }
    }

    /** Replaces what was read, if it is still the same. False (nothing changed) otherwise. */
    fun replace(connection: InputConnection, target: ReviewTarget, replacement: String): Boolean = when (target) {
        is ReviewTarget.Selection -> {
            if (connection.getSelectedText(0)?.toString() == target.text) {
                connection.commitText(replacement, 1)
                true
            } else false
        }
        is ReviewTarget.WholeText -> {
            if (whole(connection) == target.text) {
                connection.beginBatchEdit()
                connection.setSelection(0, target.text.length)
                connection.commitText(replacement, 1)
                connection.endBatchEdit()
                true
            } else false
        }
    }
}
