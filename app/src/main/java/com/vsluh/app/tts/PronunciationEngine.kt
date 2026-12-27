package com.vsluh.app.tts

import com.vsluh.app.RustCore
import com.vsluh.app.model.AppSettings
import com.vsluh.app.model.PronunciationRule
import com.vsluh.app.model.StressMode
import java.util.Locale

data class PreparedSpeechText(
    val spokenText: String,
    /** Maps each index in spokenText (and spokenText.length) to the corresponding index in originalDisplayText */
    val spokenToDisplay: IntArray,
)

/**
 * Offline Russian pronunciation, ё-restoration, poetic stress dictionary,
 * and engine-aware stress marker formatter.
 */
object PronunciationEngine {

    const val COMBINING_ACUTE: Char = '\u0301'
    private val RU_LOCALE = Locale("ru", "RU")
    private val VOWELS = setOf(
        'а', 'е', 'ё', 'и', 'о', 'у', 'ы', 'э', 'ю', 'я',
        'А', 'Е', 'Ё', 'И', 'О', 'У', 'Ы', 'Э', 'Ю', 'Я',
    )

    fun isRussianVowel(c: Char): Boolean = c in VOWELS

    fun stripStressMarks(text: String): String = text.replace(COMBINING_ACUTE.toString(), "")

    fun hasStressMark(text: String): Boolean = text.indexOf(COMBINING_ACUTE) >= 0

    /**
     * Places Unicode combining acute accent (U+0301) right after the vowel at [vowelIndexInCleanWord].
     */
    fun applyStressAtVowel(word: String, vowelIndexInCleanWord: Int): String {
        val clean = stripStressMarks(word)
        if (vowelIndexInCleanWord !in clean.indices) return clean
        val ch = clean[vowelIndexInCleanWord]
        if (!isRussianVowel(ch)) return clean
        // Letter ё is already inherently stressed in Russian
        if (ch == 'ё' || ch == 'Ё') return clean
        return buildString(clean.length + 1) {
            append(clean, 0, vowelIndexInCleanWord + 1)
            append(COMBINING_ACUTE)
            if (vowelIndexInCleanWord + 1 < clean.length) {
                append(clean, vowelIndexInCleanWord + 1, clean.length)
            }
        }
    }

    /**
     * Produces a phonetic vowel-doubled variant (e.g. за́мок -> заамок) that helps
     * TTS engines like Google TTS respect stress when they ignore Unicode U+0301.
     */
    fun toPhoneticBoost(wordWithAcute: String): String {
        val sb = StringBuilder(wordWithAcute.length + 2)
        var i = 0
        while (i < wordWithAcute.length) {
            val ch = wordWithAcute[i]
            if (i + 1 < wordWithAcute.length && wordWithAcute[i + 1] == COMBINING_ACUTE && isRussianVowel(ch)) {
                sb.append(ch)
                if (ch != 'ё' && ch != 'Ё') {
                    sb.append(ch.lowercaseChar())
                }
                i += 2
            } else if (ch != COMBINING_ACUTE) {
                sb.append(ch)
                i++
            } else {
                i++
            }
        }
        return sb.toString()
    }

    /**
     * Automatically restores unambiguous Russian letter "ё" in a full text (using 900k Rust dict + fallback).
     */
    fun autoRestoreYo(text: String, rustCore: RustCore? = null): String {
        if (rustCore != null && rustCore.isNativeActive) {
            return rustCore.annotateText(text, RustCore.MODE_YO_ONLY, applyYo = true)
        }
        val regex = Regex("[\\p{IsCyrillic}]+")
        return regex.replace(text) { match ->
            val raw = match.value
            val key = raw.lowercase(RU_LOCALE)
            val yo = YO_DICTIONARY[key]
            if (yo != null) preserveCase(raw, yo) else raw
        }
    }

    /**
     * Automatically places Unicode acute stress marks (а́) and ё across a full poem using the 900k Rust dictionary.
     */
    fun autoStressTextForDisplay(text: String, rustCore: RustCore?): String {
        if (rustCore != null && rustCore.isNativeActive) {
            return rustCore.annotateText(text, RustCore.MODE_UNICODE_ACUTE, applyYo = true)
        }
        return autoRestoreYo(text)
    }

    /**
     * Returns dictionary-suggested stressed word (e.g. "вечо́р" or "берёза") for the interactive stress picker.
     */
    fun lookupSuggestedStress(word: String, rustCore: RustCore?): String? {
        val clean = stripStressMarks(word.trim())
        if (clean.length < 2) return null
        if (rustCore != null && rustCore.isNativeActive) {
            val annotated = rustCore.annotateText(clean, RustCore.MODE_UNICODE_ACUTE, applyYo = true)
            if (annotated != clean) return annotated
        }
        return BUILTIN_POETIC_RULES[clean.lowercase(RU_LOCALE)]?.let { preserveCase(clean, it) }
    }

    /**
     * Transforms a display phrase into engine-optimized spoken text while keeping an exact
     * index mapping back to the original display text for synchronized word highlighting.
     */
    fun prepareForTts(
        displayText: String,
        settings: AppSettings,
        userRules: List<PronunciationRule>,
        activeEnginePackage: String,
        rustCore: RustCore? = null,
    ): PreparedSpeechText {
        if (displayText.isEmpty()) {
            return PreparedSpeechText("", IntArray(1) { 0 })
        }

        val effectiveStressMode = resolveStressMode(settings.stressMode, activeEnginePackage)
        val userRuleMap = userRules
            .filter { it.enabled && it.word.isNotBlank() && it.replacement.isNotBlank() }
            .associateBy { stripStressMarks(it.word.trim()).lowercase(RU_LOCALE) }

        val out = StringBuilder(displayText.length + 16)
        val map = ArrayList<Int>(displayText.length + 16)

        val wordRegex = Regex("[\\p{IsCyrillic}\\u0301\\-]+")
        var cursor = 0

        for (match in wordRegex.findAll(displayText)) {
            val start = match.range.first
            val end = match.range.last + 1

            // Copy non-word gap verbatim
            for (i in cursor until start) {
                out.append(displayText[i])
                map.add(i)
            }

            val rawToken = match.value
            val cleanLower = stripStressMarks(rawToken).lowercase(RU_LOCALE)
            val userExplicitStress = hasStressMark(rawToken)

            val userRule = userRuleMap[cleanLower]
            var processed: String
            val isExplicitStressSource: Boolean

            when {
                userRule != null -> {
                    processed = preserveCase(stripStressMarks(rawToken), userRule.replacement.trim())
                    isExplicitStressSource = true
                }
                userExplicitStress -> {
                    processed = rawToken
                    isExplicitStressSource = true
                }
                else -> {
                    var candidate = rawToken
                    if (settings.builtInPoeticDictionary) {
                        val poetic = BUILTIN_POETIC_RULES[cleanLower]
                        if (poetic != null) candidate = preserveCase(candidate, poetic)
                    }
                    // Query full 900,000+ wordform Rust binary dictionary for words without explicit stress yet
                    if (settings.fullStressDictionaryEnabled &&
                        rustCore != null &&
                        rustCore.isNativeActive &&
                        !hasStressMark(candidate) &&
                        candidate.none { it == 'ё' || it == 'Ё' }
                    ) {
                        val nativeMode = when (effectiveStressMode) {
                            StressMode.UNICODE_ACUTE -> RustCore.MODE_UNICODE_ACUTE
                            StressMode.PLUS_BEFORE -> RustCore.MODE_PLUS_BEFORE
                            StressMode.PHONETIC_BOOST -> RustCore.MODE_PHONETIC_BOOST
                            StressMode.AUTO -> RustCore.MODE_YO_ONLY
                        }
                        candidate = rustCore.annotateText(candidate, nativeMode, applyYo = settings.autoYoEnabled)
                    } else if (settings.autoYoEnabled && !hasStressMark(candidate)) {
                        val yo = YO_DICTIONARY[cleanLower]
                        if (yo != null) candidate = preserveCase(rawToken, yo)
                    }
                    processed = candidate
                    isExplicitStressSource = false
                }
            }

            val formatted = formatStressMarksForEngine(
                word = processed,
                mode = effectiveStressMode,
                isExplicitStressSource = isExplicitStressSource,
                enginePackage = activeEnginePackage,
            )

            // Map every character of the formatted token proportionally back to [start, end)
            val origLen = (end - start).coerceAtLeast(1)
            val newLen = formatted.length.coerceAtLeast(1)
            for (k in formatted.indices) {
                out.append(formatted[k])
                val mappedPos = start + ((k * origLen) / newLen).coerceIn(0, origLen - 1)
                map.add(mappedPos)
            }
            cursor = end
        }

        for (i in cursor until displayText.length) {
            out.append(displayText[i])
            map.add(i)
        }
        map.add(displayText.length)

        return PreparedSpeechText(
            spokenText = out.toString(),
            spokenToDisplay = map.toIntArray(),
        )
    }

    private fun resolveStressMode(mode: StressMode, enginePackage: String): StressMode {
        if (mode != StressMode.AUTO) return mode
        val pkg = enginePackage.lowercase(Locale.ROOT)
        return when {
            pkg.contains("rhvoice") || pkg.contains("sherpa") || pkg.contains("silero") || pkg.contains("piper") ->
                StressMode.UNICODE_ACUTE
            else -> StressMode.AUTO
        }
    }

    private fun formatStressMarksForEngine(
        word: String,
        mode: StressMode,
        isExplicitStressSource: Boolean,
        enginePackage: String,
    ): String {
        if (!hasStressMark(word)) return word
        return when (mode) {
            StressMode.UNICODE_ACUTE -> word
            StressMode.PLUS_BEFORE -> {
                val sb = StringBuilder(word.length)
                var i = 0
                while (i < word.length) {
                    val ch = word[i]
                    if (i + 1 < word.length && word[i + 1] == COMBINING_ACUTE) {
                        sb.append('+')
                        sb.append(ch)
                        i += 2
                    } else if (ch != COMBINING_ACUTE) {
                        sb.append(ch)
                        i++
                    } else {
                        i++
                    }
                }
                sb.toString()
            }
            StressMode.PHONETIC_BOOST -> {
                toPhoneticBoost(word)
            }
            StressMode.AUTO -> {
                val pkg = enginePackage.lowercase(Locale.ROOT)
                val isGoogleOrSamsung = pkg.contains("google") || pkg.contains("samsung") || pkg.isBlank()
                if (isGoogleOrSamsung) {
                    // Google TTS often ignores U+0301 or stutters on it for dictionary words,
                    // while explicit user stress marks benefit from phonetic boost when needed.
                    if (isExplicitStressSource) word else stripStressMarks(word)
                } else {
                    word
                }
            }
        }
    }

    private fun preserveCase(source: String, target: String): String {
        if (source.isEmpty() || target.isEmpty()) return target
        val letters = source.filter { it.isLetter() }
        if (letters.isNotEmpty() && letters.all { it.isUpperCase() } && letters.length > 1) {
            return target.uppercase(RU_LOCALE)
        }
        if (source.first().isUpperCase()) {
            return target.replaceFirstChar { it.titlecase(RU_LOCALE) }
        }
        return target
    }

    // Curated unambiguous Russian ё-words commonly found in school poetry & prose
    private val YO_DICTIONARY: Map<String, String> = mapOf(
        "еще" to "ещё",
        "береза" to "берёза",
        "березы" to "берёзы",
        "березе" to "берёзе",
        "березу" to "берёзу",
        "березой" to "берёзой",
        "березою" to "берёзою",
        "березка" to "берёзка",
        "березки" to "берёзки",
        "звезды" to "звёзды",
        "звездный" to "звёздный",
        "звездной" to "звёздной",
        "звездным" to "звёздным",
        "звездные" to "звёздные",
        "темный" to "тёмный",
        "темная" to "тёмная",
        "темное" to "тёмное",
        "темные" to "тёмные",
        "темной" to "тёмной",
        "темном" to "тёмном",
        "темным" to "тёмным",
        "темных" to "тёмных",
        "темною" to "тёмною",
        "зеленый" to "зелёный",
        "зеленая" to "зелёная",
        "зеленое" to "зелёное",
        "зеленые" to "зелёные",
        "зеленой" to "зелёной",
        "зеленом" to "зелёном",
        "зеленым" to "зелёным",
        "зеленых" to "зелёных",
        "веселый" to "весёлый",
        "веселая" to "весёлая",
        "веселое" to "весёлое",
        "веселые" to "весёлые",
        "веселой" to "весёлой",
        "веселым" to "весёлым",
        "черный" to "чёрный",
        "черная" to "чёрная",
        "черное" to "чёрное",
        "черные" to "чёрные",
        "черной" to "чёрной",
        "черном" to "чёрном",
        "черным" to "чёрным",
        "черных" to "чёрных",
        "желтый" to "жёлтый",
        "желтая" to "жёлтая",
        "желтое" to "жёлтое",
        "желтые" to "жёлтые",
        "желтой" to "жёлтой",
        "желтым" to "жёлтым",
        "теплый" to "тёплый",
        "теплая" to "тёплая",
        "теплое" to "тёплое",
        "теплые" to "тёплые",
        "теплой" to "тёплой",
        "теплым" to "тёплым",
        "далекий" to "далёкий",
        "далекая" to "далёкая",
        "далекое" to "далёкое",
        "далекие" to "далёкие",
        "далекой" to "далёкой",
        "далеком" to "далёком",
        "далеким" to "далёким",
        "далеких" to "далёких",
        "далеко" to "далеко",
        "лед" to "лёд",
        "метель" to "метель",
        "шел" to "шёл",
        "пришел" to "пришёл",
        "ушел" to "ушёл",
        "прошел" to "прошёл",
        "нашел" to "нашёл",
        "пошел" to "пошёл",
        "вошел" to "вошёл",
        "вышел" to "вышел",
        "слезы" to "слёзы",
        "слез" to "слёз",
        "шепот" to "шёпот",
        "шепотом" to "шёпотом",
        "шелк" to "шёлк",
        "шелковый" to "шёлковый",
        "шелковой" to "шёлковой",
        "черт" to "чёрт",
        "челка" to "чёлка",
        "щеки" to "щёки",
        "щеку" to "щёку",
        "гнется" to "гнётся",
        "поет" to "поёт",
        "идет" to "идёт",
        "живет" to "живёт",
        "зовет" to "зовёт",
        "плывет" to "плывёт",
        "несет" to "несёт",
        "ведет" to "ведёт",
        "растет" to "растёт",
        "цветет" to "цветёт",
        "дает" to "даёт",
        "встает" to "встаёт",
        "льется" to "льётся",
        "бьется" to "бьётся",
        "вьется" to "вьётся",
        "несется" to "несётся",
        "смеется" to "смеётся",
        "грядет" to "грядёт",
        "придет" to "придёт",
        "уйдет" to "уйдёт",
        "найдет" to "найдёт",
        "пройдет" to "пройдёт",
        "умрет" to "умрёт",
        "замрет" to "замрёт",
        "блеснет" to "блеснёт",
        "вздохнет" to "вздохнёт",
        "уснет" to "уснёт",
        "проснется" to "проснётся",
        "вернется" to "вернётся",
        "улыбнется" to "улыбнётся",
        "коснется" to "коснётся",
        "мелькнет" to "мелькнёт",
        "сверкнет" to "сверкнёт",
        "огнем" to "огнём",
        "днем" to "днём",
        "вдвоем" to "вдвоём",
        "втроем" to "втроём",
        "своем" to "своём",
        "моем" to "моём",
        "твоем" to "твоём",
        "ручьем" to "ручьём",
        "копьем" to "копьём",
        "крыльем" to "крыльём",
        "ковер" to "ковёр",
        "костер" to "костёр",
        "шатер" to "шатёр",
        "орел" to "орёл",
        "осел" to "осёл",
        "козел" to "козёл",
        "ученый" to "учёный",
        "спасенный" to "спасённый",
        "плененный" to "пленённый",
        "рожденный" to "рождённый",
        "влюбленный" to "влюблённый",
        "смущенный" to "смущённый",
        "восхищенный" to "восхищённый",
        "озаренный" to "озарённый",
        "покрытый" to "покрытый",
        "принес" to "принёс",
        "унес" to "унёс",
        "понес" to "понёс",
        "зажег" to "зажёг",
        "сберег" to "сберёг",
        "теремок" to "теремок",
        "ребенок" to "ребёнок",
        "котенок" to "котёнок",
        "волчонок" to "волчонок",
        "челн" to "чёлн",
        "челнок" to "челнок",
        "клен" to "клён",
        "клены" to "клёны",
        "мед" to "мёд",
        "легок" to "лёгок",
        "легкий" to "лёгкий",
        "легкая" to "лёгкая",
        "легкое" to "лёгкое",
        "легкие" to "лёгкие",
        "легкой" to "лёгкой",
        "легким" to "лёгким",
        "мертвый" to "мёртвый",
        "мертвая" to "мёртвая",
        "мертвое" to "мёртвое",
        "мертвые" to "мёртвые",
        "твердый" to "твёрдый",
        "твердая" to "твёрдая",
        "твердое" to "твёрдое",
        "твердые" to "твёрдые",
        "серьезный" to "серьёзный",
        "вперед" to "вперёд",
        "наперед" to "наперёд",
        "поперек" to "поперёк",
        "наперекор" to "наперекор",
        "невдалеке" to "невдалеке",
        "елка" to "ёлка",
        "елки" to "ёлки",
        "елочка" to "ёлочка",
        "ежик" to "ёжик",
        "ерш" to "ёрш",
        "ее" to "её",
        "нее" to "неё",
        "свое" to "своё",
        "мое" to "моё",
        "твое" to "твоё",
    )

    // Built-in poetic stress & phonetic fixes for classic school literature
    private val BUILTIN_POETIC_RULES: Map<String, String> = mapOf(
        // Phonetic archaisms (works on EVERY TTS engine including Google TTS!)
        "скрыпит" to "скрипи\u0301т",
        "одинокой" to "одино\u0301кой",
        "счастия" to "сча\u0301стия",
        "счастие" to "сча\u0301стие",
        "вечор" to "вечо\u0301р",
        "негой" to "не\u0301гой",
        "звездою" to "звездо\u0301ю",
        "принакрылась" to "принакры\u0301лась",
        "сомкнуты" to "со\u0301мкнуты",
        "взоры" to "взо\u0301ры",
        "младой" to "младо\u0301й",
        "младая" to "млада\u0301я",
        "златой" to "злато\u0301й",
        "златая" to "злата\u0301я",
        "златые" to "златы\u0301е",
        "очи" to "о\u0301чи",
        "очей" to "оче\u0301й",
        "уста" to "уста\u0301",
        "чело" to "чело\u0301",
        "ланиты" to "лани\u0301ты",
        "персты" to "персты\u0301",
        "внемлет" to "вне\u0301млет",
        "мятежный" to "мяте\u0301жный",
        "каймой" to "каймо\u0301й",
        "бахромой" to "бахромо\u0301й",
        "серебром" to "серебро\u0301м",
        "лукоморья" to "лукомо\u0301рья",
        "неведомых" to "неве\u0301домых",
        "прихлынут" to "прихлы\u0301нут",
        "брега" to "брега\u0301",
        "чредой" to "чредо\u0301й",
        "витязей" to "ви\u0301тязей",
        "королевич" to "короле\u0301вич",
        "пленяет" to "пленя\u0301ет",
        "богатыря" to "богатыря\u0301",
        "темнице" to "темни\u0301це",
        "царевна" to "царе\u0301вна",
        "тужит" to "ту\u0301жит",
        "кощей" to "коще\u0301й",
        "кащей" to "коще\u0301й",
        "чахнет" to "ча\u0301хнет",
        "багряный" to "багря\u0301ный",
        "унылая" to "уны\u0301лая",
        "увяданье" to "увяда\u0301нье",
        "проглянет" to "прогля\u0301нет",
        "седого" to "седо\u0301го",
        "небесами" to "небеса\u0301ми",
        "коврами" to "ковра\u0301ми",
        "сидела" to "сиде\u0301ла",
        "желтела" to "желте\u0301ла",
        "носилась" to "носи\u0301лась",
        "злилась" to "зли\u0301лась",
        "чернеет" to "черне\u0301ет",
        "зеленеет" to "зелене\u0301ет",
        "блестит" to "блести\u0301т",
        "обсыпает" to "обсыпа\u0301ет",
        "обходя" to "обходя\u0301",
        "распустились" to "распусти\u0301лись",
        "снежною" to "сне\u0301жною",
        "пушистых" to "пуши\u0301стых",
        "сонной" to "со\u0301нной",
        "тишине" to "тишине\u0301",
    )
}
