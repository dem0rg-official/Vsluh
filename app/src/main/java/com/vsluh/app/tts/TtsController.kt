package com.vsluh.app.tts

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import androidx.core.content.FileProvider
import com.vsluh.app.RustCore
import com.vsluh.app.RustMasterSegment
import com.vsluh.app.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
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
    PREPARING_TRACK,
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

data class CachedTrack(
    val cacheKey: String,
    val wavFile: File,
    val durationMs: Int,
    val lineTimings: List<TrackLineTiming>,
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
    val wordHighlightingObserved: Boolean = true,
    val pauseProgress: Float = 0f,
    val pauseHint: String = "",

    // Track player state (for lock screen & in-app seeking)
    val activeDocumentId: String = "",
    val activeDocumentTitle: String = "",
    val activeDocumentAuthor: String = "",
    val positionMs: Int = 0,
    val durationMs: Int = 0,
    val lineTimings: List<TrackLineTiming> = emptyList(),
    val trackPrepareProgress: Float = 0f,
    val trackPrepareText: String = "",

    // WAV Export state
    val isExporting: Boolean = false,
    val exportProgress: Float = 0f,
    val exportStatusText: String = "",
)

class TtsController(
    private val appContext: Context,
    val rustCore: RustCore,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(TtsUiState())
    val state: StateFlow<TtsUiState> = _state.asStateFlow()

    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var audioFocusRequest: AudioFocusRequest? = null

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> pause()
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                runCatching { mediaPlayer?.setVolume(0.25f, 0.25f) }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                runCatching { mediaPlayer?.setVolume(1.0f, 1.0f) }
            }
        }
    }

    @Volatile
    private var tts: TextToSpeech? = null
    @Volatile
    private var mediaPlayer: MediaPlayer? = null

    private var currentSettings: AppSettings = AppSettings()
    private var userPronunciationRules: List<PronunciationRule> = emptyList()

    private var activeDocument: TextDocument? = null
    private var activeParsed: ParsedDocument? = null
    private var activeTrack: CachedTrack? = null

    private var prepareAndPlayJob: Job? = null
    private var tickerJob: Job? = null
    private val sessionCounter = AtomicLong(0L)
    private val synthCounter = AtomicLong(0L)
    private val synthDeferreds = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    private val tracksCacheDir: File
        get() = File(appContext.cacheDir, "tracks").apply { mkdirs() }

    fun initialize(settings: AppSettings, rules: List<PronunciationRule>) {
        currentSettings = settings
        userPronunciationRules = rules
        recreateEngine(settings.ttsEnginePackage)
    }

    fun updatePronunciationRules(rules: List<PronunciationRule>) {
        userPronunciationRules = rules
    }

    fun updateDocumentMetadata(document: TextDocument, parsed: ParsedDocument) {
        if (activeDocument?.id == document.id) {
            activeDocument = document
            activeParsed = parsed
            _state.update {
                it.copy(
                    activeDocumentTitle = document.title.ifBlank { "Без названия" },
                    activeDocumentAuthor = document.author,
                )
            }
        }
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
        val wasIdle = _state.value.playbackState == PlaybackState.IDLE
        if (!wasIdle) return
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

            override fun onDone(utteranceId: String?) {
                if (utteranceId != null) {
                    synthDeferreds.remove(utteranceId)?.complete(true)
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                onError(utteranceId, TextToSpeech.ERROR)
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                if (utteranceId != null) {
                    synthDeferreds.remove(utteranceId)?.complete(false)
                }
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                if (utteranceId != null) {
                    synthDeferreds.remove(utteranceId)?.complete(false)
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

    private fun describeVoice(rawName: String, langDisplay: String, isNetwork: Boolean): Pair<String, String> {
        val low = rawName.lowercase(Locale.ROOT)

        val googleMap = mapOf(
            "ru-ru-x-dfc" to ("Анна (Google)" to "Женский · мягкий тембр"),
            "ru-ru-x-rue" to ("Елена (Google)" to "Женский · чёткая дикция"),
            "ru-ru-x-ruf" to ("Дмитрий (Google)" to "Мужской · глубокий тембр"),
            "ru-ru-x-rud" to ("Алексей (Google)" to "Мужской · ровный тембр"),
            "ru-ru-x-ruc" to ("Мария (Google)" to "Женский · выразительный"),
        )
        googleMap.entries.firstOrNull { low.contains(it.key) }?.let { (_, pair) -> return pair }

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
        rhvoiceMap.firstOrNull { (k, _) -> low.contains(k) }?.let { (_, pair) -> return pair }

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
        popularOther.firstOrNull { (k, _) -> low.contains(k) }?.let { (_, pair) -> return pair }

        val cleaned = rawName.removeSuffix("-local").removeSuffix("-network").replace("_", " ")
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

    fun speakPreview(text: String, bypassRules: Boolean = false) {
        val engine = tts ?: return
        pause()
        val settingsSnap = currentSettings
        val enginePkg = _state.value.activeEnginePackage
        val toSpeak = if (bypassRules) {
            PronunciationEngine.prepareForTts(text, settingsSnap, emptyList(), enginePkg, rustCore).spokenText
        } else {
            PronunciationEngine.prepareForTts(text, settingsSnap, userPronunciationRules, enginePkg, rustCore).spokenText
        }
        applyBaseSpeechParams(engine, settingsSnap)
        val previewId = "preview_${synthCounter.incrementAndGet()}"
        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }
        engine.speak(toSpeak, TextToSpeech.QUEUE_FLUSH, params, previewId)
    }

    // --- Audio Track Engine (Synthesize + Cache + MediaPlayer + Lock Screen Scrubber) ---

    fun bindDocumentForPrompter(document: TextDocument, parsed: ParsedDocument) {
        if (activeDocument?.id == document.id && activeTrack != null) {
            activeDocument = document
            activeParsed = parsed
            return
        }
        // Check if cached track already exists on disk for this document with current settings so we can show its duration immediately
        val expectedKey = computeTrackCacheKey(document, currentSettings, userPronunciationRules, _state.value.activeEnginePackage)
        val cached = loadCachedTrack(expectedKey)
        if (_state.value.playbackState == PlaybackState.IDLE) {
            activeDocument = document
            activeParsed = parsed
            activeTrack = cached
            val clampedLine = document.lastLineIndex.coerceIn(0, (parsed.lines.lastIndex).coerceAtLeast(0))
            val startPos = cached?.lineTimings?.firstOrNull { it.lineIndex == clampedLine }?.startMs ?: 0
            _state.update {
                it.copy(
                    activeDocumentId = document.id,
                    activeDocumentTitle = document.title.ifBlank { "Без названия" },
                    activeDocumentAuthor = document.author,
                    currentLineIndex = clampedLine,
                    positionMs = startPos,
                    durationMs = cached?.durationMs ?: 0,
                    lineTimings = cached?.lineTimings ?: emptyList(),
                    activeWordRange = null,
                )
            }
        }
    }

    fun startTrackPlayback(
        document: TextDocument,
        parsed: ParsedDocument,
        startLineIndex: Int,
        withCountdown: Boolean = true,
    ) {
        if (parsed.lines.isEmpty()) return
        val engine = tts ?: return
        val st = _state.value.status
        if (st == TtsStatus.NO_ENGINE || st == TtsStatus.ERROR || st == TtsStatus.INITIALIZING) return

        val clampedLine = startLineIndex.coerceIn(0, parsed.lines.lastIndex)
        val settingsSnap = currentSettings
        val rulesSnap = userPronunciationRules
        val enginePkg = _state.value.activeEnginePackage
        val desiredKey = computeTrackCacheKey(document, settingsSnap, rulesSnap, enginePkg)

        activeDocument = document
        activeParsed = parsed

        // Fast path: exact track is already loaded in MediaPlayer!
        val currentLoaded = activeTrack
        val mp = mediaPlayer
        if (currentLoaded != null && currentLoaded.cacheKey == desiredKey && mp != null) {
            val targetMs = currentLoaded.lineTimings.firstOrNull { it.lineIndex == clampedLine }?.startMs ?: 0
            if (withCountdown && settingsSnap.countdownSeconds > 0 && _state.value.playbackState == PlaybackState.IDLE) {
                launchCountdownThenPlay(document, currentLoaded, targetMs, clampedLine, settingsSnap.countdownSeconds)
            } else {
                playLoadedMediaPlayer(document, currentLoaded, targetMs, clampedLine)
            }
            return
        }

        // Otherwise load from cache or synthesize offline WAV track with per-line timings
        cancelJobsOnly()
        releaseMediaPlayer()
        val sessionId = sessionCounter.incrementAndGet()

        _state.update {
            it.copy(
                activeDocumentId = document.id,
                activeDocumentTitle = document.title.ifBlank { "Без названия" },
                activeDocumentAuthor = document.author,
                currentLineIndex = clampedLine,
                activeWordRange = null,
            )
        }

        prepareAndPlayJob = scope.launch {
            var track = withContext(Dispatchers.IO) { loadCachedTrack(desiredKey) }
            if (track == null) {
                _state.update {
                    it.copy(
                        playbackState = PlaybackState.PREPARING_TRACK,
                        trackPrepareProgress = 0f,
                        trackPrepareText = "Подготовка аудио-трека...",
                    )
                }
                track = synthesizeAndCacheTrack(
                    engine = engine,
                    document = document,
                    parsed = parsed,
                    settingsSnap = settingsSnap,
                    rulesSnap = rulesSnap,
                    enginePkg = enginePkg,
                    cacheKey = desiredKey,
                    sessionId = sessionId,
                    isExport = false,
                )
            }

            if (sessionCounter.get() != sessionId || track == null) {
                if (sessionCounter.get() == sessionId) {
                    _state.update {
                        it.copy(
                            playbackState = PlaybackState.IDLE,
                            trackPrepareProgress = 0f,
                            trackPrepareText = "",
                        )
                    }
                }
                return@launch
            }

            activeTrack = track
            val preparedMp = prepareMediaPlayer(track.wavFile)
            if (preparedMp == null || sessionCounter.get() != sessionId) {
                _state.update { it.copy(playbackState = PlaybackState.IDLE) }
                return@launch
            }
            mediaPlayer = preparedMp

            val targetMs = track.lineTimings.firstOrNull { it.lineIndex == clampedLine }?.startMs ?: 0
            if (withCountdown && settingsSnap.countdownSeconds > 0) {
                for (sec in settingsSnap.countdownSeconds downTo 1) {
                    if (sessionCounter.get() != sessionId) return@launch
                    _state.update {
                        it.copy(
                            playbackState = PlaybackState.COUNTDOWN,
                            countdownRemaining = sec,
                            currentLineIndex = clampedLine,
                            positionMs = targetMs,
                            durationMs = track.durationMs,
                            lineTimings = track.lineTimings,
                            trackPrepareProgress = 0f,
                            trackPrepareText = "",
                        )
                    }
                    delay(1000L)
                }
            }
            if (sessionCounter.get() != sessionId) return@launch
            playLoadedMediaPlayer(document, track, targetMs, clampedLine)
        }
    }

    private fun launchCountdownThenPlay(
        document: TextDocument,
        track: CachedTrack,
        targetMs: Int,
        startLine: Int,
        seconds: Int,
    ) {
        cancelJobsOnly()
        val sessionId = sessionCounter.incrementAndGet()
        prepareAndPlayJob = scope.launch {
            for (sec in seconds downTo 1) {
                if (sessionCounter.get() != sessionId) return@launch
                _state.update {
                    it.copy(
                        playbackState = PlaybackState.COUNTDOWN,
                        countdownRemaining = sec,
                        currentLineIndex = startLine,
                        positionMs = targetMs,
                        durationMs = track.durationMs,
                        lineTimings = track.lineTimings,
                    )
                }
                delay(1000L)
            }
            if (sessionCounter.get() != sessionId) return@launch
            playLoadedMediaPlayer(document, track, targetMs, startLine)
        }
    }

    private fun playLoadedMediaPlayer(
        document: TextDocument,
        track: CachedTrack,
        targetMs: Int,
        startLine: Int,
    ) {
        val mp = mediaPlayer ?: return
        requestAudioFocus()
        runCatching {
            mp.seekTo(targetMs.coerceIn(0, (track.durationMs - 10).coerceAtLeast(0)))
            mp.setVolume(1.0f, 1.0f)
            mp.start()
        }
        _state.update {
            it.copy(
                activeDocumentId = document.id,
                activeDocumentTitle = document.title.ifBlank { "Без названия" },
                activeDocumentAuthor = document.author,
                playbackState = PlaybackState.SPEAKING,
                countdownRemaining = 0,
                currentLineIndex = startLine,
                positionMs = targetMs,
                durationMs = track.durationMs,
                lineTimings = track.lineTimings,
                trackPrepareProgress = 0f,
                trackPrepareText = "",
                pauseProgress = 0f,
                pauseHint = "",
            )
        }
        VsluhPlaybackService.start(appContext)
        startPositionTicker()
    }

    private fun prepareMediaPlayer(wavFile: File): MediaPlayer? {
        return runCatching {
            MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setWakeMode(appContext, PowerManager.PARTIAL_WAKE_LOCK)
                setDataSource(wavFile.absolutePath)
                setOnCompletionListener {
                    scope.launch { onTrackCompleted() }
                }
                prepare()
            }
        }.getOrNull()
    }

    private fun onTrackCompleted() {
        val track = activeTrack ?: return
        val mp = mediaPlayer ?: return
        val repeat = currentSettings.repeatMode
        if (repeat == RepeatMode.ALL) {
            runCatching {
                mp.seekTo(0)
                mp.start()
            }
            _state.update {
                it.copy(
                    playbackState = PlaybackState.SPEAKING,
                    positionMs = 0,
                    currentLineIndex = 0,
                    activeWordRange = null,
                    pauseProgress = 0f,
                )
            }
        } else {
            tickerJob?.cancel()
            abandonAudioFocus()
            _state.update {
                it.copy(
                    playbackState = PlaybackState.PAUSED,
                    positionMs = track.durationMs,
                    activeWordRange = null,
                    pauseProgress = 0f,
                    pauseHint = "",
                )
            }
        }
    }

    private fun startPositionTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (isActive) {
                val mp = mediaPlayer
                val track = activeTrack
                val parsed = activeParsed
                if (mp == null || track == null || parsed == null) break

                val isPlaying = runCatching { mp.isPlaying }.getOrDefault(false)
                if (!isPlaying) {
                    delay(80L)
                    continue
                }

                val pos = runCatching { mp.currentPosition }.getOrDefault(0).coerceIn(0, track.durationMs)
                val timing = findTimingAt(track.lineTimings, pos)
                val settingsNow = currentSettings

                // Check Manual Step mode: pause cleanly right after the current line finishes speaking
                if (settingsNow.readingMode == ReadingMode.MANUAL_STEP && timing != null && pos >= timing.speechEndMs - 30) {
                    runCatching { mp.pause() }
                    val hasNext = timing.lineIndex < parsed.lines.lastIndex
                    _state.update {
                        it.copy(
                            playbackState = PlaybackState.WAITING_MANUAL_STEP,
                            positionMs = timing.speechEndMs.coerceAtMost(track.durationMs),
                            currentLineIndex = timing.lineIndex,
                            activeWordRange = null,
                            pauseProgress = 0f,
                            pauseHint = if (hasNext) "Повторите строку и нажмите «Дальше»" else "Конец текста",
                        )
                    }
                    abandonAudioFocus()
                    break
                }

                // Check RepeatMode.LINE loop
                if (settingsNow.repeatMode == RepeatMode.LINE && timing != null && pos >= timing.endMs - 45) {
                    runCatching { mp.seekTo(timing.startMs) }
                    delay(40L)
                    continue
                }

                // Check RepeatMode.STANZA loop
                if (settingsNow.repeatMode == RepeatMode.STANZA && timing != null) {
                    val stanzaRange = parsed.stanzaRangeForLine(timing.lineIndex)
                    if (stanzaRange != null) {
                        val firstT = track.lineTimings.firstOrNull { it.lineIndex == stanzaRange.first }
                        val lastT = track.lineTimings.firstOrNull { it.lineIndex == stanzaRange.last }
                        if (firstT != null && lastT != null && pos >= lastT.endMs - 45) {
                            runCatching { mp.seekTo(firstT.startMs) }
                            delay(40L)
                            continue
                        }
                    }
                }

                if (timing != null) {
                    val inPauseWindow = pos > timing.speechEndMs && timing.endMs > timing.speechEndMs
                    val pauseProg = if (inPauseWindow) {
                        ((pos - timing.speechEndMs).toFloat() / (timing.endMs - timing.speechEndMs)).coerceIn(0f, 1f)
                    } else 0f
                    val lineObj = parsed.lines.getOrNull(timing.lineIndex)
                    val wordRange = if (!inPauseWindow && settingsNow.highlightWords && lineObj != null) {
                        estimateWordRangeAtTime(lineObj.text, pos, timing.startMs, timing.speechEndMs)
                    } else null

                    val pHint = when {
                        !inPauseWindow -> ""
                        settingsNow.readingMode == ReadingMode.LINE_BY_LINE -> "Повторите вслух..."
                        lineObj?.isStanzaEnd == true -> "Пауза между строфами..."
                        else -> ""
                    }

                    _state.update {
                        it.copy(
                            playbackState = if (inPauseWindow) PlaybackState.PAUSED_BETWEEN_LINES else PlaybackState.SPEAKING,
                            positionMs = pos,
                            currentLineIndex = timing.lineIndex,
                            activeWordRange = wordRange,
                            pauseProgress = pauseProg,
                            pauseHint = pHint,
                        )
                    }
                } else {
                    _state.update { it.copy(positionMs = pos) }
                }

                delay(40L)
            }
        }
    }

    private fun findTimingAt(timings: List<TrackLineTiming>, posMs: Int): TrackLineTiming? {
        if (timings.isEmpty()) return null
        return timings.firstOrNull { posMs >= it.startMs && posMs < it.endMs }
            ?: if (posMs < timings.first().startMs) timings.first() else timings.last()
    }

    /**
     * Smoothly estimates the currently spoken word range across [startMs..speechEndMs]
     * weighted by word length so word highlighting works accurately on every engine AND during seeking.
     */
    private fun estimateWordRangeAtTime(
        lineText: String,
        posMs: Int,
        startMs: Int,
        speechEndMs: Int,
    ): IntRange? {
        val duration = (speechEndMs - startMs).coerceAtLeast(1)
        val fraction = ((posMs - startMs).toFloat() / duration).coerceIn(0f, 0.999f)
        val words = Regex("\\S+").findAll(lineText).toList()
        if (words.isEmpty()) return null
        val weights = words.map { w -> (w.value.length + 1).toFloat() }
        val totalWeight = weights.sum().coerceAtLeast(1f)
        val target = fraction * totalWeight
        var acc = 0f
        for (i in words.indices) {
            acc += weights[i]
            if (target <= acc) {
                return words[i].range
            }
        }
        return words.last().range
    }

    fun seekToMs(targetMs: Int) {
        val track = activeTrack ?: return
        val mp = mediaPlayer
        val clamped = targetMs.coerceIn(0, track.durationMs)
        runCatching { mp?.seekTo(clamped) }
        val timing = findTimingAt(track.lineTimings, clamped)
        _state.update {
            it.copy(
                positionMs = clamped,
                currentLineIndex = timing?.lineIndex ?: it.currentLineIndex,
                activeWordRange = null,
                pauseProgress = 0f,
                pauseHint = "",
            )
        }
    }

    fun seekByDeltaMs(deltaMs: Int) {
        val current = _state.value.positionMs
        seekToMs(current + deltaMs)
    }

    fun pause() {
        val st = _state.value.playbackState
        if (st == PlaybackState.IDLE || st == PlaybackState.PAUSED) return
        if (st == PlaybackState.PREPARING_TRACK || st == PlaybackState.COUNTDOWN) {
            stop(resetIndex = false)
            return
        }
        tickerJob?.cancel()
        runCatching {
            if (mediaPlayer?.isPlaying == true) mediaPlayer?.pause()
        }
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

    fun resumeCurrent() {
        val doc = activeDocument ?: return
        val parsed = activeParsed ?: return
        val track = activeTrack
        val mp = mediaPlayer
        val settingsSnap = currentSettings
        val expectedKey = computeTrackCacheKey(doc, settingsSnap, userPronunciationRules, _state.value.activeEnginePackage)

        // If user changed settings (e.g. voice, speed, pitch, expression) while paused, re-prepare seamlessly
        if (track == null || mp == null || track.cacheKey != expectedKey) {
            startTrackPlayback(doc, parsed, _state.value.currentLineIndex, withCountdown = false)
            return
        }

        val resumePos = if (_state.value.positionMs >= track.durationMs - 100) 0 else _state.value.positionMs
        val lineIdx = findTimingAt(track.lineTimings, resumePos)?.lineIndex ?: 0
        playLoadedMediaPlayer(doc, track, resumePos, lineIdx)
    }

    fun togglePlayPause() {
        when (_state.value.playbackState) {
            PlaybackState.SPEAKING,
            PlaybackState.PAUSED_BETWEEN_LINES,
            PlaybackState.COUNTDOWN,
            PlaybackState.PREPARING_TRACK -> pause()
            PlaybackState.WAITING_MANUAL_STEP -> stepNextCurrent()
            PlaybackState.PAUSED,
            PlaybackState.IDLE -> resumeCurrent()
        }
    }

    fun stop(resetIndex: Boolean = false) {
        sessionCounter.incrementAndGet()
        cancelJobsOnly()
        releaseMediaPlayer()
        abandonAudioFocus()
        runCatching { tts?.stop() }
        VsluhPlaybackService.stop(appContext)
        _state.update {
            it.copy(
                playbackState = PlaybackState.IDLE,
                countdownRemaining = 0,
                currentLineIndex = if (resetIndex) 0 else it.currentLineIndex,
                positionMs = if (resetIndex) 0 else it.positionMs,
                activeWordRange = null,
                pauseProgress = 0f,
                pauseHint = "",
                trackPrepareProgress = 0f,
                trackPrepareText = "",
            )
        }
    }

    fun stepNextCurrent() {
        val parsed = activeParsed ?: return
        val doc = activeDocument ?: return
        if (parsed.lines.isEmpty()) return
        val next = (_state.value.currentLineIndex + 1).coerceAtMost(parsed.lines.lastIndex)
        jumpToLine(doc, parsed, next, forcePlay = _state.value.playbackState != PlaybackState.IDLE && _state.value.playbackState != PlaybackState.PAUSED)
    }

    fun stepPreviousCurrent() {
        val parsed = activeParsed ?: return
        val doc = activeDocument ?: return
        if (parsed.lines.isEmpty()) return
        val track = activeTrack
        val curIdx = _state.value.currentLineIndex
        val curTiming = track?.lineTimings?.firstOrNull { it.lineIndex == curIdx }
        // Standard audio-track behavior: if >1.8s into current line, restart it; else go to previous line
        val targetLine = if (curTiming != null && _state.value.positionMs - curTiming.startMs > 1800) {
            curIdx
        } else {
            (curIdx - 1).coerceAtLeast(0)
        }
        jumpToLine(doc, parsed, targetLine, forcePlay = _state.value.playbackState != PlaybackState.IDLE && _state.value.playbackState != PlaybackState.PAUSED)
    }

    fun repeatCurrentLine(document: TextDocument, parsed: ParsedDocument) {
        if (parsed.lines.isEmpty()) return
        val cur = _state.value.currentLineIndex.coerceIn(0, parsed.lines.lastIndex)
        jumpToLine(document, parsed, cur, forcePlay = true)
    }

    fun jumpToLine(
        document: TextDocument,
        parsed: ParsedDocument,
        lineIndex: Int,
        forcePlay: Boolean,
    ) {
        if (parsed.lines.isEmpty()) return
        val clamped = lineIndex.coerceIn(0, parsed.lines.lastIndex)
        val track = activeTrack
        val mp = mediaPlayer
        val expectedKey = computeTrackCacheKey(document, currentSettings, userPronunciationRules, _state.value.activeEnginePackage)

        if (track != null && mp != null && track.cacheKey == expectedKey && activeDocument?.id == document.id) {
            val targetMs = track.lineTimings.firstOrNull { it.lineIndex == clamped }?.startMs ?: 0
            if (forcePlay || _state.value.playbackState == PlaybackState.WAITING_MANUAL_STEP) {
                playLoadedMediaPlayer(document, track, targetMs, clamped)
            } else {
                seekToMs(targetMs)
            }
        } else if (forcePlay) {
            startTrackPlayback(document, parsed, clamped, withCountdown = false)
        } else {
            _state.update { it.copy(currentLineIndex = clamped, activeWordRange = null) }
        }
    }

    // --- Synthesis & Disk Cache ---

    private suspend fun synthesizeAndCacheTrack(
        engine: TextToSpeech,
        document: TextDocument,
        parsed: ParsedDocument,
        settingsSnap: AppSettings,
        rulesSnap: List<PronunciationRule>,
        enginePkg: String,
        cacheKey: String,
        sessionId: Long,
        isExport: Boolean,
    ): CachedTrack? = withContext(Dispatchers.IO) {
        val tempDir = File(appContext.cacheDir, "tts_synth_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val segments = mutableListOf<WavStitcher.Segment>()
            val rustSegments = mutableListOf<RustMasterSegment>()
            val totalLines = parsed.lines.size
            var clipCounter = 0

            for ((lineIdx, line) in parsed.lines.withIndex()) {
                if (!isExport && sessionCounter.get() != sessionId) return@withContext null

                val progress = (lineIdx.toFloat() / totalLines).coerceIn(0f, 0.90f)
                val statusMsg = "Синтез строки ${lineIdx + 1} из $totalLines..."
                _state.update {
                    if (isExport) it.copy(exportProgress = progress, exportStatusText = statusMsg)
                    else it.copy(trackPrepareProgress = progress, trackPrepareText = statusMsg)
                }

                val mood = document.lineMoods[lineIdx] ?: LineMood.AUTO
                val plan = ProsodyEngine.buildLinePlan(
                    line = line,
                    settings = settingsSnap,
                    lineMood = mood,
                    userRules = rulesSnap,
                    activeEnginePackage = enginePkg,
                    rustCore = rustCore,
                )

                for ((cIdx, clause) in plan.clauses.withIndex()) {
                    if (!isExport && sessionCounter.get() != sessionId) return@withContext null
                    val clipFile = File(tempDir, "clip_${clipCounter++}.wav")
                    runCatching {
                        engine.setSpeechRate(clause.speechRate)
                        engine.setPitch(clause.pitch)
                    }
                    val ok = synthesizeClauseToFile(engine, clause.spokenText, clause.volume, clipFile)
                    if (!ok || !clipFile.exists() || clipFile.length() == 0L) {
                        return@withContext null
                    }
                    val pauseAfter = when {
                        cIdx < plan.clauses.lastIndex -> clause.trailingMicroPauseMs
                        lineIdx == parsed.lines.lastIndex -> 0
                        else -> plan.afterLinePauseMs
                    }
                    segments.add(
                        WavStitcher.Segment(
                            file = clipFile,
                            trailingSilenceMs = pauseAfter,
                            lineIndex = line.index,
                            stanzaIndex = line.stanzaIndex,
                        )
                    )
                    rustSegments.add(
                        RustMasterSegment(
                            path = clipFile.absolutePath,
                            trailingSilenceMs = pauseAfter,
                            lineIndex = line.index,
                            stanzaIndex = line.stanzaIndex,
                            gain = clause.volume,
                        )
                    )
                }
            }

            _state.update {
                if (isExport) it.copy(exportProgress = 0.95f, exportStatusText = "Студийный мастеринг (Rust DSP)...")
                else it.copy(trackPrepareProgress = 0.95f, trackPrepareText = "Студийный мастеринг (Rust DSP)...")
            }

            val finalWav = File(tracksCacheDir, "$cacheKey.wav")
            val tempOut = File(tempDir, "stitched.wav")

            // Prefer native Rust DSP masterer (silence trim + warmth EQ + compressor + stage ambience)
            val (dspPreset, reverbMix) = resolveRustDspParams(settingsSnap)
            val stitchResult: StitchResult? = if (rustCore.isNativeActive) {
                rustCore.masterTrack(
                    segments = rustSegments,
                    outputPath = tempOut.absolutePath,
                    preset = dspPreset,
                    reverbMix = reverbMix,
                    trimSilence = settingsSnap.trimTtsSilence,
                )
            } else {
                null
            } ?: FileOutputStream(tempOut).use { fos ->
                WavStitcher.stitchToStreamWithTimings(segments, fos)
            }

            if (stitchResult != null && tempOut.exists() && tempOut.length() > 44L) {
                tempOut.copyTo(finalWav, overwrite = true)
                saveCachedTrackMeta(cacheKey, stitchResult)
                pruneTrackCache()
                return@withContext CachedTrack(
                    cacheKey = cacheKey,
                    wavFile = finalWav,
                    durationMs = stitchResult.durationMs,
                    lineTimings = stitchResult.lineTimings,
                )
            }

            // Fallback: single-file synthesis with proportional line timings
            val singleFile = File(tempDir, "single.wav")
            val fullText = parsed.lines.joinToString("\n") {
                PronunciationEngine.prepareForTts(it.text, settingsSnap, rulesSnap, enginePkg, rustCore).spokenText
            }
            applyBaseSpeechParams(engine, settingsSnap)
            val singleOk = synthesizeClauseToFile(engine, fullText, 1.0f, singleFile)
            if (!singleOk || !singleFile.exists() || singleFile.length() == 0L) {
                return@withContext null
            }
            singleFile.copyTo(finalWav, overwrite = true)
            val measuredDur = measureAudioDurationMs(finalWav)
            val estTimings = buildProportionalTimings(parsed, measuredDur)
            val fallbackStitch = StitchResult(measuredDur, estTimings)
            saveCachedTrackMeta(cacheKey, fallbackStitch)
            pruneTrackCache()
            CachedTrack(cacheKey, finalWav, measuredDur, estTimings)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun measureAudioDurationMs(file: File): Int {
        val mp = MediaPlayer()
        return try {
            mp.setDataSource(file.absolutePath)
            mp.prepare()
            mp.duration.coerceAtLeast(1000)
        } catch (_: Throwable) {
            10_000
        } finally {
            runCatching { mp.release() }
        }
    }

    private fun buildProportionalTimings(parsed: ParsedDocument, totalDurationMs: Int): List<TrackLineTiming> {
        val weights = parsed.lines.map { (it.text.length + 4).toFloat() }
        val sum = weights.sum().coerceAtLeast(1f)
        var cursor = 0
        return parsed.lines.mapIndexed { idx, line ->
            val sliceMs = if (idx == parsed.lines.lastIndex) {
                (totalDurationMs - cursor).coerceAtLeast(100)
            } else {
                ((weights[idx] / sum) * totalDurationMs).toInt().coerceAtLeast(200)
            }
            val start = cursor
            val end = (cursor + sliceMs).coerceAtMost(totalDurationMs)
            cursor = end
            TrackLineTiming(
                lineIndex = line.index,
                stanzaIndex = line.stanzaIndex,
                startMs = start,
                speechEndMs = end,
                endMs = end,
            )
        }
    }

    private fun saveCachedTrackMeta(cacheKey: String, result: StitchResult) {
        val metaFile = File(tracksCacheDir, "$cacheKey.json")
        val arr = JSONArray()
        result.lineTimings.forEach { t ->
            arr.put(
                JSONObject()
                    .put("l", t.lineIndex)
                    .put("s", t.stanzaIndex)
                    .put("a", t.startMs)
                    .put("p", t.speechEndMs)
                    .put("e", t.endMs)
            )
        }
        val root = JSONObject()
            .put("durationMs", result.durationMs)
            .put("timings", arr)
        metaFile.writeText(root.toString())
    }

    private fun loadCachedTrack(cacheKey: String): CachedTrack? {
        val wavFile = File(tracksCacheDir, "$cacheKey.wav")
        val metaFile = File(tracksCacheDir, "$cacheKey.json")
        if (!wavFile.exists() || wavFile.length() < 44L || !metaFile.exists()) return null
        return runCatching {
            val root = JSONObject(metaFile.readText())
            val durationMs = root.getInt("durationMs")
            val arr = root.getJSONArray("timings")
            val timings = List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                TrackLineTiming(
                    lineIndex = o.getInt("l"),
                    stanzaIndex = o.getInt("s"),
                    startMs = o.getInt("a"),
                    speechEndMs = o.getInt("p"),
                    endMs = o.getInt("e"),
                )
            }
            wavFile.setLastModified(System.currentTimeMillis())
            CachedTrack(cacheKey, wavFile, durationMs, timings)
        }.getOrNull()
    }

    private fun pruneTrackCache(maxFiles: Int = 18) {
        val wavs = tracksCacheDir.listFiles { f -> f.extension == "wav" }?.sortedByDescending { it.lastModified() } ?: return
        if (wavs.size <= maxFiles) return
        wavs.drop(maxFiles).forEach { oldWav ->
            val key = oldWav.nameWithoutExtension
            if (activeTrack?.cacheKey != key) {
                oldWav.delete()
                File(tracksCacheDir, "$key.json").delete()
            }
        }
    }

    private fun computeTrackCacheKey(
        document: TextDocument,
        settings: AppSettings,
        rules: List<PronunciationRule>,
        enginePkg: String,
    ): String {
        val raw = buildString {
            append("v3_rust|")
            append(document.body).append('|')
            document.lineMoods.toSortedMap().forEach { (k, v) -> append("$k:${v.name},") }
            append('|').append(enginePkg)
            append('|').append(settings.ttsVoiceName)
            append('|').append(settings.ttsLocaleTag)
            append('|').append(String.format(Locale.US, "%.2f", settings.speechRate))
            append('|').append(String.format(Locale.US, "%.2f", settings.pitch))
            append('|').append(settings.expressionStyle.name)
            append('|').append(settings.voicePersona.name)
            append('|').append(settings.readingMode.name)
            append('|').append(settings.linePauseMs)
            append('|').append(settings.stanzaPauseMs)
            append('|').append(settings.lineRepeatPauseMs)
            append('|').append(settings.smartPunctuationPauses)
            append('|').append(settings.autoYoEnabled)
            append('|').append(settings.builtInPoeticDictionary)
            append('|').append(settings.fullStressDictionaryEnabled)
            append('|').append(settings.stressMode.name)
            append('|').append(settings.dspAudioMode.name)
            append('|').append(settings.stageAmbienceEnabled)
            append('|').append(settings.trimTtsSilence)
            append('|')
            rules.filter { it.enabled }.sortedBy { it.word.lowercase() }.forEach {
                append(it.word).append('=').append(it.replacement).append(';')
            }
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.take(16).joinToString("") { "%02x".format(it) }
    }

    private fun resolveRustDspParams(settings: AppSettings): Pair<Int, Float> {
        val preset = when (settings.dspAudioMode) {
            DspAudioMode.OFF -> RustCore.DSP_OFF
            DspAudioMode.CLEAR -> RustCore.DSP_CLEAR
            DspAudioMode.WARM_POETIC -> RustCore.DSP_WARM_POETIC
            DspAudioMode.THEATRICAL_STAGE -> RustCore.DSP_THEATRICAL_STAGE
            DspAudioMode.LYRIC_INTIMATE -> RustCore.DSP_LYRIC_INTIMATE
            DspAudioMode.AUTO -> when (settings.expressionStyle) {
                ExpressionStyle.CALM -> RustCore.DSP_CLEAR
                ExpressionStyle.POETIC -> RustCore.DSP_WARM_POETIC
                ExpressionStyle.THEATRICAL -> RustCore.DSP_THEATRICAL_STAGE
                ExpressionStyle.LYRIC -> RustCore.DSP_LYRIC_INTIMATE
            }
        }
        val reverbMix = if (!settings.stageAmbienceEnabled || preset == RustCore.DSP_OFF) {
            0.0f
        } else {
            when (preset) {
                RustCore.DSP_THEATRICAL_STAGE -> 0.14f
                RustCore.DSP_LYRIC_INTIMATE -> 0.10f
                RustCore.DSP_WARM_POETIC -> 0.07f
                else -> 0.0f
            }
        }
        return preset to reverbMix
    }

    suspend fun exportDocumentToWav(
        document: TextDocument,
        parsed: ParsedDocument,
    ): Result<ExportResult> {
        val engine = tts ?: return Result.failure(IllegalStateException("TTS-движок не инициализирован"))
        if (parsed.lines.isEmpty()) return Result.failure(IllegalArgumentException("Текст пуст"))

        pause()
        val settingsSnap = currentSettings
        val rulesSnap = userPronunciationRules
        val enginePkg = _state.value.activeEnginePackage
        val cacheKey = computeTrackCacheKey(document, settingsSnap, rulesSnap, enginePkg)

        _state.update {
            it.copy(
                isExporting = true,
                exportProgress = 0.05f,
                exportStatusText = "Подготовка аудиофайла WAV...",
            )
        }

        return withContext(Dispatchers.IO) {
            try {
                var track = loadCachedTrack(cacheKey)
                if (track == null) {
                    track = synthesizeAndCacheTrack(
                        engine = engine,
                        document = document,
                        parsed = parsed,
                        settingsSnap = settingsSnap,
                        rulesSnap = rulesSnap,
                        enginePkg = enginePkg,
                        cacheKey = cacheKey,
                        sessionId = sessionCounter.get(),
                        isExport = true,
                    )
                }
                if (track == null || !track.wavFile.exists()) {
                    return@withContext Result.failure(IllegalStateException("Не удалось синтезировать WAV-файл"))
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

                val saved = persistWavFile(track.wavFile, fileName)
                Result.success(saved)
            } catch (t: Throwable) {
                Result.failure(t)
            } finally {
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
        val uttId = "synth_${synthCounter.incrementAndGet()}"
        val deferred = CompletableDeferred<Boolean>()
        synthDeferreds[uttId] = deferred

        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume.coerceIn(0.4f, 1.0f))
        }
        val res = runCatching {
            engine.synthesizeToFile(text, params, outFile, uttId)
        }.getOrDefault(TextToSpeech.ERROR)

        if (res != TextToSpeech.SUCCESS) {
            synthDeferreds.remove(uttId)
            return false
        }

        return try {
            withTimeout(45_000L) { deferred.await() }
        } catch (_: Throwable) {
            synthDeferreds.remove(uttId)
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

    private fun cancelJobsOnly() {
        prepareAndPlayJob?.cancel()
        prepareAndPlayJob = null
        tickerJob?.cancel()
        tickerJob = null
    }

    private fun releaseMediaPlayer() {
        val old = mediaPlayer
        mediaPlayer = null
        runCatching {
            old?.stop()
            old?.release()
        }
    }

    private fun requestAudioFocus() {
        val am = audioManager ?: return
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setOnAudioFocusChangeListener(audioFocusListener)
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
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
    }

    fun release() {
        stop()
        releaseTtsInstance()
        scope.cancel()
    }

    companion object {
        fun formatTrackTime(ms: Int): String {
            val totalSec = (ms / 1000).coerceAtLeast(0)
            val m = totalSec / 60
            val s = totalSec % 60
            return String.format(Locale.US, "%d:%02d", m, s)
        }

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
