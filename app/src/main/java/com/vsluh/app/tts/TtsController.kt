package com.vsluh.app.tts

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import androidx.core.content.FileProvider
import com.vsluh.app.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

enum class TtsStatus {
    INITIALIZING,
    READY,
    NO_ENGINE,
    MISSING_LANGUAGE_DATA,
    ERROR,
}

enum class PlaybackState {
    IDLE,
    COUNTDOWN,
    SPEAKING,
    PAUSED_BETWEEN_LINES,
    WAITING_MANUAL_STEP,
    PAUSED,
}

data class ExportResult(
    val uri: Uri,
    val displayName: String,
    val displayPath: String,
)

data class TtsUiState(
    val status: TtsStatus = TtsStatus.INITIALIZING,
    val statusMessage: String = "Инициализация синтеза речи...",
    val engines: List<TtsEngineOption> = emptyList(),
    val activeEnginePackage: String = "",
    val voices: List<TtsVoiceOption> = emptyList(),
    val activeVoiceName: String = "",
    val activeLocaleTag: String = "ru-RU",
    val playbackState: PlaybackState = PlaybackState.IDLE,
    val countdownRemaining: Int = 0,
    val currentLineIndex: Int = 0,
    val activeWordRange: IntRange? = null,
    val wordHighlightingObserved: Boolean = false,
    val pauseProgress: Float = 0f,
    val pauseHint: String = "",
    val isExporting: Boolean = false,
    val exportProgress: Float = 0f,
    val exportStatusText: String = "",
)

class TtsController(private val appContext: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(TtsUiState())
    val state: StateFlow<TtsUiState> = _state.asStateFlow()

    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var audioFocusRequest: AudioFocusRequest? = null

    @Volatile
    private var tts: TextToSpeech? = null
    private var currentSettings: AppSettings = AppSettings()
    private var userPronunciationRules: List<PronunciationRule> = emptyList()
    private var currentLineMoods: Map<Int, LineMood> = emptyMap()

    private var playbackJob: Job? = null
    private val sessionCounter = AtomicLong(0L)
    private val exportCounter = AtomicLong(0L)

    @Volatile
    private var activeUtteranceDeferred: CompletableDeferred<Boolean>? = null

    @Volatile
    private var activeUtteranceId: String? = null

    @Volatile
    private var activeClause: ProsodyClause? = null

    private val exportDeferreds = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    fun initialize(settings: AppSettings, rules: List<PronunciationRule>) {
        currentSettings = settings
        userPronunciationRules = rules
        recreateEngine(settings.ttsEnginePackage)
    }

    fun updatePronunciationRules(rules: List<PronunciationRule>) {
        userPronunciationRules = rules
    }

    fun updateLineMoods(moods: Map<Int, LineMood>) {
        currentLineMoods = moods
    }

    fun updateSettings(settings: AppSettings) {
        val prevEngine = currentSettings.ttsEnginePackage
        val prevVoice = currentSettings.ttsVoiceName
        val prevLocale = currentSettings.ttsLocaleTag
        currentSettings = settings

        if (prevEngine != settings.ttsEnginePackage) {
            stop()
            recreateEngine(settings.ttsEnginePackage)
            return
        }

        val engine = tts ?: return
        if (_state.value.status == TtsStatus.READY || _state.value.status == TtsStatus.MISSING_LANGUAGE_DATA) {
            applyBaseSpeechParams(engine, settings)
            if (prevVoice != settings.ttsVoiceName || prevLocale != settings.ttsLocaleTag) {
                applyVoiceAndLocale(engine, settings)
            }
        }
    }

    fun refreshEngine() {
        stop()
        recreateEngine(currentSettings.ttsEnginePackage)
    }

    private fun recreateEngine(requestedPackage: String) {
        releaseTtsInstance()
        _state.update {
            it.copy(
                status = TtsStatus.INITIALIZING,
                statusMessage = "Подключение к системному TTS-движку...",
            )
        }

        val listener = TextToSpeech.OnInitListener { status ->
            scope.launch {
                onTtsInitialized(status, requestedPackage)
            }
        }

        tts = try {
            if (requestedPackage.isNotBlank()) {
                TextToSpeech(appContext, listener, requestedPackage)
            } else {
                TextToSpeech(appContext, listener)
            }
        } catch (t: Throwable) {
            _state.update {
                it.copy(
                    status = TtsStatus.NO_ENGINE,
                    statusMessage = "Не найден установленный TTS-движок (${t.message ?: "ошибка запуска"}).",
                )
            }
            null
        }
    }

    private fun onTtsInitialized(initStatus: Int, requestedPackage: String) {
        val engine = tts ?: return
        val engines = runCatching {
            engine.engines.map { TtsEngineOption(packageName = it.name, label = it.label.ifBlank { it.name }) }
                .sortedBy { it.label.lowercase() }
        }.getOrDefault(emptyList())

        if (initStatus != TextToSpeech.SUCCESS) {
            if (requestedPackage.isNotBlank() && engines.isNotEmpty()) {
                recreateEngine("")
                return
            }
            _state.update {
                it.copy(
                    status = if (engines.isEmpty()) TtsStatus.NO_ENGINE else TtsStatus.ERROR,
                    statusMessage = if (engines.isEmpty()) {
                        "В системе не установлен ни один голосовой движок (TTS). Установите RHVoice или Speech Services by Google."
                    } else {
                        "Не удалось запустить выбранный TTS-движок. Попробуйте выбрать другой в настройках."
                    },
                    engines = engines,
                )
            }
            return
        }

        val resolvedPackage = requestedPackage.ifBlank { runCatching { engine.defaultEngine }.getOrNull().orEmpty() }

        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}

            override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) {
                if (utteranceId != null && utteranceId == activeUtteranceId) {
                    val clause = activeClause
                    if (clause != null && clause.spokenToDisplay.isNotEmpty()) {
                        val map = clause.spokenToDisplay
                        val safeStart = start.coerceIn(0, map.lastIndex)
                        val safeEnd = end.coerceIn(safeStart, map.lastIndex)
                        val dispStart = clause.displayStart + map[safeStart]
                        val dispEnd = (clause.displayStart + map[safeEnd]).coerceAtLeast(dispStart + 1)
                        _state.update {
                            it.copy(
                                activeWordRange = dispStart until dispEnd,
                                wordHighlightingObserved = true,
                            )
                        }
                    } else {
                        val safeStart = start.coerceAtLeast(0)
                        val safeEnd = end.coerceAtLeast(safeStart)
                        _state.update {
                            it.copy(
                                activeWordRange = safeStart until safeEnd,
                                wordHighlightingObserved = true,
                            )
                        }
                    }
                }
            }

            override fun onDone(utteranceId: String?) {
                if (utteranceId == null) return
                if (utteranceId.startsWith("export_")) {
                    exportDeferreds.remove(utteranceId)?.complete(true)
                    return
                }
                if (utteranceId == activeUtteranceId) {
                    _state.update { it.copy(activeWordRange = null) }
                    activeUtteranceDeferred?.complete(true)
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                onError(utteranceId, TextToSpeech.ERROR)
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                if (utteranceId == null) return
                if (utteranceId.startsWith("export_")) {
                    exportDeferreds.remove(utteranceId)?.complete(false)
                    return
                }
                if (utteranceId == activeUtteranceId) {
                    _state.update { it.copy(activeWordRange = null) }
                    activeUtteranceDeferred?.complete(false)
                }
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                if (utteranceId != null && utteranceId == activeUtteranceId) {
                    _state.update { it.copy(activeWordRange = null) }
                    activeUtteranceDeferred?.complete(false)
                }
            }
        })

        val voices = collectVoices(engine)
        _state.update {
            it.copy(
                engines = engines,
                activeEnginePackage = resolvedPackage,
                voices = voices,
            )
        }

        applyBaseSpeechParams(engine, currentSettings)
        applyVoiceAndLocale(engine, currentSettings)
    }

    private fun collectVoices(engine: TextToSpeech): List<TtsVoiceOption> {
        val rawVoices: Set<Voice> = runCatching { engine.voices }.getOrNull().orEmpty()
        return rawVoices
            .filter { v ->
                val features = runCatching { v.features }.getOrNull().orEmpty()
                !features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
            }
            .map { v ->
                val locale = v.locale ?: Locale.getDefault()
                val tag = locale.toLanguageTag()
                val langName = locale.getDisplayLanguage(Locale("ru"))
                    .replaceFirstChar { it.titlecase(Locale("ru")) }
                val country = locale.getDisplayCountry(Locale("ru"))
                val langDisplay = if (country.isNotBlank()) "$langName ($country)" else langName
                val (friendly, detail) = describeVoice(v.name, langDisplay, v.isNetworkConnectionRequired)
                TtsVoiceOption(
                    name = v.name,
                    localeTag = tag,
                    languageDisplay = langDisplay,
                    friendlyName = friendly,
                    detailLabel = detail,
                    isNetworkRequired = v.isNetworkConnectionRequired,
                    quality = v.quality,
                )
            }
            .sortedWith(
                compareByDescending<TtsVoiceOption> { it.localeTag.startsWith("ru", ignoreCase = true) }
                    .thenBy { it.isNetworkRequired }
                    .thenByDescending { it.quality }
                    .thenBy { it.languageDisplay }
                    .thenBy { it.friendlyName }
            )
    }

    /**
     * Maps cryptic Android TTS voice identifiers (Google, RHVoice, Vocalizer, Sherpa/Piper/Silero)
     * into clear Russian names and character descriptions.
     */
    private fun describeVoice(rawName: String, langDisplay: String, isNetwork: Boolean): Pair<String, String> {
        val low = rawName.lowercase(Locale.ROOT)

        // Google TTS Russian voices
        val googleMap = mapOf(
            "ru-ru-x-dfc" to ("Анна (Google)" to "Женский · мягкий тембр"),
            "ru-ru-x-rue" to ("Елена (Google)" to "Женский · чёткая дикция"),
            "ru-ru-x-ruf" to ("Дмитрий (Google)" to "Мужской · глубокий тембр"),
            "ru-ru-x-rud" to ("Алексей (Google)" to "Мужской · ровный тембр"),
            "ru-ru-x-ruc" to ("Мария (Google)" to "Женский · выразительный"),
        )
        googleMap.entries.firstOrNull { low.contains(it.key) }?.let { (_, pair) ->
            return pair.first to pair.second
        }

        // Popular RHVoice Russian voices
        val rhvoiceMap = listOf(
            "aleksandr-hq" to ("Александр HQ (RHVoice)" to "Мужской · бархатный, высокий класс"),
            "aleksandr" to ("Александр (RHVoice)" to "Мужской · классический диктор"),
            "anna" to ("Анна (RHVoice)" to "Женский · тёплый и ровный"),
            "elena" to ("Елена (RHVoice)" to "Женский · ясная дикция"),
            "irina" to ("Ирина (RHVoice)" to "Женский · мягкий спокойный"),
            "artemiy" to ("Артемий (RHVoice)" to "Мужской · живой выразительный"),
            "mikhail" to ("Михаил (RHVoice)" to "Мужской · глубокий баритон"),
            "tatiana" to ("Татьяна (RHVoice)" to "Женский · мелодичный"),
            "victoria" to ("Виктория (RHVoice)" to "Женский · уверенный"),
            "vitaliy" to ("Виталий (RHVoice)" to "Мужской · спокойный"),
            "evgeniy" to ("Евгений (RHVoice)" to "Мужской · чёткий"),
            "yuriy" to ("Юрий (RHVoice)" to "Мужской · глубокий"),
            "pavel" to ("Павел (RHVoice)" to "Мужской · мягкий"),
            "arina" to ("Арина (RHVoice)" to "Женский · светлый"),
            "timofey" to ("Тимофей (RHVoice)" to "Мужской · молодой"),
            "umka" to ("Умка (RHVoice)" to "Детский · сказочный"),
        )
        rhvoiceMap.firstOrNull { (k, _) -> low.contains(k) }?.let { (_, pair) ->
            return pair.first to pair.second
        }

        // Vocalizer & Sherpa/Piper/Silero popular Russian voices
        val popularOther = listOf(
            "milena" to ("Милена" to "Женский · популярный диктор"),
            "katya" to ("Катя" to "Женский · выразительный"),
            "yuri" to ("Юрий" to "Мужской · дикторский"),
            "ruslan" to ("Руслан" to "Мужской · локальный Piper/VITS"),
            "denis" to ("Денис" to "Мужской · локальный Piper/VITS"),
            "dmitri" to ("Дмитрий" to "Мужской · локальный Piper/VITS"),
            "baya" to ("Бая (Silero)" to "Женский · выразительный"),
            "aidar" to ("Айдар (Silero)" to "Мужской · выразительный"),
            "kseniya" to ("Ксения (Silero)" to "Женский · мягкий"),
            "xenia" to ("Ксения (Silero)" to "Женский · чистый"),
        )
        popularOther.firstOrNull { (k, _) -> low.contains(k) }?.let { (_, pair) ->
            return pair.first to pair.second
        }

        val cleaned = rawName
            .removeSuffix("-local")
            .removeSuffix("-network")
            .replace("_", " ")
        val friendly = if (cleaned.length <= 28) cleaned else "$langDisplay · ${cleaned.takeLast(16)}"
        val detail = buildString {
            append(langDisplay)
            if (isNetwork) append(" · требует сеть")
        }
        return friendly to detail
    }

    private fun applyBaseSpeechParams(engine: TextToSpeech, settings: AppSettings) {
        val persona = settings.voicePersona
        runCatching {
            engine.setSpeechRate((settings.speechRate * persona.rateMultiplier).coerceIn(0.45f, 2.0f))
            engine.setPitch((settings.pitch * persona.pitchMultiplier).coerceIn(0.55f, 1.65f))
        }
    }

    private fun applyVoiceAndLocale(engine: TextToSpeech, settings: AppSettings) {
        val rawVoices = runCatching { engine.voices }.getOrNull().orEmpty()
        val desiredLocale = Locale.forLanguageTag(settings.ttsLocaleTag.ifBlank { "ru-RU" })

        var chosenVoice: Voice? = rawVoices.firstOrNull { it.name == settings.ttsVoiceName }

        if (chosenVoice == null) {
            val matching = rawVoices.filter { v ->
                val features = runCatching { v.features }.getOrNull().orEmpty()
                !features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) &&
                    v.locale?.language.equals(desiredLocale.language, ignoreCase = true)
            }
            chosenVoice = matching
                .sortedWith(compareBy<Voice> { it.isNetworkConnectionRequired }.thenByDescending { it.quality })
                .firstOrNull()
        }

        if (chosenVoice != null) {
            val res = runCatching { engine.setVoice(chosenVoice) }.getOrDefault(TextToSpeech.ERROR)
            if (res == TextToSpeech.SUCCESS) {
                val activeTag = chosenVoice.locale?.toLanguageTag() ?: settings.ttsLocaleTag
                _state.update {
                    it.copy(
                        status = TtsStatus.READY,
                        statusMessage = "Готов к офлайн-озвучке",
                        activeVoiceName = chosenVoice.name,
                        activeLocaleTag = activeTag,
                    )
                }
                return
            }
        }

        val langResult = runCatching { engine.setLanguage(desiredLocale) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
        when (langResult) {
            TextToSpeech.LANG_AVAILABLE,
            TextToSpeech.LANG_COUNTRY_AVAILABLE,
            TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE -> {
                _state.update {
                    it.copy(
                        status = TtsStatus.READY,
                        statusMessage = "Готов к озвучке",
                        activeVoiceName = runCatching { engine.voice?.name }.getOrNull().orEmpty(),
                        activeLocaleTag = desiredLocale.toLanguageTag(),
                    )
                }
            }
            TextToSpeech.LANG_MISSING_DATA -> {
                _state.update {
                    it.copy(
                        status = TtsStatus.MISSING_LANGUAGE_DATA,
                        statusMessage = "Для языка «${desiredLocale.getDisplayLanguage(Locale("ru"))}» не скачан офлайн-голос. Установите голосовой пакет в настройках TTS.",
                        activeLocaleTag = desiredLocale.toLanguageTag(),
                    )
                }
            }
            else -> {
                val sysLocale = Locale.getDefault()
                val fallbackRes = runCatching { engine.setLanguage(sysLocale) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
                if (fallbackRes >= TextToSpeech.LANG_AVAILABLE) {
                    _state.update {
                        it.copy(
                            status = TtsStatus.MISSING_LANGUAGE_DATA,
                            statusMessage = "Русский голосовой пакет не найден в этом движке. Сейчас используется ${sysLocale.getDisplayLanguage(Locale("ru"))}.",
                            activeVoiceName = runCatching { engine.voice?.name }.getOrNull().orEmpty(),
                            activeLocaleTag = sysLocale.toLanguageTag(),
                        )
                    }
                } else {
                    _state.update {
                        it.copy(
                            status = TtsStatus.MISSING_LANGUAGE_DATA,
                            statusMessage = "Не найдены установленные языковые пакеты TTS. Откройте настройки TTS и загрузите голос.",
                        )
                    }
                }
            }
        }
    }

    /**
     * Speaks a quick test phrase or word using the active persona, prosody, and pronunciation rules.
     */
    fun speakPreview(text: String, bypassRules: Boolean = false) {
        val engine = tts ?: return
        stop()
        val settingsSnap = currentSettings
        val enginePkg = _state.value.activeEnginePackage
        val toSpeak = if (bypassRules) {
            PronunciationEngine.prepareForTts(text, settingsSnap, emptyList(), enginePkg).spokenText
        } else {
            PronunciationEngine.prepareForTts(text, settingsSnap, userPronunciationRules, enginePkg).spokenText
        }
        applyBaseSpeechParams(engine, settingsSnap)
        val previewId = "preview_${sessionCounter.incrementAndGet()}"
        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }
        engine.speak(toSpeak, TextToSpeech.QUEUE_FLUSH, params, previewId)
    }

    fun startPlayback(
        parsed: ParsedDocument,
        startIndex: Int,
        withCountdown: Boolean = true,
        lineMoods: Map<Int, LineMood> = currentLineMoods,
    ) {
        if (parsed.lines.isEmpty()) return
        val engine = tts ?: return
        val st = _state.value.status
        if (st == TtsStatus.NO_ENGINE || st == TtsStatus.ERROR || st == TtsStatus.INITIALIZING) return

        currentLineMoods = lineMoods
        val clampedStart = startIndex.coerceIn(0, parsed.lines.lastIndex)

        cancelPlaybackInternal(resetIndex = false)
        val sessionId = sessionCounter.incrementAndGet()
        requestAudioFocus()

        playbackJob = scope.launch {
            if (withCountdown && currentSettings.countdownSeconds > 0) {
                for (sec in currentSettings.countdownSeconds downTo 1) {
                    if (sessionCounter.get() != sessionId) return@launch
                    _state.update {
                        it.copy(
                            playbackState = PlaybackState.COUNTDOWN,
                            countdownRemaining = sec,
                            currentLineIndex = clampedStart,
                            activeWordRange = null,
                        )
                    }
                    delay(1000L)
                }
            }
            if (sessionCounter.get() != sessionId) return@launch
            runPlaybackLoop(engine, parsed, clampedStart, sessionId)
        }
    }

    private suspend fun runPlaybackLoop(
        engine: TextToSpeech,
        parsed: ParsedDocument,
        startIndex: Int,
        sessionId: Long,
    ) {
        var idx = startIndex
        while (idx in parsed.lines.indices && sessionCounter.get() == sessionId) {
            val line = parsed.lines[idx]
            val settingsNow = currentSettings
            val mood = currentLineMoods[idx] ?: LineMood.AUTO

            val plan = ProsodyEngine.buildLinePlan(
                line = line,
                settings = settingsNow,
                lineMood = mood,
                userRules = userPronunciationRules,
                activeEnginePackage = _state.value.activeEnginePackage,
            )

            _state.update {
                it.copy(
                    playbackState = PlaybackState.SPEAKING,
                    countdownRemaining = 0,
                    currentLineIndex = idx,
                    activeWordRange = null,
                    pauseProgress = 0f,
                    pauseHint = "",
                )
            }

            // Speak each expressive clause with dynamic prosody and micro-pauses
            for ((clauseIdx, clause) in plan.clauses.withIndex()) {
                if (sessionCounter.get() != sessionId) return
                val completed = speakClauseAwait(engine, clause, sessionId, idx, clauseIdx)
                if (!completed || sessionCounter.get() != sessionId) {
                    return
                }
                if (clause.trailingMicroPauseMs > 0 && clauseIdx < plan.clauses.lastIndex) {
                    delay(clause.trailingMicroPauseMs.toLong())
                }
            }

            val updatedSettings = currentSettings
            val nextIdx = computeNextIndex(parsed, idx, updatedSettings.repeatMode)

            if (updatedSettings.readingMode == ReadingMode.MANUAL_STEP) {
                _state.update {
                    it.copy(
                        playbackState = PlaybackState.WAITING_MANUAL_STEP,
                        activeWordRange = null,
                        pauseHint = if (nextIdx != null) "Повторите строку и нажмите «Дальше»" else "Конец текста",
                    )
                }
                abandonAudioFocus()
                return
            }

            if (nextIdx == null) {
                _state.update {
                    it.copy(
                        playbackState = PlaybackState.IDLE,
                        activeWordRange = null,
                        pauseProgress = 0f,
                        pauseHint = "",
                    )
                }
                abandonAudioFocus()
                return
            }

            val pauseDurationMs = plan.afterLinePauseMs
            if (pauseDurationMs > 0) {
                val hint = when {
                    updatedSettings.readingMode == ReadingMode.LINE_BY_LINE -> "Повторите вслух..."
                    line.isStanzaEnd -> "Пауза между строфами..."
                    else -> ""
                }
                _state.update {
                    it.copy(
                        playbackState = PlaybackState.PAUSED_BETWEEN_LINES,
                        activeWordRange = null,
                        pauseProgress = 0f,
                        pauseHint = hint,
                    )
                }
                val startTime = System.currentTimeMillis()
                while (sessionCounter.get() == sessionId) {
                    val elapsed = System.currentTimeMillis() - startTime
                    if (elapsed >= pauseDurationMs) break
                    _state.update {
                        it.copy(pauseProgress = (elapsed.toFloat() / pauseDurationMs).coerceIn(0f, 1f))
                    }
                    delay(35L)
                }
                if (sessionCounter.get() != sessionId) return
            }

            idx = nextIdx
        }
    }

    private fun computeNextIndex(parsed: ParsedDocument, currentIdx: Int, repeatMode: RepeatMode): Int? {
        return when (repeatMode) {
            RepeatMode.LINE -> currentIdx
            RepeatMode.STANZA -> {
                val range = parsed.stanzaRangeForLine(currentIdx) ?: return null
                if (currentIdx + 1 <= range.last) currentIdx + 1 else range.first
            }
            RepeatMode.ALL -> {
                if (currentIdx + 1 < parsed.lines.size) currentIdx + 1 else 0
            }
            RepeatMode.NONE -> {
                if (currentIdx + 1 < parsed.lines.size) currentIdx + 1 else null
            }
        }
    }

    private suspend fun speakClauseAwait(
        engine: TextToSpeech,
        clause: ProsodyClause,
        sessionId: Long,
        lineIdx: Int,
        clauseIdx: Int,
    ): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        val uttId = "line_${sessionId}_${lineIdx}_$clauseIdx"
        activeClause = clause
        activeUtteranceId = uttId
        activeUtteranceDeferred = deferred

        runCatching {
            engine.setSpeechRate(clause.speechRate)
            engine.setPitch(clause.pitch)
        }

        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, clause.volume)
        }
        val res = runCatching {
            engine.speak(clause.spokenText, TextToSpeech.QUEUE_FLUSH, params, uttId)
        }.getOrDefault(TextToSpeech.ERROR)

        if (res != TextToSpeech.SUCCESS) {
            deferred.complete(false)
            return false
        }

        return try {
            deferred.await()
        } catch (_: CancellationException) {
            false
        }
    }

    fun pause() {
        val current = _state.value.playbackState
        if (current == PlaybackState.IDLE || current == PlaybackState.PAUSED) return
        sessionCounter.incrementAndGet()
        playbackJob?.cancel()
        playbackJob = null
        activeUtteranceId = null
        activeClause = null
        activeUtteranceDeferred?.complete(false)
        activeUtteranceDeferred = null
        runCatching { tts?.stop() }
        abandonAudioFocus()
        _state.update {
            it.copy(
                playbackState = PlaybackState.PAUSED,
                countdownRemaining = 0,
                activeWordRange = null,
                pauseProgress = 0f,
                pauseHint = "",
            )
        }
    }

    fun resume(parsed: ParsedDocument) {
        val lineIdx = _state.value.currentLineIndex.coerceIn(0, (parsed.lines.lastIndex).coerceAtLeast(0))
        startPlayback(parsed, lineIdx, withCountdown = false)
    }

    fun stop(resetIndex: Boolean = false) {
        cancelPlaybackInternal(resetIndex = resetIndex)
        abandonAudioFocus()
        _state.update {
            it.copy(
                playbackState = PlaybackState.IDLE,
                countdownRemaining = 0,
                currentLineIndex = if (resetIndex) 0 else it.currentLineIndex,
                activeWordRange = null,
                pauseProgress = 0f,
                pauseHint = "",
            )
        }
    }

    fun stepNext(parsed: ParsedDocument) {
        if (parsed.lines.isEmpty()) return
        val cur = _state.value.currentLineIndex
        val next = (cur + 1).coerceAtMost(parsed.lines.lastIndex)
        val wasActive = _state.value.playbackState != PlaybackState.IDLE &&
            _state.value.playbackState != PlaybackState.PAUSED
        if (wasActive || _state.value.playbackState == PlaybackState.WAITING_MANUAL_STEP) {
            startPlayback(parsed, next, withCountdown = false)
        } else {
            _state.update { it.copy(currentLineIndex = next, activeWordRange = null) }
        }
    }

    fun stepPrevious(parsed: ParsedDocument) {
        if (parsed.lines.isEmpty()) return
        val cur = _state.value.currentLineIndex
        val prev = (cur - 1).coerceAtLeast(0)
        val wasActive = _state.value.playbackState != PlaybackState.IDLE &&
            _state.value.playbackState != PlaybackState.PAUSED
        if (wasActive || _state.value.playbackState == PlaybackState.WAITING_MANUAL_STEP) {
            startPlayback(parsed, prev, withCountdown = false)
        } else {
            _state.update { it.copy(currentLineIndex = prev, activeWordRange = null) }
        }
    }

    fun repeatCurrentLine(parsed: ParsedDocument) {
        if (parsed.lines.isEmpty()) return
        val cur = _state.value.currentLineIndex.coerceIn(0, parsed.lines.lastIndex)
        startPlayback(parsed, cur, withCountdown = false)
    }

    fun selectLine(parsed: ParsedDocument, lineIndex: Int, autoPlay: Boolean) {
        if (parsed.lines.isEmpty()) return
        val clamped = lineIndex.coerceIn(0, parsed.lines.lastIndex)
        if (autoPlay) {
            startPlayback(parsed, clamped, withCountdown = false)
        } else {
            _state.update { it.copy(currentLineIndex = clamped, activeWordRange = null) }
        }
    }

    fun setCurrentLineIndexQuietly(lineIndex: Int) {
        _state.update { it.copy(currentLineIndex = lineIndex.coerceAtLeast(0), activeWordRange = null) }
    }

    /**
     * Synthesizes the document to a WAV file offline with full expressive prosody,
     * stress corrections, and pauses between phrases, lines, and stanzas.
     */
    suspend fun exportDocumentToWav(
        document: TextDocument,
        parsed: ParsedDocument,
    ): Result<ExportResult> {
        val engine = tts ?: return Result.failure(IllegalStateException("TTS-движок не инициализирован"))
        if (parsed.lines.isEmpty()) {
            return Result.failure(IllegalArgumentException("Текст пуст"))
        }

        stop()
        val settingsSnap = currentSettings
        val rulesSnap = userPronunciationRules
        val enginePkg = _state.value.activeEnginePackage

        _state.update {
            it.copy(
                isExporting = true,
                exportProgress = 0f,
                exportStatusText = "Синтез выразительных фраз в WAV...",
            )
        }

        return withContext(Dispatchers.IO) {
            val tempDir = File(appContext.cacheDir, "tts_synth_${System.currentTimeMillis()}").apply { mkdirs() }
            try {
                val segments = mutableListOf<WavStitcher.Segment>()
                val totalLines = parsed.lines.size
                var clipCounter = 0

                for ((lineIdx, line) in parsed.lines.withIndex()) {
                    _state.update {
                        it.copy(
                            exportProgress = (lineIdx.toFloat() / totalLines).coerceIn(0f, 0.92f),
                            exportStatusText = "Синтез строки ${lineIdx + 1} из $totalLines...",
                        )
                    }
                    val mood = document.lineMoods[lineIdx] ?: LineMood.AUTO
                    val plan = ProsodyEngine.buildLinePlan(
                        line = line,
                        settings = settingsSnap,
                        lineMood = mood,
                        userRules = rulesSnap,
                        activeEnginePackage = enginePkg,
                    )

                    for ((cIdx, clause) in plan.clauses.withIndex()) {
                        val clipFile = File(tempDir, "clip_${clipCounter++}.wav")
                        runCatching {
                            engine.setSpeechRate(clause.speechRate)
                            engine.setPitch(clause.pitch)
                        }
                        val ok = synthesizeClauseToFile(engine, clause.spokenText, clause.volume, clipFile)
                        if (!ok || !clipFile.exists() || clipFile.length() == 0L) {
                            return@withContext Result.failure(
                                IllegalStateException("Движок TTS не смог синтезировать строку ${lineIdx + 1}")
                            )
                        }
                        val pauseAfter = when {
                            cIdx < plan.clauses.lastIndex -> clause.trailingMicroPauseMs
                            lineIdx == parsed.lines.lastIndex -> 0
                            else -> plan.afterLinePauseMs
                        }
                        segments.add(WavStitcher.Segment(clipFile, pauseAfter))
                    }
                }

                _state.update {
                    it.copy(
                        exportProgress = 0.95f,
                        exportStatusText = "Сборка итогового WAV-файла...",
                    )
                }

                val safeTitle = document.title
                    .ifBlank { "vsluh_text" }
                    .replace(Regex("[^\\p{L}\\p{N}_\\- ]"), "")
                    .trim()
                    .replace(Regex("\\s+"), "_")
                    .take(40)
                    .ifBlank { "vsluh_text" }
                val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
                val fileName = "${safeTitle}_$stamp.wav"

                val stitchedFile = File(tempDir, "final_$fileName")
                val stitchedOk = FileOutputStream(stitchedFile).use { fos ->
                    WavStitcher.stitchToStream(segments, fos)
                }

                val sourceWavFile: File = if (stitchedOk) {
                    stitchedFile
                } else {
                    val singleFile = File(tempDir, "single_$fileName")
                    val fullText = parsed.lines.joinToString("\n") {
                        PronunciationEngine.prepareForTts(it.text, settingsSnap, rulesSnap, enginePkg).spokenText
                    }
                    applyBaseSpeechParams(engine, settingsSnap)
                    val singleOk = synthesizeClauseToFile(engine, fullText, 1.0f, singleFile)
                    if (!singleOk || !singleFile.exists()) {
                        return@withContext Result.failure(IllegalStateException("Не удалось собрать аудиофайл WAV"))
                    }
                    singleFile
                }

                val saved = persistWavFile(sourceWavFile, fileName)
                Result.success(saved)
            } catch (t: Throwable) {
                Result.failure(t)
            } finally {
                tempDir.deleteRecursively()
                _state.update {
                    it.copy(
                        isExporting = false,
                        exportProgress = 0f,
                        exportStatusText = "",
                    )
                }
            }
        }
    }

    private suspend fun synthesizeClauseToFile(
        engine: TextToSpeech,
        text: String,
        volume: Float,
        outFile: File,
    ): Boolean {
        val uttId = "export_${exportCounter.incrementAndGet()}"
        val deferred = CompletableDeferred<Boolean>()
        exportDeferreds[uttId] = deferred

        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume.coerceIn(0.4f, 1.0f))
        }
        val res = runCatching {
            engine.synthesizeToFile(text, params, outFile, uttId)
        }.getOrDefault(TextToSpeech.ERROR)

        if (res != TextToSpeech.SUCCESS) {
            exportDeferreds.remove(uttId)
            return false
        }

        return try {
            withTimeout(45_000L) { deferred.await() }
        } catch (_: Throwable) {
            exportDeferreds.remove(uttId)
            false
        }
    }

    private fun persistWavFile(sourceFile: File, fileName: String): ExportResult {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = appContext.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
                put(MediaStore.Audio.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/Vsluh")
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                try {
                    resolver.openOutputStream(uri)?.use { out ->
                        sourceFile.inputStream().use { input -> input.copyTo(out) }
                    }
                    values.clear()
                    values.put(MediaStore.Audio.Media.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    return ExportResult(
                        uri = uri,
                        displayName = fileName,
                        displayPath = "Music/Vsluh/$fileName",
                    )
                } catch (_: Throwable) {
                    runCatching { resolver.delete(uri, null, null) }
                }
            }
        }

        val dir = File(appContext.getExternalFilesDir(Environment.DIRECTORY_MUSIC), "Vsluh").apply { mkdirs() }
        val target = File(dir, fileName)
        sourceFile.copyTo(target, overwrite = true)
        val uri = FileProvider.getUriForFile(appContext, "${appContext.packageName}.fileprovider", target)
        return ExportResult(
            uri = uri,
            displayName = fileName,
            displayPath = target.absolutePath,
        )
    }

    private fun cancelPlaybackInternal(resetIndex: Boolean) {
        sessionCounter.incrementAndGet()
        playbackJob?.cancel()
        playbackJob = null
        activeUtteranceId = null
        activeClause = null
        activeUtteranceDeferred?.complete(false)
        activeUtteranceDeferred = null
        runCatching { tts?.stop() }
        if (resetIndex) {
            _state.update { it.copy(currentLineIndex = 0, activeWordRange = null) }
        }
    }

    private fun requestAudioFocus() {
        val am = audioManager ?: return
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .build()
        audioFocusRequest = req
        runCatching { am.requestAudioFocus(req) }
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        val req = audioFocusRequest ?: return
        runCatching { am.abandonAudioFocusRequest(req) }
        audioFocusRequest = null
    }

    private fun releaseTtsInstance() {
        cancelPlaybackInternal(resetIndex = false)
        abandonAudioFocus()
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
    }

    fun release() {
        releaseTtsInstance()
        scope.cancel()
    }

    companion object {
        fun openSystemTtsSettings(context: Context) {
            val intents = listOf(
                Intent("com.android.settings.TTS_SETTINGS"),
                Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA),
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
                Intent(Settings.ACTION_SETTINGS),
            )
            for (intent in intents) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val ok = runCatching {
                    context.startActivity(intent)
                    true
                }.getOrDefault(false)
                if (ok) return
            }
        }

        fun openInstallTtsData(context: Context) {
            val intent = Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val ok = runCatching {
                context.startActivity(intent)
                true
            }.getOrDefault(false)
            if (!ok) {
                openSystemTtsSettings(context)
            }
        }

        fun openExternalLink(context: Context, primaryUrl: String, fallbackUrl: String) {
            val urls = listOf(primaryUrl, fallbackUrl)
            for (url in urls) {
                if (url.isBlank()) continue
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val ok = runCatching {
                    context.startActivity(intent)
                    true
                }.getOrDefault(false)
                if (ok) return
            }
        }
    }
}
