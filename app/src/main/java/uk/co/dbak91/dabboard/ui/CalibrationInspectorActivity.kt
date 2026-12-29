package uk.co.dbak91.dabboard.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import uk.co.dbak91.dabboard.engine.model.KeyboardLayoutGeometry
import uk.co.dbak91.dabboard.engine.model.PostureProfile
import uk.co.dbak91.dabboard.storage.DabBoardRuntime
import java.util.Locale

/**
 * Spatial Distribution Plotter & Personal Vocabulary / Rejected-Corrections Inspector (Sections 5, 6, 10, 13, 14).
 *
 * Lets the user:
 *  - Visually inspect the learned 2-sigma anisotropic rotated Gaussian distribution of EVERY key.
 *  - Tap any key on the plot to inspect its exact mean offset (muU, muV), covariance skew, and sample count,
 *    or selectively reset just that key!
 *  - View, manually add, or selectively delete individual learned words.
 *  - View or selectively forget rejected correction rules (e.g. `air-frying -> airdrying`).
 *  - Export all personal learning data as clean JSON to local app storage & clipboard.
 */
class CalibrationInspectorActivity : Activity() {

    companion object { const val EXTRA_WORDS = "words" }

    private lateinit var runtime: DabBoardRuntime
    private lateinit var plotView: SpatialPlotCanvasView
    private lateinit var selectedKeyInfoTv: TextView
    private lateinit var wordsContainer: LinearLayout
    private lateinit var rejectionsContainer: LinearLayout
    private lateinit var resetKeyBtn: Button
    private var posture = PostureProfile()
    private var selectedKey: Char? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runtime = DabBoardRuntime.get(applicationContext)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B1120"))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(24))
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val backBtn = makeButton("← Back", "#334155", "#F8FAFC").apply {
            setOnClickListener { finish() }
        }
        val titleTv = TextView(this).apply {
            text = "  Sweet spots and words"
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
        }
        headerRow.addView(backBtn)
        headerRow.addView(titleTv)
        root.addView(headerRow)

        // 1. Live Per-Key 2-Sigma Spatial Distribution Plot
        root.addView(sectionTitle("Where your taps land on each key"))
        posture = currentPosture(runtime.settings.handMode)
        plotView = SpatialPlotCanvasView(this)
        val postureBtn = makeButton("", "#2C2A47", "#F8FAFC")
        fun postureLabel() = "${posture.orientation.name.lowercase().replaceFirstChar { it.uppercase() }}, ${posture.handMode.label()} · change"
        postureBtn.text = postureLabel()
        postureBtn.setOnClickListener {
            val all = uk.co.dbak91.dabboard.engine.model.Orientation.entries.flatMap { o ->
                uk.co.dbak91.dabboard.engine.model.HandMode.entries.map { PostureProfile(o, it) }
            }
            posture = all[(all.indexOf(posture) + 1) % all.size]
            postureBtn.text = postureLabel()
            plotView.setPosture(posture)
            selectedKey = null
            resetKeyBtn.visibility = View.GONE
            selectedKeyInfoTv.text = "Tap a key on the map to see its details."
        }
        root.addView(postureBtn, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        root.addView(plotView)

        selectedKeyInfoTv = TextView(this).apply {
            text = "Each coloured piece is the area that types that letter. Orange rings are your sweet spots. Tap a key for details. Keys with no ring still need practice."
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setTextColor(Color.parseColor("#FDE68A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = cardDrawable("#1E293B")
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        root.addView(selectedKeyInfoTv)
        root.addView(makeButton("Inspect next key", "#2C2A47", "#F8FAFC").apply { setOnClickListener { plotView.selectNext() } },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        resetKeyBtn = makeButton("Reset this key", "#475569", "#F8FAFC").apply {
            visibility = View.GONE
            setOnClickListener {
                val c = selectedKey ?: return@setOnClickListener
                runtime.spatialCalibrator.resetKey(c, posture)
                runtime.persistLearningState()
                plotView.invalidate()
                selectedKeyInfoTv.text = "Key ${c.uppercaseChar()} is back to its default."
                visibility = View.GONE
            }
        }
        root.addView(resetKeyBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        // Top Confused Key Pairs readout
        val confusedPairs = runtime.spatialCalibrator.getTopConfusedKeyPairs(6)
        val confusedTv = TextView(this).apply {
            val summary = if (confusedPairs.isEmpty()) {
                "No recurring adjacent-key confusions recorded yet."
            } else {
                "Most confused key neighbours: " + confusedPairs.joinToString("  •  ") { (pair, cnt) ->
                    "'${pair.first.uppercase()}' hit near '${pair.second.uppercase()}' (${cnt}×)"
                }
            }
            text = summary
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(dp(4), dp(6), dp(4), dp(4))
        }
        root.addView(confusedTv)

        // 2. Rejected Corrections Memory (e.g. air-frying -> airdrying = BLOCKED)
        root.addView(sectionTitle("Corrections you turned down"))
        rejectionsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable("#1E293B")
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        root.addView(rejectionsContainer)

        // 3. Personal British & Custom Vocabulary
        val vocabHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16); bottomMargin = dp(6) }
        }
        val vocabTitle = TextView(this).apply {
            text = "Your words and slang"
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val addWordBtn = makeButton("+ Add words", "#F59E0B", "#0F172A").apply {
            setOnClickListener { showAddWordDialog() }
        }
        vocabHeaderRow.addView(vocabTitle)
        vocabHeaderRow.addView(addWordBtn)
        root.addView(vocabHeaderRow)
        root.addView(mutedLabel("Slang and spellings you use are learned over time. Once learned, SweetKey Trainer keeps them and fixes typos of them. Hold the word you typed in the suggestion bar to save it straight away."),
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        val shareRow = row()
        shareRow.addWeighted(makeButton("Share my words", "#2C2A47", "#F8FAFC").apply {
            setOnClickListener {
                val terms = runtime.personalProfile.exportPersonalTerms { runtime.lexicon.contains(it) }
                if (terms.isEmpty()) {
                    Toast.makeText(this@CalibrationInspectorActivity, "No learned words to share yet", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                AlertDialog.Builder(this@CalibrationInspectorActivity)
                    .setTitle("Share these words?")
                    .setMessage(terms.take(1500))
                    .setPositiveButton("Share") { _, _ ->
                        val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(android.content.Intent.EXTRA_TEXT, terms.take(20_000))
                        }
                        startActivity(android.content.Intent.createChooser(send, "Share my words"))
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        })
        shareRow.addWeighted(makeButton("Import words", "#2C2A47", "#F8FAFC").apply {
            setOnClickListener {
                startActivityForResult(android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(android.content.Intent.CATEGORY_OPENABLE)
                    type = "text/plain"
                }, IMPORT_WORDS_REQUEST)
            }
        })
        root.addView(shareRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        wordsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable("#1E293B")
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        root.addView(wordsContainer)

        // 4. Export & Selective Reset Actions
        root.addView(sectionTitle("Your data"))
        val exportRow = column(8)
        val exportBtn = makeButton("Export my data", "#594AEB", "#F8FAFC").apply {
            setOnClickListener {
                startActivityForResult(android.content.Intent(android.content.Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(android.content.Intent.CATEGORY_OPENABLE)
                    type = "application/json"
                    putExtra(android.content.Intent.EXTRA_TITLE, "sweetkey-trainer-data.json")
                }, EXPORT_REQUEST)
            }
        }
        val resetSpatialBtn = makeButton("Reset all sweet spots", "#475569", "#F8FAFC").apply {
            setOnClickListener {
                AlertDialog.Builder(this@CalibrationInspectorActivity)
                    .setTitle("Reset all sweet spots?")
                    .setMessage("Every key in every posture goes back to its default. Your words are kept.")
                    .setPositiveButton("Reset") { _, _ ->
                        runtime.resetSweetSpots()
                        plotView.invalidate()
                        selectedKeyInfoTv.text = "All sweet spots have been reset."
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
        exportRow.addView(exportBtn)
        exportRow.addView(resetSpatialBtn)
        root.addView(exportRow)

        scroll.addView(root)
        setContentView(LinearLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0B1120"))
            addView(scroll, LinearLayout.LayoutParams(-1, -1))
            applySystemInsets()
        })
        refreshLists()
        if (intent.getBooleanExtra(EXTRA_WORDS, false)) {
            scroll.post { scroll.scrollTo(0, vocabHeaderRow.top - dp(8)) }
        }
    }

    private fun refreshLists() {
        rejectionsContainer.removeAllViews()
        val rules = runtime.personalProfile.getAllRejectedRules()
            .distinctBy { "${it.originalForm.lowercase()}->${it.rejectedReplacement.lowercase()}" }

        if (rules.isEmpty()) {
            rejectionsContainer.addView(mutedLabel("No rejected corrections recorded yet. Whenever you undo or manually edit an autocorrection (e.g. restoring 'air-frying' from 'airdrying'), it appears here and is permanently blocked."))
        } else {
            for (r in rules.take(30)) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(4), 0, dp(4))
                }
                val lbl = TextView(this).apply {
                    text = "'${r.originalForm}' ↛ '${r.rejectedReplacement}'  (blocked ${r.rejectCount}×)"
                    setTextColor(Color.parseColor("#F8FAFC"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val del = makeButton("Forget", "#334155", "#FCA5A5").apply {
                    setOnClickListener {
                        runtime.personalProfile.deleteRejectedRule(r.originalForm, r.rejectedReplacement)
                        runtime.persistLearningState()
                        refreshLists()
                    }
                }
                row.addView(lbl)
                row.addView(del)
                rejectionsContainer.addView(row)
            }
        }

        wordsContainer.removeAllViews()
        val profile = runtime.personalProfile
        val allWords = profile.getAllLearnedWords()
            .filter { profile.isUserProtectedWord(it.lowerWord) || !runtime.lexicon.contains(it.lowerWord) }
            .sortedWith(compareByDescending<uk.co.dbak91.dabboard.engine.learning.LearnedWordEntry> { it.isTrustedPersonalWord }.thenByDescending { it.longTermCount })
        if (allWords.isEmpty()) {
            wordsContainer.addView(mutedLabel("No personal words yet. Type your own terms or add them here."))
        } else {
            for (entry in allWords.take(100)) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(4), 0, dp(4))
                }
                val statusTag = when {
                    runtime.personalProfile.isUserProtectedWord(entry.lowerWord) -> "Saved"
                    runtime.lexicon.contains(entry.lowerWord) -> "Often used"
                    entry.isTrustedPersonalWord -> "Learned"
                    else -> "New"
                }
                val lbl = TextView(this).apply {
                    text = String.format(
                        Locale.US,
                        "%s  •  %s, %d use%s",
                        entry.canonicalWord,
                        statusTag,
                        entry.longTermCount,
                        if (entry.longTermCount == 1) "" else "s"
                    )
                    setTextColor(if (entry.isTrustedPersonalWord) Color.parseColor("#F8FAFC") else Color.parseColor("#94A3B8"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val del = makeButton("Delete", "#334155", "#FCA5A5").apply {
                    setOnClickListener {
                        runtime.personalProfile.deleteLearnedWord(entry.canonicalWord)
                        runtime.persistLearningState()
                        refreshLists()
                    }
                }
                row.addView(lbl)
                row.addView(del)
                wordsContainer.addView(row)
            }
        }
    }

    private fun showAddWordDialog() {
        val input = EditText(this).apply {
            hint = "soz, innit, inabit"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            minLines = 2
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }
        AlertDialog.Builder(this)
            .setTitle("Add your words")
            .setMessage("Add one or more words, separated by spaces or commas.")
            .setView(input)
            .setPositiveButton("Save") { _, _ -> addTerms(input.text?.toString().orEmpty()) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun addTerms(text: String) {
        val n = runtime.personalProfile.addPersonalTerms(text)
        runtime.persistLearningState()
        refreshLists()
        Toast.makeText(this, if (n == 1) "Added 1 word" else "Added $n words", Toast.LENGTH_SHORT).show()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        when (requestCode) {
            EXPORT_REQUEST -> {
                val body = runtime.exportAllPersonalDataAsJson()
                val ok = runCatching {
                    contentResolver.openOutputStream(uri)!!.use { it.write(body.toByteArray()) }
                }.isSuccess
                Toast.makeText(this, if (ok) "Saved" else "Couldn't save the file", Toast.LENGTH_SHORT).show()
            }
            IMPORT_WORDS_REQUEST -> {
                val text = runCatching {
                    contentResolver.openInputStream(uri)!!.bufferedReader().use { r ->
                        val buf = CharArray(100_000)
                        var len = 0
                        while (len < buf.size) {
                            val n = r.read(buf, len, buf.size - len)
                            if (n < 0) break
                            len += n
                        }
                        String(buf, 0, len)
                    }
                }.getOrNull()
                if (text == null) {
                    Toast.makeText(this, "Couldn't read the file", Toast.LENGTH_SHORT).show()
                    return
                }
                val count = uk.co.dbak91.dabboard.engine.learning.CorrectionStateMachine.tokenize(text).map { it.text.lowercase() }.distinct().size
                AlertDialog.Builder(this)
                    .setTitle("Import $count words?")
                    .setMessage(text.take(400))
                    .setPositiveButton("Import") { _, _ -> addTerms(text) }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
    }
    /**
     * Interactive Canvas plot rendering fixed key boundaries, recent touch scatter,
     * and learned 2-sigma anisotropic rotated ellipses.
     */
    private inner class SpatialPlotCanvasView(context: Context) : View(context) {
        private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val areas = uk.co.dbak91.dabboard.ime.view.KeyAreaRenderer(runtime.spatialCalibrator) { invalidate() }
        private val clipPath = android.graphics.Path()
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1).toFloat()
        }
        private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#F1F5F9")
            textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics)
            typeface = Typeface.DEFAULT_BOLD
        }
        private val labelHalo = Paint(labelPaint).apply {
            color = Color.parseColor("#0B1120")
            style = Paint.Style.STROKE
            strokeWidth = dp(3).toFloat()
            strokeJoin = Paint.Join.ROUND
        }
        private val scatterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(145, 56, 189, 248)
        }
        private val ellipseFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(55, 245, 158, 11)
        }
        private val ellipseStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
            color = Color.parseColor("#F59E0B")
        }
        private var geom = KeyboardLayoutGeometry.buildStandardUkQwerty(
            totalWidthPx = resources.displayMetrics.widthPixels - dp(28).toFloat(),
            keyboardBodyHeightPx = dp(220).toFloat(),
            posture = posture
        )
        private var selectedChar: Char? = null

        fun setPosture(p: PostureProfile) {
            geom = KeyboardLayoutGeometry.buildStandardUkQwerty(geom.totalWidthPx, geom.totalHeightPx, p)
            selectedChar = null
            invalidate()
        }
        private val ovalRect = RectF()

        init {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(228)
            )
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w > 0 && h > 0) {
                geom = KeyboardLayoutGeometry.buildStandardUkQwerty(
                    totalWidthPx = w.toFloat(),
                    keyboardBodyHeightPx = h.toFloat(),
                    posture = posture
                )
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            boxPaint.color = Color.parseColor("#0F172A")
            canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), dp(12).toFloat(), dp(12).toFloat(), boxPaint)

            val posteriors = runtime.spatialCalibrator.getPosteriorsForGeometry(geom)
            canvas.save()
            clipPath.reset()
            clipPath.addRoundRect(0f, 0f, width.toFloat(), height.toFloat(), dp(12).toFloat(), dp(12).toFloat(), android.graphics.Path.Direction.CW)
            canvas.clipPath(clipPath)
            areas.draw(canvas, geom, selectedChar)
            canvas.restore()
            for (k in geom.keys) {
                val left = k.cx - k.width * 0.5f
                val top = k.cy - k.height * 0.5f
                if (k.row == 3) {
                    val right = k.cx + k.width * 0.5f
                    val bot = k.cy + k.height * 0.5f
                    boxPaint.color = if (selectedChar == k.char) Color.parseColor("#334155") else Color.parseColor("#1E293B")
                    borderPaint.color = if (selectedChar == k.char) Color.parseColor("#38BDF8") else Color.parseColor("#334155")
                    canvas.drawRoundRect(left, top, right, bot, dp(6).toFloat(), dp(6).toFloat(), boxPaint)
                    canvas.drawRoundRect(left, top, right, bot, dp(6).toFloat(), dp(6).toFloat(), borderPaint)
                }
            }

            // Recent tap positions mapped into current plot geometry
            for ((target, dots) in runtime.spatialCalibrator.scatterFor(geom.posture)) {
                val ks = geom.keyFor(target) ?: continue
                for ((u, v) in dots) {
                    val (px, py) = geom.fromNormalizedOffset(u, v, ks)
                    canvas.drawCircle(px, py, dp(2).toFloat(), scatterPaint)
                }
            }

            canvas.save()
            canvas.clipRect(0f, 0f, width.toFloat(), height.toFloat())
            // 1-sigma rotated Gaussian ellipses + mean-shift vectors
            for (k in geom.keys) {
                val post = posteriors[k.char] ?: continue
                if (post.rawObservationCount == 0) continue
                val (mx, my) = geom.fromNormalizedOffset(post.muU, post.muV, k)
                val rx = post.majorSigma.toFloat()
                val ry = post.minorSigma.toFloat()
                canvas.drawLine(k.cx, k.cy, mx, my, ellipseStroke)
                ovalRect.set(-rx, -ry, rx, ry)
                val path = android.graphics.Path().apply { addOval(ovalRect, android.graphics.Path.Direction.CW) }
                val m = android.graphics.Matrix().apply {
                    setRotate(Math.toDegrees(post.tiltAngleRad).toFloat())
                    postScale(geom.keyPitchW, geom.keyPitchH)
                    postTranslate(mx, my)
                }
                path.transform(m)
                canvas.drawPath(path, ellipseFill)
                canvas.drawPath(path, ellipseStroke)
                canvas.drawCircle(mx, my, dp(3).toFloat(), scatterPaint)
            }
            for (k in geom.keys) {
                val label = when (k.char) { '-' -> "—"; '\'' -> "’"; else -> k.label.uppercase() }
                val lx = k.cx - labelPaint.measureText(label) / 2
                val ly = k.cy - k.height * 0.5f + dp(13)
                canvas.drawText(label, lx, ly, labelHalo)
                canvas.drawText(label, lx, ly, labelPaint)
            }
            canvas.restore()
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_UP) select(areas.keyAt(geom, event.x, event.y) ?: geom.findGeometricNearestKey(event.x, event.y))
            return true
        }

        fun selectNext() {
            val i = geom.keys.indexOfFirst { it.char == selectedChar }
            select(geom.keys[(i + 1) % geom.keys.size])
        }

        private fun select(k: uk.co.dbak91.dabboard.engine.model.KeySpec) {
            run {
                selectedChar = k.char
                val post = runtime.spatialCalibrator.getPosteriorsForGeometry(geom)[k.char]
                if (post != null) {
                    selectedKey = k.char
                    val dx = (post.muU * 100).toInt()
                    val dy = (post.muV * 100).toInt()
                    val spread = when {
                        post.majorSigma < 0.28 -> "tight"
                        post.majorSigma < 0.4 -> "normal"
                        else -> "wide"
                    }
                    selectedKeyInfoTv.text = if (post.rawObservationCount == 0) {
                        "Key ${k.label.uppercase()}: no taps learned yet."
                    } else {
                        "Key ${k.label.uppercase()}: ${post.rawObservationCount} taps. You land ${kotlin.math.abs(dx)}% of a key " +
                            "${if (dx >= 0) "right" else "left"} and ${kotlin.math.abs(dy)}% ${if (dy >= 0) "down" else "up"}, with a $spread spread." +
                            runtime.spatialCalibrator.stretchesOf(k.char, geom.posture).takeIf { it.isNotEmpty() }
                                ?.joinToString(", ", prefix = " Its area stretches towards ", postfix = ".") { it.uppercase() }.orEmpty()
                    }
                    resetKeyBtn.visibility = if (post.rawObservationCount > 0) View.VISIBLE else View.GONE                }
                invalidate()
            }
        }
    }

    private fun sectionTitle(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16); bottomMargin = dp(6) }
        }
    }

    private fun mutedLabel(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }
    }

    private fun makeButton(label: String, bgHex: String, fgHex: String): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            minHeight = dp(48)
            minimumHeight = dp(48)
            stateListAnimator = null
            setTextColor(Color.parseColor(fgHex))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(Color.parseColor(bgHex))
            }
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
    }

    private fun cardDrawable(bgHex: String): GradientDrawable {
        return GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(Color.parseColor(bgHex))
            setStroke(dp(1), Color.parseColor("#334155"))
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}

private const val EXPORT_REQUEST = 41
private const val IMPORT_WORDS_REQUEST = 43
