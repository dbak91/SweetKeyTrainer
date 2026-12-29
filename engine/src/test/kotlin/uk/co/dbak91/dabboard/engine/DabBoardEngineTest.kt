package uk.co.dbak91.dabboard.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import uk.co.dbak91.dabboard.engine.benchmark.SimulatedHumanThumbProfile
import uk.co.dbak91.dabboard.engine.benchmark.TypingBenchmarkHarness
import uk.co.dbak91.dabboard.engine.learning.CorrectionStateMachine
import uk.co.dbak91.dabboard.engine.learning.PersonalLanguageProfile
import uk.co.dbak91.dabboard.engine.learning.WordCommitState
import uk.co.dbak91.dabboard.engine.lexicon.BritishLexicon
import uk.co.dbak91.dabboard.engine.model.HandMode
import uk.co.dbak91.dabboard.engine.model.KeyboardLayoutGeometry
import uk.co.dbak91.dabboard.engine.model.Orientation
import uk.co.dbak91.dabboard.engine.model.PostureProfile
import uk.co.dbak91.dabboard.engine.model.TapEvent
import uk.co.dbak91.dabboard.engine.nlp.BackoffTrigramModel
import uk.co.dbak91.dabboard.engine.nlp.HybridTypingDecoder
import uk.co.dbak91.dabboard.engine.nlp.QuantizedGruLanguageModel
import uk.co.dbak91.dabboard.engine.spatial.PersonalSpatialCalibrator
import uk.co.dbak91.dabboard.engine.training.CalibrationMode
import uk.co.dbak91.dabboard.engine.training.TrainingEngine
import uk.co.dbak91.dabboard.engine.training.TrainingStage
import java.io.File
import java.util.Locale
import java.util.Random

class DabBoardEngineTest {

    companion object {
        lateinit var lexicon: BritishLexicon
        lateinit var trigram: BackoffTrigramModel
        lateinit var neuralGru: QuantizedGruLanguageModel

        @JvmStatic
        @BeforeClass
        fun setUpAssets() {
            lexicon = BritishLexicon.loadDefaultFromClasspath()
            trigram = BackoffTrigramModel.loadDefaultFromClasspath()
            neuralGru = QuantizedGruLanguageModel.loadDefaultFromClasspath()
        }
    }

    private fun tapsForLiteral(word: String, geometry: KeyboardLayoutGeometry): List<TapEvent> {
        return word.mapIndexed { idx, ch ->
            val key = geometry.keyFor(ch.lowercaseChar())
                ?: error("No key in layout for '$ch'")
            TapEvent(
                x = key.cx,
                y = key.cy,
                geometricChar = key.char,
                isUpperCase = ch.isUpperCase(),
                timestampMs = 10_000L + idx * 120L
            )
        }
    }

    @Test
    fun `test British English default orthography and never converts UK to US`() {
        assertTrue("Expected >= 30,000 British English lexicon words, got ${lexicon.size}", lexicon.size >= 30_000)

        val geometry = KeyboardLayoutGeometry.buildStandardUkQwerty()
        val spatial = PersonalSpatialCalibrator()
        val profile = PersonalLanguageProfile()
        val csm = CorrectionStateMachine(profile, spatial, lexicon)
        val decoder = HybridTypingDecoder(lexicon, spatial, profile, csm, trigram, neuralGru)

        val ukWords = listOf(
            "colour", "favourite", "organise", "realise", "centre", "theatre",
            "travelling", "cancelled", "Yorkshire", "puddings", "aubergine", "courgette"
        )
        for (ukWord in ukWords) {
            val res = decoder.decodeActiveWord(tapsForLiteral(ukWord, geometry), geometry, listOf("my"))
            val committed = res.autoCommitCandidate?.word ?: res.literalTyped
            assertEquals("Legitimate British word '$ukWord' must NEVER be converted to US spelling", ukWord.lowercase(), committed.lowercase())
        }

        // Verify typo 'coloyr' or 'favourute' corrects to UK 'colour' / 'favourite', NEVER 'color' / 'favorite'
        val typoColour = decoder.decodeActiveWord(tapsForLiteral("coloyr", geometry), geometry, listOf("my", "favourite"))
        assertEquals("colour", (typoColour.autoCommitCandidate?.word ?: typoColour.suggestions.first().word).lowercase())

        val typoFavourite = decoder.decodeActiveWord(tapsForLiteral("favourute", geometry), geometry, listOf("my"))
        assertEquals("favourite", (typoFavourite.autoCommitCandidate?.word ?: typoFavourite.suggestions.first().word).lowercase())
    }

    @Test
    fun `test Section 6 CRITICAL acceptance case - air-frying yorkshire puddings never fights user`() {
        val geometry = KeyboardLayoutGeometry.buildStandardUkQwerty()
        val spatial = PersonalSpatialCalibrator()
        val profile = PersonalLanguageProfile()
        val csm = CorrectionStateMachine(profile, spatial, lexicon)
        val decoder = HybridTypingDecoder(lexicon, spatial, profile, csm, trigram, neuralGru)

        // 1. Even out-of-the-box, "air-frying" is recognized as a legitimate hyphenated compound and NOT ruined into "airdrying"
        val tapsAirFrying = tapsForLiteral("air-frying", geometry)
        val initialDecode = decoder.decodeActiveWord(
            taps = tapsAirFrying,
            geometry = geometry,
            contextWords = listOf("I", "am", "going", "to", "be")
        )
        val initialCommitted = initialDecode.autoCommitCandidate?.word ?: initialDecode.literalTyped
        assertEquals("air-frying", initialCommitted)

        // 2. Simulate the EXACT Section 6 failure mode:
        // Suppose an earlier aggressive pass auto-corrected "air-frying" -> "airdrying",
        // and the user manually went back and restored "air-frying".
        val autoSpan = csm.onWordCommitted(
            typedLiteral = "air-frying",
            finalCommittedForm = "airdrying",
            prevWordContext = "be",
            tapEvents = tapsAirFrying,
            geometry = geometry,
            wasAutoCorrected = true,
            wasSuggestionChipTapped = false,
            wereSuggestionsShown = true
        )
        assertEquals(WordCommitState.AUTOMATICALLY_CORRECTED, autoSpan.state)

        // User manually changes "airdrying" back to "air-frying" in the editor
        csm.onManualWordEditedInBuffer(
            beforeEditWord = "airdrying",
            afterEditWord = "air-frying",
            prevWordContext = "be"
        )
        assertEquals(WordCommitState.REVERTED_AUTOMATIC_CORRECTION, autoSpan.state)
        assertTrue(profile.isCorrectionRejected("air-frying", "airdrying", "be"))
        assertTrue(profile.isTrustedWord("air-frying"))

        // 3. Persist across simulated application restart!
        val exportedLines = profile.exportStateLines()
        val reloadedProfile = PersonalLanguageProfile().apply { importStateLines(exportedLines) }
        val reloadedSpatial = PersonalSpatialCalibrator()
        val reloadedCsm = CorrectionStateMachine(reloadedProfile, reloadedSpatial, lexicon)
        val reloadedDecoder = HybridTypingDecoder(lexicon, reloadedSpatial, reloadedProfile, reloadedCsm, trigram, neuralGru)

        assertTrue("Rejection rule must persist across app restarts", reloadedProfile.isCorrectionRejected("air-frying", "airdrying", "be"))
        assertTrue("Learned intentional word must persist across app restarts", reloadedProfile.isTrustedWord("air-frying"))

        // Type the full acceptance sentence after restart: "I am going to be air-frying some yorkshire puddings"
        val sentenceWords = listOf("I", "am", "going", "to", "be", "air-frying", "some", "yorkshire", "puddings")
        val committedSentence = ArrayList<String>()
        for (w in sentenceWords) {
            val res = reloadedDecoder.decodeActiveWord(tapsForLiteral(w, geometry), geometry, committedSentence)
            val outWord = res.autoCommitCandidate?.word ?: res.literalTyped
            assertFalse("Must NEVER revert air-frying to airdrying!", outWord.equals("airdrying", ignoreCase = true))
            committedSentence.add(outWord)
        }
        assertEquals(
            "i am going to be air-frying some yorkshire puddings",
            committedSentence.joinToString(" ").lowercase()
        )
    }

    @Test
    fun `test Section 6 regression suite for technical, proper, and hyphenated expressions`() {
        val geometry = KeyboardLayoutGeometry.buildStandardUkQwerty()
        val spatial = PersonalSpatialCalibrator()
        val profile = PersonalLanguageProfile()
        val csm = CorrectionStateMachine(profile, spatial, lexicon)
        val decoder = HybridTypingDecoder(lexicon, spatial, profile, csm, trigram, neuralGru)

        val regressionPhrases = listOf(
            listOf("air-frying"),
            listOf("Yorkshire", "puddings"),
            listOf("air", "fryer"),
            listOf("Wi-Fi"),
            listOf("software", "development"),
            listOf("Android", "applications"),
            listOf("Edinburgh", "Manchester", "Worcestershire"),
            listOf("Bayesian", "covariance", "microservices", "Kotlin"),
            listOf("well-known", "on-device", "self-learning")
        )

        for (phrase in regressionPhrases) {
            val ctx = ArrayList<String>()
            for (word in phrase) {
                val res = decoder.decodeActiveWord(tapsForLiteral(word, geometry), geometry, ctx)
                val committed = res.autoCommitCandidate?.word ?: res.literalTyped
                assertEquals(
                    "Regression word '$word' was unexpectedly altered to '$committed'",
                    word.lowercase(),
                    committed.lowercase()
                )
                ctx.add(committed)
            }
        }
    }

    @Test
    fun `test NIW 2x2 anisotropic spatial calibration improves shifted thumb accuracy and survives resize`() {
        val geometry = KeyboardLayoutGeometry.buildStandardUkQwerty(1080f, 640f)
        val calibrator = PersonalSpatialCalibrator()
        // Strong systematic thumb offset (+0.44 key-widths right, +0.16 down, diagonal skew) — crosses static geometric hitbox border!
        val shiftedUser = SimulatedHumanThumbProfile(
            leftBiasU = 0.44,
            leftBiasV = 0.16,
            rightBiasU = -0.42,
            rightBiasV = 0.18,
            sigmaMajor = 0.22,
            sigmaMinor = 0.14,
            leftTiltRad = 0.48,
            rightTiltRad = -0.48
        )

        val evalLetters = "thequickbrownfoxjumpsoverthelazydogtherefromquietfriendyorkshire"
        val testRng = Random(77L)
        val evalSamples = evalLetters.map { ch ->
            ch to shiftedUser.sampleTapForChar(ch, false, geometry, testRng, 1000L)!!
        }

        // Before calibration: count single-tap accuracy
        val preCorrect = evalSamples.count { (intended, tap) ->
            calibrator.predictMostLikelyKey(tap.x, tap.y, geometry).first == intended
        }
        val preAcc = preCorrect.toDouble() / evalSamples.size

        // Train NIW spatial calibrator with 22 observations per letter
        val trainRng = Random(88L)
        for (rep in 1..22) {
            for (ch in 'a'..'z') {
                val tap = shiftedUser.sampleTapForChar(ch, false, geometry, trainRng, 2000L + rep * 100L)!!
                calibrator.recordConfirmedTouch(
                    rawX = tap.x,
                    rawY = tap.y,
                    confirmedIntendedChar = ch,
                    geometry = geometry,
                    isExplicitCalibrationOrRetype = true
                )
            }
        }
        calibrator.calibrationSessionsCompleted = 1

        // After calibration: accuracy must improve substantially!
        val postCorrect = evalSamples.count { (intended, tap) ->
            calibrator.predictMostLikelyKey(tap.x, tap.y, geometry).first == intended
        }
        val postAcc = postCorrect.toDouble() / evalSamples.size
        println(String.format(Locale.US, "Single-key spatial accuracy: Pre-Calibration=%.1f%% -> Post-Calibration=%.1f%%", preAcc * 100, postAcc * 100))
        assertTrue("Expected Post-Calibration accuracy ($postAcc) > Pre-Calibration ($preAcc + 0.12)", postAcc > preAcc + 0.12)

        // Verify non-zero off-diagonal covariance (covUV != 0) learned for diagonal thumb skew on 'e'
        val postE = calibrator.getPosteriorsForGeometry(geometry)['e']
        assertNotNull(postE)
        assertTrue("Expected learned rightward mean muU > 0.25 for 'e', got ${postE!!.muU}", postE.muU > 0.25)
        assertTrue("Expected anisotropic off-diagonal covariance |covUV| > 0.002, got ${postE.covUV}", kotlin.math.abs(postE.covUV) > 0.002)

        // Resize keyboard height to 780px and widthScale to 0.85 (e.g. user customised dimensions!)
        val resizedGeometry = KeyboardLayoutGeometry.buildStandardUkQwerty(
            totalWidthPx = 1080f,
            keyboardBodyHeightPx = 780f,
            posture = PostureProfile(Orientation.PORTRAIT, HandMode.TWO_THUMB),
            widthScale = 0.85f
        )
        val resizedEvalRng = Random(77L)
        val resizedCorrect = evalLetters.count { ch ->
            val tap = shiftedUser.sampleTapForChar(ch, false, resizedGeometry, resizedEvalRng, 5000L)!!
            calibrator.predictMostLikelyKey(tap.x, tap.y, resizedGeometry).first == ch
        }
        val resizedAcc = resizedCorrect.toDouble() / evalLetters.length
        println(String.format(Locale.US, "Resized keyboard (85%% width, 780px height) retained calibrated accuracy: %.1f%%", resizedAcc * 100))
        assertTrue("Learned spatial calibration must survive keyboard resizing without loss!", resizedAcc > preAcc + 0.12)
    }

    @Test
    fun `test Privacy guards - zero learning in password fields, incognito mode, or paused learning`() {
        val profile = PersonalLanguageProfile()
        profile.observeCommittedWord("MySecretPass123", "is", isKnownDictionaryWord = false, isSensitiveField = true)
        assertTrue("Must NEVER learn from password/sensitive fields", profile.getAllLearnedWords().isEmpty())

        profile.incognitoMode = true
        profile.observeCommittedWord("IncognitoTerm", "in", isKnownDictionaryWord = false, isSensitiveField = false)
        assertTrue("Must NEVER learn while Incognito Mode is active", profile.getAllLearnedWords().isEmpty())

        profile.incognitoMode = false
        profile.learningPaused = true
        profile.observeCommittedWord("PausedTerm", "in", isKnownDictionaryWord = false, isSensitiveField = false)
        assertTrue("Must NEVER learn while Learning is Paused", profile.getAllLearnedWords().isEmpty())
    }

    @Test
    fun `test 7-Stage Training Library has over 1000 prompts and supports pause resume and skip`() {
        val calibrator = PersonalSpatialCalibrator()
        val prompts = TrainingEngine.loadDefaultPromptsFromClasspath()
        val engine = TrainingEngine(prompts, calibrator)

        assertTrue("Expected > 1,000 training prompts, got ${engine.totalLibrarySize}", engine.totalLibrarySize > 1000)
        for (stage in TrainingStage.entries) {
            assertTrue("Stage $stage should be non-empty", engine.countForStage(stage) >= 25)
        }

        val quickQueue = engine.startSession(CalibrationMode.QUICK_CALIBRATION)
        assertEquals(16, quickQueue.size)
        val first = engine.currentPrompt()!!
        engine.completeCurrentPrompt(first.targetText, first.targetText.length - 1, first.targetText.length, first.targetText.length, 4500L)
        engine.skipCurrentPrompt()
        assertEquals(2, engine.activeQueueIndex)

        // Pause & resume round-trip
        val saved = engine.exportProgressLines()
        val resumedEngine = TrainingEngine(prompts, calibrator).apply { importProgressLines(saved) }
        assertTrue(resumedEngine.hasActiveResumableSession())
        assertEquals(2, resumedEngine.activeQueueIndex)
    }

    @Test
    fun `test Full Measurable Benchmark Suite and export calibration SVG plot`() {
        val harness = TypingBenchmarkHarness(lexicon, trigram, neuralGru)
        val reports = harness.runFullComparisonSuite()

        println("\n==================== DABBOARD MEASURABLE BENCHMARK REPORT ====================")
        for (r in reports) {
            println(
                String.format(
                    Locale.US,
                    "%-62s | WER: %5.1f%% | CER: %5.1f%% | KeyHit: %5.1f%% | Top1: %5.1f%% | Top3: %5.1f%% | Spoil: %4.1f%% | Recur: %4.0f%% | P50: %4.2f ms | P95: %4.2f ms",
                    r.systemName,
                    r.wordErrorRate * 100,
                    r.characterErrorRate * 100,
                    r.calibratedKeyHitAccuracy * 100,
                    r.top1CorrectionAccuracy * 100,
                    r.top3SuggestionAccuracy * 100,
                    r.falseAutocorrectionRate * 100,
                    r.rejectedCorrectionRecurrenceRate * 100,
                    r.p50LatencyMs,
                    r.p95LatencyMs
                )
            )
        }
        println("==============================================================================\n")

        val baseline = reports[0]
        val fullCalibrated = reports[3]

        assertTrue("Full calibrated WER (${fullCalibrated.wordErrorRate}) must beat static baseline WER (${baseline.wordErrorRate})",
            fullCalibrated.wordErrorRate < baseline.wordErrorRate)
        assertEquals("Rejected-correction recurrence rate must be 0.0%!", 0.0, fullCalibrated.rejectedCorrectionRecurrenceRate, 1e-6)
        assertTrue("Suggestion P50 latency (${fullCalibrated.p50LatencyMs} ms) must be < 20 ms target",
            fullCalibrated.p50LatencyMs < 20.0)

        // Generate real learned 2-sigma calibration SVG plot
        val geometry = KeyboardLayoutGeometry.buildStandardUkQwerty(1080f, 640f)
        val plotCalibrator = PersonalSpatialCalibrator()
        val samples = harness.runSimulatedCalibrationTraining(
            plotCalibrator,
            geometry,
            SimulatedHumanThumbProfile(),
            promptCount = 85,
            rng = Random(42L)
        )
        val svg = harness.generateCalibrationSvgPlot(plotCalibrator, geometry, samples)
        assertTrue(svg.contains("<ellipse"))
        val outSvg = File("build/reports/calibration_learned_distributions.svg")
        outSvg.parentFile?.mkdirs()
        outSvg.writeText(svg, Charsets.UTF_8)
        assertTrue(outSvg.exists() && outSvg.length() > 3000)
    }
}
