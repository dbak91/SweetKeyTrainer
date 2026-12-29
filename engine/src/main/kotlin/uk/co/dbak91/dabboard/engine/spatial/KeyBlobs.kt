package uk.co.dbak91.dabboard.engine.spatial

import uk.co.dbak91.dabboard.engine.model.KeySpec
import uk.co.dbak91.dabboard.engine.model.KeyboardLayoutGeometry
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * A stretch of one key's area reaching towards a neighbouring key.
 * It grows when taps meant for this key keep landing on that neighbour.
 */
class KeyLobe(val towards: Char, var u: Double, var v: Double, var weight: Double) {
    /** 0 until the slip has repeated, 1 once it is a settled habit. */
    val strength: Double get() = ((weight - START) / (FULL - START)).coerceIn(0.0, 1.0)

    companion object {
        const val START = 1.2
        const val FULL = 6.0
        const val MAX_WEIGHT = 12.0
    }
}

/** A lobe ready for scoring, shaped as a rounded band from the sweet spot outwards. */
internal class ActiveLobe(
    val key: Char,
    val towards: Char,
    private val au: Double,
    private val av: Double,
    bu: Double,
    bv: Double,
    strength: Double
) {
    private val du: Double
    private val dv: Double
    private val len2: Double
    private val peak = 2.8 * strength
    private val invVar: Double

    init {
        val r = sqrt(bu * bu + bv * bv)
        val scale = if (r > MAX_REACH) MAX_REACH / r else 1.0
        du = bu * scale - au
        dv = bv * scale - av
        len2 = max(1e-6, du * du + dv * dv)
        val sigma = 0.16 + 0.08 * strength
        invVar = 1.0 / (2 * sigma * sigma)
    }

    fun bonus(u: Double, v: Double): Double {
        val pu = u - au
        val pv = v - av
        val t = ((pu * du + pv * dv) / len2).coerceIn(0.0, 1.0)
        val eu = pu - t * du
        val ev = pv - t * dv
        val d2 = eu * eu + ev * ev
        if (d2 > 0.25) return 0.0
        return peak * exp(-d2 * invVar)
    }

    companion object {
        const val MAX_REACH = 0.82
    }
}

/** Which letter owns each cell of a grid laid over the keyboard. */
class KeyAreaMap(val cols: Int, val rows: Int, val cell: Float, val owner: IntArray) {
    fun at(x: Float, y: Float): Int {
        val c = (x / cell).toInt()
        val r = (y / cell).toInt()
        if (c !in 0 until cols || r !in 0 until rows) return -1
        return owner[r * cols + c]
    }

    private inline fun neighbours(i: Int, f: (Int) -> Unit) {
        val c = i % cols
        if (c > 0) f(i - 1)
        if (c < cols - 1) f(i + 1)
        if (i >= cols) f(i - cols)
        if (i + cols < owner.size) f(i + cols)
    }

    private fun pieces(): List<IntArray> {
        val seen = BooleanArray(owner.size)
        val out = ArrayList<IntArray>()
        val stack = IntArray(owner.size)
        for (s in owner.indices) {
            val o = owner[s]
            if (o < 0 || seen[s]) continue
            val cells = ArrayList<Int>()
            var top = 0
            stack[top++] = s
            seen[s] = true
            while (top > 0) {
                val i = stack[--top]
                cells.add(i)
                neighbours(i) { j -> if (!seen[j] && owner[j] == o) { seen[j] = true; stack[top++] = j } }
            }
            out.add(cells.toIntArray())
        }
        return out
    }

    /** Hands any stray fragment of a letter's area to the neighbour around it. */
    fun tidy() {
        val byOwner = pieces().groupBy { owner[it[0]] }
        if (byOwner.values.all { it.size == 1 }) return
        for ((o, list) in byOwner) {
            if (list.size < 2) continue
            val main = list.maxBy { it.size }
            for (p in list) {
                if (p === main) continue
                val around = HashMap<Int, Int>()
                for (i in p) neighbours(i) { j -> val n = owner[j]; if (n >= 0 && n != o) around[n] = (around[n] ?: 0) + 1 }
                val to = around.maxByOrNull { it.value }?.key ?: continue
                for (i in p) owner[i] = to
            }
        }
    }

    fun isConnected(): Boolean {
        val owners = pieces().map { owner[it[0]] }
        return owners.size == owners.toSet().size
    }
}

internal object KeyBlobs {
    fun record(lobes: MutableList<KeyLobe>, towards: Char, u: Double, v: Double, weight: Double) {
        val lobe = lobes.firstOrNull { it.towards == towards }
        if (lobe == null) {
            if (lobes.size >= 6) lobes.remove(lobes.minBy { it.weight })
            lobes.add(KeyLobe(towards, u, v, weight))
            return
        }
        val a = (weight / (lobe.weight + weight)).coerceIn(0.15, 0.6)
        lobe.u += a * (u - lobe.u)
        lobe.v += a * (v - lobe.v)
        lobe.weight = min(KeyLobe.MAX_WEIGHT, lobe.weight + weight)
    }

    fun decay(lobes: MutableList<KeyLobe>, except: Char?) {
        if (lobes.isEmpty()) return
        for (l in lobes) if (l.towards != except) l.weight *= 0.985
        lobes.removeAll { it.weight < 0.3 }
    }

    /** The neighbour was confirmed at this spot, so the stretch towards it gives a little back. */
    fun pushBack(lobe: KeyLobe, u: Double, v: Double, weight: Double) {
        val du = u - lobe.u
        val dv = v - lobe.v
        val d2 = du * du + dv * dv
        if (d2 < 0.16) lobe.weight -= 0.35 * weight * (1 - d2 / 0.16)
    }

    fun isLetterPair(a: KeySpec, b: KeySpec) = a.row < 3 && b.row < 3 && a.char != b.char

    /** Standard neighbour offset in key pitches, used to rebuild lobes from older saves. */
    fun standardOffset(from: Char, to: Char): Pair<Double, Double>? {
        val g = standard
        val a = g.keyFor(from) ?: return null
        val b = g.keyFor(to) ?: return null
        if (!isLetterPair(a, b)) return null
        val u = ((b.cx - a.cx) / g.keyPitchW).toDouble()
        val v = ((b.cy - a.cy) / g.keyPitchH).toDouble()
        return if (u * u + v * v <= 1.6 * 1.6) u to v else null
    }

    private val standard by lazy { KeyboardLayoutGeometry.buildStandardUkQwerty() }
}
