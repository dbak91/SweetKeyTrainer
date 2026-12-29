package uk.co.dbak91.dabboard.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.co.dbak91.dabboard.engine.learning.CorrectionStateMachine
import uk.co.dbak91.dabboard.engine.learning.PersonalLanguageProfile
import uk.co.dbak91.dabboard.engine.lexicon.BritishLexicon
import uk.co.dbak91.dabboard.engine.model.KeyboardLayoutGeometry
import uk.co.dbak91.dabboard.engine.model.TapEvent
import uk.co.dbak91.dabboard.engine.nlp.BackoffTrigramModel
import uk.co.dbak91.dabboard.engine.nlp.HybridTypingDecoder
import uk.co.dbak91.dabboard.engine.nlp.QuantizedGruLanguageModel
import uk.co.dbak91.dabboard.engine.spatial.PersonalSpatialCalibrator

class DecoderQualityTest {
    private val lexicon = BritishLexicon.loadDefaultFromClasspath()
    private val trigram = BackoffTrigramModel.loadDefaultFromClasspath()
    private val gru = QuantizedGruLanguageModel.loadDefaultFromClasspath()
    private val g = KeyboardLayoutGeometry.buildStandardUkQwerty()

    private val typos = mapOf(
        "coloyr" to "colour", "favourute" to "favourite", "teh" to "the", "becuase" to "because",
        "peopke" to "people", "anout" to "about", "recieve" to "receive", "wjat" to "what",
        "goinf" to "going", "tomorriw" to "tomorrow", "pleasr" to "please", "dont" to "don't",
        "cant" to "can't", "im" to "I'm", "frm" to "from", "lovr" to "love"
    )
    private val kept = listOf("work", "now", "well", "were", "its", "ill", "we'll", "priya", "siobhan",
        "github", "form", "program", "meter", "may", "march", "northern", "oh")

    @Test
    fun learnsAndCorrectsTheUsersOwnTerms() {
        val spatial = PersonalSpatialCalibrator()
        val profile = PersonalLanguageProfile()
        val csm = CorrectionStateMachine(profile, spatial, lexicon)
        val decoder = HybridTypingDecoder(lexicon, spatial, profile, csm, trigram, gru)
        fun taps(w: String) = w.map { c -> val k = g.keyFor(c.lowercaseChar())!!; TapEvent(k.cx, k.cy, k.char, c.isUpperCase()) }
        fun out(w: String) = decoder.decodeActiveWord(taps(w), g, listOf("yeah")).let { it.autoCommitCandidate?.word ?: it.literalTyped }

        repeat(3) { csm.onWordCommitted("inabit", "inabit", "yeah", taps("inabit"), g, false, false, true) }
        csm.flushPending()
        assertTrue(profile.isTrustedWord("inabit"))
        assertEquals("inabit", out("inabit"))
        assertEquals("inabit", out("inabut"))
        assertTrue(decoder.decodeActiveWord(taps("inab"), g, listOf("yeah")).suggestions.any { it.word == "inabit" })

        csm.onWordCommitted("sozzy", "sossy", "oh", taps("sozzy"), g, true, false, true)
        csm.revertLastAutoCorrection(g)
        csm.flushPending()
        assertEquals("sozzy", out("sozzy"))

        assertEquals(2, profile.addPersonalTerms("bruvva, soundz"))
        assertEquals("bruvva", out("bruvva"))
        assertEquals("soundz", out("soundx"))

        csm.onWordCommitted("sojji", "sozzi", "so", taps("sojji"), g, false, true, true)
        csm.flushPending()
        val reloaded = PersonalLanguageProfile().apply { importStateLines(profile.exportStateLines()) }
        assertEquals(1, reloaded.repairsFor("sojji")["sozzi"])
        assertTrue(reloaded.exportPersonalTerms { lexicon.contains(it) }.contains("inabit"))

        for (w in listOf("soz", "innit", "bruv")) assertEquals(w, out(w))
    }

    @Test
    fun correctsCommonTyposBeforeAndAfterCalibration() {
        for (samples in listOf(0, 8, 25)) {
            val spatial = PersonalSpatialCalibrator()
            val profile = PersonalLanguageProfile()
            val decoder = HybridTypingDecoder(lexicon, spatial, profile,
                CorrectionStateMachine(profile, spatial, lexicon), trigram, gru)
            for (k in g.keys) repeat(samples) { spatial.recordConfirmedTouch(k.cx, k.cy, k.char, g, true) }
            for (neural in listOf(false, true)) {
                for ((typed, expected) in typos + kept.associateWith { it }) {
                    val taps = typed.map { c -> val k = g.keyFor(c)!!; TapEvent(k.cx, k.cy, k.char) }
                    val r = decoder.decodeActiveWord(taps, g, emptyList(), neural)
                    assertEquals("$typed (samples=$samples, neural=$neural)", expected,
                        r.autoCommitCandidate?.word ?: r.literalTyped)
                }
            }
        }
    }
}
