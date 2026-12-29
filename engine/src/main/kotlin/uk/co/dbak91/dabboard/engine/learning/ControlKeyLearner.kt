package uk.co.dbak91.dabboard.engine.learning

import uk.co.dbak91.dabboard.engine.model.KeyboardLayoutGeometry
import uk.co.dbak91.dabboard.engine.model.TapEvent
import uk.co.dbak91.dabboard.engine.spatial.ControlKey
import uk.co.dbak91.dabboard.engine.spatial.ControlSpec
import uk.co.dbak91.dabboard.engine.spatial.PersonalSpatialCalibrator
import uk.co.dbak91.dabboard.engine.spatial.offset

/**
 * Learns where the user presses Shift, Delete, Space and the other control keys during everyday typing.
 * A press that is left alone teaches that key. A press that is undone and replaced by a neighbour
 * teaches the neighbour.
 */
class ControlKeyLearner(private val calibrator: PersonalSpatialCalibrator) {

    private class Press(val spec: ControlSpec, val x: Float, val y: Float, val time: Long, val g: KeyboardLayoutGeometry) {
        var age = 0
        val key get() = spec.key
    }

    private class Letter(val tap: TapEvent, val g: KeyboardLayoutGeometry)

    private val pending = ArrayList<Press>()
    private var last: Press? = null
    private var lastLetter: Letter? = null
    private var undone: Press? = null
    private var deletedLetter: Letter? = null
    private var shiftPress: Press? = null
    private var shiftLetters = 0
    private var shiftUndone: Press? = null
    private var committingShift: Press? = null
    private var shiftUndoneAt = 0L

    var enabled = true
    /** Keeps what was observed until [flush]. */
    var deferred = false
    private val queued = ArrayList<() -> Unit>()

    private fun learn(step: () -> Unit) {
        if (deferred) queued.add(step) else step()
    }

    /** Hands back everything observed so far, to be applied elsewhere. */
    fun takeSession(): List<() -> Unit> {
        if (enabled) pending.forEach { p -> queued.add { calibrator.recordControlTouch(p.spec, p.x, p.y, p.g) } }
        val out = if (enabled) queued.toList() else emptyList()
        reset()
        return out
    }

    fun reset() {
        queued.clear()
        pending.clear(); last = null; lastLetter = null; undone = null; deletedLetter = null
        shiftPress = null; shiftLetters = 0; shiftUndone = null; committingShift = null
    }

    fun flush() = takeSession().forEach { it() }

    /** [turnsShiftOn] is false when a Shift press switches Shift off or locks it. */
    fun onControl(spec: ControlSpec, x: Float, y: Float, time: Long, g: KeyboardLayoutGeometry, turnsShiftOn: Boolean = true) {
        if (!enabled) return reset()
        val p = Press(spec, x, y, time, g)
        val prev = last
        val letter = lastLetter

        if (spec.key == ControlKey.BACKSPACE) {
            if (prev != null && prev.key in UNDOABLE && time - prev.time < WINDOW) {
                pending.remove(prev)
                undone = prev
                last = null; lastLetter = null; deletedLetter = null
                return
            }
            val s = shiftPress
            if (s != null && shiftLetters > 0) {
                shiftLetters--
                if (shiftLetters == 0) {
                    pending.remove(s)
                    shiftUndone = s
                    shiftUndoneAt = time
                    shiftPress = null
                    last = null; lastLetter = null; deletedLetter = null
                    return
                }
            }
            undone = null
            deletedLetter = letter
        } else if (spec.key == ControlKey.SHIFT && !turnsShiftOn) {
            val s = shiftPress
            if (s != null && shiftLetters == 0 && time - s.time < WINDOW) {
                pending.remove(s)
                shiftUndone = s
                shiftUndoneAt = time
            }
            shiftPress = null
            last = null; lastLetter = null
            return
        } else {
            replaced(p)
            committingShift = shiftPress
            shiftPress = if (spec.key == ControlKey.SHIFT) p else null
            shiftLetters = 0
            shiftUndone = null
        }
        tick()
        pending.add(p)
        last = p
        lastLetter = null
    }

    /** The symbols page was closed again without typing anything. */
    fun onSymbolsAbandoned(time: Long) {
        val p = last ?: return
        if (p.key == ControlKey.SYMBOLS && time - p.time < WINDOW) {
            pending.remove(p)
            undone = p
            last = null
        }
    }

    /** Something outside the letter page happened, so earlier presses stand. */
    fun interrupt() {
        last = null; lastLetter = null; undone = null; deletedLetter = null
        shiftPress = null; shiftLetters = 0; shiftUndone = null
    }

    fun onLetter(tap: TapEvent, g: KeyboardLayoutGeometry) {
        if (!enabled) return reset()
        if (!tap.hasSpatialData) return interrupt()
        val c = tap.resolvedChar.lowercaseChar()
        val prev = last

        shiftUndone?.let { s ->
            if (tap.timestampMs - shiftUndoneAt < WINDOW && near(s, c, 1.3)) {
                learn { calibrator.recordControlSlip(ControlKey.SHIFT, c, s.x, s.y, s.g) }
            }
        }
        shiftUndone = null
        undone?.let { u ->
            if (tap.timestampMs - u.time < WINDOW * 2 && near(u, c)) learn { calibrator.recordControlSlip(u.key, c, u.x, u.y, u.g) }
        }
        undone = null

        if (prev?.key == ControlKey.BACKSPACE) {
            val d = deletedLetter
            if (d != null && d.tap.resolvedChar.lowercaseChar() == c && tap.timestampMs - prev.time < WINDOW && near(prev, c, 1.3)) {
                // Deleted a letter and typed it again: the Delete press was meant for that letter.
                pending.remove(prev)
                learn { calibrator.recordControlSlip(ControlKey.BACKSPACE, c, prev.x, prev.y, prev.g) }
            }
        }
        deletedLetter = null

        if (shiftPress != null) {
            shiftLetters++
            if (shiftLetters > 8) shiftPress = null
        }
        tick()
        last = null
        lastLetter = Letter(tap, g)
    }

    /** The word was committed with a Shift press read as a letter, pending the user's next move. */
    fun holdShiftSlip(x: Float, y: Float) {
        pending.removeAll { it.key == ControlKey.SHIFT && it.x == x && it.y == y }
        shiftPress = null; shiftLetters = 0
    }

    /** Autocorrect showed that a Shift press was meant to be [letter]. */
    fun onShiftSlipConfirmed(x: Float, y: Float, letter: Char, g: KeyboardLayoutGeometry) {
        if (!enabled) return
        pending.removeAll { it.key == ControlKey.SHIFT && it.x == x && it.y == y }
        learn { calibrator.recordControlSlip(ControlKey.SHIFT, letter, x, y, g) }
        shiftPress = null; shiftLetters = 0; shiftUndone = null
    }

    private fun replaced(p: Press) {
        undone?.let { u ->
            if (u.key != p.key && p.time - u.time < WINDOW * 2 && nearControl(u, p.spec)) {
                learn { calibrator.recordControlSwap(u.key, p.spec, u.x, u.y, u.g) }
            }
        }
        undone = null
        val d = deletedLetter
        if (d != null && last?.key == ControlKey.BACKSPACE && p.time - d.tap.timestampMs < WINDOW * 2) {
            val (u, v) = p.spec.offset(d.tap.x, d.tap.y, d.g)
            if (u * u + v * v < 1.2 * 1.2) learn { calibrator.recordControlTouch(p.spec, d.tap.x, d.tap.y, d.g, 1.3) }
        }
        deletedLetter = null
    }

    private fun tick() {
        val it = pending.iterator()
        while (it.hasNext()) {
            val p = it.next()
            if (++p.age >= SETTLE && p !== shiftPress && p !== committingShift) { confirm(p); it.remove() }
        }
        committingShift = null
    }

    private fun confirm(p: Press) = learn { calibrator.recordControlTouch(p.spec, p.x, p.y, p.g) }

    private fun near(p: Press, c: Char, limit: Double = NEAR): Boolean {
        val k = p.g.keyFor(c) ?: return false
        val (u, v) = p.g.toNormalizedOffset(p.x, p.y, k)
        return u * u + v * v < limit * limit
    }

    private fun nearControl(p: Press, other: ControlSpec): Boolean {
        val (u, v) = other.offset(p.x, p.y, p.g)
        return u * u + v * v < 1.2 * 1.2
    }

    private companion object {
        const val WINDOW = 2500L
        const val SETTLE = 4
        const val NEAR = 1.4
        val UNDOABLE = setOf(ControlKey.SPACE, ControlKey.COMMA, ControlKey.DOT, ControlKey.ENTER)
    }
}
