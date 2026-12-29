package uk.co.dbak91.dabboard.engine.training

import uk.co.dbak91.dabboard.engine.model.KeyboardLayoutGeometry
import uk.co.dbak91.dabboard.engine.model.TapEvent
import uk.co.dbak91.dabboard.engine.spatial.PersonalSpatialCalibrator

/**
 * Copy-typing of one prompt. Each tap moves on exactly one character, so users type at
 * their natural pace without correcting. Touches are held per word and only learned once
 * the rest of that word shows the user was still in step with the prompt.
 */
class GuidedPromptSession(
    prompt: String,
    private val calibrator: PersonalSpatialCalibrator,
    keepPunctuation: Boolean = true
) {
    val target: String = normalize(prompt).let { t ->
        if (keepPunctuation) t else t.replace('-', ' ').replace("'", "").replace(Regex(" +"), " ").trim()
    }
    var position: Int = 0
        private set

    var evaluated = 0
        private set
    var rawHits = 0
        private set
    var calibratedHits = 0
        private set
    var learned = 0
        private set
    var lostStep = false
        private set

    private class Held(val tap: TapEvent, val intended: Char, val geometry: KeyboardLayoutGeometry)
    private val held = ArrayList<Held>()
    private var consecutiveMisses = 0

    val isComplete: Boolean get() = position >= target.length
    val nextChar: Char? get() = target.getOrNull(position)
    val typedSoFar: String get() = target.substring(0, position)

    fun onTap(tap: TapEvent, geometry: KeyboardLayoutGeometry) {
        if (isComplete || lostStep) return
        // User skipped ahead to the next word: advance over the space if the tap fits that key.
        if (target[position] == ' ') {
            val following = target.getOrNull(position + 1) ?: return finishWord()
            if (offsetSq(tap, following, geometry) > MAX_OFFSET_SQ) return
            finishWord()
        }
        val expected = nextChar ?: return
        if (offsetSq(tap, expected, geometry) > MAX_OFFSET_SQ) {
            consecutiveMisses++
            if (consecutiveMisses >= 2) {
                held.clear()
                lostStep = true
                return
            }
        } else {
            consecutiveMisses = 0
            held.add(Held(tap, expected, geometry))
        }
        position++
        if (isComplete) flush()
    }

    fun onSpace() {
        if (isComplete || lostStep) return
        if (target[position] == ' ') finishWord()
    }

    fun undo() {
        if (position == 0 || lostStep) return
        position--
        if (target[position] == ' ') {
            if (position > 0) position--
            return
        }
        if (held.isNotEmpty()) held.removeAt(held.lastIndex)
        consecutiveMisses = 0
    }

    /** Commits the touches held for the current word. Safe to call at any point. */
    fun flush(): Int {
        if (lostStep || (consecutiveMisses > 0 && held.size < 2)) {
            held.clear()
            return 0
        }
        var count = 0
        var prev: TapEvent? = null
        for (h in held) {
            evaluated++
            if (h.tap.geometricChar == h.intended) rawHits++
            if (calibrator.resolveTapKey(h.tap.x, h.tap.y, h.geometry) == h.intended) calibratedHits++
            calibrator.recordConfirmedTouch(
                rawX = h.tap.x,
                rawY = h.tap.y,
                confirmedIntendedChar = h.intended,
                geometry = h.geometry,
                isExplicitCalibrationOrRetype = true,
                interKeyMs = prev?.let { (h.tap.timestampMs - it.timestampMs).coerceAtLeast(0L) } ?: 0L,
                pressure = h.tap.pressure,
                touchMajorPx = h.tap.touchMajorPx,
                timestampMs = h.tap.timestampMs
            )
            prev = h.tap
            count++
        }
        held.clear()
        learned += count
        return count
    }

    private fun finishWord() {
        flush()
        consecutiveMisses = 0
        position++
    }

    private fun offsetSq(tap: TapEvent, c: Char, g: KeyboardLayoutGeometry): Double {
        val key = g.keyFor(c) ?: return Double.MAX_VALUE
        val (u, v) = g.toNormalizedOffset(tap.x, tap.y, key)
        return u * u + v * v
    }

    companion object {
        private const val MAX_OFFSET_SQ = 1.5 * 1.5

        /** Keeps only characters on the letter page so training never needs a layout switch. */
        fun normalize(text: String): String = java.text.Normalizer.normalize(text.lowercase(), java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "").replace('’', '\'').split(Regex("\\s+"))
            .filter { w -> w.any { it in 'a'..'z' } && w.all { it in 'a'..'z' || it in "'-.,!?:;()\"" } }
            .map { w -> w.filter { it in 'a'..'z' || it == '-' || it == '\'' }.trim('-', '\'') }
            .filter { it.isNotEmpty() }
            .joinToString(" ")
    }
}
