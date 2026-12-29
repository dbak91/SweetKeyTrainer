package uk.co.dbak91.dabboard.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.co.dbak91.dabboard.engine.benchmark.SimulatedHumanThumbProfile
import uk.co.dbak91.dabboard.engine.learning.CorrectionStateMachine
import uk.co.dbak91.dabboard.engine.learning.PersonalLanguageProfile
import uk.co.dbak91.dabboard.engine.lexicon.BritishLexicon
import uk.co.dbak91.dabboard.engine.model.KeyboardLayoutGeometry
import uk.co.dbak91.dabboard.engine.model.TapEvent
import uk.co.dbak91.dabboard.engine.nlp.BackoffTrigramModel
import uk.co.dbak91.dabboard.engine.nlp.HybridTypingDecoder
import uk.co.dbak91.dabboard.engine.nlp.QuantizedGruLanguageModel
import uk.co.dbak91.dabboard.engine.spatial.PersonalSpatialCalibrator
import uk.co.dbak91.dabboard.engine.training.GuidedPromptSession
import java.util.Random

/** Trains and adapts key areas with simulated typists who habitually slip onto particular neighbours. */
class KeyBlobAdaptationTest {
    companion object {
        val lexicon by lazy { BritishLexicon.loadDefaultFromClasspath() }
        val trigram by lazy { BackoffTrigramModel.loadDefaultFromClasspath() }
        val gru by lazy { QuantizedGruLanguageModel.loadDefaultFromClasspath() }
        val words by lazy { lexicon.commonWords(800).filter { w -> w.length in 2..9 && w.all { it in 'a'..'z' } } }
    }

    private val g = KeyboardLayoutGeometry.buildStandardUkQwerty(includePunctuationKeys = false)

    private inner class Typist(
        val base: SimulatedHumanThumbProfile,
        val habits: Map<Char, Char>,
        val rate: Double = 0.35
    ) {
        fun tap(c: Char, rng: Random): TapEvent {
            val to = habits[c]
            if (to == null || rng.nextDouble() > rate) return base.sampleTapForChar(c, false, g, rng, 0L)!!
            val a = g.keyFor(c)!!
            val b = g.keyFor(to)!!
            val du = (b.cx - a.cx) / g.keyPitchW
            val dv = (b.cy - a.cy) / g.keyPitchH
            val (x, y) = g.fromNormalizedOffset(du * 0.68 + rng.nextGaussian() * 0.07, dv * 0.68 + rng.nextGaussian() * 0.07, a)
            return TapEvent(x, y, g.findGeometricNearestKey(x, y).char, timestampMs = 0L)
        }
    }

    private val steady = SimulatedHumanThumbProfile(leftBiasU = 0.08, leftBiasV = 0.05, rightBiasU = -0.08, rightBiasV = 0.06, sigmaMajor = 0.2, sigmaMinor = 0.16)
    private val habits = mapOf('g' to 'f', 'o' to 'i', 'e' to 'd', 'n' to 'j', 'r' to 't', 'c' to 'x', 'u' to 'i', 's' to 'a')

    private fun accuracy(cal: PersonalSpatialCalibrator, t: Typist, only: Set<Char>? = null): Double {
        val rng = Random(777)
        var hit = 0
        var n = 0
        repeat(3) {
            for (w in words.take(300)) for (c in w) {
                val tap = t.tap(c, rng)
                if (only != null && c !in only) continue
                n++
                if (cal.resolveTapKey(tap.x, tap.y, g) == c) hit++
            }
        }
        return hit.toDouble() / n
    }

    private fun withoutBlobs(cal: PersonalSpatialCalibrator) =
        PersonalSpatialCalibrator().apply { importStateLines(cal.exportStateLines().filterNot { it.startsWith("LOBE") }) }

    private fun train(cal: PersonalSpatialCalibrator, t: Typist, prompts: Int, seed: Long) {
        val rng = Random(seed)
        repeat(prompts) {
            val s = GuidedPromptSession((0 until 3).joinToString(" ") { words[rng.nextInt(words.size)] }, cal, false)
            for (c in s.target) if (c == ' ') s.onSpace() else s.onTap(t.tap(c, rng), g)
            s.flush()
        }
        cal.markCalibrationSession()
    }

    private fun everyday(cal: PersonalSpatialCalibrator, t: Typist, count: Int, seed: Long) {
        val profile = PersonalLanguageProfile()
        val csm = CorrectionStateMachine(profile, cal, lexicon).apply { deferLearning = true }
        val decoder = HybridTypingDecoder(lexicon, cal, profile, csm, trigram, gru)
        val rng = Random(seed)
        val ctx = ArrayList<String>()
        repeat(count) { i ->
            val w = words[rng.nextInt(words.size)]
            val taps = w.map { c -> t.tap(c, rng).let { it.copy(resolvedChar = cal.resolveTapKey(it.x, it.y, g)) } }
            val res = decoder.decodeActiveWord(taps, g, ctx.takeLast(6), false)
            val out = res.autoCommitCandidate?.word ?: res.literalTyped
            val fixed = !out.equals(w, ignoreCase = true)
            csm.onWordCommitted(res.literalTyped, if (fixed) w else out, ctx.lastOrNull(), taps, g,
                !fixed && res.autoCommitCandidate != null, fixed, true)
            ctx.add(w)
            if (i % 25 == 24) { csm.takeSession(false, true).run(); ctx.clear() }
        }
        csm.takeSession(false, true).run()
    }

    @Test
    fun trainingLearnsHabitualSlips() {
        val t = Typist(steady, habits)
        val cal = PersonalSpatialCalibrator()
        val before = accuracy(cal, t)
        train(cal, t, 150, 1)
        val after = accuracy(cal, t)
        val plain = accuracy(withoutBlobs(cal), t)
        val learned = habits.count { (k, v) -> v in cal.stretchesOf(k, g.posture) }
        println("Blob training: %.3f -> %.3f (sweet spots only %.3f), habits %d/%d".format(before, after, plain, learned, habits.size))
        assertTrue(after > before + 0.03)
        assertTrue(after >= plain)
        assertTrue(learned >= habits.size / 2)
    }

    @Test
    fun everydayTypingAdaptsKeyAreas() {
        val t = Typist(steady, habits)
        val cal = PersonalSpatialCalibrator()
        val before = accuracy(cal, t)
        everyday(cal, t, 600, 2)
        val after = accuracy(cal, t)
        val plain = accuracy(withoutBlobs(cal), t)
        val learned = habits.count { (k, v) -> v in cal.stretchesOf(k, g.posture) }
        println("Blob everyday: %.3f -> %.3f (sweet spots only %.3f), habits %d/%d".format(before, after, plain, learned, habits.size))
        assertTrue(after > before + 0.02)
        assertTrue(after >= plain - 0.005)
        assertTrue(learned >= 3)
    }

    @Test
    fun typistsWithoutHabitsAreNotHurt() {
        val profiles = listOf(
            steady,
            SimulatedHumanThumbProfile(),
            SimulatedHumanThumbProfile(leftBiasU = 0.0, leftBiasV = 0.0, rightBiasU = 0.0, rightBiasV = 0.0, sigmaMajor = 0.38, sigmaMinor = 0.32),
            SimulatedHumanThumbProfile(leftBiasU = 0.1, leftBiasV = 0.4, rightBiasU = -0.1, rightBiasV = 0.4)
        )
        for ((i, p) in profiles.withIndex()) {
            val t = Typist(p, emptyMap())
            val cal = PersonalSpatialCalibrator()
            train(cal, t, 150, 10L + i)
            val with = accuracy(cal, t)
            val plain = accuracy(withoutBlobs(cal), t)
            println("Blob neutral %d: %.3f vs %.3f".format(i, with, plain))
            assertTrue("profile $i: $with < $plain", with >= plain - 0.01)
        }
    }

    @Test
    fun stretchFadesWhenTheHabitStops() {
        val cal = PersonalSpatialCalibrator()
        train(cal, Typist(steady, habits), 150, 3)
        assertTrue('f' in cal.stretchesOf('g', g.posture))
        train(cal, Typist(steady, emptyMap()), 600, 4)
        assertTrue('f' !in cal.stretchesOf('g', g.posture))
    }

    @Test
    fun everyKeyKeepsItsMiddle() {
        val cal = PersonalSpatialCalibrator()
        train(cal, Typist(SimulatedHumanThumbProfile(), habits, 0.6), 200, 5)
        val map = cal.keyAreaMap(g, 6f)
        assertTrue("areas should be single pieces", map.isConnected())
        val post = cal.getPosteriorsForGeometry(g)
        for (k in g.keys) {
            val p = post[k.char]!!
            val (x, y) = g.fromNormalizedOffset(p.muU, p.muV, k)
            assertEquals(k.char, cal.resolveTapKey(x, y, g))
            val cells = map.owner.count { it >= 0 && g.keys[it].char == k.char }
            val full = g.keyPitchW * g.keyPitchH / 36
            assertTrue("${k.char} area $cells", cells > full * 0.3)
        }
    }
}
