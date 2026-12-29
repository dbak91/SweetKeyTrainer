package uk.co.dbak91.dabboard.engine.learning

import kotlin.math.ln
import kotlin.math.min

data class LearnedWordEntry(
    var canonicalWord: String,
    val lowerWord: String,
    var shortTermWeight: Double = 0.0,
    var longTermCount: Int = 0,
    var explicitlyApproved: Boolean = false,
    var revertedFromAutocorrectCount: Int = 0,
    var lastSeenTimestampMs: Long = System.currentTimeMillis()
) {
    /**
     * Confidence score in [0.0, 1.0].
     * Single accidental OOV typos stay at confidence ~0.25 (below promotion threshold 0.70),
     * whereas explicit dictionary additions, manual correction reversions, or >= 3 consistent
     * intentional uses cross >= 0.75 into trusted personal vocabulary.
     */
    val confidence: Double
        get() {
            if (explicitlyApproved) return 1.0
            if (revertedFromAutocorrectCount >= 1) return min(1.0, 0.85 + 0.05 * revertedFromAutocorrectCount)
            // Two deliberate or three ordinary uses are enough to treat a spelling as intentional.
            if (longTermCount >= 3 || (longTermCount >= 2 && shortTermWeight >= 2.6)) return 0.8
            val combined = longTermCount * 0.26 + shortTermWeight * 0.14
            return combined.coerceIn(0.0, 0.96)
        }

    val isTrustedPersonalWord: Boolean
        get() = confidence >= PROMOTION_CONFIDENCE_THRESHOLD

    companion object {
        const val PROMOTION_CONFIDENCE_THRESHOLD = 0.70
    }
}

data class RejectedCorrectionRule(
    val originalForm: String,
    val rejectedReplacement: String,
    val contextPrevWord: String?, // null or "*" means global context; specific word adds extra contextual weight
    var rejectCount: Int = 1,
    var acceptOverrideCount: Int = 0,
    var lastUpdatedMs: Long = System.currentTimeMillis()
) {
    val confidence: Double
        get() {
            val net = rejectCount - acceptOverrideCount * 0.5
            return (net / (net + 0.5)).coerceIn(0.0, 1.0)
        }

    val isHardVetoActive: Boolean
        get() = rejectCount > acceptOverrideCount
}

/**
 * Continuous Personal Vocabulary, User Phrase Bigrams, & Rejected-Correction Memory (Sections 5, 6, 10, 14).
 *
 * Respects privacy flags strictly: when [incognitoMode] or [learningPaused] is true,
 * zero observations are recorded.
 */
class PersonalLanguageProfile {
    var incognitoMode: Boolean = false
    var learningPaused: Boolean = false

    private var decayTick = 0
    private var targets: List<LearnedWordEntry>? = null
    private val words = HashMap<String, LearnedWordEntry>()
    private val userBigrams = HashMap<Pair<String, String>, Int>()
    private val userAbbreviations = HashMap<String, String>() // e.g. "omw" -> "on my way"
    // Typos the user repaired themselves: mistyped -> intended -> times seen.
    private val userRepairs = HashMap<String, HashMap<String, Int>>()
    // Keyed by Pair(originalLower, rejectedLower)
    private val rejectedPairs = HashMap<Pair<String, String>, MutableList<RejectedCorrectionRule>>()

    @Synchronized
    fun canLearn(isSensitiveField: Boolean = false): Boolean {
        return !isSensitiveField && !incognitoMode && !learningPaused
    }

    /**
     * Passive everyday commit observation. Decays short-term weights slightly and increments
     * observation count; promotes to trusted word only after repeated consistent intentional usage.
     */
    @Synchronized
    fun observeCommittedWord(
        word: String,
        prevWord: String?,
        isKnownDictionaryWord: Boolean,
        wasDeliberatelyRetainedUnusual: Boolean = false,
        isSensitiveField: Boolean = false,
        timestampMs: Long = System.currentTimeMillis()
    ) {
        if (!canLearn(isSensitiveField)) return
        val clean = word.trim()
        if (clean.isEmpty() || clean.none { it.isLetter() }) return
        val lower = clean.lowercase()
        targets = null

        // Apply the gentle short-term decay in batches to keep each commit cheap.
        if (++decayTick >= 20) {
            decayTick = 0
            val factor = Math.pow(0.985, 20.0)
            for (entry in words.values) entry.shortTermWeight *= factor
            pruneIfNeeded()
        }

        val weightBump = if (wasDeliberatelyRetainedUnusual) 1.6 else 1.0
        if (!isKnownDictionaryWord && !isLearnableTerm(clean)) return

        val existing = words[lower]
        if (existing != null) {
            existing.shortTermWeight += weightBump
            existing.longTermCount += 1
            existing.lastSeenTimestampMs = timestampMs
            // A capital at the start of a sentence should not become the permanent spelling.
            if (!existing.explicitlyApproved && clean == lower && existing.canonicalWord != lower) {
                existing.canonicalWord = lower
            }
        } else if (isKnownDictionaryWord && !wasDeliberatelyRetainedUnusual && !clean.contains('-')) {
            words[lower] = LearnedWordEntry(
                canonicalWord = if (clean.length > 1 && clean == clean.uppercase()) lower else clean.replaceFirstChar { it.lowercaseChar() },
                lowerWord = lower,
                shortTermWeight = 0.8,
                longTermCount = 1,
                lastSeenTimestampMs = timestampMs
            )
        } else if (!isKnownDictionaryWord || wasDeliberatelyRetainedUnusual || clean.contains('-')) {
            words[lower] = LearnedWordEntry(
                canonicalWord = if (prevWord.isNullOrBlank() && clean.length > 1 && clean.drop(1) == clean.drop(1).lowercase()) lower else clean,
                lowerWord = lower,
                shortTermWeight = weightBump,
                longTermCount = 1,
                lastSeenTimestampMs = timestampMs
            )
        } else {
            // Track personal frequency boost even for dictionary words the user favours heavily
            words[lower] = LearnedWordEntry(
                canonicalWord = clean,
                lowerWord = lower,
                shortTermWeight = 0.8,
                longTermCount = 1,
                lastSeenTimestampMs = timestampMs
            )
        }

        if (!prevWord.isNullOrBlank()) {
            val pl = prevWord.trim().lowercase()
            if (pl.isNotEmpty()) {
                val key = pl to lower
                // Only promote bigram into permanent user phrases once word is dictionary-valid or trusted
                if (isKnownDictionaryWord || (words[lower]?.isTrustedPersonalWord == true)) {
                    userBigrams[key] = (userBigrams[key] ?: 0) + 1
                }
            }
        }
    }

    /**
     * Explicit user addition ("+ Add to dictionary"). Immediately grants 1.0 confidence.
     */
    @Synchronized
    fun addExplicitPersonalWord(word: String, timestampMs: Long = System.currentTimeMillis()) {
        val clean = word.trim()
        if (clean.isEmpty()) return
        val lower = clean.lowercase()
        targets = null
        val entry = words.getOrPut(lower) {
            LearnedWordEntry(canonicalWord = clean, lowerWord = lower)
        }
        entry.canonicalWord = clean
        entry.explicitlyApproved = true
        entry.longTermCount = maxOf(entry.longTermCount, 1)
        entry.shortTermWeight += 3.0
        entry.lastSeenTimestampMs = timestampMs
    }

    /**
     * Strong negative feedback when the user reverts an automatic correction or explicitly blocks a suggestion:
     *   e.g. originalForm = "air-frying", rejectedReplacement = "airdrying", prevWord = "be"
     */
    @Synchronized
    fun recordRejectedCorrection(
        originalForm: String,
        rejectedReplacement: String,
        prevWord: String?,
        isSensitiveField: Boolean = false,
        timestampMs: Long = System.currentTimeMillis()
    ) {
        if (!canLearn(isSensitiveField)) return
        val origClean = originalForm.trim()
        val rejClean = rejectedReplacement.trim()
        if (origClean.isEmpty() || rejClean.isEmpty()) return
        val origLower = origClean.lowercase()
        val rejLower = rejClean.lowercase()
        if (origLower == rejLower) return

        val key = origLower to rejLower
        val list = rejectedPairs.getOrPut(key) { ArrayList() }
        val ctxNorm = prevWord?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

        // Update or insert global rule + contextual rule
        val globalRule = list.firstOrNull { it.contextPrevWord == null }
        if (globalRule != null) {
            globalRule.rejectCount += 1
            globalRule.lastUpdatedMs = timestampMs
        } else {
            list.add(RejectedCorrectionRule(origClean, rejClean, null, rejectCount = 1, lastUpdatedMs = timestampMs))
        }

        if (ctxNorm != null) {
            val ctxRule = list.firstOrNull { it.contextPrevWord == ctxNorm }
            if (ctxRule != null) {
                ctxRule.rejectCount += 1
                ctxRule.lastUpdatedMs = timestampMs
            } else {
                list.add(RejectedCorrectionRule(origClean, rejClean, ctxNorm, rejectCount = 1, lastUpdatedMs = timestampMs))
            }
        }

        // Simultaneously promote originalForm as an intentional valid personal word & record contextual bigram!
        targets = null
        val entry = words.getOrPut(origLower) {
            LearnedWordEntry(canonicalWord = origClean, lowerWord = origLower)
        }
        entry.revertedFromAutocorrectCount += 1
        entry.longTermCount += 1
        entry.shortTermWeight += 3.5
        entry.lastSeenTimestampMs = timestampMs

        if (ctxNorm != null) {
            val bKey = ctxNorm to origLower
            userBigrams[bKey] = (userBigrams[bKey] ?: 0) + 3
        }
    }

    /**
     * Checks whether replacing [typedLiteral] with [candidateReplacement] has been vetoed by user history.
     */
    @Synchronized
    fun isCorrectionRejected(typedLiteral: String, candidateReplacement: String, prevWord: String? = null): Boolean {
        if (rejectedPairs.isEmpty()) return false
        val key = typedLiteral.trim().lowercase() to candidateReplacement.trim().lowercase()
        val rules = rejectedPairs[key] ?: return false
        val ctx = prevWord?.trim()?.lowercase()
        return rules.any { r ->
            r.isHardVetoActive && (r.contextPrevWord == null || r.contextPrevWord == ctx)
        }
    }

    /**
     * Personal preference score boost (in log-probability nats) for [candidateWord] given [prevWord].
     */
    @Synchronized
    fun personalScoreBoost(candidateWord: String, prevWord: String?): Double {
        val lower = candidateWord.lowercase()
        var boost = 0.0

        val entry = words[lower]
        if (entry != null) {
            if (entry.isTrustedPersonalWord) {
                boost += 2.25 + min(2.0, ln(1.0 + entry.longTermCount + entry.shortTermWeight))
                if (entry.revertedFromAutocorrectCount > 0) {
                    boost += 2.40 // Strong protection for words user explicitly fought to keep
                }
            } else {
                // Mild short-term recency nudge without overriding strong dictionary corrections yet
                boost += min(0.45, entry.shortTermWeight * 0.20)
            }
        }

        if (!prevWord.isNullOrBlank() && userBigrams.isNotEmpty()) {
            val bCnt = userBigrams[prevWord.trim().lowercase() to lower] ?: 0
            if (bCnt > 0) {
                boost += min(2.8, 0.85 * ln(1.0 + bCnt))
            }
        }
        return boost
    }

    /** Remembers that the user fixed [mistyped] into [intended]. */
    @Synchronized
    fun recordRepair(mistyped: String, intended: String, isSensitiveField: Boolean = false) {
        if (!canLearn(isSensitiveField)) return
        val from = mistyped.trim().lowercase()
        val to = intended.trim().lowercase()
        if (from == to || !isLearnableTerm(from) || !isLearnableTerm(to)) return
        targets = null
        val fixes = userRepairs.getOrPut(from) { HashMap() }
        fixes[to] = (fixes[to] ?: 0) + 1
        // The abandoned spelling loses ground unless the user protected it.
        words[from]?.let { e ->
            if (!e.explicitlyApproved && e.revertedFromAutocorrectCount == 0) {
                e.longTermCount -= 1
                e.shortTermWeight = 0.0
                if (e.longTermCount <= 0) words.remove(from)
            }
        }
        if (userRepairs.size > 3000) {
            userRepairs.entries.sortedBy { it.value.values.sum() }.take(500).map { it.key }.forEach { userRepairs.remove(it) }
        }
    }

    @Synchronized
    fun repairsFor(mistyped: String): Map<String, Int> =
        userRepairs[mistyped.lowercase()]?.toMap().orEmpty()

    @Synchronized
    fun addPersonalTerms(text: String): Int {
        var added = 0
        for (token in CorrectionStateMachine.tokenize(text)) {
            if (!isLearnableTerm(token.text)) continue
            if (words[token.text.lowercase()]?.explicitlyApproved == true) continue
            addExplicitPersonalWord(token.text)
            added++
            if (added >= 2000) break
        }
        return added
    }

    @Synchronized
    fun exportPersonalTerms(isDictionaryWord: (String) -> Boolean): String =
        words.values
            .filter { it.explicitlyApproved || it.revertedFromAutocorrectCount > 0 || (it.isTrustedPersonalWord && !isDictionaryWord(it.lowerWord)) }
            .map { it.canonicalWord }
            .sortedBy { it.lowercase() }
            .joinToString("\n")

    fun isLearnableTerm(word: String): Boolean =
        word.length in 2..30 && CorrectionStateMachine.tokenize(word).singleOrNull()?.text == word

    @Synchronized
    fun isTrustedWord(word: String): Boolean = words[word.lowercase()]?.isTrustedPersonalWord == true

    @Synchronized
    fun entryFor(word: String): LearnedWordEntry? = words[word.lowercase()]

    /** True when the user deliberately protected this spelling. */
    @Synchronized
    fun isUserProtectedWord(word: String): Boolean {
        val e = words[word.lowercase()] ?: return false
        return e.explicitlyApproved || e.revertedFromAutocorrectCount > 0
    }

    private fun pruneIfNeeded() {
        if (words.size > 6000) {
            words.values.filter { !it.explicitlyApproved && it.revertedFromAutocorrectCount == 0 }
                .sortedWith(compareBy<LearnedWordEntry> { it.longTermCount }.thenBy { it.lastSeenTimestampMs })
                .take(words.size - 5000)
                .forEach { words.remove(it.lowerWord) }
        }
        if (userBigrams.size > 12000) {
            userBigrams.entries.sortedBy { it.value }.take(userBigrams.size - 10000).map { it.key }
                .forEach { userBigrams.remove(it) }
        }
    }

    @Synchronized
    fun getTrustedPersonalWords(): List<LearnedWordEntry> =
        words.values.filter { it.isTrustedPersonalWord }.sortedByDescending { it.longTermCount }

    /** Trusted spellings worth correcting towards: the user's own terms and protected dictionary words. */
    @Synchronized
    fun correctionTargets(isDictionaryWord: (String) -> Boolean): List<LearnedWordEntry> =
        targets ?: getTrustedPersonalWords().filter { e ->
            val protectedWord = e.explicitlyApproved || e.revertedFromAutocorrectCount > 0
            // A single undo protects that spelling; correcting other typos towards it takes repeated use.
            (protectedWord || !isDictionaryWord(e.lowerWord)) &&
                !(!e.explicitlyApproved && e.revertedFromAutocorrectCount > 0 && e.longTermCount < 3)
        }.also { targets = it }

    @Synchronized
    fun invalidateTargets() { targets = null }

    @Synchronized
    fun getAllLearnedWords(): List<LearnedWordEntry> =
        words.values.sortedByDescending { it.confidence }

    @Synchronized
    fun getAllRejectedRules(): List<RejectedCorrectionRule> =
        rejectedPairs.values.flatten().sortedByDescending { it.lastUpdatedMs }

    @Synchronized
    fun findPersonalPrefixMatches(prefix: String, limit: Int = 6): List<LearnedWordEntry> {
        val pl = prefix.lowercase()
        if (pl.isEmpty()) return emptyList()
        return words.values
            .filter { it.isTrustedPersonalWord && it.lowerWord.startsWith(pl) }
            .sortedByDescending { it.confidence * 10.0 + it.longTermCount }
            .take(limit)
    }

    @Synchronized
    fun topPersonalContinuations(prevWord: String, limit: Int = 3): List<Pair<String, Double>> {
        val pl = prevWord.trim().lowercase()
        if (pl.isEmpty()) return emptyList()
        return userBigrams.entries
            .filter { it.key.first == pl }
            .sortedByDescending { it.value }
            .take(limit)
            .map { (pair, cnt) ->
                val display = words[pair.second]?.canonicalWord ?: pair.second
                display to (0.9 * ln(1.0 + cnt))
            }
    }

    @Synchronized
    fun registerAbbreviation(shortcut: String, expansion: String) {
        userAbbreviations[shortcut.trim().lowercase()] = expansion.trim()
    }

    @Synchronized
    fun expandAbbreviation(shortcut: String): String? = userAbbreviations[shortcut.trim().lowercase()]

    @Synchronized
    fun deleteLearnedWord(word: String): Boolean {
        val lower = word.trim().lowercase()
        targets = null
        val removed = words.remove(lower) != null
        userBigrams.keys.removeIf { it.first == lower || it.second == lower }
        userRepairs.remove(lower)
        userRepairs.values.forEach { it.remove(lower) }
        userRepairs.values.removeIf { it.isEmpty() }
        return removed
    }

    @Synchronized
    fun deleteRejectedRule(originalForm: String, rejectedReplacement: String) {
        rejectedPairs.remove(originalForm.trim().lowercase() to rejectedReplacement.trim().lowercase())
    }

    @Synchronized
    fun resetAll() {
        targets = null
        words.clear()
        userBigrams.clear()
        userAbbreviations.clear()
        userRepairs.clear()
        rejectedPairs.clear()
    }

    @Synchronized
    fun exportStateLines(): List<String> {
        val out = ArrayList<String>()
        for (e in words.values) {
            out.add(
                "WORD\t${e.canonicalWord}\t${e.shortTermWeight}\t${e.longTermCount}\t" +
                    "${e.explicitlyApproved}\t${e.revertedFromAutocorrectCount}\t${e.lastSeenTimestampMs}"
            )
        }
        for (r in rejectedPairs.values.flatten()) {
            out.add(
                "REJECT\t${r.originalForm}\t${r.rejectedReplacement}\t${r.contextPrevWord ?: "*"}\t" +
                    "${r.rejectCount}\t${r.acceptOverrideCount}\t${r.lastUpdatedMs}"
            )
        }
        for ((pair, cnt) in userBigrams) {
            out.add("BIGRAM\t${pair.first}\t${pair.second}\t$cnt")
        }
        for ((short, exp) in userAbbreviations) {
            out.add("ABBR\t$short\t$exp")
        }
        for ((from, targets) in userRepairs) {
            for ((to, n) in targets) out.add("REPAIR\t$from\t$to\t$n")
        }
        return out
    }

    @Synchronized
    fun importStateLines(lines: Iterable<String>) {
        resetAll()
        for (line in lines) {
            if (line.isBlank()) continue
            val p = line.split('\t')
            when (p[0]) {
                "WORD" -> if (p.size >= 7) {
                    val canon = p[1]
                    val lower = canon.lowercase()
                    words[lower] = LearnedWordEntry(
                        canonicalWord = canon,
                        lowerWord = lower,
                        shortTermWeight = p[2].toDoubleOrNull() ?: 0.0,
                        longTermCount = p[3].toIntOrNull() ?: 1,
                        explicitlyApproved = p[4].toBoolean(),
                        revertedFromAutocorrectCount = p[5].toIntOrNull() ?: 0,
                        lastSeenTimestampMs = p[6].toLongOrNull() ?: 0L
                    )
                }
                "REJECT" -> if (p.size >= 7) {
                    val orig = p[1]
                    val rej = p[2]
                    val ctx = p[3].takeIf { it != "*" }
                    val rule = RejectedCorrectionRule(
                        originalForm = orig,
                        rejectedReplacement = rej,
                        contextPrevWord = ctx,
                        rejectCount = p[4].toIntOrNull() ?: 1,
                        acceptOverrideCount = p[5].toIntOrNull() ?: 0,
                        lastUpdatedMs = p[6].toLongOrNull() ?: 0L
                    )
                    rejectedPairs.getOrPut(orig.lowercase() to rej.lowercase()) { ArrayList() }.add(rule)
                }
                "BIGRAM" -> if (p.size >= 4) {
                    userBigrams[p[1] to p[2]] = p[3].toIntOrNull() ?: 1
                }
                "REPAIR" -> if (p.size >= 4) {
                    userRepairs.getOrPut(p[1]) { HashMap() }[p[2]] = p[3].toIntOrNull() ?: 1
                }
                "ABBR" -> if (p.size >= 3) {
                    userAbbreviations[p[1]] = p[2]
                }
            }
        }
    }
}
