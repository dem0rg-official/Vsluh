package com.vsluh.app.tts

import com.vsluh.app.RustCore
import com.vsluh.app.model.*

data class ProsodyClause(
    val displayStart: Int,
    val displayEnd: Int,
    val spokenText: String,
    val spokenToDisplay: IntArray,
    val speechRate: Float,
    val pitch: Float,
    val volume: Float,
    val trailingMicroPauseMs: Int,
)

data class LineProsodyPlan(
    val clauses: List<ProsodyClause>,
    val afterLinePauseMs: Int,
)

/**
 * Generates expressive intonation contours, punctuation-aware phrasing, caesura pauses,
 * stanza cadences, and smart enjambment pauses so classic offline TTS reads poetry
 * with genuine rhythm and emotion instead of flat monotone.
 */
object ProsodyEngine {

    private data class RawSlice(
        val start: Int,
        val end: Int,
        val text: String,
        val boundaryType: BoundaryType,
    )

    private enum class BoundaryType {
        NONE,
        DASH,
        SEMICOLON_OR_COLON,
        ELLIPSIS,
        EXCLAMATION,
        QUESTION,
        PERIOD,
        COMMA,
    }

    fun buildLinePlan(
        line: ParsedLine,
        settings: AppSettings,
        lineMood: LineMood,
        userRules: List<PronunciationRule>,
        activeEnginePackage: String,
        rustCore: RustCore? = null,
    ): LineProsodyPlan {
        val persona = settings.voicePersona
        val effectiveExpression = settings.expressionStyle
        val intensity = effectiveExpression.intensity

        val baseRate = (settings.speechRate * persona.rateMultiplier).coerceIn(0.45f, 2.1f)
        val basePitch = (settings.pitch * persona.pitchMultiplier).coerceIn(0.5f, 1.7f)

        // Subtle lyrical warmth bias in LYRIC mode
        val styleRateOffset = when (effectiveExpression) {
            ExpressionStyle.LYRIC -> -0.05f
            ExpressionStyle.THEATRICAL -> -0.03f
            else -> 0f
        }
        val stylePitchOffset = when (effectiveExpression) {
            ExpressionStyle.LYRIC -> -0.02f
            else -> 0f
        }

        // Musical stanza contour (avoids flat robotic line-after-line repetition)
        val stanzaRateDelta: Float
        val stanzaPitchDelta: Float
        if (intensity > 0f && line.stanzaSize > 1) {
            val pos = line.lineInStanza
            val last = line.stanzaSize - 1
            when {
                pos == last -> {
                    // Closing cadence of the stanza: gentle ritardando + resolving pitch drop
                    stanzaRateDelta = -0.06f * intensity
                    stanzaPitchDelta = -0.045f * intensity
                }
                pos == last - 1 && line.stanzaSize >= 3 -> {
                    // Penultimate build-up / climax anticipation
                    stanzaRateDelta = +0.015f * intensity
                    stanzaPitchDelta = +0.04f * intensity
                }
                pos == 0 -> {
                    // Opening of a stanza: fresh slight lift
                    stanzaRateDelta = 0f
                    stanzaPitchDelta = +0.025f * intensity
                }
                else -> {
                    // Subtle melodic alternation on inner lines
                    stanzaRateDelta = 0f
                    stanzaPitchDelta = if (pos % 2 == 1) +0.02f * intensity else -0.015f * intensity
                }
            }
        } else {
            stanzaRateDelta = 0f
            stanzaPitchDelta = 0f
        }

        // Split only on strong expressive boundaries (never chop on ordinary commas!)
        val slices = if (intensity > 0f) {
            splitExpressiveClauses(line.text)
        } else {
            listOf(RawSlice(0, line.text.length, line.text, detectEndingBoundary(line.text)))
        }

        val clauses = slices.mapIndexed { sliceIdx, slice ->
            val isLastSlice = sliceIdx == slices.lastIndex
            val punctRateDelta: Float
            val punctPitchDelta: Float
            var volume = lineMood.volume

            if (intensity > 0f) {
                when (slice.boundaryType) {
                    BoundaryType.EXCLAMATION -> {
                        punctRateDelta = -0.02f * intensity
                        punctPitchDelta = +0.065f * intensity
                        volume = (volume + 0.05f).coerceAtMost(1.0f)
                    }
                    BoundaryType.QUESTION -> {
                        punctRateDelta = -0.03f * intensity
                        punctPitchDelta = +0.06f * intensity
                    }
                    BoundaryType.ELLIPSIS -> {
                        punctRateDelta = -0.09f * intensity
                        punctPitchDelta = -0.05f * intensity
                        volume = (volume * 0.90f).coerceIn(0.65f, 1.0f)
                    }
                    BoundaryType.DASH -> {
                        punctRateDelta = -0.02f * intensity
                        punctPitchDelta = +0.025f * intensity
                    }
                    BoundaryType.SEMICOLON_OR_COLON -> {
                        punctRateDelta = -0.015f * intensity
                        punctPitchDelta = +0.015f * intensity
                    }
                    else -> {
                        punctRateDelta = 0f
                        punctPitchDelta = 0f
                    }
                }
            } else {
                punctRateDelta = 0f
                punctPitchDelta = 0f
            }

            // If a line had a dash split, give the second phrase a subtle expressive contrast
            val contrastPitch = if (!isLastSlice || slices.size == 1) 0f else (-0.02f * intensity)

            val finalRate = (baseRate + styleRateOffset + stanzaRateDelta + punctRateDelta + lineMood.rateDelta)
                .coerceIn(0.45f, 2.0f)
            val finalPitch = (basePitch + stylePitchOffset + stanzaPitchDelta + punctPitchDelta + contrastPitch + lineMood.pitchDelta)
                .coerceIn(0.55f, 1.65f)

            val microPauseMs = if (isLastSlice || intensity <= 0f) {
                0
            } else {
                val baseMicro = when (slice.boundaryType) {
                    BoundaryType.ELLIPSIS -> 340
                    BoundaryType.EXCLAMATION -> 260
                    BoundaryType.QUESTION -> 280
                    BoundaryType.DASH -> 210
                    BoundaryType.SEMICOLON_OR_COLON -> 190
                    else -> 120
                }
                (baseMicro * intensity.coerceAtMost(1.35f) / baseRate.coerceIn(0.65f, 1.5f)).toInt()
            }

            val prepared = PronunciationEngine.prepareForTts(
                displayText = slice.text,
                settings = settings,
                userRules = userRules,
                activeEnginePackage = activeEnginePackage,
                rustCore = rustCore,
            )

            ProsodyClause(
                displayStart = slice.start,
                displayEnd = slice.end,
                spokenText = prepared.spokenText,
                spokenToDisplay = prepared.spokenToDisplay,
                speechRate = finalRate,
                pitch = finalPitch,
                volume = volume,
                trailingMicroPauseMs = microPauseMs,
            )
        }

        val afterLinePause = computeAfterLinePauseMs(line, settings)
        return LineProsodyPlan(clauses = clauses, afterLinePauseMs = afterLinePause)
    }

    private fun computeAfterLinePauseMs(line: ParsedLine, settings: AppSettings): Int {
        return when (settings.readingMode) {
            ReadingMode.MANUAL_STEP -> 0
            ReadingMode.LINE_BY_LINE -> {
                val base = settings.lineRepeatPauseMs
                if (line.isStanzaEnd) maxOf(base, settings.stanzaPauseMs) else base
            }
            ReadingMode.CONTINUOUS -> {
                val base = if (line.isStanzaEnd) settings.stanzaPauseMs else settings.linePauseMs
                if (!settings.smartPunctuationPauses || base == 0) return base

                val ending = detectEndingBoundary(line.text)
                if (line.isStanzaEnd) {
                    when (ending) {
                        BoundaryType.ELLIPSIS -> (base * 1.25f).toInt()
                        BoundaryType.EXCLAMATION, BoundaryType.QUESTION -> (base * 1.12f).toInt()
                        else -> base
                    }
                } else {
                    // Enjambment awareness: flow smoothly when a poetic line has no end punctuation!
                    when (ending) {
                        BoundaryType.NONE -> (base * 0.35f).toInt()
                        BoundaryType.COMMA -> (base * 0.72f).toInt()
                        BoundaryType.SEMICOLON_OR_COLON, BoundaryType.DASH -> (base * 0.90f).toInt()
                        BoundaryType.PERIOD -> (base * 1.12f).toInt()
                        BoundaryType.EXCLAMATION, BoundaryType.QUESTION -> (base * 1.18f).toInt()
                        BoundaryType.ELLIPSIS -> (base * 1.40f).toInt()
                    }
                }
            }
        }
    }

    /**
     * Splits a single line into expressive sub-clauses ONLY on strong dramatic punctuation
     * inside the line (!, ?, ..., —, ;, :) while keeping ordinary commas intact for natural flow.
     */
    private fun splitExpressiveClauses(text: String): List<RawSlice> {
        val result = mutableListOf<RawSlice>()
        val boundaryRegex = Regex("(\\.{3}|…|[!?]+|—|\\s-\\s|[;:])")

        var cursor = 0
        for (match in boundaryRegex.findAll(text)) {
            val tokenEnd = match.range.last + 1
            val remainingAfter = text.substring(tokenEnd).trim()
            val candidate = text.substring(cursor, tokenEnd).trim()

            // Only split if both sides contain real words (at least 2 letters)
            val leftHasWords = candidate.count { it.isLetter() } >= 2
            val rightHasWords = remainingAfter.count { it.isLetter() } >= 2

            if (leftHasWords && rightHasWords) {
                val trimmedStart = findTrimmedStart(text, cursor, tokenEnd)
                val trimmedEnd = findTrimmedEnd(text, cursor, tokenEnd)
                val sliceText = text.substring(trimmedStart, trimmedEnd)
                result.add(
                    RawSlice(
                        start = trimmedStart,
                        end = trimmedEnd,
                        text = sliceText,
                        boundaryType = classifySymbol(match.value),
                    )
                )
                cursor = tokenEnd
            }
        }

        if (cursor < text.length) {
            val trimmedStart = findTrimmedStart(text, cursor, text.length)
            val trimmedEnd = findTrimmedEnd(text, cursor, text.length)
            if (trimmedStart < trimmedEnd) {
                val sliceText = text.substring(trimmedStart, trimmedEnd)
                result.add(
                    RawSlice(
                        start = trimmedStart,
                        end = trimmedEnd,
                        text = sliceText,
                        boundaryType = detectEndingBoundary(sliceText),
                    )
                )
            }
        }

        if (result.isEmpty()) {
            result.add(RawSlice(0, text.length, text, detectEndingBoundary(text)))
        }
        return result
    }

    private fun findTrimmedStart(text: String, from: Int, to: Int): Int {
        var i = from
        while (i < to && text[i].isWhitespace()) i++
        return i
    }

    private fun findTrimmedEnd(text: String, from: Int, to: Int): Int {
        var i = to
        while (i > from && text[i - 1].isWhitespace()) i--
        return i
    }

    private fun classifySymbol(symbol: String): BoundaryType {
        val s = symbol.trim()
        return when {
            s.contains("...") || s.contains('…') -> BoundaryType.ELLIPSIS
            s.contains('!') -> BoundaryType.EXCLAMATION
            s.contains('?') -> BoundaryType.QUESTION
            s.contains('—') || s == "-" -> BoundaryType.DASH
            s.contains(';') || s.contains(':') -> BoundaryType.SEMICOLON_OR_COLON
            else -> BoundaryType.NONE
        }
    }

    private fun detectEndingBoundary(text: String): BoundaryType {
        val trimmed = text.trimEnd().trimEnd('»', '"', '\'', ')')
        return when {
            trimmed.endsWith("...") || trimmed.endsWith('…') -> BoundaryType.ELLIPSIS
            trimmed.endsWith("!..") || trimmed.endsWith("?..") -> BoundaryType.ELLIPSIS
            trimmed.endsWith('!') -> BoundaryType.EXCLAMATION
            trimmed.endsWith('?') -> BoundaryType.QUESTION
            trimmed.endsWith('.') -> BoundaryType.PERIOD
            trimmed.endsWith(';') || trimmed.endsWith(':') -> BoundaryType.SEMICOLON_OR_COLON
            trimmed.endsWith('—') || trimmed.endsWith('-') -> BoundaryType.DASH
            trimmed.endsWith(',') -> BoundaryType.COMMA
            else -> BoundaryType.NONE
        }
    }
}
