package uk.co.dbak91.dabboard.engine.spatial

import kotlin.math.abs
import kotlin.math.max

/** Per-tap key scores stored in flat arrays for fast word scoring. */
class TapScores(private val taps: Array<DoubleArray>) {
    private var rows = DoubleArray(0)

    fun score(word: String): Double {
        val m = taps.size
        if (m == 0) return 0.0
        val n = word.length
        if (m == n) {
            var total = 0.0
            var i = 0
            while (i < n) {
                val c = word[i]
                val ci = index(c)
                val direct = at(taps[i], ci)
                if (i + 1 < n && c != word[i + 1]) {
                    val di = index(word[i + 1])
                    val nextDirect = at(taps[i + 1], di)
                    val swapped1 = at(taps[i], di)
                    val swapped2 = at(taps[i + 1], ci)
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

        val w = n + 1
        if (rows.size < w * 2) rows = DoubleArray(w * 4)
        val dp = rows
        var prev = 0
        var cur = w
        dp[0] = 0.0
        for (j in 1..n) dp[j] = dp[j - 1] + gap(word, j)
        for (i in 1..m) {
            val t = taps[i - 1]
            dp[cur] = i * -3.6
            for (j in 1..n) {
                if (abs(i - j) > 3) { dp[cur + j] = -1e9; continue }
                val match = dp[prev + j - 1] + at(t, index(word[j - 1]))
                val del = dp[cur + j - 1] + gap(word, j)
                val ins = dp[prev + j] - 3.6
                dp[cur + j] = max(match, max(del, ins))
            }
            val tmp = prev; prev = cur; cur = tmp
        }
        return dp[prev + n]
    }

    private fun gap(word: String, j: Int): Double {
        val c = word[j - 1]
        return when {
            c == '\'' -> -0.6
            j > 1 && word[j - 2] == c -> -2.6
            else -> -3.6
        }
    }

    private fun at(t: DoubleArray, i: Int) = if (i < 0) PersonalSpatialCalibrator.MISSING_KEY_SCORE else t[i]

    companion object {
        const val SIZE = 28
        fun index(c: Char): Int = when (c) {
            in 'a'..'z' -> c - 'a'
            '-' -> 26
            '\'' -> 27
            else -> -1
        }
        fun empty() = DoubleArray(SIZE) { PersonalSpatialCalibrator.MISSING_KEY_SCORE }
    }
}
