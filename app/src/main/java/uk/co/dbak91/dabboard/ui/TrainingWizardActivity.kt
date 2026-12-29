package uk.co.dbak91.dabboard.ui

import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.UnderlineSpan
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import uk.co.dbak91.dabboard.engine.learning.CorrectionStateMachine
import uk.co.dbak91.dabboard.engine.learning.PersonalLanguageProfile
import uk.co.dbak91.dabboard.engine.model.HandMode
import uk.co.dbak91.dabboard.engine.model.SuggestionCandidate
import uk.co.dbak91.dabboard.engine.model.TapEvent
import uk.co.dbak91.dabboard.engine.nlp.HybridTypingDecoder
import uk.co.dbak91.dabboard.engine.training.CalibrationMode
import uk.co.dbak91.dabboard.engine.training.GuidedPromptSession
import uk.co.dbak91.dabboard.engine.training.TrainingPrompt
import uk.co.dbak91.dabboard.engine.training.TrainingStage
import uk.co.dbak91.dabboard.ime.view.DabKeyboardView
import uk.co.dbak91.dabboard.ime.view.SuggestionStripView
import uk.co.dbak91.dabboard.storage.DabBoardRuntime

/**
 * Sweet-spot training. Guided prompts accept every tap without corrections. Progress is
 * saved whenever the user stops or leaves, even part-way through a word.
 */
class TrainingWizardActivity : Activity(), DabKeyboardView.KeyActionListener, SuggestionStripView.Listener {

    companion object {
        const val EXTRA_MODE = "calibration_mode"
        const val EXTRA_STAGE = "training_stage"
    }

    private lateinit var runtime: DabBoardRuntime
    private lateinit var keyboard: DabKeyboardView
    private lateinit var strip: SuggestionStripView
    private lateinit var board: LinearLayout
    private lateinit var meta: TextView
    private lateinit var coverageBar: ProgressBar
    private lateinit var coverageLabel: TextView
    private lateinit var promptView: TextView
    private lateinit var status: TextView
    private lateinit var trainingPane: LinearLayout
    private lateinit var summaryPane: LinearLayout
    private lateinit var summaryText: TextView
    private lateinit var skipButton: Button
    private lateinit var topBar: LinearLayout

    private var guided: GuidedPromptSession? = null
    private var promptStart = 0L
    private var accounted = 0
    private var sessionTouches = 0
    private var sessionPrompts = 0
    private var rawHits = 0
    private var calibratedHits = 0
    private var evaluated = 0
    private var stopped = false

    // Free typing uses a private profile so practice words don't leak into the user dictionary.
    private val freeText = StringBuilder()
    private val freeTaps = ArrayList<TapEvent>()
    private val guidedTaps = ArrayList<TapEvent>()
    private val freeDeleted = ArrayList<Pair<Int, TapEvent>>()
    private lateinit var freeLearner: CorrectionStateMachine
    private lateinit var freeDecoder: HybridTypingDecoder
    private lateinit var decoding: uk.co.dbak91.dabboard.ime.AsyncDecoder
    private var freeBefore = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runtime = DabBoardRuntime.get(applicationContext)
        val freeProfile = PersonalLanguageProfile()
        freeLearner = CorrectionStateMachine(freeProfile, runtime.spatialCalibrator, runtime.lexicon)
        freeDecoder = HybridTypingDecoder(runtime.lexicon, runtime.spatialCalibrator, runtime.personalProfile,
            freeLearner, runtime.trigramModel, runtime.neuralModel).apply { aggressiveness = runtime.settings.aggressiveness }
        decoding = uk.co.dbak91.dabboard.ime.AsyncDecoder(freeDecoder, neural = false)

        val root = column().apply { setBackgroundColor(Palette.BG) }
        val frame = LinearLayout(this).apply {
            setBackgroundColor(Palette.BG)
            addView(root, LinearLayout.LayoutParams(-1, -1))
            // The bottom inset belongs to the keyboard so it sits exactly where the system keyboard does.
            setOnApplyWindowInsetsListener { v, insets ->
                val i = if (Build.VERSION.SDK_INT >= 30) {
                    insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                        .let { intArrayOf(it.left, it.top, it.right, it.bottom) }
                } else {
                    @Suppress("DEPRECATION")
                    intArrayOf(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                        insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
                }
                bottomInset = i[3]
                v.setPadding(i[0], i[1], i[2], 0)
                placeBoard()
                insets
            }
        }

        val top = row().apply { setPadding(dp(12), dp(8), dp(12), dp(8)) }
        top.addView(button("Stop and save", primary = true) { stop() })
        meta = text("", 14f, Palette.MUTED).apply { gravity = android.view.Gravity.CENTER }
        top.addWeighted(meta)
        skipButton = button("Skip") { skip() }
        top.addView(skipButton)
        topBar = top
        root.addFull(top)

        val body = column(12).apply { setPadding(dp(16), dp(4), dp(16), dp(12)) }
        trainingPane = column(12)
        coverageLabel = text("", 14f, Palette.ACCENT_TEXT, bold = true)
        coverageBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(Palette.ACCENT_TEXT)
            contentDescription = "Sweet-spot coverage"
        }
        trainingPane.addFull(coverageLabel)
        trainingPane.addFull(coverageBar)
        promptView = text("", if (runtime.settings.largeLabels) 28f else 23f).apply {
            background = surface(Palette.CARD, Palette.BORDER)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            minHeight = dp(96)
        }
        trainingPane.addFull(promptView)
        status = text("", 14f, Palette.MUTED)
        trainingPane.addFull(status)
        body.addFull(trainingPane)

        summaryPane = column(12).apply { visibility = View.GONE }
        summaryPane.addFull(heading("Training saved", 22f))
        summaryText = text("", 16f, Palette.MUTED)
        summaryPane.addFull(summaryText)
        summaryPane.addFull(button("See my sweet spots", primary = true) {
            startActivity(Intent(this, CalibrationInspectorActivity::class.java))
            finish()
        })
        summaryPane.addFull(button("Keep training") { resumeTraining() })
        summaryPane.addFull(button("Done") { finish() })
        body.addFull(summaryPane)

        root.addView(ScrollView(this).apply { addView(body) }, LinearLayout.LayoutParams(-1, 0, 1f))

        val settings = runtime.settings
        strip = SuggestionStripView(this).apply { listener = this@TrainingWizardActivity }
        styleStrip()
        keyboard = DabKeyboardView(this, runtime.spatialCalibrator).apply {
            actionListener = this@TrainingWizardActivity
            clipboardItemsProvider = { runtime.getClipboardItems() }
            applySettings(settings)
            showSpatialOverlay = settings.showTrainingFeedback || settings.showSpatialOverlayOnKeys
        }
        board = column().apply {
            setBackgroundColor(if (settings.highContrast) android.graphics.Color.BLACK
                else if (settings.darkTheme) 0xFF0B1120.toInt() else 0xFFCBD5E1.toInt())
            addFull(strip)
            addFull(keyboard)
        }
        root.addFull(board)
        setContentView(frame)

        val engine = runtime.trainingEngine
        engine.posture = currentPosture(runtime.settings.handMode)
        val mode = intent.getStringExtra(EXTRA_MODE)?.let { runCatching { CalibrationMode.valueOf(it) }.getOrNull() }
            ?: engine.activeSessionMode?.takeIf { engine.hasActiveResumableSession() }
            ?: CalibrationMode.OPEN_TRAINING
        val stage = intent.getStringExtra(EXTRA_STAGE)?.let { runCatching { TrainingStage.valueOf(it) }.getOrNull() }
        if (stage != null || !engine.hasActiveResumableSession() || engine.activeSessionMode != mode) {
            engine.startSession(mode, stage)
        }
        loadPrompt()

        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT
            ) { back() }
        }
    }

    private var bottomInset = 0

    private fun placeBoard() {
        if (!::board.isInitialized) return
        val hidden = board.visibility == View.GONE
        board.setPadding(0, 0, 0, bottomInset)
        (board.parent as View).setPadding(0, 0, 0, if (hidden) bottomInset else 0)
    }

    private fun styleStrip() {
        val s = runtime.settings
        strip.applyTheme(s.darkTheme || s.highContrast, false, s.handMode)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = back()

    private fun back() {
        if (stopped || (sessionTouches == 0 && (guided?.position ?: 0) == 0 && freeText.isEmpty())) {
            saveProgress()
            finish()
        } else stop()
    }

    override fun onPause() {
        saveProgress()
        super.onPause()
    }

    override fun onDestroy() {
        decoding.shutdown()
        super.onDestroy()
    }

    private fun isFree(p: TrainingPrompt?) = p?.stage == TrainingStage.STAGE_G

    private fun loadPrompt() {
        val engine = runtime.trainingEngine
        val p = engine.currentPrompt()
        promptStart = System.currentTimeMillis()
        accounted = 0
        keyboard.shiftState = DabKeyboardView.ShiftState.LOWER
        keyboard.pageMode = DabKeyboardView.PageMode.LETTERS
        if (p == null) {
            guided = null
            stop()
            return
        }
        if (isFree(p)) {
            guided = null
            keyboard.guidedCapture = false
            freeText.clear()
            freeTaps.clear()
            freeDeleted.clear()
            freeBefore = runtime.spatialCalibrator.totalConfirmedObservations
            promptView.textSize = 18f
            status.text = "Type freely. Words you keep or correct train your sweet spots. Tap enter when done."
            renderFree()
        } else {
            keyboard.guidedCapture = true
            guidedTaps.clear()
            guided = GuidedPromptSession(p.targetText, runtime.spatialCalibrator, keyboard.spaceBar.hasPunctuationKeys)
            if (guided!!.target.isEmpty()) {
                engine.skipCurrentPrompt()
                loadPrompt()
                return
            }
            val am = getSystemService(ACCESSIBILITY_SERVICE) as? android.view.accessibility.AccessibilityManager
            status.text = if (am?.isTouchExplorationEnabled == true) {
                "Touch exploration can't train sweet spots. You can still try free typing from the home screen."
            } else if (sessionTouches == 0) {
                "Type this at your normal speed. Mistakes are fine: just keep going. Stop whenever you like."
            } else p.category
            renderGuided()
        }
        keyboard.invalidate()
        renderCoverage()
    }

    private fun renderGuided() {
        val g = guided ?: return
        val s = SpannableString(g.target)
        if (g.position > 0) s.setSpan(ForegroundColorSpan(Palette.ACCENT_TEXT), 0, g.position, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (g.position < s.length) {
            s.setSpan(UnderlineSpan(), g.position, g.position + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            s.setSpan(BackgroundColorSpan(Palette.RAISED), g.position, g.position + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        promptView.text = s
        promptView.contentDescription = "Type: ${g.target}"
        val context = CorrectionStateMachine.tokenize(g.typedSoFar.dropLast(guidedTaps.size.coerceAtMost(g.position)))
            .map { it.text }.takeLast(6)
        decoding.request(guidedTaps.toList(), keyboard.currentGeometry, context) { res ->
            strip.renderSuggestions(res.suggestions.map { it.copy(shouldAutoCommit = false) }, null, false)
        }
    }

    private fun renderCoverage() {
        val cal = runtime.spatialCalibrator
        val posture = keyboard.currentGeometry.posture
        val engine = runtime.trainingEngine
        engine.posture = posture
        coverageBar.progress = (cal.coverageProgress(posture) * 100).toInt()
        coverageLabel.text = "${coverageBar.progress}% trained · ${cal.coveredLetterCount(posture)} of 26 keys ready · ${runtime.settings.handMode.label()}"
        meta.text = if (engine.isOpenEnded) "$sessionTouches taps" else "${engine.activeQueueIndex + 1} / ${engine.queueSize}"
    }

    private fun account() {
        val g = guided
        val n = if (g != null) {
            g.flush()
            (g.learned - accounted).also { accounted = g.learned }
        } else {
            freeLearner.flushPending()
            val now = runtime.spatialCalibrator.totalConfirmedObservations
            (now - freeBefore).also { freeBefore = now }
        }
        if (n > 0) {
            sessionTouches += n
            runtime.trainingEngine.addSessionTouches(n)
            runtime.correctionStateMachine.recordGuidedEvidence(n)
        }
    }

    private fun saveProgress() {
        if (!stopped) account()
        runtime.persistLearningStateAsync()
    }

    private fun finishPrompt() {
        val p = runtime.trainingEngine.currentPrompt() ?: return
        if (isFree(p) && freeTaps.isNotEmpty()) commitFree(" ")
        account()
        val g = guided
        val elapsed = (System.currentTimeMillis() - promptStart).coerceAtLeast(300L)
        if (g != null) {
            rawHits += g.rawHits
            calibratedHits += g.calibratedHits
            evaluated += g.evaluated
            runtime.trainingEngine.completeCurrentPrompt(g.typedSoFar, g.rawHits, g.calibratedHits, g.evaluated, elapsed)
        } else {
            runtime.trainingEngine.completeCurrentPrompt(freeText.toString().trim(), 0, 0, 1, elapsed)
        }
        sessionPrompts++
        loadPrompt()
    }

    private fun skip() {
        account()
        runtime.trainingEngine.skipCurrentPrompt()
        loadPrompt()
    }

    private fun stop() {
        if (stopped) return finish()
        if (guided == null && freeTaps.isNotEmpty()) commitFree(" ")
        account()
        guided?.let { rawHits += it.rawHits; calibratedHits += it.calibratedHits; evaluated += it.evaluated }
        runtime.trainingEngine.stopSession()
        stopped = true
        decoding.cancel()
        runtime.persistLearningStateAsync()

        val cal = runtime.spatialCalibrator
        val posture = keyboard.currentGeometry.posture
        val lines = StringBuilder()
        lines.append("$sessionTouches new taps from $sessionPrompts finished prompts.\n")
        lines.append("Keyboard ${(cal.coverageProgress(posture) * 100).toInt()}% trained; ${cal.coveredLetterCount(posture)} of 26 keys ready.")
        if (evaluated >= 10 && calibratedHits != rawHits) {
            lines.append("\nOn these taps, fixed key boxes were right ${rawHits * 100 / evaluated}% of the time ")
            lines.append("and your learned key areas ${calibratedHits * 100 / evaluated}%.")
        }
        if (cal.coveredLetterCount(posture) < 26) {
            lines.append("\n\nNext time, training will focus on ")
            lines.append(runtime.trainingEngine.priorityKeys().joinToString(", ") { it.uppercaseChar().toString() })
            lines.append('.')
        }
        lines.append(if (runtime.settings.pauseLearning) "\n\nEveryday learning is paused." else "\n\nEveryday typing will keep refining these.")
        summaryText.text = lines
        trainingPane.visibility = View.GONE
        summaryPane.visibility = View.VISIBLE
        board.visibility = View.GONE
        placeBoard()
        topBar.visibility = View.GONE
    }

    private fun resumeTraining() {
        stopped = false
        sessionTouches = 0; sessionPrompts = 0; rawHits = 0; calibratedHits = 0; evaluated = 0
        val engine = runtime.trainingEngine
        if (!engine.hasActiveResumableSession()) engine.startSession(engine.activeSessionMode ?: CalibrationMode.OPEN_TRAINING)
        summaryPane.visibility = View.GONE
        trainingPane.visibility = View.VISIBLE
        board.visibility = View.VISIBLE
        placeBoard()
        topBar.visibility = View.VISIBLE
        loadPrompt()
    }

    // ---- Keyboard ----

    override fun onLetterOrWordTap(tap: TapEvent) {
        if (stopped) return
        val g = guided
        if (g == null) {
            freeTaps.add(tap)
            renderFree()
            return
        }
        if (!tap.hasSpatialData) return
        if (g.nextChar == ' ') guidedTaps.clear()
        guidedTaps.add(tap)
        g.onTap(tap, keyboard.currentGeometry)
        afterGuidedStep(g)
    }

    override fun onSpacePressed() {
        if (stopped) return
        val g = guided
        if (g == null) {
            commitFree(" ")
            return
        }
        if (g.nextChar == ' ') guidedTaps.clear()
        g.onSpace()
        afterGuidedStep(g)
    }

    private fun afterGuidedStep(g: GuidedPromptSession) {
        val typed = g.typedSoFar.substringAfterLast(' ').length
        while (guidedTaps.size > typed) guidedTaps.removeAt(guidedTaps.lastIndex)
        if (g.lostStep) {
            // Restart this prompt without learning from mismatched taps.
            account()
            loadPrompt()
            status.text = "That got out of step, so here is the prompt again from the start."
            return
        }
        if (g.isComplete) {
            finishPrompt()
            return
        }
        renderGuided()
        if (g.learned > accounted) {
            account()
            renderCoverage()
        }
    }

    override fun onLiteralSymbol(text: String) {
        if (stopped) return
        if (guided == null) return commitFree(text)
        keyboard.pageMode = DabKeyboardView.PageMode.LETTERS
        Toast.makeText(this, "Just type the letters shown", Toast.LENGTH_SHORT).show()
    }

    override fun onBackspacePressed() {
        if (stopped) return
        val g = guided
        if (g != null) {
            g.undo()
            val typed = g.typedSoFar.substringAfterLast(' ').length
            while (guidedTaps.size > typed) guidedTaps.removeAt(guidedTaps.lastIndex)
            renderGuided()
            return
        }
        if (freeTaps.isNotEmpty()) {
            freeDeleted.add(freeTaps.lastIndex to freeTaps.removeAt(freeTaps.lastIndex))
        } else if (freeText.isNotEmpty()) {
            freeText.setLength(freeText.length - 1)
        }
        renderFree()
    }

    override fun onEnterPressed() {
        if (stopped) return
        val g = guided
        if (g != null) {
            if (g.position == 0) return
            account()
            loadPrompt()
            return
        }
        if (freeText.isEmpty() && freeTaps.isEmpty()) {
            Toast.makeText(this, "Type something first, or tap Skip", Toast.LENGTH_SHORT).show()
            return
        }
        finishPrompt()
    }

    override fun onHandModeChanged(newMode: HandMode) {
        if (!stopped) account()
        runtime.settings.handMode = newMode
        runtime.saveSettings()
        keyboard.handMode = newMode
        styleStrip()
        runtime.trainingEngine.posture = keyboard.currentGeometry.posture
        loadPrompt()
    }

    override fun onClearClipboardRequested() = runtime.clearClipboard()

    // ---- Free typing ----

    private fun freeContext() = CorrectionStateMachine.tokenize(freeText.toString()).map { it.text }.takeLast(6)
    private fun freeLiteral() = String(CharArray(freeTaps.size) { freeTaps[it].displayChar })

    private fun commitFree(trailing: String, chosen: String? = null) {
        if (freeTaps.isNotEmpty()) {
            val ctx = freeContext()
            val lit = freeLiteral()
            val res = decoding.latestNow()?.takeIf { it.literalTyped == lit }
                ?: freeDecoder.decodeActiveWord(freeTaps, keyboard.currentGeometry, ctx, false)
            val word = chosen ?: res.autoCommitCandidate?.word ?: lit
            freeLearner.onWordCommitted(lit, word, ctx.lastOrNull(), freeTaps.toList(), keyboard.currentGeometry,
                wasAutoCorrected = chosen == null && word != lit, wasSuggestionChipTapped = chosen != null,
                wereSuggestionsShown = true, retypes = freeDeleted.filter { it.first < freeTaps.size }.reversed())
            freeText.append(word)
            freeTaps.clear()
        }
        freeDeleted.clear()
        freeText.append(trailing)
        renderFree()
    }

    private fun renderFree() {
        val p = runtime.trainingEngine.currentPrompt() ?: return
        val typed = freeText.toString() + freeLiteral()
        promptView.contentDescription = null
        promptView.text = if (typed.isEmpty()) p.targetText else typed
        decoding.request(freeTaps.toList(), keyboard.currentGeometry, freeContext()) { res ->
            strip.renderSuggestions(res.suggestions, null, false)
        }
    }

    override fun onSuggestionAccepted(candidate: SuggestionCandidate) {
        if (guided != null) {
            Toast.makeText(this, "Type each letter so your sweet spots can learn", Toast.LENGTH_SHORT).show()
            return
        }
        if (freeTaps.isEmpty()) {
            freeText.append(candidate.word).append(' ')
            renderFree()
        } else commitFree(" ", candidate.word)
    }

    override fun onSuggestionRejected(candidate: SuggestionCandidate) {}
    override fun onUndoLastAutoCorrection() {}
    override fun onAddCurrentWordToDictionary(word: String) {}
    override fun onToggleIncognito() {
        Toast.makeText(this, "Training is here to learn your taps", Toast.LENGTH_SHORT).show()
    }
    override fun onCycleOneHandedMode() = onHandModeChanged(
        when (keyboard.handMode) {
            HandMode.TWO_THUMB -> HandMode.ONE_HAND_RIGHT
            HandMode.ONE_HAND_RIGHT -> HandMode.ONE_HAND_LEFT
            HandMode.ONE_HAND_LEFT -> HandMode.TWO_THUMB
        }
    )
    override fun onToggleEmojiPanel() = togglePage(DabKeyboardView.PageMode.EMOJI)
    override fun onToggleClipboardPanel() = togglePage(DabKeyboardView.PageMode.CLIPBOARD)
    private fun togglePage(page: DabKeyboardView.PageMode) {
        keyboard.pageMode = if (keyboard.pageMode == page) DabKeyboardView.PageMode.LETTERS else page
    }
    override fun onOpenSettings() = stop()
}
