package uk.co.dbak91.dabboard.engine.learning

import uk.co.dbak91.dabboard.engine.model.KeyboardLayoutGeometry
import uk.co.dbak91.dabboard.engine.model.TapEvent

data class AlignedTouch(val tap: TapEvent, val intended: Char, val index: Int)

/**
 * Maps recorded touches onto the spelling the user finally settled on.
 * Returns nothing when the difference looks like rephrasing or a spelling slip.
 */
object TouchAlignment {
    private const val MAX_OFFSET_SQ = 1.45 * 1.45

    fun align(taps: List<TapEvent>, word: String, geometry: KeyboardLayoutGeometry): List<AlignedTouch> {
        if (taps.isEmpty() || word.isEmpty()) return emptyList()
        val w = word.lowercase()
        if (w.any { geometry.keyFor(it) == null && it != '-' && it != '\'' }) return emptyList()
        val typed = String(CharArray(taps.size) { taps[it].resolvedChar.lowercaseChar() })

        val pairs: List<Pair<Int, Int>>? = when {
            w.length == taps.size -> taps.indices.map { it to it }
            w.length == taps.size + 1 && w.contains('\'') && !typed.contains('\'') -> {
                val apos = w.indexOf('\'')
                taps.indices.map { i -> i to if (i < apos) i else i + 1 }
            }
            w.length > taps.size && w.startsWith(typed) && taps.size >= 3 ->
                taps.indices.map { it to it }
            kotlin.math.abs(w.length - taps.size) == 1 && minOf(w.length, taps.size) >= 3 ->
                singleGap(typed, w, geometry)
            else -> null
        }
        if (pairs == null || pairs.isEmpty()) return emptyList()

        var substitutions = 0
        for ((ti, wi) in pairs) {
            val from = typed[ti]
            val to = w[wi]
            if (from != to) {
                if (!geometry.areAdjacent(from, to)) return emptyList()
                substitutions++
            }
        }
        if (substitutions > maxOf(1, (pairs.size + 1) / 2)) return emptyList()

        val out = ArrayList<AlignedTouch>(pairs.size)
        for ((ti, wi) in pairs) {
            val tap = taps[ti]
            if (!tap.hasSpatialData) continue
            val key = geometry.keyFor(w[wi]) ?: continue
            val (u, v) = geometry.toNormalizedOffset(tap.x, tap.y, key)
            if (u * u + v * v <= MAX_OFFSET_SQ) out.add(AlignedTouch(tap, w[wi], ti))
        }
        return out
    }

    /** Aligns labels for touches the user deleted and replaced while composing. */
    fun alignRetypes(
        deleted: List<Pair<Int, TapEvent>>,
        word: String,
        geometry: KeyboardLayoutGeometry
    ): List<AlignedTouch> {
        if (deleted.isEmpty()) return emptyList()
        val w = word.lowercase()
        val out = ArrayList<AlignedTouch>()
        for ((idx, tap) in deleted) {
            if (!tap.hasSpatialData) continue
            val intended = w.getOrNull(idx) ?: return emptyList()
            if (!geometry.areAdjacent(tap.resolvedChar, intended)) return emptyList()
            val key = geometry.keyFor(intended) ?: return emptyList()
            val (u, v) = geometry.toNormalizedOffset(tap.x, tap.y, key)
            if (u * u + v * v > MAX_OFFSET_SQ) return emptyList()
            out.add(AlignedTouch(tap, intended, idx))
        }
        // Only the first attempt at each position counts, and only deletions that changed something.
        if (out.none { it.tap.resolvedChar.lowercaseChar() != it.intended }) return emptyList()
        return out.distinctBy { it.index }
    }

    fun looksLikeRepair(before: String, after: String, geometry: KeyboardLayoutGeometry): Boolean {
        val a = before.lowercase()
        val b = after.lowercase()
        if (a == b) return true
        if (a.length == b.length) {
            val diffs = a.indices.filter { a[it] != b[it] }
            if (diffs.size == 2 && diffs[1] == diffs[0] + 1 && a[diffs[0]] == b[diffs[1]] && a[diffs[1]] == b[diffs[0]]) return true
            return diffs.size <= maxOf(1, a.length / 3) && diffs.all { geometry.areAdjacent(a[it], b[it]) }
        }
        if (kotlin.math.abs(a.length - b.length) == 1) {
            return uk.co.dbak91.dabboard.engine.lexicon.BritishLexicon.boundedDamerauLevenshtein(a, b, 2) <= 2 &&
                minOf(a.length, b.length) >= 2
        }
        return false
    }

    private fun singleGap(typed: String, word: String, geometry: KeyboardLayoutGeometry): List<Pair<Int, Int>>? {
        val longerIsWord = word.length > typed.length
        val shortLen = minOf(typed.length, word.length)
        var bestGap = -1
        var bestCost = Int.MAX_VALUE
        for (gap in 0..shortLen) {
            var cost = 0
            var ok = true
            for (i in 0 until shortLen) {
                val j = if (i < gap) i else i + 1
                val t = if (longerIsWord) typed[i] else typed[j]
                val c = if (longerIsWord) word[j] else word[i]
                if (t != c) {
                    if (!geometry.areAdjacent(t, c)) { ok = false; break }
                    cost++
                }
            }
            if (ok && cost < bestCost) {
                bestCost = cost
                bestGap = gap
            }
        }
        if (bestGap < 0 || bestCost > 0) return null
        // Skip the characters on either side of the gap, where the true gap position is uncertain.
        return (0 until shortLen)
            .filter { it != bestGap - 1 && it != bestGap }
            .map { i ->
                val j = if (i < bestGap) i else i + 1
                if (longerIsWord) i to j else j to i
            }
    }
}
