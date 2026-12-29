package uk.co.dbak91.dabboard.ime.view

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import uk.co.dbak91.dabboard.engine.model.KeyboardLayoutGeometry
import uk.co.dbak91.dabboard.engine.spatial.KeyAreaMap
import uk.co.dbak91.dabboard.engine.spatial.PersonalSpatialCalibrator

/** Draws the learned letter areas as interlocking pieces. */
class KeyAreaRenderer(private val calibrator: PersonalSpatialCalibrator, private val onReady: () -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var requested: KeyboardLayoutGeometry? = null
    private var version = -1
    private var geometry: KeyboardLayoutGeometry? = null
    private var selected: Char? = null
    private var map: KeyAreaMap? = null
    private var bitmap: Bitmap? = null
    private var trained = BooleanArray(0)
    private var colors = IntArray(0)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dst = RectF()

    fun keyAt(g: KeyboardLayoutGeometry, x: Float, y: Float) =
        if (geometry !== g) null else map?.at(x, y)?.takeIf { it >= 0 }?.let { g.keys[it] }

    fun draw(canvas: Canvas, g: KeyboardLayoutGeometry, selectedKey: Char? = null) {
        if (requested !== g || calibrator.version != version) {
            val posteriors = calibrator.getPosteriorsForGeometry(g)
            requested = g
            version = calibrator.version
            val v = version
            Thread({
                val m = calibrator.keyAreaMap(g, (g.keyPitchW / 32f).coerceAtLeast(2f))
                main.post {
                    if (requested !== g || version != v) return@post
                    map = m
                    geometry = g
                    trained = BooleanArray(g.keys.size) { (posteriors[g.keys[it].char]?.rawObservationCount ?: 0) > 0 }
                    colors = assignColors(g)
                    paintBitmap(g, selected)
                    onReady()
                }
            }, "sweetkey-areas").start()
        }
        if (selectedKey != selected) {
            selected = selectedKey
            geometry?.let { paintBitmap(it, selectedKey) }
        }
        val m = map ?: return
        val b = bitmap ?: return
        dst.set(0f, 0f, m.cols * m.cell, m.rows * m.cell)
        canvas.drawBitmap(b, null, dst, paint)
    }

    private fun assignColors(g: KeyboardLayoutGeometry): IntArray {
        val out = IntArray(g.keys.size) { -1 }
        for (i in g.keys.indices) {
            val k = g.keys[i]
            val used = HashSet<Int>()
            for (j in 0 until i) if (g.keyDistance(k.char, g.keys[j].char) <= 1.7) used.add(out[j])
            var c = i % PALETTE.size
            while (c in used) c = (c + 1) % PALETTE.size
            out[i] = c
        }
        return IntArray(out.size) { PALETTE[out[it]] }
    }

    private fun paintBitmap(g: KeyboardLayoutGeometry, selectedKey: Char?) {
        val m = map ?: return
        val sel = g.keys.indexOfFirst { it.char == selectedKey }
        val px = IntArray(m.cols * m.rows)
        for (r in 0 until m.rows) for (c in 0 until m.cols) {
            val i = r * m.cols + c
            val o = m.owner[i]
            if (o < 0) continue
            val edge = (c > 0 && m.owner[i - 1] != o) || (c < m.cols - 1 && m.owner[i + 1] != o) ||
                (r > 0 && m.owner[i - m.cols] != o) || (r < m.rows - 1 && m.owner[i + m.cols] != o)
            val base = colors[o]
            px[i] = when {
                o == sel && edge -> 0xFFF8FAFC.toInt()
                o == sel -> withAlpha(base, 150)
                !trained[o] -> if (edge) 0xFF334155.toInt() else 0xFF1A2436.toInt()
                edge -> withAlpha(base, 220)
                else -> withAlpha(base, 80)
            }
        }
        val b = bitmap?.takeIf { it.width == m.cols && it.height == m.rows }
            ?: Bitmap.createBitmap(m.cols, m.rows, Bitmap.Config.ARGB_8888)
        b.setPixels(px, 0, m.cols, 0, 0, m.cols, m.rows)
        bitmap = b
    }

    private fun withAlpha(c: Int, a: Int) = Color.argb(a, Color.red(c), Color.green(c), Color.blue(c))

    private companion object {
        val PALETTE = intArrayOf(
            0xFFA78BFA.toInt(), 0xFF34D399.toInt(), 0xFFF472B6.toInt(), 0xFF60A5FA.toInt(),
            0xFF2DD4BF.toInt(), 0xFFE879F9.toInt(), 0xFFA3E635.toInt()
        )
    }
}
