package uk.co.dbak91.dabboard.engine.spatial

import uk.co.dbak91.dabboard.engine.model.KeyboardLayoutGeometry
import uk.co.dbak91.dabboard.engine.model.PostureProfile
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Keys on the letter page that are not letters. */
enum class ControlKey(val label: String) {
    SHIFT("Shift"), BACKSPACE("Delete"), SYMBOLS("Symbols"), COMMA("Comma"),
    SPACE("Space"), DOT("Full stop"), ENTER("Enter")
}

data class ResolvedTouch(val letter: Char?, val control: ControlKey?)

/** Slot of a control key, gaps included. */
data class ControlSpec(val key: ControlKey, val cx: Float, val cy: Float, val width: Float, val height: Float)

private fun ControlSpec.core(g: KeyboardLayoutGeometry) = max(0f, (width - g.keyPitchW) * 0.5f)
private fun ControlSpec.scale(g: KeyboardLayoutGeometry) = min(1f, max(0.6f, width / g.keyPitchW))

/** Where a touch fell relative to a control key, in key pitches. Wide keys have a flat core. */
fun ControlSpec.offset(x: Float, y: Float, g: KeyboardLayoutGeometry): Pair<Double, Double> {
    val dx = x - cx
    val beyond = max(0f, abs(dx) - core(g))
    val u = (if (dx < 0) -beyond else beyond) / (g.keyPitchW * scale(g))
    return u.toDouble() to ((y - cy) / g.keyPitchH).toDouble()
}

fun ControlSpec.point(u: Double, v: Double, g: KeyboardLayoutGeometry): Pair<Float, Float> {
    // A wide key's sideways offset is drawn relative to its middle.
    val d = (abs(u) * g.keyPitchW * scale(g)).toFloat()
    return (cx + if (u < 0) -d else d) to (cy + (v * g.keyPitchH).toFloat())
}

/** Learned touch positions for the control keys. Guarded by [PersonalSpatialCalibrator]. */
internal class ControlKeyModel {
    class Slip(var count: Int = 0, var u: Double = 0.0, var v: Double = 0.0)

    private val states = HashMap<PostureProfile, HashMap<ControlKey, PerKeyNiwState>>()
    private val cache = HashMap<PostureProfile, HashMap<ControlKey, KeyGaussianPosterior>>()
    /** Presses on a control key that turned out to be meant for a letter, in that letter's coordinates. */
    private val slips = HashMap<PostureProfile, HashMap<Pair<ControlKey, Char>, Slip>>()
    /** Presses on one control key that were meant for another, in the intended key's coordinates. */
    private val swaps = HashMap<PostureProfile, HashMap<Pair<ControlKey, ControlKey>, Slip>>()

    private fun Slip.add(u: Double, v: Double) {
        val a = 1.0 / min(count + 1, 8)
        this.u += a * (u - this.u)
        this.v += a * (v - this.v)
        count++
    }

    fun swap(from: ControlKey, to: ControlKey, posture: PostureProfile, u: Double, v: Double) =
        swaps.getOrPut(posture) { HashMap() }.getOrPut(from to to) { Slip() }.add(u, v)

    fun swapFor(from: ControlKey, to: ControlKey, posture: PostureProfile) = swaps[posture]?.get(from to to)

    fun observe(key: ControlKey, u: Double, v: Double, posture: PostureProfile, weight: Double) {
        if (u * u + v * v > 2.25) return
        states.getOrPut(posture) { HashMap() }.getOrPut(key) { PerKeyNiwState('?') }.observe(u, v, weight)
        cache[posture]?.remove(key)
    }

    fun slip(key: ControlKey, letter: Char, posture: PostureProfile, u: Double, v: Double) {
        slips.getOrPut(posture) { HashMap() }.getOrPut(key to letter) { Slip() }.add(u, v)
    }

    fun slipFor(key: ControlKey, letter: Char, posture: PostureProfile) = slips[posture]?.get(key to letter)

    fun samples(key: ControlKey, posture: PostureProfile) = states[posture]?.get(key)?.longTerm?.rawCount ?: 0

    fun posterior(key: ControlKey, posture: PostureProfile, priorU: Double = 0.0, priorV: Double = 0.0): KeyGaussianPosterior {
        val m = cache.getOrPut(posture) { HashMap() }
        m[key]?.let { return it }
        val st = states[posture]?.get(key) ?: PerKeyNiwState('?')
        val p = st.computePosterior(priorU, priorV, 4.0)
        // Keep a sensible spread so a handful of identical presses cannot shrink a key away.
        val floor = 0.28 * 0.28
        val out = if (p.varU < floor || p.varV < floor) {
            p.copy(varU = max(p.varU, floor), varV = max(p.varV, floor))
        } else p
        m[key] = out
        return out
    }

    fun invalidate() = cache.clear()

    fun forgetLetter(c: Char, posture: PostureProfile?) {
        for ((p, m) in slips) if (posture == null || p == posture) m.keys.removeAll { it.second == c }
    }

    fun reset() {
        states.clear(); cache.clear(); slips.clear(); swaps.clear()
    }

    fun export(out: MutableList<String>) {
        fun s(d: DecayedBivariateStats) = "${d.effectiveN}\t${d.rawCount}\t${d.meanU}\t${d.meanV}\t${d.sUU}\t${d.sUV}\t${d.sVV}"
        for ((p, m) in states) for ((k, st) in m) out.add("CTRL\t${p.storageKey}\t${k.name}\t${s(st.longTerm)}\t${s(st.shortTerm)}")
        for ((p, m) in slips) for ((k, s) in m) out.add("SLIP\t${p.storageKey}\t${k.first.name}\t${k.second}\t${s.count}\t${s.u}\t${s.v}")
        for ((p, m) in swaps) for ((k, s) in m) out.add("SWAP\t${p.storageKey}\t${k.first.name}\t${k.second.name}\t${s.count}\t${s.u}\t${s.v}")
    }

    fun import(p: List<String>) {
        val posture = PostureProfile.fromStorageKey(p.getOrNull(1) ?: return)
        val key = runCatching { ControlKey.valueOf(p[2]) }.getOrNull() ?: return
        if (p[0] == "CTRL" && p.size >= 17) {
            fun s(i: Int) = DecayedBivariateStats(p[i].toDouble(), p[i + 1].toInt(), p[i + 2].toDouble(), p[i + 3].toDouble(),
                p[i + 4].toDouble(), p[i + 5].toDouble(), p[i + 6].toDouble())
            states.getOrPut(posture) { HashMap() }[key] = PerKeyNiwState('?', s(3), s(10))
        } else if (p[0] == "SLIP" && p.size >= 7) {
            val c = p[3].firstOrNull() ?: return
            slips.getOrPut(posture) { HashMap() }[key to c] = Slip(p[4].toInt(), p[5].toDouble(), p[6].toDouble())
        } else if (p[0] == "SWAP" && p.size >= 7) {
            val to = runCatching { ControlKey.valueOf(p[3]) }.getOrNull() ?: return
            swaps.getOrPut(posture) { HashMap() }[key to to] = Slip(p[4].toInt(), p[5].toDouble(), p[6].toDouble())
        }
    }
}
