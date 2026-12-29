package uk.co.dbak91.dabboard.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import uk.co.dbak91.dabboard.engine.benchmark.SimulatedHumanThumbProfile
import uk.co.dbak91.dabboard.engine.learning.CorrectionStateMachine
import uk.co.dbak91.dabboard.engine.learning.LearningEvidence
import uk.co.dbak91.dabboard.engine.learning.PersonalLanguageProfile
import uk.co.dbak91.dabboard.engine.learning.SettleState
import uk.co.dbak91.dabboard.engine.learning.TouchAlignment
import uk.co.dbak91.dabboard.engine.learning.WordCommitState
import uk.co.dbak91.dabboard.engine.lexicon.BritishLexicon
import uk.co.dbak91.dabboard.engine.model.KeyboardLayoutGeometry
import uk.co.dbak91.dabboard.engine.model.TapEvent
import uk.co.dbak91.dabboard.engine.nlp.BackoffTrigramModel
import uk.co.dbak91.dabboard.engine.nlp.HybridTypingDecoder
import uk.co.dbak91.dabboard.engine.nlp.QuantizedGruLanguageModel
import uk.co.dbak91.dabboard.engine.spatial.PersonalSpatialCalibrator
import uk.co.dbak91.dabboard.engine.training.CalibrationMode
import uk.co.dbak91.dabboard.engine.training.GuidedPromptSession
import uk.co.dbak91.dabboard.engine.training.TrainingEngine
import java.util.Random

class LearningWorkflowTest {
    companion object {
        lateinit var lexicon: BritishLexicon
        lateinit var trigram: BackoffTrigramModel
        lateinit var gru: QuantizedGruLanguageModel

        @JvmStatic
        @BeforeClass
        fun load() {
            lexicon = BritishLexicon.loadDefaultFromClasspath()
            trigram = BackoffTrigramModel.loadDefaultFromClasspath()
            gru = QuantizedGruLanguageModel.loadDefaultFromClasspath()
        }
    }

    private val g = KeyboardLayoutGeometry.buildStandardUkQwerty()
    private fun taps(word: String) = word.map { c -> g.keyFor(c)!!.let { TapEvent(it.cx, it.cy, c, timestampMs = 0L) } }

    private class Rig {
        val spatial = PersonalSpatialCalibrator()
        val profile = PersonalLanguageProfile()
        val csm = CorrectionStateMachine(profile, spatial, lexicon)
    }

    private fun Rig.commit(
        typed: String, final: String = typed, prev: String? = null, at: Int = -1,
        auto: Boolean = false, chip: Boolean = false, retypes: List<Pair<Int, TapEvent>> = emptyList()
    ) = csm.onWordCommitted(typed, final, prev, taps(typed), g, auto, chip, true, cursorOffsetHint = at, retypes = retypes)

    @Test
    fun longSpaceBarLayoutStillLearnsAndTrains() {
        val long = KeyboardLayoutGeometry.buildStandardUkQwerty(includePunctuationKeys = false)
        val typed = taps("don") + TapEvent(0f, 0f, '\'', hasSpatialData = false) + taps("t")
        assertEquals(4, TouchAlignment.align(typed, "don't", long).size)
        assertEquals(5, TouchAlignment.align(taps("hello"), "hello", long).size)
        assertEquals(0, TouchAlignment.align(taps("don't"), "don't", long).count { it.intended == '\'' })
        val spatial = PersonalSpatialCalibrator()
        assertEquals("air frying isnt hard", GuidedPromptSession("Air-frying isn't hard", spatial, false).target)
        spatial.getPosteriorsForGeometry(long)
        assertNotNull(spatial.getPosteriorsForGeometry(g)['\''])
    }

    @Test
    fun acceptedWordIsLearnedOnlyAfterProbation() {
        val r = Rig()
        r.commit("hello", at = 0)
        assertEquals(0, r.spatial.totalConfirmedObservations)
        listOf("there", "my", "good", "friend").foldIndexed("hello") { i, prev, w ->
            r.commit(w, prev = prev, at = 6 + i * 7); w
        }
        assertTrue(r.csm.evidenceSummary()[LearningEvidence.ACCEPTED_WORD]!! >= 5)
    }

    @Test
    fun unknownTypoDoesNotTrainSpatialModel() {
        val r = Rig()
        r.commit("qzxvb")
        r.csm.flushPending()
        assertEquals(0, r.spatial.totalConfirmedObservations)
    }

    @Test
    fun wordFixedLaterIsAttributedToOriginalTouches() {
        val r = Rig()
        val span = r.commit("wring", prev = "is", at = 3)
        r.csm.reconcile("is wrong here", 0, cursor = 13, reachesDocumentEnd = true)
        assertEquals(WordCommitState.MANUALLY_EDITED, span.state)
        r.csm.flushPending()
        assertEquals(5, r.csm.evidenceSummary()[LearningEvidence.EDITED_LATER])
        assertEquals(1, r.spatial.samplesFor('o', g.posture))
    }

    @Test
    fun rephrasedWordIsDiscarded() {
        val r = Rig()
        val span = r.commit("cat", prev = "the", at = 4)
        r.csm.reconcile("the dog sat", 0, cursor = 11, reachesDocumentEnd = true)
        assertEquals(SettleState.DISCARDED, span.settle)
        r.csm.flushPending()
        assertEquals(0, r.spatial.totalConfirmedObservations)
    }

    @Test
    fun inWordBackspaceLearnsTheMissedTouch() {
        val r = Rig()
        val deleted = taps("i").first()
        r.commit("wrong", retypes = listOf(2 to deleted))
        r.csm.flushPending()
        assertEquals(1, r.csm.evidenceSummary()[LearningEvidence.RETYPED_KEY])
        assertEquals(2, r.spatial.samplesFor('o', g.posture))
    }

    @Test
    fun undoKeepsRejectedWordAndBlocksAfterSettling() {
        val r = Rig()
        r.commit("teh", "the", auto = true, at = 0)
        val reverted = r.csm.revertLastAutoCorrection(g)!!
        assertEquals("the", reverted.originalCommit)
        assertEquals("teh", reverted.committedForm)
        r.csm.flushPending()
        assertTrue(r.profile.isCorrectionRejected("teh", "the"))
    }

    @Test
    fun unrelatedSimilarWordIsNotTreatedAsReversion() {
        val r = Rig()
        r.commit("cat", prev = "my")
        r.commit("cay", "cat", prev = "a", auto = true)
        r.commit("car", prev = "a")
        r.csm.flushPending()
        assertTrue(r.profile.getAllRejectedRules().isEmpty())
    }

    @Test
    fun alignmentHandlesCaseCompletionsAndApostrophes() {
        assertEquals(4, TouchAlignment.align(taps("dont"), "don't", g).size)
        assertEquals(4, TouchAlignment.align(taps("keyb"), "keyboard", g).size)
        assertTrue(TouchAlignment.align(taps("hello"), "world", g).isEmpty())
    }

    @Test
    fun pausedLearningRecordsNothing() {
        val r = Rig()
        r.profile.learningPaused = true
        r.commit("hello")
        r.profile.learningPaused = false
        r.csm.flushPending()
        assertEquals(0, r.spatial.totalConfirmedObservations)
    }

    @Test
    fun openTrainingStopsAnyTimeAndResumes() {
        val spatial = PersonalSpatialCalibrator()
        val prompts = TrainingEngine.loadDefaultPromptsFromClasspath()
        val engine = TrainingEngine(prompts, spatial, lexicon)
        engine.startSession(CalibrationMode.OPEN_TRAINING)
        val human = SimulatedHumanThumbProfile()
        val rng = Random(5L)
        repeat(30) {
            val prompt = engine.currentPrompt()
            assertNotNull(prompt)
            val session = GuidedPromptSession(prompt!!.targetText, spatial)
            assertTrue(session.target.isNotEmpty())
            while (!session.isComplete && !session.lostStep) {
                val c = session.nextChar!!
                if (c == ' ') session.onSpace() else session.onTap(human.sampleTapForChar(c, false, g, rng, 0L)!!, g)
            }
            engine.addSessionTouches(session.learned)
            engine.completeCurrentPrompt(session.typedSoFar, session.rawHits, session.calibratedHits, session.evaluated, 3000L)
        }
        val partial = GuidedPromptSession("keyboard practice", spatial)
        for (c in "key") partial.onTap(human.sampleTapForChar(c, false, g, rng, 0L)!!, g)
        assertEquals(3, partial.flush())
        engine.stopSession()
        assertEquals(1, spatial.calibrationSessionsCompleted)
        val covered = spatial.coveredLetterCount(g.posture, 4)
        println("Open training coverage (>=4 touches): $covered/26 from ${spatial.totalConfirmedObservations} touches")
        assertTrue(covered >= 22)

        val resumed = TrainingEngine(prompts, spatial, lexicon).apply { importProgressLines(engine.exportProgressLines()) }
        assertTrue(resumed.hasActiveResumableSession())
        assertEquals(engine.currentPrompt()!!.targetText, resumed.currentPrompt()!!.targetText)
    }

    @Test
    fun openTrainingDoesNotRepeatGeneratedWords() {
        val spatial = PersonalSpatialCalibrator()
        val prompts = TrainingEngine.loadDefaultPromptsFromClasspath()
        var engine = TrainingEngine(prompts, spatial, lexicon)
        engine.startSession(CalibrationMode.OPEN_TRAINING)
        val seen = HashSet<String>()
        repeat(80) { i ->
            if (i == 40) engine = TrainingEngine(prompts, spatial, lexicon).apply { importProgressLines(engine.exportProgressLines()) }
            val p = engine.currentPrompt()!!
            val words = p.targetText.lowercase().split(Regex("[^a-z]+")).filter { it.length >= 3 }
            if (p.id.startsWith("G_")) for (w in words) assertTrue("$w repeated", w !in seen)
            seen.addAll(words)
            engine.skipCurrentPrompt()
        }
    }

    @Test
    fun guidedPromptDiscardsTouchesWhenUserLosesStep() {
        val spatial = PersonalSpatialCalibrator()
        val s = GuidedPromptSession("hello world", spatial)
        for (c in "zjk") s.onTap(taps(c.toString()).first(), g)
        assertTrue(s.lostStep)
        assertEquals(0, s.flush())
        assertEquals("hello world", GuidedPromptSession.normalize("Hello, 42 world!"))
    }

    @Test
    fun commonWordsNeedNoProtectionToStayCorrectable() {
        val r = Rig()
        repeat(10) { r.profile.observeCommittedWord("form", null, true) }
        val decoder = HybridTypingDecoder(lexicon, r.spatial, r.profile, r.csm, trigram, gru)
        val res = decoder.decodeActiveWord(taps("form"), g, listOf("far"))
        assertFalse(res.suggestions.isEmpty())
    }

    @Test
    fun continuousLearningImprovesUncalibratedUser() {
        val r = Rig()
        val decoder = HybridTypingDecoder(lexicon, r.spatial, r.profile, r.csm, trigram, gru)
        val human = SimulatedHumanThumbProfile(leftBiasU = 0.42, rightBiasU = -0.40)
        val rng = Random(11L)
        val text = ("i am going to the shops later today and then home for dinner with my family " +
            "could you please check the weather before we leave in the morning " +
            "she said that the meeting would start after lunch so bring your notes " +
            "we watched a funny film about a quick brown fox and a lazy dog " +
            "thank you very much for helping me with the garden this weekend").split(' ')

        fun accuracy(): Double {
            val evalRng = Random(99L)
            var hit = 0
            var n = 0
            repeat(4) {
                for (w in text) for (c in w) {
                    val t = human.sampleTapForChar(c, false, g, evalRng, 0L)!!
                    if (r.spatial.resolveTapKey(t.x, t.y, g) == c) hit++
                    n++
                }
            }
            return hit.toDouble() / n
        }
        val before = accuracy()
        val ctx = ArrayList<String>()
        repeat(4) {
            for (w in text) {
                val ts = w.map { c ->
                    val t = human.sampleTapForChar(c, false, g, rng, 0L)!!
                    t.copy(resolvedChar = r.spatial.resolveTapKey(t.x, t.y, g))
                }
                val res = decoder.decodeActiveWord(ts, g, ctx.takeLast(6), false)
                val out = res.autoCommitCandidate?.word ?: res.literalTyped
                val userFixes = !out.equals(w, ignoreCase = true)
                r.csm.onWordCommitted(
                    typedLiteral = res.literalTyped,
                    finalCommittedForm = if (userFixes) w else out,
                    prevWordContext = ctx.lastOrNull(),
                    tapEvents = ts, geometry = g,
                    wasAutoCorrected = !userFixes && res.autoCommitCandidate != null,
                    wasSuggestionChipTapped = userFixes,
                    wereSuggestionsShown = true
                )
                ctx.add(w)
            }
        }
        r.csm.flushPending()
        val after = accuracy()
        println("Continuous learning key accuracy: %.1f%% -> %.1f%%".format(before * 100, after * 100))
        assertTrue(after > before + 0.08)
    }
}
