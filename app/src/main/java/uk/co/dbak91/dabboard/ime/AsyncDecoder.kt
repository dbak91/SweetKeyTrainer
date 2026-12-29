package uk.co.dbak91.dabboard.ime

import android.os.Handler
import android.os.Looper
import android.os.Process
import uk.co.dbak91.dabboard.engine.model.DecodeResult
import uk.co.dbak91.dabboard.engine.model.KeyboardLayoutGeometry
import uk.co.dbak91.dabboard.engine.model.TapEvent
import uk.co.dbak91.dabboard.engine.nlp.HybridTypingDecoder
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Works out suggestions off the UI thread. Only the newest request is kept. */
class AsyncDecoder(private val decoder: HybridTypingDecoder, private val neural: Boolean = true) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue()) { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
            r.run()
        }, "sweetkey-decoder").apply { isDaemon = true }
    }

    private class Job(
        val taps: List<TapEvent>,
        val geometry: KeyboardLayoutGeometry,
        val context: List<String>,
        val shift: Pair<Int, TapEvent>?,
        val task: FutureTask<DecodeResult>
    ) {
        fun matches(t: List<TapEvent>, g: KeyboardLayoutGeometry, c: List<String>, s: Pair<Int, TapEvent>?): Boolean {
            if (g !== geometry || t.size != taps.size || s != shift || c != context) return false
            for (i in t.indices) {
                val a = t[i]
                val b = taps[i]
                if (a === b) continue
                if (a.x != b.x || a.y != b.y || a.displayChar != b.displayChar || a.hasSpatialData != b.hasSpatialData) return false
            }
            return true
        }
    }

    private var latest: FutureTask<DecodeResult>? = null
    private var ahead: Job? = null
    private var generation = 0L

    private fun job(taps: List<TapEvent>, geometry: KeyboardLayoutGeometry, context: List<String>, shift: Pair<Int, TapEvent>?) =
        Job(taps, geometry, context, shift, FutureTask {
            val r = decoder.decodeActiveWord(taps, geometry, context, includeNeuralRescore = neural)
            if (shift == null) r else decoder.recoverShiftSlip(r, taps, shift.second, shift.first, geometry, context)
        })

    /** Gets the decoder and its caches ready before the first key press. */
    fun warmUp(geometry: KeyboardLayoutGeometry) {
        if (worker.isShutdown) return
        worker.execute {
            runCatching {
                val taps = "hello".map { c -> val k = geometry.keyFor(c)!!; TapEvent(k.cx, k.cy, c) }
                decoder.decodeActiveWord(emptyList(), geometry, listOf("the"), includeNeuralRescore = neural)
                decoder.decodeActiveWord(taps, geometry, listOf("the"), includeNeuralRescore = neural)
            }
        }
    }

    /** Starts decoding while the finger is still down. */
    fun prefetch(taps: List<TapEvent>, geometry: KeyboardLayoutGeometry, context: List<String>, shift: Pair<Int, TapEvent>? = null) {
        if (worker.isShutdown) return
        val j = job(taps, geometry, context, shift)
        ahead = j
        worker.execute { j.task.run() }
    }

    fun request(
        taps: List<TapEvent>,
        geometry: KeyboardLayoutGeometry,
        context: List<String>,
        shift: Pair<Int, TapEvent>? = null,
        onResult: (DecodeResult) -> Unit
    ) {
        if (worker.isShutdown) return
        val gen = ++generation
        val early = ahead?.takeIf { it.matches(taps, geometry, context, shift) }
        ahead = null
        if (early != null && early.task.isDone) {
            latest = early.task
            val result = runCatching { early.task.get() }.getOrNull()
            if (result != null) { onResult(result); return }
        }
        worker.queue.clear()
        val task = early?.task?.takeIf { !it.isDone } ?: job(taps, geometry, context, shift).task
        latest = task
        worker.execute {
            task.run()
            val result = runCatching { task.get() }.getOrNull() ?: return@execute
            main.post { if (gen == generation) onResult(result) }
        }
    }

    /** The newest result, finishing it now if the worker hasn't yet. */
    fun latestNow(): DecodeResult? {
        val task = latest ?: return null
        task.run()
        return runCatching { task.get(200, TimeUnit.MILLISECONDS) }.getOrNull()
    }

    fun ready(): DecodeResult? = latest?.takeIf { it.isDone }?.let { runCatching { it.get() }.getOrNull() }

    fun cancel() {
        generation++
        latest = null
        ahead = null
        worker.queue.clear()
    }

    fun shutdown() {
        cancel()
        worker.shutdownNow()
    }
}
