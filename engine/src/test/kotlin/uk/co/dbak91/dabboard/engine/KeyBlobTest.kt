package uk.co.dbak91.dabboard.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.co.dbak91.dabboard.engine.model.KeyboardLayoutGeometry
import uk.co.dbak91.dabboard.engine.spatial.PersonalSpatialCalibrator
import kotlin.random.Random

class KeyBlobTest {
    private val g = KeyboardLayoutGeometry.buildStandardUkQwerty(includePunctuationKeys = false)
    private val rnd = Random(4)

    private fun tap(cal: PersonalSpatialCalibrator, c: Char, u: Double = 0.0, v: Double = 0.0) {
        val k = g.keyFor(c)!!
        val (x, y) = g.fromNormalizedOffset(u + rnd.nextDouble(-0.08, 0.08), v + rnd.nextDouble(-0.08, 0.08), k)
        cal.recordConfirmedTouch(x, y, c, g)
    }

    private fun at(cal: PersonalSpatialCalibrator, c: Char, u: Double, v: Double = 0.0): Char {
        val (x, y) = g.fromNormalizedOffset(u, v, g.keyFor(c)!!)
        return cal.resolveTapKey(x, y, g)
    }

    private fun trained(slips: Int) = PersonalSpatialCalibrator().apply {
        repeat(20) { for (c in 'a'..'z') tap(this, c, rnd.nextDouble(-0.2, 0.2), rnd.nextDouble(-0.2, 0.2)) }
        repeat(slips) { tap(this, 'g', -0.68); tap(this, 'g') }
    }

    @Test
    fun repeatedSlipsStretchTheKeyArea() {
        val cal = trained(8)
        assertEquals(listOf('f'), cal.stretchesOf('g', g.posture))
        assertEquals('g', at(cal, 'g', -0.6))
        assertEquals('f', at(cal, 'f', 0.0))
        assertEquals('h', at(cal, 'g', 0.65))

        val copy = PersonalSpatialCalibrator().apply { importStateLines(cal.exportStateLines()) }
        assertEquals('g', at(copy, 'g', -0.6))
    }

    @Test
    fun oneSlipDoesNotMoveTheArea() {
        val cal = trained(1)
        assertTrue(cal.stretchesOf('g', g.posture).isEmpty())
        assertEquals('f', at(cal, 'g', -0.65))
    }

    @Test
    fun olderSavesGetStretches() {
        val cal = trained(8)
        val legacy = cal.exportStateLines().filterNot { it.startsWith("BLOBS") || it.startsWith("LOBE") }
        val copy = PersonalSpatialCalibrator().apply { importStateLines(legacy) }
        assertEquals(listOf('f'), copy.stretchesOf('g', g.posture))
    }

    @Test
    fun areaMapMatchesResolvedKeys() {
        val cal = trained(8)
        val map = cal.keyAreaMap(g, 8f)
        val k = g.keyFor('g')!!
        assertEquals('g', g.keys[map.at(k.cx, k.cy)].char)
    }
}
