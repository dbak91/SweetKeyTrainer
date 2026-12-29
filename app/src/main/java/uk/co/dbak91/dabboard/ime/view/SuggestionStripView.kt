package uk.co.dbak91.dabboard.ime.view

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import uk.co.dbak91.dabboard.engine.model.HandMode
import uk.co.dbak91.dabboard.engine.model.SuggestionCandidate

/**
 * 3-Slot Suggestion & Quick-Action Strip (Section 9):
 * - Displays Undo chip (`↩ "air-frying"`) immediately after an auto-correction.
 * - Holding the typed word saves it to the user's words.
 * - Displays up to 3 ranked contextual suggestions:
 *     * Tap -> Accept suggestion
 *     * Long-press -> Explicitly Reject & Permanently Block suggestion!
 * - Quick toggles for Incognito Mode, One-Handed Mode, Emoji, Clipboard, and Settings.
 */
class SuggestionStripView(context: Context) : LinearLayout(context) {

    interface Listener {
        fun onSuggestionAccepted(candidate: SuggestionCandidate)
        fun onSuggestionRejected(candidate: SuggestionCandidate)
        fun onUndoLastAutoCorrection()
        fun onAddCurrentWordToDictionary(word: String)
        fun onToggleIncognito()
        fun onCycleOneHandedMode()
        fun onToggleEmojiPanel()
        fun onToggleClipboardPanel()
        fun onOpenSettings()
        fun onPasteRecentClip() {}
        fun onDismissRecentClip() {}
    }

    var listener: Listener? = null
    private var darkTheme: Boolean = true

    private val undoChip: TextView
    private val pasteChip: TextView
    private val pasteBackground = GradientDrawable()
    private val slotViews = Array(3) { createSuggestionSlotView(it == 0) }
    private var currentCandidates: List<SuggestionCandidate> = emptyList()

    private val toolsScroll: HorizontalScrollView
    private val incognitoBtn: TextView
    private val oneHandBtn: TextView
    private val emojiBtn: TextView
    private val clipBtn: TextView
    private val settingsBtn: TextView

    init {
        orientation = VERTICAL
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)

        // Top compact utility & suggestion row
        val mainRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(4), dp(6), dp(4))
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, dp(48))
        }

        undoChip = createActionPill("↩ Undo").apply {
            visibility = View.GONE
            setOnClickListener { listener?.onUndoLastAutoCorrection() }
        }
        mainRow.addView(undoChip)

        // 3 equal-weight suggestion slots
        val slotsContainer = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LayoutParams(0, LayoutParams.MATCH_PARENT, 1f)
        }
        pasteBackground.cornerRadius = dp(18).toFloat()
        pasteChip = TextView(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(12), 0, dp(12), 0)
            background = pasteBackground
            visibility = View.GONE
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, dp(36)).apply { marginEnd = dp(4) }
            setOnClickListener { listener?.onPasteRecentClip() }
            setOnLongClickListener { listener?.onDismissRecentClip(); true }
        }
        slotsContainer.addView(pasteChip)
        for (i in 0 until 3) {
            val tv = slotViews[i]
            tv.setOnClickListener {
                currentCandidates.getOrNull(i)?.let { cand ->
                    listener?.onSuggestionAccepted(cand)
                }
            }
            tv.setOnLongClickListener {
                val cand = currentCandidates.getOrNull(i)
                if (cand != null && !cand.isExactLiteral) {
                    listener?.onSuggestionRejected(cand)
                    true
                } else if (cand != null && cand.word.length >= 2) {
                    listener?.onAddCurrentWordToDictionary(cand.word)
                    true
                } else {
                    false
                }
            }
            slotsContainer.addView(tv)
        }
        mainRow.addView(slotsContainer)

        // Compact right-side quick toolbar inside horizontal scroll if screen is narrow
        toolsScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT)
        }
        val toolsRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        incognitoBtn = createToolButton("🕵", "Incognito").apply { setOnClickListener { listener?.onToggleIncognito() } }
        oneHandBtn = createToolButton("🤚", "One-handed mode").apply { setOnClickListener { listener?.onCycleOneHandedMode() } }
        emojiBtn = createToolButton("😀", "Emoji").apply { setOnClickListener { listener?.onToggleEmojiPanel() } }
        clipBtn = createToolButton("📋", "Clipboard").apply { setOnClickListener { listener?.onToggleClipboardPanel() } }
        settingsBtn = createToolButton("⚙", "SweetKey Trainer settings").apply { setOnClickListener { listener?.onOpenSettings() } }

        toolsRow.addView(incognitoBtn)
        toolsRow.addView(oneHandBtn)
        toolsRow.addView(emojiBtn)
        toolsRow.addView(clipBtn)
        toolsRow.addView(settingsBtn)
        toolsScroll.addView(toolsRow)
        mainRow.addView(toolsScroll)

        addView(mainRow)
        applyTheme(true, incognito = false, handMode = HandMode.TWO_THUMB)
    }

    fun applyTheme(isDark: Boolean, incognito: Boolean, handMode: HandMode) {
        darkTheme = isDark
        val bg = when {
            incognito -> Color.parseColor("#311042")
            isDark -> Color.parseColor("#0F172A")
            else -> Color.parseColor("#E2E8F0")
        }
        setBackgroundColor(bg)

        val textPrimary = if (isDark || incognito) Color.parseColor("#F8FAFC") else Color.parseColor("#0F172A")
        val textSecondary = if (isDark || incognito) Color.parseColor("#CBD5E1") else Color.parseColor("#334155")
        val accent = if (isDark || incognito) Color.parseColor("#F59E0B") else Color.parseColor("#7C2D12")

        pasteChip.setTextColor(textPrimary)
        pasteBackground.setColor(if (isDark || incognito) Color.parseColor("#334155") else Color.parseColor("#FFFFFF"))
        slotViews.forEachIndexed { idx, tv ->
            tv.setTextColor(if (idx == 0) accent else textPrimary)
        }
        listOf(incognitoBtn, oneHandBtn, emojiBtn, clipBtn, settingsBtn).forEach {
            it.setTextColor(textSecondary)
        }
        incognitoBtn.text = if (incognito) "🕵ON" else "🕵"
        incognitoBtn.contentDescription = if (incognito) "Incognito on" else "Incognito off"
        oneHandBtn.text = when (handMode) {
            HandMode.TWO_THUMB -> "🤚"
            HandMode.ONE_HAND_LEFT -> "◀🤚"
            HandMode.ONE_HAND_RIGHT -> "🤚▶"
        }
    }

    val isShowingPaste get() = pasteChip.visibility == View.VISIBLE

    fun renderSuggestions(
        candidates: List<SuggestionCandidate>,
        undoOriginalLiteral: String?,
        isSensitiveField: Boolean,
        notice: String? = null,
        paste: String? = null
    ) {
        if (paste != null) {
            currentCandidates = emptyList()
            undoChip.visibility = View.GONE
            for (tv in slotViews) tv.visibility = View.GONE
            toolsScroll.visibility = View.VISIBLE
            pasteChip.text = paste
            pasteChip.contentDescription = paste.removePrefix("📋 ")
            pasteChip.visibility = View.VISIBLE
            return
        }
        if (pasteChip.visibility != View.GONE) {
            pasteChip.visibility = View.GONE
            pasteChip.text = ""
            pasteChip.contentDescription = null
            slotViews[0].visibility = View.VISIBLE
        }
        val message = if (isSensitiveField) "🔒 Private field: learning off" else notice
        slotViews[1].visibility = if (message != null) View.GONE else View.VISIBLE
        slotViews[2].visibility = if (message != null) View.GONE else View.VISIBLE
        toolsScroll.visibility = if (message == null && candidates.isNotEmpty() && candidates.any { it.isExactLiteral } || !undoOriginalLiteral.isNullOrBlank()) View.GONE else View.VISIBLE
        if (message != null) {
            for (tv in slotViews) {
                tv.contentDescription = null
                tv.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            }
            currentCandidates = emptyList()
            undoChip.visibility = View.GONE
            slotViews[0].text = message
            slotViews[0].alpha = 1f
            return
        }

        if (!undoOriginalLiteral.isNullOrBlank()) {
            undoChip.text = "↩ \"$undoOriginalLiteral\""
            undoChip.contentDescription = "Undo correction, keep $undoOriginalLiteral"
            undoChip.visibility = View.VISIBLE
        } else {
            undoChip.visibility = View.GONE
        }

        currentCandidates = candidates.take(3)
        for (i in 0 until 3) {
            val cand = currentCandidates.getOrNull(i)
            val tv = slotViews[i]
            if (cand != null) {
                if (tv.text.toString() != cand.word) tv.text = cand.word
                val face = if (cand.shouldAutoCommit || i == 0) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                if (tv.typeface !== face) tv.typeface = face
                if (tv.alpha != 1.0f) tv.alpha = 1.0f
                if (tv.importantForAccessibility != View.IMPORTANT_FOR_ACCESSIBILITY_AUTO) tv.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                val desc = if (cand.shouldAutoCommit) "${cand.word}, will replace on space" else cand.word
                if (tv.contentDescription != desc) tv.contentDescription = desc
            } else {
                if (tv.text.isNotEmpty()) tv.text = ""
                if (tv.alpha != 0.4f) tv.alpha = 0.4f
                if (tv.contentDescription != null) tv.contentDescription = null
                if (tv.importantForAccessibility != View.IMPORTANT_FOR_ACCESSIBILITY_NO) tv.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
        }
    }

    private fun createSuggestionSlotView(isPrimary: Boolean): TextView {
        return TextView(context).apply {
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isPrimary) 15.5f else 14.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(6), dp(2), dp(6), dp(2))
            layoutParams = LayoutParams(0, LayoutParams.MATCH_PARENT, 1f)
        }
    }

    private fun createActionPill(label: String): TextView {
        return TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#0F172A"))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(Color.parseColor("#F59E0B"))
            }
            setPadding(dp(10), dp(4), dp(10), dp(4))
            maxWidth = dp(120)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT).apply {
                marginEnd = dp(6)
            }
        }
    }

    private fun createToolButton(symbol: String, label: String): TextView {
        return TextView(context).apply {
            text = symbol
            contentDescription = label
            minWidth = dp(34)
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setPadding(dp(7), dp(4), dp(7), dp(4))
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT)
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
