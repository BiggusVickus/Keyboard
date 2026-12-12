package com.victorpiaskowski.taalhulp.ime

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import com.victorpiaskowski.taalhulp.core.Key
import com.victorpiaskowski.taalhulp.core.KeyKind
import com.victorpiaskowski.taalhulp.core.KeyboardLayout
import com.victorpiaskowski.taalhulp.core.KeyboardPage
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

enum class ShiftState { OFF, ONCE, CAPS }

/**
 * Draws the keys and turns raw touches into key presses. Every touch goes to the nearest key (so
 * taps between keys still count), feedback plays on touch down, and a new finger landing types
 * the previous key at once for fast, rolling typing.
 */
class KeyboardView(context: Context, private val ui: Ui, private val listener: Listener) : View(context) {

    interface Listener {
        /** Finger down on a key: sound and haptics. */
        fun onKeyDown(key: Key)
        /** A key press (characters, space, return, shift, page and language keys). */
        fun onKey(key: Key)
        /** Delete, once per call (repeats while held). */
        fun onDelete()
        fun onAlternate(text: String)
        fun onLanguageLongPress()
        fun onTrackpadStart()
        /** Move the cursor: [dx] characters right (negative: left), [dy] lines down. */
        fun onTrackpadMove(dx: Int, dy: Int)
        fun onTrackpadEnd()
    }

    private class KeyFrame(val key: Key, val rect: RectF)

    private enum class Mode { KEY, DELETE, POPUP, TRACKPAD, COMMITTED }

    private class Popup(val keyId: String, val options: List<String>, val cells: List<RectF>, val frame: RectF, var selected: Int)

    private class Touch(var frame: KeyFrame, var mode: Mode, var lastX: Float, var lastY: Float) {
        var longPress: Runnable? = null
        var popup: Popup? = null
        var accumulatedX = 0f
        var accumulatedY = 0f
    }

    // What to draw; set by the keyboard service.
    private var layout: KeyboardLayout = KeyboardLayout(emptyList())
    private var shift = ShiftState.OFF
    private var returnLabel = "⏎"
    private var spaceLabel = ""
    private var languageLabel = ""
    private var frames: List<KeyFrame> = emptyList()

    private val touches = mutableMapOf<Int, Touch>()
    private val handler = Handler(Looper.getMainLooper())
    private var deleteRepeat: Runnable? = null
    private var edgeScroll: Runnable? = null
    private var edgeVelocity = 0
    private val colors get() = ui.colors

    private val keyHeight = ui.dp(46).toFloat()
    private val rowGap = ui.dp(10).toFloat()
    private val keyGap = ui.dp(6).toFloat()
    private val sidePadding = ui.dp(3).toFloat()
    private val topPadding = ui.dp(6).toFloat()
    private val bottomPadding = ui.dp(4).toFloat()
    private val radius = ui.dp(6).toFloat()

    private val keyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x33000000 }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val tmp = RectF()

    fun update(layout: KeyboardLayout, shift: ShiftState, returnLabel: String, spaceLabel: String, languageLabel: String) {
        val layoutChanged = layout !== this.layout
        this.layout = layout
        this.shift = shift
        this.returnLabel = returnLabel
        this.spaceLabel = spaceLabel
        this.languageLabel = languageLabel
        if (layoutChanged) {
            reset()
            computeFrames()
            requestLayout()
        }
        invalidate()
    }

    /** The layout changed or the keyboard closed under the finger: forget all touches. */
    fun reset() {
        touches.values.forEach { it.longPress?.let(handler::removeCallbacks) }
        touches.clear()
        stopDeleteRepeat()
        stopEdgeScroll()
        invalidate()
    }

    val isTrackpadActive: Boolean get() = touches.values.any { it.mode == Mode.TRACKPAD }

    // MARK: Layout

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val rows = max(layout.rows.size, 4)
        val height = topPadding + rows * keyHeight + (rows - 1) * rowGap + bottomPadding
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), height.toInt())
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        computeFrames()
    }

    private fun computeFrames() {
        if (width == 0) return
        val available = width - 2 * sidePadding
        frames = layout.rows.flatMapIndexed { rowIndex, row ->
            val units = row.sumOf { it.width.toDouble() }.toFloat()
            // Ten letter keys fill the width; shorter rows (a–l) are centred, longer ones squeezed.
            val unit = available / max(10f, units)
            var x = sidePadding + (available - unit * units) / 2
            val top = topPadding + rowIndex * (keyHeight + rowGap)
            row.map { key ->
                val w = key.width * unit
                KeyFrame(key, RectF(x + keyGap / 2, top, x + w - keyGap / 2, top + keyHeight)).also { x += w }
            }
        }
    }

    /** The key a point belongs to: the one it's in, else the closest (taps in the gaps still count). */
    private fun frameAt(x: Float, y: Float): KeyFrame? = frames.minByOrNull { frame ->
        val r = frame.rect
        val dx = max(max(r.left - x, 0f), x - r.right)
        val dy = max(max(r.top - y, 0f), y - r.bottom)
        hypot(dx, dy)
    }

    // MARK: Drawing

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(colors.background)
        val pressed = touches.values.filter { it.mode != Mode.COMMITTED || it.frame.key.kind == KeyKind.Shift }.map { it.frame.key.id }.toSet()
        val trackpad = isTrackpadActive
        for (frame in frames) {
            val key = frame.key
            val special = key.character == null && key.kind != KeyKind.Space
            keyPaint.color = when {
                key.id in pressed && !trackpad -> colors.pressedKey
                key.kind == KeyKind.Shift && shift != ShiftState.OFF -> colors.key
                special -> colors.specialKey
                else -> colors.key
            }
            tmp.set(frame.rect)
            tmp.offset(0f, ui.dp(1).toFloat())
            canvas.drawRoundRect(tmp, radius, radius, shadowPaint)
            canvas.drawRoundRect(frame.rect, radius, radius, keyPaint)
            if (!trackpad) drawLabel(canvas, frame)
        }
        if (trackpad) {
            labelPaint.color = colors.secondaryText
            labelPaint.textSize = ui.dp(14).toFloat()
            canvas.drawText("Move to place the cursor", width / 2f, height / 2f, labelPaint)
        }
        touches.values.firstNotNullOfOrNull { it.popup }?.let { drawPopup(canvas, it) }
    }

    private fun label(key: Key): String = when (val kind = key.kind) {
        is KeyKind.Character -> if (shift != ShiftState.OFF && layoutIsLetters()) kind.text.uppercase() else kind.text
        KeyKind.Shift -> when (shift) { ShiftState.OFF -> "⇧"; ShiftState.ONCE -> "⬆"; ShiftState.CAPS -> "⇪" }
        KeyKind.Delete -> "⌫"
        KeyKind.Space -> spaceLabel
        KeyKind.Return -> returnLabel
        KeyKind.LanguageSwitch -> languageLabel
        is KeyKind.Page -> when (kind.page) {
            KeyboardPage.LETTERS -> "ABC"
            KeyboardPage.NUMBERS -> "123"
            KeyboardPage.SYMBOLS -> "#+="
        }
    }

    private fun layoutIsLetters(): Boolean = layout.rows.firstOrNull()?.firstOrNull()?.character == "q"

    private fun drawLabel(canvas: Canvas, frame: KeyFrame) {
        val key = frame.key
        val text = label(key)
        labelPaint.color = if (key.kind == KeyKind.Space) colors.secondaryText else colors.text
        labelPaint.textSize = ui.dp(when {
            key.character != null && text.length <= 2 -> 23
            key.kind == KeyKind.Space -> 14
            key.kind == KeyKind.Shift || key.kind == KeyKind.Delete -> 22
            else -> 16
        }).toFloat()
        val r = frame.rect
        val y = r.centerY() - (labelPaint.descent() + labelPaint.ascent()) / 2
        canvas.drawText(text, r.centerX(), y, labelPaint)
        // A small dot hints that a long press offers more (accents, web endings).
        if (key.alternates.isNotEmpty() && key.character == ".") {
            labelPaint.textSize = ui.dp(9).toFloat()
            labelPaint.color = colors.secondaryText
            canvas.drawText("…", r.right - ui.dp(8), r.top + ui.dp(11), labelPaint)
        }
    }

    private fun drawPopup(canvas: Canvas, popup: Popup) {
        tmp.set(popup.frame)
        tmp.offset(0f, ui.dp(2).toFloat())
        canvas.drawRoundRect(tmp, radius * 1.5f, radius * 1.5f, shadowPaint)
        keyPaint.color = colors.popup
        canvas.drawRoundRect(popup.frame, radius * 1.5f, radius * 1.5f, keyPaint)
        labelPaint.textSize = ui.dp(22).toFloat()
        popup.options.forEachIndexed { index, option ->
            val cell = popup.cells[index]
            if (index == popup.selected) {
                keyPaint.color = colors.accent
                canvas.drawRoundRect(cell, radius, radius, keyPaint)
            }
            labelPaint.color = if (index == popup.selected) colors.onAccent else colors.text
            val y = cell.centerY() - (labelPaint.descent() + labelPaint.ascent()) / 2
            val shown = if (shift != ShiftState.OFF && !option.startsWith(".")) option.uppercase() else option
            canvas.drawText(shown, cell.centerX(), y, labelPaint)
        }
    }

    // MARK: Touches

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = event.actionIndex
                down(event.getPointerId(i), event.getX(i), event.getY(i))
            }
            MotionEvent.ACTION_MOVE -> for (i in 0 until event.pointerCount) {
                move(event.getPointerId(i), event.getX(i), event.getY(i))
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> up(event.getPointerId(event.actionIndex), cancelled = false)
            MotionEvent.ACTION_CANCEL -> touches.keys.toList().forEach { up(it, cancelled = true) }
        }
        return true
    }

    private fun down(id: Int, x: Float, y: Float) {
        val frame = frameAt(x, y) ?: return
        commitPendingKeys()
        val key = frame.key
        listener.onKeyDown(key)
        val touch = Touch(frame, Mode.KEY, x, y)
        when (key.kind) {
            KeyKind.Delete -> {
                touch.mode = Mode.DELETE
                listener.onDelete()
                startDeleteRepeat()
            }
            KeyKind.Shift -> {
                // Shift reacts on touch down, so a quick shift + letter never comes out lowercase.
                listener.onKey(key)
                touch.mode = Mode.COMMITTED
            }
            else -> touch.longPress = scheduleLongPress(id, key)
        }
        touches[id] = touch
        invalidate()
    }

    private fun move(id: Int, x: Float, y: Float) {
        val touch = touches[id] ?: return
        when (touch.mode) {
            Mode.POPUP -> touch.popup?.let { popup ->
                val selected = optionAt(x, popup.cells)
                if (selected != popup.selected) {
                    popup.selected = selected
                    invalidate()
                }
            }
            Mode.TRACKPAD -> moveTrackpad(touch, x, y)
            Mode.KEY -> {
                // Sliding onto another key before lifting types that key instead. The space bar is left
                // alone so a slightly sliding thumb doesn't jump keys.
                if (touch.frame.key.kind != KeyKind.Space) {
                    val frame = frameAt(x, y)
                    if (frame != null && frame.key.id != touch.frame.key.id) {
                        touch.longPress?.let(handler::removeCallbacks)
                        touch.frame = frame
                        touch.longPress = scheduleLongPress(id, frame.key)
                        invalidate()
                    }
                }
            }
            Mode.DELETE, Mode.COMMITTED -> {}
        }
        touch.lastX = x
        touch.lastY = y
    }

    private fun up(id: Int, cancelled: Boolean) {
        val touch = touches.remove(id) ?: return
        touch.longPress?.let(handler::removeCallbacks)
        when (touch.mode) {
            Mode.KEY -> if (!cancelled) listener.onKey(touch.frame.key)
            Mode.DELETE -> stopDeleteRepeat()
            Mode.POPUP -> touch.popup?.let { popup ->
                if (!cancelled) listener.onAlternate(popup.options[popup.selected])
            }
            Mode.TRACKPAD -> {
                stopEdgeScroll()
                listener.onTrackpadEnd()
            }
            Mode.COMMITTED -> {}
        }
        invalidate()
    }

    /** When a new finger lands, keys still held by other fingers are typed right away. */
    private fun commitPendingKeys() {
        for (touch in touches.values) {
            val key = touch.frame.key
            if (touch.mode == Mode.KEY && (key.character != null || key.kind == KeyKind.Space)) {
                touch.longPress?.let(handler::removeCallbacks)
                touch.mode = Mode.COMMITTED
                listener.onKey(key)
            }
        }
    }

    private fun scheduleLongPress(id: Int, key: Key): Runnable? {
        val wanted = key.alternates.isNotEmpty() || key.kind == KeyKind.Space || key.kind == KeyKind.LanguageSwitch
        if (!wanted) return null
        val runnable = Runnable {
            val touch = touches[id] ?: return@Runnable
            if (touch.mode != Mode.KEY || touch.frame.key.id != key.id) return@Runnable
            when (key.kind) {
                KeyKind.Space -> {
                    touch.mode = Mode.TRACKPAD
                    listener.onTrackpadStart()
                }
                KeyKind.LanguageSwitch -> {
                    touch.mode = Mode.COMMITTED
                    listener.onLanguageLongPress()
                }
                else -> {
                    touch.mode = Mode.POPUP
                    touch.popup = makePopup(touch.frame)
                }
            }
            invalidate()
        }
        handler.postDelayed(runnable, if (key.kind == KeyKind.Space) 400 else 350)
        return runnable
    }

    // MARK: Long-press popup

    private fun makePopup(frame: KeyFrame): Popup {
        val key = frame.key
        val opensLeft = frame.rect.centerX() > width / 2f
        // Closest to the finger first: on the right half the popup grows to the left.
        val options = if (opensLeft) key.alternates.reversed() else key.alternates
        val padding = ui.dp(4).toFloat()
        labelPaint.textSize = ui.dp(22).toFloat()
        val widths = options.map { max(frame.rect.width(), labelPaint.measureText(it) + ui.dp(16)) }
        val total = widths.sum() + 2 * padding
        var left = if (opensLeft) frame.rect.right - total else frame.rect.left
        left = min(max(left, 0f), max(0f, width - total))
        val height = keyHeight + 2 * padding
        // Above the key; on the top row it covers the row itself (there is no room above the keyboard).
        val top = max(0f, frame.rect.top - height - ui.dp(4))
        var x = left + padding
        val cells = widths.map { w -> RectF(x, top + padding, x + w, top + padding + keyHeight).also { x += w } }
        return Popup(key.id, options, cells, RectF(left, top, left + total, top + height), if (opensLeft) options.lastIndex else 0)
    }

    private fun optionAt(x: Float, cells: List<RectF>): Int {
        if (x < cells.first().left) return 0
        if (x >= cells.last().right) return cells.lastIndex
        return cells.indexOfFirst { x >= it.left && x < it.right }.coerceAtLeast(0)
    }

    // MARK: Delete repeat

    private fun startDeleteRepeat() {
        stopDeleteRepeat()
        var repeats = 0
        val runnable = object : Runnable {
            override fun run() {
                listener.onDelete()
                repeats++
                // Speeds up the longer it is held.
                handler.postDelayed(this, if (repeats > 15) 35L else 70L)
            }
        }
        deleteRepeat = runnable
        handler.postDelayed(runnable, 450)
    }

    private fun stopDeleteRepeat() {
        deleteRepeat?.let(handler::removeCallbacks)
        deleteRepeat = null
    }

    // MARK: Trackpad

    private val charStep = ui.dp(9).toFloat()
    private val lineStep = ui.dp(26).toFloat()
    private val edgeZone = ui.dp(28).toFloat()

    private fun moveTrackpad(touch: Touch, x: Float, y: Float) {
        touch.accumulatedX += x - touch.lastX
        touch.accumulatedY += y - touch.lastY
        val dx = (touch.accumulatedX / charStep).toInt()
        val dy = (touch.accumulatedY / lineStep).toInt()
        touch.accumulatedX -= dx * charStep
        touch.accumulatedY -= dy * lineStep
        if (dx != 0 || dy != 0) listener.onTrackpadMove(dx, dy)

        // Resting at the screen edge keeps the cursor moving that way, faster closer to the edge.
        val depth = when {
            x < edgeZone -> -(1 - max(x, 0f) / edgeZone)
            x > width - edgeZone -> 1 - max(width - x, 0f) / edgeZone
            else -> 0f
        }
        edgeVelocity = if (depth == 0f) 0 else (if (depth < 0) -1 else 1) * (1 + (abs(depth) * 3).toInt())
        if (edgeVelocity != 0) startEdgeScroll() else stopEdgeScroll()
    }

    private fun startEdgeScroll() {
        if (edgeScroll != null) return
        val runnable = object : Runnable {
            override fun run() {
                if (edgeVelocity == 0 || !isTrackpadActive) {
                    edgeScroll = null
                    return
                }
                listener.onTrackpadMove(edgeVelocity, 0)
                handler.postDelayed(this, 60)
            }
        }
        edgeScroll = runnable
        handler.postDelayed(runnable, 150)
    }

    private fun stopEdgeScroll() {
        edgeScroll?.let(handler::removeCallbacks)
        edgeScroll = null
        edgeVelocity = 0
    }
}
