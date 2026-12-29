package uk.co.dbak91.dabboard.ime.view

import uk.co.dbak91.dabboard.storage.BoardSize
import uk.co.dbak91.dabboard.storage.HoldSymbolStyle
import uk.co.dbak91.dabboard.storage.SpaceBarLayout
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import android.os.Looper
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import uk.co.dbak91.dabboard.engine.learning.ControlKeyLearner
import uk.co.dbak91.dabboard.engine.model.HandMode
import uk.co.dbak91.dabboard.engine.model.KeyboardLayoutGeometry
import uk.co.dbak91.dabboard.engine.model.Orientation
import uk.co.dbak91.dabboard.engine.model.PostureProfile
import uk.co.dbak91.dabboard.engine.model.TapEvent
import uk.co.dbak91.dabboard.engine.spatial.KeyGaussianPosterior
import uk.co.dbak91.dabboard.engine.spatial.ControlKey
import uk.co.dbak91.dabboard.engine.spatial.ControlSpec
import uk.co.dbak91.dabboard.engine.spatial.PersonalSpatialCalibrator
import uk.co.dbak91.dabboard.engine.spatial.point

/**
 * Hardware-Accelerated Native Canvas Keyboard Renderer & Raw Touch Telemetry Collector.
 *
 * Supports:
 * - UK QWERTY (with dedicated `-` and `'` compound/contraction keys, top-row number hints, `£` alternates)
 * - Symbols Page 1 (`?123`), Symbols Page 2 (`=\<`), Dedicated Number Pad (`1234`)
 * - Offline Emoji Picker & Ephemeral Clipboard Panel
 * - Customisable Height (80%..130%), Width (78%..100%), One-Handed Left/Right docking
 * - Live translucent 1.5-sigma learned spatial covariance ellipse overlay!
 */
open class DabKeyboardView(
    context: Context,
    private val spatialCalibrator: PersonalSpatialCalibrator
) : View(context) {

    enum class PageMode { LETTERS, SYMBOLS_1, SYMBOLS_2, NUMPAD, EMOJI, CLIPBOARD }
    enum class ShiftState { LOWER, SHIFTED, CAPS_LOCK }

    interface KeyActionListener {
        fun onLetterOrWordTap(tap: TapEvent)
        fun onLiteralSymbol(text: String)
        fun onSpacePressed()
        fun onBackspacePressed()
        fun onEnterPressed()
        fun onHandModeChanged(newMode: HandMode)
        fun onClearClipboardRequested()
        fun onSpaceLongPressed() {}
        /** A letter is under the finger and will most likely be typed when it lifts. */
        fun onLetterPreview(tap: TapEvent) {}
    }

    var actionListener: KeyActionListener? = null

    var pageMode: PageMode = PageMode.LETTERS
        set(value) {
            field = value
            rebuildVisualKeys()
            invalidate()
        }

    var shiftState: ShiftState = ShiftState.LOWER
        set(value) {
            field = value
            if (value != ShiftState.SHIFTED) shiftTouch = null
            invalidate()
        }

    var darkTheme: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    var heightScalePercent: Int = 100
        set(value) {
            field = value.coerceIn(BoardSize.HEIGHT)
            requestLayout()
        }

    var widthScalePercent: Int = 100
        set(value) {
            field = value.coerceIn(BoardSize.WIDTH)
            rebuildVisualKeys()
            invalidate()
        }

    private var keySizePercent = 100
    private var labelSizePercent = 100
    private var bottomGapDp = 0
    private var boardPositionPercent = 50
    var spaceBar: SpaceBarLayout = SpaceBarLayout.LONG
        private set

    fun applyBoardSize(size: BoardSize) {
        spaceBar = size.spaceBar
        heightScalePercent = size.height
        keySizePercent = size.key
        labelSizePercent = size.label
        bottomGapDp = size.bottomGap
        boardPositionPercent = size.position
        widthScalePercent = size.width
        requestLayout()
    }

    var handMode: HandMode = HandMode.TWO_THUMB
        set(value) {
            field = value
            rebuildVisualKeys()
            invalidate()
        }

    var hapticEnabled: Boolean = true
    var highContrast: Boolean = false
    var largeLabels: Boolean = false
    var debounceTaps: Boolean = false
    var slowLongPress: Boolean = false
    var keyRepeat: Boolean = true
    var typeOnPress: Boolean = false
    var directSpatialKeys: Boolean = true
    var holdSymbols: HoldSymbolStyle = HoldSymbolStyle.SUBTLE
    /** Guided training records every letter press, even a slow one. Appearance is unchanged. */
    var guidedCapture: Boolean = false
    /** Learns the control keys during everyday typing. The training screens leave this empty. */
    var controlLearner: ControlKeyLearner? = null
    private var controlSpecs: List<ControlSpec> = emptyList()
    private var shiftTouch: TapEvent? = null
    private var symbolsUsed = true
    /** The Shift press the user made just before the letter being delivered. */
    var manualShift: TapEvent? = null
        private set
    /** Lets the sweet-spot map show another posture than the current screen orientation. */
    var postureOverride: PostureProfile? = null
        set(value) {
            field = value
            if (value != null && handMode != value.handMode) handMode = value.handMode
            requestLayout()
            rebuildVisualKeys()
            invalidate()
        }
    var showSpatialOverlay: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var enterActionLabel: String = "↵"
    var clipboardItemsProvider: (() -> List<String>) = { emptyList() }

    lateinit var currentGeometry: KeyboardLayoutGeometry
        private set

    private data class VisualButton(
        val id: String,
        val primaryLabel: String,
        val hintLabel: String = "",
        val rect: RectF,
        val isFunctional: Boolean = false,
        val isAccentEnter: Boolean = false,
        val letterChar: Char? = null,
        val alternates: List<String> = emptyList()
    ) {
        val lower = primaryLabel.lowercase()
        val upper = primaryLabel.uppercase()
        var fitSize = 0f
        var fitUpper = false
    }

    private val buttons = ArrayList<VisualButton>(44)
    private var pressedButton: VisualButton? = null
    private var activeAlternatesButton: VisualButton? = null
    private var selectedAlternateIndex: Int = 0
    private var slidingAlternates = false
    private var lastShiftTapMs: Long = 0L

    private val handler = Handler(Looper.getMainLooper())
    private var longPressTriggered = false
    private var backspaceRepeating = false

    private val longPressRunnable = Runnable {
        val btn = pressedButton ?: return@Runnable
        if (guidedCapture || committedOnPress) return@Runnable
        if (btn.alternates.isNotEmpty()) {
            longPressTriggered = true
            slidingAlternates = false
            activeAlternatesButton = btn
            selectedAlternateIndex = 0
            fireHaptic()
            invalidate()
        } else if (btn.id == "SPACE") {
            longPressTriggered = true
            fireHaptic()
            actionListener?.onSpaceLongPressed()
        } else if (btn.id == "BACKSPACE" && keyRepeat) {
            controlLearner?.interrupt()
            backspaceRepeating = true
            scheduleBackspaceRepeat()
        }
    }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val keyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.RIGHT
    }
    private val overlayStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dpF(1.6f)
    }
    private val overlayFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val popupPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tempRect = RectF()
    private val ellipsePath = android.graphics.Path()
    private val ellipseMatrix = android.graphics.Matrix()

    fun applySettings(s: uk.co.dbak91.dabboard.storage.UserKeyboardSettings) {
        darkTheme = s.darkTheme
        applyBoardSize(BoardSize.of(s))
        handMode = s.handMode
        hapticEnabled = s.hapticFeedback
        showSpatialOverlay = s.showSpatialOverlayOnKeys
        highContrast = s.highContrast
        largeLabels = s.largeLabels
        debounceTaps = s.debounceTaps
        slowLongPress = s.slowLongPress
        keyRepeat = s.keyRepeat
        typeOnPress = s.typeOnPress
        directSpatialKeys = s.directSpatialKeys
        holdSymbols = s.holdSymbols
        rebuildVisualKeys()
        invalidate()
    }

    init {
        isClickable = true
        isFocusable = false
        currentGeometry = KeyboardLayoutGeometry.buildStandardUkQwerty()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(dp(320))
        val isLandscape = orientation() == Orientation.LANDSCAPE
        val baseDp = if (isLandscape) 186 else 244
        val cap = (resources.displayMetrics.heightPixels * 0.55f).toInt()
        val scaledH = (dp(baseDp) * (heightScalePercent / 100f)).toInt().coerceAtMost(maxOf(cap, dp(150)))
        setMeasuredDimension(w, scaledH + dp(bottomGapDp))
    }

    private fun orientation() = postureOverride?.orientation ?: if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
        Orientation.LANDSCAPE
    } else {
        Orientation.PORTRAIT
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildVisualKeys()
    }

    fun rebuildVisualKeys() {
        val w = width.takeIf { it > 0 }?.toFloat() ?: resources.displayMetrics.widthPixels.toFloat()
        val h = height.takeIf { it > 0 }?.let { (it - dp(bottomGapDp)).toFloat() } ?: dpF(244f)
        val posture = PostureProfile(orientation(), handMode)
        currentGeometry = KeyboardLayoutGeometry.buildStandardUkQwerty(
            totalWidthPx = w,
            keyboardBodyHeightPx = h,
            posture = posture,
            widthScale = widthScalePercent / 100f,
            keySize = keySizePercent / 100f,
            horizontalBias = boardPositionPercent / 100f,
            includePunctuationKeys = spaceBar.hasPunctuationKeys
        )

        buttons.clear()
        controlSpecs = emptyList()
        resolvedX = Float.NaN
        val left = currentGeometry.activeViewportLeftPx
        val activeW = currentGeometry.activeViewportWidthPx
        val rowH = h / 4f
        val fill = keySizePercent / 100f
        val padX = if (keySizePercent == 100) dpF(2.5f) else currentGeometry.keyPitchW * (1f - minOf(0.99f, 0.92f * fill)) * 0.5f
        val padY = if (keySizePercent == 100) dpF(4f) else rowH * (1f - minOf(0.98f, 0.88f * fill)) * 0.5f

        // Add one-handed gutter dock/expand button when in one-handed mode
        if (handMode == HandMode.ONE_HAND_LEFT && w - activeW > dpF(36f)) {
            val gutterCenter = activeW + (w - activeW) * 0.5f
            buttons.add(
                VisualButton(
                    id = "EXPAND_FULL",
                    primaryLabel = "⤢",
                    rect = RectF(gutterCenter - dpF(20f), h * 0.25f, gutterCenter + dpF(20f), h * 0.48f),
                    isFunctional = true
                )
            )
            buttons.add(
                VisualButton(
                    id = "DOCK_RIGHT",
                    primaryLabel = "▶",
                    rect = RectF(gutterCenter - dpF(20f), h * 0.54f, gutterCenter + dpF(20f), h * 0.77f),
                    isFunctional = true
                )
            )
        } else if (handMode == HandMode.ONE_HAND_RIGHT && left > dpF(36f)) {
            val gutterCenter = left * 0.5f
            buttons.add(
                VisualButton(
                    id = "EXPAND_FULL",
                    primaryLabel = "⤢",
                    rect = RectF(gutterCenter - dpF(20f), h * 0.25f, gutterCenter + dpF(20f), h * 0.48f),
                    isFunctional = true
                )
            )
            buttons.add(
                VisualButton(
                    id = "DOCK_LEFT",
                    primaryLabel = "◀",
                    rect = RectF(gutterCenter - dpF(20f), h * 0.54f, gutterCenter + dpF(20f), h * 0.77f),
                    isFunctional = true
                )
            )
        }

        when (pageMode) {
            PageMode.LETTERS -> buildLettersButtons(left, activeW, rowH, padX, padY)
            PageMode.SYMBOLS_1 -> buildSymbolsButtons(left, activeW, rowH, padX, padY, page2 = false)
            PageMode.SYMBOLS_2 -> buildSymbolsButtons(left, activeW, rowH, padX, padY, page2 = true)
            PageMode.NUMPAD -> buildNumpadButtons(left, activeW, rowH, padX, padY)
            PageMode.EMOJI -> buildEmojiButtons(left, activeW, rowH, padX, padY)
            PageMode.CLIPBOARD -> buildClipboardButtons(left, activeW, rowH, padX, padY)
        }
    }

    private fun buildLettersButtons(left: Float, activeW: Float, rowH: Float, padX: Float, padY: Float) {
        val pitchW = currentGeometry.keyPitchW
        // Letter keys + '-' and '\'' directly from currentGeometry so drawing and spatial math match to the exact subpixel!
        for (ks in currentGeometry.keys) {
            val rect = RectF(
                ks.cx - ks.width * 0.5f,
                ks.cy - ks.height * 0.5f,
                ks.cx + ks.width * 0.5f,
                ks.cy + ks.height * 0.5f
            )
            buttons.add(
                VisualButton(
                    id = "CHAR_${ks.char}",
                    primaryLabel = ks.label,
                    hintLabel = ks.alternates.firstOrNull().orEmpty(),
                    rect = rect,
                    isFunctional = false,
                    letterChar = ks.char,
                    alternates = ks.alternates
                )
            )
        }

        // Row 2 functional ends: Shift (left 1.5 pitchW) & Backspace (right 1.5 pitchW)
        val r2Top = 2f * rowH + padY
        val r2Bot = 3f * rowH - padY
        buttons.add(
            VisualButton(
                id = "SHIFT",
                primaryLabel = "⇧",
                rect = RectF(left + padX, r2Top, left + 1.48f * pitchW - padX, r2Bot),
                isFunctional = true
            )
        )
        buttons.add(
            VisualButton(
                id = "BACKSPACE",
                primaryLabel = "⌫",
                rect = RectF(left + 8.52f * pitchW + padX, r2Top, left + activeW - padX, r2Bot),
                isFunctional = true
            )
        )

        // Row 3: [?123] [- if short] [,] [Space] [.] [' if short] [Enter]
        val r3Top = 3f * rowH + padY
        val r3Bot = 4f * rowH - padY
        val edge = spaceBar.edge
        val punctStart = if (spaceBar.hasPunctuationKeys) edge + 1f else edge
        val spaceStart = punctStart + spaceBar.punct
        fun slot(from: Float, to: Float) = RectF(left + from * pitchW + padX, r3Top, left + to * pitchW - padX, r3Bot)
        val commaAlts = if (spaceBar.hasPunctuationKeys) listOf("£", ";", "!") else listOf("-", "£", ";", "!", "_")
        val dotAlts = if (spaceBar.hasPunctuationKeys) listOf("?", "!", "…", ":") else listOf("'", "?", "!", "…", ":", "\"")
        buttons.add(
            VisualButton(
                id = "MODE_SYM1",
                primaryLabel = "?123",
                rect = slot(0f, edge),
                isFunctional = true
            )
        )
        buttons.add(
            VisualButton(
                id = "SYM_COMMA",
                primaryLabel = ",",
                hintLabel = commaAlts.first(),
                rect = slot(punctStart, spaceStart),
                isFunctional = true,
                alternates = commaAlts
            )
        )
        buttons.add(
            VisualButton(
                id = "SPACE",
                primaryLabel = "English (UK)",
                rect = slot(spaceStart, 10f - spaceStart),
                isFunctional = false
            )
        )
        buttons.add(
            VisualButton(
                id = "SYM_DOT",
                primaryLabel = ".",
                hintLabel = dotAlts.first(),
                rect = slot(10f - spaceStart, 10f - punctStart),
                isFunctional = true,
                alternates = dotAlts
            )
        )
        buttons.add(
            VisualButton(
                id = "ENTER",
                primaryLabel = enterActionLabel,
                rect = RectF(left + (10f - edge) * pitchW + padX, r3Top, left + activeW - padX, r3Bot),
                isFunctional = true,
                isAccentEnter = true
            )
        )
        controlSpecs = buttons.mapNotNull { b ->
            controlKey(b.id)?.let {
                ControlSpec(it, b.rect.centerX(), b.rect.centerY(), b.rect.width() + 2 * padX, rowH)
            }
        }
    }

    private fun controlKey(id: String): ControlKey? = when (id) {
        "SHIFT" -> ControlKey.SHIFT
        "BACKSPACE" -> ControlKey.BACKSPACE
        "MODE_SYM1" -> ControlKey.SYMBOLS
        "SYM_COMMA" -> ControlKey.COMMA
        "SPACE" -> ControlKey.SPACE
        "SYM_DOT" -> ControlKey.DOT
        "ENTER" -> ControlKey.ENTER
        else -> null
    }

    private fun specFor(key: ControlKey) = controlSpecs.firstOrNull { it.key == key }

    private fun buildSymbolsButtons(left: Float, activeW: Float, rowH: Float, padX: Float, padY: Float, page2: Boolean) {
        val row0 = if (!page2) listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")
        else listOf("~", "`", "|", "•", "√", "π", "÷", "×", "¶", "∆")
        val row1 = if (!page2) listOf("@", "£", "$", "%", "&", "-", "+", "(", ")", "/")
        else listOf("€", "¥", "^", "°", "=", "{", "}", "\\", "©", "®")
        val row2 = if (!page2) listOf("*", "\"", "'", ":", ";", "!", "?")
        else listOf("[", "]", "<", ">", "_", "–", "—")

        val pitch = activeW / 10f
        row0.forEachIndexed { i, s ->
            buttons.add(VisualButton("LIT_$s", s, rect = RectF(left + i * pitch + padX, padY, left + (i + 1) * pitch - padX, rowH - padY)))
        }
        row1.forEachIndexed { i, s ->
            buttons.add(VisualButton("LIT_$s", s, rect = RectF(left + i * pitch + padX, rowH + padY, left + (i + 1) * pitch - padX, 2f * rowH - padY)))
        }
        val toggleId = if (!page2) "MODE_SYM2" else "MODE_SYM1"
        val toggleLbl = if (!page2) "=\\<" else "?123"
        buttons.add(VisualButton(toggleId, toggleLbl, rect = RectF(left + padX, 2f * rowH + padY, left + 1.5f * pitch - padX, 3f * rowH - padY), isFunctional = true))
        row2.forEachIndexed { i, s ->
            val x0 = left + (1.5f + i) * pitch
            buttons.add(VisualButton("LIT_$s", s, rect = RectF(x0 + padX, 2f * rowH + padY, x0 + pitch - padX, 3f * rowH - padY)))
        }
        buttons.add(VisualButton("BACKSPACE", "⌫", rect = RectF(left + 8.5f * pitch + padX, 2f * rowH + padY, left + activeW - padX, 3f * rowH - padY), isFunctional = true))

        // Row 3
        buttons.add(VisualButton("MODE_LETTERS", "ABC", rect = RectF(left + padX, 3f * rowH + padY, left + 1.6f * pitch - padX, 4f * rowH - padY), isFunctional = true))
        buttons.add(VisualButton("MODE_NUMPAD", "1234", rect = RectF(left + 1.6f * pitch + padX, 3f * rowH + padY, left + 2.8f * pitch - padX, 4f * rowH - padY), isFunctional = true))
        buttons.add(VisualButton("SPACE", "Space", rect = RectF(left + 2.8f * pitch + padX, 3f * rowH + padY, left + 7.2f * pitch - padX, 4f * rowH - padY)))
        buttons.add(VisualButton("LIT_.", ".", rect = RectF(left + 7.2f * pitch + padX, 3f * rowH + padY, left + 8.4f * pitch - padX, 4f * rowH - padY), isFunctional = true))
        buttons.add(VisualButton("ENTER", enterActionLabel, rect = RectF(left + 8.4f * pitch + padX, 3f * rowH + padY, left + activeW - padX, 4f * rowH - padY), isFunctional = true, isAccentEnter = true))
    }

    private fun buildNumpadButtons(left: Float, activeW: Float, rowH: Float, padX: Float, padY: Float) {
        val grid = listOf(
            listOf("1", "2", "3", "-"),
            listOf("4", "5", "6", "+"),
            listOf("7", "8", "9", "."),
            listOf("ABC", "0", "⌫", enterActionLabel)
        )
        val colW = activeW / 4f
        for (r in 0 until 4) {
            for (c in 0 until 4) {
                val lbl = grid[r][c]
                val id = when {
                    lbl == "ABC" -> "MODE_LETTERS"
                    lbl == "⌫" -> "BACKSPACE"
                    r == 3 && c == 3 -> "ENTER"
                    else -> "LIT_$lbl"
                }
                buttons.add(
                    VisualButton(
                        id = id,
                        primaryLabel = lbl,
                        rect = RectF(left + c * colW + padX * 1.5f, r * rowH + padY, left + (c + 1) * colW - padX * 1.5f, (r + 1) * rowH - padY),
                        isFunctional = (c == 3 || lbl == "ABC" || lbl == "⌫"),
                        isAccentEnter = (id == "ENTER")
                    )
                )
            }
        }
    }

    private fun buildEmojiButtons(left: Float, activeW: Float, rowH: Float, padX: Float, padY: Float) {
        val emojis = listOf(
            "😀", "😂", "🙂", "😉", "😍", "🤔", "😎", "🥳",
            "👍", "👏", "🙌", "🙏", "🎉", "❤️", "🔥", "✨",
            "✅", "🇬🇧", "🍽️", "☕", "🍺", "🚀", "💻", "📱"
        )
        val cols = 8
        val colW = activeW / cols
        emojis.forEachIndexed { idx, em ->
            val r = idx / cols
            val c = idx % cols
            buttons.add(
                VisualButton(
                    id = "LIT_$em",
                    primaryLabel = em,
                    rect = RectF(left + c * colW + padX, r * rowH + padY, left + (c + 1) * colW - padX, (r + 1) * rowH - padY)
                )
            )
        }
        val r3Top = 3f * rowH + padY
        val r3Bot = 4f * rowH - padY
        val pitch = activeW / 10f
        buttons.add(VisualButton("MODE_LETTERS", "ABC", rect = RectF(left + padX, r3Top, left + 2f * pitch - padX, r3Bot), isFunctional = true))
        buttons.add(VisualButton("SPACE", "Space", rect = RectF(left + 2f * pitch + padX, r3Top, left + 8f * pitch - padX, r3Bot)))
        buttons.add(VisualButton("BACKSPACE", "⌫", rect = RectF(left + 8f * pitch + padX, r3Top, left + activeW - padX, r3Bot), isFunctional = true))
    }

    private fun buildClipboardButtons(left: Float, activeW: Float, rowH: Float, padX: Float, padY: Float) {
        val clips = clipboardItemsProvider().take(6)
        val colW = activeW / 2f
        if (clips.isEmpty()) {
            buttons.add(
                VisualButton(
                    id = "NOOP",
                    primaryLabel = "Local Clipboard Empty (RAM-only, Private)",
                    rect = RectF(left + padX * 2, padY * 2, left + activeW - padX * 2, 2.8f * rowH - padY),
                    isFunctional = true
                )
            )
        } else {
            clips.forEachIndexed { idx, item ->
                val r = idx / 2
                val c = idx % 2
                val preview = if (item.length > 24) item.take(23) + "…" else item
                buttons.add(
                    VisualButton(
                        id = "CLIP_$idx",
                        primaryLabel = preview,
                        hintLabel = item,
                        rect = RectF(left + c * colW + padX * 1.5f, r * rowH + padY, left + (c + 1) * colW - padX * 1.5f, (r + 1) * rowH - padY)
                    )
                )
            }
        }
        val r3Top = 3f * rowH + padY
        val r3Bot = 4f * rowH - padY
        val pitch = activeW / 10f
        buttons.add(VisualButton("MODE_LETTERS", "ABC", rect = RectF(left + padX, r3Top, left + 2.5f * pitch - padX, r3Bot), isFunctional = true))
        buttons.add(VisualButton("CLEAR_CLIP", "Clear Clipboard", rect = RectF(left + 2.5f * pitch + padX, r3Top, left + 7.5f * pitch - padX, r3Bot), isFunctional = true))
        buttons.add(VisualButton("BACKSPACE", "⌫", rect = RectF(left + 7.5f * pitch + padX, r3Top, left + activeW - padX, r3Bot), isFunctional = true))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val bgColor = if (highContrast) Color.BLACK else if (darkTheme) 0xFF0B1120.toInt() else 0xFFCBD5E1.toInt()
        val letterKeyColor = if (highContrast) 0xFF111111.toInt() else if (darkTheme) 0xFF1E293B.toInt() else Color.WHITE
        val funcKeyColor = if (highContrast) 0xFF2A2A2A.toInt() else if (darkTheme) 0xFF334155.toInt() else 0xFFE2E8F0.toInt()
        val pressedColor = if (highContrast) 0xFF555555.toInt() else if (darkTheme) 0xFF475569.toInt() else 0xFF94A3B8.toInt()
        val accentColor = if (highContrast) Color.YELLOW else 0xFFF59E0B.toInt()
        val textColor = if (highContrast) Color.WHITE else if (darkTheme) 0xFFF8FAFC.toInt() else 0xFF0F172A.toInt()
        val subtleHints = holdSymbols == HoldSymbolStyle.SUBTLE
        hintPaint.color = when {
            !subtleHints -> if (highContrast) Color.WHITE else if (darkTheme) 0xFFA8B3C4.toInt() else 0xFF475569.toInt()
            highContrast -> Color.argb(210, 190, 190, 190)
            darkTheme -> Color.argb(135, 150, 156, 166)
            else -> Color.argb(135, 80, 86, 96)
        }
        val hintSize = spF(if (subtleHints && !highContrast) 8.5f else 10f)
        val hintInset = dpF(if (subtleHints) 4.5f else 5f)
        val drawHints = holdSymbols != HoldSymbolStyle.HIDDEN && !largeLabels && labelSizePercent <= 110

        bgPaint.color = bgColor
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)

        val cornerR = dpF(8f)
        val isUpper = (shiftState != ShiftState.LOWER)

        for (btn in buttons) {
            val isPressed = (pressedButton?.id == btn.id)
            keyPaint.color = when {
                isPressed -> pressedColor
                btn.isAccentEnter -> accentColor
                btn.id == "SHIFT" && shiftState == ShiftState.CAPS_LOCK -> accentColor
                btn.id == "SHIFT" && shiftState == ShiftState.SHIFTED -> 0xFF38BDF8.toInt()
                btn.isFunctional -> funcKeyColor
                else -> letterKeyColor
            }
            canvas.drawRoundRect(btn.rect, cornerR, cornerR, keyPaint)
            if (highContrast) {
                overlayStrokePaint.color = Color.WHITE
                canvas.drawRoundRect(btn.rect, cornerR, cornerR, overlayStrokePaint)
            }

            val label = when {
                btn.letterChar != null && btn.letterChar.isLetter() ->
                    if (isUpper) btn.upper else btn.lower
                btn.id == "SHIFT" && shiftState == ShiftState.CAPS_LOCK -> "⇪"
                else -> btn.primaryLabel
            }

            textPaint.color = if (btn.isAccentEnter || (btn.id == "SHIFT" && shiftState != ShiftState.LOWER)) {
                0xFF0F172A.toInt()
            } else {
                textColor
            }
            if (btn.fitSize == 0f || btn.fitUpper != isUpper) {
                textPaint.textSize = when {
                    btn.id == "SPACE" -> spF(13.5f)
                    btn.primaryLabel.length > 5 -> spF(12.5f)
                    btn.primaryLabel.length in 2..5 -> spF(14f)
                    else -> spF(if (largeLabels) 25f else 20f)
                }
                textPaint.textSize = minOf(textPaint.textSize * labelSizePercent / 100f, btn.rect.height() * 0.8f)
                val measured = textPaint.measureText(label)
                val room = btn.rect.width() * 0.92f
                if (room > 0f && measured > room) textPaint.textSize *= room / measured
                btn.fitSize = textPaint.textSize
                btn.fitUpper = isUpper
            } else textPaint.textSize = btn.fitSize
            val textY = btn.rect.centerY() - (textPaint.descent() + textPaint.ascent()) * 0.5f
            canvas.drawText(label, btn.rect.centerX(), textY, textPaint)

            if (drawHints && btn.hintLabel.isNotEmpty() && !btn.id.startsWith("CLIP_")) {
                hintPaint.textSize = minOf(hintSize, btn.rect.height() * 0.24f)
                canvas.drawText(btn.hintLabel, btn.rect.right - hintInset, btn.rect.top + dpF(2.5f) - hintPaint.ascent(), hintPaint)
            }
        }

        // Optional live learned 2x2 NIW covariance ellipse overlay on letter keys!
        if (showSpatialOverlay && pageMode == PageMode.LETTERS) {
            drawSpatialCalibrationOverlay(canvas)
        }

        // Key-press magnification preview or long-press alternates bar
        val altBtn = activeAlternatesButton
        if (altBtn != null && altBtn.alternates.isNotEmpty()) {
            drawAlternatesPopup(canvas, altBtn)
        } else {
            val pBtn = pressedButton
            if (pBtn != null && !pBtn.isFunctional && pBtn.id != "SPACE") {
                drawKeyPreviewPopup(canvas, pBtn, isUpper)
            }
        }
    }

    private fun drawSpatialCalibrationOverlay(canvas: Canvas) {
        val posteriors: Map<Char, KeyGaussianPosterior> =
            spatialCalibrator.getPosteriorsForGeometry(currentGeometry)
        overlayStrokePaint.color = Color.argb(180, 245, 158, 11)
        overlayFillPaint.color = Color.argb(42, 245, 158, 11)

        for (ks in currentGeometry.keys) {
            val post = posteriors[ks.char] ?: continue
            if (post.rawObservationCount == 0) continue
            val (mx, my) = currentGeometry.fromNormalizedOffset(post.muU, post.muV, ks)
            val deg = Math.toDegrees(post.tiltAngleRad).toFloat()

            // Rotate in normalised space, then stretch to key pitch.
            canvas.save()
            canvas.translate(mx, my)
            canvas.scale(currentGeometry.keyPitchW, currentGeometry.keyPitchH)
            canvas.rotate(deg)
            val nr = (post.majorSigma * 1.35).toFloat()
            val nr2 = (post.minorSigma * 1.35).toFloat()
            tempRect.set(-nr, -nr2, nr, nr2)
            canvas.drawOval(tempRect, overlayFillPaint)
            ellipsePath.reset()
            ellipsePath.addOval(tempRect, android.graphics.Path.Direction.CW)
            ellipseMatrix.setRotate(deg)
            ellipseMatrix.postScale(currentGeometry.keyPitchW, currentGeometry.keyPitchH)
            ellipseMatrix.postTranslate(mx, my)
            canvas.restore()
            ellipsePath.transform(ellipseMatrix)
            canvas.drawPath(ellipsePath, overlayStrokePaint)
            overlayFillPaint.color = Color.argb(220, 56, 189, 248)
            canvas.drawCircle(mx, my, dpF(2.8f), overlayFillPaint)
            overlayFillPaint.color = Color.argb(42, 245, 158, 11)
        }
        if (controlLearner == null) return
        for (s in controlSpecs) {
            val post = spatialCalibrator.controlPosterior(s.key, currentGeometry.posture)
            if (post.rawObservationCount == 0) continue
            val (mx, my) = s.point(post.muU, post.muV, currentGeometry)
            overlayFillPaint.color = Color.argb(220, 56, 189, 248)
            canvas.drawCircle(mx, my, dpF(2.8f), overlayFillPaint)
        }
        overlayFillPaint.color = Color.argb(42, 245, 158, 11)
    }

    private fun drawKeyPreviewPopup(canvas: Canvas, btn: VisualButton, isUpper: Boolean) {
        val popW = btn.rect.width() * 1.22f
        val popH = btn.rect.height() * 1.25f
        val cx = btn.rect.centerX().coerceIn(popW * 0.55f, width - popW * 0.55f)
        val top = (btn.rect.top - popH - dpF(6f)).coerceAtLeast(dpF(2f))
        tempRect.set(cx - popW * 0.5f, top, cx + popW * 0.5f, top + popH)

        popupPaint.color = if (darkTheme) 0xFF334155.toInt() else Color.WHITE
        canvas.drawRoundRect(tempRect, dpF(10f), dpF(10f), popupPaint)
        overlayStrokePaint.color = 0xFFF59E0B.toInt()
        canvas.drawRoundRect(tempRect, dpF(10f), dpF(10f), overlayStrokePaint)

        val lbl = if (btn.letterChar != null && btn.letterChar.isLetter() && isUpper) {
            btn.primaryLabel.uppercase()
        } else btn.primaryLabel
        textPaint.color = if (darkTheme) Color.WHITE else Color.BLACK
        textPaint.textSize = spF(24f)
        val ty = tempRect.centerY() - (textPaint.descent() + textPaint.ascent()) * 0.5f
        canvas.drawText(lbl, tempRect.centerX(), ty, textPaint)
    }

    private fun drawAlternatesPopup(canvas: Canvas, btn: VisualButton) {
        val cellW = dpF(36f)
        val cellH = dpF(42f)
        val totalW = cellW * btn.alternates.size
        val startX = (btn.rect.centerX() - totalW * 0.5f).coerceIn(dpF(6f), (width - totalW - dpF(6f)).coerceAtLeast(dpF(6f)))
        val top = (btn.rect.top - cellH - dpF(8f)).coerceAtLeast(dpF(2f))

        tempRect.set(startX, top, startX + totalW, top + cellH)
        popupPaint.color = Color.parseColor("#1E293B")
        canvas.drawRoundRect(tempRect, dpF(10f), dpF(10f), popupPaint)

        btn.alternates.forEachIndexed { idx, alt ->
            val cx = startX + (idx + 0.5f) * cellW
            if (idx == selectedAlternateIndex) {
                popupPaint.color = Color.parseColor("#F59E0B")
                canvas.drawRoundRect(
                    RectF(startX + idx * cellW + dpF(2f), top + dpF(2f), startX + (idx + 1) * cellW - dpF(2f), top + cellH - dpF(2f)),
                    dpF(8f), dpF(8f), popupPaint
                )
                textPaint.color = Color.parseColor("#0F172A")
            } else {
                textPaint.color = Color.WHITE
            }
            textPaint.textSize = spF(18f)
            val ty = top + cellH * 0.5f - (textPaint.descent() + textPaint.ascent()) * 0.5f
            canvas.drawText(alt, cx, ty, textPaint)
        }
    }

    private var activePointer = MotionEvent.INVALID_POINTER_ID
    private var resolvedX = Float.NaN
    private var resolvedY = Float.NaN
    private var resolvedKey = ' '
    private var downX = 0f
    private var downY = 0f
    private var downPressure = 0.5f
    private var downMajor = 0f
    private var downOrientation = 0f
    private var committedOnPress = false
    private var lastKeyTime = 0L
    private var lastKeyId: String? = null

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                requestUnbufferedDispatch(event)
                beginPointer(event, 0)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // Rollover: overlapping two-thumb presses commit the earlier key in order.
                if (activeAlternatesButton == null) {
                    finishPointer()
                    beginPointer(event, event.actionIndex)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val idx = event.findPointerIndex(activePointer)
                if (idx < 0) return true
                val x = event.getX(idx)
                val y = event.getY(idx)
                val altBtn = activeAlternatesButton
                if (altBtn != null && altBtn.alternates.isNotEmpty()) {
                    val cellW = dpF(36f)
                    // A still hold keeps the first choice even when the popup is pushed in from an edge.
                    if (!slidingAlternates && kotlin.math.abs(x - downX) < cellW * 0.5f) return true
                    slidingAlternates = true
                    val totalW = cellW * altBtn.alternates.size
                    val startX = (altBtn.rect.centerX() - totalW * 0.5f).coerceIn(dpF(6f), (width - totalW - dpF(6f)).coerceAtLeast(dpF(6f)))
                    val sel = ((x - startX) / cellW).toInt().coerceIn(0, altBtn.alternates.lastIndex)
                    if (sel != selectedAlternateIndex) {
                        selectedAlternateIndex = sel
                        invalidate()
                    }
                } else if (!backspaceRepeating && !committedOnPress && !guidedCapture) {
                    // Small rolls keep the original key; a deliberate slide changes it.
                    if (kotlin.math.hypot(x - downX, y - downY) > currentGeometry.keyPitchW * 0.75f) {
                        handler.removeCallbacks(longPressRunnable)
                        val hovered = findVisualButtonAt(x, y)
                        if (hovered?.id != pressedButton?.id) {
                            pressedButton = hovered
                            invalidate()
                        }
                        downX = x
                        downY = y
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (event.getPointerId(event.actionIndex) == activePointer) finishPointer()
            }
            MotionEvent.ACTION_UP -> finishPointer()
            MotionEvent.ACTION_CANCEL -> clearPointer()
            else -> return super.onTouchEvent(event)
        }
        return true
    }

    private fun beginPointer(event: MotionEvent, index: Int) {
        activePointer = event.getPointerId(index)
        downX = event.getX(index)
        downY = event.getY(index)
        downPressure = event.getPressure(index)
        downMajor = event.getTouchMajor(index)
        downOrientation = event.getOrientation(index)
        longPressTriggered = false
        backspaceRepeating = false
        committedOnPress = false
        activeAlternatesButton = null
        resolvedX = Float.NaN
        pressedButton = findButtonForTouch(downX, downY)?.let { hit ->
            if (controlLearner != null && pageMode == PageMode.LETTERS && directSpatialKeys) {
                val control = controlKey(hit.id)?.let { specFor(it) }
                if (control == null && hit.letterChar == null) return@let hit
                val r = spatialCalibrator.resolveWithControls(downX, downY, currentGeometry, control, controlSpecs)
                val letter = r.letter
                if (letter != null) {
                    resolvedX = downX; resolvedY = downY; resolvedKey = letter
                    buttons.firstOrNull { it.letterChar == letter } ?: hit
                } else buttons.firstOrNull { controlKey(it.id) == r.control } ?: hit
            } else if (pageMode == PageMode.LETTERS && hit.letterChar != null && directSpatialKeys) {
                val resolved = spatialCalibrator.resolveTapKey(downX, downY, currentGeometry)
                resolvedX = downX; resolvedY = downY; resolvedKey = resolved
                buttons.firstOrNull { it.letterChar == resolved } ?: hit
            } else hit
        }
        val btn = pressedButton
        invalidate()
        if (btn != null) {
            if (typeOnPress && btn.letterChar != null) {
                activate(btn, downX, downY)
                committedOnPress = true
            } else {
                handler.removeCallbacks(longPressRunnable)
                handler.postDelayed(longPressRunnable, if (slowLongPress) 900L else 380L)
                if (pageMode == PageMode.LETTERS && btn.letterChar != null && inspectListener == null) {
                    val nearest = currentGeometry.findGeometricNearestKey(downX, downY).char
                    val resolved = if (directSpatialKeys) {
                        if (downX == resolvedX && downY == resolvedY) resolvedKey else spatialCalibrator.resolveTapKey(downX, downY, currentGeometry)
                    } else nearest
                    actionListener?.onLetterPreview(TapEvent(downX, downY, nearest, shiftState != ShiftState.LOWER, resolvedChar = resolved))
                }
            }
            fireHaptic()
        }
    }

    private fun finishPointer() {
        if (activePointer == MotionEvent.INVALID_POINTER_ID) return
        val btn = pressedButton
        val altBtn = activeAlternatesButton
        val skip = backspaceRepeating || committedOnPress || (longPressTriggered && altBtn == null)
        clearPointer()
        if (altBtn != null && altBtn.alternates.isNotEmpty()) {
            controlLearner?.interrupt()
            shiftTouch = null
            val chosen = altBtn.alternates[selectedAlternateIndex]
            val upper = shiftState != ShiftState.LOWER && chosen.length == 1 && chosen[0].isLetter()
            if (upper && shiftState == ShiftState.SHIFTED) shiftState = ShiftState.LOWER
            if (pageMode == PageMode.LETTERS && !spaceBar.hasPunctuationKeys && (chosen == "-" || chosen == "'")) {
                // Hyphens and apostrophes stay part of the word being typed.
                actionListener?.onLetterOrWordTap(TapEvent(0f, 0f, chosen[0], hasSpatialData = false))
            } else {
                actionListener?.onLiteralSymbol(if (upper) chosen.uppercase() else chosen)
            }
        } else if (btn != null && !skip) {
            activate(btn, downX, downY)
        }
    }

    private fun clearPointer() {
        handler.removeCallbacks(longPressRunnable)
        backspaceRepeating = false
        activePointer = MotionEvent.INVALID_POINTER_ID
        pressedButton = null
        activeAlternatesButton = null
        invalidate()
    }

    private fun findButtonForTouch(x: Float, y: Float): VisualButton? {
        val btn = findVisualButtonAt(x, y) ?: return null
        if (pageMode != PageMode.LETTERS || btn.letterChar != null) return btn
        if (!directSpatialKeys || controlLearner != null) return btn
        // A letter-trained user whose touches land low can clip the top of the space row.
        val g = currentGeometry
        val spillEdge = 3f * g.keyPitchH
        if ((btn.id == "SPACE" || btn.id == "SYM_COMMA" || btn.id == "SYM_DOT") && y - spillEdge < g.keyPitchH * 0.18f) {
            val scores = spatialCalibrator.scoreTouchAllKeys(x, y, g)
            val best = g.keys.filter { it.row == 2 }.maxByOrNull { scores[it.char] ?: -99.0 } ?: return btn
            val post = spatialCalibrator.getPosteriorsForGeometry(g)[best.char] ?: return btn
            if (post.rawObservationCount >= PersonalSpatialCalibrator.COVERAGE_SAMPLES && post.muV > 0.1) {
                val (u, v) = g.toNormalizedOffset(x, y, best)
                if (post.mahalanobisSquared(u, v) < 2.0) {
                    return buttons.firstOrNull { it.letterChar == best.char } ?: btn
                }
            }
        }
        return btn
    }

    /** When set, keyboard presses pick a key to inspect instead of typing. */
    var inspectListener: ((Char) -> Unit)? = null

    private fun activate(btn: VisualButton, x: Float, y: Float, assisted: Boolean = false) {
        inspectListener?.let { inspect ->
            btn.letterChar?.let(inspect)
            return
        }
        val now = android.os.SystemClock.uptimeMillis()
        if (debounceTaps && !assisted && btn.id == lastKeyId && now - lastKeyTime < 300L && btn.id != "SHIFT") return
        lastKeyId = btn.id
        lastKeyTime = now

        if (pageMode == PageMode.LETTERS && btn.letterChar != null) {
            val isUpper = (shiftState != ShiftState.LOWER)
            val nearestGeom = currentGeometry.findGeometricNearestKey(x, y)
            val resolved = if (directSpatialKeys && !assisted) {
                if (x == resolvedX && y == resolvedY) resolvedKey else spatialCalibrator.resolveTapKey(x, y, currentGeometry)
            } else nearestGeom.char
            val tap = TapEvent(
                x = x,
                y = y,
                geometricChar = nearestGeom.char,
                isUpperCase = isUpper,
                pressure = downPressure,
                touchMajorPx = downMajor,
                touchOrientationRad = downOrientation,
                timestampMs = now,
                resolvedChar = resolved,
                hasSpatialData = !assisted
            )
            manualShift = if (shiftState == ShiftState.SHIFTED && !assisted) shiftTouch else null
            shiftTouch = null
            if (shiftState == ShiftState.SHIFTED) {
                shiftState = ShiftState.LOWER
            }
            if (!assisted) controlLearner?.onLetter(tap, currentGeometry)
            actionListener?.onLetterOrWordTap(tap)
            manualShift = null
            return
        }

        val learner = controlLearner
        if (learner != null && !assisted) {
            val spec = if (pageMode == PageMode.LETTERS) controlKey(btn.id)?.let { specFor(it) } else null
            if (spec != null) {
                learner.onControl(spec, x, y, now, currentGeometry, turnsShiftOn = shiftState == ShiftState.LOWER)
                if (spec.key == ControlKey.SYMBOLS) symbolsUsed = false
            } else if (btn.id == "MODE_LETTERS") {
                if (!symbolsUsed) learner.onSymbolsAbandoned(now) else learner.interrupt()
                symbolsUsed = true
            } else {
                symbolsUsed = true
            }
        }

        when {
            btn.id == "SHIFT" -> {
                val wall = System.currentTimeMillis()
                val before = shiftState
                shiftState = when {
                    shiftState == ShiftState.SHIFTED && (wall - lastShiftTapMs) < 380L -> ShiftState.CAPS_LOCK
                    shiftState == ShiftState.LOWER -> ShiftState.SHIFTED
                    else -> ShiftState.LOWER
                }
                lastShiftTapMs = wall
                shiftTouch = if (before == ShiftState.LOWER && !assisted && learner != null) {
                    TapEvent(x, y, currentGeometry.findGeometricNearestKey(x, y).char, timestampMs = now)
                } else null
            }
            btn.id == "BACKSPACE" -> actionListener?.onBackspacePressed()
            btn.id == "SPACE" -> actionListener?.onSpacePressed()
            btn.id == "ENTER" -> actionListener?.onEnterPressed()
            btn.id == "SYM_COMMA" -> actionListener?.onLiteralSymbol(",")
            btn.id == "SYM_DOT" -> actionListener?.onLiteralSymbol(".")
            btn.id == "MODE_SYM1" -> pageMode = PageMode.SYMBOLS_1
            btn.id == "MODE_SYM2" -> pageMode = PageMode.SYMBOLS_2
            btn.id == "MODE_LETTERS" -> pageMode = PageMode.LETTERS
            btn.id == "MODE_NUMPAD" -> pageMode = PageMode.NUMPAD
            btn.id == "EXPAND_FULL" -> actionListener?.onHandModeChanged(HandMode.TWO_THUMB)
            btn.id == "DOCK_LEFT" -> actionListener?.onHandModeChanged(HandMode.ONE_HAND_LEFT)
            btn.id == "DOCK_RIGHT" -> actionListener?.onHandModeChanged(HandMode.ONE_HAND_RIGHT)
            btn.id == "CLEAR_CLIP" -> {
                actionListener?.onClearClipboardRequested()
                rebuildVisualKeys()
            }
            btn.id.startsWith("CLIP_") -> {
                if (btn.hintLabel.isNotEmpty()) actionListener?.onLiteralSymbol(btn.hintLabel)
            }
            btn.id.startsWith("LIT_") -> {
                actionListener?.onLiteralSymbol(btn.primaryLabel)
            }
        }
    }

    private fun findVisualButtonAt(x: Float, y: Float): VisualButton? {
        // Exact hit first
        for (b in buttons) {
            if (b.rect.contains(x, y)) return b
        }
        // Nearest button within small key-gap padding
        var best: VisualButton? = null
        var bestDist = dpF(26f) * dpF(26f)
        for (b in buttons) {
            val dx = when {
                x < b.rect.left -> b.rect.left - x
                x > b.rect.right -> x - b.rect.right
                else -> 0f
            }
            val dy = when {
                y < b.rect.top -> b.rect.top - y
                y > b.rect.bottom -> y - b.rect.bottom
                else -> 0f
            }
            val d2 = dx * dx + dy * dy
            if (d2 < bestDist) {
                bestDist = d2
                best = b
            }
        }
        return best
    }

    override fun onDetachedFromWindow() {
        clearPointer()
        super.onDetachedFromWindow()
    }

    // Screen-reader support without AndroidX.

    private val accessibility by lazy { KeyAccessibilityProvider() }
    private var hoveredKey = -1
    private var focusedKey = -1

    override fun getAccessibilityNodeProvider(): AccessibilityNodeProvider = accessibility

    override fun dispatchHoverEvent(event: MotionEvent): Boolean {
        val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        if (am == null || !am.isEnabled || !am.isTouchExplorationEnabled) return super.dispatchHoverEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                val idx = findVisualButtonAt(event.x, event.y)?.let { buttons.indexOf(it) } ?: -1
                if (idx != hoveredKey) {
                    val previous = hoveredKey
                    hoveredKey = idx
                    sendKeyEvent(idx, AccessibilityEvent.TYPE_VIEW_HOVER_ENTER)
                    sendKeyEvent(previous, AccessibilityEvent.TYPE_VIEW_HOVER_EXIT)
                }
                return idx >= 0
            }
            MotionEvent.ACTION_HOVER_EXIT -> {
                val idx = hoveredKey
                hoveredKey = -1
                sendKeyEvent(idx, AccessibilityEvent.TYPE_VIEW_HOVER_EXIT)
                return true
            }
        }
        return super.dispatchHoverEvent(event)
    }

    private fun sendKeyEvent(idx: Int, type: Int) {
        val btn = buttons.getOrNull(idx) ?: return
        val root = parent ?: return
        @Suppress("DEPRECATION")
        val e = AccessibilityEvent.obtain(type)
        e.packageName = context.packageName
        e.className = KEY_CLASS
        e.contentDescription = describe(btn)
        e.setSource(this, idx)
        root.requestSendAccessibilityEvent(this, e)
    }

    private fun describe(btn: VisualButton): String = when (btn.id) {
        "SHIFT" -> when (shiftState) {
            ShiftState.LOWER -> "Shift"
            ShiftState.SHIFTED -> "Shift on"
            ShiftState.CAPS_LOCK -> "Caps lock on"
        }
        "BACKSPACE" -> "Delete"
        "SPACE" -> "Space"
        "ENTER" -> when (enterActionLabel) {
            "🔍" -> "Search"
            "➤" -> "Send"
            "⇥" -> "Next"
            "✓" -> "Done"
            "↵" -> "Enter"
            else -> enterActionLabel
        }
        "MODE_SYM1", "MODE_SYM2" -> "Symbols"
        "MODE_LETTERS" -> "Letters"
        "MODE_NUMPAD" -> "Number pad"
        "EXPAND_FULL" -> "Full width keyboard"
        "DOCK_LEFT" -> "Move keyboard left"
        "DOCK_RIGHT" -> "Move keyboard right"
        "SYM_COMMA" -> "Comma"
        "SYM_DOT" -> "Full stop"
        "CHAR_-" -> "Hyphen"
        "CHAR_'" -> "Apostrophe"
        else -> when {
            btn.id.startsWith("CLIP_") -> "Paste " + btn.hintLabel
            btn.letterChar != null && shiftState != ShiftState.LOWER -> "Capital " + btn.letterChar.uppercaseChar()
            else -> btn.primaryLabel
        }
    }

    private inner class KeyAccessibilityProvider : AccessibilityNodeProvider() {
        @Suppress("DEPRECATION")
        override fun createAccessibilityNodeInfo(virtualViewId: Int): AccessibilityNodeInfo? {
            val host = this@DabKeyboardView
            if (virtualViewId == View.NO_ID) {
                val node = AccessibilityNodeInfo.obtain(host)
                onInitializeAccessibilityNodeInfo(node)
                for (i in buttons.indices) node.addChild(host, i)
                return node
            }
            val btn = buttons.getOrNull(virtualViewId) ?: return null
            val node = AccessibilityNodeInfo.obtain(host, virtualViewId)
            node.setParent(host)
            node.packageName = context.packageName
            node.className = KEY_CLASS
            node.contentDescription = describe(btn)
            val r = Rect()
            btn.rect.roundOut(r)
            node.setBoundsInParent(r)
            val loc = IntArray(2)
            getLocationOnScreen(loc)
            r.offset(loc[0], loc[1])
            node.setBoundsInScreen(r)
            node.isEnabled = true
            node.isVisibleToUser = true
            node.isClickable = true
            node.isFocusable = true
            node.isAccessibilityFocused = focusedKey == virtualViewId
            node.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
            node.addAction(
                if (focusedKey == virtualViewId) AccessibilityNodeInfo.AccessibilityAction.ACTION_CLEAR_ACCESSIBILITY_FOCUS
                else AccessibilityNodeInfo.AccessibilityAction.ACTION_ACCESSIBILITY_FOCUS
            )
            return node
        }

        override fun performAction(virtualViewId: Int, action: Int, arguments: Bundle?): Boolean {
            if (virtualViewId == View.NO_ID) return performAccessibilityAction(action, arguments)
            val btn = buttons.getOrNull(virtualViewId) ?: return false
            return when (action) {
                AccessibilityNodeInfo.ACTION_CLICK -> {
                    activate(btn, btn.rect.centerX(), btn.rect.centerY(), assisted = true)
                    true
                }
                AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS -> {
                    focusedKey = virtualViewId
                    sendKeyEvent(virtualViewId, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED)
                    true
                }
                AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS -> {
                    focusedKey = -1
                    sendKeyEvent(virtualViewId, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED)
                    true
                }
                else -> false
            }
        }
    }

    private fun scheduleBackspaceRepeat() {
        if (!backspaceRepeating) return
        actionListener?.onBackspacePressed()
        handler.postDelayed({ scheduleBackspaceRepeat() }, 65L)
    }

    private fun fireHaptic() {
        if (hapticEnabled) {
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun dpF(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    private fun spF(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)
}

private const val KEY_CLASS = "android.inputmethodservice.Keyboard\$Key"
