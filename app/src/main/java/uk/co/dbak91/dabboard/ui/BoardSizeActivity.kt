package uk.co.dbak91.dabboard.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Toast
import uk.co.dbak91.dabboard.engine.spatial.PersonalSpatialCalibrator
import uk.co.dbak91.dabboard.ime.view.DabKeyboardView
import uk.co.dbak91.dabboard.storage.BoardSize
import uk.co.dbak91.dabboard.storage.DabBoardRuntime
import uk.co.dbak91.dabboard.storage.SpaceBarLayout

/** Live editor for the keyboard and key sizes. */
class BoardSizeActivity : Activity() {
    private lateinit var runtime: DabBoardRuntime
    private lateinit var preview: DabKeyboardView
    private lateinit var original: BoardSize
    private var draft = BoardSize()
    private val sliders = ArrayList<Pair<SeekBar, (BoardSize) -> Int>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runtime = DabBoardRuntime.get(applicationContext)
        original = runtime.boardSize()
        draft = original

        val controls = column(10).apply { setPadding(dp(16), dp(16), dp(16), dp(16)) }
        controls.addFull(heading("Keyboard and key size", 20f))
        controls.addFull(text("Changing the size or position of the keys usually means starting your sweet-spot training again. Your words are kept.", 14f, Palette.WARN))

        lateinit var spaceButton: android.widget.Button
        spaceButton = button("Space bar: ${draft.spaceBar.label}") {
            val options = SpaceBarLayout.entries
            AlertDialog.Builder(this).setTitle("Space bar")
                .setSingleChoiceItems(options.map { it.label }.toTypedArray(), options.indexOf(draft.spaceBar)) { d, i ->
                    draft = draft.copy(spaceBar = options[i])
                    spaceButton.text = "Space bar: ${draft.spaceBar.label}"
                    preview.applyBoardSize(draft)
                    d.dismiss()
                }
                .show()
        }
        controls.addFull(spaceButton)

        slider(controls, "Keyboard height", BoardSize.HEIGHT, { it.height }) { s, v -> s.copy(height = v) }
        slider(controls, "Keyboard width", BoardSize.WIDTH, { it.width }) { s, v -> s.copy(width = v) }
        slider(controls, "Key size", BoardSize.KEY, { it.key }) { s, v -> s.copy(key = v) }
        slider(controls, "Label size", BoardSize.LABEL, { it.label }) { s, v -> s.copy(label = v) }
        slider(controls, "Space below keyboard", BoardSize.BOTTOM, { it.bottomGap }, " dp") { s, v -> s.copy(bottomGap = v) }
        slider(controls, "Left to right position", BoardSize.POSITION, { it.position }) { s, v -> s.copy(position = v) }

        val actions = row()
        actions.addWeighted(button("Cancel") { finish() })
        actions.addWeighted(button("Defaults") {
            draft = BoardSize()
            spaceButton.text = "Space bar: ${draft.spaceBar.label}"
            sliders.forEach { (bar, get) -> bar.progress = get(draft) }
            preview.applyBoardSize(draft)
        })
        actions.addWeighted(button("Apply", primary = true) { confirm() })
        actions.setPadding(dp(16), dp(8), dp(16), dp(8))

        preview = DabKeyboardView(this, PersonalSpatialCalibrator()).apply {
            applySettings(runtime.settings.copy(showSpatialOverlayOnKeys = false))
            isEnabled = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        val frame = object : FrameLayout(this) {
            override fun dispatchTouchEvent(ev: android.view.MotionEvent?) = true
        }.apply { addView(preview) }
        setContentView(column().apply {
            setBackgroundColor(Palette.BG)
            addView(ScrollView(this@BoardSizeActivity).apply { addView(controls) }, LinearLayout.LayoutParams(-1, 0, 1f))
            addFull(actions)
            addFull(frame)
            applySystemInsets()
        })
    }

    private fun confirm() {
        if (draft == original) return finish()
        val losesTraining = draft.movesKeys(original) && runtime.spatialCalibrator.totalConfirmedObservations > 0
        if (!losesTraining) return save(false)
        AlertDialog.Builder(this)
            .setTitle("Reset your sweet spots?")
            .setMessage("Your fingers will land in different places on the new keyboard, so resetting training is recommended. You can keep and scale your current sweet spots instead, but typing may be less accurate.")
            .setPositiveButton("Reset and apply") { _, _ -> save(true) }
            .setNeutralButton("Keep scaled") { _, _ -> save(false) }
            .setNegativeButton("Go back", null)
            .show()
    }

    private fun save(reset: Boolean) {
        runtime.applyBoardSize(draft, reset)
        Toast.makeText(this, if (reset) "Size saved and training reset" else "Size saved", Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun slider(
        parent: LinearLayout, label: String, range: IntRange, get: (BoardSize) -> Int,
        unit: String = "%", set: (BoardSize, Int) -> BoardSize
    ) {
        val title = text("$label: ${get(draft)}$unit")
        val bar = SeekBar(this).apply {
            min = range.first
            max = range.last
            progress = get(draft)
            contentDescription = label
            minimumHeight = dp(40)
            progressTintList = ColorStateList.valueOf(Palette.ACCENT_TEXT)
            thumbTintList = ColorStateList.valueOf(Palette.ACCENT_TEXT)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    title.text = "$label: $p$unit"
                    if (fromUser) {
                        draft = set(draft, p)
                        preview.applyBoardSize(draft)
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        sliders.add(bar to get)
        parent.addFull(title)
        parent.addFull(bar)
    }
}
