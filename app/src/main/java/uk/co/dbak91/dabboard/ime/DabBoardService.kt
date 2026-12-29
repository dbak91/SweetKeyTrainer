package uk.co.dbak91.dabboard.ime

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.Toast
import uk.co.dbak91.dabboard.engine.learning.CorrectionStateMachine
import uk.co.dbak91.dabboard.engine.model.Aggressiveness
import uk.co.dbak91.dabboard.engine.model.DecodeResult
import uk.co.dbak91.dabboard.engine.model.HandMode
import uk.co.dbak91.dabboard.engine.model.SuggestionCandidate
import uk.co.dbak91.dabboard.engine.model.TapEvent
import uk.co.dbak91.dabboard.ime.view.DabKeyboardView
import uk.co.dbak91.dabboard.ime.view.SuggestionStripView
import uk.co.dbak91.dabboard.storage.DabBoardRuntime
import uk.co.dbak91.dabboard.ui.MainActivity
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * System IME. Observations from each committed word are held by [CorrectionStateMachine]
 * until the user has moved on, and are checked against the editor's final text.
 */
class DabBoardService : InputMethodService(),
    DabKeyboardView.KeyActionListener,
    SuggestionStripView.Listener {

    private lateinit var runtime: DabBoardRuntime
    private var rootContainer: LinearLayout? = null
    private var suggestionStrip: SuggestionStripView? = null
    private var keyboardView: DabKeyboardView? = null

    private val composing = ArrayList<TapEvent>(32)
    private val deletedTaps = ArrayList<Pair<Int, TapEvent>>()
    private var composingStart = -1
    private var replacingExisting = false
    private var currentDecode: DecodeResult? = null
    private val decodeGeneration = AtomicLong(0L)

    private var isPassword = false
    private var noLearning = false
    private var noSuggestions = false
    private var isDirect = false
    private var isRawKeys = false
    private var useEnterForNewline = true
    private var imeActionId = EditorInfo.IME_ACTION_NONE

    private val pendingCursors = ArrayDeque<Int>()
    private var expectedCursor = -1
        set(value) {
            field = value
            if (value < 0) pendingCursors.clear() else {
                pendingCursors.addLast(value)
                if (pendingCursors.size > 16) pendingCursors.removeFirst()
            }
        }

    private fun consumeExpectedCursor(pos: Int): Boolean {
        val idx = pendingCursors.indexOf(pos)
        if (idx < 0) return pos == expectedCursor
        repeat(idx + 1) { pendingCursors.removeFirst() }
        return true
    }
    private var lastUndoTrailing = " "
    private var commitsSincePersist = 0

    private val learningBlocked get() = isPassword || noLearning || isDirect

    private val mainHandler = Handler(Looper.getMainLooper())
    private val neuralExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dabboard-tier2-neural").apply { isDaemon = true }
    }

    private var clipboardManager: ClipboardManager? = null
    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        if (isPassword || noLearning || runtime.settings.incognitoMode) return@OnPrimaryClipChangedListener
        val clip = runCatching { clipboardManager?.primaryClip }.getOrNull() ?: return@OnPrimaryClipChangedListener
        if (clip.description.extras?.getBoolean(CLIP_SENSITIVE) == true) return@OnPrimaryClipChangedListener
        val item = clip.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        if (!item.isNullOrBlank()) runtime.recordClipboardItem(item)
    }

    override fun onCreate() {
        super.onCreate()
        runtime = DabBoardRuntime.get(applicationContext)
        clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboardManager?.addPrimaryClipChangedListener(clipListener)
    }

    override fun onDestroy() {
        clipboardManager?.removePrimaryClipChangedListener(clipListener)
        runtime.correctionStateMachine.endInputSession(learningBlocked)
        runtime.persistLearningState()
        neuralExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onCreateInputView(): View {
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val strip = SuggestionStripView(this).apply { listener = this@DabBoardService }
        val kbd = DabKeyboardView(this, runtime.spatialCalibrator).apply {
            actionListener = this@DabBoardService
            clipboardItemsProvider = { runtime.getClipboardItems() }
        }
        container.addView(strip)
        container.addView(kbd)
        container.setOnApplyWindowInsetsListener { v, insets ->
            val bottom = if (Build.VERSION.SDK_INT >= 30) {
                insets.getInsets(WindowInsets.Type.navigationBars() or WindowInsets.Type.tappableElement()).bottom
            } else {
                @Suppress("DEPRECATION") insets.systemWindowInsetBottom
            }
            v.setPadding(0, 0, 0, if (Build.VERSION.SDK_INT >= 35) bottom else 0)
            insets
        }
        rootContainer = container
        suggestionStrip = strip
        keyboardView = kbd
        applyPreferences()
        return container
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        if (restarting && isFieldNowEmpty()) {
            // Many chat apps clear the box after sending; those words were accepted.
            runtime.correctionStateMachine.endInputSession(learningBlocked)
        } else if (!restarting) {
            runtime.correctionStateMachine.endInputSession(learningBlocked)
        }
        super.onStartInput(attribute, restarting)
        clearComposing()
        runtime.correctionStateMachine.clearTransientAutoCorrectUndo()
        classify(attribute)
        expectedCursor = attribute?.initialSelEnd ?: -1
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        runtime.syncSettingsIntoEngine()
        classify(info)
        applyPreferences()
        updateAutoShift()
        refreshSuggestions()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        finishComposingAsTyped()
        if (!isFieldNowEmpty()) reconcileEditor(final = true)
        runtime.correctionStateMachine.flushPending(learningBlocked)
        runtime.persistLearningStateAsync()
        super.onFinishInputView(finishingInput)
    }

    override fun onFinishInput() {
        runtime.correctionStateMachine.endInputSession(learningBlocked)
        super.onFinishInput()
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onUpdateSelection(
        oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int,
        candidatesStart: Int, candidatesEnd: Int
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        if (composing.isNotEmpty()) {
            if (candidatesStart < 0 && oldSelStart == newSelStart) return
            if (newSelStart == newSelEnd && (consumeExpectedCursor(newSelEnd) || newSelEnd == candidatesEnd)) {
                if (candidatesStart >= 0) composingStart = candidatesStart
                return
            }
            // A stale update from an earlier keystroke of the same composition.
            if (newSelStart == newSelEnd && candidatesStart >= 0 && newSelEnd in candidatesStart..candidatesEnd && newSelEnd > oldSelEnd) return
            clearComposing()
            currentInputConnection?.finishComposingText()
            expectedCursor = newSelEnd
            refreshSuggestions()
            updateAutoShift()
            return
        }
        if (newSelStart == newSelEnd && consumeExpectedCursor(newSelEnd)) return
        if (newSelStart == oldSelStart && newSelEnd == oldSelEnd) return
        expectedCursor = newSelEnd
        runtime.correctionStateMachine.clearTransientAutoCorrectUndo()
        if (newSelEnd == 0 && isFieldNowEmpty()) {
            runtime.correctionStateMachine.endInputSession(learningBlocked)
        } else {
            reconcileEditor(final = false)
        }
        refreshSuggestions()
        updateAutoShift()
    }

    // ---- Keys ----

    override fun onLetterOrWordTap(tap: TapEvent) {
        val ic = currentInputConnection ?: return
        if (isDirect) {
            commitDirect(ic, tap.displayChar.toString())
            if (keyboardView?.shiftState != DabKeyboardView.ShiftState.CAPS_LOCK) updateAutoShift()
            return
        }
        runtime.correctionStateMachine.clearTransientAutoCorrectUndo()

        if (composing.isEmpty()) {
            if (!ic.getSelectedText(0).isNullOrEmpty()) ic.commitText("", 1)
            val cursor = cursorPosition(ic)
            val before = ic.getTextBeforeCursor(40, 0)?.toString().orEmpty()
            val after = ic.getTextAfterCursor(40, 0)?.toString().orEmpty()
            val prefix = wordTail(before)
            val suffix = wordHead(after)
            if (suffix.isNotEmpty() || prefix.isNotEmpty()) {
                reconcileEditor(final = false)
                if (suffix.isNotEmpty()) {
                    // Editing inside a word: insert literally and learn from the settled result.
                    ic.commitText(tap.displayChar.toString(), 1)
                    expectedCursor = -1
                    return
                }
                resumeWord(ic, prefix, cursor)
            } else {
                if (cursor < 0 || cursor != pendingRestart) deletedTaps.clear()
                pendingRestart = -1
                composingStart = cursor
                replacingExisting = cursor >= 0 && runtime.correctionStateMachine.spanAt(cursor) != null
            }
        }

        composing.add(tap)
        showComposing(ic)
        refreshSuggestions()
    }

    private fun resumeWord(ic: InputConnection, word: String, cursor: Int) {
        val g = keyboardView?.currentGeometry ?: return
        if (cursor < 0) return
        val start = cursor - word.length
        val span = runtime.correctionStateMachine.spanAt(start)
        clearComposing()
        composingStart = start
        replacingExisting = span != null
        val reusable = span != null && span.typedLiteral.length == word.length &&
            span.committedForm == word && span.tapEvents.size == word.length &&
            span.typedLiteral.equals(word, ignoreCase = true)
        word.forEachIndexed { i, c ->
            val key = g.keyFor(c)
            composing.add(
                if (reusable) span!!.tapEvents[i].copy(resolvedChar = c.lowercaseChar(), isUpperCase = c.isUpperCase())
                else TapEvent(key?.cx ?: 0f, key?.cy ?: 0f, c.lowercaseChar(), c.isUpperCase(), hasSpatialData = false)
            )
        }
        // Resumed words are tracked through reconciliation, so these touches are not new evidence.
        ic.setComposingRegion(start, cursor)
        expectedCursor = cursor
    }

    override fun onLiteralSymbol(text: String) {
        val ic = currentInputConnection ?: return
        runtime.correctionStateMachine.clearTransientAutoCorrectUndo()
        if (isDirect) {
            commitDirect(ic, text)
            return
        }
        if (composing.isNotEmpty()) {
            val isWordPunct = text.length == 1 && text[0] in ".,!?:;)"
            commitWord(if (isWordPunct) null else literal(), text, false)
        } else {
            reconcileEditor(final = false)
            ic.commitText(text, 1)
            if (expectedCursor >= 0) expectedCursor += text.length
        }
        updateAutoShift()
        refreshSuggestions()
    }

    override fun onSpacePressed() {
        val ic = currentInputConnection ?: return
        if (isDirect) {
            commitDirect(ic, " ")
            return
        }
        decodeGeneration.incrementAndGet()
        if (composing.isNotEmpty()) {
            commitWord(null, " ", false)
        } else {
            reconcileEditor(final = false)
            runtime.correctionStateMachine.clearTransientAutoCorrectUndo()
            ic.commitText(" ", 1)
            if (expectedCursor >= 0) expectedCursor += 1
        }
        updateAutoShift()
        refreshSuggestions()
    }

    override fun onSpaceLongPressed() {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.showInputMethodPicker()
    }

    override fun onBackspacePressed() {
        val ic = currentInputConnection ?: return
        if (isDirect) {
            deleteOne(ic)
            return
        }
        if (composing.isEmpty() && runtime.correctionStateMachine.lastAutoCorrectedSpan != null) {
            undoAutocorrect()
            return
        }
        if (composing.isNotEmpty()) {
            val idx = composing.lastIndex
            val removed = composing.removeAt(idx)
            if (removed.hasSpatialData) deletedTaps.add(idx to removed)
            if (composing.isEmpty()) {
                ic.commitText("", 1)
                expectedCursor = composingStart
                currentDecode = null
                if (!replacingExisting) {
                    // Keep the deleted touches so a full retype of this word can still be learned.
                    pendingRestart = composingStart
                    composingStart = -1
                } else {
                    clearComposing()
                }
            } else {
                showComposing(ic)
            }
            updateAutoShift()
            refreshSuggestions()
            return
        }

        deleteOne(ic)
        expectedCursor = -1
        // Step back into the previous word so it can be corrected in place.
        val before = ic.getTextBeforeCursor(40, 0)?.toString().orEmpty()
        val after = ic.getTextAfterCursor(40, 0)?.toString().orEmpty()
        val tail = wordTail(before)
        if (tail.isNotEmpty() && wordHead(after).isEmpty()) {
            resumeWord(ic, tail, cursorPosition(ic))
        }
        updateAutoShift()
        refreshSuggestions()
    }

    private var pendingRestart = -1

    override fun onEnterPressed() {
        val ic = currentInputConnection ?: return
        if (composing.isNotEmpty()) commitWord(null, "", false)
        runtime.correctionStateMachine.clearTransientAutoCorrectUndo()
        expectedCursor = -1
        if (!useEnterForNewline) {
            reconcileEditor(final = true)
            runtime.correctionStateMachine.endInputSession(learningBlocked)
            ic.performEditorAction(imeActionId)
        } else if (isRawKeys) {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
        } else {
            reconcileEditor(final = false)
            ic.commitText("\n", 1)
        }
        updateAutoShift()
        refreshSuggestions()
    }

    override fun onHandModeChanged(newMode: HandMode) {
        finishComposingAsTyped()
        runtime.settings.handMode = newMode
        runtime.saveSettings()
        applyPreferences()
        refreshSuggestions()
    }

    override fun onClearClipboardRequested() {
        runtime.clearClipboard()
        toast("Clipboard history cleared")
    }

    // ---- Suggestion strip ----

    override fun onSuggestionAccepted(candidate: SuggestionCandidate) {
        val ic = currentInputConnection ?: return
        if (isDirect) return
        decodeGeneration.incrementAndGet()
        if (composing.isNotEmpty()) {
            commitWord(candidate.word, " ", true)
        } else {
            val before = ic.getTextBeforeCursor(1, 0)?.toString().orEmpty()
            val lead = if (before.isNotEmpty() && !before[0].isWhitespace()) " " else ""
            var word = candidate.word
            val kbd = keyboardView
            when (kbd?.shiftState) {
                DabKeyboardView.ShiftState.SHIFTED -> word = word.replaceFirstChar { it.uppercaseChar() }
                DabKeyboardView.ShiftState.CAPS_LOCK -> word = word.uppercase()
                else -> {}
            }
            val prev = precedingWords(2).lastOrNull()
            ic.commitText("$lead$word ", 1)
            expectedCursor = -1
            runtime.correctionStateMachine.clearTransientAutoCorrectUndo()
            runtime.personalProfile.observeCommittedWord(
                word = word, prevWord = prev,
                isKnownDictionaryWord = runtime.lexicon.contains(word),
                isSensitiveField = learningBlocked
            )
        }
        updateAutoShift()
        refreshSuggestions()
    }

    override fun onSuggestionRejected(candidate: SuggestionCandidate) {
        if (isDirect) return
        val lit = literal().ifBlank { return }
        if (!runtime.personalProfile.canLearn(learningBlocked)) {
            toast("Learning is off")
            return
        }
        runtime.personalProfile.recordRejectedCorrection(lit, candidate.word, precedingWords(1).lastOrNull())
        runtime.correctionStateMachine.lockLiteral(lit)
        runtime.persistLearningStateAsync()
        toast("Won't change '$lit' to '${candidate.word}'")
        refreshSuggestions()
    }

    override fun onUndoLastAutoCorrection() = undoAutocorrect()

    override fun onAddCurrentWordToDictionary(word: String) {
        if (isPassword) return
        if (runtime.settings.incognitoMode || noLearning) {
            toast("Learning is off")
            return
        }
        if (!runtime.personalProfile.isLearnableTerm(word)) return
        val term = if (precedingWords(1).isEmpty() && word.drop(1) == word.drop(1).lowercase()) word.lowercase() else word
        runtime.personalProfile.addExplicitPersonalWord(term)
        runtime.correctionStateMachine.lockLiteral(word)
        runtime.persistLearningStateAsync()
        toast("Saved '$term' to your words")
        refreshSuggestions()
    }

    override fun onToggleIncognito() {
        runtime.settings.incognitoMode = !runtime.settings.incognitoMode
        runtime.saveSettings()
        applyPreferences()
        toast(if (runtime.settings.incognitoMode) "Incognito on: learning is off" else "Incognito off")
    }

    override fun onCycleOneHandedMode() {
        onHandModeChanged(
            when (runtime.settings.handMode) {
                HandMode.TWO_THUMB -> HandMode.ONE_HAND_RIGHT
                HandMode.ONE_HAND_RIGHT -> HandMode.ONE_HAND_LEFT
                HandMode.ONE_HAND_LEFT -> HandMode.TWO_THUMB
            }
        )
    }

    override fun onToggleEmojiPanel() = togglePage(DabKeyboardView.PageMode.EMOJI)
    override fun onToggleClipboardPanel() = togglePage(DabKeyboardView.PageMode.CLIPBOARD)

    private fun togglePage(page: DabKeyboardView.PageMode) {
        val kbd = keyboardView ?: return
        kbd.pageMode = if (kbd.pageMode == page) DabKeyboardView.PageMode.LETTERS else page
    }

    override fun onOpenSettings() {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    // ---- Commit pipeline ----

    private fun commitWord(chosen: String?, trailing: String, chip: Boolean) {
        val ic = currentInputConnection ?: return
        val kbd = keyboardView ?: return
        val lit = literal()
        if (lit.isEmpty()) return
        val context = precedingWords(6)
        val decode = currentDecode?.takeIf { it.literalTyped == lit }
            ?: runtime.decoder.decodeActiveWord(composing.toList(), kbd.currentGeometry, context, includeNeuralRescore = false)
        val autoTarget = decode.autoCommitCandidate?.word?.takeIf { it != lit }
        val finalWord = when {
            chosen != null -> chosen
            // Never silently rewrite a word the user came back to fix by hand.
            replacingExisting -> lit
            autoTarget != null -> autoTarget
            else -> lit
        }
        val wasAuto = chosen == null && finalWord != lit
        val declined = if (chip && autoTarget != null && chosen == lit) autoTarget else null

        ic.beginBatchEdit()
        ic.commitText(finalWord + trailing, 1)
        ic.endBatchEdit()
        if (composingStart >= 0) expectedCursor = composingStart + finalWord.length + trailing.length

        val fresh = if (replacingExisting) {
            val orig = originalSpanTaps()
            composing.map { t -> if (orig.any { it.x == t.x && it.y == t.y && it.timestampMs == t.timestampMs }) t.copy(hasSpatialData = false) else t }
        } else composing.toList()
        val retypes = if (replacingExisting) emptyList() else deletedTaps.filter { (i, _) -> i < composing.size }.reversed()

        lastUndoTrailing = trailing
        runtime.correctionStateMachine.onWordCommitted(
            typedLiteral = lit,
            finalCommittedForm = finalWord,
            prevWordContext = context.lastOrNull(),
            tapEvents = fresh,
            geometry = kbd.currentGeometry,
            wasAutoCorrected = wasAuto,
            wasSuggestionChipTapped = chip,
            wereSuggestionsShown = decode.suggestions.isNotEmpty(),
            isSensitiveField = learningBlocked,
            cursorOffsetHint = composingStart,
            retypes = retypes,
            declinedAutocorrect = declined,
            replacingExisting = replacingExisting
        )
        clearComposing()
        reconcileEditor(final = false)
        if (++commitsSincePersist >= 20) {
            commitsSincePersist = 0
            runtime.persistLearningStateAsync()
        }
    }

    private fun originalSpanTaps(): List<TapEvent> =
        runtime.correctionStateMachine.spanAt(composingStart)?.tapEvents.orEmpty()

    private fun undoAutocorrect() {
        val ic = currentInputConnection ?: return
        val kbd = keyboardView ?: return
        val pending = runtime.correctionStateMachine.lastAutoCorrectedSpan ?: return
        val shown = pending.originalCommit + lastUndoTrailing
        val before = ic.getTextBeforeCursor(shown.length, 0)?.toString().orEmpty()
        if (before != shown) {
            runtime.correctionStateMachine.clearTransientAutoCorrectUndo()
            deleteOne(ic)
            expectedCursor = -1
            refreshSuggestions()
            return
        }
        val span = runtime.correctionStateMachine.revertLastAutoCorrection(kbd.currentGeometry, learningBlocked) ?: return
        val replacement = span.committedForm + lastUndoTrailing
        ic.beginBatchEdit()
        ic.deleteSurroundingText(shown.length, 0)
        ic.commitText(replacement, 1)
        ic.endBatchEdit()
        if (span.startCursorHint >= 0) expectedCursor = span.startCursorHint + replacement.length
        runtime.persistLearningStateAsync()
        refreshSuggestions()
    }

    private fun refreshSuggestions() {
        val strip = suggestionStrip ?: return
        val kbd = keyboardView ?: return
        val gen = decodeGeneration.incrementAndGet()
        if (isDirect) {
            strip.renderSuggestions(emptyList(), null, null, isSensitiveField = isPassword,
                notice = if (!isPassword) "Typing as-is in this field" else null)
            return
        }
        if (noSuggestions && composing.isEmpty()) {
            currentDecode = null
            strip.renderSuggestions(emptyList(), null, null, isSensitiveField = false)
            return
        }
        val taps = composing.toList()
        val geometry = kbd.currentGeometry
        val context = precedingWords(6)
        val tier1 = runtime.decoder.decodeActiveWord(taps, geometry, context, includeNeuralRescore = false)
        currentDecode = tier1
        render(tier1)
        if (neuralExecutor.isShutdown) return
        neuralExecutor.execute {
            if (decodeGeneration.get() != gen) return@execute
            val tier2 = runCatching {
                runtime.decoder.decodeActiveWord(taps, geometry, context, includeNeuralRescore = true)
            }.getOrNull() ?: return@execute
            mainHandler.post {
                if (decodeGeneration.get() == gen) {
                    currentDecode = tier2
                    render(tier2)
                }
            }
        }
    }

    private fun render(result: DecodeResult) {
        val strip = suggestionStrip ?: return
        val undo = if (composing.isEmpty()) runtime.correctionStateMachine.lastAutoCorrectedSpan?.typedLiteral else null
        val lit = result.literalTyped
        val addable = if ((result.autoCommitCandidate != null || runtime.personalProfile.entryFor(lit) != null) && lit.length >= 3 &&
            !runtime.lexicon.contains(lit) && !runtime.personalProfile.isTrustedWord(lit)
        ) lit else null
        val candidates = if (replacingExisting) {
            result.suggestions.map { if (it.shouldAutoCommit) it.copy(shouldAutoCommit = false) else it }
        } else result.suggestions
        strip.renderSuggestions(candidates, undo, addable, isSensitiveField = false)
    }

    // ---- Editor inspection ----

    private fun cursorPosition(ic: InputConnection): Int {
        val et = ic.getExtractedText(ExtractedTextRequest().apply { hintMaxChars = 1 }, 0) ?: return -1
        return if (et.selectionEnd < 0) -1 else et.startOffset + et.selectionEnd
    }

    private fun reconcileEditor(final: Boolean) {
        if (learningBlocked || runtime.correctionStateMachine.getRecentSpans().isEmpty()) return
        val ic = currentInputConnection ?: return
        val et = ic.getExtractedText(ExtractedTextRequest(), 0) ?: return
        val text = et.text?.toString() ?: return
        if (et.selectionEnd < 0) return
        val docOk = et.partialStartOffset < 0
        if (!docOk) return
        val cursor = et.startOffset + et.selectionEnd
        // Look at a bounded window around the cursor.
        val from = maxOf(0, et.selectionEnd - CorrectionStateMachine.WINDOW_LIMIT)
        val to = minOf(text.length, et.selectionEnd + 120)
        runtime.correctionStateMachine.reconcile(
            window = text.substring(from, to),
            windowStart = et.startOffset + from,
            cursor = cursor,
            isSensitiveField = false,
            final = final,
            reachesDocumentEnd = to == text.length
        )
    }

    private fun isFieldNowEmpty(): Boolean {
        val ic = currentInputConnection ?: return false
        return ic.getTextBeforeCursor(1, 0).isNullOrEmpty() && ic.getTextAfterCursor(1, 0).isNullOrEmpty()
    }

    private fun classify(info: EditorInfo?) {
        isPassword = false
        noLearning = false
        noSuggestions = false
        isDirect = false
        isRawKeys = false
        useEnterForNewline = true
        imeActionId = EditorInfo.IME_ACTION_NONE
        runtime.decoder.aggressiveness = runtime.settings.aggressiveness
        if (info == null) return

        val type = info.inputType
        val klass = type and InputType.TYPE_MASK_CLASS
        val variation = type and InputType.TYPE_MASK_VARIATION
        val flags = type and InputType.TYPE_MASK_FLAGS
        val isText = klass == InputType.TYPE_CLASS_TEXT

        isPassword = (isText && (variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)) ||
            (klass == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
        noLearning = (info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0
        noSuggestions = isText && (flags and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS) != 0
        val isAddress = isText && (variation == InputType.TYPE_TEXT_VARIATION_URI ||
            variation == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
            variation == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS ||
            variation == InputType.TYPE_TEXT_VARIATION_FILTER)
        val isNumeric = klass == InputType.TYPE_CLASS_NUMBER || klass == InputType.TYPE_CLASS_PHONE ||
            klass == InputType.TYPE_CLASS_DATETIME
        isRawKeys = type == InputType.TYPE_NULL
        isDirect = isPassword || isAddress || isNumeric || isRawKeys

        imeActionId = info.imeOptions and EditorInfo.IME_MASK_ACTION
        val noEnterAction = (info.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
        useEnterForNewline = isRawKeys || noEnterAction ||
            imeActionId == EditorInfo.IME_ACTION_NONE || imeActionId == EditorInfo.IME_ACTION_UNSPECIFIED

        keyboardView?.enterActionLabel = if (useEnterForNewline) "↵" else when (imeActionId) {
            EditorInfo.IME_ACTION_SEARCH -> "🔍"
            EditorInfo.IME_ACTION_SEND -> "➤"
            EditorInfo.IME_ACTION_GO -> "Go"
            EditorInfo.IME_ACTION_NEXT -> "⇥"
            EditorInfo.IME_ACTION_DONE -> "✓"
            else -> "↵"
        }
        keyboardView?.pageMode = if (isNumeric) DabKeyboardView.PageMode.NUMPAD else DabKeyboardView.PageMode.LETTERS
        if (noSuggestions) runtime.decoder.aggressiveness = Aggressiveness.OFF
    }

    private fun applyPreferences() {
        val s = runtime.settings
        rootContainer?.setBackgroundColor(
            if (s.highContrast) Color.BLACK else if (s.darkTheme) 0xFF0B1120.toInt() else 0xFFCBD5E1.toInt()
        )
        suggestionStrip?.applyTheme(s.darkTheme || s.highContrast, s.incognitoMode, s.handMode)
        keyboardView?.applySettings(s)
    }

    private fun updateAutoShift() {
        val kbd = keyboardView ?: return
        if (kbd.shiftState == DabKeyboardView.ShiftState.CAPS_LOCK || composing.isNotEmpty()) return
        val info = currentInputEditorInfo
        val ic = currentInputConnection
        var caps = 0
        if (!isDirect && info != null && ic != null && (info.inputType and InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_TEXT) {
            caps = ic.getCursorCapsMode(info.inputType)
        }
        kbd.shiftState = if (caps != 0) DabKeyboardView.ShiftState.SHIFTED else DabKeyboardView.ShiftState.LOWER
    }

    private fun precedingWords(max: Int): List<String> {
        val ic = currentInputConnection ?: return emptyList()
        val active = literal()
        var before = ic.getTextBeforeCursor(120 + active.length, 0)?.toString() ?: return emptyList()
        // getTextBeforeCursor includes the composing region, which is not context.
        if (active.isNotEmpty() && before.endsWith(active)) before = before.dropLast(active.length)
        return CorrectionStateMachine.tokenize(before).map { it.text }.takeLast(max)
    }

    private fun literal(): String = String(CharArray(composing.size) { composing[it].displayChar })

    private fun showComposing(ic: InputConnection) {
        ic.setComposingText(literal(), 1)
        if (composingStart >= 0) expectedCursor = composingStart + composing.size
    }

    private fun finishComposingAsTyped() {
        if (composing.isNotEmpty()) {
            commitWord(literal(), "", false)
        }
        clearComposing()
    }

    private fun clearComposing() {
        decodeGeneration.incrementAndGet()
        composing.clear()
        deletedTaps.clear()
        composingStart = -1
        replacingExisting = false
        currentDecode = null
    }

    private fun commitDirect(ic: InputConnection, text: String) {
        if (isRawKeys && text.length == 1) sendKeyChar(text[0]) else ic.commitText(text, 1)
    }

    private fun deleteOne(ic: InputConnection) {
        if (isRawKeys) {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
            return
        }
        if (!ic.getSelectedText(0).isNullOrEmpty()) {
            ic.commitText("", 1)
            return
        }
        val before = ic.getTextBeforeCursor(2, 0)
        if (before.isNullOrEmpty()) {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
        } else {
            ic.deleteSurroundingTextInCodePoints(1, 0)
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object {
        private const val CLIP_SENSITIVE = "android.content.extra.IS_SENSITIVE"

        private fun isWordChar(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c == '-' || c == '\''

        fun wordTail(s: String): String {
            var i = s.length
            while (i > 0 && isWordChar(s[i - 1])) i--
            return s.substring(i).trimStart('-', '\'')
        }

        fun wordHead(s: String): String {
            var i = 0
            while (i < s.length && isWordChar(s[i])) i++
            return s.substring(0, i)
        }
    }
}
