package com.vsluh.app.model

import java.util.UUID

enum class ThemeMode(val label: String) {
    SYSTEM("Системная"),
    DARK("Тёмная"),
    LIGHT("Светлая"),
}

enum class ThemePalette(val label: String, val previewColor: Long) {
    SYSTEM("Системная", 0xFF67D1FF),
    CYAN("Неон", 0xFF38BDF8),
    VIOLET("Аметист", 0xFFC084FC),
    EMERALD("Изумруд", 0xFF34D399),
    AMBER("Закат", 0xFFFB923C),
    CRIMSON("Рубин", 0xFFF87171),
    SAKURA("Сакура", 0xFFF472B6),
    OCEAN("Океан", 0xFF60A5FA),
    TOKYO("Токио", 0xFF7AA2F7),
    GRUVBOX("Грувбокс", 0xFFFABD2F),
    MONOCHROME("Монохром", 0xFFE5E7EB),
}

data class ThemeSettings(
    val mode: ThemeMode = ThemeMode.SYSTEM,
    val palette: ThemePalette = ThemePalette.SYSTEM,
)

enum class SurfaceStyle(val label: String) {
    SOLID("Обычный"),
    FROSTED("Frosted Glass"),
}

enum class ReadingMode(val label: String, val shortLabel: String, val description: String) {
    CONTINUOUS(
        label = "Вместе с голосом",
        shortLabel = "Вместе",
        description = "Плавное непрерывное чтение с подсветкой и умными паузами",
    ),
    LINE_BY_LINE(
        label = "По строкам (пауза)",
        shortLabel = "По строкам",
        description = "Читает строку и делает паузу, чтобы вы успели повторить её вслух",
    ),
    MANUAL_STEP(
        label = "По строкам (вручную)",
        shortLabel = "Вручную",
        description = "После каждой строки ждёт нажатия «Дальше» или «Повторить»",
    ),
}

enum class RepeatMode(val label: String, val shortLabel: String) {
    NONE("Без повтора", "1 раз"),
    ALL("Весь текст", "Всё"),
    STANZA("Текущая строфа", "Строфа"),
    LINE("Текущая строка", "Строка"),
}

enum class ExpressionStyle(
    val label: String,
    val shortLabel: String,
    val description: String,
    val intensity: Float,
) {
    CALM(
        label = "Спокойный (учебный)",
        shortLabel = "Спокойно",
        description = "Ровная дикция без резких перепадов — идеально для первого разбора текста",
        intensity = 0.0f,
    ),
    POETIC(
        label = "Поэтический",
        shortLabel = "Поэтично",
        description = "Интонация по знакам препинания, плавные переносы строк и мягкие концовки строф",
        intensity = 1.0f,
    ),
    THEATRICAL(
        label = "Театральный",
        shortLabel = "Театрально",
        description = "Глубокая сценическая выразительность, контрасты темпа и драматические цезуры",
        intensity = 1.55f,
    ),
    LYRIC(
        label = "Лирический",
        shortLabel = "Лирично",
        description = "Неспешная, тёплая и напевная подача для классической лирики",
        intensity = 1.15f,
    ),
}

/**
 * Expressive voice personas that combine timbre (pitch), tempo, and intonation style
 * so users can switch between distinct recitation characters immediately.
 */
enum class VoicePersona(
    val label: String,
    val subtitle: String,
    val rateMultiplier: Float,
    val pitchMultiplier: Float,
    val preferredExpression: ExpressionStyle?,
) {
    NATURAL("Обычный", "Исходный голос движка", 1.0f, 1.0f, null),
    ACTOR("Актёр-чтец", "Бархатный, сценический", 0.91f, 0.90f, ExpressionStyle.THEATRICAL),
    STORYTELLER("Сказочник", "Тёплый, выразительный", 0.93f, 0.95f, ExpressionStyle.LYRIC),
    TEACHER("Учитель", "Чёткий, размеренный", 0.86f, 1.02f, ExpressionStyle.CALM),
    ANNOUNCER("Диктор", "Уверенный, энергичный", 1.04f, 0.96f, ExpressionStyle.POETIC),
    DEEP_BARITONE("Баритон", "Глубокий, торжественный", 0.87f, 0.80f, ExpressionStyle.THEATRICAL),
    BRIGHT("Звонкий", "Светлый, лёгкий тембр", 1.02f, 1.14f, ExpressionStyle.POETIC),
}

enum class StressMode(
    val label: String,
    val description: String,
) {
    AUTO(
        label = "Авто под движок",
        description = "RHVoice/Sherpa — знак ударения (а́); Google/Samsung — ёфикация и умная фонетика",
    ),
    UNICODE_ACUTE(
        label = "Знак ударения (а́)",
        description = "Стандартный Unicode U+0301 (отлично работает в RHVoice 1.2.3+ и SherpaTTS)",
    ),
    PLUS_BEFORE(
        label = "Знак + перед гласной",
        description = "Формат зам+ок (для RHVoice с настройкой stress_marker=+)",
    ),
    PHONETIC_BOOST(
        label = "Фонетическое усиление",
        description = "Удваивает ударную гласную (заамок) — помогает, если Google TTS игнорирует знак ударения",
    ),
}

enum class LineMood(
    val label: String,
    val shortLabel: String,
    val rateDelta: Float,
    val pitchDelta: Float,
    val volume: Float,
) {
    AUTO("Авто", "Авто", 0f, 0f, 1.0f),
    EMPHASIS("Акцент / Ярко", "Ярко", -0.05f, +0.08f, 1.0f),
    SOFT("Тише / Нежно", "Тише", -0.08f, -0.05f, 0.80f),
    SLOW("Медленно", "Медленно", -0.16f, -0.03f, 0.95f),
    ENERGETIC("Динамично", "Быстрее", +0.10f, +0.06f, 1.0f),
}

data class PronunciationRule(
    val id: String = UUID.randomUUID().toString(),
    val word: String,
    val replacement: String,
    val enabled: Boolean = true,
)

enum class DspAudioMode(val label: String, val description: String) {
    AUTO("Авто под стиль", "Автоматически подбирает студийный эквалайзер и теплоту голоса под стиль декламации"),
    WARM_POETIC("Тёплый поэтический", "Мягкий бархатный тембр, выравнивание громкости и снятие металлической резкости"),
    THEATRICAL_STAGE("Сцена / Театр", "Насыщенный грудной тембр, выраженная чёткость речи и ощущение зала"),
    LYRIC_INTIMATE("Камерная лирика", "Деликатный тёплый звук с мягкими верхами для спокойной лирики"),
    CLEAR("Чистая дикция", "Максимальная разборчивость речи и ровная громкость для заучивания"),
    OFF("Выкл (сырой TTS)", "Без студийной обработки Rust DSP"),
}

data class AppSettings(
    val theme: ThemeSettings = ThemeSettings(),
    val surfaceStyle: SurfaceStyle = SurfaceStyle.FROSTED,
    val hapticFeedback: Boolean = true,
    val keepScreenOn: Boolean = true,
    val prompterFontSizeSp: Int = 24,
    val highlightWords: Boolean = true,

    // TTS & Speech settings
    val ttsEnginePackage: String = "",
    val ttsLocaleTag: String = "ru-RU",
    val ttsVoiceName: String = "",
    val speechRate: Float = 0.95f,
    val pitch: Float = 1.0f,
    val linePauseMs: Int = 600,
    val stanzaPauseMs: Int = 1400,
    val lineRepeatPauseMs: Int = 2500,
    val countdownSeconds: Int = 3,
    val readingMode: ReadingMode = ReadingMode.CONTINUOUS,
    val repeatMode: RepeatMode = RepeatMode.NONE,

    // Expressiveness, personas & Russian stress engine
    val expressionStyle: ExpressionStyle = ExpressionStyle.POETIC,
    val voicePersona: VoicePersona = VoicePersona.NATURAL,
    val smartPunctuationPauses: Boolean = true,
    val autoYoEnabled: Boolean = true,
    val builtInPoeticDictionary: Boolean = true,
    val fullStressDictionaryEnabled: Boolean = true,
    val stressMode: StressMode = StressMode.AUTO,

    // Native Rust DSP mastering settings
    val dspAudioMode: DspAudioMode = DspAudioMode.AUTO,
    val stageAmbienceEnabled: Boolean = true,
    val trimTtsSilence: Boolean = true,
)

data class TextDocument(
    val id: String = UUID.randomUUID().toString(),
    val title: String = "",
    val author: String = "",
    val body: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val lastLineIndex: Int = 0,
    val lineMoods: Map<Int, LineMood> = emptyMap(),
)

data class ParsedLine(
    val index: Int,
    val stanzaIndex: Int,
    val lineInStanza: Int,
    val stanzaSize: Int,
    val text: String,
    val isStanzaEnd: Boolean,
)

data class ParsedDocument(
    val stanzas: List<List<ParsedLine>>,
    val lines: List<ParsedLine>,
) {
    val stanzaCount: Int get() = stanzas.size
    val lineCount: Int get() = lines.size
    val wordCount: Int
        get() = lines.sumOf { line ->
            line.text.split(Regex("\\s+")).count { it.isNotBlank() }
        }

    fun stanzaRangeForLine(lineIndex: Int): IntRange? {
        val line = lines.getOrNull(lineIndex) ?: return null
        val stanza = stanzas.getOrNull(line.stanzaIndex) ?: return null
        if (stanza.isEmpty()) return null
        return stanza.first().index..stanza.last().index
    }
}

fun parsePoemText(body: String): ParsedDocument {
    val normalized = body.replace("\r\n", "\n").replace('\r', '\n')
    val rawLines = normalized.split('\n')

    val rawStanzas = mutableListOf<MutableList<String>>()
    var currentStanza = mutableListOf<String>()

    for (raw in rawLines) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            if (currentStanza.isNotEmpty()) {
                rawStanzas.add(currentStanza)
                currentStanza = mutableListOf()
            }
        } else {
            currentStanza.add(trimmed)
        }
    }
    if (currentStanza.isNotEmpty()) {
        rawStanzas.add(currentStanza)
    }

    val parsedStanzas = mutableListOf<List<ParsedLine>>()
    val flatLines = mutableListOf<ParsedLine>()
    var globalIdx = 0

    rawStanzas.forEachIndexed { stanzaIdx, stanzaStrings ->
        val stanzaSize = stanzaStrings.size
        val stanzaLines = stanzaStrings.mapIndexed { idxInStanza, text ->
            val parsed = ParsedLine(
                index = globalIdx++,
                stanzaIndex = stanzaIdx,
                lineInStanza = idxInStanza,
                stanzaSize = stanzaSize,
                text = text,
                isStanzaEnd = idxInStanza == stanzaStrings.lastIndex,
            )
            flatLines.add(parsed)
            parsed
        }
        parsedStanzas.add(stanzaLines)
    }

    return ParsedDocument(stanzas = parsedStanzas, lines = flatLines)
}

fun estimateReadingSeconds(parsed: ParsedDocument, speechRate: Float, linePauseMs: Int, stanzaPauseMs: Int): Int {
    if (parsed.lineCount == 0) return 0
    val safeRate = speechRate.coerceIn(0.4f, 2.5f)
    val speakingSec = (parsed.wordCount / (2.1f * safeRate))
    val pausesMs = parsed.lines.dropLast(1).sumOf { line ->
        if (line.isStanzaEnd) stanzaPauseMs.toLong() else linePauseMs.toLong()
    }
    return (speakingSec + pausesMs / 1000f).toInt().coerceAtLeast(1)
}

fun formatDurationShort(totalSeconds: Int): String {
    val mins = totalSeconds / 60
    val secs = totalSeconds % 60
    return if (mins > 0) "$mins мин $secs с" else "$secs с"
}

data class TtsEngineOption(
    val packageName: String,
    val label: String,
)

data class TtsVoiceOption(
    val name: String,
    val localeTag: String,
    val languageDisplay: String,
    val friendlyName: String,
    val detailLabel: String,
    val isNetworkRequired: Boolean,
    val quality: Int,
)

data class PopularEngineCatalogItem(
    val id: String,
    val title: String,
    val packageName: String,
    val voicesSummary: String,
    val description: String,
    val stressSupport: String,
    val playStoreUrl: String,
    val fallbackWebUrl: String,
)

val PopularTtsCatalog = listOf(
    PopularEngineCatalogItem(
        id = "rhvoice",
        title = "RHVoice (лучший для стихов)",
        packageName = "com.github.olga_yakovleva.rhvoice.android",
        voicesSummary = "Александр, Анна, Елена, Ирина, Артём, Михаил, Татьяна, Виктория, Виталий, Юрий, Умка",
        description = "15+ живых бесплатных русских голосов полностью офлайн. Идеально понимает знак ударения (а́) и поэтические паузы.",
        stressSupport = "Ударения а́ работают идеально",
        playStoreUrl = "market://details?id=com.github.olga_yakovleva.rhvoice.android",
        fallbackWebUrl = "https://f-droid.org/packages/com.github.olga_yakovleva.rhvoice.android/",
    ),
    PopularEngineCatalogItem(
        id = "sherpa",
        title = "SherpaTTS (Piper / Silero офлайн)",
        packageName = "com.k2fsa.sherpa.onnx.tts.engine",
        voicesSummary = "Irina, Ruslan, Denis, Dmitri, Silero (Baya, Aidar, Kseniya, Xenia)",
        description = "Локальный системный TTS-движок с популярными русскими голосами высокого качества без интернета.",
        stressSupport = "Поддержка ударений и мягкой просодики",
        playStoreUrl = "https://github.com/k2-fsa/sherpa-onnx/releases",
        fallbackWebUrl = "https://k2-fsa.github.io/sherpa/onnx/tts/apk-engine.html",
    ),
    PopularEngineCatalogItem(
        id = "google",
        title = "Речевые сервисы Google",
        packageName = "com.google.android.tts",
        voicesSummary = "Анна, Елена, Дмитрий, Алексей, Мария (офлайн-пакеты)",
        description = "Встроенный движок Android. Скачайте русский офлайн-пакет в системных настройках TTS для чистой речи без сети.",
        stressSupport = "Хорошо читает «ё» и фонетические замены",
        playStoreUrl = "market://details?id=com.google.android.googlequicksearchbox",
        fallbackWebUrl = "https://play.google.com/store/apps/details?id=com.google.android.tts",
    ),
    PopularEngineCatalogItem(
        id = "vocalizer",
        title = "Vocalizer TTS (Nuance)",
        packageName = "es.codefactory.vocalizertts",
        voicesSummary = "Милена, Юрий, Катя — популярные дикторские голоса",
        description = "Классические студийные офлайн-голоса (Милена и Юрий), знакомые по аудиокнигам и навигаторам.",
        stressSupport = "Словарное произношение + замены",
        playStoreUrl = "market://details?id=es.codefactory.vocalizertts",
        fallbackWebUrl = "https://play.google.com/store/apps/details?id=es.codefactory.vocalizertts",
    ),
    PopularEngineCatalogItem(
        id = "espeak",
        title = "eSpeak NG",
        packageName = "com.redzoc.ramees.tts.espeak",
        voicesSummary = "Сверхлёгкий классический синтезатор (50+ языков)",
        description = "Работает мгновенно даже на старых смартфонах, удобен для иностранных стихов и проверки ритма.",
        stressSupport = "Поддержка фонетических правил",
        playStoreUrl = "https://f-droid.org/packages/com.reecedunn.espeak/",
        fallbackWebUrl = "https://github.com/espeak-ng/espeak-ng",
    ),
)
