package uk.co.dbak91.dabboard.engine.learning

import uk.co.dbak91.dabboard.engine.lexicon.BritishLexicon
import uk.co.dbak91.dabboard.engine.model.KeyboardLayoutGeometry
import uk.co.dbak91.dabboard.engine.model.TapEvent
import uk.co.dbak91.dabboard.engine.spatial.PersonalSpatialCalibrator

/**
 * Explicit word outcomes. Each committed word is held until the user has moved on,
 * so the spelling learned is the one they actually settled on.
 */
enum class WordCommitState {
    AUTOMATICALLY_CORRECTED,
    SUGGESTED_BUT_UNACCEPTED,
    USER_SELECTED_SUGGESTION,
    MANUALLY_EDITED,
    REVERTED_AUTOMATIC_CORRECTION,
    DELIBERATELY_RETAINED_UNUSUAL
}

enum class LearningEvidence(val label: String, val confidence: Double) {
    GUIDED_TRAINING("Guided training", 1.0),
    ACCEPTED_WORD("Accepted words", 0.85),
    SELECTED_SUGGESTION("Chosen suggestions", 1.0),
    KEPT_CORRECTION("Corrections you kept", 0.6),
    RETYPED_KEY("Keys you retyped", 1.0),
    EDITED_LATER("Words you fixed later", 1.0),
    UNDONE_CORRECTION("Corrections you undid", 1.0)
}

enum class SettleState { PENDING, LEARNED, DISCARDED }

data class CommittedWordSpan(
    val id: Long,
    val typedLiteral: String,
    var committedForm: String,
    val prevWordContext: String?,
    val tapEvents: List<TapEvent>,
    var state: WordCommitState,
    var startCursorHint: Int = -1,
    val timestampMs: Long = System.currentTimeMillis(),
    val geometry: KeyboardLayoutGeometry? = null,
    val originalCommit: String = committedForm,
    val retypes: List<Pair<Int, TapEvent>> = emptyList(),
    var settle: SettleState = SettleState.PENDING,
    var pendingRejection: String? = null,
    var holdUntilCommit: Long = 0L,
    val wasAutocorrected: Boolean = false
)

data class EditorToken(val text: String, val start: Int) {
    val end: Int get() = start + text.length
}

/**
 * Tracks word outcomes, reversions and later edits, and feeds settled evidence
 * into the spatial calibrator and personal language profile.
 */
class CorrectionStateMachine(
    private val profile: PersonalLanguageProfile,
    private val spatialCalibrator: PersonalSpatialCalibrator,
    private val lexicon: BritishLexicon
) {
    private var nextSpanId = 1L
    private var resetEpoch = 0
    private var commitCounter = 0L
    private val recentCommittedSpans = ArrayDeque<CommittedWordSpan>(MAX_SPANS + 1)
    private val activeCorrectionLocks = HashSet<String>()
    private val evidenceCounts = LinkedHashMap<LearningEvidence, Int>()

    /** Holds every word until the session is flushed, so typing never pays for learning. */
    @Volatile
    var deferLearning = false

    @Volatile
    var lastAutoCorrectedSpan: CommittedWordSpan? = null
        private set

    @Synchronized
    fun isTemporarilyLocked(literal: String): Boolean =
        activeCorrectionLocks.contains(literal.trim().lowercase())

    @Synchronized
    fun lockLiteral(literal: String) {
        val clean = literal.trim().lowercase()
        if (clean.isNotEmpty()) activeCorrectionLocks.add(clean)
    }

    @Synchronized
    fun onWordCommitted(
        typedLiteral: String,
        finalCommittedForm: String,
        prevWordContext: String?,
        tapEvents: List<TapEvent>,
        geometry: KeyboardLayoutGeometry,
        wasAutoCorrected: Boolean,
        wasSuggestionChipTapped: Boolean,
        wereSuggestionsShown: Boolean,
        wasManuallyEditedInPlace: Boolean = false,
        isSensitiveField: Boolean = false,
        cursorOffsetHint: Int = -1,
        timestampMs: Long = System.currentTimeMillis(),
        retypes: List<Pair<Int, TapEvent>> = emptyList(),
        declinedAutocorrect: String? = null,
        replacingExisting: Boolean = false
    ): CommittedWordSpan {
        val litClean = typedLiteral.trim()
        val finalClean = finalCommittedForm.trim()
        commitCounter++

        val priorSlot = if (cursorOffsetHint >= 0 && replacingExisting) {
            recentCommittedSpans.lastOrNull { it.startCursorHint == cursorOffsetHint }
        } else null
        if (priorSlot != null && priorSlot.settle != SettleState.DISCARDED) {
            recentCommittedSpans.remove(priorSlot)
            applyLaterEdit(priorSlot, finalClean, isSensitiveField)
            if (priorSlot.settle == SettleState.PENDING) {
                val merged = priorSlot.copy(
                    typedLiteral = priorSlot.typedLiteral,
                    retypes = retypes + priorSlot.retypes,
                    holdUntilCommit = commitCounter + PROBATION_WORDS
                )
                // Keep the replacement touches too when they spell the new word.
                mergeReplacementTouches(merged, tapEvents)
                recentCommittedSpans.addLast(merged)
                lastAutoCorrectedSpan = null
                settleDueSpans(isSensitiveField)
                return merged
            }
        }

        val state = when {
            wasAutoCorrected && litClean != finalClean -> WordCommitState.AUTOMATICALLY_CORRECTED
            wasSuggestionChipTapped -> WordCommitState.USER_SELECTED_SUGGESTION
            wasManuallyEditedInPlace || retypes.isNotEmpty() -> WordCommitState.MANUALLY_EDITED
            !lexicon.contains(finalClean) -> WordCommitState.DELIBERATELY_RETAINED_UNUSUAL
            else -> WordCommitState.SUGGESTED_BUT_UNACCEPTED
        }

        val span = CommittedWordSpan(
            id = nextSpanId++,
            typedLiteral = litClean,
            committedForm = finalClean,
            prevWordContext = prevWordContext,
            tapEvents = tapEvents.toList(),
            state = state,
            startCursorHint = if (tokenize(finalClean).singleOrNull()?.text == finalClean) cursorOffsetHint else -1,
            timestampMs = timestampMs,
            geometry = geometry,
            retypes = retypes.toList(),
            holdUntilCommit = commitCounter + PROBATION_WORDS,
            wasAutocorrected = state == WordCommitState.AUTOMATICALLY_CORRECTED
        )
        if (declinedAutocorrect != null && !declinedAutocorrect.equals(finalClean, ignoreCase = true) &&
            finalClean.equals(litClean, ignoreCase = true)
        ) {
            span.state = WordCommitState.REVERTED_AUTOMATIC_CORRECTION
            span.pendingRejection = declinedAutocorrect
            lockLiteral(finalClean)
        }
        if (!profile.canLearn(isSensitiveField)) span.settle = SettleState.DISCARDED

        if (recentCommittedSpans.size >= if (deferLearning) SESSION_SPANS else MAX_SPANS) {
            val oldest = recentCommittedSpans.removeFirst()
            settle(oldest, isSensitiveField)
        }
        recentCommittedSpans.addLast(span)

        lastAutoCorrectedSpan = if (state == WordCommitState.AUTOMATICALLY_CORRECTED &&
            !litClean.equals(finalClean, ignoreCase = true)
        ) span else null

        if (state == WordCommitState.DELIBERATELY_RETAINED_UNUSUAL && finalClean.length >= 3 &&
            profile.isTrustedWord(finalClean)
        ) lockLiteral(finalClean)

        settleDueSpans(isSensitiveField)
        return span
    }

    private val replacementTouches = HashMap<Long, List<TapEvent>>()
    private fun mergeReplacementTouches(span: CommittedWordSpan, taps: List<TapEvent>) {
        replacementTouches[span.id] = taps.toList()
    }

    /** Reverts the most recent autocorrection and returns the restored span. */
    @Synchronized
    fun revertLastAutoCorrection(
        geometry: KeyboardLayoutGeometry,
        isSensitiveField: Boolean = false,
        timestampMs: Long = System.currentTimeMillis()
    ): CommittedWordSpan? {
        val target = lastAutoCorrectedSpan ?: return null
        val rejectedWord = target.committedForm
        target.state = WordCommitState.REVERTED_AUTOMATIC_CORRECTION
        target.committedForm = target.typedLiteral
        target.pendingRejection = rejectedWord
        target.holdUntilCommit = commitCounter + PROBATION_WORDS
        lastAutoCorrectedSpan = null
        lockLiteral(target.typedLiteral)
        return target
    }

    /**
     * Explicit notification that an existing word in the editor was changed from
     * [beforeEditWord] to [afterEditWord].
     */
    @Synchronized
    fun onManualWordEditedInBuffer(
        beforeEditWord: String,
        afterEditWord: String,
        prevWordContext: String?,
        isSensitiveField: Boolean = false,
        timestampMs: Long = System.currentTimeMillis()
    ) {
        val beforeClean = beforeEditWord.trim()
        val afterClean = afterEditWord.trim()
        if (beforeClean.isEmpty() || afterClean.isEmpty() || beforeClean.equals(afterClean, ignoreCase = true)) return

        val matchingSpan = recentCommittedSpans.lastOrNull { span ->
            span.state == WordCommitState.AUTOMATICALLY_CORRECTED &&
                span.committedForm.equals(beforeClean, ignoreCase = true)
        }
        if (matchingSpan != null) {
            matchingSpan.state = WordCommitState.REVERTED_AUTOMATIC_CORRECTION
            matchingSpan.committedForm = afterClean
            if (lastAutoCorrectedSpan?.id == matchingSpan.id) lastAutoCorrectedSpan = null
            lockLiteral(afterClean)
            profile.recordRejectedCorrection(
                originalForm = afterClean,
                rejectedReplacement = beforeClean,
                prevWord = prevWordContext ?: matchingSpan.prevWordContext,
                isSensitiveField = isSensitiveField,
                timestampMs = timestampMs
            )
            matchingSpan.pendingRejection = null
            settle(matchingSpan, isSensitiveField, observeVocabulary = false)
        } else {
            val dl = BritishLexicon.boundedDamerauLevenshtein(beforeClean.lowercase(), afterClean.lowercase(), 3)
            if (dl <= 2 && (!lexicon.contains(afterClean) || afterClean.contains('-'))) {
                lockLiteral(afterClean)
                profile.observeCommittedWord(
                    word = afterClean,
                    prevWord = prevWordContext,
                    isKnownDictionaryWord = lexicon.contains(afterClean),
                    wasDeliberatelyRetainedUnusual = true,
                    isSensitiveField = isSensitiveField,
                    timestampMs = timestampMs
                )
            }
        }
    }

    /**
     * Compares tracked words with the editor's current text.
     * [window] begins at absolute offset [windowStart]. Words touching [cursor] are left alone
     * unless [final] is true.
     */
    @Synchronized
    fun reconcile(
        window: String,
        windowStart: Int,
        cursor: Int,
        isSensitiveField: Boolean = false,
        final: Boolean = false,
        reachesDocumentEnd: Boolean = final
    ) {
        val tokens = tokenize(window, windowStart)
        val byStart = HashMap<Int, EditorToken>(tokens.size * 2)
        for (t in tokens) byStart[t.start] = t
        val windowEnd = windowStart + window.length
        var delta = 0
        val ordered = recentCommittedSpans.filter { it.startCursorHint >= 0 }.sortedBy { it.startCursorHint }
        for (span in ordered) {
            val expected = span.startCursorHint + delta
            span.startCursorHint = expected
            if (span.settle == SettleState.DISCARDED) continue
            if (expected < windowStart || (windowStart > 0 && expected == windowStart)) continue
            if (expected >= windowEnd) {
                if (reachesDocumentEnd && span.settle == SettleState.PENDING) span.settle = SettleState.DISCARDED
                continue
            }

            val at = byStart[expected]
            if (at != null && at.text.equals(span.committedForm, ignoreCase = true)) continue

            val touching = !final && cursor in (expected - 1)..(maxOf(at?.end ?: expected, expected + span.committedForm.length) + 1)
            val shifted = tokens.filter {
                it.text.equals(span.committedForm, ignoreCase = true) &&
                    kotlin.math.abs(it.start - expected) <= 24 &&
                    contextMatches(tokens, it, span.prevWordContext)
            }.minByOrNull { kotlin.math.abs(it.start - expected) }
            if (shifted != null && (at == null || !isRelated(span, at.text))) {
                delta += shifted.start - expected
                span.startCursorHint = shifted.start
                continue
            }
            if (touching) {
                span.holdUntilCommit = commitCounter + PROBATION_WORDS
                continue
            }
            if (at != null) {
                if (!reachesDocumentEnd && at.end >= windowEnd) continue
                if (isRelated(span, at.text) || contextMatches(tokens, at, span.prevWordContext)) {
                    delta += at.text.length - span.committedForm.length
                    applyLaterEdit(span, at.text, isSensitiveField)
                    continue
                }
            }
            if (span.settle == SettleState.PENDING) span.settle = SettleState.DISCARDED
            replacementTouches.remove(span.id)
            delta -= span.committedForm.length + 1
            if (span === lastAutoCorrectedSpan) lastAutoCorrectedSpan = null
        }
        recentCommittedSpans.removeAll { it.settle == SettleState.DISCARDED }
    }

    private fun isRelated(span: CommittedWordSpan, text: String): Boolean {
        val g = span.geometry ?: return false
        return text.equals(span.typedLiteral, ignoreCase = true) ||
            TouchAlignment.looksLikeRepair(span.committedForm, text, g) ||
            TouchAlignment.looksLikeRepair(span.typedLiteral, text, g) ||
            BritishLexicon.boundedDamerauLevenshtein(span.committedForm.lowercase(), text.lowercase(), 2) <= 2
    }

    private fun contextMatches(tokens: List<EditorToken>, token: EditorToken, prev: String?): Boolean {
        if (prev == null) return true
        val idx = tokens.indexOf(token)
        if (idx <= 0) return false
        return tokens[idx - 1].text.equals(prev, ignoreCase = true)
    }

    private fun applyLaterEdit(span: CommittedWordSpan, newForm: String, isSensitiveField: Boolean) {
        val geometry = span.geometry ?: return
        val before = span.committedForm
        if (before.equals(newForm, ignoreCase = true)) return
        if (lastAutoCorrectedSpan?.id == span.id) lastAutoCorrectedSpan = null

        val restoresLiteral = newForm.equals(span.typedLiteral, ignoreCase = true)
        val repair = restoresLiteral || TouchAlignment.looksLikeRepair(span.typedLiteral, newForm, geometry) ||
            TouchAlignment.looksLikeRepair(before, newForm, geometry) ||
            (span.wasAutocorrected &&
                BritishLexicon.boundedDamerauLevenshtein(before.lowercase(), newForm.lowercase(), 2) <= 2)

        span.committedForm = newForm
        if (span.settle != SettleState.PENDING) return
        if (!repair || !profile.canLearn(isSensitiveField)) {
            // Rephrasing: the original touches say nothing reliable about the new word.
            span.settle = SettleState.DISCARDED
            return
        }

        val original = span.originalCommit
        val correctedByKeyboard = span.wasAutocorrected && !span.typedLiteral.equals(original, ignoreCase = true)
        if (correctedByKeyboard && !newForm.equals(original, ignoreCase = true)) {
            span.state = WordCommitState.REVERTED_AUTOMATIC_CORRECTION
            span.pendingRejection = original
            lockLiteral(newForm)
        } else if (newForm.equals(original, ignoreCase = true)) {
            span.pendingRejection = null
            span.state = if (span.wasAutocorrected) WordCommitState.AUTOMATICALLY_CORRECTED else WordCommitState.SUGGESTED_BUT_UNACCEPTED
        } else {
            span.state = WordCommitState.MANUALLY_EDITED
        }
        span.holdUntilCommit = commitCounter + PROBATION_WORDS
    }

    /** Records words the user edited when they recommit from within an existing word. */
    @Synchronized
    fun spanAt(offset: Int): CommittedWordSpan? =
        recentCommittedSpans.lastOrNull { it.startCursorHint == offset }

    @Synchronized
    fun flushPending(isSensitiveField: Boolean = false) {
        for (span in recentCommittedSpans) settle(span, isSensitiveField)
    }

    /**
     * Takes the words waiting to be learned and returns the work that teaches them.
     * The words stay tracked for later edits unless [endSession] is set.
     */
    @Synchronized
    fun takeSession(isSensitiveField: Boolean = false, endSession: Boolean = false): Runnable {
        val batch = ArrayList<Pair<CommittedWordSpan, List<TapEvent>?>>()
        for (span in recentCommittedSpans) {
            if (span.settle != SettleState.PENDING) continue
            val extra = replacementTouches.remove(span.id)
            batch.add(span.copy() to extra)
            span.settle = SettleState.LEARNED
        }
        if (endSession) {
            recentCommittedSpans.clear()
            replacementTouches.clear()
            lastAutoCorrectedSpan = null
        }
        val epoch = resetEpoch
        return Runnable {
            for ((span, extra) in batch) synchronized(this) {
                if (epoch != resetEpoch) return@Runnable
                if (extra != null) replacementTouches[span.id] = extra
                settle(span, isSensitiveField)
            }
        }
    }

    @Synchronized
    fun endInputSession(isSensitiveField: Boolean = false) {
        flushPending(isSensitiveField)
        recentCommittedSpans.clear()
        replacementTouches.clear()
        lastAutoCorrectedSpan = null
    }

    @Synchronized
    fun discardPending() {
        recentCommittedSpans.clear()
        replacementTouches.clear()
        lastAutoCorrectedSpan = null
    }

    @Synchronized
    fun clearTransientAutoCorrectUndo() {
        lastAutoCorrectedSpan = null
    }

    @Synchronized
    fun getRecentSpans(): List<CommittedWordSpan> = recentCommittedSpans.toList()

    @Synchronized
    fun recordGuidedEvidence(count: Int) {
        if (count > 0) bump(LearningEvidence.GUIDED_TRAINING, count)
    }

    @Synchronized
    fun evidenceSummary(): Map<LearningEvidence, Int> =
        LearningEvidence.entries.associateWith { evidenceCounts[it] ?: 0 }

    @Synchronized
    fun exportStats(): List<String> = evidenceCounts.map { "${it.key.name}\t${it.value}" }

    @Synchronized
    fun importStats(lines: Iterable<String>) {
        evidenceCounts.clear()
        for (line in lines) {
            val p = line.split('\t')
            val e = runCatching { LearningEvidence.valueOf(p[0]) }.getOrNull() ?: continue
            evidenceCounts[e] = p.getOrNull(1)?.toIntOrNull() ?: 0
        }
    }

    @Synchronized
    fun resetAll() {
        resetEpoch++
        discardPending()
        activeCorrectionLocks.clear()
        evidenceCounts.clear()
    }

    /** Earliest editor offset of a word still waiting to be learned. */
    @Synchronized
    fun earliestPendingOffset(): Int? =
        recentCommittedSpans.filter { it.settle == SettleState.PENDING && it.startCursorHint >= 0 }.minOfOrNull { it.startCursorHint }

    @Synchronized
    fun hasPending(): Boolean = recentCommittedSpans.any { it.settle == SettleState.PENDING }

    private fun settleDueSpans(isSensitiveField: Boolean) {
        if (deferLearning) return
        for (span in recentCommittedSpans) {
            if (span.settle == SettleState.PENDING && commitCounter >= span.holdUntilCommit) settle(span, isSensitiveField)
        }
    }

    private fun settle(span: CommittedWordSpan, isSensitiveField: Boolean, observeVocabulary: Boolean = true) {
        if (span.settle != SettleState.PENDING) return
        val geometry = span.geometry
        val extra = replacementTouches.remove(span.id)
        if (geometry == null || !profile.canLearn(isSensitiveField)) {
            span.settle = SettleState.DISCARDED
            return
        }
        span.settle = SettleState.LEARNED
        val word = span.committedForm
        val known = lexicon.contains(word) || lexicon.isLegitimateHyphenatedOrCompound(word)
        val explicit = span.state == WordCommitState.USER_SELECTED_SUGGESTION ||
            span.state == WordCommitState.MANUALLY_EDITED ||
            span.state == WordCommitState.REVERTED_AUTOMATIC_CORRECTION

        val rejected = span.pendingRejection
        if (rejected != null && !rejected.equals(span.typedLiteral, ignoreCase = true)) {
            profile.recordRejectedCorrection(
                originalForm = span.typedLiteral,
                rejectedReplacement = rejected,
                prevWord = span.prevWordContext,
                timestampMs = span.timestampMs
            )
            if (!word.equals(span.typedLiteral, ignoreCase = true)) {
                // The user wanted a third spelling, so only veto the rejected pair.
                softenPromoted(span.typedLiteral)
                observe(word, span, known, true)
            }
        } else if (observeVocabulary) {
            observe(word, span, known, explicit && !known)
        }

        val typed = span.typedLiteral
        val fixedByUser = (span.state == WordCommitState.MANUALLY_EDITED && !typed.equals(word, ignoreCase = true) &&
            (!span.originalCommit.equals(word, ignoreCase = true) || extra != null)) ||
            (span.state == WordCommitState.USER_SELECTED_SUGGESTION && !typed.equals(word, ignoreCase = true) &&
                !word.lowercase().startsWith(typed.lowercase())) ||
            (rejected != null && !typed.equals(word, ignoreCase = true))
        if (fixedByUser && BritishLexicon.boundedDamerauLevenshtein(typed.lowercase(), word.lowercase(), 3) <= 3) {
            profile.recordRepair(typed, word)
        } else if (span.retypes.isNotEmpty()) {
            val before = StringBuilder(typed)
            for ((i, t) in span.retypes.sortedByDescending { it.second.timestampMs }) {
                if (i in 0 until before.length) before.setCharAt(i, t.displayChar)
            }
            if (!before.toString().equals(word, ignoreCase = true) && !lexicon.contains(before.toString())) {
                profile.recordRepair(before.toString(), word)
            }
        }

        val trusted = known || profile.isTrustedWord(word)
        val userConfirmed = span.state == WordCommitState.USER_SELECTED_SUGGESTION ||
            span.state == WordCommitState.REVERTED_AUTOMATIC_CORRECTION ||
            (span.state == WordCommitState.MANUALLY_EDITED && !span.originalCommit.equals(word, ignoreCase = true))
        if (!trusted && !userConfirmed) return
        if (word.length < 2 && !explicit) return

        val evidence = when (span.state) {
            WordCommitState.AUTOMATICALLY_CORRECTED ->
                if (span.typedLiteral.equals(word, ignoreCase = true)) LearningEvidence.ACCEPTED_WORD else LearningEvidence.KEPT_CORRECTION
            WordCommitState.USER_SELECTED_SUGGESTION -> LearningEvidence.SELECTED_SUGGESTION
            WordCommitState.REVERTED_AUTOMATIC_CORRECTION -> LearningEvidence.UNDONE_CORRECTION
            WordCommitState.MANUALLY_EDITED ->
                if (!span.originalCommit.equals(word, ignoreCase = true) || extra != null) LearningEvidence.EDITED_LATER
                else LearningEvidence.ACCEPTED_WORD
            else -> LearningEvidence.ACCEPTED_WORD
        }

        val main = TouchAlignment.align(span.tapEvents, word, geometry)
        feed(main, word, geometry, evidence, span.timestampMs)
        if (extra != null) {
            feed(TouchAlignment.align(extra, word, geometry), word, geometry, LearningEvidence.EDITED_LATER, span.timestampMs)
        }
        if (span.retypes.isNotEmpty() && (main.isNotEmpty() || extra != null)) {
            feed(TouchAlignment.alignRetypes(span.retypes, word, geometry), word, geometry, LearningEvidence.RETYPED_KEY, span.timestampMs)
        }
    }

    private fun softenPromoted(literal: String) {
        val e = profile.entryFor(literal) ?: return
        synchronized(profile) {
            e.revertedFromAutocorrectCount = maxOf(0, e.revertedFromAutocorrectCount - 1)
            profile.invalidateTargets()
            if (e.revertedFromAutocorrectCount == 0 && e.longTermCount <= 2 && !e.explicitlyApproved) {
                profile.deleteLearnedWord(literal)
            }
        }
    }

    private fun observe(word: String, span: CommittedWordSpan, known: Boolean, deliberate: Boolean) {
        profile.observeCommittedWord(
            word = word,
            prevWord = span.prevWordContext,
            isKnownDictionaryWord = known,
            wasDeliberatelyRetainedUnusual = deliberate,
            timestampMs = span.timestampMs
        )
    }

    private fun feed(
        touches: List<AlignedTouch>,
        word: String,
        geometry: KeyboardLayoutGeometry,
        evidence: LearningEvidence,
        timestampMs: Long
    ) {
        if (touches.isEmpty()) return
        val lower = word.lowercase()
        val retype = evidence == LearningEvidence.RETYPED_KEY || evidence == LearningEvidence.EDITED_LATER ||
            evidence == LearningEvidence.UNDONE_CORRECTION
        for (t in touches) {
            spatialCalibrator.recordConfirmedTouch(
                rawX = t.tap.x,
                rawY = t.tap.y,
                confirmedIntendedChar = t.intended,
                geometry = geometry,
                isExplicitCalibrationOrRetype = retype,
                wasDeletedAndRetyped = retype,
                prevChar = lower.getOrNull(t.index - 1),
                nextChar = lower.getOrNull(t.index + 1),
                pressure = t.tap.pressure,
                touchMajorPx = t.tap.touchMajorPx,
                timestampMs = timestampMs,
                confidence = evidence.confidence
            )
        }
        bump(evidence, touches.size)
    }

    private fun bump(e: LearningEvidence, n: Int) {
        evidenceCounts[e] = (evidenceCounts[e] ?: 0) + n
    }

    companion object {
        const val PROBATION_WORDS = 4L
        const val MAX_SPANS = 32
        const val SESSION_SPANS = 400
        const val WINDOW_LIMIT = 400
        private val TOKEN = Regex("[A-Za-z]+(?:[-'][A-Za-z]+)*")

        fun tokenize(text: String, base: Int = 0): List<EditorToken> =
            TOKEN.findAll(text).map { EditorToken(it.value, base + it.range.first) }.toList()
    }
}
