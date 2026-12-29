package uk.co.dbak91.dabboard.storage

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import uk.co.dbak91.dabboard.engine.learning.CorrectionStateMachine
import uk.co.dbak91.dabboard.engine.learning.PersonalLanguageProfile
import uk.co.dbak91.dabboard.engine.lexicon.BritishLexicon
import uk.co.dbak91.dabboard.engine.model.Aggressiveness
import uk.co.dbak91.dabboard.engine.model.HandMode
import uk.co.dbak91.dabboard.engine.nlp.BackoffTrigramModel
import uk.co.dbak91.dabboard.engine.nlp.HybridTypingDecoder
import uk.co.dbak91.dabboard.engine.nlp.QuantizedGruLanguageModel
import uk.co.dbak91.dabboard.engine.spatial.PersonalSpatialCalibrator
import uk.co.dbak91.dabboard.engine.training.TrainingEngine

/** Bottom-row arrangement. Letter keys stay put in every option. */
enum class SpaceBarLayout(
    val label: String,
    val edge: Float,
    val punct: Float
) {
    LONG("Long", 1.5f, 1.0f),
    EXTRA_LONG("Extra long", 1.25f, 0.8f),
    SHORT("Short, with - and ' keys", 1.5f, 0.8f);

    val hasPunctuationKeys get() = this == SHORT
}

data class BoardSize(
    val height: Int = 100,
    val width: Int = 100,
    val key: Int = 100,
    val label: Int = 100,
    val bottomGap: Int = 0,
    val position: Int = 50,
    val spaceBar: SpaceBarLayout = SpaceBarLayout.LONG
) {
    /** Label size and the bottom-row layout leave the letter keys alone. */
    fun movesKeys(other: BoardSize) =
        copy(label = 0, spaceBar = SpaceBarLayout.LONG) != other.copy(label = 0, spaceBar = SpaceBarLayout.LONG)

    companion object {
        fun of(s: UserKeyboardSettings) = BoardSize(
            s.heightScalePercent, s.widthScalePercent, s.keySizePercent,
            s.labelSizePercent, s.bottomGapDp, s.boardPositionPercent, s.spaceBar
        )

        val HEIGHT = 70..160
        val WIDTH = 60..100
        val KEY = 70..108
        val LABEL = 70..140
        val BOTTOM = 0..80
        val POSITION = 0..100
    }
}

/** Only changes what is drawn; holding a key always offers its extra characters. */
enum class HoldSymbolStyle(val label: String) {
    SUBTLE("Subtle"),
    BRIGHT("Bright"),
    HIDDEN("Hidden")
}

data class UserKeyboardSettings(
    var darkTheme: Boolean = true,
    var heightScalePercent: Int = 100,
    var widthScalePercent: Int = 100,
    var keySizePercent: Int = 100,
    var labelSizePercent: Int = 100,
    var bottomGapDp: Int = 0,
    var boardPositionPercent: Int = 50,
    var handMode: HandMode = HandMode.TWO_THUMB,
    var hapticFeedback: Boolean = true,
    var showSpatialOverlayOnKeys: Boolean = false,
    var aggressiveness: Aggressiveness = Aggressiveness.BALANCED,
    var incognitoMode: Boolean = false,
    var pauseLearning: Boolean = false,
    var onboardingDismissed: Boolean = false,
    var highContrast: Boolean = false,
    var largeLabels: Boolean = false,
    var debounceTaps: Boolean = false,
    var slowLongPress: Boolean = false,
    var keyRepeat: Boolean = true,
    var typeOnPress: Boolean = false,
    var directSpatialKeys: Boolean = true,
    var showTrainingFeedback: Boolean = false,
    var holdSymbols: HoldSymbolStyle = HoldSymbolStyle.SUBTLE,
    var spaceBar: SpaceBarLayout = SpaceBarLayout.LONG
)

/**
 * Central On-Device SQLite Persistence & Singleton Runtime Coordinator.
 *
 * All spatial touch posteriors, personal vocabulary, rejected-correction rules, training progress,
 * and keyboard preferences are stored locally in `/data/data/uk.co.dbak91.dabboard/databases/dabboard_personal.db`
 * with zero network access and full JSON export/reset transparency.
 */
class DabBoardRuntime private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val dbHelper = PersonalDatabaseHelper(appContext)
    private val prefs = appContext.getSharedPreferences("dabboard_prefs", Context.MODE_PRIVATE)

    val settings: UserKeyboardSettings = loadSettings()
    val lexicon: BritishLexicon
    val trigramModel: BackoffTrigramModel
    val neuralModel: QuantizedGruLanguageModel
    val spatialCalibrator = PersonalSpatialCalibrator()
    val personalProfile = PersonalLanguageProfile()
    val correctionStateMachine: CorrectionStateMachine
    val decoder: HybridTypingDecoder
    val trainingEngine: TrainingEngine

    private val persistQueued = java.util.concurrent.atomic.AtomicBoolean(false)
    private val persistExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "dabboard-persist").apply { isDaemon = true }
    }

    // Ephemeral RAM-only clipboard ring buffer (never persisted to disk, paused in incognito)
    private val clipboardHistory = ArrayDeque<String>(12)

    init {
        val assets = appContext.assets
        lexicon = assets.open("nlp/en_gb_lexicon.tsv").use { BritishLexicon.loadFromStream(it) }
        trigramModel = assets.open("nlp/en_gb_trigram.dblm").use { BackoffTrigramModel.loadFromStream(it) }
        neuralModel = assets.open("nlp/en_gb_gru_int8.dbnn").use { QuantizedGruLanguageModel.loadFromStream(it) }
        val prompts = assets.open("nlp/en_gb_training_prompts.tsv").use { TrainingEngine.loadPromptsFromStream(it) }

        correctionStateMachine = CorrectionStateMachine(personalProfile, spatialCalibrator, lexicon)
        decoder = HybridTypingDecoder(
            lexicon = lexicon,
            spatialCalibrator = spatialCalibrator,
            personalProfile = personalProfile,
            correctionStateMachine = correctionStateMachine,
            trigramModel = trigramModel,
            neuralModel = neuralModel
        )
        trainingEngine = TrainingEngine(prompts, spatialCalibrator, lexicon)

        loadPersistedLearningState()
        syncSettingsIntoEngine()
    }

    fun boardSize() = BoardSize.of(settings)

    @Synchronized
    fun applyBoardSize(size: BoardSize, resetTraining: Boolean) {
        settings.heightScalePercent = size.height
        settings.widthScalePercent = size.width
        settings.keySizePercent = size.key
        settings.labelSizePercent = size.label
        settings.bottomGapDp = size.bottomGap
        settings.boardPositionPercent = size.position
        settings.spaceBar = size.spaceBar
        saveSettings()
        if (resetTraining) resetSweetSpots()
    }

    @Synchronized
    fun resetSweetSpots() {
        resetCount++
        correctionStateMachine.resetAll()
        spatialCalibrator.resetAll()
        trainingEngine.importProgressLines(emptyList())
        persistLearningState()
    }

    @Synchronized
    fun syncSettingsIntoEngine() {
        if (settings.incognitoMode || settings.pauseLearning) correctionStateMachine.discardPending()
        personalProfile.incognitoMode = settings.incognitoMode
        personalProfile.learningPaused = settings.pauseLearning
        decoder.aggressiveness = settings.aggressiveness
    }

    @Synchronized
    fun saveSettings() {
        prefs.edit()
            .putBoolean("dark_theme", settings.darkTheme)
            .putInt("height_scale", settings.heightScalePercent)
            .putInt("width_scale", settings.widthScalePercent)
            .putInt("key_size", settings.keySizePercent)
            .putInt("label_size", settings.labelSizePercent)
            .putInt("bottom_gap", settings.bottomGapDp)
            .putInt("board_position", settings.boardPositionPercent)
            .putString("hand_mode", settings.handMode.name)
            .putBoolean("haptic", settings.hapticFeedback)
            .putBoolean("spatial_overlay", settings.showSpatialOverlayOnKeys)
            .putString("aggressiveness", settings.aggressiveness.name)
            .putBoolean("incognito", settings.incognitoMode)
            .putBoolean("pause_learning", settings.pauseLearning)
            .putBoolean("onboarding_dismissed", settings.onboardingDismissed)
            .putBoolean("high_contrast", settings.highContrast)
            .putBoolean("large_labels", settings.largeLabels)
            .putBoolean("debounce", settings.debounceTaps)
            .putBoolean("slow_long_press", settings.slowLongPress)
            .putBoolean("key_repeat", settings.keyRepeat)
            .putBoolean("type_on_press", settings.typeOnPress)
            .putBoolean("direct_spatial", settings.directSpatialKeys)
            .putBoolean("training_feedback", settings.showTrainingFeedback)
            .putString("hold_symbols", settings.holdSymbols.name)
            .putString("space_bar", settings.spaceBar.name)
            .apply()
        syncSettingsIntoEngine()
    }

    private fun loadSettings(): UserKeyboardSettings {
        val hand = runCatching {
            HandMode.valueOf(prefs.getString("hand_mode", HandMode.TWO_THUMB.name)!!)
        }.getOrDefault(HandMode.TWO_THUMB)
        val aggr = runCatching {
            Aggressiveness.valueOf(prefs.getString("aggressiveness", Aggressiveness.BALANCED.name)!!)
        }.getOrDefault(Aggressiveness.BALANCED)

        return UserKeyboardSettings(
            darkTheme = prefs.getBoolean("dark_theme", true),
            heightScalePercent = prefs.getInt("height_scale", 100).coerceIn(BoardSize.HEIGHT),
            widthScalePercent = prefs.getInt("width_scale", 100).coerceIn(BoardSize.WIDTH),
            keySizePercent = prefs.getInt("key_size", 100).coerceIn(BoardSize.KEY),
            labelSizePercent = prefs.getInt("label_size", 100).coerceIn(BoardSize.LABEL),
            bottomGapDp = prefs.getInt("bottom_gap", 0).coerceIn(BoardSize.BOTTOM),
            boardPositionPercent = prefs.getInt("board_position", 50).coerceIn(BoardSize.POSITION),
            handMode = hand,
            hapticFeedback = prefs.getBoolean("haptic", true),
            showSpatialOverlayOnKeys = prefs.getBoolean("spatial_overlay", false),
            aggressiveness = aggr,
            incognitoMode = prefs.getBoolean("incognito", false),
            pauseLearning = prefs.getBoolean("pause_learning", false),
            onboardingDismissed = prefs.getBoolean("onboarding_dismissed", false),
            highContrast = prefs.getBoolean("high_contrast", false),
            largeLabels = prefs.getBoolean("large_labels", false),
            debounceTaps = prefs.getBoolean("debounce", false),
            slowLongPress = prefs.getBoolean("slow_long_press", false),
            keyRepeat = prefs.getBoolean("key_repeat", true),
            typeOnPress = prefs.getBoolean("type_on_press", false),
            directSpatialKeys = prefs.getBoolean("direct_spatial", true),
            showTrainingFeedback = prefs.getBoolean("training_feedback", false),
            holdSymbols = runCatching {
                HoldSymbolStyle.valueOf(prefs.getString("hold_symbols", HoldSymbolStyle.SUBTLE.name)!!)
            }.getOrDefault(HoldSymbolStyle.SUBTLE),
            spaceBar = runCatching {
                SpaceBarLayout.valueOf(prefs.getString("space_bar", SpaceBarLayout.LONG.name)!!)
            }.getOrDefault(SpaceBarLayout.LONG)
        )
    }

    private val dbLock = Any()

    fun persistLearningState() = synchronized(dbLock) {
        // Incognito and paused learning are enforced when observations are recorded.
        val domains = listOf(
            "spatial" to spatialCalibrator.exportStateLines(),
            "language" to personalProfile.exportStateLines(),
            "training" to trainingEngine.exportProgressLines(),
            "evidence" to correctionStateMachine.exportStats()
        )
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            for ((domain, lines) in domains) saveDomainLines(db, domain, lines)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun loadPersistedLearningState() {
        val db = dbHelper.readableDatabase
        val spatialLines = readDomainLines(db, "spatial")
        if (spatialLines.isNotEmpty()) {
            runCatching { spatialCalibrator.importStateLines(spatialLines) }.onFailure { spatialCalibrator.resetAll() }
        }
        correctionStateMachine.importStats(readDomainLines(db, "evidence"))

        val langLines = readDomainLines(db, "language")
        if (langLines.isNotEmpty()) personalProfile.importStateLines(langLines)

        val trainLines = readDomainLines(db, "training")
        if (trainLines.isNotEmpty()) trainingEngine.importProgressLines(trainLines)
    }

    fun persistLearningStateAsync() {
        if (!persistQueued.compareAndSet(false, true)) return
        persistExecutor.execute {
            persistQueued.set(false)
            runCatching { persistLearningState() }
        }
    }

    @Volatile private var resetCount = 0
    @Volatile var onSessionLearned: (() -> Unit)? = null

    /** Applies a finished typing session in the background, then saves it. */
    fun finishSessionAsync(words: Runnable, controls: List<() -> Unit>, save: Boolean) {
        val epoch = resetCount
        persistExecutor.execute {
            runCatching {
                words.run()
                for (step in controls) {
                    if (epoch != resetCount) break
                    step()
                }
            }
            if (save && epoch == resetCount) runCatching { persistLearningState() }
            onSessionLearned?.invoke()
        }
    }

    @Synchronized
    fun resetAllPersonalData() {
        resetCount++
        correctionStateMachine.resetAll()
        spatialCalibrator.resetAll()
        java.io.File(appContext.filesDir, "dabboard_personal_export.json").delete()
        personalProfile.resetAll()
        trainingEngine.importProgressLines(emptyList())
        clipboardHistory.clear()
        synchronized(dbLock) { dbHelper.writableDatabase.delete("learning_blobs", null, null) }
    }

    @Synchronized
    fun exportAllPersonalDataAsJson(): String {
        val root = JSONObject()
        root.put("app", "SweetKey Trainer")
        root.put("schemaVersion", 1)
        root.put("exportedAtEpochMs", System.currentTimeMillis())
        root.put("totalConfirmedTouches", spatialCalibrator.totalConfirmedObservations)
        root.put("calibrationSessionsCompleted", spatialCalibrator.calibrationSessionsCompleted)

        root.put("spatialState", JSONArray(spatialCalibrator.exportStateLines()))
        root.put("personalLanguageState", JSONArray(personalProfile.exportStateLines()))
        root.put("trainingProgressState", JSONArray(trainingEngine.exportProgressLines()))
        return root.toString(2)
    }

    @Synchronized
    fun recordClipboardItem(text: String) {
        if (settings.incognitoMode) return
        val clean = text.trim()
        if (clean.isEmpty() || clean.length > 500) return
        clipboardHistory.remove(clean)
        if (clipboardHistory.size >= 10) clipboardHistory.removeLast()
        clipboardHistory.addFirst(clean)
    }

    @Synchronized
    fun getClipboardItems(): List<String> = clipboardHistory.toList()

    @Synchronized
    fun clearClipboard() {
        clipboardHistory.clear()
    }

    private fun saveDomainLines(db: SQLiteDatabase, domain: String, lines: List<String>) {
        db.delete("learning_blobs", "domain = ?", arrayOf(domain))
        val cv = ContentValues().apply {
            put("domain", domain)
            put("payload", lines.joinToString("\n"))
            put("updated_ms", System.currentTimeMillis())
        }
        db.insert("learning_blobs", null, cv)
    }

    private fun readDomainLines(db: SQLiteDatabase, domain: String): List<String> {
        db.query(
            "learning_blobs",
            arrayOf("payload"),
            "domain = ?",
            arrayOf(domain),
            null,
            null,
            null
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                val payload = cursor.getString(0) ?: return emptyList()
                return payload.lines().filter { it.isNotBlank() }
            }
        }
        return emptyList()
    }

    private class PersonalDatabaseHelper(context: Context) :
        SQLiteOpenHelper(context, "dabboard_personal.db", null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS learning_blobs (
                    domain TEXT PRIMARY KEY,
                    payload TEXT NOT NULL,
                    updated_ms INTEGER NOT NULL
                )
                """.trimIndent()
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            onCreate(db)
        }
    }

    companion object {
        @Volatile
        private var instance: DabBoardRuntime? = null

        fun get(context: Context): DabBoardRuntime {
            return instance ?: synchronized(this) {
                instance ?: DabBoardRuntime(context).also { instance = it }
            }
        }
    }
}
