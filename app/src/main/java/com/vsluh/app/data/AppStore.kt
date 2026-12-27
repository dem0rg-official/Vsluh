package com.vsluh.app.data

import android.content.Context
import com.vsluh.app.model.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

class AppStore(context: Context) {
    private val prefs = context.getSharedPreferences("vsluh_prefs", Context.MODE_PRIVATE)

    fun loadDocuments(): List<TextDocument> {
        val seeded = prefs.getBoolean("library_seeded", false)
        val raw = prefs.getString("documents_json", null)
        if (!seeded && raw == null) {
            val samples = defaultSampleDocuments()
            saveDocuments(samples)
            prefs.edit().putBoolean("library_seeded", true).apply()
            return samples
        }
        if (raw == null) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                val moodsObj = o.optJSONObject("lineMoods")
                val moods = mutableMapOf<Int, LineMood>()
                if (moodsObj != null) {
                    val keys = moodsObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val idx = k.toIntOrNull()
                        val m = runCatching { LineMood.valueOf(moodsObj.optString(k)) }.getOrNull()
                        if (idx != null && m != null && m != LineMood.AUTO) {
                            moods[idx] = m
                        }
                    }
                }
                TextDocument(
                    id = o.optString("id", UUID.randomUUID().toString()),
                    title = o.optString("title", "Без названия"),
                    author = o.optString("author", ""),
                    body = o.optString("body", ""),
                    createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                    updatedAt = o.optLong("updatedAt", System.currentTimeMillis()),
                    lastLineIndex = o.optInt("lastLineIndex", 0),
                    lineMoods = moods,
                )
            }
        }.getOrDefault(emptyList())
    }

    fun saveDocuments(documents: List<TextDocument>) {
        val arr = JSONArray()
        documents.forEach { d ->
            val moodsObj = JSONObject()
            d.lineMoods.forEach { (lineIdx, mood) ->
                if (mood != LineMood.AUTO) {
                    moodsObj.put(lineIdx.toString(), mood.name)
                }
            }
            arr.put(
                JSONObject()
                    .put("id", d.id)
                    .put("title", d.title)
                    .put("author", d.author)
                    .put("body", d.body)
                    .put("createdAt", d.createdAt)
                    .put("updatedAt", d.updatedAt)
                    .put("lastLineIndex", d.lastLineIndex)
                    .put("lineMoods", moodsObj)
            )
        }
        prefs.edit()
            .putString("documents_json", arr.toString())
            .putBoolean("library_seeded", true)
            .apply()
    }

    fun loadPronunciationRules(): List<PronunciationRule> {
        val raw = prefs.getString("pronunciation_rules_json", null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                PronunciationRule(
                    id = o.optString("id", UUID.randomUUID().toString()),
                    word = o.optString("word", ""),
                    replacement = o.optString("replacement", ""),
                    enabled = o.optBoolean("enabled", true),
                )
            }.filter { it.word.isNotBlank() && it.replacement.isNotBlank() }
        }.getOrDefault(emptyList())
    }

    fun savePronunciationRules(rules: List<PronunciationRule>) {
        val arr = JSONArray()
        rules.forEach { r ->
            arr.put(
                JSONObject()
                    .put("id", r.id)
                    .put("word", r.word)
                    .put("replacement", r.replacement)
                    .put("enabled", r.enabled)
            )
        }
        prefs.edit().putString("pronunciation_rules_json", arr.toString()).apply()
    }

    fun loadAppSettings(): AppSettings {
        val mode = runCatching {
            ThemeMode.valueOf(prefs.getString("theme_mode", ThemeMode.SYSTEM.name) ?: ThemeMode.SYSTEM.name)
        }.getOrDefault(ThemeMode.SYSTEM)
        val palette = runCatching {
            ThemePalette.valueOf(prefs.getString("theme_palette", ThemePalette.SYSTEM.name) ?: ThemePalette.SYSTEM.name)
        }.getOrDefault(ThemePalette.SYSTEM)
        val style = runCatching {
            SurfaceStyle.valueOf(prefs.getString("surface_style", SurfaceStyle.FROSTED.name) ?: SurfaceStyle.FROSTED.name)
        }.getOrDefault(SurfaceStyle.FROSTED)
        val readingMode = runCatching {
            ReadingMode.valueOf(prefs.getString("reading_mode", ReadingMode.CONTINUOUS.name) ?: ReadingMode.CONTINUOUS.name)
        }.getOrDefault(ReadingMode.CONTINUOUS)
        val repeatMode = runCatching {
            RepeatMode.valueOf(prefs.getString("repeat_mode", RepeatMode.NONE.name) ?: RepeatMode.NONE.name)
        }.getOrDefault(RepeatMode.NONE)
        val expressionStyle = runCatching {
            ExpressionStyle.valueOf(prefs.getString("expression_style", ExpressionStyle.POETIC.name) ?: ExpressionStyle.POETIC.name)
        }.getOrDefault(ExpressionStyle.POETIC)
        val voicePersona = runCatching {
            VoicePersona.valueOf(prefs.getString("voice_persona", VoicePersona.NATURAL.name) ?: VoicePersona.NATURAL.name)
        }.getOrDefault(VoicePersona.NATURAL)
        val stressMode = runCatching {
            StressMode.valueOf(prefs.getString("stress_mode", StressMode.AUTO.name) ?: StressMode.AUTO.name)
        }.getOrDefault(StressMode.AUTO)
        val dspAudioMode = runCatching {
            DspAudioMode.valueOf(prefs.getString("dsp_audio_mode", DspAudioMode.AUTO.name) ?: DspAudioMode.AUTO.name)
        }.getOrDefault(DspAudioMode.AUTO)

        return AppSettings(
            theme = ThemeSettings(mode = mode, palette = palette),
            surfaceStyle = style,
            hapticFeedback = prefs.getBoolean("haptic_feedback", true),
            keepScreenOn = prefs.getBoolean("keep_screen_on", true),
            prompterFontSizeSp = prefs.getInt("prompter_font_size_sp", 24).coerceIn(16, 44),
            highlightWords = prefs.getBoolean("highlight_words", true),
            ttsEnginePackage = prefs.getString("tts_engine_package", "") ?: "",
            ttsLocaleTag = prefs.getString("tts_locale_tag", "ru-RU") ?: "ru-RU",
            ttsVoiceName = prefs.getString("tts_voice_name", "") ?: "",
            speechRate = prefs.getFloat("speech_rate", 0.95f).coerceIn(0.5f, 2.0f),
            pitch = prefs.getFloat("pitch", 1.0f).coerceIn(0.5f, 1.6f),
            linePauseMs = prefs.getInt("line_pause_ms", 600).coerceIn(0, 5000),
            stanzaPauseMs = prefs.getInt("stanza_pause_ms", 1400).coerceIn(0, 7000),
            lineRepeatPauseMs = prefs.getInt("line_repeat_pause_ms", 2500).coerceIn(500, 8000),
            countdownSeconds = prefs.getInt("countdown_seconds", 3).coerceIn(0, 10),
            readingMode = readingMode,
            repeatMode = repeatMode,
            expressionStyle = expressionStyle,
            voicePersona = voicePersona,
            smartPunctuationPauses = prefs.getBoolean("smart_punctuation_pauses", true),
            autoYoEnabled = prefs.getBoolean("auto_yo_enabled", true),
            builtInPoeticDictionary = prefs.getBoolean("built_in_poetic_dictionary", true),
            fullStressDictionaryEnabled = prefs.getBoolean("full_stress_dictionary_enabled", true),
            stressMode = stressMode,
            dspAudioMode = dspAudioMode,
            stageAmbienceEnabled = prefs.getBoolean("stage_ambience_enabled", true),
            trimTtsSilence = prefs.getBoolean("trim_tts_silence", true),
        )
    }

    fun saveAppSettings(s: AppSettings) {
        prefs.edit()
            .putString("theme_mode", s.theme.mode.name)
            .putString("theme_palette", s.theme.palette.name)
            .putString("surface_style", s.surfaceStyle.name)
            .putBoolean("haptic_feedback", s.hapticFeedback)
            .putBoolean("keep_screen_on", s.keepScreenOn)
            .putInt("prompter_font_size_sp", s.prompterFontSizeSp)
            .putBoolean("highlight_words", s.highlightWords)
            .putString("tts_engine_package", s.ttsEnginePackage)
            .putString("tts_locale_tag", s.ttsLocaleTag)
            .putString("tts_voice_name", s.ttsVoiceName)
            .putFloat("speech_rate", s.speechRate)
            .putFloat("pitch", s.pitch)
            .putInt("line_pause_ms", s.linePauseMs)
            .putInt("stanza_pause_ms", s.stanzaPauseMs)
            .putInt("line_repeat_pause_ms", s.lineRepeatPauseMs)
            .putInt("countdown_seconds", s.countdownSeconds)
            .putString("reading_mode", s.readingMode.name)
            .putString("repeat_mode", s.repeatMode.name)
            .putString("expression_style", s.expressionStyle.name)
            .putString("voice_persona", s.voicePersona.name)
            .putBoolean("smart_punctuation_pauses", s.smartPunctuationPauses)
            .putBoolean("auto_yo_enabled", s.autoYoEnabled)
            .putBoolean("built_in_poetic_dictionary", s.builtInPoeticDictionary)
            .putBoolean("full_stress_dictionary_enabled", s.fullStressDictionaryEnabled)
            .putString("stress_mode", s.stressMode.name)
            .putString("dsp_audio_mode", s.dspAudioMode.name)
            .putBoolean("stage_ambience_enabled", s.stageAmbienceEnabled)
            .putBoolean("trim_tts_silence", s.trimTtsSilence)
            .apply()
    }

    private fun defaultSampleDocuments(): List<TextDocument> {
        val now = System.currentTimeMillis()
        return listOf(
            TextDocument(
                id = "sample-pushkin-winter",
                title = "Зимнее утро",
                author = "А. С. Пушкин",
                body = """
                    Мороз и солнце; день чудесный!
                    Ещё ты дремлешь, друг прелестный —
                    Пора, красавица, проснись:
                    Открой сомкнуты негой взоры
                    Навстречу северной Авроры,
                    Звездою севера явись!

                    Вечор, ты помнишь, вьюга злилась,
                    На мутном небе мгла носилась;
                    Луна, как бледное пятно,
                    Сквозь тучи мрачные желтела,
                    И ты печальная сидела —
                    А нынче... погляди в окно:

                    Под голубыми небесами
                    Великолепными коврами,
                    Блестя на солнце, снег лежит;
                    Прозрачный лес один чернеет,
                    И ель сквозь иней зеленеет,
                    И речка подо льдом блестит.
                """.trimIndent(),
                createdAt = now - 3000,
                updatedAt = now - 3000,
            ),
            TextDocument(
                id = "sample-lermontov-sail",
                title = "Парус",
                author = "М. Ю. Лермонтов",
                body = """
                    Белеет парус одинокой
                    В тумане моря голубом!..
                    Что ищет он в стране далёкой?
                    Что кинул он в краю родном?..

                    Играют волны — ветер свищет,
                    И мачта гнётся и скрыпит...
                    Увы! он счастия не ищет
                    И не от счастия бежит!

                    Под ним струя светлей лазури,
                    Над ним луч солнца золотой...
                    А он, мятежный, просит бури,
                    Как будто в бурях есть покой!
                """.trimIndent(),
                createdAt = now - 2000,
                updatedAt = now - 2000,
            ),
            TextDocument(
                id = "sample-esenin-birch",
                title = "Берёза",
                author = "С. А. Есенин",
                body = """
                    Белая берёза
                    Под моим окном
                    Принакрылась снегом,
                    Точно серебром.

                    На пушистых ветках
                    Снежною каймой
                    Распустились кисти
                    Белой бахромой.

                    И стоит берёза
                    В сонной тишине,
                    И горят снежинки
                    В золотом огне.

                    А заря, лениво
                    Обходя кругом,
                    Обсыпает ветки
                    Новым серебром.
                """.trimIndent(),
                createdAt = now - 1000,
                updatedAt = now - 1000,
            ),
        )
    }
}
