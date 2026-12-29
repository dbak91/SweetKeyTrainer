package uk.co.dbak91.dabboard.engine.spatial

import uk.co.dbak91.dabboard.engine.model.KeySpec
import uk.co.dbak91.dabboard.engine.model.KeyboardLayoutGeometry
import uk.co.dbak91.dabboard.engine.model.PostureProfile
import uk.co.dbak91.dabboard.engine.model.ThumbZone
import uk.co.dbak91.dabboard.engine.model.TouchObservation
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Analytical 2x2 posterior predictive Gaussian & 2-sigma rotated covariance ellipse for a single key.
 * Captures both directional offset (muU, muV) and diagonal thumb-approach skew (covUV != 0).
 */
data class KeyGaussianPosterior(
    val keyChar: Char,
    val muU: Double,
    val muV: Double,
    val varU: Double,
    val covUV: Double,
    val varV: Double,
    val effectiveSamples: Double,
    val rawObservationCount: Int
) {
    val det: Double
    val invUU: Double
    val invUV: Double
    val invVV: Double
    val logNormConst: Double

    // Principal ellipse axes (1-sigma in key-pitch units) and tilt angle in radians for visual calibration plots
    val majorSigma: Double
    val minorSigma: Double
    val tiltAngleRad: Double

    init {
        // Eigenvalue decomposition of 2x2 symmetric matrix [[varU, covUV], [covUV, varV]]
        val halfTrace = 0.5 * (varU + varV)
        val rawDet = varU * varV - covUV * covUV
        val disc = sqrt(max(0.0, halfTrace * halfTrace - rawDet))
        val minEig = MIN_SIGMA * MIN_SIGMA
        val maxEig = MAX_SIGMA * MAX_SIGMA

        val eig1 = (halfTrace + disc).coerceIn(minEig, maxEig)
        val eig2 = (halfTrace - disc).coerceIn(minEig, maxEig)
        val angle = 0.5 * atan2(2.0 * covUV, varU - varV)

        val c = cos(angle)
        val s = sin(angle)
        // Reconstruct guaranteed positive-definite clamped covariance matrix
        val cUU = c * c * eig1 + s * s * eig2
        val cVV = s * s * eig1 + c * c * eig2
        val cUV = c * s * (eig1 - eig2)

        det = max(1e-6, cUU * cVV - cUV * cUV)
        invUU = cVV / det
        invUV = -cUV / det
        invVV = cUU / det
        logNormConst = -0.5 * (2.0 * ln(2.0 * Math.PI) + ln(det))

        majorSigma = sqrt(eig1)
        minorSigma = sqrt(eig2)
        tiltAngleRad = angle
    }

    /**
     * Squared Mahalanobis distance from key's learned touch distribution.
     */
    fun mahalanobisSquared(u: Double, v: Double): Double {
        val du = u - muU
        val dv = v - muV
        return du * du * invUU + 2.0 * du * dv * invUV + dv * dv * invVV
    }

    /**
     * Bounded log-likelihood ln P(u, v | key), capped smoothly at MAX_OUTLIER_NATS so rare cognitive
     * typos don't cause numeric underflow.
     */
    fun logLikelihood(u: Double, v: Double): Double {
        val m2 = mahalanobisSquared(u, v)
        val raw = logNormConst - 0.5 * m2
        return max(raw, logNormConst - MAX_MAHALANOBIS_SQ * 0.5)
    }

    companion object {
        const val MIN_SIGMA = 0.17
        const val MAX_SIGMA = 0.72
        const val DEFAULT_SIGMA_U = 0.37
        const val DEFAULT_SIGMA_V = 0.41
        const val MAX_MAHALANOBIS_SQ = 22.0
    }
}

/**
 * Exponentially decayed Welford online bivariate moments (maintains separate Short-Term & Long-Term tracks).
 */
data class DecayedBivariateStats(
    var effectiveN: Double = 0.0,
    var rawCount: Int = 0,
    var meanU: Double = 0.0,
    var meanV: Double = 0.0,
    var sUU: Double = 0.0,
    var sUV: Double = 0.0,
    var sVV: Double = 0.0
) {
    fun update(u: Double, v: Double, decay: Double, weight: Double = 1.0) {
        // Clamp extreme wild stray touches (> 2.6 key pitches from intended key) so dropped-phone taps don't poison covariance
        if (u * u + v * v > 6.76) return

        effectiveN = effectiveN * decay + weight
        rawCount += 1
        sUU *= decay
        sUV *= decay
        sVV *= decay

        val du = u - meanU
        val dv = v - meanV
        val alpha = weight / max(effectiveN, 1e-6)
        meanU += alpha * du
        meanV += alpha * dv
        val du2 = u - meanU
        val dv2 = v - meanV

        sUU += weight * du * du2
        sUV += weight * du * dv2
        sVV += weight * dv * dv2
    }
}

/**
 * Per-key dual-timescale Normal-Inverse-Wishart (NIW) Bayesian state.
 */
class PerKeyNiwState(
    val keyChar: Char,
    val longTerm: DecayedBivariateStats = DecayedBivariateStats(),
    val shortTerm: DecayedBivariateStats = DecayedBivariateStats()
) {
    val lobes = ArrayList<KeyLobe>(2)

    /** Recent tap positions on this key, kept for the sweet-spot map. */
    val scatter = ArrayDeque<Pair<Double, Double>>()

    fun addScatter(u: Double, v: Double) {
        if (scatter.size >= SCATTER_LIMIT) scatter.removeFirst()
        scatter.addLast(u to v)
    }

    /** Fills in dots for taps learned before positions were saved, using the key's own spread. */
    fun seedScatter() {
        val n = longTerm.effectiveN
        if (scatter.isNotEmpty() || longTerm.rawCount <= 0 || n <= 0.0) return
        val su = sqrt(max(0.0, longTerm.sUU / n)).coerceIn(0.0, 0.6)
        val sv = sqrt(max(0.0, longTerm.sVV / n)).coerceIn(0.0, 0.6)
        val r = if (su > 0 && sv > 0) ((longTerm.sUV / n) / (su * sv)).coerceIn(-0.9, 0.9) else 0.0
        val rnd = java.util.Random(keyChar.code * 7919L + longTerm.rawCount)
        repeat(min(longTerm.rawCount, SCATTER_LIMIT)) {
            val a = rnd.nextGaussian().coerceIn(-2.0, 2.0)
            val b = r * a + sqrt(1 - r * r) * rnd.nextGaussian().coerceIn(-2.0, 2.0)
            addScatter(longTerm.meanU + a * su, longTerm.meanV + b * sv)
        }
    }

    fun observe(
        u: Double,
        v: Double,
        weight: Double = 1.0,
        ltDecay: Double = 0.998,
        stDecay: Double = 0.93
    ) {
        longTerm.update(u, v, decay = ltDecay, weight = weight)
        shortTerm.update(u, v, decay = stDecay, weight = weight)
    }

    /**
     * Computes posterior predictive Gaussian combining:
     * 1. Hierarchical thumb-zone prior mean (mu0U, mu0V)
     * 2. Long-term established physical habit (effective window ~500 taps/key)
     * 3. Short-term recent posture shift (effective window ~14 taps/key), gated by confidence threshold
     */
    fun computePosterior(
        zonePriorU: Double,
        zonePriorV: Double,
        minConfidenceForShift: Double
    ): KeyGaussianPosterior {
        // Early evidence fades in smoothly; the prior term matches what an unseen key receives.
        if (longTerm.effectiveN < minConfidenceForShift) {
            val ramp = (longTerm.effectiveN / max(minConfidenceForShift, 1.0)).coerceIn(0.0, 1.0)
            val own = longTerm.effectiveN * ramp
            val priorWeight = 7.0
            val muU = (priorWeight * zonePriorU + own * longTerm.meanU) / (priorWeight + own)
            val muV = (priorWeight * zonePriorV + own * longTerm.meanV) / (priorWeight + own)
            return KeyGaussianPosterior(
                keyChar = keyChar,
                muU = muU,
                muV = muV,
                varU = KeyGaussianPosterior.DEFAULT_SIGMA_U * KeyGaussianPosterior.DEFAULT_SIGMA_U,
                covUV = 0.0,
                varV = KeyGaussianPosterior.DEFAULT_SIGMA_V * KeyGaussianPosterior.DEFAULT_SIGMA_V,
                effectiveSamples = longTerm.effectiveN,
                rawObservationCount = longTerm.rawCount
            )
        }

        val kappa0 = 7.0
        val nu0 = 11.0
        val dofPrior = nu0 - 3.0 // 8.0
        val psi0UU = dofPrior * (KeyGaussianPosterior.DEFAULT_SIGMA_U * KeyGaussianPosterior.DEFAULT_SIGMA_U)
        val psi0VV = dofPrior * (KeyGaussianPosterior.DEFAULT_SIGMA_V * KeyGaussianPosterior.DEFAULT_SIGMA_V)

        // Blend long-term (75%) and short-term (25% once short-term effectiveN >= 4.5)
        val stBlend = if (shortTerm.effectiveN >= 4.5) 0.25 else 0.0
        val ltBlend = 1.0 - stBlend

        val empMeanU = ltBlend * longTerm.meanU + stBlend * shortTerm.meanU
        val empMeanV = ltBlend * longTerm.meanV + stBlend * shortTerm.meanV

        val n = longTerm.effectiveN
        val postKappa = kappa0 + n
        // Cap maximum mean shift at +/- 0.68 key pitches so a key never hijacks an entire distant key's center
        val rawMuU = ((kappa0 * zonePriorU + n * empMeanU) / postKappa).coerceIn(-0.68, 0.68)
        val rawMuV = ((kappa0 * zonePriorV + n * empMeanV) / postKappa).coerceIn(-0.68, 0.68)

        val diffU = empMeanU - zonePriorU
        val diffV = empMeanV - zonePriorV
        val crossWeight = (kappa0 * n) / postKappa

        val postDof = nu0 + n - 3.0
        val postVarU = (psi0UU + longTerm.sUU + crossWeight * diffU * diffU) / postDof
        val postCovUV = (longTerm.sUV + crossWeight * diffU * diffV) / postDof
        val postVarV = (psi0VV + longTerm.sVV + crossWeight * diffV * diffV) / postDof

        return KeyGaussianPosterior(
            keyChar = keyChar,
            muU = rawMuU,
            muV = rawMuV,
            varU = postVarU,
            covUV = postCovUV,
            varV = postVarV,
            effectiveSamples = n,
            rawObservationCount = longTerm.rawCount
        )
    }

    companion object {
        const val SCATTER_LIMIT = 12
    }
}

/**
 * DABBOARD's Primary Differentiator (Section 3):
 * Individual Physical Touch Calibration Engine.
 *
 * - Maintains stratified NIW anisotropic 2x2 covariance models per PostureProfile
 *   (Portrait Two-Thumb, Portrait Left-Hand, Portrait Right-Hand, Landscape).
 * - Learns hierarchical Left-Thumb and Right-Thumb directional zone priors plus independent per-key
 *   skewed covariance matrices.
 * - Strictly distinguishes initial registered key from confirmed accepted/intended key.
 * - Preserves all spatial data across keyboard height/width resizing via pitch-normalized coordinates.
 */
class PersonalSpatialCalibrator(
    var everydayMinConfidenceSamples: Double = 4.0,
    var calibratedTrainingMinSamples: Double = 2.0
) {
    private val keyStatesByPosture = HashMap<PostureProfile, HashMap<Char, PerKeyNiwState>>()
    private val zoneStatsByPosture = HashMap<PostureProfile, HashMap<ThumbZone, DecayedBivariateStats>>()
    private val cachedPosteriors = HashMap<PostureProfile, HashMap<Char, KeyGaussianPosterior>>()
    private val cachedFor = HashMap<PostureProfile, KeyboardLayoutGeometry>()
    private val recentTelemetry = ArrayDeque<TouchObservation>(256)

    var totalConfirmedObservations: Int = 0
        private set

    var calibrationSessionsCompleted: Int = 0

    /** Changes whenever the learned letter positions are rebuilt. */
    @Volatile var version = 0
        private set

    // Confusion matrix counter: pair(intendedChar, initialGeometricChar) -> count
    private val confusionCounts = HashMap<Pair<Char, Char>, Int>()

    /**
     * Scores all keys (or plausible nearby keys) for a single physical touch (x, y) on [geometry].
     * Returns map of keyChar -> spatial log-likelihood ln P(x, y | key).
     */
    @Synchronized
    fun scoreTouchAllKeys(
        x: Float,
        y: Float,
        geometry: KeyboardLayoutGeometry
    ): Map<Char, Double> {
        val posteriors = ensurePosteriors(geometry)
        val out = HashMap<Char, Double>(geometry.keys.size * 4 / 3 + 4)
        for (k in geometry.keys) {
            val (u, v) = geometry.toNormalizedOffset(x, y, k)
            val post = posteriors[k.char]
            val ll = if (post != null) {
                post.logLikelihood(u, v)
            } else {
                defaultLogLikelihood(u, v)
            }
            out[k.char] = ll + lobeBonus(geometry.posture, k.char, u, v) * DECODER_LOBE_SHARE
        }
        return out
    }

    /** Same scores as [scoreTouchAllKeys], laid out in [KeyboardLayoutGeometry.keys] order. */
    @Synchronized
    fun scoreTouchArray(x: Float, y: Float, geometry: KeyboardLayoutGeometry): DoubleArray {
        val posteriors = ensurePosteriors(geometry)
        val keys = geometry.keys
        val out = DoubleArray(keys.size)
        for (i in keys.indices) {
            val k = keys[i]
            val u = ((x - k.cx) / geometry.keyPitchW).toDouble()
            val v = ((y - k.cy) / geometry.keyPitchH).toDouble()
            out[i] = (posteriors[k.char]?.logLikelihood(u, v) ?: defaultLogLikelihood(u, v)) +
                lobeBonus(geometry.posture, k.char, u, v) * DECODER_LOBE_SHARE
        }
        return out
    }

    /**
     * Returns the single highest-likelihood key under the learned personal spatial model.
     */
    @Synchronized
    fun predictMostLikelyKey(x: Float, y: Float, geometry: KeyboardLayoutGeometry): Pair<Char, Double> {
        val scores = scoreTouchAllKeys(x, y, geometry)
        var bestChar = geometry.findGeometricNearestKey(x, y).char
        var bestScore = Double.NEGATIVE_INFINITY
        for ((ch, sc) in scores) {
            if (sc > bestScore) {
                bestScore = sc
                bestChar = ch
            }
        }
        return bestChar to bestScore
    }

    /**
     * Scores an entire candidate word against a sequence of physical tap events.
     * Supports substitution, omission (missed tap), and insertion/transposition penalties smoothly.
     */
    fun scoreWordAgainstTaps(
        candidateWord: String,
        perTapKeyScores: List<Map<Char, Double>>
    ): Double {
        if (perTapKeyScores.isEmpty()) return 0.0
        val cleanWord = candidateWord.lowercase()
        val m = perTapKeyScores.size
        val n = cleanWord.length

        // Fast exact-length path (most common case): sum per-position log-likelihoods with transposition check
        if (m == n) {
            var total = 0.0
            var i = 0
            while (i < n) {
                val c = cleanWord[i]
                val direct = perTapKeyScores[i][c] ?: MISSING_KEY_SCORE
                // Check if swapping adjacent taps (i, i+1) dramatically improves spatial fit (thumb timing transposition!)
                if (i + 1 < n && cleanWord[i] != cleanWord[i + 1]) {
                    val nextDirect = perTapKeyScores[i + 1][cleanWord[i + 1]] ?: MISSING_KEY_SCORE
                    val swapped1 = perTapKeyScores[i][cleanWord[i + 1]] ?: MISSING_KEY_SCORE
                    val swapped2 = perTapKeyScores[i + 1][cleanWord[i]] ?: MISSING_KEY_SCORE
                    if (swapped1 + swapped2 - 1.35 > direct + nextDirect) {
                        total += (swapped1 + swapped2 - 1.35)
                        i += 2
                        continue
                    }
                }
                total += direct
                i++
            }
            return total
        }

        // Dynamic programming alignment for +/- 1 or 2 length differences (dropped letter or accidental double-tap)
        val insertionPenalty = -3.6
        val dp = Array(m + 1) { DoubleArray(n + 1) { -1e9 } }
        dp[0][0] = 0.0
        fun gap(j: Int): Double {
            val c = cleanWord[j - 1]
            return when {
                c == '\'' -> -0.6
                j > 1 && cleanWord[j - 2] == c -> -2.6
                else -> -3.6
            }
        }
        for (i in 1..m) dp[i][0] = i * insertionPenalty
        for (j in 1..n) dp[0][j] = dp[0][j - 1] + gap(j)

        for (i in 1..m) {
            val tapMap = perTapKeyScores[i - 1]
            for (j in 1..n) {
                if (kotlin.math.abs(i - j) > 3) continue
                val matchScore = dp[i - 1][j - 1] + (tapMap[cleanWord[j - 1]] ?: MISSING_KEY_SCORE)
                val delScore = dp[i][j - 1] + gap(j)
                val insScore = dp[i - 1][j] + insertionPenalty
                dp[i][j] = max(matchScore, max(delScore, insScore))
            }
        }
        return dp[m][n]
    }

    /**
     * Records a CONFIRMED touch observation (either from interactive calibration with known ground-truth
     * target, or from normal typing AFTER the user accepts/commits the word without reverting it!).
     */
    @Synchronized
    fun recordConfirmedTouch(
        rawX: Float,
        rawY: Float,
        confirmedIntendedChar: Char,
        geometry: KeyboardLayoutGeometry,
        isExplicitCalibrationOrRetype: Boolean = false,
        wasDeletedAndRetyped: Boolean = false,
        interKeyMs: Long = 0L,
        prevChar: Char? = null,
        nextChar: Char? = null,
        pressure: Float = 0.5f,
        touchMajorPx: Float = 0f,
        timestampMs: Long = System.currentTimeMillis(),
        confidence: Double = 1.0
    ) {
        val targetLower = confirmedIntendedChar.lowercaseChar()
        val targetKey = geometry.keyFor(targetLower) ?: return
        val initialNearest = geometry.findGeometricNearestKey(rawX, rawY).char
        val (u, v) = geometry.toNormalizedOffset(rawX, rawY, targetKey)
        if (u * u + v * v > 6.76) return

        // Explicit calibration or backspace-retype carries higher observation weight than passive commit
        val baseWeight = when {
            wasDeletedAndRetyped -> 1.3
            isExplicitCalibrationOrRetype -> 1.25
            else -> 1.0
        } * confidence.coerceIn(0.05, 2.0)

        val posture = geometry.posture
        val postureKeys = keyStatesByPosture.getOrPut(posture) { HashMap() }
        val state = postureKeys.getOrPut(targetLower) { PerKeyNiwState(targetLower) }
        val weight = baseWeight * robustFactor(state.longTerm, u, v)
        state.observe(u, v, weight = weight)
        state.addScatter(u, v)
        shapeBlob(postureKeys, state, targetKey, initialNearest, rawX, rawY, geometry, u, v, baseWeight)

        // Update hierarchical thumb-zone statistics
        if (targetKey.thumbZone != ThumbZone.CENTER_SHARED) {
            val zMap = zoneStatsByPosture.getOrPut(posture) { HashMap() }
            val zStats = zMap.getOrPut(targetKey.thumbZone) { DecayedBivariateStats() }
            zStats.update(u, v, decay = 0.998, weight = weight)
        }

        if (initialNearest != targetLower) {
            val pair = targetLower to initialNearest
            confusionCounts[pair] = (confusionCounts[pair] ?: 0) + 1
        }

        totalConfirmedObservations += 1
        if (totalConfirmedObservations % 32 == 0) controls.invalidate()
        version++; cachedPosteriors.remove(posture) // Invalidate posture cache so next tap uses updated NIW posterior

        val wpm = if (interKeyMs in 30..1500) (12000.0 / interKeyMs) else 0.0
        val obs = TouchObservation(
            rawX = rawX,
            rawY = rawY,
            normU = u,
            normV = v,
            initialRegisteredKey = initialNearest,
            intendedKey = targetLower,
            acceptedKey = targetLower,
            wasCorrected = (initialNearest != targetLower),
            wasDeletedAndRetyped = wasDeletedAndRetyped,
            interKeyMs = interKeyMs,
            instantWpm = wpm,
            prevChar = prevChar,
            nextChar = nextChar,
            inferredFinger = geometry.inferFinger(rawX, null, interKeyMs),
            layoutWidthPx = geometry.totalWidthPx,
            layoutHeightPx = geometry.totalHeightPx,
            keyPitchW = geometry.keyPitchW,
            keyPitchH = geometry.keyPitchH,
            posture = posture,
            pressure = pressure,
            touchMajorPx = touchMajorPx,
            timestampMs = timestampMs
        )
        if (recentTelemetry.size >= 256) recentTelemetry.removeFirst()
        recentTelemetry.addLast(obs)
    }

    private fun shapeBlob(
        keys: HashMap<Char, PerKeyNiwState>,
        state: PerKeyNiwState,
        target: KeySpec,
        nearest: Char,
        x: Float,
        y: Float,
        geometry: KeyboardLayoutGeometry,
        u: Double,
        v: Double,
        weight: Double
    ) {
        if (target.row == 3) return
        val hit = geometry.keyFor(nearest)
        var grown: Char? = null
        if (hit != null && KeyBlobs.isLetterPair(target, hit) && geometry.areAdjacent(target.char, nearest)) {
            KeyBlobs.record(state.lobes, nearest, u, v, weight)
            grown = nearest
        } else if (nearest == target.char) {
            // Taps that keep drifting towards an existing stretch keep it alive.
            for (l in state.lobes) {
                val du = u - l.u
                val dv = v - l.v
                if (du * du + dv * dv < 0.09) {
                    l.weight = min(KeyLobe.MAX_WEIGHT, l.weight + 0.5 * weight)
                    grown = l.towards
                    break
                }
            }
        }
        KeyBlobs.decay(state.lobes, grown)
        for ((other, st) in keys) {
            if (other == target.char || st.lobes.isEmpty()) continue
            val lobe = st.lobes.firstOrNull { it.towards == target.char } ?: continue
            val k = geometry.keyFor(other) ?: continue
            val (ou, ov) = geometry.toNormalizedOffset(x, y, k)
            KeyBlobs.pushBack(lobe, ou, ov, weight)
        }
    }

    private val activeLobes = HashMap<PostureProfile, HashMap<Char, Array<ActiveLobe>>>()

    private fun buildLobes(posture: PostureProfile, posteriors: Map<Char, KeyGaussianPosterior>) {
        val out = HashMap<Char, Array<ActiveLobe>>()
        keyStatesByPosture[posture]?.forEach { (c, st) ->
            if (st.lobes.isEmpty()) return@forEach
            val post = posteriors[c] ?: return@forEach
            val list = st.lobes.filter { it.strength > 0.0 }.map { l ->
                // Only the part the sweet spot does not already cover needs extra reach.
                val covered = post.mahalanobisSquared(l.u, l.v)
                val s = l.strength * (covered / 2.0).coerceIn(0.35, 1.0)
                ActiveLobe(c, l.towards, post.muU, post.muV, l.u, l.v, s)
            }
            if (list.isNotEmpty()) out[c] = list.toTypedArray()
        }
        activeLobes[posture] = out
    }

    private fun lobeBonus(posture: PostureProfile, key: Char, u: Double, v: Double): Double {
        val lobes = activeLobes[posture]?.get(key) ?: return 0.0
        var best = 0.0
        for (l in lobes) best = max(best, l.bonus(u, v))
        return best
    }

    /** Neighbours each key's area currently stretches towards. */
    @Synchronized
    fun stretchesOf(key: Char, posture: PostureProfile): List<Char> =
        keyStatesByPosture[posture]?.get(key.lowercaseChar())?.lobes.orEmpty()
            .filter { it.strength >= 0.2 }.sortedByDescending { it.weight }.map { it.towards }

    /** Lays out the learned letter areas on a grid for drawing. */
    @Synchronized
    fun keyAreaMap(geometry: KeyboardLayoutGeometry, cell: Float): KeyAreaMap {
        val cols = kotlin.math.ceil(geometry.totalWidthPx / cell).toInt()
        val rows = kotlin.math.ceil(geometry.keyPitchH * 3 / cell).toInt()
        val owner = IntArray(cols * rows) { -1 }
        val index = HashMap<Char, Int>()
        geometry.keys.forEachIndexed { i, k -> index[k.char] = i }
        val left = geometry.activeViewportLeftPx
        val right = left + geometry.activeViewportWidthPx
        for (r in 0 until rows) {
            val y = min((r + 0.5f) * cell, geometry.keyPitchH * 3 - 0.5f)
            for (c in 0 until cols) {
                val x = (c + 0.5f) * cell
                if (x < left || x > right) continue
                // Leave the Shift and Delete slots empty.
                if (y > geometry.keyPitchH * 2 && (x < left + geometry.keyPitchW * 1.5f || x > right - geometry.keyPitchW * 1.5f)) continue
                owner[r * cols + c] = index[resolveTapKey(x, y, geometry)] ?: -1
            }
        }
        val map = KeyAreaMap(cols, rows, cell, owner)
        map.tidy()
        return map
    }

    @Synchronized
    fun getPosteriorsForGeometry(geometry: KeyboardLayoutGeometry): Map<Char, KeyGaussianPosterior> {
        return ensurePosteriors(geometry).toMap()
    }

    @Synchronized
    fun getTopConfusedKeyPairs(limit: Int = 8): List<Pair<Pair<Char, Char>, Int>> {
        return confusionCounts.entries
            .sortedByDescending { it.value }
            .take(limit)
            .map { it.key to it.value }
    }

    @Synchronized
    fun getRecentTelemetry(): List<TouchObservation> = recentTelemetry.toList()

    /** Saved tap positions for each key of [posture], in key-pitch offsets. */
    @Synchronized
    fun scatterFor(posture: PostureProfile): Map<Char, List<Pair<Double, Double>>> =
        keyStatesByPosture[posture]?.mapValues { it.value.scatter.toList() }.orEmpty()

    @Synchronized
    fun resetKey(keyChar: Char, posture: PostureProfile? = null) {
        val lc = keyChar.lowercaseChar()
        controls.forgetLetter(lc, posture)
        for ((p, kMap) in keyStatesByPosture) {
            if (posture != null && p != posture) continue
            for (st in kMap.values) st.lobes.removeAll { it.towards == lc }
        }
        if (posture != null) {
            keyStatesByPosture[posture]?.remove(lc)
            version++; cachedPosteriors.remove(posture)
        } else {
            keyStatesByPosture.values.forEach { it.remove(lc) }
            version++; cachedPosteriors.clear()
        }
    }

    private val controls = ControlKeyModel()

    @Synchronized
    fun recordControlTouch(spec: ControlSpec, x: Float, y: Float, geometry: KeyboardLayoutGeometry, weight: Double = 0.8) {
        val (u, v) = spec.offset(x, y, geometry)
        controls.observe(spec.key, u, v, geometry.posture, weight)
    }

    /** A press that landed on [key] was really meant for [letter]. */
    @Synchronized
    fun recordControlSlip(key: ControlKey, letter: Char, x: Float, y: Float, geometry: KeyboardLayoutGeometry) {
        val c = letter.lowercaseChar()
        val k = geometry.keyFor(c) ?: return
        val (u, v) = geometry.toNormalizedOffset(x, y, k)
        if (u * u + v * v > 2.6) return
        controls.slip(key, c, geometry.posture, u, v)
        recordConfirmedTouch(x, y, c, geometry, wasDeletedAndRetyped = true)
    }

    /** A press that landed on [from] was really meant for [to]. */
    @Synchronized
    fun recordControlSwap(from: ControlKey, to: ControlSpec, x: Float, y: Float, geometry: KeyboardLayoutGeometry) {
        val (u, v) = to.offset(x, y, geometry)
        controls.swap(from, to.key, geometry.posture, u, v)
        controls.observe(to.key, u, v, geometry.posture, 1.3)
    }

    @Synchronized
    fun controlSamples(key: ControlKey, posture: PostureProfile) = controls.samples(key, posture)

    @Synchronized
    fun controlPosterior(key: ControlKey, posture: PostureProfile): KeyGaussianPosterior {
        val zone = when (key) {
            ControlKey.SHIFT, ControlKey.SYMBOLS, ControlKey.COMMA -> ThumbZone.LEFT_HAND
            ControlKey.BACKSPACE, ControlKey.DOT, ControlKey.ENTER -> ThumbZone.RIGHT_HAND
            ControlKey.SPACE -> null
        }
        val z = zone?.let { zoneStatsByPosture[posture]?.get(it) }
        if (z == null || z.effectiveN < 15.0) return controls.posterior(key, posture)
        val shrink = min(0.5, z.effectiveN / (z.effectiveN + 25.0))
        return controls.posterior(key, posture, (z.meanU * shrink).coerceIn(-0.25, 0.25), (z.meanV * shrink).coerceIn(-0.25, 0.25))
    }

    /** Shared-spread score so a very tight key cannot outvote its neighbours. */
    private fun fit(post: KeyGaussianPosterior, u: Double, v: Double): Double {
        val du = u - post.muU
        val dv = v - post.muV
        val su = sqrt(post.varU).coerceIn(0.3, 0.5)
        val sv = sqrt(post.varV).coerceIn(0.3, 0.5)
        return -0.5 * (du * du / (su * su) + dv * dv / (sv * sv))
    }

    private fun slipBonus(slip: ControlKeyModel.Slip?, u: Double, v: Double): Double {
        if (slip == null) return 0.0
        val su = u - slip.u
        val sv = v - slip.v
        val near = 1.0 - min(1.0, (su * su + sv * sv) / 0.2)
        return near * min(2.4, 0.7 * slip.count)
    }

    /**
     * Decides whether a touch belongs to a letter or a control key.
     * [hit] is the control key under the finger, or null when the finger is on a letter.
     */
    @Synchronized
    fun resolveWithControls(x: Float, y: Float, geometry: KeyboardLayoutGeometry, hit: ControlSpec?, all: List<ControlSpec>): ResolvedTouch {
        val posture = geometry.posture
        val posteriors = ensurePosteriors(geometry)
        fun controlFit(s: ControlSpec): Double {
            val (u, v) = s.offset(x, y, geometry)
            return fit(controlPosterior(s.key, posture), u, v)
        }

        if (hit != null) {
            val own = controlPosterior(hit.key, posture)
            val (u, v) = hit.offset(x, y, geometry)
            val du = u - own.muU
            val dv = v - own.muV
            // The heart of every control key always belongs to it.
            if (du * du + dv * dv < 0.28 * 0.28 || u * u + v * v < 0.22 * 0.22) return ResolvedTouch(null, hit.key)
            val ownScore = fit(own, u, v)

            var bestLetter: Char? = null
            var bestGain = 0.0
            for (k in geometry.keysWithinRadius(x, y, 1.5)) {
                val post = posteriors[k.char] ?: continue
                val slip = controls.slipFor(hit.key, k.char, posture)
                if (post.rawObservationCount < COVERAGE_SAMPLES && slip == null) continue
                val (lu, lv) = geometry.toNormalizedOffset(x, y, k)
                val gain = fit(post, lu, lv) + slipBonus(slip, lu, lv) - ownScore - 0.8
                if (gain > bestGain) { bestGain = gain; bestLetter = k.char }
            }
            if (bestLetter != null) return ResolvedTouch(bestLetter, null)

            var bestControl: ControlKey? = null
            for (o in all) {
                if (o.key == hit.key) continue
                val swap = controls.swapFor(hit.key, o.key, posture)
                if (swap == null && controls.samples(o.key, posture) < COVERAGE_SAMPLES) continue
                val (ou, ov) = o.offset(x, y, geometry)
                if (ou * ou + ov * ov > 1.0) continue
                val gain = controlFit(o) + slipBonus(swap, ou, ov) - ownScore - 0.8
                if (gain > bestGain) { bestGain = gain; bestControl = o.key }
            }
            if (bestControl != null) return ResolvedTouch(null, bestControl)
            return ResolvedTouch(null, hit.key)
        }

        val letter = resolveTapKey(x, y, geometry)
        val k = geometry.keyFor(letter) ?: return ResolvedTouch(letter, null)
        val post = posteriors[letter] ?: return ResolvedTouch(letter, null)
        val (lu, lv) = geometry.toNormalizedOffset(x, y, k)
        val au = lu - post.muU
        val av = lv - post.muV
        if (au * au + av * av < 0.28 * 0.28) return ResolvedTouch(letter, null)
        val ls = fit(post, lu, lv) + lobeBonus(posture, letter, lu, lv)
        for (o in all) {
            if (controls.samples(o.key, posture) < COVERAGE_SAMPLES) continue
            val (ou, ov) = o.offset(x, y, geometry)
            if (ou * ou + ov * ov > 0.9) continue
            if (controlFit(o) - ls > 1.0) return ResolvedTouch(null, o.key)
        }
        return ResolvedTouch(letter, null)
    }

    @Synchronized
    fun resetAll() {
        controls.reset()
        keyStatesByPosture.clear()
        zoneStatsByPosture.clear()
        version++; cachedPosteriors.clear()
        confusionCounts.clear()
        activeLobes.clear()
        recentTelemetry.clear()
        totalConfirmedObservations = 0
        calibrationSessionsCompleted = 0
    }

    /**
     * Compact TSV serialization for SQLite / JSON export & cross-session persistence.
     */
    @Synchronized
    fun exportStateLines(): List<String> {
        val lines = ArrayList<String>()
        lines.add("META\t$totalConfirmedObservations\t$calibrationSessionsCompleted")
        lines.add("BLOBS\t1")
        for ((posture, kMap) in keyStatesByPosture) {
            for ((ch, st) in kMap) {
                val lt = st.longTerm
                val sh = st.shortTerm
                lines.add(
                    "KEY\t${posture.storageKey}\t$ch\t" +
                        "${lt.effectiveN}\t${lt.rawCount}\t${lt.meanU}\t${lt.meanV}\t${lt.sUU}\t${lt.sUV}\t${lt.sVV}\t" +
                        "${sh.effectiveN}\t${sh.rawCount}\t${sh.meanU}\t${sh.meanV}\t${sh.sUU}\t${sh.sUV}\t${sh.sVV}"
                )
                for (l in st.lobes) lines.add("LOBE\t${posture.storageKey}\t$ch\t${l.towards}\t${l.u}\t${l.v}\t${l.weight}")
                if (st.scatter.isNotEmpty()) {
                    lines.add("DOTS\t${posture.storageKey}\t$ch\t" + st.scatter.joinToString(",") { (u, v) ->
                        "${Math.round(u * 1000)}:${Math.round(v * 1000)}"
                    })
                }
            }
        }
        for ((posture, zMap) in zoneStatsByPosture) {
            for ((zone, zs) in zMap) {
                lines.add(
                    "ZONE\t${posture.storageKey}\t${zone.name}\t" +
                        "${zs.effectiveN}\t${zs.rawCount}\t${zs.meanU}\t${zs.meanV}\t${zs.sUU}\t${zs.sUV}\t${zs.sVV}"
                )
            }
        }
        for ((pair, cnt) in confusionCounts) {
            lines.add("CONF\t${pair.first}\t${pair.second}\t$cnt")
        }
        controls.export(lines)
        return lines
    }

    @Synchronized
    fun importStateLines(lines: Iterable<String>) {
        resetAll()
        var hasBlobs = false
        for (line in lines) {
            if (line.isBlank()) continue
            val p = line.split('\t')
            when (p[0]) {
                "BLOBS" -> hasBlobs = true
                "LOBE" -> if (p.size >= 7) {
                    val ch = p[2].firstOrNull() ?: continue
                    val to = p[3].firstOrNull() ?: continue
                    val st = keyStatesByPosture[PostureProfile.fromStorageKey(p[1])]?.get(ch) ?: continue
                    val u = p[4].toDoubleOrNull() ?: continue
                    val v = p[5].toDoubleOrNull() ?: continue
                    val w = p[6].toDoubleOrNull() ?: continue
                    if (u.isFinite() && v.isFinite() && w.isFinite()) st.lobes.add(KeyLobe(to, u, v, w.coerceIn(0.0, KeyLobe.MAX_WEIGHT)))
                }
                "META" -> if (p.size >= 3) {
                    totalConfirmedObservations = p[1].toIntOrNull() ?: 0
                    calibrationSessionsCompleted = p[2].toIntOrNull() ?: 0
                }
                "KEY" -> if (p.size >= 17) {
                    val posture = PostureProfile.fromStorageKey(p[1])
                    val ch = p[2].firstOrNull() ?: continue
                    val lt = DecayedBivariateStats(
                        effectiveN = p[3].toDouble(), rawCount = p[4].toInt(),
                        meanU = p[5].toDouble(), meanV = p[6].toDouble(),
                        sUU = p[7].toDouble(), sUV = p[8].toDouble(), sVV = p[9].toDouble()
                    )
                    val sh = DecayedBivariateStats(
                        effectiveN = p[10].toDouble(), rawCount = p[11].toInt(),
                        meanU = p[12].toDouble(), meanV = p[13].toDouble(),
                        sUU = p[14].toDouble(), sUV = p[15].toDouble(), sVV = p[16].toDouble()
                    )
                    keyStatesByPosture.getOrPut(posture) { HashMap() }[ch] = PerKeyNiwState(ch, lt, sh)
                }
                "ZONE" -> if (p.size >= 10) {
                    val posture = PostureProfile.fromStorageKey(p[1])
                    val zone = runCatching { ThumbZone.valueOf(p[2]) }.getOrNull() ?: continue
                    val zs = DecayedBivariateStats(
                        effectiveN = p[3].toDouble(), rawCount = p[4].toInt(),
                        meanU = p[5].toDouble(), meanV = p[6].toDouble(),
                        sUU = p[7].toDouble(), sUV = p[8].toDouble(), sVV = p[9].toDouble()
                    )
                    zoneStatsByPosture.getOrPut(posture) { HashMap() }[zone] = zs
                }
                "DOTS" -> if (p.size >= 4) {
                    val ch = p[2].firstOrNull() ?: continue
                    val st = keyStatesByPosture[PostureProfile.fromStorageKey(p[1])]?.get(ch) ?: continue
                    for (pair in p[3].split(',')) {
                        val u = pair.substringBefore(':').toIntOrNull() ?: continue
                        val v = pair.substringAfter(':', "").toIntOrNull() ?: continue
                        st.addScatter(u / 1000.0, v / 1000.0)
                    }
                }
                "CTRL", "SLIP", "SWAP" -> controls.import(p)
                "CONF" -> if (p.size >= 4) {
                    val c1 = p[1].firstOrNull() ?: continue
                    val c2 = p[2].firstOrNull() ?: continue
                    confusionCounts[c1 to c2] = p[3].toIntOrNull() ?: 0
                }
            }
        }
        for (kMap in keyStatesByPosture.values) for (st in kMap.values) st.seedScatter()
        if (!hasBlobs) seedLobes()
        version++; cachedPosteriors.clear()
    }

    /** Rebuilds stretches from the neighbour mix-ups recorded by older versions. */
    private fun seedLobes() {
        for ((pair, count) in confusionCounts) {
            if (count < 2) continue
            val (from, to) = pair
            val (ou, ov) = KeyBlobs.standardOffset(from, to) ?: continue
            val kMap = keyStatesByPosture.values.maxByOrNull { it[from]?.longTerm?.rawCount ?: 0 } ?: continue
            val st = kMap[from] ?: continue
            val share = count.toDouble() / max(1, st.longTerm.rawCount)
            if (share < 0.08) continue
            val weight = min(KeyLobe.FULL, count * min(1.0, share * 3))
            if (weight <= KeyLobe.START) continue
            st.lobes.add(KeyLobe(to, ou * 0.62, ov * 0.62, weight))
        }
    }

    /**
     * Character to show for a touch. The unseen-model fallback is the geometric key; once the
     * neighbourhood has evidence the learned sweet spots decide. A key keeps a small anchor around
     * its own sweet spot so no key can be swallowed by its neighbours.
     */
    @Synchronized
    fun resolveTapKey(x: Float, y: Float, geometry: KeyboardLayoutGeometry): Char {
        val geometric = geometry.findGeometricNearestKey(x, y)
        val kMap = keyStatesByPosture[geometry.posture]
        if (kMap.isNullOrEmpty()) return geometric.char
        val posteriors = ensurePosteriors(geometry)

        var best = geometric
        var bestScore = Double.NEGATIVE_INFINITY
        var anchor = Double.MAX_VALUE
        var anchored: Char? = null
        val pw = geometry.keyPitchW
        val ph = geometry.keyPitchH
        for (k in geometry.keys) {
            if ((k.row == 3) != (geometric.row == 3)) continue
            val u = ((x - k.cx) / pw).toDouble()
            val v = ((y - k.cy) / ph).toDouble()
            val r2 = u * u + v * v
            if (r2 > 4.84) continue
            val post = posteriors[k.char] ?: continue
            val au = u - post.muU
            val av = v - post.muV
            val a2 = au * au + av * av
            if (a2 <= ANCHOR_RADIUS * ANCHOR_RADIUS && a2 < anchor) {
                anchor = a2
                anchored = k.char
            }
            var score = post.logLikelihood(u, v) + lobeBonus(geometry.posture, k.char, u, v)
            if (k === geometric) score += 0.15
            // Areas fade out smoothly at their furthest reach so no stray islands form.
            if (r2 > REACH_START) score -= (r2 - REACH_START) * 12.0
            if (score > bestScore) {
                bestScore = score
                best = k
            }
        }
        return anchored ?: best.char
    }

    @Synchronized
    fun samplesFor(keyChar: Char, posture: PostureProfile): Int =
        keyStatesByPosture[posture]?.get(keyChar.lowercaseChar())?.longTerm?.rawCount ?: 0

    /** Number of letter keys with at least [minSamples] confirmed touches in this posture. */
    @Synchronized
    fun coveredLetterCount(posture: PostureProfile, minSamples: Int = COVERAGE_SAMPLES): Int {
        val kMap = keyStatesByPosture[posture] ?: return 0
        return ('a'..'z').count { (kMap[it]?.longTerm?.rawCount ?: 0) >= minSamples }
    }

    @Synchronized
    fun coverageProgress(posture: PostureProfile): Double {
        val kMap = keyStatesByPosture[posture] ?: return 0.0
        val total = ('a'..'z').sumOf { min(COVERAGE_SAMPLES, kMap[it]?.longTerm?.rawCount ?: 0) }
        return total.toDouble() / (26 * COVERAGE_SAMPLES)
    }

    @Synchronized
    fun knownPostures(): List<PostureProfile> = keyStatesByPosture.keys.toList()

    @Synchronized
    fun confusionRateFor(keyChar: Char, posture: PostureProfile): Double {
        val n = samplesFor(keyChar, posture)
        if (n == 0) return 0.0
        val misses = confusionCounts.entries.sumOf { if (it.key.first == keyChar) it.value else 0 }
        return (misses.toDouble() / n).coerceIn(0.0, 1.0)
    }

    @Synchronized
    fun markCalibrationSession() {
        calibrationSessionsCompleted += 1
        version++; cachedPosteriors.clear()
    }

    private fun robustFactor(stats: DecayedBivariateStats, u: Double, v: Double): Double {
        if (stats.effectiveN < 8.0) return 1.0
        val vu = max(stats.sUU / stats.effectiveN, 0.04)
        val vv = max(stats.sVV / stats.effectiveN, 0.04)
        val du = u - stats.meanU
        val dv = v - stats.meanV
        val m2 = du * du / vu + dv * dv / vv
        return if (m2 <= 9.0) 1.0 else max(0.2, 9.0 / m2)
    }

    /** Offset prior for a key, pooled from nearby keys of the same hand plus the hand-wide average. */
    private fun neighbourPrior(
        k: KeySpec,
        geometry: KeyboardLayoutGeometry,
        kMap: Map<Char, PerKeyNiwState>?,
        zoneU: Double,
        zoneV: Double
    ): Pair<Double, Double> {
        if (kMap == null || k.row == 3) return zoneU to zoneV
        var su = 0.0
        var sv = 0.0
        var sw = 0.0
        for (o in geometry.keys) {
            if (o.char == k.char || o.row == 3 || o.thumbZone != k.thumbZone) continue
            val st = kMap[o.char]?.longTerm ?: continue
            if (st.effectiveN <= 0.0) continue
            val du = ((o.cx - k.cx) / geometry.keyPitchW).toDouble()
            val dv = ((o.cy - k.cy) / geometry.keyPitchH).toDouble()
            val d2 = du * du + dv * dv
            if (d2 > 9.0) continue
            val w = min(st.effectiveN, 12.0) / (1.0 + d2)
            su += w * st.meanU
            sv += w * st.meanV
            sw += w
        }
        if (sw <= 0.0) return zoneU to zoneV
        val blend = sw / (sw + 6.0)
        val lu = (su / sw).coerceIn(-0.4, 0.4) * 0.7
        val lv = (sv / sw).coerceIn(-0.4, 0.4) * 0.7
        return (blend * lu + (1 - blend) * zoneU) to (blend * lv + (1 - blend) * zoneV)
    }

    private fun ensurePosteriors(geometry: KeyboardLayoutGeometry): HashMap<Char, KeyGaussianPosterior> {
        val posture = geometry.posture
        cachedPosteriors[posture]?.let { cached ->
            if (cachedFor[posture] === geometry) return cached
            if (geometry.keys.all { it.char in cached }) { cachedFor[posture] = geometry; return cached }
        }

        val built = HashMap<Char, KeyGaussianPosterior>(geometry.keys.size * 4 / 3 + 4)
        val kMap = keyStatesByPosture[posture]
        val zMap = zoneStatsByPosture[posture]
        val minSamples = if (calibrationSessionsCompleted > 0) calibratedTrainingMinSamples else everydayMinConfidenceSamples

        for (k in geometry.keys) {
            val zStats = zMap?.get(k.thumbZone)
            // Hierarchical thumb-zone prior engages smoothly once the hand zone has >= 15 confirmed taps
            val zShrink = if (zStats != null && zStats.effectiveN >= 15.0) {
                min(0.65, zStats.effectiveN / (zStats.effectiveN + 25.0))
            } else 0.0
            val handU = if (zStats != null) (zStats.meanU * zShrink).coerceIn(-0.35, 0.35) else 0.0
            val handV = if (zStats != null) (zStats.meanV * zShrink).coerceIn(-0.35, 0.35) else 0.0
            val (zU, zV) = neighbourPrior(k, geometry, kMap, handU, handV)

            val st = kMap?.get(k.char)
            val post = if (st != null) {
                st.computePosterior(zU, zV, minSamples)
            } else {
                KeyGaussianPosterior(
                    keyChar = k.char,
                    muU = zU,
                    muV = zV,
                    varU = KeyGaussianPosterior.DEFAULT_SIGMA_U * KeyGaussianPosterior.DEFAULT_SIGMA_U,
                    covUV = 0.0,
                    varV = KeyGaussianPosterior.DEFAULT_SIGMA_V * KeyGaussianPosterior.DEFAULT_SIGMA_V,
                    effectiveSamples = 0.0,
                    rawObservationCount = 0
                )
            }
            built[k.char] = post
        }
        cachedPosteriors[posture] = built
        buildLobes(posture, built)
        cachedFor[posture] = geometry
        version++
        return built
    }

    private fun defaultLogLikelihood(u: Double, v: Double): Double {
        val vu = KeyGaussianPosterior.DEFAULT_SIGMA_U * KeyGaussianPosterior.DEFAULT_SIGMA_U
        val vv = KeyGaussianPosterior.DEFAULT_SIGMA_V * KeyGaussianPosterior.DEFAULT_SIGMA_V
        val m2 = min((u * u) / vu + (v * v) / vv, KeyGaussianPosterior.MAX_MAHALANOBIS_SQ)
        return -0.5 * (2.0 * ln(2.0 * Math.PI) + ln(vu * vv) + m2)
    }

    companion object {
        const val COVERAGE_SAMPLES = 6
        const val MISSING_KEY_SCORE = -7.0
        private const val ANCHOR_RADIUS = 0.18
        private const val REACH_START = 1.1 * 1.1
        private const val DECODER_LOBE_SHARE = 0.6
    }
}
