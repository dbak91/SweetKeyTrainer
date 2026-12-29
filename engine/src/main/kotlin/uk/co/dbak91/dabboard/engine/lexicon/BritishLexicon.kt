package uk.co.dbak91.dabboard.engine.lexicon

import uk.co.dbak91.dabboard.engine.model.DialectFlag
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class LexiconEntry(
    val id: Int,
    val canonical: String,
    val lower: String,
    val logProb: Double,
    val dialectFlag: DialectFlag,
    val charMask: Int
)

/**
 * High-speed British English (en-GB) Lexicon & Morphological Compound Validator.
 *
 * Design guarantees:
 * 1. British spellings (colour, favourite, organise, centre, theatre, travelling, Yorkshire, etc.)
 *    are strictly preferred over American variants (color, favorite, organize).
 * 2. Legitimate British spellings are NEVER converted into American English.
 * 3. Hyphenated expressions (e.g. "air-frying", "Wi-Fi", "well-known", "Newcastle-upon-Tyne") and
 *    contractions ("they're", "don't", "it's") are first-class tokens AND compositionally validated
 *    so intentional hyphens are never silently stripped into non-compound replacements like "airdrying".
 */
class BritishLexicon private constructor(
    entries: List<LexiconEntry>
) {
    val size: Int = entries.size
    private val byLower: HashMap<String, LexiconEntry> = HashMap(entries.size * 4 / 3 + 16)
    private val byLength: Array<MutableList<LexiconEntry>> = Array(36) { ArrayList() }
    private val bucketMasks = arrayOfNulls<IntArray>(36)
    private val bucketFirsts = arrayOfNulls<IntArray>(36)
    private val bucketChars = arrayOfNulls<ByteArray>(36)
    private val byPrefix2: HashMap<String, MutableList<LexiconEntry>> = HashMap(1024)
    private val topEntries: List<LexiconEntry>

    // Explicit US -> UK canonical mapping so we recognize when a candidate is a US variant of a UK word
    private val usToUkEquivalent: Map<String, String> = mapOf(
        "color" to "colour", "colors" to "colours", "colored" to "coloured", "colorful" to "colourful",
        "favor" to "favour", "favorite" to "favourite", "favorites" to "favourites",
        "honor" to "honour", "humor" to "humour", "labor" to "labour", "neighbor" to "neighbour",
        "neighbors" to "neighbours", "neighborhood" to "neighbourhood", "behavior" to "behaviour",
        "flavor" to "flavour", "harbor" to "harbour", "rumor" to "rumour",
        "organize" to "organise", "organized" to "organised", "organizing" to "organising", "organization" to "organisation",
        "realize" to "realise", "realized" to "realised", "realizing" to "realising",
        "recognize" to "recognise", "recognized" to "recognised", "analyze" to "analyse",
        "apologize" to "apologise", "criticize" to "criticise", "emphasize" to "emphasise",
        "minimize" to "minimise", "maximize" to "maximise", "optimize" to "optimise", "optimized" to "optimised",
        "customize" to "customise", "customized" to "customised", "personalize" to "personalise",
        "prioritize" to "prioritise", "summarize" to "summarise", "synchronize" to "synchronise",
        "authorize" to "authorise", "specialize" to "specialise", "quantize" to "quantise", "quantization" to "quantisation",
        "center" to "centre", "centers" to "centres", "theater" to "theatre",
        "kilometer" to "kilometre", "kilometers" to "kilometres", "liter" to "litre", "liters" to "litres",
        "fiber" to "fibre", "caliber" to "calibre", "defense" to "defence", "offense" to "offence",
        "catalog" to "catalogue",
        "traveling" to "travelling", "traveled" to "travelled", "traveler" to "traveller",
        "canceled" to "cancelled", "canceling" to "cancelling", "modeling" to "modelling", "modeled" to "modelled",
        "labeled" to "labelled", "labeling" to "labelling", "signaling" to "signalling",
        "jewelry" to "jewellery", "aluminum" to "aluminium", "gray" to "grey", "plow" to "plough",
        "mold" to "mould", "skeptical" to "sceptical", "maneuver" to "manoeuvre", "artifact" to "artefact",
        "cozy" to "cosy", "pajamas" to "pyjamas", "pediatric" to "paediatric", "anesthetic" to "anaesthetic"
    )

    init {
        for (e in entries) {
            byLower[e.lower] = e
            val lenBucket = e.lower.length.coerceAtMost(35)
            byLength[lenBucket].add(e)
            if (e.lower.length >= 2) {
                val p2 = e.lower.substring(0, 2)
                byPrefix2.getOrPut(p2) { ArrayList() }.add(e)
            }
        }
        for (bucket in byLength) {
            bucket.sortByDescending { it.logProb }
        }
        for (len in byLength.indices) {
            val b = byLength[len]
            val masks = IntArray(b.size)
            val firsts = IntArray(b.size)
            for (i in b.indices) {
                val e = b[i]
                masks[i] = e.charMask
                // Non-British entries are never retrieved.
                firsts[i] = if (e.dialectFlag == DialectFlag.EN_US_VARIANT) -1 else charBit(e.lower[0])
            }
            bucketMasks[len] = masks
            bucketFirsts[len] = firsts
            if (len < 35) {
                val chars = ByteArray(b.size * len)
                for (i in b.indices) {
                    val w = b[i].lower
                    for (c in 0 until len) chars[i * len + c] = if (w[c].code < 128) w[c].code.toByte() else 0
                }
                bucketChars[len] = chars
            }
        }
        for (list in byPrefix2.values) {
            list.sortByDescending { it.logProb }
        }
        topEntries = entries.sortedByDescending { it.logProb }.take(64)
    }

    fun lookup(word: String): LexiconEntry? = byLower[word.lowercase()]

    fun contains(word: String): Boolean = byLower.containsKey(word.lowercase())

    /** Frequent lowercase letter-only words, used to build training material. */
    fun commonWords(limit: Int): List<String> {
        val out = ArrayList<LexiconEntry>()
        for (len in 3..8) {
            for (e in byLength[len]) {
                if (out.size > limit * 6 && e.logProb < -11.0) break
                if (e.dialectFlag != DialectFlag.EN_US_VARIANT && e.canonical == e.lower && e.lower.all { it in 'a'..'z' }) {
                    out.add(e)
                }
            }
        }
        return out.sortedByDescending { effectiveBritishLogProb(it) }.take(limit).map { it.lower }
    }

    fun isBritishPreferredWord(word: String): Boolean {
        val entry = lookup(word) ?: return false
        return entry.dialectFlag == DialectFlag.EN_GB_PREFERRED
    }

    fun isAmericanOnlyVariant(word: String): Boolean {
        val wl = word.lowercase()
        if (usToUkEquivalent.containsKey(wl)) return true
        return lookup(wl)?.dialectFlag == DialectFlag.EN_US_VARIANT
    }

    fun britishEquivalentOf(word: String): String? = usToUkEquivalent[word.lowercase()]

    /**
     * Effective British English lexical log-probability: boosts UK-preferred orthography and penalizes
     * US-only spellings so British English is respected by default.
     */
    fun effectiveBritishLogProb(entry: LexiconEntry): Double {
        return when (entry.dialectFlag) {
            DialectFlag.EN_GB_PREFERRED -> entry.logProb + 1.15
            DialectFlag.NEUTRAL -> entry.logProb
            DialectFlag.EN_US_VARIANT -> entry.logProb - 3.75
        }
    }

    /**
     * Validates hyphenated & compound words (e.g. "air-frying", "well-known", "Newcastle-upon-Tyne",
     * "up-to-date", "Wi-Fi", "thirty-two") even when an ad-hoc compound isn't pre-enumerated as a single entry.
     */
    fun isLegitimateHyphenatedOrCompound(token: String): Boolean {
        val clean = token.trim()
        if (clean.length < 4 || !clean.contains('-')) return false
        if (clean.startsWith('-') || clean.endsWith('-') || clean.contains("--")) return false
        if (contains(clean)) return true

        val parts = clean.split('-')
        if (parts.size !in 2..4) return false
        return parts.all { part ->
            part.length >= 2 && (contains(part) || isProductiveBritishInflection(part.lowercase()))
        }
    }

    private fun isProductiveBritishInflection(lowerPart: String): Boolean {
        val suffixes = listOf("ing", "ed", "er", "ers", "s", "es", "ly", "ised", "ising")
        for (suf in suffixes) {
            if (lowerPart.length > suf.length + 2 && lowerPart.endsWith(suf)) {
                val stem = lowerPart.removeSuffix(suf)
                if (contains(stem) || contains("${stem}e")) return true
                // Doubled consonant stem e.g. "frying" -> "fry", "travelling" -> "travel", "air-fried" -> "fry"
                if (stem.length >= 3 && stem.last() == stem[stem.length - 2] && contains(stem.dropLast(1))) return true
                if (stem.endsWith("i") && contains(stem.dropLast(1) + "y")) return true
            }
        }
        return false
    }

    /**
     * Fast prefix completions for short / partially typed words.
     */
    fun findPrefixCompletions(prefix: String, limit: Int = 12): List<LexiconEntry> {
        val pl = prefix.lowercase()
        if (pl.isEmpty()) return topEntries.take(limit)
        if (pl.length == 1) {
            val ch = pl[0]
            val out = ArrayList<LexiconEntry>(limit)
            for (len in 1..10) {
                for (e in byLength[len]) {
                    if (e.dialectFlag != DialectFlag.EN_US_VARIANT && e.lower.startsWith(ch)) {
                        out.add(e)
                        if (out.size >= limit * 2) break
                    }
                }
            }
            return out.sortedByDescending { effectiveBritishLogProb(it) }.take(limit)
        }
        val bucket = byPrefix2[pl.substring(0, 2)] ?: return emptyList()
        val matches = ArrayList<LexiconEntry>(limit)
        for (e in bucket) {
            if (e.dialectFlag == DialectFlag.EN_US_VARIANT) continue
            if (e.lower.startsWith(pl) && e.lower.length <= pl.length + 7) {
                matches.add(e)
                if (matches.size >= limit) break
            }
        }
        return matches
    }

    /**
     * Retrieves candidate lexicon entries compatible with a tap sequence of length [tapLen],
     * using 26-bit character bitmask popcount pruning + bounded Damerau-Levenshtein / spatial anchor filtering.
     * Completes in ~0.4-1.4 ms across 32,500+ words on JVM/ART.
     */
    fun retrieveSpatialAndEditCandidates(
        primaryLiteral: String,
        plausibleFirstChars: Set<Char>,
        plausibleCharMask: Int,
        maxEditDist: Int = 2,
        maxCandidates: Int = 72
    ): List<LexiconEntry> {
        val n = primaryLiteral.length
        if (n == 0) return topEntries.take(12)

        val lowerLit = primaryLiteral.lowercase()
        val litMask = computeCharMask(lowerLit)
        val minLen = max(1, n - 1)
        val maxLen = min(34, if (n >= 4) n + 2 else n + 1)

        val out = ArrayList<LexiconEntry>(maxCandidates + 16)

        // Always include exact literal and apostrophe/hyphen punctuation variants if present
        byLower[lowerLit]?.let { out.add(it) }
        // Check common contraction expansions without typed apostrophe: "dont" -> "don't", "theyre" -> "they're", "im" -> "I'm"
        if (lowerLit.indexOf('\'') < 0 && n in 2..9) {
            for (splitPos in n - 1 downTo n - 2) {
                if (splitPos >= 1) {
                    val withApos = lowerLit.substring(0, splitPos) + "'" + lowerLit.substring(splitPos)
                    byLower[withApos]?.let { if (it !in out) out.add(it) }
                }
            }
        }
        val seeded = out.size

        var firstMask = 0
        var oddFirst = false
        for (c in plausibleFirstChars) {
            val bit = charBit(c)
            if (bit == 0) oddFirst = true else firstMask = firstMask or bit
        }
        val swapFirst = if (n >= 2) lowerLit[1] else '\u0000'
        val swapBit = if (n >= 2) charBit(swapFirst) else 0
        val rows = editRows.get()!!
        val peq = if (n <= 62 && lowerLit.all { it.code in 1..127 }) LongArray(128).also { t ->
            for (i in 0 until n) t[lowerLit[i].code] = t[lowerLit[i].code] or (1L shl i)
        } else null
        val notPlausible = plausibleCharMask.inv()
        val notLit = litMask.inv()

        for (step in 0..3) {
            val len = when (step) { 0 -> n; 1 -> n - 1; 2 -> n + 1; else -> n + 2 }
            if (len < minLen || len > maxLen) continue
            val bucket = byLength[len]
            val masks = bucketMasks[len]!!
            val firsts = bucketFirsts[len]!!
            val chars = bucketChars[len]
            val sameLen = (len == n)
            // Scan top frequency entries in each length bucket with bitmask filter
            val bucketScanCap = if (sameLen) masks.size else min(masks.size, 3200)
            val wanted = firstMask or swapBit
            val checkOdd = oddFirst || (n >= 2 && swapBit == 0)
            for (i in 0 until bucketScanCap) {
                val bit = firsts[i]
                if (bit == -1 || ((bit and wanted) == 0 && !(bit == 0 && checkOdd))) continue
                val mask = masks[i]
                val missingPlausible = Integer.bitCount(mask and notPlausible)
                if (missingPlausible > 2) continue
                val newBits = Integer.bitCount(mask and notLit)
                val bound = if (sameLen && (missingPlausible == 0 || (n >= 5 && newBits <= 1))) max(maxEditDist, 3) else maxEditDist
                if (newBits > bound) continue

                // Either first character is spatially plausible OR first two letters were transposed
                if ((bit and firstMask) == 0) {
                    val w = bucket[i].lower
                    val odd = bit == 0 && oddFirst && w[0] in plausibleFirstChars
                    val swapped = n >= 2 && bit == swapBit && w.length >= 2 && w[0] == swapFirst && w[1] == lowerLit[0]
                    if (!odd && !swapped) continue
                }
                val dist = if (peq != null && chars != null) bitDistance(peq, n, chars, i * len, len, bound)
                    else editDistance(lowerLit, bucket[i].lower, bound, rows)
                if (dist <= bound) {
                    val entry = bucket[i]
                    var dup = false
                    for (s in 0 until seeded) if (out[s].id == entry.id) { dup = true; break }
                    if (!dup) {
                        out.add(entry)
                        if (out.size >= maxCandidates) break
                    }
                }
            }
        }
        return out
    }

    companion object {
        private fun charBit(c: Char): Int = when (c) {
            in 'a'..'z' -> 1 shl (c - 'a')
            '-' -> 1 shl 26
            '\'' -> 1 shl 27
            else -> 0
        }

        fun computeCharMask(word: String): Int {
            var mask = 0
            for (c in word) mask = mask or charBit(c.lowercaseChar())
            return mask
        }

        private val editRows = ThreadLocal.withInitial { Array(3) { IntArray(64) } }

        /**
         * Allocation-light bounded Damerau-Levenshtein distance (handles adjacent letter transpositions like "teh" -> "the", "form" -> "from").
         */
        fun boundedDamerauLevenshtein(a: String, b: String, maxDist: Int): Int =
            editDistance(a, b, maxDist, editRows.get()!!)

        private fun bitDistance(peq: LongArray, la: Int, chars: ByteArray, off: Int, lb: Int, maxDist: Int): Int {
            var vp = -1L
            var vn = 0L
            var d0 = 0L
            var pmjOld = 0L
            var score = la
            val mask = 1L shl (la - 1)
            for (j in 0 until lb) {
                var pmj = peq[chars[off + j].toInt()]
                val tr = (((d0.inv()) and pmj) shl 1) and pmjOld
                pmjOld = pmj
                pmj = pmj or tr
                d0 = (((pmj and vp) + vp) xor vp) or pmj or vn
                var hp = vn or (d0 or vp).inv()
                var hn = d0 and vp
                if (hp and mask != 0L) score++ else if (hn and mask != 0L) score--
                hp = (hp shl 1) or 1L
                hn = hn shl 1
                vp = hn or (d0 or hp).inv()
                vn = hp and d0
                if (score - (lb - 1 - j) > maxDist) return maxDist + 1
            }
            return score
        }

        /** Bit-parallel optimal string alignment distance for words shorter than 64 characters. */
        private fun editDistance(a: String, b: String, maxDist: Int, rows: Array<IntArray>): Int {
            val la = a.length
            val lb = b.length
            if (abs(la - lb) > maxDist) return maxDist + 1
            if (la == 0 || la > 62) return bandedDistance(a, b, maxDist, rows)
            val peq = peqBuf.get()!!
            for (i in 0 until la) {
                val c = a[i].code
                if (c >= 128) { for (j in 0 until i) peq[a[j].code] = 0L; return bandedDistance(a, b, maxDist, rows) }
                peq[c] = peq[c] or (1L shl i)
            }
            var vp = -1L
            var vn = 0L
            var d0 = 0L
            var pmjOld = 0L
            var score = la
            val mask = 1L shl (la - 1)
            for (j in 0 until lb) {
                val c = b[j].code
                var pmj = if (c < 128) peq[c] else 0L
                val tr = (((d0.inv()) and pmj) shl 1) and pmjOld
                pmjOld = pmj
                pmj = pmj or tr
                d0 = (((pmj and vp) + vp) xor vp) or pmj or vn
                var hp = vn or (d0 or vp).inv()
                var hn = d0 and vp
                if (hp and mask != 0L) score++ else if (hn and mask != 0L) score--
                hp = (hp shl 1) or 1L
                hn = hn shl 1
                vp = hn or (d0 or hp).inv()
                vn = hp and d0
                if (score - (lb - 1 - j) > maxDist) { score = maxDist + 1; break }
            }
            for (i in 0 until la) peq[a[i].code] = 0L
            return score
        }

        private val peqBuf = ThreadLocal.withInitial { LongArray(128) }

        /** Only the diagonal band that can still end within [maxDist] is computed. */
        private fun bandedDistance(a: String, b: String, maxDist: Int, rows: Array<IntArray>): Int {
            if (a == b) return 0
            val la = a.length
            val lb = b.length

            if (lb + 2 >= rows[0].size) for (r in 0..2) rows[r] = IntArray(lb * 2 + 2)
            var prev2 = rows[0]
            var prev = rows[1]
            var curr = rows[2]
            val inf = maxDist + 1
            val band = maxDist
            for (j in 0..min(lb + 1, band + 1)) prev[j] = j

            for (i in 1..la) {
                val lo = max(1, i - band)
                val hi = min(lb, i + band)
                curr[lo - 1] = if (lo == 1) i else inf
                var rowMin = curr[lo - 1]
                val ca = a[i - 1]
                for (j in lo..hi) {
                    val cb = b[j - 1]
                    val cost = if (ca == cb) 0 else 1
                    var v = min(
                        min(curr[j - 1] + 1, prev[j] + 1),
                        prev[j - 1] + cost
                    )
                    if (i > 1 && j > 1 && ca == b[j - 2] && a[i - 2] == cb) {
                        v = min(v, prev2[j - 2] + 1)
                    }
                    curr[j] = v
                    if (v < rowMin) rowMin = v
                }
                if (hi < lb) curr[hi + 1] = inf
                if (rowMin > maxDist) return maxDist + 1
                val tmp = prev2
                prev2 = prev
                prev = curr
                curr = tmp
            }
            return prev[lb]
        }

        fun loadFromStream(stream: InputStream): BritishLexicon {
            val list = ArrayList<LexiconEntry>(33000)
            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).useLines { lines ->
                var id = 0
                for (line in lines) {
                    if (line.isBlank() || line.startsWith("#")) continue
                    val tab1 = line.indexOf('\t')
                    if (tab1 <= 0) continue
                    val tab2 = line.indexOf('\t', tab1 + 1)
                    val word = line.substring(0, tab1)
                    val logP = if (tab2 > tab1) {
                        line.substring(tab1 + 1, tab2).toDoubleOrNull() ?: -12.0
                    } else {
                        line.substring(tab1 + 1).toDoubleOrNull() ?: -12.0
                    }
                    val flagCode = if (tab2 > tab1) {
                        line.substring(tab2 + 1).trim().toIntOrNull() ?: 0
                    } else 0
                    val lower = word.lowercase()
                    list.add(
                        LexiconEntry(
                            id = id++,
                            canonical = word,
                            lower = lower,
                            logProb = logP,
                            dialectFlag = DialectFlag.fromCode(flagCode),
                            charMask = computeCharMask(lower)
                        )
                    )
                }
            }
            return BritishLexicon(list)
        }

        fun loadDefaultFromClasspath(): BritishLexicon {
            val stream = BritishLexicon::class.java.classLoader
                ?.getResourceAsStream("nlp/en_gb_lexicon.tsv")
                ?: error("Missing nlp/en_gb_lexicon.tsv on classpath. Run tools/build_british_nlp_assets.py first.")
            return loadFromStream(stream)
        }
    }
}
