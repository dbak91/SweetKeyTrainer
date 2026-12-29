package uk.co.dbak91.dabboard.engine.nlp

import uk.co.dbak91.dabboard.engine.learning.CorrectionStateMachine
import uk.co.dbak91.dabboard.engine.learning.PersonalLanguageProfile
import uk.co.dbak91.dabboard.engine.lexicon.BritishLexicon
import uk.co.dbak91.dabboard.engine.model.Aggressiveness
import uk.co.dbak91.dabboard.engine.model.DecodeResult
import uk.co.dbak91.dabboard.engine.model.KeyboardLayoutGeometry
import uk.co.dbak91.dabboard.engine.model.SuggestionCandidate
import uk.co.dbak91.dabboard.engine.model.TapEvent
import uk.co.dbak91.dabboard.engine.spatial.PersonalSpatialCalibrator
import uk.co.dbak91.dabboard.engine.spatial.TapScores
import kotlin.math.max

/**
 * DABBOARD 6-Component Hybrid Typing Decoder (Section 7):
 * Combines:
 *  1. British English (en-GB) Lexicon & Morphological Compound Validator
 *  2. Personal Vocabulary (Short/Long-Term Confidence)
 *  3. NIW Anisotropic 2x2 Spatial Touch-Probability Model
 *  4. Backoff Trigram Language Model + Personal Bigrams
 *  5. On-Device Int8 Quantised GRU Contextual Neural Language Model (.dbnn)
 *  6. Explicit Correction State Machine (Rejected-Pair Vetoes & Span Locks)
 *
 * Supports two-phase execution:
 *  - Tier 1 (`includeNeuralRescore = false`): synchronous deterministic + spatial + trigram decode (< 5 ms)
 *  - Tier 2 (`includeNeuralRescore = true`): adds Int8 GRU contextual neural rescoring (< 12 ms total)
 */
class HybridTypingDecoder(
    val lexicon: BritishLexicon,
    val spatialCalibrator: PersonalSpatialCalibrator,
    val personalProfile: PersonalLanguageProfile,
    val correctionStateMachine: CorrectionStateMachine,
    val trigramModel: BackoffTrigramModel,
    val neuralModel: QuantizedGruLanguageModel? = null
) {
    var aggressiveness: Aggressiveness = Aggressiveness.BALANCED
    var autoCapitalizeIAndProperNouns: Boolean = true

    /**
     * Decodes an active in-progress word tap sequence [taps] given preceding sentence [contextWords].
     */
    fun decodeActiveWord(
        taps: List<TapEvent>,
        geometry: KeyboardLayoutGeometry,
        contextWords: List<String> = emptyList(),
        includeNeuralRescore: Boolean = true,
        topSuggestionsLimit: Int = 3
    ): DecodeResult {
        val tStartNs = System.nanoTime()
        if (taps.isEmpty()) {
            val nextPreds = predictNextWordSuggestions(contextWords, includeNeuralRescore, topSuggestionsLimit)
            val elapsedMs = (System.nanoTime() - tStartNs) / 1_000_000.0
            return DecodeResult(
                literalTyped = "",
                suggestions = nextPreds,
                autoCommitCandidate = null,
                tier1LatencyMs = elapsedMs,
                tier2NeuralApplied = includeNeuralRescore && neuralModel != null,
                tier2LatencyMs = if (includeNeuralRescore) elapsedMs else 0.0
            )
        }

        val literalBuilder = StringBuilder(taps.size)
        for (tap in taps) {
            literalBuilder.append(tap.displayChar)
        }
        val literalTyped = literalBuilder.toString()
        val lowerLiteral = literalTyped.lowercase()

        val prev1 = contextWords.lastOrNull()
        val prev2 = if (contextWords.size >= 2) contextWords[contextWords.size - 2] else null

        val literalLexEntry = lexicon.lookup(lowerLiteral)
        val isCompoundValid = lexicon.isLegitimateHyphenatedOrCompound(literalTyped)
        val isPersonalTrusted = personalProfile.isUserProtectedWord(literalTyped) ||
            ((literalLexEntry == null || lexicon.isAmericanOnlyVariant(lowerLiteral)) && personalProfile.isTrustedWord(literalTyped))
        val isValidBritish = literalLexEntry != null && !lexicon.isAmericanOnlyVariant(lowerLiteral)
        val isUnknown = literalLexEntry == null && !isPersonalTrusted && !isCompoundValid
        val rareLiteral = isValidBritish && literalLexEntry!!.logProb < -11.2
        // Typing slips and misspellings get headroom only when the typed form is implausible.
        val slipSlack = when {
            isUnknown -> 0.62
            rareLiteral -> 0.82
            else -> 1.0
        }

        // 1. Score every physical tap against all keys using NIW 2x2 covariance model
        val perTap = Array(taps.size) { TapScores.empty() }
        val spatialBestBuilder = StringBuilder(taps.size)
        val plausibleFirstChars = HashSet<Char>(8)
        var plausibleMask = 0
        val keys = geometry.keys

        for (idx in taps.indices) {
            val tap = taps[idx]
            val scores = perTap[idx]
            if (!tap.hasSpatialData) {
                val kc = tap.resolvedChar.lowercaseChar()
                spatialBestBuilder.append(kc)
                val ki = TapScores.index(kc)
                if (ki >= 0) { scores[ki] = 0.0; plausibleMask = plausibleMask or (1 shl ki) }
                if (idx <= 1) plausibleFirstChars.add(kc)
                continue
            }
            val raw = rawTapScores(tap, geometry)
            // The seven most likely keys, best first.
            val top = IntArray(7) { -1 }
            for (k in raw.indices) {
                val s = raw[k]
                var p = 6
                if (top[6] >= 0 && s <= raw[top[6]]) continue
                while (p > 0 && (top[p - 1] < 0 || s > raw[top[p - 1]])) { top[p] = top[p - 1]; p-- }
                top[p] = k
            }
            val bestKey = keys[top[0]]
            val bestTapChar = bestKey.char
            spatialBestBuilder.append(bestTapChar)
            val topScore = raw[top[0]]

            for (k in raw.indices) {
                val key = keys[k]
                val miss = topScore - raw[k]
                val shaped = if (slipSlack >= 1.0 || miss <= 1.0) miss else {
                    val distance = kotlin.math.hypot(
                        ((bestKey.cx - key.cx) / geometry.keyPitchW).toDouble(),
                        ((bestKey.cy - key.cy) / geometry.keyPitchH).toDouble()
                    ).coerceAtMost(6.0)
                    val ceiling = 2.9 + (distance - 1.0).coerceAtLeast(0.0) * 2.0
                    val soft = 1.0 + (miss - 1.0) * slipSlack
                    // Mix the tight learned model with a slip ceiling; valid rare words keep more of it.
                    if (isUnknown) minOf(soft, ceiling) else 0.5 * (soft + minOf(soft, ceiling))
                }
                val ki = TapScores.index(key.char)
                if (ki >= 0) scores[ki] = -shaped.coerceAtMost(8.0)
            }

            for (rank in 0 until 7) {
                val k = top[rank]
                if (k < 0) break
                if (rank == 0 || (topScore - raw[k]) <= 9.0) {
                    val kc = keys[k].char.lowercaseChar()
                    if (idx == 0 || idx == 1) plausibleFirstChars.add(kc)
                    val ki = TapScores.index(kc)
                    if (ki >= 0) plausibleMask = plausibleMask or (1 shl ki)
                }
            }
        }
        val perTapScores = TapScores(perTap)
        plausibleFirstChars.add(lowerLiteral[0])
        if (lowerLiteral.length > 1) plausibleFirstChars.add(lowerLiteral[1])
        plausibleMask = plausibleMask or BritishLexicon.computeCharMask(lowerLiteral)
        val spatialBestLiteral = spatialBestBuilder.toString()

        // 2. Retrieve candidate words
        val candidatePool = LinkedHashMap<String, CandidateSeed>(96)

        fun registerSeed(displayWord: String, lexLogProb: Double, source: String) {
            val lw = displayWord.lowercase()
            val existing = candidatePool[lw]
            if (existing == null || (existing.source != "literal" && lexLogProb > existing.lexLogProb)) {
                candidatePool[lw] = CandidateSeed(displayWord, lw, lexLogProb, source)
            }
        }

        val literalBaseLexLogProb = when {
            literalLexEntry != null -> lexicon.effectiveBritishLogProb(literalLexEntry)
            isPersonalTrusted -> personalProfile.entryFor(lowerLiteral)?.let { personalPrior(it.longTermCount, it.explicitlyApproved) } ?: -6.4
            isCompoundValid -> -7.2
            taps.size <= 2 -> -12.0
            else -> -15.2 - 0.15 * minOf(taps.size, 10)
        }
        val literalCanonicalDisplay = when {
            isPersonalTrusted -> personalProfile.entryFor(lowerLiteral)?.canonicalWord ?: literalTyped
            literalLexEntry != null && autoCapitalizeIAndProperNouns && literalTyped == lowerLiteral &&
                (literalLexEntry.canonical == "I" || literalLexEntry.canonical[0].isUpperCase() || literalLexEntry.canonical.contains('-')) ->
                literalLexEntry.canonical
            else -> literalTyped
        }
        registerSeed(literalCanonicalDisplay, literalBaseLexLogProb, "literal")

        for (querySeed in setOf(lowerLiteral, spatialBestLiteral)) {
            val retrieved = lexicon.retrieveSpatialAndEditCandidates(
                primaryLiteral = querySeed,
                plausibleFirstChars = plausibleFirstChars,
                plausibleCharMask = plausibleMask,
                maxEditDist = if (taps.size >= 5) 2 else 1,
                maxCandidates = 96
            )
            for (entry in retrieved) {
                registerSeed(entry.canonical, lexicon.effectiveBritishLogProb(entry), "lexicon")
            }
        }

        for (comp in lexicon.findPrefixCompletions(lowerLiteral, limit = 8)) {
            if (comp.lower.length > taps.size && comp.logProb > -11.0) {
                registerSeed(comp.canonical, lexicon.effectiveBritishLogProb(comp), "completion")
            }
        }

        // Personal trusted vocabulary matches (exact, edit-distance <= 2, or prefix)
        for (pEntry in personalProfile.correctionTargets(lexicon::contains)) {
            val pw = pEntry.lowerWord
            if (pw.startsWith(lowerLiteral) ||
                BritishLexicon.boundedDamerauLevenshtein(lowerLiteral, pw, 2) <= 2 ||
                (spatialBestLiteral != lowerLiteral && BritishLexicon.boundedDamerauLevenshtein(spatialBestLiteral, pw, 2) <= 2)
            ) {
                registerSeed(pEntry.canonicalWord, personalPrior(pEntry.longTermCount, pEntry.explicitlyApproved), "personal")
            }
        }

        val repairs = personalProfile.repairsFor(lowerLiteral)
        for ((target, _) in repairs) {
            if (candidatePool.containsKey(target)) continue
            val entry = lexicon.lookup(target)
            if (entry != null) registerSeed(entry.canonical, lexicon.effectiveBritishLogProb(entry), "lexicon")
            else personalProfile.entryFor(target)?.let { registerSeed(it.canonicalWord, personalPrior(it.longTermCount, it.explicitlyApproved), "personal") }
        }

        personalProfile.expandAbbreviation(lowerLiteral)?.let { expanded ->
            registerSeed(expanded, -4.5, "abbreviation")
        }

        val tier1EndNs = System.nanoTime()

        val neuralScores: Map<String, Double> = if (includeNeuralRescore && neuralModel != null) {
            neuralModel.rescoreCandidates(contextWords, candidatePool.keys)
        } else {
            emptyMap()
        }

        val ranked = ArrayList<SuggestionCandidate>(candidatePool.size)
        val committable = ArrayList<SuggestionCandidate>(candidatePool.size)
        val literalSpatial = perTapScores.score(lowerLiteral)
        val contextScore = trigramModel.contextScorer(prev1, prev2)
        for ((lw, seed) in candidatePool) {
            val isExactLit = lw == lowerLiteral

            // Hard Veto: Never allow a candidate that the user explicitly rejected for this typed literal!
            if (!isExactLit && personalProfile.isCorrectionRejected(literalTyped, seed.displayWord, prev1)) {
                continue
            }

            val stripsIntentionalHyphen = literalTyped.contains('-') && !seed.displayWord.contains('-')

            var source = if (seed.source == "completion") "lexicon" else seed.source
            val wholeWordScore = if (source == "abbreviation") {
                literalSpatial
            } else {
                perTapScores.score(lw)
            }
            var spatialScore = wholeWordScore
            if (!isExactLit && lw.length > taps.size && lw.startsWith(lowerLiteral) && seed.lexLogProb > -11.0 &&
                !lw.substring(taps.size).startsWith("'")
            ) {
                val suffix = lw.length - taps.size
                val asCompletion = literalSpatial - (1.0 + 0.9 * minOf(suffix, 6))
                if (asCompletion > spatialScore) {
                    spatialScore = asCompletion
                    source = "completion"
                }
            }

            val lexPrior = seed.lexLogProb
            val observed = contextScore(lw)
            val ngramLp = observed ?: (lexPrior - 0.9)
            val contextLift = if (observed != null && (prev1 != null || observed > -4.0)) {
                ((observed - lexPrior) * 0.35).coerceIn(0.0, 2.0)
            } else 0.0
            val neuralLp = neuralScores[lw] ?: lexPrior
            val neuralLift = if (neuralScores.isNotEmpty() && neuralModel != null) {
                (neuralModel.contextLift(lw, neuralLp) * 0.35).coerceIn(-0.6, 1.2)
            } else 0.0
            val rawPersonal = personalProfile.personalScoreBoost(seed.displayWord, prev1)
            val repaired = repairs[lw]?.let { minOf(4.0, 1.5 + it) } ?: 0.0
            val personalBoost = repaired + if (isExactLit && isPersonalTrusted || source == "personal") rawPersonal.coerceAtMost(3.0)
                else minOf(1.2, rawPersonal * 0.35)

            var total = 1.0 * spatialScore +
                0.62 * lexPrior +
                contextLift +
                neuralLift +
                personalBoost

            if (stripsIntentionalHyphen) {
                total -= if (isCompoundValid || isPersonalTrusted) 18.0 else 7.5
            }
            val hyphenPenalty = if (!isExactLit && !literalTyped.contains('-') && seed.displayWord.contains('-')) 2.0 else 0.0
            total -= hyphenPenalty
            if (lw == LIKELY_CONTRACTIONS[lowerLiteral]) total += 2.5

            val casedOutput = applyInputCasing(literalTyped, seed.displayWord)

            val candidate = SuggestionCandidate(
                word = casedOutput,
                totalScore = total,
                spatialLogLik = spatialScore,
                lexicalLogProb = seed.lexLogProb,
                ngramLogProb = ngramLp,
                neuralLogProb = neuralLp,
                personalBoost = personalBoost,
                isExactLiteral = isExactLit,
                shouldAutoCommit = false,
                sourceTag = source
            )
            ranked.add(candidate)
            committable.add(
                if (source == "completion") candidate.copy(
                    totalScore = total - spatialScore + wholeWordScore,
                    spatialLogLik = wholeWordScore,
                    sourceTag = "lexicon"
                ) else candidate
            )
        }

        ranked.sortByDescending { it.totalScore }
        committable.sortByDescending { it.totalScore }

        // 5. Autocorrect decision uses only whole-word readings.
        val literalCandidate = ranked.firstOrNull { it.isExactLiteral }
        val topCandidate = committable.firstOrNull()

        val shouldAutoReplace = decideShouldAutoCommit(
            literalTyped = literalTyped,
            lowerLiteral = lowerLiteral,
            literalCandidate = literalCandidate,
            topCandidate = topCandidate,
            isLexicalValidBritishWord = isValidBritish,
            isCompoundValid = isCompoundValid,
            isPersonalTrusted = isPersonalTrusted,
            tapCount = taps.size
        )

        val finalAutoCommit = if (shouldAutoReplace && topCandidate != null) {
            topCandidate.copy(shouldAutoCommit = true)
        } else {
            null
        }

        val strip = buildThreeSlotStrip(literalTyped, literalCandidate, finalAutoCommit, ranked, topSuggestionsLimit)

        val endNs = System.nanoTime()
        val tier1Ms = (tier1EndNs - tStartNs) / 1_000_000.0
        val totalMs = (endNs - tStartNs) / 1_000_000.0

        return DecodeResult(
            literalTyped = literalTyped,
            suggestions = strip,
            autoCommitCandidate = finalAutoCommit,
            tier1LatencyMs = tier1Ms,
            tier2NeuralApplied = neuralScores.isNotEmpty(),
            tier2LatencyMs = if (neuralScores.isNotEmpty()) max(0.01, totalMs - tier1Ms) else 0.0
        )
    }

    private class RawTap(val tap: TapEvent, val geometry: KeyboardLayoutGeometry, val version: Int, val scores: DoubleArray)
    private val rawTaps = ArrayDeque<RawTap>()

    /** Earlier taps of the same word keep their scores between keystrokes. */
    private fun rawTapScores(tap: TapEvent, geometry: KeyboardLayoutGeometry): DoubleArray {
        val version = spatialCalibrator.version
        synchronized(rawTaps) {
            for (r in rawTaps) if (r.tap.x == tap.x && r.tap.y == tap.y && r.geometry === geometry && r.version == version) return r.scores
        }
        val scores = spatialCalibrator.scoreTouchArray(tap.x, tap.y, geometry)
        synchronized(rawTaps) {
            if (rawTaps.size >= 32) rawTaps.removeFirst()
            rawTaps.addLast(RawTap(tap, geometry, version, scores))
        }
        return scores
    }

    /**
     * When a press on Shift may have been meant for a nearby letter, offers the word that letter would make.
     * "Nd" becomes "and" when the Shift press sat just under the A.
     */
    fun recoverShiftSlip(
        result: DecodeResult,
        taps: List<TapEvent>,
        shift: TapEvent,
        index: Int,
        geometry: KeyboardLayoutGeometry,
        contextWords: List<String>
    ): DecodeResult {
        if (index !in taps.indices || taps.size < 2 || !taps[index].isUpperCase) return result
        val literal = result.literalTyped
        val lower = literal.lowercase()
        if (personalProfile.isUserProtectedWord(literal) || personalProfile.isTrustedWord(literal)) return result
        if (correctionStateMachine.isTemporarilyLocked(literal)) return result
        val litEntry = lexicon.lookup(lower)
        val litLex = litEntry?.let { lexicon.effectiveBritishLogProb(it) } ?: -15.0
        if (litLex > -10.5) return result

        val prev1 = contextWords.lastOrNull()
        val prev2 = contextWords.getOrNull(contextWords.size - 2)
        val posteriors = spatialCalibrator.getPosteriorsForGeometry(geometry)
        var best: SuggestionCandidate? = null
        for (k in geometry.keysWithinRadius(shift.x, shift.y, 1.25)) {
            if (!k.char.isLetter()) continue
            val word = lower.substring(0, index) + k.char + lower.substring(index)
            val entry = lexicon.lookup(word) ?: continue
            if (lexicon.isAmericanOnlyVariant(word)) continue
            val lex = lexicon.effectiveBritishLogProb(entry)
            if (lex < -11.0 || lex - litLex < 3.0) continue
            if (personalProfile.isCorrectionRejected(literal, entry.canonical, prev1)) continue
            val (u, v) = geometry.toNormalizedOffset(shift.x, shift.y, k)
            if (u * u + v * v > 1.25 * 1.25) continue
            val post = posteriors[k.char] ?: continue
            val spatial = -0.5 * minOf(post.mahalanobisSquared(u, v), 12.0)
            val ng = trigramModel.observedScore(word, prev1, prev2) ?: (lex - 0.9)
            val total = spatial + 0.62 * lex + ((ng - lex) * 0.35).coerceIn(0.0, 2.0)
            if (best == null || total > best.totalScore) {
                best = SuggestionCandidate(entry.canonical, total, spatial, lex, ng, lex, 0.0, false, false, SHIFT_SLIP)
            }
        }
        val found = best ?: return result
        val current = result.autoCommitCandidate
        // A strong ordinary correction of the same letters still wins.
        if (current != null && current.lexicalLogProb > found.lexicalLogProb + 1.5 &&
            current.word.length == literal.length) return result

        val auto = aggressiveness != Aggressiveness.OFF &&
            (aggressiveness != Aggressiveness.CONSERVATIVE || found.lexicalLogProb > -8.0)
        val cand = found.copy(shouldAutoCommit = auto)
        val litChip = result.suggestions.firstOrNull { it.isExactLiteral }?.copy(word = literal, shouldAutoCommit = false)
        val rest = result.suggestions.filter { !it.isExactLiteral && !it.word.equals(cand.word, true) }
            .map { it.copy(shouldAutoCommit = false) }
        val strip = if (auto) listOfNotNull(cand, litChip) + rest else listOfNotNull(litChip, cand) + rest
        return result.copy(suggestions = strip.take(maxOf(3, result.suggestions.size)), autoCommitCandidate = if (auto) cand else null)
    }

    /**
     * Next-word contextual prediction when between words (empty composing buffer).
     */
    fun predictNextWordSuggestions(
        contextWords: List<String>,
        includeNeural: Boolean = true,
        limit: Int = 3
    ): List<SuggestionCandidate> {
        val prev1 = contextWords.lastOrNull()
        val prev2 = if (contextWords.size >= 2) contextWords[contextWords.size - 2] else null

        val combined = LinkedHashMap<String, SuggestionCandidate>()

        // 1. Personal user phrase continuations take highest priority (e.g. "yorkshire" -> "puddings")
        if (prev1 != null) {
            for ((word, boost) in personalProfile.topPersonalContinuations(prev1, limit = limit)) {
                combined[word.lowercase()] = SuggestionCandidate(
                    word = word,
                    totalScore = -3.0 + boost,
                    spatialLogLik = 0.0,
                    lexicalLogProb = -5.0,
                    ngramLogProb = 0.0,
                    neuralLogProb = 0.0,
                    personalBoost = boost,
                    isExactLiteral = false,
                    shouldAutoCommit = false,
                    sourceTag = "personal-phrase"
                )
            }
        }

        // 2. Trigram / Bigram predictions
        val trigramPreds = trigramModel.predictNextWords(prev1, prev2, limit = 8)
        val neuralPreds = if (includeNeural && neuralModel != null) {
            neuralModel.predictNextWords(contextWords, topK = 6)
        } else emptyList()

        val allNextWords = (trigramPreds.map { it.first } + neuralPreds.map { it.first }).distinct()
        val neuralMap = if (includeNeural && neuralModel != null && allNextWords.isNotEmpty()) {
            neuralModel.rescoreCandidates(contextWords, allNextWords)
        } else emptyMap()

        for (w in allNextWords) {
            val lw = w.lowercase()
            if (lexicon.isAmericanOnlyVariant(lw)) continue
            val lexEntry = lexicon.lookup(lw) ?: continue
            val display = lexEntry.canonical
            val prior = lexicon.effectiveBritishLogProb(lexEntry)
            val ngScore = trigramModel.observedScore(lw, prev1, prev2) ?: (prior - 1.5)
            val nnScore = neuralMap[lw] ?: prior
            val pBoost = minOf(1.5, personalProfile.personalScoreBoost(display, prev1) * 0.4)
            val lift = if (neuralMap.isNotEmpty() && neuralModel != null) neuralModel.contextLift(lw, nnScore).coerceIn(-1.0, 3.0) else 0.0
            val total = 0.6 * ngScore + 0.4 * prior + 0.4 * lift + pBoost

            val existing = combined[lw]
            if (existing == null || total > existing.totalScore) {
                combined[lw] = SuggestionCandidate(
                    word = display,
                    totalScore = total,
                    spatialLogLik = 0.0,
                    lexicalLogProb = lexEntry.logProb,
                    ngramLogProb = ngScore,
                    neuralLogProb = nnScore,
                    personalBoost = pBoost,
                    isExactLiteral = false,
                    shouldAutoCommit = false,
                    sourceTag = if (neuralMap.isNotEmpty()) "hybrid-contextual" else "trigram"
                )
            }
        }

        return combined.values.sortedByDescending { it.totalScore }.take(limit)
    }

    private fun decideShouldAutoCommit(
        literalTyped: String,
        lowerLiteral: String,
        literalCandidate: SuggestionCandidate?,
        topCandidate: SuggestionCandidate?,
        isLexicalValidBritishWord: Boolean,
        isCompoundValid: Boolean,
        isPersonalTrusted: Boolean,
        tapCount: Int
    ): Boolean {
        if (aggressiveness == Aggressiveness.OFF) return false
        if (topCandidate == null) return false
        if (correctionStateMachine.isTemporarilyLocked(literalTyped)) return false
        if (isPersonalTrusted) return false

        // Never auto-replace single letters except lowercase "i" -> "I"
        if (tapCount == 1) {
            return literalTyped == "i" && topCandidate.word == "I" && autoCapitalizeIAndProperNouns
        }

        // If top candidate IS the exact literal (only differing by canonical casing/apostrophe like "yorkshire" -> "Yorkshire" or "im" -> "I'm")
        if (topCandidate.isExactLiteral) {
            return topCandidate.word != literalTyped && autoCapitalizeIAndProperNouns
        }

        // Do not auto-complete into a much longer suffix word on Space (completions belong in suggestion strip, not forced on Space!)
        if (topCandidate.sourceTag == "completion" && topCandidate.word.length > tapCount + 1) {
            return false
        }

        // Protect legitimate hyphenated compounds ("air-frying", "Wi-Fi", "well-known") from ever being overwritten
        if (isCompoundValid) return false
        if (literalTyped.contains('-') && !topCandidate.word.contains('-') && aggressiveness != Aggressiveness.AGGRESSIVE) {
            return false
        }

        val litScore = literalCandidate?.totalScore ?: -999.0
        val margin = topCandidate.totalScore - litScore

        // Same-letters apostrophe/capitalisation restoration ("dont" -> "don't", "theyre" -> "they're")
        val strippedTop = topCandidate.word.lowercase().replace("'", "")
        if (strippedTop == lowerLiteral) {
            val top = topCandidate.word.lowercase()
            if (top == LIKELY_CONTRACTIONS[lowerLiteral]) return margin >= -0.35
            return margin >= if (isLexicalValidBritishWord && top.contains('\'')) 1.8 else -0.35
        }

        // If typed string is ALREADY a valid British English word (e.g. "form" vs "from", "there" vs "three", "colour"):
        // only replace when spatial touch distribution + sentence context overwhelmingly prove the neighbour was intended!
        if (isLexicalValidBritishWord) {
            val requiredValidMargin = when (aggressiveness) {
                Aggressiveness.CONSERVATIVE -> 4.10
                Aggressiveness.BALANCED -> 2.45
                Aggressiveness.AGGRESSIVE -> 1.45
                Aggressiveness.OFF -> Double.POSITIVE_INFINITY
            }
            val rare = (literalCandidate?.lexicalLogProb ?: 0.0) < -11.2 && topCandidate.lexicalLogProb > -9.5
            return margin >= if (rare) requiredValidMargin * 0.5 else requiredValidMargin
        }

        val lexGap = topCandidate.lexicalLogProb - (literalCandidate?.lexicalLogProb ?: -20.0)
        if (lexGap < 2.5) return false

        // Out-of-vocabulary typo (e.g. "thrre" -> "three", "teh" -> "the", "favourute" -> "favourite"):
        val requiredOovMargin = when (aggressiveness) {
            Aggressiveness.CONSERVATIVE -> 1.90
            Aggressiveness.BALANCED -> 0.65
            Aggressiveness.AGGRESSIVE -> -0.25
            Aggressiveness.OFF -> Double.POSITIVE_INFINITY
        }
        return margin >= requiredOovMargin
    }

    private fun buildThreeSlotStrip(
        literalTyped: String,
        literalCandidate: SuggestionCandidate?,
        autoCommit: SuggestionCandidate?,
        ranked: List<SuggestionCandidate>,
        limit: Int
    ): List<SuggestionCandidate> {
        val out = ArrayList<SuggestionCandidate>(limit)
        val addedWords = HashSet<String>(limit * 2)

        if (autoCommit != null) {
            out.add(autoCommit)
            addedWords.add(autoCommit.word.lowercase())
            // Always keep the user's exact literal in slot 2 so they can 1-tap override before pressing Space!
            val litChip = (literalCandidate ?: SuggestionCandidate(
                word = literalTyped,
                totalScore = autoCommit.totalScore - 1.0,
                spatialLogLik = 0.0,
                lexicalLogProb = -10.0,
                ngramLogProb = -6.0,
                neuralLogProb = -6.0,
                personalBoost = 0.0,
                isExactLiteral = true,
                shouldAutoCommit = false,
                sourceTag = "literal"
            )).copy(word = literalTyped, shouldAutoCommit = false)
            if (addedWords.add(litChip.word.lowercase())) {
                out.add(litChip)
            }
        } else if (literalCandidate != null && addedWords.add(literalTyped.lowercase())) {
            out.add(literalCandidate.copy(word = literalTyped, shouldAutoCommit = false))
        }

        for (c in ranked) {
            if (out.size >= limit) break
            val display = if (c.isExactLiteral && autoCommit == null && c.word == literalTyped) literalTyped else c.word
            if (addedWords.add(display.lowercase())) {
                out.add(c.copy(word = display, shouldAutoCommit = false))
            }
        }
        return out
    }

    private fun applyInputCasing(typedLiteral: String, candidateCanonical: String): String {
        if (typedLiteral.isEmpty() || candidateCanonical.isEmpty()) return candidateCanonical
        // ALL CAPS input (length >= 2) -> ALL CAPS output
        if (typedLiteral.length >= 2 && typedLiteral.all { !it.isLetter() || it.isUpperCase() } && typedLiteral.any { it.isLetter() }) {
            return candidateCanonical.uppercase()
        }
        // Title Case input -> Title Case output (preserving internal capitals like Wi-Fi or InputMethodService)
        if (typedLiteral[0].isUpperCase()) {
            return candidateCanonical.replaceFirstChar { it.uppercaseChar() }
        }
        return candidateCanonical
    }


    private fun personalPrior(uses: Int, saved: Boolean): Double =
        (if (saved) -6.8 else -7.6) + kotlin.math.ln(1.0 + uses.coerceAtMost(40)) * 0.5

    private data class CandidateSeed(
        val displayWord: String,
        val lowerWord: String,
        val lexLogProb: Double,
        val source: String
    )

    companion object {
        const val SHIFT_SLIP = "shift-slip"
        private val LIKELY_CONTRACTIONS: Map<String, String> = listOf(
            "i'm", "i've", "can't", "won't", "don't", "doesn't", "didn't", "isn't", "aren't", "wasn't",
            "weren't", "hasn't", "haven't", "hadn't", "wouldn't", "couldn't", "shouldn't", "you're",
            "you've", "you'll", "they're", "they've", "they'll", "we've", "that's", "what's", "there's",
            "here's", "who's"
        ).associate { it.replace("'", "") to it }
    }
}
