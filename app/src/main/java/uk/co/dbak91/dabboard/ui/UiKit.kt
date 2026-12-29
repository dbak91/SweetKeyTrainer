package uk.co.dbak91.dabboard.ui

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import uk.co.dbak91.dabboard.engine.model.Aggressiveness
import uk.co.dbak91.dabboard.engine.model.HandMode
import uk.co.dbak91.dabboard.engine.model.Orientation
import uk.co.dbak91.dabboard.engine.model.PostureProfile

internal object Palette {
    const val BG = 0xFF0E0D1A.toInt()
    const val CARD = 0xFF1B1A2E.toInt()
    const val RAISED = 0xFF2C2A47.toInt()
    const val BORDER = 0xFF3B3860.toInt()
    const val TEXT = 0xFFF5F3FF.toInt()
    const val MUTED = 0xFFC4C0E0.toInt()
    const val ACCENT = 0xFF594AEB.toInt()
    const val ACCENT_TEXT = 0xFFB4ABFF.toInt()
    const val GOOD = 0xFF86EFAC.toInt()
    const val WARN = 0xFFFCD34D.toInt()
    const val DANGER = 0xFF9F1239.toInt()
}

internal fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

internal fun Context.surface(fill: Int, stroke: Int = 0, radius: Int = 14) = GradientDrawable().apply {
    cornerRadius = dp(radius).toFloat()
    setColor(fill)
    if (stroke != 0) setStroke(dp(1), stroke)
}

internal fun Context.text(value: CharSequence, size: Float = 15f, color: Int = Palette.TEXT, bold: Boolean = false) =
    TextView(this).apply {
        text = value
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(color)
        setLineSpacing(0f, 1.15f)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

internal fun Context.heading(value: String, size: Float = 18f) = text(value, size, Palette.TEXT, bold = true).apply {
    if (Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
}

internal fun Context.button(label: String, primary: Boolean = false, fill: Int? = null, onClick: () -> Unit) =
    Button(this).apply {
        text = label
        isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setTextColor(Palette.TEXT)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        stateListAnimator = null
        minHeight = dp(48)
        minimumHeight = dp(48)
        minWidth = dp(48)
        minimumWidth = dp(48)
        gravity = Gravity.CENTER
        setPadding(dp(14), dp(8), dp(14), dp(8))
        val bg = surface(fill ?: if (primary) Palette.ACCENT else Palette.RAISED, radius = 12)
        background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), bg, null)
        setOnClickListener { onClick() }
    }

internal fun Context.column(gap: Int = 0) = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    if (gap > 0) {
        dividerDrawable = GradientDrawable().apply { setSize(0, dp(gap)) }
        showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
    }
}

internal fun Context.row(gap: Int = 8) = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    dividerDrawable = GradientDrawable().apply { setSize(dp(gap), 0) }
    showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
}

internal fun Context.card(title: String? = null) = column(10).apply {
    background = surface(Palette.CARD, Palette.BORDER)
    setPadding(dp(16), dp(16), dp(16), dp(16))
    if (title != null) addView(heading(title))
}

internal fun LinearLayout.addFull(v: View) =
    addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

internal fun LinearLayout.addWeighted(v: View) =
    addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

/** Keeps content clear of the status and navigation bars on edge-to-edge Android. */
internal fun View.applySystemInsets() {
    setOnApplyWindowInsetsListener { v, insets ->
        if (Build.VERSION.SDK_INT >= 30) {
            val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime() or WindowInsets.Type.displayCutout())
            v.setPadding(i.left, i.top, i.right, i.bottom)
        } else {
            @Suppress("DEPRECATION")
            v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
        }
        insets
    }
}

internal fun Context.currentPosture(hand: HandMode) = PostureProfile(
    if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) Orientation.LANDSCAPE else Orientation.PORTRAIT,
    hand
)

internal fun HandMode.label() = when (this) {
    HandMode.TWO_THUMB -> "Two thumbs"
    HandMode.ONE_HAND_LEFT -> "Left hand"
    HandMode.ONE_HAND_RIGHT -> "Right hand"
}

internal fun Aggressiveness.label() = when (this) {
    Aggressiveness.OFF -> "Off"
    Aggressiveness.CONSERVATIVE -> "Gentle"
    Aggressiveness.BALANCED -> "Balanced"
    Aggressiveness.AGGRESSIVE -> "Strong"
}
