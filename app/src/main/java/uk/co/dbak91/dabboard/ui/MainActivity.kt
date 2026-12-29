package uk.co.dbak91.dabboard.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import android.view.inputmethod.InputMethodManager
import uk.co.dbak91.dabboard.R
import uk.co.dbak91.dabboard.engine.benchmark.TypingBenchmarkHarness
import uk.co.dbak91.dabboard.engine.learning.LearningEvidence
import uk.co.dbak91.dabboard.engine.learning.SettleState
import uk.co.dbak91.dabboard.engine.model.Aggressiveness
import uk.co.dbak91.dabboard.engine.model.HandMode
import uk.co.dbak91.dabboard.engine.training.CalibrationMode
import uk.co.dbak91.dabboard.engine.training.TrainingStage
import uk.co.dbak91.dabboard.storage.DabBoardRuntime
import uk.co.dbak91.dabboard.storage.HoldSymbolStyle
import uk.co.dbak91.dabboard.storage.SpaceBarLayout
import uk.co.dbak91.dabboard.storage.UserKeyboardSettings
import java.util.Locale
import java.util.concurrent.Executors

/** Home screen laid out as the setup and ongoing-training workflow. */
class MainActivity : Activity() {

    private lateinit var runtime: DabBoardRuntime
    private lateinit var setupStatus: TextView
    private lateinit var setupAction: Button
    private lateinit var trainStatus: TextView
    private lateinit var coverage: ProgressBar
    private lateinit var trainAction: Button
    private lateinit var learnStatus: TextView
    private lateinit var wordsStatus: TextView
    private lateinit var learnSwitch: Switch
    private lateinit var handButton: Button
    private lateinit var spaceButton: Button
    private lateinit var lookStatus: TextView
    private lateinit var lightButton: Button
    private lateinit var darkButton: Button
    private lateinit var incognitoSwitch: Switch
    private val benchExecutor = Executors.newSingleThreadExecutor()
    private val refreshLearning = Runnable { if (!isDestroyed) refresh() }

    private val s: UserKeyboardSettings get() = runtime.settings

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runtime = DabBoardRuntime.get(applicationContext)

        val root = column(14).apply { setPadding(dp(16), dp(16), dp(16), dp(32)) }

        val hero = row(12)
        hero.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_dabboard_circle)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(52), dp(52)))
        val titles = column()
        titles.addView(heading("SweetKey Trainer", 24f))
        titles.addView(text("A UK keyboard that learns where you tap each key. Everything stays on this phone.", 14f, Palette.MUTED))
        hero.addWeighted(titles)
        root.addFull(hero)

        val setup = card("1. Turn on the keyboard")
        setupStatus = text("", 15f, Palette.MUTED)
        setup.addFull(setupStatus)
        setupAction = button("", primary = true) {}
        setup.addFull(setupAction)
        root.addFull(setup)

        val look = card("2. Light or dark keyboard")
        lookStatus = text("", 15f, Palette.MUTED)
        look.addFull(lookStatus)
        val themes = row(8)
        lightButton = button("Light") { setKeyboardTheme(false) }
        darkButton = button("Dark") { setKeyboardTheme(true) }
        themes.addWeighted(lightButton)
        themes.addWeighted(darkButton)
        look.addFull(themes)
        refreshTheme()
        root.addFull(look)

        val train = card("3. Train your sweet spots")
        train.addFull(text("Type a few short phrases the way you normally do. You can stop at any moment and carry on later.", 15f, Palette.MUTED))
        trainStatus = text("")
        train.addFull(trainStatus)
        coverage = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(Palette.ACCENT_TEXT)
            contentDescription = "Sweet-spot coverage"
        }
        train.addFull(coverage)
        trainAction = button("Start training", primary = true) {
            val engine = runtime.trainingEngine
            launchTraining(if (engine.hasActiveResumableSession()) engine.activeSessionMode!! else CalibrationMode.OPEN_TRAINING)
        }
        train.addFull(trainAction)
        train.addFull(button("Other ways to train") { chooseTraining() })
        train.addFull(button("My sweet spots") {
            startActivity(Intent(this, CalibrationInspectorActivity::class.java))
        })
        root.addFull(train)

        val learn = card("4. Learn from everyday typing")
        learn.addFull(text("SweetKey Trainer watches the words you keep, the suggestions you pick and the mistakes you fix, including ones you go back and change later. It also learns where you press Shift, Delete, Space and the other keys.", 15f, Palette.MUTED))
        learnSwitch = switch("Everyday learning", !s.pauseLearning) {
            s.pauseLearning = !it
            runtime.saveSettings()
            refresh()
        }
        learn.addFull(learnSwitch)
        learnStatus = text("", 14f, Palette.MUTED)
        learn.addFull(learnStatus)
        wordsStatus = text("", 14f, Palette.MUTED)
        learn.addFull(wordsStatus)
        learn.addFull(button("My words and slang") {
            startActivity(Intent(this, CalibrationInspectorActivity::class.java)
                .putExtra(CalibrationInspectorActivity.EXTRA_WORDS, true))
        })
        root.addFull(learn)

        val tryIt = card("5. Try it out")
        tryIt.addFull(field("Type a message here", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE).apply {
            minLines = 2
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(e: Editable?) {
                    removeCallbacks(refreshLearning)
                    postDelayed(refreshLearning, 2000)
                }
            })
        })
        tryIt.addFull(field("Private field: nothing is learned here", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD))
        root.addFull(tryIt)

        val layoutCard = collapsible(root, "Layout and correction")
        layoutCard.addFull(button("Keyboard and key size") {
            startActivity(Intent(this, BoardSizeActivity::class.java))
        })
        layoutCard.addFull(text("Changing sizes will likely reset your sweet-spot training.", 13f, Palette.WARN))
        spaceButton = button("Space bar: ${s.spaceBar.label}") {
            choose("Space bar", SpaceBarLayout.entries, s.spaceBar, { it.label }) {
                s.spaceBar = it
                runtime.saveSettings()
                refresh()
            }
        }
        layoutCard.addFull(spaceButton)
        layoutCard.addFull(text("Longer space bars move hyphen to a hold on the comma key and apostrophe to a hold on the full stop key. Your sweet spots are kept.", 13f, Palette.MUTED))
        handButton = button("Typing posture: ${s.handMode.label()}") {
            choose("Typing posture", HandMode.entries, s.handMode, { it.label() }) {
                s.handMode = it
                runtime.saveSettings()
                refresh()
            }
        }
        layoutCard.addFull(handButton)
        lateinit var autoButton: Button
        autoButton = button("Autocorrect: ${s.aggressiveness.label()}") {
            choose("Autocorrect", Aggressiveness.entries, s.aggressiveness, { it.label() }) {
                s.aggressiveness = it
                autoButton.text = "Autocorrect: ${it.label()}"
                runtime.saveSettings()
            }
        }
        layoutCard.addFull(autoButton)
        layoutCard.addFull(toggle("Use your learned area for each key", s.directSpatialKeys) { s.directSpatialKeys = it })
        lateinit var holdButton: Button
        holdButton = button("Hold symbols on keys: ${s.holdSymbols.label}") {
            choose("Hold symbols on keys", HoldSymbolStyle.entries, s.holdSymbols, { it.label }) {
                s.holdSymbols = it
                holdButton.text = "Hold symbols on keys: ${it.label}"
                runtime.saveSettings()
            }
        }
        layoutCard.addFull(holdButton)
        layoutCard.addFull(text("These small symbols show what a key gives when held. Hiding them keeps the keyboard clean, and holding keys still works from memory. They are not shown with larger labels.", 13f, Palette.MUTED))
        layoutCard.addFull(toggle("Vibrate on key press", s.hapticFeedback) { s.hapticFeedback = it })
        layoutCard.addFull(toggle("Show sweet spots on the keyboard", s.showSpatialOverlayOnKeys) { s.showSpatialOverlayOnKeys = it })
        layoutCard.addFull(toggle("Show sweet spots during training", s.showTrainingFeedback) { s.showTrainingFeedback = it })

        val access = collapsible(root, "Accessibility")
        access.addFull(text("Screen readers and switch access can use every key. Hold Space to switch keyboards.", 14f, Palette.MUTED))
        access.addFull(toggle("High-contrast keyboard", s.highContrast) { s.highContrast = it; refreshTheme() })
        access.addFull(toggle("Larger key labels", s.largeLabels) { s.largeLabels = it })
        access.addFull(toggle("Ignore accidental double taps", s.debounceTaps) { s.debounceTaps = it })
        access.addFull(toggle("Type as soon as a key is touched", s.typeOnPress) { s.typeOnPress = it })
        access.addFull(toggle("Longer hold for extra characters", s.slowLongPress) { s.slowLongPress = it })
        access.addFull(toggle("Repeat delete while held", s.keyRepeat) { s.keyRepeat = it })

        val privacy = collapsible(root, "Privacy and data")
        privacy.addFull(text("SweetKey Trainer has no internet access. Password fields are never learned from, and clipboard history is kept only in memory.", 14f, Palette.MUTED))
        incognitoSwitch = toggle("Incognito: pause learning and clipboard", s.incognitoMode) { s.incognitoMode = it; refresh() }
        privacy.addFull(incognitoSwitch)
        privacy.addFull(button("Erase all learned data", fill = Palette.DANGER) {
            AlertDialog.Builder(this)
                .setTitle("Erase all learned data?")
                .setMessage("This deletes your sweet spots, personal words and training history from this phone.")
                .setPositiveButton("Erase") { _, _ ->
                    runtime.resetAllPersonalData()
                    refresh()
                    Toast.makeText(this, "Learned data erased", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Cancel", null)
                .show()
        })

        val diag = collapsible(root, "Diagnostics")
        val output = text("Runs a simulated typist through the engine on this phone.", 12f, Palette.MUTED).apply { typeface = Typeface.MONOSPACE }
        lateinit var run: Button
        run = button("Run simulated benchmark") {
            run.isEnabled = false
            output.text = "Running…"
            benchExecutor.execute {
                val reports = TypingBenchmarkHarness(runtime.lexicon, runtime.trigramModel, runtime.neuralModel, runtime.trainingEngine.prompts)
                    .runFullComparisonSuite()
                val report = reports.joinToString("\n\n") { r ->
                    String.format(Locale.UK, "%s\nWord errors %.1f%% · Key hits %.1f%%\nP50 %.2f ms · P95 %.2f ms",
                        r.systemName, r.wordErrorRate * 100, r.calibratedKeyHitAccuracy * 100, r.p50LatencyMs, r.p95LatencyMs)
                }
                runOnUiThread { output.text = report; run.isEnabled = true }
            }
        }
        diag.addFull(run)
        diag.addFull(output)

        val scroll = ScrollView(this).apply { addView(root) }
        val frame = LinearLayout(this).apply {
            setBackgroundColor(Palette.BG)
            addView(scroll, LinearLayout.LayoutParams(-1, -1))
            applySystemInsets()
        }
        setContentView(frame)
    }

    override fun onResume() {
        super.onResume()
        runtime.onSessionLearned = { runOnUiThread(refreshLearning) }
        refresh()
    }

    override fun onPause() {
        runtime.onSessionLearned = null
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) refresh()
    }

    override fun onDestroy() {
        benchExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun refresh() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        val enabled = imm?.enabledInputMethodList?.any { it.packageName == packageName } == true
        val active = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD).orEmpty()
            .startsWith("$packageName/")
        when {
            active -> {
                setupStatus.text = "SweetKey Trainer is your keyboard."
                setupStatus.setTextColor(Palette.GOOD)
                setupAction.visibility = View.GONE
            }
            enabled -> {
                setupStatus.text = "SweetKey Trainer is on. Choose it as your keyboard next."
                setupStatus.setTextColor(Palette.WARN)
                setupAction.visibility = View.VISIBLE
                setupAction.text = "Choose SweetKey Trainer"
                setupAction.setOnClickListener { imm?.showInputMethodPicker() }
            }
            else -> {
                setupStatus.text = "Allow SweetKey Trainer in Android's keyboard settings, then come back here."
                setupStatus.setTextColor(Palette.MUTED)
                setupAction.visibility = View.VISIBLE
                setupAction.text = "Open keyboard settings"
                setupAction.setOnClickListener { startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) }
            }
        }

        val cal = runtime.spatialCalibrator
        val posture = currentPosture(s.handMode)
        coverage.progress = (cal.coverageProgress(posture) * 100).toInt()
        trainStatus.text = if (cal.totalConfirmedObservations == 0) "Not trained yet."
        else "${coverage.progress}% trained · ${cal.coveredLetterCount(posture)} of 26 keys ready for ${s.handMode.label().lowercase()} · ${cal.totalConfirmedObservations} taps learned"
        trainAction.text = when {
            runtime.trainingEngine.hasActiveResumableSession() -> "Continue training"
            cal.totalConfirmedObservations > 0 -> "Train more"
            else -> "Start training"
        }

        learnSwitch.isChecked = !s.pauseLearning
        incognitoSwitch.isChecked = s.incognitoMode
        handButton.text = "Typing posture: ${s.handMode.label()}"
        spaceButton.text = "Space bar: ${s.spaceBar.label}"

        val summary = runtime.correctionStateMachine.evidenceSummary()
        val everyday = summary.filter { it.key != LearningEvidence.GUIDED_TRAINING && it.value > 0 }
        val waiting = runtime.correctionStateMachine.getRecentSpans().count { it.settle == SettleState.PENDING }
        val lines = everyday.map { "${it.key.label}: ${it.value} taps" }.toMutableList()
        if (waiting > 0) lines.add("$waiting ${if (waiting == 1) "word" else "words"} will be learned when you close the keyboard")
        learnStatus.text = when {
            s.incognitoMode -> "Incognito is on, so nothing new is being learned."
            s.pauseLearning -> "Paused. Your existing sweet spots are kept."
            lines.isEmpty() -> "No everyday taps learned yet."
            else -> lines.joinToString("\n")
        }
        val terms = runtime.personalProfile.getTrustedPersonalWords()
            .filter { !runtime.lexicon.contains(it.lowerWord) || runtime.personalProfile.isUserProtectedWord(it.lowerWord) }
        wordsStatus.text = if (terms.isEmpty()) "Slang and your own spellings, like \"inabit\", are learned as you use them. Hold the word you typed in the suggestion bar to save it straight away."
        else "Your words: " + terms.take(6).joinToString(", ") { it.canonicalWord } +
            if (terms.size > 6) " and ${terms.size - 6} more" else ""
    }

    private fun setKeyboardTheme(dark: Boolean) {
        s.darkTheme = dark
        runtime.saveSettings()
        refreshTheme()
    }

    private fun refreshTheme() {
        lookStatus.text = if (s.highContrast) "The high-contrast keyboard is on under Accessibility and takes over from this choice."
        else "Changes the keyboard you type on. This screen stays the same."
        for ((b, dark) in listOf(lightButton to false, darkButton to true)) {
            val on = s.darkTheme == dark
            val name = if (dark) "Dark" else "Light"
            b.text = if (on) "✓ $name" else name
            b.background = surface(if (on) Palette.ACCENT else Palette.RAISED, Palette.BORDER, 12)
            b.setTextColor(if (on) android.graphics.Color.WHITE else Palette.TEXT)
            b.isSelected = on
            b.contentDescription = "$name keyboard" + if (on) ", selected" else ""
        }
    }

    private fun chooseTraining() {
        val options = listOf<Pair<String, () -> Unit>>(
            "Stop-any-time training" to {
                runtime.trainingEngine.posture = currentPosture(s.handMode)
                runtime.trainingEngine.startSession(CalibrationMode.OPEN_TRAINING)
                launchTraining(CalibrationMode.OPEN_TRAINING)
            },
            "Quick set (16 prompts)" to { launchTraining(CalibrationMode.QUICK_CALIBRATION) },
            "Full course (56 prompts)" to { launchTraining(CalibrationMode.FULL_CALIBRATION) },
            "Daily mix (12 prompts)" to { launchTraining(CalibrationMode.DAILY_CHALLENGE) },
            "Free typing" to { launchTraining(CalibrationMode.FREE_TYPING) },
            "Practise one stage" to {
                val stages = TrainingStage.entries
                AlertDialog.Builder(this).setTitle("Choose a stage")
                    .setItems(stages.map { it.title }.toTypedArray()) { _, i -> launchTraining(CalibrationMode.STAGE_PRACTICE, stages[i]) }
                    .show()
            }
        )
        AlertDialog.Builder(this).setTitle("Ways to train")
            .setItems(options.map { it.first }.toTypedArray()) { _, i -> options[i].second() }
            .show()
    }

    private fun launchTraining(mode: CalibrationMode, stage: TrainingStage? = null) {
        runtime.trainingEngine.posture = currentPosture(s.handMode)
        startActivity(Intent(this, TrainingWizardActivity::class.java).apply {
            putExtra(TrainingWizardActivity.EXTRA_MODE, mode.name)
            if (stage != null) putExtra(TrainingWizardActivity.EXTRA_STAGE, stage.name)
        })
    }

    private fun <T> choose(title: String, items: List<T>, current: T, label: (T) -> String, pick: (T) -> Unit) {
        AlertDialog.Builder(this).setTitle(title)
            .setSingleChoiceItems(items.map(label).toTypedArray(), items.indexOf(current)) { d, i -> pick(items[i]); d.dismiss() }
            .show()
    }

    private fun collapsible(root: LinearLayout, title: String): LinearLayout {
        val card = card()
        val body = column(8).apply { visibility = View.GONE }
        lateinit var header: Button
        header = button("$title  ▾", fill = Palette.CARD) {
            val open = body.visibility != View.VISIBLE
            body.visibility = if (open) View.VISIBLE else View.GONE
            header.text = "$title  ${if (open) "▴" else "▾"}"
            header.contentDescription = "$title, ${if (open) "expanded" else "collapsed"}"
        }.apply {
            gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
            contentDescription = "$title, collapsed"
        }
        card.setPadding(dp(16), dp(6), dp(16), dp(6))
        card.addFull(header)
        body.setPadding(0, 0, 0, dp(10))
        card.addFull(body)
        root.addFull(card)
        return body
    }

    private fun field(hintText: String, type: Int) = EditText(this).apply {
        hint = hintText
        inputType = type
        typeface = Typeface.DEFAULT
        setTextColor(Palette.TEXT)
        setHintTextColor(Palette.MUTED)
        background = surface(Palette.BG, Palette.BORDER, 10)
        setPadding(dp(12), dp(12), dp(12), dp(12))
    }

    private fun switch(label: String, checked: Boolean, onChange: (Boolean) -> Unit) = Switch(this).apply {
        text = label
        isChecked = checked
        textSize = 15f
        setTextColor(Palette.TEXT)
        minHeight = dp(48)
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        thumbTintList = ColorStateList(states, intArrayOf(Palette.ACCENT_TEXT, Palette.MUTED))
        trackTintList = ColorStateList(states, intArrayOf(Palette.ACCENT, Palette.BORDER))
        setOnCheckedChangeListener { _, on -> onChange(on) }
    }

    private fun toggle(label: String, checked: Boolean, set: (Boolean) -> Unit) = switch(label, checked) {
        set(it)
        runtime.saveSettings()
    }
}
