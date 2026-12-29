package uk.co.dbak91.dabboard.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import uk.co.dbak91.dabboard.engine.learning.ControlKeyLearner
import uk.co.dbak91.dabboard.engine.learning.CorrectionStateMachine
import uk.co.dbak91.dabboard.engine.learning.PersonalLanguageProfile
import uk.co.dbak91.dabboard.engine.lexicon.BritishLexicon
import uk.co.dbak91.dabboard.engine.model.KeyboardLayoutGeometry
import uk.co.dbak91.dabboard.engine.model.TapEvent
import uk.co.dbak91.dabboard.engine.nlp.BackoffTrigramModel
import uk.co.dbak91.dabboard.engine.nlp.HybridTypingDecoder
import uk.co.dbak91.dabboard.engine.spatial.ControlKey
import uk.co.dbak91.dabboard.engine.spatial.ControlSpec
import uk.co.dbak91.dabboard.engine.spatial.PersonalSpatialCalibrator

class ControlKeyLearningTest {
    private val g = KeyboardLayoutGeometry.buildStandardUkQwerty(includePunctuationKeys = false)
    private val pw = g.keyPitchW
    private val ph = g.keyPitchH
    private fun spec(k: ControlKey, from: Float, to: Float, row: Int) =
        ControlSpec(k, (from + to) / 2 * pw, (row + 0.5f) * ph, (to - from) * pw, ph)

    private val shift = spec(ControlKey.SHIFT, 0f, 1.5f, 2)
    private val back = spec(ControlKey.BACKSPACE, 8.5f, 10f, 2)
    private val space = spec(ControlKey.SPACE, 2.5f, 7.5f, 3)
    private val dot = spec(ControlKey.DOT, 7.5f, 8.5f, 3)
    private val all = listOf(shift, back, space, dot)

    private fun letter(c: Char, t: Long, upper: Boolean = false): TapEvent {
        val k = g.keyFor(c)!!
        return TapEvent(k.cx, k.cy, c, upper, timestampMs = t)
    }

    @Test
    fun tapScatterSurvivesReload() {
        val cal = PersonalSpatialCalibrator()
        val k = g.keyFor('e')!!
        repeat(5) { cal.recordConfirmedTouch(k.cx + it * 4f, k.cy - it * 3f, 'e', g) }
        val copy = PersonalSpatialCalibrator().apply { importStateLines(cal.exportStateLines()) }
        val before = cal.scatterFor(g.posture)['e']!!
        val after = copy.scatterFor(g.posture)['e']!!
        assertEquals(5, after.size)
        before.zip(after).forEach { (a, b) -> assertEquals(a.first, b.first, 0.001) }

        val legacy = PersonalSpatialCalibrator().apply { importStateLines(cal.exportStateLines().filterNot { it.startsWith("DOTS") }) }
        assertEquals(5, legacy.scatterFor(g.posture)['e']!!.size)

        copy.resetKey('e', g.posture)
        assertNull(copy.scatterFor(g.posture)['e'])
    }

    @Test
    fun untrainedKeyboardKeepsControlKeys() {
        val cal = PersonalSpatialCalibrator()
        val r = cal.resolveWithControls(1.0f * pw, 2.05f * ph, g, shift, all)
        assertEquals(ControlKey.SHIFT, r.control)
        assertNull(r.letter)
    }

    @Test
    fun repairedShiftSlipMovesTheBoundaryTowardsA() {
        val cal = PersonalSpatialCalibrator()
        val learner = ControlKeyLearner(cal)
        val x = 1.0f * pw
        val y = 2.08f * ph
        var t = 1000L
        repeat(3) {
            learner.onControl(shift, x, y, t, g)
            learner.onLetter(letter('n', t + 100, true), g)
            learner.onLetter(letter('d', t + 200), g)
            learner.onControl(back, back.cx, back.cy, t + 400, g)
            learner.onControl(back, back.cx, back.cy, t + 500, g)
            learner.onLetter(letter('a', t + 700), g)
            t += 10_000
        }
        assertEquals('a', cal.resolveWithControls(x, y, g, shift, all).letter)
        assertEquals(ControlKey.SHIFT, cal.resolveWithControls(shift.cx, shift.cy, g, shift, all).control)

        val copy = PersonalSpatialCalibrator()
        copy.importStateLines(cal.exportStateLines())
        assertEquals('a', copy.resolveWithControls(x, y, g, shift, all).letter)
    }

    @Test
    fun spaceSlipsOntoDotAreLearned() {
        val cal = PersonalSpatialCalibrator()
        val learner = ControlKeyLearner(cal)
        val x = 7.58f * pw
        var t = 1000L
        repeat(12) {
            learner.onControl(dot, x, dot.cy, t, g)
            learner.onControl(back, back.cx, back.cy, t + 200, g)
            learner.onControl(space, 7.3f * pw, space.cy, t + 400, g)
            learner.flush()
            t += 10_000
        }
        assertEquals(0, cal.controlSamples(ControlKey.DOT, g.posture))
        assertEquals(ControlKey.SPACE, cal.resolveWithControls(x, dot.cy, g, dot, all).control)
    }

    @Test
    fun acceptedPressesAreLearnedAndDisabledLearningRecordsNothing() {
        val cal = PersonalSpatialCalibrator()
        val learner = ControlKeyLearner(cal)
        learner.onControl(space, space.cx, space.cy, 0, g)
        learner.flush()
        assertEquals(1, cal.controlSamples(ControlKey.SPACE, g.posture))
        learner.enabled = false
        learner.onControl(space, space.cx, space.cy, 10, g)
        learner.flush()
        assertEquals(1, cal.controlSamples(ControlKey.SPACE, g.posture))
    }

    @Test
    fun deferredSessionLearnsOnlyWhenFinished() {
        val lexicon = BritishLexicon.loadDefaultFromClasspath()
        val cal = PersonalSpatialCalibrator()
        val csm = CorrectionStateMachine(PersonalLanguageProfile(), cal, lexicon).apply { deferLearning = true }
        val learner = ControlKeyLearner(cal).apply { deferred = true }
        val taps = "hello".mapIndexed { i, c -> letter(c, i.toLong()) }
        repeat(40) { csm.onWordCommitted("hello", "hello", null, taps, g, false, false, true) }
        learner.onControl(space, space.cx, space.cy, 0, g)
        repeat(6) { learner.onLetter(letter('e', it + 1L), g) }
        assertEquals(0, cal.totalConfirmedObservations)
        assertEquals(0, cal.controlSamples(ControlKey.SPACE, g.posture))

        csm.takeSession(endSession = true).run()
        learner.takeSession().forEach { it() }
        assertEquals(200, cal.totalConfirmedObservations)
        assertEquals(1, cal.controlSamples(ControlKey.SPACE, g.posture))
    }

    @Test
    fun accidentalShiftIsRecoveredAsTheMissingLetter() {
        val lexicon = BritishLexicon.loadDefaultFromClasspath()
        val cal = PersonalSpatialCalibrator()
        val profile = PersonalLanguageProfile()
        val decoder = HybridTypingDecoder(lexicon, cal, profile, CorrectionStateMachine(profile, cal, lexicon),
            BackoffTrigramModel.loadDefaultFromClasspath())
        val taps = listOf(letter('n', 0, true), letter('d', 1))
        val ctx = listOf("fish")
        val base = decoder.decodeActiveWord(taps, g, ctx, false)
        val press = TapEvent(1.0f * pw, 2.1f * ph, 'a')
        val fixed = decoder.recoverShiftSlip(base, taps, press, 0, g, ctx)
        assertEquals("and", fixed.autoCommitCandidate?.word)
        assertEquals("Nd", fixed.literalTyped)

        val name = "London".mapIndexed { i, c -> letter(c.lowercaseChar(), i.toLong(), i == 0) }
        val plain = decoder.decodeActiveWord(name, g, ctx, false)
        assertEquals(plain, decoder.recoverShiftSlip(plain, name, press, 0, g, ctx))
    }
}
