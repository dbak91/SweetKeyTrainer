package uk.co.dbak91.dabboard.engine.nlp

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader

/**
 * Compact Stupid-Backoff Trigram & Bigram Language Model (`en_gb_trigram.dblm`).
 * Provides sub-0.1 ms synchronous contextual log-probabilities and fast next-word continuations.
 */
class BackoffTrigramModel private constructor(
    private val bigrams: HashMap<String, MutableList<Pair<String, Double>>>,
    private val bigramLookup: HashMap<Long, Double>,
    private val trigramLookup: HashMap<Long, Double>,
    private val trigramsByPrefix: HashMap<Long, MutableList<Pair<String, Double>>>
) {
    val bigramCount: Int = bigramLookup.size
    val trigramCount: Int = trigramLookup.size

    /**
     * Returns contextual log-probability ln P(word | prev2, prev1) using Stupid-Backoff (alpha = 0.4 -> ln(0.4) = -0.916).
     */
    fun scoreContext(word: String, prev1: String?, prev2: String? = null): Double {
        val wl = word.lowercase()
        val p1 = prev1?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "<bos>"
        val p2 = prev2?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

        if (p2 != null) {
            val tKey = hash3(p2, p1, wl)
            trigramLookup[tKey]?.let { return it }
        }

        val bKey = hash2(p1, wl)
        bigramLookup[bKey]?.let { return it - (if (p2 != null) 0.45 else 0.0) }

        return DEFAULT_BACKOFF_LOG_PROB
    }

    /** Context score when this continuation was actually observed. */
    fun observedScore(word: String, prev1: String?, prev2: String? = null): Double? {
        val p1 = prev1?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "<bos>"
        val p2 = prev2?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (p2 != null) trigramLookup[hash3(p2, p1, word)]?.let { return it }
        return bigramLookup[hash2(p1, word)]
    }

    /** [observedScore] for many words that share one context. */
    fun contextScorer(prev1: String?, prev2: String?): (String) -> Double? {
        val p1 = prev1?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "<bos>"
        val p2 = prev2?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val bi = fnv64(p1) xor 0x1F
        val tri = if (p2 != null) hash2(p2, p1) xor 0x3D else 0L
        return { word ->
            (if (p2 != null) trigramLookup[fnv64(word, tri)] else null) ?: bigramLookup[fnv64(word, bi)]
        }
    }

    /**
     * Predicts top next words when no characters of the next word have been typed yet.
     */
    fun predictNextWords(prev1: String?, prev2: String? = null, limit: Int = 5): List<Pair<String, Double>> {
        val p1 = prev1?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "<bos>"
        val p2 = prev2?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

        val combined = LinkedHashMap<String, Double>()
        if (p2 != null) {
            val prefixHash = hash2(p2, p1)
            trigramsByPrefix[prefixHash]?.forEach { (w, lp) ->
                combined[w] = lp + 0.5 // Prefer full trigram match over bigram backoff
            }
        }
        bigrams[p1]?.forEach { (w, lp) ->
            if (!combined.containsKey(w)) {
                combined[w] = lp
            }
        }
        return combined.entries
            .sortedByDescending { it.value }
            .take(limit)
            .map { it.key to it.value }
    }

    companion object {
        const val DEFAULT_BACKOFF_LOG_PROB = -6.2

        private fun fnv64(s: String, seed: Long = -3750763034362895579L): Long {
            var h = seed
            for (c in s) {
                h = h xor c.code.toLong()
                h *= 1099511628211L
            }
            return h
        }

        private fun hash2(w1: String, w2: String): Long {
            val h1 = fnv64(w1)
            return fnv64(w2, h1 xor 0x1F)
        }

        private fun hash3(w1: String, w2: String, w3: String): Long {
            val h12 = hash2(w1, w2)
            return fnv64(w3, h12 xor 0x3D)
        }

        fun loadFromStream(stream: InputStream): BackoffTrigramModel {
            val bigrams = HashMap<String, MutableList<Pair<String, Double>>>(4096)
            val bigramLookup = HashMap<Long, Double>(38000)
            val trigramLookup = HashMap<Long, Double>(30000)
            val trigramsByPrefix = HashMap<Long, MutableList<Pair<String, Double>>>(4096)

            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).useLines { lines ->
                for (line in lines) {
                    if (line.isBlank() || line.startsWith("#")) continue
                    val parts = line.split('\t')
                    when (parts[0]) {
                        "2" -> if (parts.size >= 4) {
                            val w1 = parts[1]
                            val w2 = parts[2]
                            val lp = parts[3].toDoubleOrNull() ?: continue
                            bigramLookup[hash2(w1, w2)] = lp
                            val list = bigrams.getOrPut(w1) { ArrayList() }
                            if (list.size < 10) list.add(w2 to lp)
                        }
                        "3" -> if (parts.size >= 5) {
                            val w1 = parts[1]
                            val w2 = parts[2]
                            val w3 = parts[3]
                            val lp = parts[4].toDoubleOrNull() ?: continue
                            trigramLookup[hash3(w1, w2, w3)] = lp
                            val pKey = hash2(w1, w2)
                            val list = trigramsByPrefix.getOrPut(pKey) { ArrayList() }
                            if (list.size < 8) list.add(w3 to lp)
                        }
                    }
                }
            }
            for (list in bigrams.values) list.sortByDescending { it.second }
            for (list in trigramsByPrefix.values) list.sortByDescending { it.second }
            return BackoffTrigramModel(bigrams, bigramLookup, trigramLookup, trigramsByPrefix)
        }

        fun loadDefaultFromClasspath(): BackoffTrigramModel {
            val stream = BackoffTrigramModel::class.java.classLoader
                ?.getResourceAsStream("nlp/en_gb_trigram.dblm")
                ?: error("Missing nlp/en_gb_trigram.dblm on classpath.")
            return loadFromStream(stream)
        }
    }
}
