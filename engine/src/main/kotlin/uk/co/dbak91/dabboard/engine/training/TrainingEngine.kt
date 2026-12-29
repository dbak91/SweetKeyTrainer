package uk.co.dbak91.dabboard.engine.training

import uk.co.dbak91.dabboard.engine.lexicon.BritishLexicon
import uk.co.dbak91.dabboard.engine.model.PostureProfile
import uk.co.dbak91.dabboard.engine.spatial.PersonalSpatialCalibrator
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import kotlin.math.max

enum class TrainingStage(val code: String, val title: String, val description: String) {
    STAGE_A("STAGE_A", "Stage A: Individual Letters", "Lowercase, uppercase, and cross-row thumb reach calibration"),
    STAGE_B("STAGE_B", "Stage B: Letter Combinations", "Common British n-graphs: the, ing, tion, ough, ph, qu, str, thr, sch, eigh"),
    STAGE_C("STAGE_C", "Stage C: Common Words", "Short, medium, and long everyday British English words"),
    STAGE_D("STAGE_D", "Stage D: Neighbouring-Key Pairs", "Minimal pairs: there/three, their/they're, form/from, quiet/quite, friend/fried"),
    STAGE_E("STAGE_E", "Stage E: British & Unusual Vocabulary", "UK towns, food, compounds, hyphenated terms & technical vocabulary"),
    STAGE_F("STAGE_F", "Stage F: Natural Sentences", "Realistic British sentences with punctuation, numbers, apostrophes & capitals"),
    STAGE_G("STAGE_G", "Stage G: Free Typing", "Open-ended casual sentences, paragraphs, and personal notes");

    companion object {
        fun fromCode(code: String): TrainingStage =
            entries.firstOrNull { it.code == code } ?: STAGE_F
    }
}

enum class CalibrationMode(val title: String, val targetPromptCount: Int) {
    QUICK_CALIBRATION("Quick Calibration (~2 mins)", 16),
    FULL_CALIBRATION("Full Progressive Calibration", 56),
    DAILY_CHALLENGE("Adaptive Daily Challenge", 12),
    STAGE_PRACTICE("Stage Practice", 20),
    FREE_TYPING("Free typing", 5),
    OPEN_TRAINING("Stop-any-time training", Int.MAX_VALUE)
}

data class TrainingPrompt(
    val id: String,
    val stage: TrainingStage,
    val category: String,
    val focusKeys: String,
    val targetText: String
)

data class PromptCompletionRecord(
    val promptId: String,
    val stage: TrainingStage,
    val targetText: String,
    val typedOutputText: String,
    val rawGeometricCharAccuracy: Double,
    val calibratedCharAccuracy: Double,
    val wordAccuracy: Double,
    val wpm: Double,
    val durationMs: Long,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Manages DABBOARD's 1,149+ Prompt 7-Stage Progressive Training Library,
 * Adaptive Problem-Key Mixing, Pause/Resume State, and Pre/Post Accuracy Progress Tracking (Section 4).
 */
class TrainingEngine(
    val prompts: List<TrainingPrompt>,
    private val spatialCalibrator: PersonalSpatialCalibrator,
    private val lexicon: BritishLexicon? = null
) {
    var posture: PostureProfile = PostureProfile()
    private val recentOpen = ArrayDeque<String>()
    private var generatedCount = 0
    private var sessionTouches = 0
    private val trainingWords: List<String> by lazy {
        val fromPrompts = (byStage[TrainingStage.STAGE_C].orEmpty() + byStage[TrainingStage.STAGE_F].orEmpty())
            .flatMap { it.targetText.lowercase().split(' ') }
            .map { it.trim('.', ',', '!', '?') }
            .filter { w -> w.length in 3..8 && w.all { it in 'a'..'z' } }
        val extraRare = lexicon?.commonWords(1500).orEmpty()
            .filter { w -> w.any { it in "jqxz" } && lexicon?.isBritishPreferredWord(w) == true }
        (fromPrompts + extraRare + RARE_KEY_WORDS).distinct()
    }
    private val openPool: List<TrainingPrompt> by lazy {
        prompts.filter { p ->
            (p.stage == TrainingStage.STAGE_C || p.stage == TrainingStage.STAGE_D || p.stage == TrainingStage.STAGE_F) &&
                p.targetText.length in 10..60 && p.targetText.contains(' ')
        }
    }
    private val byStage: Map<TrainingStage, List<TrainingPrompt>> = prompts.groupBy { it.stage }
    private val completedPromptIds = LinkedHashSet<String>()
    private val history = ArrayList<PromptCompletionRecord>()

    var activeSessionMode: CalibrationMode? = null
        private set
    private var activeQueue = ArrayList<TrainingPrompt>()
    var activeQueueIndex: Int = 0
        private set

    val totalLibrarySize: Int get() = prompts.size
    val completedCount: Int get() = completedPromptIds.size

    fun countForStage(stage: TrainingStage): Int = byStage[stage]?.size ?: 0

    /**
     * Builds a non-tedious, resumable calibration or daily challenge queue.
     * Mixes progressive stages with prompts targeting the user's top confused neighbouring keys!
     */
    fun startSession(mode: CalibrationMode, specificStage: TrainingStage? = null): List<TrainingPrompt> {
        activeSessionMode = mode
        activeQueue.clear()
        activeQueueIndex = 0
        sessionTouches = 0

        val confusedChars = spatialCalibrator.getTopConfusedKeyPairs(limit = 6)
            .flatMap { listOf(it.first.first, it.first.second) }
            .toSet()

        fun pickFromStage(stage: TrainingStage, count: Int, prioritizeConfused: Boolean = true): List<TrainingPrompt> {
            val pool = byStage[stage].orEmpty()
            val unseen = pool.filter { it.id !in completedPromptIds }
            val candidates = if (unseen.size >= count) unseen else pool

            return if (prioritizeConfused && confusedChars.isNotEmpty()) {
                val targeted = candidates.filter { p -> confusedChars.any { ch -> p.focusKeys.contains(ch) || p.targetText.lowercase().contains(ch) } }
                val rest = candidates.filter { it !in targeted }
                (targeted.take((count * 2) / 3) + rest).distinct().take(count)
            } else {
                // Deterministic evenly spaced stride across the stage library for rich variety
                val step = max(1, candidates.size / max(1, count))
                val picked = ArrayList<TrainingPrompt>(count)
                var idx = 0
                while (picked.size < count && idx < candidates.size) {
                    picked.add(candidates[idx])
                    idx += step
                }
                for (c in candidates) {
                    if (picked.size >= count) break
                    if (c !in picked) picked.add(c)
                }
                picked
            }
        }

        when (mode) {
            CalibrationMode.QUICK_CALIBRATION -> {
                activeQueue.addAll(pickFromStage(TrainingStage.STAGE_A, 3, false))
                activeQueue.addAll(pickFromStage(TrainingStage.STAGE_B, 3, false))
                activeQueue.addAll(pickFromStage(TrainingStage.STAGE_C, 3, false))
                activeQueue.addAll(pickFromStage(TrainingStage.STAGE_D, 3, true))
                activeQueue.addAll(pickFromStage(TrainingStage.STAGE_E, 2, true))
                activeQueue.addAll(pickFromStage(TrainingStage.STAGE_F, 2, true))
            }
            CalibrationMode.FULL_CALIBRATION -> {
                activeQueue.addAll(pickFromStage(TrainingStage.STAGE_A, 10, false))
                activeQueue.addAll(pickFromStage(TrainingStage.STAGE_B, 10, false))
                activeQueue.addAll(pickFromStage(TrainingStage.STAGE_C, 10, false))
                activeQueue.addAll(pickFromStage(TrainingStage.STAGE_D, 10, true))
                activeQueue.addAll(pickFromStage(TrainingStage.STAGE_E, 8, true))
                activeQueue.addAll(pickFromStage(TrainingStage.STAGE_F, 6, true))
                activeQueue.addAll(pickFromStage(TrainingStage.STAGE_G, 2, false))
            }
            CalibrationMode.DAILY_CHALLENGE -> {
                activeQueue.addAll(pickFromStage(TrainingStage.STAGE_B, 2, true))
                activeQueue.addAll(pickFromStage(TrainingStage.STAGE_D, 4, true))
                activeQueue.addAll(pickFromStage(TrainingStage.STAGE_E, 3, true))
                activeQueue.addAll(pickFromStage(TrainingStage.STAGE_F, 3, true))
            }
            CalibrationMode.STAGE_PRACTICE -> {
                val st = specificStage ?: TrainingStage.STAGE_D
                activeQueue.addAll(pickFromStage(st, mode.targetPromptCount, true))
            }
            CalibrationMode.FREE_TYPING -> {
                activeQueue.addAll(pickFromStage(TrainingStage.STAGE_G, 5, false))
            }
            CalibrationMode.OPEN_TRAINING -> activeQueue.add(nextAdaptivePrompt())
        }
        return activeQueue.toList()
    }

    val queueSize: Int get() = activeQueue.size
    val isOpenEnded: Boolean get() = activeSessionMode == CalibrationMode.OPEN_TRAINING

    fun currentPrompt(): TrainingPrompt? = activeQueue.getOrNull(activeQueueIndex)

    fun skipCurrentPrompt(): TrainingPrompt? {
        if (activeQueueIndex < activeQueue.size) {
            advance()
        }
        return currentPrompt()
    }

    fun addSessionTouches(count: Int) {
        sessionTouches += count
    }

    /** Ends the current run early while keeping everything already learned. */
    fun stopSession() {
        if (activeSessionMode != null && sessionTouches >= MIN_SESSION_TOUCHES &&
            (isOpenEnded || activeQueueIndex < activeQueue.size)
        ) {
            spatialCalibrator.markCalibrationSession()
        }
        sessionTouches = 0
    }

    private fun advance() {
        activeQueueIndex++
        if (isOpenEnded && activeQueueIndex >= activeQueue.size) {
            if (activeQueue.size > 20) {
                activeQueue = ArrayList(activeQueue.takeLast(1))
                activeQueueIndex = activeQueue.size
            }
            activeQueue.add(nextAdaptivePrompt())
        }
    }

    /** Keys that would benefit most from more touches, most needed first. */
    fun priorityKeys(limit: Int = 4): List<Char> =
        ('a'..'z').sortedByDescending { need(it) }.take(limit)

    private fun need(c: Char): Double {
        val n = spatialCalibrator.samplesFor(c, posture)
        val scarcity = 1.0 / (1.0 + n / 4.0)
        return scarcity + 0.6 * spatialCalibrator.confusionRateFor(c, posture)
    }

    private fun nextAdaptivePrompt(): TrainingPrompt {
        val needs = HashMap<Char, Double>()
        for (c in 'a'..'z') needs[c] = need(c)
        val focus = needs.entries.sortedByDescending { it.value }.take(3).map { it.key }

        generatedCount++
        val chosen = if (generatedCount % 2 == 0 || openPool.isEmpty()) {
            generateCoveragePrompt(needs, focus)
        } else {
            openPool.filter { it.id !in recentOpen }
                .maxByOrNull { p ->
                    val keys = p.targetText.lowercase().filter { it in 'a'..'z' }
                    if (keys.isEmpty()) return@maxByOrNull -1.0
                    val distinct = keys.toSet()
                    val value = distinct.sumOf { needs[it] ?: 0.0 } / Math.sqrt(keys.length.toDouble())
                    val novelty = if (p.id in completedPromptIds) 0.85 else 1.0
                    value * novelty
                } ?: generateCoveragePrompt(needs, focus)
        }
        recentOpen.addLast(chosen.id)
        if (recentOpen.size > 40) recentOpen.removeFirst()
        return chosen
    }

    private fun generateCoveragePrompt(needs: Map<Char, Double>, focus: List<Char>): TrainingPrompt {
        val remaining = HashMap(needs)
        val words = ArrayList<String>(3)
        val recentText = recentOpen.joinToString(" ")
        repeat(3) {
            val best = trainingWords
                .filter { it !in words && !recentText.contains(it) }
                .maxByOrNull { w ->
                    w.toSet().sumOf { (remaining[it] ?: 0.0) * (if (it in focus) 2.0 else 1.0) } /
                        Math.pow(w.length.toDouble(), 0.7)
                } ?: return@repeat
            words.add(best)
            for (c in best) remaining[c] = (remaining[c] ?: 0.0) * 0.5
        }
        val text = words.joinToString(" ").ifEmpty { "the quick brown fox" }
        return TrainingPrompt(
            id = GENERATED_PREFIX + text.replace(' ', '_'),
            stage = TrainingStage.STAGE_C,
            category = "Focus: " + focus.joinToString(" ") { it.uppercaseChar().toString() },
            focusKeys = focus.joinToString(""),
            targetText = text
        )
    }

    fun hasActiveResumableSession(): Boolean =
        activeSessionMode != null && activeQueueIndex < activeQueue.size

    fun completeCurrentPrompt(
        typedOutputText: String,
        rawGeometricCorrectChars: Int,
        calibratedCorrectChars: Int,
        totalEvaluatedChars: Int,
        durationMs: Long
    ): PromptCompletionRecord? {
        val prompt = currentPrompt() ?: return null
        val safeTotalChars = max(1, totalEvaluatedChars)
        val rawAcc = if (prompt.stage == TrainingStage.STAGE_G) 1.0 else (rawGeometricCorrectChars.toDouble() / safeTotalChars).coerceIn(0.0, 1.0)
        val calAcc = if (prompt.stage == TrainingStage.STAGE_G) 1.0 else (calibratedCorrectChars.toDouble() / safeTotalChars).coerceIn(0.0, 1.0)

        val wordAcc = if (prompt.stage == TrainingStage.STAGE_G) {
            1.0
        } else {
            val targetWords = prompt.targetText.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            val typedWords = typedOutputText.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            val dist = wordLevelEditDistance(targetWords, typedWords)
            (1.0 - dist.toDouble() / max(1, targetWords.size)).coerceIn(0.0, 1.0)
        }

        val minutes = max(0.02, durationMs / 60_000.0)
        val wpm = (typedOutputText.length / 5.0) / minutes

        val record = PromptCompletionRecord(
            promptId = prompt.id,
            stage = prompt.stage,
            targetText = prompt.targetText,
            typedOutputText = typedOutputText,
            rawGeometricCharAccuracy = rawAcc,
            calibratedCharAccuracy = calAcc,
            wordAccuracy = wordAcc,
            wpm = wpm,
            durationMs = durationMs
        )
        if (!prompt.id.startsWith(GENERATED_PREFIX)) completedPromptIds.add(prompt.id)
        history.add(record)
        if (history.size > 600) history.subList(0, history.size - 500).clear()
        advance()

        if (!isOpenEnded && activeQueueIndex >= activeQueue.size) {
            spatialCalibrator.markCalibrationSession()
            sessionTouches = 0
        }
        return record
    }

    /**
     * Computes meaningful accuracy & improvement telemetry across completed sessions.
     */
    fun getAccuracyImprovementSummary(): TrainingStatsSummary {
        if (history.isEmpty()) {
            return TrainingStatsSummary(0, 0.0, 0.0, 0.0, 0.0, 0.0)
        }
        val graded = history.filter { it.stage != TrainingStage.STAGE_G }
        val base = if (graded.isNotEmpty()) graded else history
        val avgRaw = base.map { it.rawGeometricCharAccuracy }.average()
        val avgCal = base.map { it.calibratedCharAccuracy }.average()
        val avgWord = base.map { it.wordAccuracy }.average()
        val avgWpm = history.map { it.wpm }.average()

        val earlySlice = base.take(max(1, base.size / 3))
        val recentSlice = base.takeLast(max(1, base.size / 3))
        val trendDelta = recentSlice.map { it.calibratedCharAccuracy }.average() -
            earlySlice.map { it.rawGeometricCharAccuracy }.average()

        return TrainingStatsSummary(
            promptsCompleted = history.size,
            meanRawTouchAccuracy = avgRaw,
            meanCalibratedTouchAccuracy = avgCal,
            meanWordAccuracy = avgWord,
            meanWpm = avgWpm,
            calibrationAccuracyGain = trendDelta
        )
    }

    fun getHistory(): List<PromptCompletionRecord> = history.toList()

    fun exportProgressLines(): List<String> {
        val lines = ArrayList<String>()
        lines.add("SESSION\t${activeSessionMode?.name ?: "NONE"}\t$activeQueueIndex\t${activeQueue.joinToString(",") { it.id }}")
        for (h in history) {
            lines.add(
                "HIST\t${h.promptId}\t${h.stage.code}\t${h.rawGeometricCharAccuracy}\t" +
                    "${h.calibratedCharAccuracy}\t${h.wordAccuracy}\t${h.wpm}\t${h.durationMs}\t${h.timestampMs}"
            )
        }
        return lines
    }

    private fun promptById(byId: Map<String, TrainingPrompt>, id: String): TrainingPrompt? =
        byId[id] ?: id.takeIf { it.startsWith(GENERATED_PREFIX) }?.let {
            TrainingPrompt(it, TrainingStage.STAGE_C, "Coverage practice", "", it.removePrefix(GENERATED_PREFIX).replace('_', ' '))
        }

    fun importProgressLines(lines: Iterable<String>) {
        completedPromptIds.clear()
        history.clear()
        activeSessionMode = null
        activeQueue.clear()
        activeQueueIndex = 0
        val byId = prompts.associateBy { it.id }
        for (line in lines) {
            if (line.isBlank()) continue
            val p = line.split('\t')
            when (p[0]) {
                "SESSION" -> if (p.size >= 4) {
                    activeSessionMode = runCatching { CalibrationMode.valueOf(p[1]) }.getOrNull()
                    activeQueueIndex = p[2].toIntOrNull() ?: 0
                    activeQueue = ArrayList(p[3].split(',').mapNotNull { promptById(byId, it) })
                    activeQueueIndex = activeQueueIndex.coerceIn(0, activeQueue.size)
                    if (activeSessionMode == CalibrationMode.OPEN_TRAINING && activeQueue.isEmpty()) {
                        activeQueue.add(nextAdaptivePrompt())
                    }
                }
                "HIST" -> if (p.size >= 9) {
                    val pid = p[1]
                    if (!pid.startsWith(GENERATED_PREFIX)) completedPromptIds.add(pid)
                    val prompt = promptById(byId, pid)
                    history.add(
                        PromptCompletionRecord(
                            promptId = pid,
                            stage = TrainingStage.fromCode(p[2]),
                            targetText = prompt?.targetText ?: "",
                            typedOutputText = "",
                            rawGeometricCharAccuracy = p[3].toDoubleOrNull() ?: 0.0,
                            calibratedCharAccuracy = p[4].toDoubleOrNull() ?: 0.0,
                            wordAccuracy = p[5].toDoubleOrNull() ?: 0.0,
                            wpm = p[6].toDoubleOrNull() ?: 0.0,
                            durationMs = p[7].toLongOrNull() ?: 0L,
                            timestampMs = p[8].toLongOrNull() ?: 0L
                        )
                    )
                }
            }
        }
    }

    companion object {
        private const val GENERATED_PREFIX = "G_"
        const val MIN_SESSION_TOUCHES = 20
        private val RARE_KEY_WORDS = listOf(
            "queue", "quiet", "quick", "quilt", "quiz", "zebra", "zone", "frozen", "lazy", "breeze",
            "jungle", "jelly", "enjoy", "major", "jacket", "box", "taxi", "extra", "mixed", "relax",
            "kettle", "picnic", "velvet", "wave", "yellow", "puppy"
        )

        fun wordLevelEditDistance(a: List<String>, b: List<String>): Int {
            val dp = Array(a.size + 1) { IntArray(b.size + 1) }
            for (i in 0..a.size) dp[i][0] = i
            for (j in 0..b.size) dp[0][j] = j
            for (i in 1..a.size) {
                for (j in 1..b.size) {
                    val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                    dp[i][j] = minOf(dp[i - 1][j] + 1, dp[i][j - 1] + 1, dp[i - 1][j - 1] + cost)
                }
            }
            return dp[a.size][b.size]
        }

        fun loadPromptsFromStream(stream: InputStream): List<TrainingPrompt> {
            val out = ArrayList<TrainingPrompt>(1250)
            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).useLines { lines ->
                for (line in lines) {
                    if (line.isBlank() || line.startsWith("#")) continue
                    val parts = line.split('\t', limit = 5)
                    if (parts.size >= 5) {
                        out.add(
                            TrainingPrompt(
                                id = parts[0],
                                stage = TrainingStage.fromCode(parts[1]),
                                category = parts[2],
                                focusKeys = parts[3],
                                targetText = parts[4]
                            )
                        )
                    }
                }
            }
            return out
        }

        fun loadDefaultPromptsFromClasspath(): List<TrainingPrompt> {
            val stream = TrainingEngine::class.java.classLoader
                ?.getResourceAsStream("nlp/en_gb_training_prompts.tsv")
                ?: error("Missing nlp/en_gb_training_prompts.tsv on classpath.")
            return loadPromptsFromStream(stream)
        }
    }
}

data class TrainingStatsSummary(
    val promptsCompleted: Int,
    val meanRawTouchAccuracy: Double,
    val meanCalibratedTouchAccuracy: Double,
    val meanWordAccuracy: Double,
    val meanWpm: Double,
    val calibrationAccuracyGain: Double
)
