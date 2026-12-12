package com.victorpiaskowski.taalhulp.ime

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

/** Keyboard colors, light and dark (follows the phone's dark mode). */
class KeyboardColors(dark: Boolean) {
    val background = if (dark) 0xFF1C1C1E.toInt() else 0xFFD3D6DC.toInt()
    val key = if (dark) 0xFF47474B.toInt() else Color.WHITE
    val specialKey = if (dark) 0xFF2E2E31.toInt() else 0xFFABB0BA.toInt()
    val pressedKey = if (dark) 0xFF66666B.toInt() else 0xFFBCC0C8.toInt()
    val text = if (dark) 0xFFF2F2F2.toInt() else 0xFF111111.toInt()
    val secondaryText = if (dark) 0xFFA0A4AB.toInt() else 0xFF5B6270.toInt()
    val card = if (dark) 0xFF2C2C2E.toInt() else 0xFFF4F5F7.toInt()
    val accent = if (dark) 0xFF4C8DFF.toInt() else 0xFF1F5FBF.toInt()
    val onAccent = Color.WHITE
    val error = 0xFFE5484D.toInt()
    val tip = 0xFF3B82F6.toInt()
    val warning = if (dark) 0xFFFFB35C.toInt() else 0xFFB25E00.toInt()
    val correct = 0xFF2E9E5B.toInt()
    val popup = if (dark) 0xFF5A5A5F.toInt() else Color.WHITE
}

/** Small helpers to build the panels above the keys in code. */
class Ui(val context: Context, dark: Boolean) {
    val colors = KeyboardColors(dark)
    private val density = context.resources.displayMetrics.density

    fun dp(value: Number): Int = (value.toFloat() * density).roundToInt()

    fun rounded(color: Int, radiusDp: Number = 8): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
    }

    fun text(value: CharSequence, sizeSp: Float = 14f, color: Int = colors.text, bold: Boolean = false,
             maxLines: Int = Int.MAX_VALUE): TextView = TextView(context).apply {
        text = value
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        if (maxLines != Int.MAX_VALUE) {
            this.maxLines = maxLines
            ellipsize = TextUtils.TruncateAt.END
        }
    }

    fun strikethrough(view: TextView): TextView = view.apply { paintFlags = paintFlags or Paint.STRIKE_THRU_TEXT_FLAG }

    fun button(label: String, prominent: Boolean = false, onClick: () -> Unit): TextView = text(
        label, 14f, if (prominent) colors.onAccent else colors.text, bold = prominent, maxLines = 1,
    ).apply {
        background = rounded(if (prominent) colors.accent else colors.key, 16)
        setPadding(dp(14), dp(7), dp(14), dp(7))
        gravity = Gravity.CENTER
        isClickable = true
        setOnClickListener { onClick() }
    }

    /** A grammar chip: a colored dot, the words, and the fix. */
    fun chip(label: String, dotColor: Int, onClick: () -> Unit): TextView = text("● $label", 14f, maxLines = 1).apply {
        val spannable = android.text.SpannableString(text)
        spannable.setSpan(android.text.style.ForegroundColorSpan(dotColor), 0, 1, 0)
        text = spannable
        background = rounded(colors.key, 16)
        setPadding(dp(12), dp(6), dp(12), dp(6))
        isClickable = true
        setOnClickListener { onClick() }
    }

    fun row(spacingDp: Int = 8, vararg views: View): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        views.forEachIndexed { index, view ->
            addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (index > 0) marginStart = dp(spacingDp)
            })
        }
    }

    fun column(spacingDp: Int = 6, views: List<View>): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        views.forEachIndexed { index, view ->
            addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (index > 0) topMargin = dp(spacingDp)
            })
        }
    }

    /** Takes the remaining width in a row. */
    fun spacer(): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
    }

    fun horizontalScroll(content: View): HorizontalScrollView = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        addView(content)
    }

    /** A card with a header row, scrollable content (at most [maxHeightDp] tall) and an action row. */
    fun panel(header: View, content: List<View>, actions: View?, maxHeightDp: Int = 230): View {
        val body = MaxHeightScrollView(context, dp(maxHeightDp)).apply { addView(column(8, content)) }
        val parts = mutableListOf(header, body)
        actions?.let { parts += it }
        return column(8, parts).apply {
            background = rounded(colors.card, 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = ViewGroup.MarginLayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    fun boxed(view: TextView): TextView = view.apply {
        background = rounded(colors.key, 6)
        setPadding(dp(8), dp(8), dp(8), dp(8))
    }
}

/** A ScrollView that grows with its content up to a maximum height. */
class MaxHeightScrollView(context: Context, private val maxHeightPx: Int) : ScrollView(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST))
    }
}
