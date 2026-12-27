package com.vsluh.app.ui.screens

import android.content.Intent
import androidx.compose.animation.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vsluh.app.model.*
import com.vsluh.app.tts.*
import com.vsluh.app.ui.components.*
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.launch
import java.util.Locale

private sealed interface PrompterRowItem {
    data class StanzaHeader(val stanzaIndex: Int) : PrompterRowItem
    data class LineRow(val line: ParsedLine) : PrompterRowItem
}

@Composable
fun PrompterScreen(
    document: TextDocument,
    autoStart: Boolean,
    ttsController: TtsController,
    ttsState: TtsUiState,
    pronunciationRules: List<PronunciationRule>,
    onUpdateSettings: (AppSettings) -> Unit,
    onSaveLastLine: (Int) -> Unit,
    onUpdateLineMood: (Int, LineMood) -> Unit,
    onSavePronunciationRule: (word: String, replacement: String) -> Unit,
    onEditDocument: () -> Unit,
    onOpenSettings: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val settings = LocalAppSettings.current
    val haptic = rememberHapticTrigger()
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    val parsed = remember(document.body) { parsePoemText(document.body) }
    val rowItems = remember(parsed) {
        buildList<PrompterRowItem> {
            parsed.stanzas.forEachIndexed { stanzaIdx, lines ->
                if (parsed.stanzas.size > 1) {
                    add(PrompterRowItem.StanzaHeader(stanzaIdx))
                }
                lines.forEach { add(PrompterRowItem.LineRow(it)) }
            }
        }
    }
    val lineIndexToRowIndex = remember(rowItems) {
        buildMap<Int, Int> {
            rowItems.forEachIndexed { rowIdx, item ->
                if (item is PrompterRowItem.LineRow) {
                    put(item.line.index, rowIdx)
                }
            }
        }
    }

    var showQuickTuning by remember { mutableStateOf(false) }
    var exportResult by remember { mutableStateOf<ExportResult?>(null) }
    var lineEditorTarget by remember { mutableStateOf<ParsedLine?>(null) }
    var didAutoStart by remember(document.id) { mutableStateOf(false) }

    val listState = rememberLazyListState()
    val prompterHaze = remember { HazeState() }

    // Keep controller synced with line moods of this document
    LaunchedEffect(document.lineMoods) {
        ttsController.updateLineMoods(document.lineMoods)
    }

    // Initialize position or auto-start on open
    LaunchedEffect(document.id, parsed.lineCount) {
        val initialLine = document.lastLineIndex.coerceIn(0, (parsed.lineCount - 1).coerceAtLeast(0))
        ttsController.setCurrentLineIndexQuietly(initialLine)
        if (autoStart && !didAutoStart && parsed.lineCount > 0 && ttsState.status == TtsStatus.READY) {
            didAutoStart = true
            ttsController.startPlayback(parsed, startIndex = 0, withCountdown = true, lineMoods = document.lineMoods)
        }
    }

    LaunchedEffect(ttsState.currentLineIndex) {
        if (parsed.lineCount > 0) {
            onSaveLastLine(ttsState.currentLineIndex)
        }
    }

    // Smooth auto-scroll keeping the active line near the vertical sweet spot
    LaunchedEffect(ttsState.currentLineIndex, ttsState.playbackState) {
        val rowIdx = lineIndexToRowIndex[ttsState.currentLineIndex] ?: return@LaunchedEffect
        val viewportHeight = listState.layoutInfo.viewportSize.height
        val offset = if (viewportHeight > 0) -(viewportHeight / 4) else -180
        listState.animateScrollToItem(index = rowIdx, scrollOffset = offset)
    }

    DisposableEffect(document.id) {
        onDispose {
            ttsController.stop(resetIndex = false)
        }
    }

    val isActivePlayback = ttsState.playbackState == PlaybackState.SPEAKING ||
        ttsState.playbackState == PlaybackState.PAUSED_BETWEEN_LINES ||
        ttsState.playbackState == PlaybackState.COUNTDOWN

    val activeLine = parsed.lines.getOrNull(ttsState.currentLineIndex)
    val activeStanzaIdx = activeLine?.stanzaIndex ?: 0

    Scaffold(
        containerColor = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onBackground,
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.padding(bottom = 148.dp),
            )
        },
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            if (parsed.lines.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize().hazeSource(prompterHaze),
                    contentAlignment = Alignment.Center,
                ) {
                    FrostedGlassSurface(
                        shape = MaterialTheme.shapes.extraLarge,
                        modifier = Modifier.padding(24.dp),
                    ) {
                        Column(
                            modifier = Modifier.padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text("Текст пуст", style = MaterialTheme.typography.titleLarge)
                            Button(onClick = onEditDocument, shape = CircleShape) {
                                Text("Добавить текст")
                            }
                        }
                    }
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .hazeSource(prompterHaze),
                    contentPadding = PaddingValues(
                        start = 14.dp,
                        end = 14.dp,
                        top = 104.dp,
                        bottom = if (showQuickTuning) 420.dp else 220.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (ttsState.status != TtsStatus.READY && ttsState.status != TtsStatus.INITIALIZING) {
                        item(key = "prompter_tts_warn") {
                            TtsWarningBanner(
                                status = ttsState.status,
                                message = ttsState.statusMessage,
                                onRefresh = { ttsController.refreshEngine() },
                                modifier = Modifier.padding(bottom = 8.dp),
                            )
                        }
                    }

                    item(key = "stress_tip_hint") {
                        Text(
                            text = "Удерживайте любую строку, чтобы поправить ударение или интонацию",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                        )
                    }

                    itemsIndexed(
                        items = rowItems,
                        key = { _, item ->
                            when (item) {
                                is PrompterRowItem.StanzaHeader -> "stanza_${item.stanzaIndex}"
                                is PrompterRowItem.LineRow -> "line_${item.line.index}"
                            }
                        },
                    ) { _, item ->
                        when (item) {
                            is PrompterRowItem.StanzaHeader -> {
                                val isLoopingThisStanza =
                                    settings.repeatMode == RepeatMode.STANZA && item.stanzaIndex == activeStanzaIdx
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = if (item.stanzaIndex == 0) 2.dp else 16.dp, bottom = 2.dp),
                                    horizontalArrangement = Arrangement.Center,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    StatusPill(
                                        text = if (isLoopingThisStanza) {
                                            "Строфа ${item.stanzaIndex + 1} · повтор"
                                        } else {
                                            "Строфа ${item.stanzaIndex + 1}"
                                        },
                                        containerColor = if (isLoopingThisStanza) {
                                            MaterialTheme.colorScheme.tertiaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.72f)
                                        },
                                        contentColor = if (isLoopingThisStanza) {
                                            MaterialTheme.colorScheme.onTertiaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                }
                            }

                            is PrompterRowItem.LineRow -> {
                                val line = item.line
                                val isCurrent = line.index == ttsState.currentLineIndex
                                val isSpeakingThis = isCurrent && ttsState.playbackState == PlaybackState.SPEAKING
                                val isPausingAfterThis = isCurrent && ttsState.playbackState == PlaybackState.PAUSED_BETWEEN_LINES
                                val isWaitingManual = isCurrent && ttsState.playbackState == PlaybackState.WAITING_MANUAL_STEP
                                val mood = document.lineMoods[line.index] ?: LineMood.AUTO

                                PrompterLineCard(
                                    line = line,
                                    lineMood = mood,
                                    fontSizeSp = settings.prompterFontSizeSp,
                                    isCurrent = isCurrent,
                                    isSpeaking = isSpeakingThis,
                                    isPlaybackRunning = isActivePlayback,
                                    wordRange = if (isSpeakingThis && settings.highlightWords) ttsState.activeWordRange else null,
                                    pauseProgress = if (isPausingAfterThis) ttsState.pauseProgress else null,
                                    pauseHint = if (isPausingAfterThis || isWaitingManual) ttsState.pauseHint else "",
                                    isWaitingManual = isWaitingManual,
                                    onTapLine = {
                                        haptic()
                                        ttsController.selectLine(parsed, line.index, autoPlay = true)
                                    },
                                    onLongPressLine = {
                                        haptic()
                                        ttsController.pause()
                                        lineEditorTarget = line
                                    },
                                    onManualRepeat = {
                                        haptic()
                                        ttsController.repeatCurrentLine(parsed)
                                    },
                                    onManualNext = {
                                        haptic()
                                        ttsController.stepNext(parsed)
                                    },
                                )
                            }
                        }
                    }
                }
            }

            // Floating Frosted Glass Top Bar
            FrostedGlassSurface(
                shape = RoundedCornerShape(24.dp),
                alpha = 0.80f,
                hazeOverride = prompterHaze,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        FilledTonalIconButton(
                            onClick = {
                                haptic()
                                onBack()
                            },
                            modifier = Modifier.size(38.dp),
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Назад")
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = document.title.ifBlank { "Без названия" },
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = buildString {
                                    if (parsed.lineCount > 0) {
                                        append("Строка ${(ttsState.currentLineIndex + 1).coerceAtMost(parsed.lineCount)} / ${parsed.lineCount}")
                                    }
                                    if (settings.voicePersona != VoicePersona.NATURAL) {
                                        if (isNotEmpty()) append(" · ")
                                        append(settings.voicePersona.label)
                                    } else if (document.author.isNotBlank()) {
                                        if (isNotEmpty()) append(" · ")
                                        append(document.author)
                                    }
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        IconButton(
                            onClick = {
                                haptic()
                                activeLine?.let {
                                    ttsController.pause()
                                    lineEditorTarget = it
                                }
                            },
                            enabled = activeLine != null,
                            modifier = Modifier.size(36.dp),
                        ) {
                            Icon(Icons.Rounded.Spellcheck, "Ударения и интонация строки", modifier = Modifier.size(20.dp))
                        }
                        IconButton(
                            onClick = {
                                haptic()
                                scope.launch {
                                    val res = ttsController.exportDocumentToWav(document, parsed)
                                    res.onSuccess { exportResult = it }
                                        .onFailure { err ->
                                            snackbarHostState.showSnackbar("Ошибка экспорта WAV: ${err.message}")
                                        }
                                }
                            },
                            enabled = !ttsState.isExporting && parsed.lineCount > 0 && ttsState.status == TtsStatus.READY,
                            modifier = Modifier.size(36.dp),
                        ) {
                            Icon(Icons.Rounded.AudioFile, "Сохранить в WAV", modifier = Modifier.size(20.dp))
                        }
                        IconButton(
                            onClick = {
                                haptic()
                                onEditDocument()
                            },
                            modifier = Modifier.size(36.dp),
                        ) {
                            Icon(Icons.Rounded.Edit, "Редактировать текст", modifier = Modifier.size(19.dp))
                        }
                        IconButton(
                            onClick = {
                                haptic()
                                onOpenSettings()
                            },
                            modifier = Modifier.size(36.dp),
                        ) {
                            Icon(Icons.Rounded.Settings, "Настройки", modifier = Modifier.size(19.dp))
                        }
                    }
                }
            }

            // Countdown Overlay (3... 2... 1...)
            AnimatedVisibility(
                visible = ttsState.playbackState == PlaybackState.COUNTDOWN && ttsState.countdownRemaining > 0,
                enter = fadeIn(tween(150)) + scaleIn(initialScale = 0.85f),
                exit = fadeOut(tween(150)) + scaleOut(targetScale = 0.9f),
                modifier = Modifier.align(Alignment.Center),
            ) {
                FrostedGlassSurface(
                    shape = RoundedCornerShape(34.dp),
                    alpha = 0.86f,
                    hazeOverride = prompterHaze,
                    modifier = Modifier.padding(24.dp),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 36.dp, vertical = 26.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "Приготовьтесь...",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = ttsState.countdownRemaining.toString(),
                            fontSize = 64.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        TextButton(
                            onClick = {
                                haptic()
                                ttsController.stop(resetIndex = false)
                            },
                        ) {
                            Text("Отмена")
                        }
                    }
                }
            }

            // Floating Frosted Glass Bottom Playback & Expressiveness Dock
            FrostedGlassSurface(
                shape = RoundedCornerShape(28.dp),
                alpha = 0.84f,
                hazeOverride = prompterHaze,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    // Expandable Quick Tuning Panel: Persona, Font Size, Speed, Pitch
                    AnimatedVisibility(visible = showQuickTuning) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text("Амплуа чтеца", style = MaterialTheme.typography.labelLarge)
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                            ) {
                                VoicePersona.entries.forEach { persona ->
                                    FilterChip(
                                        selected = settings.voicePersona == persona,
                                        onClick = {
                                            haptic()
                                            val nextExpr = persona.preferredExpression ?: settings.expressionStyle
                                            onUpdateSettings(
                                                settings.copy(
                                                    voicePersona = persona,
                                                    expressionStyle = nextExpr,
                                                )
                                            )
                                        },
                                        label = { Text(persona.label, maxLines = 1, softWrap = false) },
                                    )
                                }
                            }

                            // Font size row
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("Размер шрифта", style = MaterialTheme.typography.labelLarge)
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    FilledTonalIconButton(
                                        onClick = {
                                            haptic()
                                            onUpdateSettings(
                                                settings.copy(
                                                    prompterFontSizeSp = (settings.prompterFontSizeSp - 2).coerceAtLeast(16)
                                                )
                                            )
                                        },
                                        modifier = Modifier.size(30.dp),
                                    ) {
                                        Icon(Icons.Rounded.TextDecrease, "Уменьшить шрифт", modifier = Modifier.size(16.dp))
                                    }
                                    StatusPill("${settings.prompterFontSizeSp} sp")
                                    FilledTonalIconButton(
                                        onClick = {
                                            haptic()
                                            onUpdateSettings(
                                                settings.copy(
                                                    prompterFontSizeSp = (settings.prompterFontSizeSp + 2).coerceAtMost(44)
                                                )
                                            )
                                        },
                                        modifier = Modifier.size(30.dp),
                                    ) {
                                        Icon(Icons.Rounded.TextIncrease, "Увеличить шрифт", modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                            Slider(
                                value = settings.prompterFontSizeSp.toFloat(),
                                onValueChange = { onUpdateSettings(settings.copy(prompterFontSizeSp = it.toInt())) },
                                valueRange = 16f..44f,
                            )

                            // Speech rate row
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("Скорость речи", style = MaterialTheme.typography.labelLarge)
                                StatusPill("${String.format("%.2f", settings.speechRate)}x")
                            }
                            Slider(
                                value = settings.speechRate,
                                onValueChange = {
                                    val snapped = (it * 20f).toInt() / 20f
                                    onUpdateSettings(settings.copy(speechRate = snapped.coerceIn(0.5f, 2.0f)))
                                },
                                valueRange = 0.5f..2.0f,
                            )
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                        }
                    }

                    // Mode chips row: Expression, Reading Mode, Repeat, Quick Tuning
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // Cycle Expression Style
                        FilterChip(
                            selected = settings.expressionStyle != ExpressionStyle.CALM,
                            onClick = {
                                haptic()
                                val styles = ExpressionStyle.entries
                                val next = styles[(styles.indexOf(settings.expressionStyle) + 1) % styles.size]
                                onUpdateSettings(settings.copy(expressionStyle = next))
                            },
                            leadingIcon = {
                                Icon(Icons.Rounded.AutoAwesome, null, modifier = Modifier.size(16.dp))
                            },
                            label = { Text(settings.expressionStyle.shortLabel, maxLines = 1, softWrap = false) },
                        )

                        // Cycle Reading Mode
                        FilterChip(
                            selected = settings.readingMode != ReadingMode.CONTINUOUS,
                            onClick = {
                                haptic()
                                val next = when (settings.readingMode) {
                                    ReadingMode.CONTINUOUS -> ReadingMode.LINE_BY_LINE
                                    ReadingMode.LINE_BY_LINE -> ReadingMode.MANUAL_STEP
                                    ReadingMode.MANUAL_STEP -> ReadingMode.CONTINUOUS
                                }
                                onUpdateSettings(settings.copy(readingMode = next))
                            },
                            leadingIcon = {
                                Icon(
                                    when (settings.readingMode) {
                                        ReadingMode.CONTINUOUS -> Icons.Rounded.GraphicEq
                                        ReadingMode.LINE_BY_LINE -> Icons.Rounded.RecordVoiceOver
                                        ReadingMode.MANUAL_STEP -> Icons.Rounded.TouchApp
                                    },
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                            },
                            label = { Text(settings.readingMode.shortLabel, maxLines = 1, softWrap = false) },
                        )

                        // Cycle Repeat Mode
                        FilterChip(
                            selected = settings.repeatMode != RepeatMode.NONE,
                            onClick = {
                                haptic()
                                val entries = RepeatMode.entries
                                val next = entries[(entries.indexOf(settings.repeatMode) + 1) % entries.size]
                                onUpdateSettings(settings.copy(repeatMode = next))
                            },
                            leadingIcon = {
                                Icon(
                                    if (settings.repeatMode == RepeatMode.LINE) Icons.Rounded.RepeatOne else Icons.Rounded.Repeat,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                            },
                            label = { Text(settings.repeatMode.shortLabel, maxLines = 1, softWrap = false) },
                        )

                        // Quick Tuning chip (Persona + Speed + Font)
                        FilterChip(
                            selected = showQuickTuning,
                            onClick = {
                                haptic()
                                showQuickTuning = !showQuickTuning
                            },
                            leadingIcon = {
                                Icon(Icons.Rounded.Tune, null, modifier = Modifier.size(16.dp))
                            },
                            label = {
                                Text(
                                    "${String.format("%.2f", settings.speechRate)}x · ${settings.prompterFontSizeSp}sp",
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            },
                        )
                    }

                    // Transport Controls
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val prevInt = remember { MutableInteractionSource() }
                        FilledTonalIconButton(
                            onClick = {
                                haptic()
                                ttsController.stepPrevious(parsed)
                            },
                            interactionSource = prevInt,
                            modifier = Modifier.size(44.dp).springPressScale(prevInt),
                            enabled = parsed.lineCount > 0,
                        ) {
                            Icon(Icons.Rounded.SkipPrevious, "Предыдущая строка")
                        }

                        val repInt = remember { MutableInteractionSource() }
                        FilledTonalIconButton(
                            onClick = {
                                haptic()
                                ttsController.repeatCurrentLine(parsed)
                            },
                            interactionSource = repInt,
                            modifier = Modifier.size(44.dp).springPressScale(repInt),
                            enabled = parsed.lineCount > 0,
                        ) {
                            Icon(Icons.Rounded.Replay, "Повторить строку")
                        }

                        val playInt = remember { MutableInteractionSource() }
                        FilledIconButton(
                            onClick = {
                                haptic()
                                when (ttsState.playbackState) {
                                    PlaybackState.SPEAKING,
                                    PlaybackState.PAUSED_BETWEEN_LINES,
                                    PlaybackState.COUNTDOWN -> ttsController.pause()

                                    PlaybackState.PAUSED -> ttsController.resume(parsed)

                                    PlaybackState.WAITING_MANUAL_STEP -> ttsController.stepNext(parsed)

                                    PlaybackState.IDLE -> ttsController.startPlayback(
                                        parsed = parsed,
                                        startIndex = ttsState.currentLineIndex,
                                        withCountdown = true,
                                        lineMoods = document.lineMoods,
                                    )
                                }
                            },
                            interactionSource = playInt,
                            shape = CircleShape,
                            modifier = Modifier
                                .size(58.dp)
                                .springPressScale(playInt, pressedScale = 0.92f),
                            enabled = parsed.lineCount > 0 && ttsState.status != TtsStatus.NO_ENGINE,
                        ) {
                            Icon(
                                imageVector = if (isActivePlayback) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                contentDescription = if (isActivePlayback) "Пауза" else "Старт",
                                modifier = Modifier.size(30.dp),
                            )
                        }

                        val stopInt = remember { MutableInteractionSource() }
                        FilledTonalIconButton(
                            onClick = {
                                haptic()
                                ttsController.stop(resetIndex = true)
                            },
                            interactionSource = stopInt,
                            modifier = Modifier.size(44.dp).springPressScale(stopInt),
                            enabled = parsed.lineCount > 0,
                        ) {
                            Icon(Icons.Rounded.Stop, "Стоп и в начало")
                        }

                        val nextInt = remember { MutableInteractionSource() }
                        FilledTonalIconButton(
                            onClick = {
                                haptic()
                                ttsController.stepNext(parsed)
                            },
                            interactionSource = nextInt,
                            modifier = Modifier.size(44.dp).springPressScale(nextInt),
                            enabled = parsed.lineCount > 0,
                        ) {
                            Icon(Icons.Rounded.SkipNext, "Следующая строка")
                        }
                    }
                }
            }
        }
    }

    // Interactive Line Stress & Intonation Editor Dialog
    lineEditorTarget?.let { targetLine ->
        LineStressAndMoodDialog(
            line = targetLine,
            currentMood = document.lineMoods[targetLine.index] ?: LineMood.AUTO,
            existingRules = pronunciationRules,
            onPreviewText = { text -> ttsController.speakPreview(text, bypassRules = true) },
            onPreviewFullLine = { ttsController.speakPreview(targetLine.text, bypassRules = false) },
            onSelectMood = { mood ->
                onUpdateLineMood(targetLine.index, mood)
            },
            onSaveWordRule = { word, replacement ->
                onSavePronunciationRule(word, replacement)
                scope.launch {
                    snackbarHostState.showSnackbar("Сохранено: $word → $replacement")
                }
            },
            onDismiss = { lineEditorTarget = null },
        )
    }

    // Exporting WAV Progress Dialog
    if (ttsState.isExporting) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Экспорт озвучки в WAV") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        ttsState.exportStatusText.ifBlank { "Синтез речи..." },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    LinearProgressIndicator(
                        progress = { ttsState.exportProgress },
                        modifier = Modifier.fillMaxWidth().clip(CircleShape),
                    )
                }
            },
            confirmButton = {},
        )
    }

    // Export Completed Dialog
    exportResult?.let { saved ->
        AlertDialog(
            onDismissRequest = { exportResult = null },
            icon = { Icon(Icons.Rounded.CheckCircle, null, tint = MaterialTheme.colorScheme.primary) },
            title = { Text("Аудиофайл сохранён") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Файл создан офлайн с учётом выразительности и ударений:")
                    Text(
                        saved.displayPath,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val playIntent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(saved.uri, "audio/wav")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        runCatching { context.startActivity(Intent.createChooser(playIntent, "Открыть аудиофайл")) }
                        exportResult = null
                    },
                ) {
                    Text("Открыть")
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        onClick = {
                            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                type = "audio/wav"
                                putExtra(Intent.EXTRA_STREAM, saved.uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            runCatching { context.startActivity(Intent.createChooser(shareIntent, "Поделиться WAV")) }
                        },
                    ) {
                        Text("Поделиться")
                    }
                    TextButton(onClick = { exportResult = null }) {
                        Text("Закрыть")
                    }
                }
            },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PrompterLineCard(
    line: ParsedLine,
    lineMood: LineMood,
    fontSizeSp: Int,
    isCurrent: Boolean,
    isSpeaking: Boolean,
    isPlaybackRunning: Boolean,
    wordRange: IntRange?,
    pauseProgress: Float?,
    pauseHint: String,
    isWaitingManual: Boolean,
    onTapLine: () -> Unit,
    onLongPressLine: () -> Unit,
    onManualRepeat: () -> Unit,
    onManualNext: () -> Unit,
) {
    val scale by animateFloatAsState(
        targetValue = if (isCurrent) 1.015f else 1f,
        animationSpec = spring(stiffness = 380f),
        label = "lineScale",
    )

    val containerColor = when {
        isCurrent -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.78f)
        else -> Color.Transparent
    }
    val border = if (isCurrent) {
        BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.55f))
    } else null

    val textColor = when {
        isCurrent -> MaterialTheme.colorScheme.onPrimaryContainer
        isPlaybackRunning -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.44f)
        else -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.80f)
    }

    val wordHighlightBg = MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)
    val wordHighlightFg = MaterialTheme.colorScheme.primary

    val annotatedText = remember(line.text, wordRange, isSpeaking, wordHighlightBg, wordHighlightFg) {
        buildAnnotatedString {
            append(line.text)
            if (isSpeaking && wordRange != null && !wordRange.isEmpty()) {
                val start = wordRange.first.coerceIn(0, line.text.length)
                val end = (wordRange.last + 1).coerceIn(start, line.text.length)
                if (end > start) {
                    addStyle(
                        style = SpanStyle(
                            background = wordHighlightBg,
                            color = wordHighlightFg,
                            fontWeight = FontWeight.ExtraBold,
                        ),
                        start = start,
                        end = end,
                    )
                }
            }
        }
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer(scaleX = scale, scaleY = scale)
            .clip(MaterialTheme.shapes.large)
            .combinedClickable(
                onClick = onTapLine,
                onLongClick = onLongPressLine,
            ),
        shape = MaterialTheme.shapes.large,
        color = containerColor,
        border = border,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = if (isCurrent) 14.dp else 9.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (lineMood != LineMood.AUTO) {
                StatusPill(
                    text = lineMood.shortLabel,
                    containerColor = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.85f),
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                )
            }

            Text(
                text = annotatedText,
                fontSize = fontSizeSp.sp,
                lineHeight = (fontSizeSp * 1.38f).sp,
                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                color = textColor,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )

            if (pauseProgress != null) {
                Column(
                    modifier = Modifier.fillMaxWidth(0.75f),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (pauseHint.isNotBlank()) {
                        Text(
                            text = pauseHint,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    LinearProgressIndicator(
                        progress = { pauseProgress },
                        modifier = Modifier.fillMaxWidth().height(5.dp).clip(CircleShape),
                    )
                }
            }

            if (isWaitingManual) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FilledTonalButton(
                        onClick = onManualRepeat,
                        shape = CircleShape,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    ) {
                        Icon(Icons.Rounded.Replay, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(5.dp))
                        Text("Повторить", maxLines = 1, softWrap = false)
                    }
                    Button(
                        onClick = onManualNext,
                        shape = CircleShape,
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                    ) {
                        Text("Дальше", maxLines = 1, softWrap = false)
                        Spacer(Modifier.width(5.dp))
                        Icon(Icons.AutoMirrored.Rounded.ArrowForward, null, modifier = Modifier.size(16.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun LineStressAndMoodDialog(
    line: ParsedLine,
    currentMood: LineMood,
    existingRules: List<PronunciationRule>,
    onPreviewText: (String) -> Unit,
    onPreviewFullLine: () -> Unit,
    onSelectMood: (LineMood) -> Unit,
    onSaveWordRule: (word: String, replacement: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val words = remember(line.text) {
        Regex("[\\p{IsCyrillic}\\u0301\\-]+")
            .findAll(line.text)
            .map { PronunciationEngine.stripStressMarks(it.value) }
            .filter { it.length >= 2 }
            .distinctBy { it.lowercase(Locale("ru")) }
            .toList()
    }

    var selectedWord by remember(words) { mutableStateOf(words.firstOrNull().orEmpty()) }
    var replacement by remember(selectedWord, existingRules) {
        val existing = existingRules.firstOrNull {
            PronunciationEngine.stripStressMarks(it.word).equals(selectedWord, ignoreCase = true)
        }?.replacement
        mutableStateOf(existing ?: selectedWord)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Интонация и ударения") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "«${line.text}»",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )

                // 1. Line Mood selector
                Text("Выразительность этой строки", style = MaterialTheme.typography.labelLarge)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                ) {
                    LineMood.entries.forEach { mood ->
                        FilterChip(
                            selected = currentMood == mood,
                            onClick = { onSelectMood(mood) },
                            label = { Text(mood.shortLabel, maxLines = 1, softWrap = false) },
                        )
                    }
                }

                HorizontalDivider()

                // 2. Interactive word stress editor
                if (words.isNotEmpty()) {
                    Text("Выберите слово для ударения", style = MaterialTheme.typography.labelLarge)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                    ) {
                        words.forEach { w ->
                            val hasRule = existingRules.any {
                                PronunciationEngine.stripStressMarks(it.word).equals(w, ignoreCase = true)
                            }
                            FilterChip(
                                selected = selectedWord.equals(w, ignoreCase = true),
                                onClick = { selectedWord = w },
                                label = {
                                    Text(
                                        if (hasRule) "$w ✓" else w,
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                },
                            )
                        }
                    }

                    if (selectedWord.isNotBlank()) {
                        Text(
                            "Нажмите на ударную гласную:",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                        ) {
                            selectedWord.forEachIndexed { idx, ch ->
                                val isVowel = PronunciationEngine.isRussianVowel(ch)
                                if (isVowel) {
                                    FilledTonalButton(
                                        onClick = {
                                            replacement = PronunciationEngine.applyStressAtVowel(selectedWord, idx)
                                            onPreviewText(replacement)
                                        },
                                        shape = RoundedCornerShape(12.dp),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        modifier = Modifier.defaultMinSize(minWidth = 36.dp, minHeight = 36.dp),
                                    ) {
                                        Text(
                                            text = if (ch == 'ё' || ch == 'Ё') "$ch" else "$ch${PronunciationEngine.COMBINING_ACUTE}",
                                            fontWeight = FontWeight.Bold,
                                        )
                                    }
                                } else {
                                    Box(
                                        modifier = Modifier.height(36.dp).padding(horizontal = 2.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = ch.toString(),
                                            style = MaterialTheme.typography.titleMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }

                        OutlinedTextField(
                            value = replacement,
                            onValueChange = { replacement = it },
                            label = { Text("Как произносить (ударение или фонетика)") },
                            supportingText = {
                                Text("Если Google TTS игнорирует «а́», нажмите «Усилить» или напишите фонетически (напр. заамок / скрипит)")
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            FilledTonalButton(
                                onClick = { onPreviewText(replacement) },
                                shape = CircleShape,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            ) {
                                Icon(Icons.AutoMirrored.Rounded.VolumeUp, null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(5.dp))
                                Text("Послушать", maxLines = 1, softWrap = false)
                            }
                            if (PronunciationEngine.hasStressMark(replacement)) {
                                OutlinedButton(
                                    onClick = {
                                        replacement = PronunciationEngine.toPhoneticBoost(replacement)
                                        onPreviewText(replacement)
                                    },
                                    shape = CircleShape,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                ) {
                                    Text("Усилить (а→аа)", maxLines = 1, softWrap = false)
                                }
                            }
                        }

                        Button(
                            onClick = {
                                if (selectedWord.isNotBlank() && replacement.isNotBlank()) {
                                    onSaveWordRule(selectedWord, replacement.trim())
                                }
                            },
                            enabled = selectedWord.isNotBlank() && replacement.isNotBlank(),
                            shape = CircleShape,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Rounded.Check, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Сохранить правило в словарь")
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onPreviewFullLine) {
                Text("Прочесть строку")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Готово")
            }
        },
    )
}
