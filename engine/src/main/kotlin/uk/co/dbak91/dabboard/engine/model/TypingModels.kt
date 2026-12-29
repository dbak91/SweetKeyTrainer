package uk.co.dbak91.dabboard.engine.model

import kotlin.math.hypot

enum class Orientation { PORTRAIT, LANDSCAPE }

enum class HandMode { TWO_THUMB, ONE_HAND_LEFT, ONE_HAND_RIGHT }

data class PostureProfile(
    val orientation: Orientation = Orientation.PORTRAIT,
    val handMode: HandMode = HandMode.TWO_THUMB
) {
    val storageKey: String get() = "${orientation.name}_${handMode.name}"

    companion object {
        fun fromStorageKey(key: String): PostureProfile {
            val parts = key.split("_", limit = 2)
            val orient = parts.getOrNull(0)?.let { runCatching { Orientation.valueOf(it) }.getOrNull() }
                ?: Orientation.PORTRAIT
            val hand = parts.getOrNull(1)?.let { runCatching { HandMode.valueOf(it) }.getOrNull() }
                ?: HandMode.TWO_THUMB
            return PostureProfile(orient, hand)
        }
    }
}

enum class ThumbZone { LEFT_HAND, RIGHT_HAND, CENTER_SHARED }

enum class InferredFinger { LEFT_THUMB, RIGHT_THUMB, SINGLE_FINGER, UNKNOWN }

enum class DialectFlag(val code: Int) {
    NEUTRAL(0),
    EN_GB_PREFERRED(1),
    EN_US_VARIANT(2);

    companion object {
        fun fromCode(code: Int): DialectFlag = entries.firstOrNull { it.code == code } ?: NEUTRAL
    }
}

enum class Aggressiveness {
    OFF,
    CONSERVATIVE,
    BALANCED,
    AGGRESSIVE
}

data class KeySpec(
    val char: Char,
    val label: String,
    val cx: Float,
    val cy: Float,
    val width: Float,
    val height: Float,
    val row: Int,
    val col: Int,
    val alternates: List<String> = emptyList(),
    val thumbZone: ThumbZone = ThumbZone.CENTER_SHARED
) {
    fun containsPixel(x: Float, y: Float): Boolean {
        val hw = width * 0.5f
        val hh = height * 0.5f
        return x >= (cx - hw) && x <= (cx + hw) && y >= (cy - hh) && y <= (cy + hh)
    }
}

/**
 * Resolution- and resize-invariant UK QWERTY keyboard geometry.
 * All spatial touch learning operates in pitch-normalized key coordinates:
 *   u = (x - key.cx) / keyPitchW
 *   v = (y - key.cy) / keyPitchH
 * When the user adjusts keyboard height, width, or one-handed docking, key centres and pitches
 * transform affinely while learned fractional offsets and 2x2 covariance matrices remain invariant.
 */
class KeyboardLayoutGeometry(
    val totalWidthPx: Float,
    val totalHeightPx: Float,
    val posture: PostureProfile = PostureProfile(),
    val activeViewportLeftPx: Float = 0f,
    val activeViewportWidthPx: Float = totalWidthPx,
    val keys: List<KeySpec>,
    val keyPitchW: Float,
    val keyPitchH: Float
) {
    private val byLowerChar: Map<Char, KeySpec> = keys.associateBy { it.char.lowercaseChar() }

    fun keyFor(ch: Char): KeySpec? = byLowerChar[ch.lowercaseChar()]

    fun toNormalizedOffset(x: Float, y: Float, key: KeySpec): Pair<Double, Double> {
        val u = ((x - key.cx) / keyPitchW).toDouble()
        val v = ((y - key.cy) / keyPitchH).toDouble()
        return u to v
    }

    fun fromNormalizedOffset(u: Double, v: Double, key: KeySpec): Pair<Float, Float> {
        val x = (key.cx + u * keyPitchW).toFloat()
        val y = (key.cy + v * keyPitchH).toFloat()
        return x to y
    }

    fun keyDistance(a: Char, b: Char): Double {
        val ka = keyFor(a) ?: return Double.POSITIVE_INFINITY
        val kb = keyFor(b) ?: return Double.POSITIVE_INFINITY
        return hypot(((ka.cx - kb.cx) / keyPitchW).toDouble(), ((ka.cy - kb.cy) / keyPitchH).toDouble())
    }

    fun areAdjacent(a: Char, b: Char): Boolean = keyDistance(a, b) <= 1.6

    fun findGeometricNearestKey(x: Float, y: Float): KeySpec {
        var best = keys.first()
        var bestDist = Float.MAX_VALUE
        for (k in keys) {
            val dx = (x - k.cx) / keyPitchW
            val dy = (y - k.cy) / keyPitchH
            val d = dx * dx + dy * dy
            if (d < bestDist) {
                bestDist = d
                best = k
            }
        }
        return best
    }

    fun keysWithinRadius(x: Float, y: Float, maxNormalizedRadius: Double = 2.35): List<KeySpec> {
        val r2 = maxNormalizedRadius * maxNormalizedRadius
        val near = ArrayList<KeySpec>(8)
        for (k in keys) {
            val du = ((x - k.cx) / keyPitchW).toDouble()
            val dv = ((y - k.cy) / keyPitchH).toDouble()
            if (du * du + dv * dv <= r2) {
                near.add(k)
            }
        }
        if (near.isEmpty()) {
            near.add(findGeometricNearestKey(x, y))
        }
        return near
    }

    fun inferFinger(
        x: Float,
        prevX: Float?,
        interKeyMs: Long,
        touchEllipseOrientationRad: Float? = null
    ): InferredFinger {
        if (posture.handMode == HandMode.ONE_HAND_LEFT) return InferredFinger.LEFT_THUMB
        if (posture.handMode == HandMode.ONE_HAND_RIGHT) return InferredFinger.RIGHT_THUMB

        val midX = activeViewportLeftPx + activeViewportWidthPx * 0.5f
        // Very fast cross-half chord (< 125 ms across > 35% width) strongly confirms alternating two-thumb entry
        if (prevX != null && interKeyMs in 15..135) {
            val jumpRatio = kotlin.math.abs(x - prevX) / activeViewportWidthPx
            if (jumpRatio > 0.34f) {
                return if (x < midX) InferredFinger.LEFT_THUMB else InferredFinger.RIGHT_THUMB
            }
        }
        // Optional hardware touch-ellipse orientation signal if non-zero
        if (touchEllipseOrientationRad != null && kotlin.math.abs(touchEllipseOrientationRad) > 0.08f) {
            if (x < midX && touchEllipseOrientationRad < 0f) return InferredFinger.LEFT_THUMB
            if (x >= midX && touchEllipseOrientationRad > 0f) return InferredFinger.RIGHT_THUMB
        }
        return if (x < midX - keyPitchW * 0.35f) {
            InferredFinger.LEFT_THUMB
        } else if (x > midX + keyPitchW * 0.35f) {
            InferredFinger.RIGHT_THUMB
        } else {
            InferredFinger.UNKNOWN
        }
    }

    companion object {
        private val ROW_0 = "qwertyuiop"
        private val ROW_1 = "asdfghjkl"
        private val ROW_2 = "zxcvbnm"

        private val LEFT_ZONE_CHARS = setOf('q', 'w', 'e', 'r', 't', 'a', 's', 'd', 'f', 'g', 'z', 'x', 'c', 'v', 'b')
        private val RIGHT_ZONE_CHARS = setOf('y', 'u', 'i', 'o', 'p', 'h', 'j', 'k', 'l', 'n', 'm')

        val LONG_PRESS_ALTERNATES: Map<Char, List<String>> = mapOf(
            'q' to listOf("1", "%"),
            'w' to listOf("2", "\\"),
            'e' to listOf("3", "é", "è", "ê", "€"),
            'r' to listOf("4", "®"),
            't' to listOf("5", "™"),
            'y' to listOf("6", "¥"),
            'u' to listOf("7", "ú", "ü", "û"),
            'i' to listOf("8", "í", "ï", "î"),
            'o' to listOf("9", "ó", "ö", "ô"),
            'p' to listOf("0", "£"),
            'a' to listOf("@", "á", "à", "â", "ä"),
            's' to listOf("£", "$", "ß"),
            'd' to listOf("#", "°"),
            'f' to listOf("&", "_"),
            'g' to listOf("-", "+"),
            'h' to listOf("(", ")"),
            'j' to listOf("/", ":"),
            'k' to listOf(";", "\""),
            'l' to listOf("'", "£"),
            'z' to listOf("*", "±"),
            'x' to listOf("!", "¡"),
            'c' to listOf("?", "ç", "©"),
            'v' to listOf("-", "–", "—"),
            'b' to listOf("'", "`"),
            'n' to listOf("ñ", "~"),
            'm' to listOf(".", ",", "…")
        )

        /**
         * Builds standard UK QWERTY letter + hyphen/apostrophe/space geometry matching Pixel 8a proportions
         * (default 1080px width x 760px 4-row keyboard area, supporting arbitrary width/height scaling & one-handed mode).
         */
        fun buildStandardUkQwerty(
            totalWidthPx: Float = 1080f,
            keyboardBodyHeightPx: Float = 640f,
            posture: PostureProfile = PostureProfile(),
            widthScale: Float = 1.0f,
            keySize: Float = 1.0f,
            horizontalBias: Float = 0.5f,
            includePunctuationKeys: Boolean = true
        ): KeyboardLayoutGeometry {
            val effectiveScale = when (posture.handMode) {
                HandMode.TWO_THUMB -> widthScale.coerceIn(0.6f, 1.0f)
                HandMode.ONE_HAND_LEFT, HandMode.ONE_HAND_RIGHT -> widthScale.coerceIn(0.6f, 0.86f).let {
                    if (widthScale > 0.95f) 0.82f else it
                }
            }
            val activeW = totalWidthPx * effectiveScale
            val leftOffset = when (posture.handMode) {
                HandMode.ONE_HAND_LEFT -> 0f
                HandMode.ONE_HAND_RIGHT -> totalWidthPx - activeW
                HandMode.TWO_THUMB -> (totalWidthPx - activeW) * horizontalBias.coerceIn(0f, 1f)
            }
            val fill = keySize.coerceIn(0.7f, 1.08f)

            val rowH = keyboardBodyHeightPx / 4.0f
            val pitchW = activeW / 10.0f
            val list = ArrayList<KeySpec>(30)

            fun zoneOf(c: Char): ThumbZone = when (c) {
                in LEFT_ZONE_CHARS -> ThumbZone.LEFT_HAND
                in RIGHT_ZONE_CHARS -> ThumbZone.RIGHT_HAND
                else -> ThumbZone.CENTER_SHARED
            }

            // Row 0: q..p (10 keys, full width)
            ROW_0.forEachIndexed { idx, ch ->
                val cx = leftOffset + (idx + 0.5f) * pitchW
                val cy = 0.5f * rowH
                list.add(
                    KeySpec(
                        char = ch,
                        label = ch.toString(),
                        cx = cx,
                        cy = cy,
                        width = pitchW * minOf(0.99f, 0.92f * fill),
                        height = rowH * minOf(0.98f, 0.88f * fill),
                        row = 0,
                        col = idx,
                        alternates = LONG_PRESS_ALTERNATES[ch].orEmpty(),
                        thumbZone = zoneOf(ch)
                    )
                )
            }

            // Row 1: a..l (9 keys, indented by 0.5 pitchW)
            val row1Start = leftOffset + 0.5f * pitchW
            ROW_1.forEachIndexed { idx, ch ->
                val cx = row1Start + (idx + 0.5f) * pitchW
                val cy = 1.5f * rowH
                list.add(
                    KeySpec(
                        char = ch,
                        label = ch.toString(),
                        cx = cx,
                        cy = cy,
                        width = pitchW * minOf(0.99f, 0.92f * fill),
                        height = rowH * minOf(0.98f, 0.88f * fill),
                        row = 1,
                        col = idx,
                        alternates = LONG_PRESS_ALTERNATES[ch].orEmpty(),
                        thumbZone = zoneOf(ch)
                    )
                )
            }

            // Row 2: [Shift 1.5w] z..m (7 keys) [Backspace 1.5w]
            val row2Start = leftOffset + 1.5f * pitchW
            ROW_2.forEachIndexed { idx, ch ->
                val cx = row2Start + (idx + 0.5f) * pitchW
                val cy = 2.5f * rowH
                list.add(
                    KeySpec(
                        char = ch,
                        label = ch.toString(),
                        cx = cx,
                        cy = cy,
                        width = pitchW * minOf(0.99f, 0.92f * fill),
                        height = rowH * minOf(0.98f, 0.88f * fill),
                        row = 2,
                        col = idx,
                        alternates = LONG_PRESS_ALTERNATES[ch].orEmpty(),
                        thumbZone = zoneOf(ch)
                    )
                )
            }

            // Row 3 punctuation/compound keys directly accessible alongside spacebar: hyphen '-' and apostrophe '\''
            if (includePunctuationKeys) list.addAll(listOf(
                KeySpec(
                    char = '-',
                    label = "-",
                    cx = leftOffset + 2.0f * pitchW,
                    cy = 3.5f * rowH,
                    width = pitchW * minOf(0.99f, 0.90f * fill),
                    height = rowH * minOf(0.98f, 0.86f * fill),
                    row = 3,
                    col = 1,
                    alternates = listOf("_", "–", "—"),
                    thumbZone = ThumbZone.LEFT_HAND
                ),
                KeySpec(
                    char = '\'',
                    label = "'",
                    cx = leftOffset + 8.0f * pitchW,
                    cy = 3.5f * rowH,
                    width = pitchW * minOf(0.99f, 0.90f * fill),
                    height = rowH * minOf(0.98f, 0.86f * fill),
                    row = 3,
                    col = 7,
                    alternates = listOf("\"", "?", "!"),
                    thumbZone = ThumbZone.RIGHT_HAND
                )
            ))

            return KeyboardLayoutGeometry(
                totalWidthPx = totalWidthPx,
                totalHeightPx = keyboardBodyHeightPx,
                posture = posture,
                activeViewportLeftPx = leftOffset,
                activeViewportWidthPx = activeW,
                keys = list,
                keyPitchW = pitchW,
                keyPitchH = rowH
            )
        }
    }
}

/**
 * Full touch observation distinguishing physical touch coordinates, Android's geometric initial key,
 * spatial-decoder hypothesis, and the character ultimately accepted by the user (Section 3).
 */
data class TouchObservation(
    val rawX: Float,
    val rawY: Float,
    val normU: Double,
    val normV: Double,
    val initialRegisteredKey: Char,
    val intendedKey: Char?,
    val acceptedKey: Char?,
    val wasCorrected: Boolean = false,
    val wasDeletedAndRetyped: Boolean = false,
    val interKeyMs: Long = 0L,
    val instantWpm: Double = 0.0,
    val prevChar: Char? = null,
    val nextChar: Char? = null,
    val inferredFinger: InferredFinger = InferredFinger.UNKNOWN,
    val layoutWidthPx: Float = 1080f,
    val layoutHeightPx: Float = 640f,
    val keyPitchW: Float = 108f,
    val keyPitchH: Float = 160f,
    val posture: PostureProfile = PostureProfile(),
    val pressure: Float = 0.5f,
    val touchMajorPx: Float = 0f,
    val timestampMs: Long = System.currentTimeMillis()
)

data class TapEvent(
    val x: Float,
    val y: Float,
    val geometricChar: Char,
    val isUpperCase: Boolean = false,
    val pressure: Float = 0.5f,
    val touchMajorPx: Float = 0f,
    val touchOrientationRad: Float = 0f,
    val timestampMs: Long = System.currentTimeMillis(),
    /** Character shown to the user after applying the learned per-key sweet spots. */
    val resolvedChar: Char = geometricChar,
    /** False for characters re-entered into composition from existing editor text. */
    val hasSpatialData: Boolean = true
) {
    val displayChar: Char get() = if (isUpperCase) resolvedChar.uppercaseChar() else resolvedChar
}

data class SuggestionCandidate(
    val word: String,
    val totalScore: Double,
    val spatialLogLik: Double,
    val lexicalLogProb: Double,
    val ngramLogProb: Double,
    val neuralLogProb: Double,
    val personalBoost: Double,
    val isExactLiteral: Boolean,
    val shouldAutoCommit: Boolean,
    val sourceTag: String
)

data class DecodeResult(
    val literalTyped: String,
    val suggestions: List<SuggestionCandidate>,
    val autoCommitCandidate: SuggestionCandidate?,
    val tier1LatencyMs: Double,
    val tier2NeuralApplied: Boolean = false,
    val tier2LatencyMs: Double = 0.0
) {
    fun distanceBetween(x1: Float, y1: Float, x2: Float, y2: Float): Float = hypot(x2 - x1, y2 - y1)
}
